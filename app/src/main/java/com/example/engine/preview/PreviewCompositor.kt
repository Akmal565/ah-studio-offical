package com.example.engine.preview

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import androidx.core.net.toUri
import com.example.domain.model.Timeline
import com.example.domain.model.VideoClip
import com.example.engine.ai.cutout.BgRemoveResolver
import com.example.engine.ai.cutout.SubjectCutoutRegistry
import com.example.engine.composition.ChromaKeyResolver
import com.example.engine.composition.CompositionLookResolver
import com.example.engine.composition.CompositionRenderGraph
import com.example.engine.composition.VideoCompositionEngine
import com.example.engine.effects.master.MasterEffectRegistry
import com.example.engine.composition.gpu.ChromaBackgroundFrame
import com.example.engine.composition.gpu.EglCore
import com.example.engine.composition.gpu.GpuCompositionRenderer
import com.example.engine.composition.gpu.HardwareVideoTextureSource
import com.example.engine.composition.gpu.OffscreenSurface
import com.example.engine.composition.gpu.WindowSurface
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Single-clock GPU preview: every video layer (main track, transition sources, overlays) is decoded
 * to the exact source time for the master clock position and blended through
 * [com.example.engine.composition.CompositionRenderGraph], the same assembly the export uses.
 *
 * Threading: all GL, decoder and renderer state lives on one GL thread driven by its own
 * Choreographer. [positionMs] and [isPlaying] are read from that thread and must be thread-safe.
 */
