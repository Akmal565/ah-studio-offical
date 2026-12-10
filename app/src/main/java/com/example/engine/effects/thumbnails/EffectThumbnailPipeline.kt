package com.example.engine.effects.thumbnails

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.opengl.GLES20
import android.opengl.GLUtils
import android.util.Log
import com.ahstudio.face.core.Vec2
import com.ahstudio.face.deformation.FaceWarpMapper
import com.example.domain.model.EffectClip
import com.example.domain.model.VideoClip
import com.example.engine.ai.MlKitDetectorPool
import com.example.engine.composition.ComposedEffect
import com.example.engine.composition.ComposedFrame
import com.example.engine.composition.gpu.BodyPoseCanvasStage
import com.example.engine.composition.gpu.EglCore
import com.example.engine.composition.gpu.GpuCompositionRenderer
import com.example.engine.composition.gpu.OffscreenSurface
import com.example.engine.effects.BodyPose
import com.example.engine.effects.master.MasterEffectDefinition
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.pose.PoseLandmark
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Blank-frame guard thresholds. A thumbnail whose mean luma is under [BLANK_MEAN_MAX] while no
 * single pixel exceeds [BLANK_PIXEL_MAX] is an EMPTY render (the GL composite lost the picture —
 * driver hiccup, EGL surface failure, a stage that drew nothing). Rendering an effect over a
 * real frame never produces that: every Body preset draws bright strokes / glows / overlays, so
 * the brightest pixel alone is far above a dark scene's ceiling. Such a frame must never reach a
 * card — it is exactly the "blank black asset card" failure this pipeline exists to prevent.
 */
const val BLANK_MEAN_MAX = 3.0f
const val BLANK_PIXEL_MAX = 32

/**
 * True when [bitmap] carries no picture at all (near-uniform black). Cheap single pass used on
 * freshly rendered frames AND on cache hits, so a black frame from any historical buggy render
 * is never shown or re-served — the card falls back to its honest reference image instead.
 * Top-level so tests can pin its contract directly.
 */
internal fun Bitmap.isBlankFrame(): Boolean {
  if (width <= 0 || height <= 0) return true
  val pixels = IntArray(width * height)
  getPixels(pixels, 0, width, 0, 0, width, height)
  var total = 0L
  var maxLuma = 0
  for (p in pixels) {
    val r = (p shr 16) and 0xFF
    val g = (p shr 8) and 0xFF
    val b = p and 0xFF
    // Fast luma approximation (the guard only needs an ordering, not colourimetry).
    val luma = (r * 4 + g * 5 + b * 3) shr 3
    total += luma
    if (luma > maxLuma) maxLuma = luma
  }
  return maxLuma <= BLANK_PIXEL_MAX && total.toFloat() / pixels.size <= BLANK_MEAN_MAX
}

/**
 * Offscreen, playback-independent renderer for the Effects gallery's live preview thumbnails.
 *
 * Every preset card shows the preset's REAL rendered appearance: a representative video frame
 * (the target clip's first frame, or a bundled person frame when no clip / no person is
 * available) is processed through the app's own [GpuCompositionRenderer] — the exact engine that
 * draws the main preview and the export, with the same stages, shaders and masks. Nothing here is
 * a static placeholder; the bundled glyph / reference image remains only as the loading fallback.
 *
 * Isolation guarantees (spec: "thumbnail generation video player ko block na kare"):
 *  - all work runs on one dedicated background thread ("AH-Effect-Thumbs") with its OWN warm EGL
 *    context and its OWN renderer instance — the preview compositor and the playback player are
 *    never touched or contended;
 *  - results are cached on disk per (preset, intensity, colour, source frame, engine version), so
 *    the same frame + effect is never rendered twice;
 *  - animated presets render a short deterministic ~3s frame loop (8 fps) the card steps through;
 *    static presets keep a single accurate frame (no artificial animation);
 *  - a body preset whose effect is INVISIBLE on the chosen frame (no person in it → no mask /
 *    no pose) retries once on a bundled person frame, and if that also draws nothing the card
 *    keeps its honest icon fallback — a thumbnail never lies.
 */
object EffectThumbnailPipeline {

  private const val TAG = "EffectThumbs"

  /** Bump when any effect's rendering changes, so every thumbnail re-renders exactly once. */
  const val ENGINE_VERSION = 4

  /** Thumbnail tile size (3:4 portrait tile). Low-res render, sharp display, tiny memory. */
  const val TILE_W = 216
  const val TILE_H = 288

  /** Animated loop: ~3 seconds of the effect's own animation, looping in the card. */
  const val ANIMATED_SPAN_MS = 3_000L

  /** Full-capability loop fps: 24 frames across the 3s window. */
  const val ANIMATED_FPS = 8

  /**
   * Animated-loop fps adapts to the device's capability (spec: preview work scales with the
   * device's RAM/GPU budget): a low-RAM device loops the SAME 3-second window at 4 fps — half
   * the GL draws, JPEG encodes and disk bytes for an identical animation span.
   */
  fun animatedFpsFor(memoryClassMb: Int, isLowRamDevice: Boolean): Int =
    if (isLowRamDevice || memoryClassMb in 1..128) 4 else ANIMATED_FPS

  /** Frame count of a loop at [fps]: 3 seconds' worth, always dividing the span exactly. */
  fun animatedFrameCountFor(fps: Int): Int = (ANIMATED_SPAN_MS * fps / 1000L).toInt()

  /** Resolved once per process — device capability cannot change at runtime. */
  @Volatile private var cachedAnimatedFps: Int? = null

  private fun animatedFps(context: Context): Int {
    cachedAnimatedFps?.let { return it }
    val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
    val fps = animatedFpsFor(am?.memoryClass ?: 256, am?.isLowRamDevice == true)
    cachedAnimatedFps = fps
    return fps
  }

  /** Mean per-pixel difference (0..255) above which a preset counts as time-animated. */
  private const val ANIMATION_MEAN_DIFF_THRESHOLD = 1.0f

  /** Mean per-pixel difference above which the effect is visibly drawn at all. */
  private const val VISIBILITY_MEAN_DIFF_THRESHOLD = 0.5f

  /** Probe time for the animation / visibility measurement (first frame + mid-effect). */
  private val PROBE_TIMES_MS = listOf(0L, ANIMATED_SPAN_MS / 2L)

  /** Source-frame key of the bundled person fallback frame. */
  const val PERSON_SOURCE_KEY = "bundled_person_frame"

  // -------------------------------------------------------------------------------------------
  // Data types
  // -------------------------------------------------------------------------------------------

  /** One representative source frame + a stable identity for the cache key. */
  data class SourceFrame(val key: String, val bitmap: Bitmap?)

  data class RenderedThumb(
    val animated: Boolean,
    val fps: Int,
    val frameFiles: List<File>,
    val width: Int,
    val height: Int,
  )

  // -------------------------------------------------------------------------------------------
  // Public API
  // -------------------------------------------------------------------------------------------

  /**
   * Renders (or loads from cache) the thumbnail for [definition] on [source]. Blocking; call off
   * the UI thread (the controller does). Returns null when the preset has nothing to render
   * (route-only) or nothing VISIBLY rendered — the card then keeps its icon fallback.
   */
  fun renderThumbnail(
    context: Context,
    definition: MasterEffectDefinition,
    source: SourceFrame,
  ): RenderedThumb? {
    if (definition.isRouteOnly) return null
    val bmp = source.bitmap
    if (bmp == null || bmp.isRecycled) return null
    val app = context.applicationContext
    val fps = animatedFps(app)
    val key = cacheKey(definition, source.key, fps)
    Store.load(app, key)?.let { return it }
    return executor.submit<RenderedThumb?> {
      Store.load(app, key)?.let { return@submit it } // a parallel identical request finished first
      try {
        // renderUncached commits its own result to the store (it knows the FINAL source key —
        // the person fallback can change it) and returns the committed entry.
        renderUncached(app, definition, source)
      } catch (t: Throwable) {
        Log.w(TAG, "Thumbnail render failed for ${definition.id}: ${t.message}", t)
        glSession?.let { runCatching { it.close() } }
        glSession = null
        null
      }
    }.let { future ->
      try {
        future.get()
      } catch (t: Throwable) {
        Log.w(TAG, "Thumbnail job failed: ${t.message}")
        null
      }
    }
  }

  /** Test seam: the production cache-load path, including the blank-entry self-heal guard. */
  internal fun loadCachedForTest(context: Context, key: String): RenderedThumb? =
    Store.load(context.applicationContext, key)

  /** Clears the whole thumbnail cache (cache maintenance / tests). */
  fun clearCache(context: Context) {
    Store.clearAll(context.applicationContext)
  }

  // -------------------------------------------------------------------------------------------
  // Render flow
  // -------------------------------------------------------------------------------------------