class PreviewCompositor(
  private val context: Context,
  private val positionMs: () -> Long,
  private val isPlaying: () -> Boolean,
  private val resolveUri: (VideoClip) -> String,
  private val onMainLayerUndecodable: (clipId: String) -> Unit = {}
) {

  companion object {
    private const val TAG = "PreviewCompositor"
    /** Longest buffer edge; the TextureView scales it to the view. Bounds GPU cost on 1440p+ screens. */
    private const val MAX_BUFFER_EDGE = 1280
    private const val MAX_IMAGE_EDGE = 1920
    /** Renderer-cache key prefix for the compositor's own image uploads (see setUpGl's eviction hook). */
    private const val PREVIEW_IMAGE_KEY_PREFIX = "preview_img_"
    /** Wait between two decode attempts of the SAME image uri after a failure (transient IO, GL pressure). */
    private const val IMAGE_RETRY_COOLDOWN_MS = 1500L
    /** Gate rate: redraw at most once per display frame even for 30 fps sources. */
    private const val GATE_FPS = 60
    private const val STATS_EVERY_FRAMES = 120

    /**
     * How long a clip stays blacklisted as undecodable before the compositor probes it again.
     * The blacklist exists so a genuinely broken source does not re-run the full retry ladder
     * every frame, but it must NOT be session-permanent: the most common blacklist cause is a
     * one-off cold-decode miss, and by the time the user taps the next preset the media stack
     * is warm. 10s is several user interactions long — long enough that a truly broken source
     * does not thrash the ladder per frame, short enough that the NEXT preset tap works.
     */
    const val UNDECODABLE_REPROBE_MS = 10_000L
  }

  data class Stats(
    val renderedFrames: Long = 0,
    val avgFrameMs: Float = 0f,
    val openDecoders: Int = 0,
    val lastPositionMs: Long = 0
  )

  private val _stats = MutableStateFlow(Stats())
  val stats: StateFlow<Stats> = _stats.asStateFlow()

  private val glThread = HandlerThread("AH-Preview-Compositor", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
  private val glHandler = Handler(glThread.looper)
  private val callbackThread = HandlerThread("AH-Preview-Decoder", Process.THREAD_PRIORITY_FOREGROUND).apply { start() }
  private val callbackHandler = Handler(callbackThread.looper)
  private val imageLoader = Executors.newSingleThreadExecutor { r -> Thread(r, "AH-Preview-Images").apply { isDaemon = true } }

  private val released = AtomicBoolean(false)
  private val cancelDecode = AtomicBoolean(false)

  // GL-thread state
  private var eglCore: EglCore? = null
  private var offscreen: OffscreenSurface? = null
  private var window: WindowSurface? = null
  private var bufferWidth = 0
  private var bufferHeight = 0
  private var renderer: GpuCompositionRenderer? = null
  private val composition = VideoCompositionEngine(context)
  private val gate = PreviewRenderGate()
  private val decoders = LinkedHashMap<String, HardwareVideoTextureSource>()
  // Last resolved source for each retained slot, including failed opens. A relink/reshow
  // must not inherit a previous source's retry count or blacklist. GL thread only.
  private val decoderUris = HashMap<String, String>()
  /**
   * GL-thread only: clips blacklisted after the retry ladder ran out, keyed by the
   * elapsedRealtime stamp of the blacklist decision. The expiry converts the old permanent,
   * session-long blacklist into a bounded one: a clip that failed its COLD decode once (slow
   * codec bring-up, contended slots) used to stay undecodable for the whole session — every
   * later effect tap re-failed instantly and the preview silently stayed on the plain player
   * path (where no GPU effect can draw) even though the now-warm stack could decode the clip
   * in tens of ms. After [UNDECODABLE_REPROBE_MS] the entry is dropped and the clip decodes
   * fresh; a new user draft selection re-probes immediately (see [reprobeUndecodable]).
   */
  private val undecodable = HashMap<String, Long>()
  /** GL-thread only: consecutive failed attempts per clip (count to firstFailureAt elapsedRealtime). */
  private val decodeFailures = HashMap<String, Pair<Int, Long>>()
  /** GL-thread only: at most one pending re-pump pulse for a paused preview after a retryable failure. */
  private var retryPulsePending = false
  private val imageTextures = HashMap<String, Int>()
  private val loadedImages = ConcurrentHashMap<String, Bitmap>()
  private val requestedImages = ConcurrentHashMap.newKeySet<String>()
  /**
   * Decoded pixel size per image uri, recorded on the loader thread the moment the bitmap exists.
   * The chroma background needs the picture's aspect for the cover-fit, but it can NOT read the
   * bitmap out of [loadedImages]: [uploadLoadedImages] drains (and recycles) that map at the start
   * of every frame, long before the chroma path runs. The texture + these recorded dimensions are
   * the stable pair the background frame is built from.
   */
  private val imageDims = ConcurrentHashMap<String, Pair<Int, Int>>()
  /** uri -> elapsedRealtime of the last FAILED decode; a cooldown keeps the retry off a hot spin. */
  private val imageRetryAt = ConcurrentHashMap<String, Long>()
  /** Last usable frame for the selected chroma background; keeps transient/EOS decode misses opaque. */
  private var lastChromaBackgroundKey: String? = null
  private var lastChromaBackgroundFrame: ChromaBackgroundFrame? = null
  private var frameCallback: Choreographer.FrameCallback? = null
  private var renderedFrames = 0L
  private var statsWindowNs = 0L
  /** Frames accumulated into the current stats window (reset together with [statsWindowNs]). */
  private var statsWindowFrames = 0L
  /** GL-thread only: last "presented" diagnostic timestamp (1/s throttle, no per-frame spam). */
  @Volatile private var lastPresentLogAtMs = 0L

  /** 1/s throttle for the not-presenting-an-empty-frame warning (a persistent failure would spam). */
  @Volatile private var lastEmptyReportLogAtMs = 0L
  /** GL-thread only: the missing-programs failure is logged once per compositor instance (no spam). */
  private val glProgramGateLogged = AtomicBoolean(false)

  init {
    glHandler.post { setUpGl() }
  }

  /** Thread-safe. Triggers a redraw of the current position. */
  fun updateTimeline(newTimeline: Timeline) {
    gate.updateTimeline(newTimeline)
  }

  fun requestRender() {
    gate.invalidate()
  }

  /** Binds the compositor output to a TextureView surface. Call from the UI thread. */
  fun attachSurface(surfaceTexture: SurfaceTexture, viewWidth: Int, viewHeight: Int) {
    if (released.get() || viewWidth <= 0 || viewHeight <= 0) return
    val scale = minOf(1f, MAX_BUFFER_EDGE.toFloat() / max(viewWidth, viewHeight))
    val w = max(2, (viewWidth * scale).roundToInt() / 2 * 2)
    val h = max(2, (viewHeight * scale).roundToInt() / 2 * 2)
    surfaceTexture.setDefaultBufferSize(w, h)
    glHandler.post {
      val core = eglCore ?: return@post
      releaseWindow()
      try {
        window = WindowSurface(core, Surface(surfaceTexture), releaseSurfaceOnRelease = true).also { it.makeCurrent() }
        bufferWidth = w
        bufferHeight = h
        gate.invalidate()
        Log.i(TAG, "Surface attached ${w}x$h (view ${viewWidth}x$viewHeight)")
      } catch (t: Throwable) {
        Log.e(TAG, "Could not attach preview surface", t)
        window = null
      }
    }
  }

  /**
   * Stops drawing into the surface. Blocks briefly: the TextureView destroys its SurfaceTexture
   * right after this returns, and EGL must not touch it afterwards.
   */
  fun detachSurface() {
    if (released.get()) return
    val done = CountDownLatch(1)
    glHandler.post {
      releaseWindow()
      done.countDown()
    }
    done.await(500, TimeUnit.MILLISECONDS)
  }

  fun release() {
    if (!released.compareAndSet(false, true)) return
    cancelDecode.set(true)
    glHandler.post {
      frameCallback?.let { runCatching { Choreographer.getInstance().removeFrameCallback(it) } }
      frameCallback = null
      decoders.values.forEach { runCatching { it.release() } }
      decoders.clear()
      runCatching { renderer?.release() }
      renderer = null
      releaseWindow()
      runCatching { offscreen?.release() }
      offscreen = null
      runCatching { eglCore?.release() }
      eglCore = null
      glThread.quitSafely()
      callbackThread.quitSafely()
    }
    imageLoader.shutdownNow()
    loadedImages.keys.toList().forEach { loadedImages.remove(it)?.recycle() }
    imageDims.clear()
    imageRetryAt.clear()
  }

  private fun setUpGl() {
    try {
      val core = EglCore(null, EglCore.FLAG_TRY_GLES3)
      eglCore = core
      offscreen = OffscreenSurface(core, 1, 1).also { it.makeCurrent() }
      renderer = GpuCompositionRenderer(context).also {
        it.initGl()
        // The renderer's stale-cache sweep deletes image textures unused for 60 frames; both
        // image consumers upload ONCE and keep sampling the same texture id, so the sweep used
        // to delete an IN-USE texture and every later frame sampled the dangling id as an
        // incomplete texture — pure black, no GL error (the "photo turns black after ~2s of
        // preview / black-tailed photo export" bug). render() now touches every image texture
        // the frame actually binds; when an image REALLY stays unused that long (clip deleted,
        // scrubbed far away), this callback drops the consumer-side entry so the next request
        // re-decodes and re-uploads a fresh texture instead of sampling the deleted one.
        it.onImageTextureEvicted = { id ->
          if (id.startsWith(PREVIEW_IMAGE_KEY_PREFIX)) {
            val uri = id.removePrefix(PREVIEW_IMAGE_KEY_PREFIX)
            imageTextures.remove(uri)
            requestedImages.remove(uri)
            imageRetryAt.remove(uri)
            gate.invalidate()
          }
        }
      }
      val callback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
          if (released.get()) return
          try {
            onVsync()
          } catch (t: Throwable) {
            Log.e(TAG, "Preview frame failed", t)
          }
          Choreographer.getInstance().postFrameCallback(this)
        }
      }
      frameCallback = callback
      Choreographer.getInstance().postFrameCallback(callback)
    } catch (t: Throwable) {
      Log.e(TAG, "GPU preview compositor could not start", t)
    }
  }

  private fun releaseWindow() {
    val w = window ?: return
    window = null
    runCatching { offscreen?.makeCurrent() }
    runCatching { w.release() }
  }

  private fun onVsync() {
    val surface = window ?: return
    val pos = positionMs()
    val started = SystemClock.elapsedRealtimeNanos()
    val presented = gate.renderIfNeeded(pos, GATE_FPS, draw = { snapshot ->
      surface.makeCurrent()
      renderFrame(snapshot, pos)
    }, swap = { !released.get() && surface.swapBuffers() })
    if (!presented) return
    recordStats(pos, SystemClock.elapsedRealtimeNanos() - started)
    // "GL-thread application completed" + "filtered frame presented" diagnostics for the
    // compositor path. Edge-triggered (1/s): a slider drag must not turn this into a
    // per-frame log. stats.renderedFrames carries the exact count for tests.
    val nowMs = SystemClock.elapsedRealtime()
    if (nowMs - lastPresentLogAtMs > 1_000L) {
      lastPresentLogAtMs = nowMs
      Log.i(TAG, "Compositor presented graded frame pos=${pos}ms frames=$renderedFrames")
    }
  }

  private fun renderFrame(tl: Timeline, pos: Long): Boolean {
    val rend = checkNotNull(renderer)
    // Honest GL foundation gate (same contract the effect-thumbnail pipeline enforces with its
    // check(renderer.glProgramsReady) throw): a renderer whose mandatory shader programs did not
    // compile must not present frames. Presenting anyway would show the un-effected picture with
    // every post-process effect silently skipped (the identity fallback inside the renderer keeps
    // it non-black), the compositor would keep "presenting" forever, the engine's watchdogs would
    // never fire, and the user would conclude "effects do nothing" with zero diagnostics.
    // Returning false counts as NOT presented: the activation watchdog falls back to the player
    // path (bounded self-retries rebuild the GL session, which recovers transient context
    // problems), and the failure is logged here.
    if (!rend.glProgramsReady) {
      if (glProgramGateLogged.compareAndSet(false, true)) {
        Log.e(TAG, "GPU preview renderer has missing shader programs; not presenting frames " +
          "until the GL session recovers (engine will fall back / retry on a fresh session)")
      }
      scheduleRetryPulse()
      return false
    }
    uploadLoadedImages(rend)

    // Video/Photo tap-preview: the panel's UNCOMMITTED effect draft is merged into the evaluated
    // frame as a synthetic EffectClip, so the REAL effect pipeline (post-process shaders,
    // procedural overlays, motion transforms - the exact code a committed effect rides) draws it
    // on the current frame. The timeline itself is never touched before the checkmark commits.
    // Export never sees drafts: AsyncFramePipelineEngine evaluates through the shared evaluator
    // and never calls this merge.
    val evaluated = mergeVideoEffectDraft(composition.evaluateFrame(tl, pos))
    val plan = PreviewFramePlan.of(evaluated)

    // Chroma key: the keyed main clip can ask for a background video frame. It is decoded like any other
    // layer, at the source time the loop position maps to, so a paused preview and the export see the same
    // background picture.
    val chromaSettings = ChromaKeyResolver.settingsFor(evaluated.activeClip, tl.chromaKey)
    val foregroundClip = evaluated.activeClip
    val chromaBackgroundClip = foregroundClip?.let { ChromaKeyResolver.backgroundClip(chromaSettings, it) }
    // A background video is drawn instead of the keyed pixels, so it ranks first in the decoder budget:
    // without it the frame would lose the background the user picked. The budget itself stays at the
    // decoder-manager limit - adding a fifth concurrent hardware decoder is what breaks playback.
    val chromaBackgroundVideoId = chromaBackgroundClip?.takeIf { it.isVideo }?.id
    // Background removal with an imported VIDEO behind the subject: decoded exactly like the
    // chroma background (looped at the clip's own duration), so the extracted subject plays over
    // real video in the preview and the export renders the same picture.
    val cutoutParams = SubjectCutoutRegistry.paramsFor(evaluated.activeClip?.id)
    val cutoutBackgroundClip = BgRemoveResolver.backgroundClip(cutoutParams)
    val cutoutBackgroundVideoId = cutoutBackgroundClip?.takeIf { it.isVideo }?.id
    val backgrounds = listOfNotNull(chromaBackgroundVideoId, cutoutBackgroundVideoId)
    val keep = PreviewLayerPlanner.videoDecoderPlan(tl, pos,
      backgrounds + plan.decoderPriority(PreviewLayerPlanner.MAX_VIDEO_DECODERS - backgrounds.size), isPlaying())
    PreviewLayerPlanner.evictions(decoders.keys.toList(), keep).forEach(::releaseDecoder)
    decoderUris.keys.retainAll(keep)
    decodeFailures.keys.retainAll(keep)
    undecodable.keys.retainAll(keep)
    val backgroundKey = ChromaKeyResolver.backgroundCacheKey(chromaSettings, foregroundClip)
    if (backgroundKey != lastChromaBackgroundKey) {
      lastChromaBackgroundKey = backgroundKey
      lastChromaBackgroundFrame = null
    }
    val decodedChromaBackground = if (chromaBackgroundClip != null) {
      decodeChromaBackgroundFrame(chromaSettings, chromaBackgroundClip, pos, foregroundClip)
    } else null
    if (decodedChromaBackground != null) lastChromaBackgroundFrame = decodedChromaBackground
    val chromaBackgroundFrame = decodedChromaBackground ?: lastChromaBackgroundFrame
    // Never submit a keyed frame with a missing replacement background. On a clip/background switch,
    // the cache was deliberately cleared above; keep the previous fully composed surface visible until
    // the new image/video has a usable frame instead of flashing transparency or encoder-style black.
    if (ChromaKeyResolver.usesBackgroundMedia(chromaSettings) && chromaBackgroundFrame == null) {
      scheduleRetryPulse()
      return false
    }
    val cutoutBackgroundFrame = decodeCutoutBackgroundFrame(cutoutParams, cutoutBackgroundClip, pos)

    for (uri in plan.imageUris) requestImage(uri)
    // Don't swap a partially assembled stack while a newly shown still is decoding. Image
    // completion wakes the gate (also on failure); no seek or clock tick is needed.
    if (plan.imageUris.any { it !in imageTextures && requestedImages.contains(it) }) return false

    val decoded = HashMap<String, CompositionRenderGraph.ResolvedLayer>()
    for (req in plan.decodes) {
      if (req.clip.id !in keep || req.clip.id in decoded) continue
      val source = decoderFor(req.clip, isMain = req.role == PreviewFramePlan.Role.MAIN) ?: continue
      try {
        if (source.decodeFrame(req.sourceUs, cancelDecode)) {
          val matrix = source.updateTexImage()
          if (source.lastLatchFailed) {
            // The decode "succeeded" but the buffer was never latched into the OES texture
            // (updateTexImage threw — previously swallowed, which presented a stale/black OES
            // content as real video with no GL error anywhere). Route this frame into the
            // decode-failure ladder instead of drawing a picture-less texture.
            noteDecodeFailure(req.clip.id, req.role == PreviewFramePlan.Role.MAIN, "updateTexImage failed to latch the frame")
          } else {
            decodeFailures.remove(req.clip.id)
            decoded[req.clip.id] = CompositionRenderGraph.ResolvedLayer(
              textureId = source.oesTextureId,
              isOes = true,
              texMatrix = matrix.copyOf(),
              width = source.width,
              height = source.height
            )
          }
        } else {
          noteDecodeFailure(req.clip.id, req.role == PreviewFramePlan.Role.MAIN, "no frame within the decode deadline")
        }
      } catch (e: IllegalStateException) {
        Log.w(TAG, "Decoder failed for ${req.clip.name}: ${e.message}")
        noteDecodeFailure(req.clip.id, req.role == PreviewFramePlan.Role.MAIN, "decode error: ${e.message}")
      }
    }
    if (plan.decodes.any { it.clip.id in keep && it.clip.id in decodeFailures }) return false // retry pulse already scheduled
    prerollNext(tl, keep)

    val assembled = CompositionRenderGraph.assemble(
      frame = evaluated,
      decoded = decoded,
      imageTextureId = { uri -> imageTextures[uri] ?: 0 },
      drawTextAndStickers = true
    )
    val lookFallback = CompositionLookResolver.timelineFallback(tl)
    val report = CompositionRenderGraph.present(
      renderer = rend,
      assembled = assembled,
      viewportWidth = bufferWidth,
      viewportHeight = bufferHeight,
      // Project-level fallback only; the renderer resolves each layer against it
      // (CompositionLookResolver). AsyncFramePipelineEngine passes the very same thing, which is
      // what makes an exported frame grade every layer the way this preview does.
      adjustments = lookFallback.adjustments,
      filter = lookFallback.filter,
      chromaKey = tl.chromaKey,
      presentation = CompositionRenderGraph.FramePresentation.PREVIEW,
      chromaBackgroundFrame = chromaBackgroundFrame,
      cutoutBackgroundFrame = cutoutBackgroundFrame,
      // The project canvas is a layer of the frame (see ProjectBackground). Without it this
      // surface - which covers the whole preview - paints its own clear colour over the canvas
      // the user chose, which is exactly the "background removal turned my white project black"
      // report: the compositor only runs once a cutout is applied.
      canvasBackgroundColor = tl.canvasBackgroundColor
    )
    // A transparent, deliberately empty canvas can be just a clear, with no drawable texture.
    //
    // THE PRESENTATION GATE — the last layer of the no-black-frame rule (the reported "selecting
    // a Body Effects preset turned the playback preview black; None did not restore it" bug).
    // The renderer can complete every stage and still have produced NO picture: the main clip's
    // 2D conversion raised a GL error (mainTextureFailed), the final blit failed (blitFailed),
    // the composition drew no visible layer at all (layersDrawn == 0, e.g. the main decode was
    // silently skipped by the decoder budget or the blacklist). Presenting such a frame painted
    // the compositor TextureView black while renderedFrames kept advancing — the engine's
    // watchdogs count FRAMES, not content, so they all stayed silent; and because a body draft
    // keeps the compositor mounted by design (None previews the suppressed state through it),
    // "None" could not restore the video either. A not-presented frame keeps the previous buffer
    // visible (the frozen player frame below fills the gap on a fresh activation) and fires the
    // retry pulse; a persistent failure reaches the engine's activation/stall watchdogs, which
    // fall back to the player path with presentation-verified recovery.
    //
    // GATE HOLE CLOSED (post-shipped-fix residue, 8-agent audit): the old condition required
    // visualIds() to be NON-empty, so two black classes slipped through it:
    //  1. a drewNothing report on a frame with no visual layers (the cleared target presented
    //     and counted); and
    //  2. a CANVAS-ONLY frame — the playhead sits at a timeline gap / past the last clip's end
    //     (the tap-preview auto-play parks exactly there), the canvas layer is the ONLY layer
    //     drawn, drewNothing is false, and the frame was presented as a legitimate picture.
    //     With the default opaque-black canvas that IS the reported black screen, and because
    //     the draft keeps the compositor mounted, None did not restore. A canvas-only frame is
    //     refused while a TAP-PREVIEW DRAFT is what keeps the compositor mounted: the previous
    //     buffer (or the player frame below) stays visible, which is the safe original-frame
    //     behaviour the report demands. Gaps rendered under COMMITTED effects (or the always-on
    //     GPU preview setting) still present the project canvas exactly as export renders them.
    val draftForcingCompositor =
      com.example.engine.effects.master.BodyEffectsDraftRegistry.isActive ||
      com.example.engine.effects.BodyWarpRegistry.hasActiveDraft ||
      com.example.engine.effects.master.VideoEffectsDraftRegistry.isActive
    val noVisualLayers = evaluated.visualIds().isEmpty()
    if (report.drewNothing || (noVisualLayers && draftForcingCompositor)) {
      val nowMs = SystemClock.elapsedRealtime()
      if (nowMs - lastEmptyReportLogAtMs > 1_000L) {
        lastEmptyReportLogAtMs = nowMs
        Log.w(TAG, "Not presenting a frame without picture: ${report.describe()}" +
          if (noVisualLayers && !report.drewNothing) " (canvas-only gap under a tap-preview draft)" else "")
      }
      scheduleRetryPulse()
      return false
    }
    return true
  }

  /**
   * Decoded background frame for a chroma key that draws an image or a video behind the subject. Images stay
   * with the ordinary image loader (uploaded to a 2D texture by [uploadLoadedImages]); videos are decoded here
   * on the GL thread, exactly like the clip layers are.
   */
  private fun decodeChromaBackgroundFrame(
    settings: com.example.domain.model.ChromaKeySettings,
    backgroundClip: VideoClip?,
    posMs: Long,
    foregroundClip: VideoClip?
  ): ChromaBackgroundFrame? {
    if (backgroundClip == null) return null
    if (!backgroundClip.isVideo) {
      // Images go through the ordinary loader (same decode cache the other image layers use).
      requestImage(backgroundClip.uri)
      // Read the UPLOADED texture + the recorded decode size, never the bitmap in [loadedImages]:
      // uploadLoadedImages drains and recycles that map at the top of every frame, so the bitmap is
      // gone by the time the chroma path runs. Requiring bitmap AND texture here simultaneously is
      // unsatisfiable, which is exactly why a picked background image never showed up in the preview
      // (the same picture exported fine, because export's renderer decodes it itself).
      val tex = imageTextures[backgroundClip.uri] ?: return null
      val dims = imageDims[backgroundClip.uri] ?: return null
      return ChromaBackgroundFrame(
        textureId = tex,
        isOes = false,
        texMatrix = null,
        width = dims.first,
        height = dims.second
      )
    }
    val source = decoderFor(backgroundClip) ?: return null
    val loopMs = source.durationUs / 1000L
    val sourceMs = ChromaKeyResolver.backgroundSourceMs(settings, posMs, loopMs, foregroundClip)
    return try {
      if (!source.decodeFrame(sourceMs * 1000L, cancelDecode)) {
        null
      } else {
        val matrix = source.updateTexImage()
        ChromaBackgroundFrame(
          textureId = source.oesTextureId,
          isOes = true,
          texMatrix = matrix.copyOf(),
          width = source.effectiveWidth,
          height = source.effectiveHeight,
          rotationDegrees = source.rotationDegrees
        )
      }
    } catch (e: IllegalStateException) {
      Log.w(TAG, "Chroma background video could not be decoded: ${e.message}")
      null
    }
  }

  /**
   * Decoded background frame for a background-removal clip that draws an imported VIDEO behind the
   * extracted subject: decoded on the GL thread like every other layer, at the looped source time,
   * so a paused preview, playback and the export all sample the same background picture.
   * Images are handled by the compositor's own texture cache ([BgRemoveResolver.usesMedia]).
   */
  private fun decodeCutoutBackgroundFrame(
    params: com.example.engine.ai.cutout.BgRemoveParams?,
    backgroundClip: VideoClip?,
    posMs: Long
  ): ChromaBackgroundFrame? {
    if (backgroundClip == null || !backgroundClip.isVideo) return null
    if (!com.example.engine.ai.cutout.BgRemoveResolver.usesMedia(params)) return null
    val source = decoderFor(backgroundClip) ?: return null
    val loopMs = source.durationUs / 1000L
    val sourceMs = com.example.engine.ai.cutout.BgRemoveResolver.backgroundSourceMs(params, posMs, loopMs)
    return try {
      if (!source.decodeFrame(sourceMs * 1000L, cancelDecode)) {
        null
      } else {
        val matrix = source.updateTexImage()
        ChromaBackgroundFrame(
          textureId = source.oesTextureId,
          isOes = true,
          texMatrix = matrix.copyOf(),
          width = source.effectiveWidth,
          height = source.effectiveHeight,
          rotationDegrees = source.rotationDegrees
        )
      }
    } catch (e: IllegalStateException) {
      Log.w(TAG, "Background-removal background video could not be decoded: ${e.message}")
      null
    }
  }

  /**
   * Merges the Effects panel's UNCOMMITTED Video/Photo effect draft into [frame] as a synthetic
   * [com.example.domain.model.EffectClip] targeting the active clip, so the ordinary effect
   * pipeline renders the tap-preview. The synthetic clip spans the host clip's full window with
   * the drafted intensity/colour, and `timeInEffectMs` follows the real timeline position so
   * animated shaders advance exactly like a committed effect would during playback.
   */
  private fun mergeVideoEffectDraft(
    frame: com.example.engine.composition.ComposedFrame
  ): com.example.engine.composition.ComposedFrame {
    val clip = frame.activeClip ?: return frame
    // None TAP-PREVIEW suppression (Video/Photo): while the panel's None card is active, the
    // COMMITTED same-category effect stops rendering in the preview so the user sees the
    // ORIGINAL video immediately — not "nothing happened" until the checkmark commits.
    val suppressed = com.example.engine.effects.master.VideoEffectsDraftRegistry
      .suppressedCategoryFor(clip.id)
    if (suppressed != null) {
      val kept = frame.activeEffects.filterNot {
        MasterEffectRegistry.categoryForType(it.effectType) == suppressed
      }
      return if (kept.size != frame.activeEffects.size) frame.copy(activeEffects = kept) else frame
    }
    val draft = com.example.engine.effects.master.VideoEffectsDraftRegistry.draftFor(clip.id, blocking = false)
      ?: return frame
    val effectType = draft.definition.effectType ?: return frame
    val synthetic = com.example.domain.model.EffectClip(
      id = "draft_${draft.definition.id}",
      effectType = effectType,
      timelineStartMs = clip.timelineStartMs,
      durationMs = clip.durationMs.coerceAtLeast(1L),
      intensity = draft.intensity.coerceIn(0f, 1f),
      customName = draft.definition.displayName,
      effectCategory = draft.definition.category.name,
      targetClipId = clip.id,
      colorArgb = draft.colorArgb
    )
    val relTime = (frame.timelinePosMs - clip.timelineStartMs).coerceAtLeast(0L)
    val draftEffect = com.example.engine.composition.ComposedEffect(
      clip = synthetic,
      effectType = effectType,
      intensity = draft.intensity.coerceIn(0f, 1f),
      timeInEffectMs = relTime,
      progress = (relTime.toFloat() / clip.durationMs.coerceAtLeast(1L)).coerceIn(0f, 1f)
    )
    // The draft REPLACES the same-category committed effect while previewing (the panel tapped a
    // different preset than the committed one), exactly like the body draft does for masks.
    val kept = frame.activeEffects.filterNot {
      it.clip.id != synthetic.id &&
        MasterEffectRegistry.categoryForType(it.effectType) == draft.definition.category
    }
    return frame.copy(activeEffects = kept + draftEffect)
  }

  /** GL-thread only: true while [id] is inside its bounded blacklist window (see [undecodable]). */
  private fun isBlacklisted(id: String): Boolean {
    val blacklistedAt = undecodable[id] ?: return false
    if (SystemClock.elapsedRealtime() - blacklistedAt < PreviewCompositor.UNDECODABLE_REPROBE_MS) return true
    // Blacklist expired: the media stack had time to settle, give the clip a fresh decode.
    Log.i(TAG, "Undecodable blacklist for $id expired after ${PreviewCompositor.UNDECODABLE_REPROBE_MS}ms - re-probing")
    undecodable.remove(id)
    decodeFailures.remove(id)
    return false
  }

  /**
   * Drops every undecodable blacklist entry immediately. Called when a NEW user draft
   * selection starts: the user's explicit action is the strongest signal that the clip should
   * be tried again NOW, not after the passive 10s expiry — without this, a clip blacklisted
   * during a cold start kept every effect tap instantly falling back to the player path for
   * the remaining window, with no UI hint at all.
   */
  fun reprobeUndecodable() {
    glHandler.post {
      if (undecodable.isEmpty()) return@post
      Log.i(TAG, "New user draft selection: re-probing ${undecodable.size} previously undecodable clip(s)")
      undecodable.clear()
      decodeFailures.clear()
      gate.invalidate()
    }
  }

  private fun decoderFor(clip: VideoClip, isMain: Boolean = false): HardwareVideoTextureSource? {
    val uri = resolveUri(clip)
    if (decoderUris.put(clip.id, uri) != uri) {
      releaseDecoder(clip.id)
      decodeFailures.remove(clip.id)
      undecodable.remove(clip.id)
    }
    if (isBlacklisted(clip.id)) return null
    decoders[clip.id]?.let { return it }
    if (decoders.size >= PreviewLayerPlanner.MAX_VIDEO_DECODERS) return null
    val source = HardwareVideoTextureSource()
    // Attempt-aware first-picture deadline (see HardwareVideoTextureSource): attempt 1 pays
    // the COLD media stack (1500ms); a ladder retry re-opens a fresh codec on a warm stack
    // (800ms). The old fixed 800ms cold bound failed every attempt on slow-decode devices and
    // blacklisted the clip — the preview silently stayed on the player path where no GPU
    // effect can draw.
    if ((decodeFailures[clip.id]?.first ?: 0) > 0) {
      source.firstPictureDeadlineOverrideMs = HardwareVideoTextureSource.FIRST_PICTURE_RETRY_DEADLINE_MS
    }
    val ok = source.initialize(context, clip.copy(uri = uri), glHandler = glHandler, decoderHandler = callbackHandler)
    if (!ok) {
      source.release()
      noteDecodeFailure(clip.id, isMain, "open failed: ${source.lastError}")
      return null
    }
    decoders[clip.id] = source
    return source
  }

  /** Opens one upcoming decoder per frame and decodes its first picture, so the cut is instant. */
  private fun prerollNext(tl: Timeline, keep: List<String>) {
    val id = keep.firstOrNull { it !in decoders && !isBlacklisted(it) } ?: return
    val clip = tl.videoClips.firstOrNull { it.id == id } ?: tl.overlayClips.firstOrNull { it.id == id } ?: return
    val source = decoderFor(clip, isMain = tl.videoClips.any { it.id == id }) ?: return
    try {
      if (source.decodeFrame(clip.timelineToSourceMs(clip.timelineStartMs) * 1000L, cancelDecode)) {
        decodeFailures.remove(id)
        source.updateTexImage()
      } else {
        noteDecodeFailure(id, tl.videoClips.any { it.id == id }, "preroll produced no frame")
      }
    } catch (e: IllegalStateException) {
      noteDecodeFailure(id, tl.videoClips.any { it.id == id }, "preroll error: ${e.message}")
    }
  }

  private fun releaseDecoder(id: String) {
    decoders.remove(id)?.let { runCatching { it.release() } }
  }

  /**
   * One failed decode/open attempt. A source that keeps failing is blacklisted (and the engine
   * falls back for a main clip), but a TRANSIENT failure - the reported cold-launch case: the
   * player's codec slot still held when the compositor's first decode ran, a cold first picture
   * that missed the deadline - is retried on the following frames up to the retry policy's
   * bound. A single strike used to tear the whole GPU preview down and leave every look tap
   * invisible until another tool happened to activate the compositor later.
   */
  private fun noteDecodeFailure(id: String, isMain: Boolean, stage: String) {
    val now = SystemClock.elapsedRealtime()
    val previous = decodeFailures[id]
    val attempts = (previous?.first ?: 0) + 1
    val firstAt = previous?.second ?: now
    decodeFailures[id] = attempts to firstAt
    releaseDecoder(id)
    if (PreviewDecodeRetryPolicy.shouldRetry(attempts, now - firstAt)) {
      Log.w(
        TAG,
        "Decode failed for $id (attempt $attempts/${PreviewDecodeRetryPolicy.MAX_CONSECUTIVE_FAILURES}, $stage) - retrying"
      )
      scheduleRetryPulse()
      return
    }
    if (id !in undecodable) {
      Log.w(TAG, "Clip $id declared undecodable after $attempts attempts ($stage) - " +
        "re-probe in ${PreviewCompositor.UNDECODABLE_REPROBE_MS}ms")
      undecodable[id] = now
    }
    decodeFailures.remove(id)
    if (isMain) onMainLayerUndecodable(id)
  }

  /** Re-pumps a PAUSED preview so the retry ladder advances without waiting for a user action. */
  private fun scheduleRetryPulse() {
    if (retryPulsePending || released.get()) return
    retryPulsePending = true
    glHandler.postDelayed({
      retryPulsePending = false
      if (!released.get()) gate.invalidate()
    }, PreviewDecodeRetryPolicy.RETRY_PULSE_MS)
  }

  private fun requestImage(uri: String) {
    if (uri in imageTextures || loadedImages.containsKey(uri)) return
    // A uri whose last decode FAILED may retry, but only after the cooldown - requestImage is
    // called on every frame for the chroma background, and a permanently broken file would
    // otherwise turn the loader thread into a decode-attempt-per-frame spin. The latch below is
    // released on failure, so one transient IO error no longer silences the image for the whole
    // compositor lifetime.
    if (imageRetryAt[uri]?.let { SystemClock.elapsedRealtime() - it < IMAGE_RETRY_COOLDOWN_MS } == true) return
    if (!requestedImages.add(uri)) return
    imageLoader.execute {
      val bmp = decodeSampledBitmap(uri)
      if (bmp != null && !released.get()) {
        imageDims[uri] = bmp.width to bmp.height
        loadedImages[uri] = bmp
        if (released.get()) loadedImages.remove(uri)?.recycle()
      } else {
        bmp?.recycle()
        imageRetryAt[uri] = SystemClock.elapsedRealtime()
        requestedImages.remove(uri)
      }
      gate.invalidate()
    }
  }

  private fun uploadLoadedImages(rend: GpuCompositionRenderer) {
    if (loadedImages.isEmpty()) return
    for (uri in loadedImages.keys.toList()) {
      val bmp = loadedImages.remove(uri) ?: continue
      val tex = rend.uploadImageTexture(PREVIEW_IMAGE_KEY_PREFIX + uri, bmp)
      if (tex > 0) {
        imageTextures[uri] = tex
      } else {
        // The GL upload failed (context pressure). Release the decode latch so a later frame can
        // retry the whole load after the cooldown, instead of losing this image forever - the
        // bitmap itself is already recycled and gone.
        requestedImages.remove(uri)
      }
      bmp.recycle()
    }
  }

  private fun decodeSampledBitmap(uriString: String): Bitmap? = try {
    val uri = uriString.toUri()
    fun open() = if (uri.scheme == "content") context.contentResolver.openInputStream(uri) else java.io.FileInputStream(if (uri.scheme == "file") uri.path ?: uriString else uriString)
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    open()?.use { BitmapFactory.decodeStream(it, null, bounds) }
    var sample = 1
    while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_IMAGE_EDGE) sample *= 2
    open()?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }
  } catch (t: Throwable) {
    Log.w(TAG, "Image load failed for $uriString: ${t.message}")
    null
  }

  private fun recordStats(pos: Long, frameNs: Long) {
    renderedFrames++
    statsWindowNs += frameNs
    statsWindowFrames++
    val windowComplete = renderedFrames % STATS_EVERY_FRAMES == 0L
    val avg = statsWindowNs / statsWindowFrames / 1_000_000f
    if (windowComplete) {
      statsWindowNs = 0L
      statsWindowFrames = 0L
    }
    // EVERY presented frame is published. The engine's activation watchdog, the paused-repaint
    // verification (the Body Effects and Filter pipelines both wait on this counter after an
    // on-demand requestRender while paused) and the UI's GPU-preview health line read exactly
    // this StateFlow. Publishing only the first frame + every STATS_EVERY_FRAMES window made
    // every subsequent on-demand (paused) re-render invisible to all of them: the compositor
    // DID present, the counter still said 1, and anything waiting for "frames advanced" timed
    // out against real presentation evidence.
    _stats.value = Stats(renderedFrames, avg, decoders.size, pos)
    // The LOG stays windowed (1st frame + window boundaries) — the 1/s-class throttling that
    // keeps a slider drag from turning into per-frame log spam.
    if (renderedFrames == 1L || windowComplete) {
      Log.i(TAG, "frames=$renderedFrames avgFrame=%.1fms decoders=${decoders.size} pos=$pos".format(avg))
    }
    GLES20.glGetError()
  }
}