  private val executor = Executors.newSingleThreadExecutor { r ->
    Thread(r, "AH-Effect-Thumbs").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 }
  }

  private fun renderUncached(
    context: Context,
    definition: MasterEffectDefinition,
    source: SourceFrame,
  ): RenderedThumb? {
    val fps = animatedFps(context)
    val isBody = definition.maskMode != null || definition.poseOverlay != null
    // defaultIntensity is nullable (definitions without a tuned default); the engine's panel
    // default is what the Effects panel would use for a fresh tap.
    val intensity = definition.defaultIntensity ?: 0.85f
    var sourceKey = source.key
    // Person-centred 3:4 window (see [personWindow]): a frame-centred crop of a tall portrait
    // cut the head off, so the eye-anchored pose presets found no landmarks and honestly drew
    // nothing. Tile + detection bitmap + pose all derive from the SAME window, so the
    // normalized landmark space still matches the drawn tile exactly. Body presets only - the
    // video/photo tiles keep their established frame-centred framing byte-for-byte.
    val windowed = if (isBody) personWindow(sourceKey, source.bitmap!!) else source.bitmap!!
    var tile = prepareTile(windowed)
    var pose = if (definition.poseOverlay != null) detectPoseCached(sourceKey, windowed) else null

    // Probe pass: two frames 1.5 s apart measure (a) whether the effect VISIBLY renders on this
    // frame and (b) whether it changes over time. Deterministic in t (same maths as preview/export).
    var probe = Gl.draw(context, definition, intensity, tile, pose, PROBE_TIMES_MS, sourceKey) ?: return null

    // Body presets need a PERSON on the frame (mask / pose). No visible effect → retry once on
    // the bundled person frame before giving up.
    if (isBody && probe.all { it.meanDiffAgainst(tile) <= VISIBILITY_MEAN_DIFF_THRESHOLD }) {
      personFrame(context)?.let { person ->
        sourceKey = PERSON_SOURCE_KEY
        val personWindowed = personWindow(sourceKey, person)
        tile = prepareTile(personWindowed)
        pose = if (definition.poseOverlay != null) detectPoseCached(sourceKey, personWindowed) else null
        probe = Gl.draw(context, definition, intensity, tile, pose, PROBE_TIMES_MS, sourceKey) ?: return null
      }
    }
    if (probe.all { it.meanDiffAgainst(tile) <= VISIBILITY_MEAN_DIFF_THRESHOLD }) {
      Log.i(TAG, "Thumbnail for ${definition.id} renders no visible change; keeping the icon fallback")
      return null
    }
    // A composite that lost the source picture (device GL hiccup → uniform black readback) must
    // not become a card: the mean-diff visibility check alone cannot tell it apart from a real
    // dark effect, because black-vs-photo is itself a huge diff. Blank output = failure.
    if (probe.any { it.isBlankFrame() }) {
      Log.w(TAG, "Thumbnail for ${definition.id} came back blank (GL produced no picture); keeping the fallback")
      return null
    }

    // Body presets are animated by design (uTime / nowUs drive the drawing). Video/Photo GPU
    // effects are measured: two probe frames differing means the preset is genuinely time-animated.
    val animated = isBody ||
      (probe.size == 2 && probe[0].meanDiffAgainst(probe[1]) > ANIMATION_MEAN_DIFF_THRESHOLD)

    val bitmaps: List<Bitmap> = if (!animated) {
      listOf(probe[0])
    } else {
      // Full deterministic ~3s loop over the exact window the committed effect plays over,
      // sampled at the device's capability fps (8 fps normal, 4 fps low-RAM).
      val count = animatedFrameCountFor(fps)
      val times = (0 until count).map { it * (ANIMATED_SPAN_MS / count) }
      val frames = Gl.draw(context, definition, intensity, tile, pose, times, sourceKey) ?: return null
      if (frames.size != times.size) return null
      // The loop is rendered by the same session that just passed the probe guard, but a GL
      // failure can blank LATER frames — one black frame mid-loop flashes on the card. Validate
      // every frame before it is committed to the cache.
      if (frames.any { it.isBlankFrame() }) {
        Log.w(TAG, "Thumbnail loop for ${definition.id} contains blank frames; keeping the fallback")
        return null
      }
      frames
    }
    val files = Store.encodeAndCommit(context, cacheKey(definition, sourceKey, fps), definition.id, animated, fps, bitmaps)
      ?: return null
    return RenderedThumb(animated, if (animated) fps else 0, files, TILE_W, TILE_H)
  }

  private fun cacheKey(definition: MasterEffectDefinition, sourceKey: String, fps: Int): String = sha1(
    "v$ENGINE_VERSION|${definition.id}|${definition.effectType ?: "-"}|${definition.defaultIntensity}|" +
      definition.defaultColorArgb.toString(16) + "|$sourceKey|${TILE_W}x${TILE_H}|fps$fps"
  )

  /** Person frame fallback: a real frame from the supplied portrait reference, person centred. */
  private fun personFrame(context: Context): Bitmap? = try {
    BitmapFactory.decodeResource(context.resources, com.example.R.drawable.preset_thumb_01)
  } catch (t: Throwable) {
    Log.w(TAG, "Bundled person frame unavailable: ${t.message}")
    null
  }

  /** Center-crops to the 3:4 tile aspect and scales to [TILE_W]x[TILE_H]. */
  private fun prepareTile(source: Bitmap): Bitmap = cropScaleTo(source, TILE_W, TILE_H)

  /**
   * The 3:4 window of [source] the tile and the detection bitmap are prepared from, centred on
   * the detected PERSON instead of the frame centre when a person is present. A frame-centred
   * crop of a tall portrait removed the top of the frame - exactly where the face was - so the
   * eye-anchored pose presets (Flame Eyes / Lightning Eyes) found no landmarks above the
   * likelihood gate and the pipeline honestly refused to fake a thumbnail (device log:
   * "body_flame_eyes renders no visible change"). The window is derived from the same pooled
   * BlazePose detector the pipeline already uses; with no detectable person the frame-centred
   * window of the old behaviour is kept, so nothing changes for person-less sources.
   */
  @Volatile private var windowMemo: Pair<String, Bitmap>? = null

  private fun personWindow(sourceKey: String, source: Bitmap): Bitmap {
    windowMemo?.let { (k, v) -> if (k == sourceKey) return v }
    val window = computePersonWindow(source)
    windowMemo = sourceKey to window
    return window
  }

  private fun computePersonWindow(source: Bitmap): Bitmap {
    val pose = detectPose(source) ?: return source
    val xs = listOfNotNull(
      pose.leftEye, pose.rightEye, pose.nose,
      pose.leftShoulder, pose.rightShoulder, pose.leftHip, pose.rightHip,
    ).map { it.x * source.width }
    val ys = listOfNotNull(
      pose.leftEye, pose.rightEye, pose.nose,
      pose.leftShoulder, pose.rightShoulder, pose.leftHip, pose.rightHip,
    ).map { it.y * source.height }
    if (xs.isEmpty() || ys.isEmpty()) return source
    val cx = (xs.min() + xs.max()) / 2f
    val cy = (ys.min() + ys.max()) / 2f
    val targetAspect = TILE_W.toFloat() / TILE_H.toFloat()
    var cropW = source.width.toFloat()
    var cropH = cropW / targetAspect
    if (cropH > source.height) {
      cropH = source.height.toFloat()
      cropW = (cropH * targetAspect).coerceAtMost(source.width.toFloat())
    }
    if (cropW >= source.width && cropH >= source.height) return source
    val x = (cx - cropW / 2f).coerceIn(0f, source.width - cropW)
    val y = (cy - cropH / 2f).coerceIn(0f, source.height - cropH)
    return Bitmap.createBitmap(source, x.toInt(), y.toInt(), cropW.toInt(), cropH.toInt())
  }

  /**
   * Pose detection runs on this resolution instead of the raw tile: BlazePose landmark
   * likelihood degrades badly on the tiny 216x288 tile (the EYES were the first to fall under
   * the 0.35 gate on device — flame/lightning-eyes then honestly drew nothing and every retry
   * frame failed the same way). The 540x720 version shows the EXACT same center-crop, so the
   * normalized coordinates stay valid for the tile while the detector sees real detail.
   */
  private const val DETECT_W = 540
  private const val DETECT_H = 720

  private fun prepareDetection(source: Bitmap): Bitmap = cropScaleTo(source, DETECT_W, DETECT_H)

  private fun cropScaleTo(source: Bitmap, outW: Int, outH: Int): Bitmap {
    val targetAspect = outW.toFloat() / outH.toFloat()
    val srcAspect = source.width.toFloat() / source.height.toFloat()
    val cropW: Int
    val cropH: Int
    if (srcAspect > targetAspect) {
      cropH = source.height
      cropW = (source.height * targetAspect).toInt().coerceAtMost(source.width)
    } else {
      cropW = source.width
      cropH = (source.width / targetAspect).toInt().coerceAtMost(source.height)
    }
    val x = ((source.width - cropW) / 2).coerceAtLeast(0)
    val y = ((source.height - cropH) / 2).coerceAtLeast(0)
    val cropped = Bitmap.createBitmap(source, x, y, cropW, cropH)
    return if (cropped.width == outW && cropped.height == outH) {
      cropped
    } else {
      Bitmap.createScaledBitmap(cropped, outW, outH, true).also {
        if (it !== cropped) cropped.recycle()
      }
    }
  }

  /**
   * One-shot BlazePose detection mirroring [com.example.engine.effects.ClipBodyTracker]'s
   * joint extraction exactly (same pooled detector, same likelihood gate, same BodyPose mapping),
   * run on the [prepareDetection] resolution of the SOURCE picture — never on the raw 216x288
   * tile, whose landmark likelihood drops below the gate on device (eyes first). Memoized per
   * source key: every pose preset re-detected the SAME picture before (5 detections per
   * gallery open); the pose depends only on the picture.
   */
  @Volatile private var poseMemo: Pair<String, BodyPose?>? = null

  private fun detectPoseCached(sourceKey: String, source: Bitmap): BodyPose? {
    poseMemo?.let { (k, v) -> if (k == sourceKey) return v }
    val detection = prepareDetection(source)
    val pose = detectPose(detection)
    detection.recycle()
    poseMemo = sourceKey to pose
    return pose
  }

  private fun detectPose(tile: Bitmap): BodyPose? = try {
    val w = tile.width.coerceAtLeast(1).toFloat()
    val h = tile.height.coerceAtLeast(1).toFloat()
    val pose = Tasks.await(
      MlKitDetectorPool.poseDetector().process(InputImage.fromBitmap(tile, 0)),
      8, TimeUnit.SECONDS
    )
    val joints = arrayOfNulls<Vec2>(15)
    fun joint(slot: Int, type: Int) {
      val lm = pose.getPoseLandmark(type) ?: return
      if (lm.inFrameLikelihood < 0.35f) return
      joints[slot] = Vec2(lm.position.x / w, lm.position.y / h)
    }
    joint(0, PoseLandmark.LEFT_SHOULDER)
    joint(1, PoseLandmark.RIGHT_SHOULDER)
    joint(2, PoseLandmark.LEFT_HIP)
    joint(3, PoseLandmark.RIGHT_HIP)
    joint(4, PoseLandmark.LEFT_KNEE)
    joint(5, PoseLandmark.RIGHT_KNEE)
    joint(6, PoseLandmark.LEFT_ANKLE)
    joint(7, PoseLandmark.RIGHT_ANKLE)
    joint(8, PoseLandmark.LEFT_ELBOW)
    joint(9, PoseLandmark.RIGHT_ELBOW)
    joint(10, PoseLandmark.LEFT_WRIST)
    joint(11, PoseLandmark.RIGHT_WRIST)
    joint(12, PoseLandmark.NOSE)
    joint(13, PoseLandmark.LEFT_EYE)
    joint(14, PoseLandmark.RIGHT_EYE)
    val present = joints.take(8).count { it != null }
    if (present == 0) null else BodyPose(
      leftShoulder = joints[0], rightShoulder = joints[1],
      leftHip = joints[2], rightHip = joints[3],
      leftKnee = joints[4], rightKnee = joints[5],
      leftAnkle = joints[6], rightAnkle = joints[7],
      confidence = present / 8f,
      leftElbow = joints[8], rightElbow = joints[9],
      leftWrist = joints[10], rightWrist = joints[11],
      nose = joints[12], leftEye = joints[13], rightEye = joints[14],
    )
  } catch (t: Throwable) {
    Log.w(TAG, "Thumbnail pose detection failed: ${t.message}")
    null
  }

  private fun Bitmap.meanDiffAgainst(other: Bitmap): Float {
    if (width != other.width || height != other.height) return Float.MAX_VALUE
    val a = IntArray(width * height)
    val b = IntArray(width * height)
    getPixels(a, 0, width, 0, 0, width, height)
    other.getPixels(b, 0, width, 0, 0, width, height)
    var total = 0L
    for (i in a.indices) {
      total += kotlin.math.abs(((a[i] shr 16) and 0xFF) - ((b[i] shr 16) and 0xFF))
      total += kotlin.math.abs(((a[i] shr 8) and 0xFF) - ((b[i] shr 8) and 0xFF))
      total += kotlin.math.abs((a[i] and 0xFF) - (b[i] and 0xFF))
    }
    return total.toFloat() / (a.size * 3f)
  }

  private fun sha1(s: String): String =
    MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

  // -------------------------------------------------------------------------------------------
  // GL worker — ONE warm EGL context + renderer instance reused across every thumbnail
  // -------------------------------------------------------------------------------------------

  private class GlSession(context: Context) : Closeable {
    val core = EglCore(null, EglCore.FLAG_TRY_GLES3)
    val surface = OffscreenSurface(core, TILE_W, TILE_H)
    val appContext: Context = context.applicationContext

    /**
     * The renderer's shaders MUST be compiled with this session's EGL context already current.
     * As a property initializer, `initGl()` used to run BEFORE the `init { makeCurrent() }`
     * block — shader compilation executed with no current context, every program came back 0,
     * and `isInitialized` latched the failure forever, so every thumbnail rendered black (the
     * device log showed initGl failing right before the session's first eglMakeCurrent). The
     * ordering here is therefore load-bearing: makeCurrent FIRST, then initGl — and a session
     * whose programs did not compile tears itself down instead of serving black frames.
     */
    val renderer: GpuCompositionRenderer =
      createReadyRenderer(context.applicationContext, surface, core)

    override fun close() {
      try { renderer.release() } catch (_: Throwable) {}
      try { surface.release() } catch (_: Throwable) {}
      try { core.release() } catch (_: Throwable) {}
    }
  }

  /** Builds the renderer with the session's context CURRENT, failing loudly (and cleanly) otherwise. */
  private fun createReadyRenderer(
    appContext: Context,
    surface: OffscreenSurface,
    core: EglCore,
  ): GpuCompositionRenderer {
    val renderer = GpuCompositionRenderer(appContext)
    try {
      surface.makeCurrent()
      renderer.initGl()
      check(renderer.glProgramsReady) {
        "EffectThumbnailPipeline GL session: shader programs failed to compile on this context"
      }
      return renderer
    } catch (t: Throwable) {
      runCatching { renderer.release() }
      runCatching { surface.release() }
      runCatching { core.release() }
      throw t
    }
  }

  /** Warm GL session; lives on the single worker thread only. Recreated after any failure. */
  private var glSession: GlSession? = null

  private object Gl {

    /** Overlay kinds whose canvas stage paints from MOVEMENT history (the fading trail of the
     *  tracked anchor) instead of painting at the detected landmarks. A thumbnail is ONE still
     *  frame, so the pipeline has no tracker history - without a synthesized one these presets
     *  honestly drew nothing and the gallery fell back to the reference image
     *  ("body_streamer_stroke rendered nothing"). */
    private val TRAIL_OVERLAY_KINDS = setOf(
      com.example.engine.effects.master.BodyPoseOverlayKind.STREAMER_STROKE,
      com.example.engine.effects.master.BodyPoseOverlayKind.POSE_TRAIL,
      com.example.engine.effects.master.BodyPoseOverlayKind.PARTICLE_TRAIL,
    )

    /**
     * Deterministic movement history for the trail overlays: the REAL detected pose's trail
     * anchor walks a small arc (5% of the frame) sampled across the trail window, phase driven
     * by [nowUs] so the animated card loop waves the ribbon. The trail stage reads ONLY the
     * trail anchor from each history pose (the wrists override below just moves that anchor);
     * every other joint stays the detected one and a pose without any anchor still draws
     * nothing - landmarks are never invented.
     */
    private fun synthesizedTrailHistory(pose: BodyPose, nowUs: Long): List<Pair<Long, BodyPose>> {
      val anchor = com.example.engine.effects.master.BodyPoseOverlaySpec.trailAnchor(pose)
        ?: return emptyList()
      val windowUs = com.example.engine.effects.master.BodyPoseOverlaySpec.TRAIL_WINDOW_US
      val stepUs = (windowUs / 6).coerceAtLeast(1L)
      val phase0 = nowUs / 700_000_000f
      return (0 until 6).map { i ->
        val tUs = nowUs - (5 - i) * stepUs
        val phase = phase0 + i * 0.55f
        val ax = (anchor.x + 0.05f * kotlin.math.cos(phase)).coerceIn(0.02f, 0.98f)
        val ay = (anchor.y + 0.04f * kotlin.math.sin(phase * 1.3f)).coerceIn(0.02f, 0.98f)
        tUs to pose.copy(leftWrist = Vec2(ax, ay), rightWrist = Vec2(ax, ay))
      }
    }

    /**
     * Renders the effect at each [timesMs] through the REAL [GpuCompositionRenderer]. The tile is
     * uploaded as a plain 2D texture (isMainOes = false) and wrapped in a synthetic ComposedFrame
     * whose activeEffects carry the preset — every stage the main preview runs (post-process
     * shaders with the deterministic uTime clock, procedural overlays, motion transforms, and body
     * mask FX over a REAL person mask via blocking inference) executes identically here.
     */
    fun draw(
      context: Context,
      definition: MasterEffectDefinition,
      intensity: Float,
      tile: Bitmap,
      pose: BodyPose?,
      timesMs: List<Long>,
      sourceKey: String,
    ): List<Bitmap>? {
      val session = try {
        glSession ?: GlSession(context).also { glSession = it }
      } catch (t: Throwable) {
        Log.w(TAG, "EGL session creation failed: ${t.message}")
        return null
      }
      var textureId = 0
      return try {
        session.surface.makeCurrent()
        if (definition.maskMode != null) {
          // Body mask FX need the bundled person-segmentation model warmed before the blocking
          // (deterministic) inference inside the renderer runs.
          runCatching { com.example.engine.ai.cutout.SubjectMaskWorker.ensureProbed(session.appContext) }
        }
        textureId = uploadTile(tile)
        timesMs.map { t ->
          val frame = syntheticFrame(definition, intensity, t, thumbnailClipId(sourceKey))
          val report = session.renderer.render(
            frame = frame,
            mainTextureId = textureId,
            isMainOes = false,
            viewportWidth = TILE_W,
            viewportHeight = TILE_H,
            deterministicMasks = true,
            // The tile is ONE static picture for the whole loop: the person mask is a function
            // of the PICTURE, not of the effect's time phase. Pinning the mask key means the
            // FIRST frame analyses the mask once and every later frame (and every later preset
            // on the same source, via the shared per-source clip slot) is an exact cache hit.
            // Without this, blocking export-cadence masks re-segmented once per 200 ms bucket —
            // ~13 synchronous inferences per mask preset, ~65 per gallery open, all serialized
            // on one worker: the "cards take 4-5 minutes to load" report. uTime still advances
            // per frame, so the animation is unchanged.
            maskFrameKeyUs = 0L,
          )
          if (report.drewNothing) {
            // The composite carried no picture, so the framebuffer keeps its cleared (black)
            // content. Treating that readback as a render used to be the root cause of the
            // gallery's blank black cards — a thumbnail must fail honestly instead.
            Log.w(TAG, "Thumbnail composite drew nothing for ${definition.id}: ${report.describe()}")
            return null
          }
          val bitmap = readBackBitmap()
          if (definition.poseOverlay != null && pose != null) {
            // Pose presets draw with the SAME software canvas the compositor's pose pass uses.
            // The GL pipeline reads poses from the process-global tracker (absent here), so the
            // thumbnail supplies the locally detected pose — a missing pose draws nothing, never
            // invented landmarks.
            val canvas = Canvas(bitmap)
            val placement = FaceWarpMapper.Placement.forClip(
              viewportWidth = TILE_W, viewportHeight = TILE_H,
              rawWidth = TILE_W, rawHeight = TILE_H,
              naturalRotation = 0, userRotation = 0,
              flipHorizontal = false, flipVertical = false,
              cropScale = 1f, cropOffsetX = 0f, cropOffsetY = 0f,
            )
            val draw = BodyPoseCanvasStage.Draw(
              kind = definition.poseOverlay,
              colorArgb = definition.defaultColorArgb,
              intensity = intensity,
              pose = pose,
              history = if (definition.poseOverlay in TRAIL_OVERLAY_KINDS) {
                synthesizedTrailHistory(pose, t * 1000L)
              } else emptyList(),
              nowUs = t * 1000L,
              placement = placement,
              // Gate parity with the preview: the compositor resolves the per-kind gate through
              // BodyPoseOverlaySpec.confidenceGate (eyes need an eye landmark, torso overlays
              // need both shoulders, cropped framings get the 0.25 fallback). A fixed 0.35 here
              // made eye presets draw in the gallery under a gate the preview never applied —
              // and a null production gate (no credible anchor) must skip the draw, not fall
              // back to a looser fixed threshold.
              confidenceGate = com.example.engine.effects.master.BodyPoseOverlaySpec
                .confidenceGate(definition.poseOverlay, pose) ?: return null,
            )
            BodyPoseCanvasStage().render(canvas, listOf(draw), TILE_W, TILE_H)
          }
          bitmap
        }
      } catch (t: Throwable) {
        Log.w(TAG, "GL thumbnail draw failed for ${definition.id}: ${t.message}", t)
        // A broken EGL context must not poison the next request: drop the session entirely.
        runCatching { glSession?.close() }
        glSession = null
        null
      } finally {
        if (textureId != 0) runCatching { GLES20.glDeleteTextures(1, intArrayOf(textureId), 0) }
      }
    }

    private fun uploadTile(tile: Bitmap): Int {
      val ids = IntArray(1)
      GLES20.glGenTextures(1, ids, 0)
      GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
      GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
      GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
      GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
      GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
      GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, tile, 0)
      return ids[0]
    }

    private fun syntheticFrame(
      definition: MasterEffectDefinition,
      intensity: Float,
      timeMs: Long,
      clipId: String,
    ): ComposedFrame {
      val clip = VideoClip(
        id = clipId,
        name = "effect-thumbnail",
        isVideo = true,
        timelineStartMs = 0L,
        durationMs = ANIMATED_SPAN_MS,
        sourceStartMs = 0L,
        sourceEndMs = ANIMATED_SPAN_MS,
        width = TILE_W,
        height = TILE_H,
        naturalRotation = 0,
        rotationDegrees = 0,
      )
      val effectType = definition.effectType
      val effects = if (effectType != null) {
        val effectClip = EffectClip(
          effectType = effectType,
          timelineStartMs = 0L,
          durationMs = ANIMATED_SPAN_MS,
          intensity = intensity.coerceIn(0f, 1f),
          customName = definition.displayName,
          effectCategory = definition.category.name,
          targetClipId = clipId,
          colorArgb = definition.defaultColorArgb,
        )
        listOf(
          ComposedEffect(
            clip = effectClip,
            effectType = effectType,
            intensity = intensity.coerceIn(0f, 1f),
            timeInEffectMs = timeMs,
            progress = (timeMs.toFloat() / ANIMATED_SPAN_MS).coerceIn(0f, 1f)
          )
        )
      } else emptyList()
      val matrix = ColorMatrix()
      return ComposedFrame(
        timelinePosMs = timeMs,
        activeClip = clip,
        clipSourcePosMs = timeMs,
        activeOverlays = emptyList(),
        activeTexts = emptyList(),
        activeStickers = emptyList(),
        activeTransition = null,
        activeEffects = effects,
        colorMatrix = matrix,
        colorFilter = ColorMatrixColorFilter(matrix),
      )
    }

    /** glReadPixels -> Bitmap with the Y-flip (GL rows are bottom-up, Bitmap rows top-down). */
    private fun readBackBitmap(): Bitmap {
      val buf = ByteBuffer.allocateDirect(TILE_W * TILE_H * 4).order(ByteOrder.nativeOrder())
      GLES20.glReadPixels(0, 0, TILE_W, TILE_H, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
      // A failed readback silently yields an untouched (black) buffer; surface the error instead
      // of letting an empty picture pose as a rendered frame.
      val err = GLES20.glGetError()
      if (err != GLES20.GL_NO_ERROR) {
        throw IllegalStateException("glReadPixels failed: 0x${Integer.toHexString(err)}")
      }
      buf.rewind()
      val out = Bitmap.createBitmap(TILE_W, TILE_H, Bitmap.Config.ARGB_8888)
      val pixels = IntArray(TILE_W * TILE_H)
      for (y in 0 until TILE_H) {
        val row = TILE_H - 1 - y
        for (x in 0 until TILE_W) {
          val i = (row * TILE_W + x) * 4
          val r = buf.get(i).toInt() and 0xFF
          val g = buf.get(i + 1).toInt() and 0xFF
          val b = buf.get(i + 2).toInt() and 0xFF
          pixels[y * TILE_W + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
      }
      out.setPixels(pixels, 0, TILE_W, 0, 0, TILE_W, TILE_H)
      return out
    }

    const val THUMB_CLIP_ID = "effect_thumb_clip"

    /**
     * Per-source synthetic clip id. The renderer keys its subject-mask cache slots by clip id, so
     * a distinct id per SOURCE tile gives every source its own slot while ALL presets of the same
     * source share one slot — with the pinned [maskFrameKeyUs] = 0 the whole gallery pays ONE
     * segmentation per source picture instead of one per preset per bucket.
     */
    fun thumbnailClipId(sourceKey: String): String = "$THUMB_CLIP_ID|$sourceKey"
  }

  // -------------------------------------------------------------------------------------------
  // Disk store
  // -------------------------------------------------------------------------------------------

  /**
   * Disk cache: cacheDir/effect_thumbs/<sha1(key)>/ with meta.txt + f_%03d.jpg frames, written to
   * a staging directory first and atomically renamed (a crash can never leave a half entry that
   * reads as valid). Reads validate the FULL entry; any hole re-renders. Total size is bounded at
   * 64 MB with oldest-first eviction.
   */
  private object Store {
    private const val DIR = "effect_thumbs"
    private const val MAX_TOTAL_BYTES = 64L * 1024 * 1024
    private const val JPEG_QUALITY = 88

    private fun root(context: Context): File =
      File(context.applicationContext.cacheDir, DIR).apply { mkdirs() }

    fun load(context: Context, key: String): RenderedThumb? {
      val entry = File(root(context), key)
      val meta = readMeta(entry) ?: return null
      val files = ArrayList<File>(meta.frameCount)
      for (i in 0 until meta.frameCount) {
        val f = File(entry, "f_%03d.jpg".format(i))
        if (!f.exists() || f.length() == 0L) return null
        files.add(f)
      }
      // Cache self-heal: an entry rendered by a historically broken session (blank/black frames
      // once cached as "valid") is treated as a miss so it re-renders instead of showing black.
      val first = BitmapFactory.decodeFile(files[0].absolutePath) ?: return null
      val blank = first.isBlankFrame()
      first.recycle()
      if (blank) {
        Log.w(TAG, "Cached thumbnail entry $key is blank; re-rendering")
        entry.deleteRecursively()
        return null
      }
      return RenderedThumb(meta.animated, meta.fps, files, meta.width, meta.height)
    }

    fun save(context: Context, key: String, presetId: String, thumb: RenderedThumb) {
      try {
        val root = root(context)
        val staging = File(root, "$key.tmp").apply { mkdirs() }
        thumb.frameFiles.forEachIndexed { i, src ->
          src.copyTo(File(staging, "f_%03d.jpg".format(i)), overwrite = true)
        }
        File(staging, "meta.txt").writeText(
          listOf(
            "preset=$presetId",
            "animated=${thumb.animated}",
            "fps=${thumb.fps}",
            "count=${thumb.frameFiles.size}",
            "w=${thumb.width}",
            "h=${thumb.height}",
          ).joinToString("\n")
        )
        val final = File(root, key)
        final.deleteRecursively()
        if (!staging.renameTo(final)) staging.deleteRecursively()
        evictIfNeeded(root)
      } catch (t: Throwable) {
        Log.w(TAG, "Thumbnail cache write failed: ${t.message}")
      }
    }

    /** Encodes freshly rendered bitmaps and commits them to the cache; returns the final files. */
    fun encodeAndCommit(
      context: Context,
      key: String,
      presetId: String,
      animated: Boolean,
      fps: Int,
      frames: List<Bitmap>,
    ): List<File>? {
      return try {
        val root = root(context)
        val staging = File(root, "$key.tmp").apply { mkdirs() }
        frames.forEachIndexed { i, bmp ->
          val f = File(staging, "f_%03d.jpg".format(i))
          f.outputStream().use { out -> bmp.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out) }
        }
        File(staging, "meta.txt").writeText(
          listOf(
            "preset=$presetId",
            "animated=$animated",
            "fps=${if (animated) fps else 0}",
            "count=${frames.size}",
            "w=$TILE_W",
            "h=$TILE_H",
          ).joinToString("\n")
        )
        val final = File(root, key)
        final.deleteRecursively()
        if (!staging.renameTo(final)) {
          staging.deleteRecursively()
          return null
        }
        (0 until frames.size).map { File(final, "f_%03d.jpg".format(it)) }
      } catch (t: Throwable) {
        Log.w(TAG, "Thumbnail encode failed: ${t.message}")
        null
      }
    }

    fun clearAll(context: Context) {
      root(context).deleteRecursively()
    }

    private fun evictIfNeeded(root: File) {
      val entries = root.listFiles()?.filter { it.isDirectory } ?: return
      var total = entries.sumOf { it.walkBottomUp().filter(File::isFile).sumOf(File::length) }
      if (total <= MAX_TOTAL_BYTES) return
      for (entry in entries.sortedBy { it.lastModified() }) {
        if (total <= MAX_TOTAL_BYTES) return
        val size = entry.walkBottomUp().filter(File::isFile).sumOf(File::length)
        if (entry.deleteRecursively()) total -= size
      }
    }

    private fun readMeta(entryDir: File): Meta? {
      val f = File(entryDir, "meta.txt")
      if (!f.exists()) return null
      return try {
        val text = f.readText()
        val count = text.lineFirst("count")?.toIntOrNull() ?: return null
        Meta(
          presetId = text.lineFirst("preset") ?: return null,
          animated = text.lineFirst("animated") == "true",
          fps = text.lineFirst("fps")?.toIntOrNull() ?: 0,
          frameCount = count,
          width = text.lineFirst("w")?.toIntOrNull() ?: TILE_W,
          height = text.lineFirst("h")?.toIntOrNull() ?: TILE_H,
        )
      } catch (_: Throwable) {
        null
      }
    }

    private data class Meta(
      val presetId: String,
      val animated: Boolean,
      val fps: Int,
      val frameCount: Int,
      val width: Int,
      val height: Int,
    )

    private fun String.lineFirst(prefix: String): String? =
      lineSequence().firstOrNull { it.startsWith("$prefix=") }?.removePrefix("$prefix=")
  }
}
