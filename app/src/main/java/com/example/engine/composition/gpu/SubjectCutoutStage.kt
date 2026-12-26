package com.example.engine.composition.gpu

import android.opengl.GLES20
import android.util.Log
import com.ahstudio.face.gl.FullscreenQuad
import com.ahstudio.face.gl.GlUtil
import com.example.engine.ai.cutout.BgRemoveParams
import com.example.engine.ai.cutout.CutoutBrushCodec
import com.example.engine.ai.cutout.CutoutBrushStroke
import com.example.engine.ai.cutout.BgRemoveResolver
import com.example.engine.ai.cutout.ClipCutoutCanvas
import com.example.engine.ai.cutout.ClipCutoutMasks
import com.example.engine.ai.cutout.ClipCutoutRecord
import com.example.engine.ai.cutout.CutoutStatus
import com.example.engine.ai.cutout.MaskAnalysisCadence
import com.example.engine.ai.cutout.MaskMotionEstimator
import com.example.engine.ai.cutout.MaskTemporalFilter
import com.example.engine.ai.cutout.SubjectCutoutRegistry
import com.example.engine.ai.cutout.SubjectMaskPixels
import com.example.engine.ai.cutout.SubjectMaskFrameCache
import com.example.engine.ai.cutout.SubjectMaskResult
import com.example.engine.ai.cutout.SubjectMaskWorker
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Compositor stage that removes the background of a clip using on-device subject segmentation and
 * composites a real new background behind the extracted subject.
 *
 * How it stays light:
 *  - The clip's 2D texture is read back at <= [ANALYSIS_LONG_SIDE] px and segmented off the GL thread
 *    (ML Kit); the resulting mask lives in the texture's own UV space, so no placement maths is needed
 *    and keyframes / rotation / flips / overlays all line up automatically.
 *  - Masks are cached per timeline bucket (LRU), so scrubbing back over a range the user already
 *    played, or re-rendering an export, reuses the exact mask that was computed before instead of
 *    paying for the model again - and a seek lands on a mask of the RIGHT frame, not a stale one.
 *  - The final pass is a single full-screen shader: matte refinement (cut point, feather, expand /
 *    contract, hair recovery, edge decontamination) followed by
 *    `out = mix(background(uv), foreground, matte)`, where the background is a solid colour, a
 *    gradient, the blurred original, or an imported image / video drawn with its own
 *    fit / zoom / position / rotation / opacity.
 *  - Preview never blocks the GL thread. While a new mask is computed the latest one stays on
 *    screen, and during CONTINUOUS PLAYBACK the last mask is held even past its freshness window
 *    (a real device cannot segment every frame, so falling back to the raw frame made the removed
 *    background show again at every other point of the playback - the reported bug). A seek or a
 *    paused position still waits for its own mask instead of compositing another position's
 *    silhouette. Export ([blocking] = true) waits for the exact mask of each analysis window so
 *    output is deterministic.
 *
 * Strict pass-through (returns the input texture) when the clip has no cutout, the model is not
 * available, no mask exists yet (the first frames before the first analysis lands), or anything
 * fails. Must be used on the GL thread that owns the compositor.
 */
class SubjectCutoutStage {

  private data class CachedMask(val pixels: SubjectMaskPixels, val timeUs: Long)

  private class Slot {
    val out = GlFramebuffer()
    val read = GlFramebuffer()
    var readBuf: ByteBuffer? = null
    var maskTex = 0
    var maskWidth = 0
    var maskHeight = 0
    var hasMask = false
    var maskBucket = Long.MIN_VALUE
    /** Timeline time (us) the mask on the GPU belongs to; the freshness rule is expressed in time. */
    var maskKeyUs = Long.MIN_VALUE
    var lastAlpha: ByteArray? = null
    var epoch = -1

    /** Luma grid of the last ANALYSED frame, used to estimate the subject's displacement. */
    val lastLuma = AtomicReference<ByteArray?>(null)
    /**
     * Timeline time of the last analysed frame. Written by the mask worker and cleared by the GL
     * thread (epoch change / slot release), hence volatile: a torn 64-bit read would produce a
     * nonsense gap and with it a nonsense motion estimate.
     */
    @Volatile var lastLumaKeyUs = Long.MIN_VALUE
    /** Extrapolated uv displacement of the subject, per microsecond of timeline. */
    @Volatile var motionUvPerUs: FloatArray? = null
    /** Timeline time the motion estimate starts from (the mask's own frame). */
    @Volatile var motionKeyUs = Long.MIN_VALUE

    /** Masks already computed for this clip, keyed by timeline bucket (LRU, bounded). */
    val maskCache = object : LinkedHashMap<Long, CachedMask>(32, 0.75f, true) {
      override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, CachedMask>): Boolean =
        size > MASK_CACHE_MAX
    }

    /** User brush corrections rasterised to their own texture (R = restore, G = erase). */
    val brush = GlFramebuffer()
    var brushKey = ""
    var brushW = 0
    var brushH = 0

    // ---------------------------------------------------------------------------------------
    // PERSISTENT (clip-level) matte of a STILL IMAGE.
    //
    // A photo's subject is the same pixels for the whole clip, so its matte is produced once from
    // the SOURCE picture, stored in app storage and reused at every timeline position. Because the
    // matte lives in the picture's own UV space while the shader consumes a viewport-space mask, the
    // pass draws a "placeholder canvas" (the picture pre-multiplied by its matte, through the SAME
    // quad the compositor used) and feeds that to the one cut shader.
    // ---------------------------------------------------------------------------------------
    /** The persistent matte, resampled into viewport space (0 = none). */
    var clipMaskTex = 0
    var clipMaskWidth = 0
    var clipMaskHeight = 0
    /** True once [clipMaskTex] holds real matte bytes (as opposed to an allocated empty texture). */
    var hasClipMask = false
    /** Identity of the record + rect the bytes on the GPU were built for; a change re-uploads. */
    var clipMaskKey = ""
    /** The uploaded mask itself, so the cut pass can hand it to consumers without a re-read. */
    var clipMaskAlpha: ByteArray? = null
    /** Reusable scratch buffer for the viewport-resolution mask (never allocated per frame). */
    var clipMaskScratch: ByteArray? = null

    /**
     * A 1x1 fully-opaque texture for the COLOUR-KEY path. The shader never samples it (the matte
     * comes from the picture's own colours) but the sampler still has to be COMPLETE, or the driver
     * is free to return undefined values for the whole draw.
     */
    var keyMaskTex = 0

    var lastRequestNs = 0L
    /** Last time an external consumer (subject effects) asked for this clip's mask. */
    var lastEnsureNs = 0L
    val inFlight = AtomicBoolean(false)
    val pending = AtomicReference<SubjectMaskResult?>(null)
    var analysed = 0
    var cacheHits = 0

    /** Timeline key of the previously rendered frame; a forward frame step marks playback. */
    var lastStepKeyUs = Long.MIN_VALUE
    /** Wall-clock time of the last forward step; the playback hold lapses after the continuation window. */
    var lastStepAtNs = 0L
    /** Last 1/s-throttled diagnostic for the playback hold (grep tag BgRemoveHold). */
    var lastHoldLogAtNs = 0L
  }

  private val slots = HashMap<String, Slot>()
  private val quad = FullscreenQuad()
  private var copyProgram = 0
  private var cutProgram = 0
  private var disabled = false
  private var prunedEpoch = -1
  private var lastEpoch = Int.MIN_VALUE

  private val jobs = AtomicInteger(0)

  /**
   * Measured wall-clock cost of one segmentation, in microseconds (exponential moving average, set
   * by the worker threads). This is what makes the preview cadence adapt to the device: a phone that
   * needs 90 ms per mask is asked for one every ~225 ms instead of queueing work it cannot finish.
   */
  private val inferenceUs = AtomicLong(0L)

  /**
   * Measured interval between two rendered frames of the current playback, in microseconds of
   * TIMELINE time (the same base as [frameKeyUs]). Zero while paused or before two frames have been
   * seen, which the cadence policy treats as "unknown".
   *
   * Timeline time is the right base here because the stage is called once per rendered frame: "two
   * frames" is a request every second frame whatever the playback speed is, and the analysis itself
   * still runs off the GL thread.
   */
  @Volatile private var frameIntervalUs = 0L
  private var lastObservedKeyUs = Long.MIN_VALUE
  private val consecutiveFailures = AtomicInteger(0)

  // copy program handles
  private var cAPos = 0
  private var cTex = 0

  // cut program handles
  private var aPos = 0
  private var uTex = 0
  private var uMask = 0
  private var uMaskTexel = 0
  private var uTexel = 0
  private var uThreshold = 0
  private var uFeather = 0
  private var uExpand = 0
  private var uHair = 0
  private var uDecon = 0
  private var uMode = 0
  private var uBgColor = 0
  private var uBgColor2 = 0
  private var uBg = 0
  private var uBgTransform = 0
  private var uBgRotation = 0
  private var uBgOpacity = 0
  private var uBgBlur = 0
  private var uBgAvailable = 0
  private var uPremul = 0
  private var uBrush = 0
  private var uBrushOn = 0
  private var uMaskShift = 0
  // Colour-key uniforms (see CUT_FS): the matte is computed from the picture's own colours.
  private var uKeyEnabled = 0
  private var uKeyColor = 0
  private var uKeyTolerance = 0
  private var uKeySoftness = 0

  // brush rasterisation program
  private var brushProgram = 0
  private var bAPos = 0
  private var bPoints = 0
  private var bCount = 0
  private var bRadius = 0
  private var bAspect = 0
  private var bChannel = 0
  private var bHardness = 0

  /**
   * @param clipId clip whose texture [srcTex] holds (also keys the per-clip mask cache)
   * @param params the clip's cutout look, or null when the clip has no cutout
   * @param analysisAspect width / height of the texture CONTENT (not the viewport) so the analysis image is not stretched
   * @param analysisRotation clockwise degrees that turn the texture content upright (0 when already upright)
   * @param frameKeyUs time key of the frame (any monotonic time base; identical for identical frames)
   * @param blocking true on export: compute an exact mask for this frame before returning
   * @param isBaseLayer true for the main clip (the compositor draws it without blending, so colour is pre-multiplied)
   * @param bgTextureId the imported background picture for this frame (0 = none available)
   * @param bgWidth / [bgHeight] the background picture's own size (fit / zoom maths)
   */
  fun apply(
    clipId: String?,
    params: BgRemoveParams?,
    srcTex: Int,
    width: Int,
    height: Int,
    analysisAspect: Float,
    analysisRotation: Int,
    frameKeyUs: Long,
    blocking: Boolean,
    isBaseLayer: Boolean,
    bgTextureId: Int = 0,
    bgWidth: Int = 0,
    bgHeight: Int = 0,
    /**
     * CLIP-LEVEL matte of a still image (see [ClipCutoutRecord]). When set, the per-frame segmenter is
     * not used at all: the stored matte is applied to EVERY frame of the clip — any timeline position,
     * after trim/extend, after a reopen and in the export. Only the cut/refine/background shader is
     * shared with the per-frame path.
     */
    clipCutout: ClipCutoutRecord? = null,
    /**
     * The picture's placement on screen for THIS frame, as the affine that maps frame quad UV to
     * picture UV ([ClipCutoutMasks.placementOf]). The stored matte is resampled through it, so the
     * silhouette stays on the picture for any fit, scale, keyframe, rotation or mirror.
     */
    clipPlacement: FloatArray? = null,
  ): Int {
    if (disabled || clipId == null || params == null || srcTex <= 0 || width <= 0 || height <= 0) return srcTex
    // The colour-key path needs no model at all, so an unavailable segmenter must not switch it off.
    val modelUnavailable =
      SubjectCutoutRegistry.status.value == CutoutStatus.UNAVAILABLE && !SubjectMaskWorker.isAvailable
    val keyThisFrame = params.usesColorKey ||
      (params.method == BgRemoveParams.METHOD_AUTO && modelUnavailable)
    // Same bundled-model relaxation as ensureMask(): the stage's UNAVAILABLE latch must not
    // permanently disable background removal when the bundled offline model still works.
    if (modelUnavailable && !keyThisFrame) return srcTex

    val prevFbo = IntArray(1); GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, prevFbo, 0)
    val prevViewport = IntArray(4); GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, prevViewport, 0)
    val prevProgram = IntArray(1); GLES20.glGetIntegerv(GLES20.GL_CURRENT_PROGRAM, prevProgram, 0)
    val prevActive = IntArray(1); GLES20.glGetIntegerv(GLES20.GL_ACTIVE_TEXTURE, prevActive, 0)
    GLES20.glActiveTexture(GLES20.GL_TEXTURE3)
    val prevTex3 = IntArray(1); GLES20.glGetIntegerv(GLES20.GL_TEXTURE_BINDING_2D, prevTex3, 0)
    GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
    val prevTex2 = IntArray(1); GLES20.glGetIntegerv(GLES20.GL_TEXTURE_BINDING_2D, prevTex2, 0)
    GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
    val prevTex1 = IntArray(1); GLES20.glGetIntegerv(GLES20.GL_TEXTURE_BINDING_2D, prevTex1, 0)
    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    val prevTex0 = IntArray(1); GLES20.glGetIntegerv(GLES20.GL_TEXTURE_BINDING_2D, prevTex0, 0)
    val prevVao = GlEsCompat.currentVao()
    val prevArrayBuf = IntArray(1); GLES20.glGetIntegerv(GLES20.GL_ARRAY_BUFFER_BINDING, prevArrayBuf, 0)
    val blendWasOn = GLES20.glIsEnabled(GLES20.GL_BLEND)
    val depthWasOn = GLES20.glIsEnabled(GLES20.GL_DEPTH_TEST)
    val scissorWasOn = GLES20.glIsEnabled(GLES20.GL_SCISSOR_TEST)

    return try {
      ensureGl()
      // The passes feed their quad from client memory, which is only legal on the default VAO.
      GlEsCompat.bindVao(0)
      GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
      GLES20.glDisable(GLES20.GL_BLEND)
      GLES20.glDisable(GLES20.GL_DEPTH_TEST)
      GLES20.glDisable(GLES20.GL_SCISSOR_TEST)

      observeFrameInterval(frameKeyUs)
      val epoch = SubjectCutoutRegistry.epoch
      if (epoch != lastEpoch) {
        lastEpoch = epoch
        consecutiveFailures.set(0)
      }
      pruneSlots(epoch)

      val slot = slots.getOrPut(clipId) { Slot() }
      maintainSlotEpoch(slot, epoch, clipId)
      notePlaybackStep(slot, frameKeyUs)

      // ---- COLOUR-KEY path (no model, no stored matte) ---------------------------------------
      // The matte is a pure function of the picture's own pixels and the clip's key settings, both of
      // which are part of the clip. That makes it the same in the preview and the export, valid at
      // every timeline position, and instant to re-evaluate when a tolerance slider moves.
      if (keyThisFrame) {
        return applyColorKey(
          slot = slot,
          params = params,
          srcTex = srcTex,
          width = width,
          height = height,
          isBaseLayer = isBaseLayer,
          bgTextureId = bgTextureId,
          bgWidth = bgWidth,
          bgHeight = bgHeight,
        )
      }

      // ---- CLIP-LEVEL (still image) path ------------------------------------------------------
      // Nothing below this branch is position dependent: one stored matte is applied to the same
      // source picture for the whole clip. That is the fix for "the background comes back as soon as
      // the playhead moves / the clip is extended / the project is reopened".
      if (clipCutout != null) {
        return applyClipLevel(
          slot = slot,
          clipId = clipId,
          params = params,
          record = clipCutout,
          srcTex = srcTex,
          width = width,
          height = height,
          blocking = blocking,
          isBaseLayer = isBaseLayer,
          bgTextureId = bgTextureId,
          bgWidth = bgWidth,
          bgHeight = bgHeight,
          clipPlacement = clipPlacement,
        )
      }

      // 1+2. Pick up finished masks and make sure we have (or are getting) one for this frame.
      val bucket = maintainMask(slot, clipId, srcTex, analysisAspect, analysisRotation, frameKeyUs, blocking)
      val maskIsCurrent = if (blocking) slot.hasMask && slot.maskBucket == bucket else isFresh(slot, frameKeyUs)
      publishRetouchMask(clipId, slot, maskIsCurrent)

      // 3. Use the mask.
      //  - EXPORT must use the mask of THIS window (deterministic output).
      //  - PREVIEW keeps a CURRENT mask on screen, and — the reported bug — the removed
      //    background must never come back at any point of the PLAYBACK. A real device's
      //    single segmentation worker cannot produce a mask for every 16/33 ms frame, so the
      //    freshness window lapses on most frames of a played clip; the old policy answered
      //    that with the RAW frame, i.e. the background the user removed showed again
      //    everywhere except around the position the tool was used at. During continuous
      //    playback (rendered frames keep stepping forward) the LAST mask therefore stays
      //    composited — motion-compensated by [maskShiftUv] — until a fresher one lands.
      //  - A SEEK or a PAUSED position still waits for its own mask: holding across a jump
      //    would composite another position's silhouette (the "mask from another frame"
      //    defect), and a paused preview re-renders the same key without stepping, so the
      //    hold lapses after [MaskAnalysisCadence.PLAYBACK_CONTINUATION_WINDOW_NS].
      val fresh = blocking || isFresh(slot, frameKeyUs)
      val held = !blocking && !fresh && slot.hasMask && slot.maskTex != 0 &&
        MaskAnalysisCadence.inPlaybackContinuation(slot.lastStepAtNs, System.nanoTime())
      if (held && System.nanoTime() - slot.lastHoldLogAtNs > 1_000_000_000L) {
        slot.lastHoldLogAtNs = System.nanoTime()
        Log.i(
          TAG,
          "BgRemoveHold clip=$clipId t=${frameKeyUs / 1000}ms mask age=${(frameKeyUs - slot.maskKeyUs) / 1000}ms" +
            " held=true (playback continues; background stays removed until the fresh mask lands)"
        )
      }
      val usable = slot.hasMask && slot.maskTex != 0 && (fresh || held) &&
        (!blocking || slot.maskBucket == bucket)
      if (!usable) {
        srcTex
      } else {
        cut(
          slot, params, srcTex, width, height, isBaseLayer, bgTextureId, bgWidth, bgHeight,
          frameKeyUs, propagateMotion = !blocking
        )
        gatedCutOutput(slot, srcTex, "cut")
      }
    } catch (t: Throwable) {
      Log.e(TAG, "Background removal failed; passing frames through", t)
      srcTex
    } finally {
      GlEsCompat.bindVao(prevVao)
      GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, prevArrayBuf[0])
      GLES20.glUseProgram(prevProgram[0])
      GLES20.glActiveTexture(GLES20.GL_TEXTURE3)
      GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, prevTex3[0])
      GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
      GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, prevTex2[0])
      GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
      GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, prevTex1[0])
      GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
      GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, prevTex0[0])
      GLES20.glActiveTexture(prevActive[0])
      GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, prevFbo[0])
      GLES20.glViewport(prevViewport[0], prevViewport[1], prevViewport[2], prevViewport[3])
      if (blendWasOn) GLES20.glEnable(GLES20.GL_BLEND)
      if (depthWasOn) GLES20.glEnable(GLES20.GL_DEPTH_TEST)
      if (scissorWasOn) GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
    }
  }

  /**
   * Supplies the persisted matte bytes for a record. Wired once by the application
   * ([com.example.engine.ai.cutout.ClipCutoutRunner] owns the store), so the GL stage stays free of
   * project/URI knowledge and the export on a worker GL context reads exactly the same bytes as the
   * preview on the surface GL context.
   */
  @Volatile
  var clipMaskLoader: ((ClipCutoutRecord) -> ByteArray?)? = null

  // ---------------------------------------------------------------------------------------------
  // CLIP-LEVEL matte (persistent still-image background removal)
  // ---------------------------------------------------------------------------------------------

  /**
   * Applies the COLOUR-KEY matte to this frame.
   *
   * No model and no stored matte are involved: `CUT_FS` computes the matte from the picture's own
   * colours (`keyConfidence`), then runs exactly the same refinement (cut point, feather, expand,
   * hair, decontaminate, brush) and the same background compositing as the model path. That is what
   * keeps a logo, a line of type or a plain-white product photo inside the SAME pass, with the SAME
   * preview/export parity, instead of a second, divergent implementation.
   *
   * The mask texture is the 1x1 opaque placeholder because the shader does not sample it in key
   * mode - but the sampler must be complete. `slot.maskWidth/Height` are set to the frame size so
   * `uMaskTexel` (the expand/contract ring radius) is expressed in FRAME pixels, which is what the
   * ring needs when the matte is computed per pixel.
   */
  private fun applyColorKey(
    slot: Slot,
    params: BgRemoveParams,
    srcTex: Int,
    width: Int,
    height: Int,
    isBaseLayer: Boolean,
    bgTextureId: Int,
    bgWidth: Int,
    bgHeight: Int,
  ): Int {
    ensureGl()
    val keyTex = ensureKeyMaskTexture(slot)
    if (keyTex == 0) return srcTex
    val savedMaskTex = slot.maskTex
    val savedW = slot.maskWidth
    val savedH = slot.maskHeight
    val savedHas = slot.hasMask
    val savedBucket = slot.maskBucket
    val savedKey = slot.maskKeyUs
    val savedAlpha = slot.lastAlpha
    return try {
      slot.maskTex = keyTex
      slot.maskWidth = width
      slot.maskHeight = height
      slot.hasMask = true
      // The clip-level bucket disables motion compensation on the mask (there is no mask to move).
      slot.maskBucket = CLIP_LEVEL_BUCKET
      slot.maskKeyUs = CLIP_LEVEL_KEY_US
      slot.lastAlpha = null
      cut(
        slot = slot,
        p = params,
        srcTex = srcTex,
        width = width,
        height = height,
        isBaseLayer = isBaseLayer,
        bgTextureId = bgTextureId,
        bgWidth = bgWidth,
        bgHeight = bgHeight,
        frameKeyUs = CLIP_LEVEL_KEY_US,
        propagateMotion = false,
      )
      gatedCutOutput(slot, srcTex, "colorKey")
    } finally {
      slot.maskTex = savedMaskTex
      slot.maskWidth = savedW
      slot.maskHeight = savedH
      slot.hasMask = savedHas
      slot.maskBucket = savedBucket
      slot.maskKeyUs = savedKey
      slot.lastAlpha = savedAlpha
    }
  }

  /** Creates the 1x1 opaque placeholder once per slot (see [applyColorKey]). */
  private fun ensureKeyMaskTexture(slot: Slot): Int {
    if (slot.keyMaskTex != 0) return slot.keyMaskTex
    val ids = IntArray(1)
    GLES20.glGenTextures(1, ids, 0)
    slot.keyMaskTex = ids[0]
    if (slot.keyMaskTex == 0) return 0
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, slot.keyMaskTex)
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    val buffer = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
    buffer.put(byteArrayOf(-1, -1, -1, -1)) // 255,255,255,255
    buffer.position(0)
    GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
    GLES20.glTexImage2D(
      GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 1, 1, 0,
      GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buffer
    )
    GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 4)
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
    return slot.keyMaskTex
  }

  /**
   * Applies the clip's STORED matte to this frame.
   *
   * The stored matte describes the SOURCE picture, not the frame, so it is valid at every timeline
   * position by construction: [SubjectCutoutRegistry] hands the same record to every frame, and the
   * only per-frame work here is a table lookup of the mask texture (which is rebuilt only when the
   * record or the picture's on-screen rect changes).
   *
   * The picture rect comes from the matrix the compositor actually used for this frame, so the matte
   * follows fit / crop scale / keyframes / rotation / mirroring / transitions and even a moved or
   * resized clip exactly. The one cut shader then runs unchanged: matte refinement, brush, background
   * compositing and the premultiply contract are the same code the video path uses, which is what
   * keeps preview and export pixel-identical.
   *
   * Returns [srcTex] only when the stored matte cannot be used (not finished yet, or the file is
   * unreadable) — never for a frame after a matte existed, which is the "background came back" bug.
   */
  private fun applyClipLevel(
    slot: Slot,
    clipId: String,
    params: BgRemoveParams,
    record: ClipCutoutRecord,
    srcTex: Int,
    width: Int,
    height: Int,
    blocking: Boolean,
    isBaseLayer: Boolean,
    bgTextureId: Int,
    bgWidth: Int,
    bgHeight: Int,
    clipPlacement: FloatArray?,
  ): Int {
    ensureGl()
    GlEsCompat.bindVao(0)
    GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
    GLES20.glDisable(GLES20.GL_BLEND)
    GLES20.glDisable(GLES20.GL_DEPTH_TEST)
    GLES20.glDisable(GLES20.GL_SCISSOR_TEST)

    if (!ensureClipMask(slot, clipId, record, width, height, clipPlacement)) {
      if (blocking) Log.w(TAG, "Clip-level matte for $clipId is not usable yet; frame passes through")
      return srcTex
    }
    // cut() reads slot.maskTex / maskWidth / maskHeight / maskKeyUs; point them at the persistent
    // matte for this call and put the per-frame state back afterwards (the same slot also serves the
    // body-mask consumers, which use their own texture).
    val savedMaskTex = slot.maskTex
    val savedW = slot.maskWidth
    val savedH = slot.maskHeight
    val savedHas = slot.hasMask
    val savedBucket = slot.maskBucket
    val savedKey = slot.maskKeyUs
    val savedAlpha = slot.lastAlpha
    try {
      slot.maskTex = slot.clipMaskTex
      slot.maskWidth = slot.clipMaskWidth
      slot.maskHeight = slot.clipMaskHeight
      slot.hasMask = true
      slot.maskBucket = CLIP_LEVEL_BUCKET
      // The matte of a still picture never goes stale: pin its "frame" reference at the clip's own
      // picture so no freshness rule can expire it (there is none on this path in any case).
      slot.maskKeyUs = CLIP_LEVEL_KEY_US
      slot.lastAlpha = slot.clipMaskAlpha
      cut(
        slot = slot,
        p = params,
        srcTex = srcTex,
        width = width,
        height = height,
        isBaseLayer = isBaseLayer,
        bgTextureId = bgTextureId,
        bgWidth = bgWidth,
        bgHeight = bgHeight,
        frameKeyUs = CLIP_LEVEL_KEY_US,
        // A static picture has no subject motion to extrapolate; the export must also stay
        // deterministic, so the mask is never shifted.
        propagateMotion = false,
      )
      return gatedCutOutput(slot, srcTex, "cutExport")
    } finally {
      slot.maskTex = savedMaskTex
      slot.maskWidth = savedW
      slot.maskHeight = savedH
      slot.hasMask = savedHas
      slot.maskBucket = savedBucket
      slot.maskKeyUs = savedKey
      slot.lastAlpha = savedAlpha
    }
  }

  /**
   * Makes sure [slot]'s clip-level mask texture holds the viewport-space mask of [record],
   * resampling the stored bytes through the picture's on-screen rect ONLY when something changed
   * (a different record, a different rect, a resize). Uploading is therefore once per clip state,
   * not once per rendered frame — the cost that made this feature unusable before.
   */
  private fun ensureClipMask(
    slot: Slot,
    clipId: String,
    record: ClipCutoutRecord,
    width: Int,
    height: Int,
    clipPlacement: FloatArray?,
  ): Boolean {
    val maskSize = ClipCutoutCanvas.canvasSize(width, height, CLIP_MASK_MAX_LONG_SIDE)
    val mw = maskSize.first
    val mh = maskSize.second
    // The key is everything the resampled mask is a function of: the stored bytes' identity, the
    // output grid and the picture's placement. A different frame of the SAME clip with the same
    // placement therefore hits the cache — which is why a static picture costs no work per frame.
    val placementKey = clipPlacement?.joinToString(",") { String.format(java.util.Locale.US, "%.5f", it) } ?: "none"
    val key = "${record.matteFileName}|${record.byteLength}|${record.magic}|${mw}x$mh|$placementKey"
    if (slot.clipMaskTex != 0 && slot.clipMaskKey == key && slot.hasClipMask) return true
    val stored = clipMaskLoader?.invoke(record) ?: return false
    val bytes = ClipCutoutMasks.readMatteForViewport(
      alpha = stored,
      mw = record.analysisWidth,
      mh = record.analysisHeight,
      placement = clipPlacement,
      viewportWidth = mw,
      viewportHeight = mh,
      out = slot.clipMaskScratch,
    ) ?: return false
    slot.clipMaskScratch = bytes
    if (slot.clipMaskTex == 0) {
      val t = IntArray(1)
      GLES20.glGenTextures(1, t, 0)
      slot.clipMaskTex = t[0]
    }
    uploadMaskBytes(slot, bytes, mw, mh, CLIP_LEVEL_BUCKET, texOverride = slot.clipMaskTex)
    slot.clipMaskWidth = mw
    slot.clipMaskHeight = mh
    slot.clipMaskAlpha = bytes
    slot.hasClipMask = true
    slot.clipMaskKey = key
    publishWork(clipId, slot)
    return true
  }

  // ---------------------------------------------------------------------------------------------
  // Mask maintenance (shared by the cutout look and the subject-effect consumers)
  // ---------------------------------------------------------------------------------------------

  private fun maintainSlotEpoch(slot: Slot, epoch: Int, clipId: String) {
    if (slot.epoch == epoch) return
    SubjectMaskFrameCache.clearClip(clipId)
    slot.epoch = epoch
    slot.hasMask = false
    slot.maskBucket = Long.MIN_VALUE
    slot.maskKeyUs = Long.MIN_VALUE
    slot.lastAlpha = null
    slot.pending.set(null)
    // Motion from the previous epoch (or timeline position) means nothing here.
    slot.lastLuma.set(null)
    slot.lastLumaKeyUs = Long.MIN_VALUE
    slot.motionUvPerUs = null
    slot.motionKeyUs = Long.MIN_VALUE
    // The playback-hold chain belongs to the previous analysis contract as well.
    slot.lastStepKeyUs = Long.MIN_VALUE
    slot.lastStepAtNs = 0L
    // The mask cache is keyed by timeline bucket only; a different enable/disable set means a
    // different analysis contract, so it must not survive.
    slot.maskCache.clear()
    slot.analysed = 0
    slot.cacheHits = 0
  }

  /**
   * Picks up a finished worker result, then makes sure a mask exists for this frame's bucket
   * (blocking analysis on export, throttled async analysis on preview). Returns the bucket.
   */
  private fun maintainMask(
    slot: Slot,
    clipId: String,
    srcTex: Int,
    analysisAspect: Float,
    analysisRotation: Int,
    frameKeyUs: Long,
    blocking: Boolean
  ): Long {
    val epoch = slot.epoch
    // 1. Pick up a mask the worker finished since the last frame.
    slot.pending.getAndSet(null)?.let { r ->
      // A worker result is always a PREVIEW result (the export analyses inline), so it is blended.
      if (r.epoch == epoch) {
        uploadMask(slot, r.pixels, r.bucket, blocking = false, keyUs = r.keyUs)
        // The motion estimate belongs to the mask that was just installed. Extrapolating a NEWER
        // frame's motion from an OLDER mask would double-count the movement, so the pair is stored
        // together and is only used while this mask is the one on the GPU.
        slot.motionKeyUs = r.keyUs
        slot.motionUvPerUs = r.motionUvPerUs
      }
    }

    // 2. Make sure we have (or are getting) a mask for this frame.
    // Preview keys masks per frame (it analyses off the GL thread anyway); the export keys them by
    // a 200 ms window, because with `blocking = true` a per-frame key meant a synchronous readback
    // *and* a segmentation *for every frame* of the clip. See [MaskAnalysisCadence].
    val bucket = if (blocking) {
      if (cadenceLogged.compareAndSet(false, true)) {
        Log.i(
          TAG,
          "Export mask cadence: one segmentation per FRAME " +
            "(${MaskAnalysisCadence.EXPORT_WINDOW_US / 1000}ms window, analysis ${ANALYSIS_LONG_SIDE}px, on the GL thread)."
        )
      }
      MaskAnalysisCadence.exportBucketFor(frameKeyUs)
    } else {
      MaskAnalysisCadence.previewBucketFor(frameKeyUs)
    }

    // Cached mask for exactly this bucket: reuse it (no model run, no flicker on a re-render).
    val cached = slot.maskCache[bucket]
    if (cached != null && (!slot.hasMask || slot.maskBucket != bucket)) {
      slot.cacheHits++
      uploadCachedMask(slot, cached, bucket)
      publishWork(clipId, slot)
      return bucket
    }

    val exact = slot.hasMask && slot.maskBucket == bucket
    if (!exact) {
      if (blocking) {
        val bytes = readBack(slot, srcTex, analysisAspect)
        val dims = analysisSize(analysisAspect)
        val pixels = if (bytes != null) SubjectMaskWorker.analyse(bytes, dims.first, dims.second, analysisRotation) else null
        if (pixels != null) {
          consecutiveFailures.set(0)
          // No temporal blend on the export path: every exported frame is rendered once, so mixing
          // in the previous frame's mask would lag the subject by a frame for no flicker benefit.
          uploadMask(slot, pixels, bucket, blocking = true, keyUs = frameKeyUs)
          publishWork(clipId, slot)
        } else if (bytes == null) {
          // A GL readback error is NOT a model failure — without the distinction the latch
          // reported reason=null and the panel showed an unexplained red chip.
          SubjectMaskWorker.reportExternalFailure("Person-mask readback failed (GL error); retrying.")
          Log.w(TAG, "Blocking mask readback failed for clip=$clipId (GL error)")
          noteFailure()
        } else if (SubjectMaskWorker.lastFailureWasEmptyFrame) {
          consecutiveFailures.set(0)
        } else {
          noteFailure()
        }
      } else if (!slot.inFlight.get() && shouldRequestMask(slot, frameKeyUs)) {
        requestAsync(
          clipId, slot, srcTex, analysisAspect, analysisRotation, bucket, epoch, frameKeyUs
        )
      }
    }
    return bucket
  }

  /**
   * Records a forward frame step for [slot]'s playback-hold policy. Two rendered frames whose
   * timeline keys advanced by a frame interval mean continuous playback (the hold applies);
   * a pause (the same key re-rendered) or a seek (a jump) does not, and the hold lapses
   * [MaskAnalysisCadence.PLAYBACK_CONTINUATION_WINDOW_NS] after the last step.
   */
  private fun notePlaybackStep(slot: Slot, frameKeyUs: Long) {
    if (MaskAnalysisCadence.isPlaybackStep(slot.lastStepKeyUs, frameKeyUs)) {
      slot.lastStepAtNs = System.nanoTime()
    }
    slot.lastStepKeyUs = frameKeyUs
  }

  /**
   * Learns how fast the compositor is actually presenting frames. Only forward jumps of the timeline
   * count: a paused preview (the same key twice) or a seek (a huge jump) must not be mistaken for
   * the playback rate.
   */
  private fun observeFrameInterval(frameKeyUs: Long) {
    val prev = lastObservedKeyUs
    lastObservedKeyUs = frameKeyUs
    if (prev == Long.MIN_VALUE) return
    val delta = frameKeyUs - prev
    // 4..100 ms covers 10..250 fps; anything else is a seek/rewind, not a frame step.
    if (delta !in 4_000L..100_000L) return
    val measured = frameIntervalUs
    frameIntervalUs = if (measured == 0L) delta else (measured * 3L + delta) / 4L
  }

  /**
   * Current preview cadence: about one analysis per two rendered frames, but never faster than the
   * measured inference cost allows (see [MaskAnalysisCadence.adaptiveIntervalUs]).
   */
  private fun previewIntervalUs(): Long = MaskAnalysisCadence.adaptiveIntervalUs(
    frameIntervalUs = frameIntervalUs,
    inferenceUs = inferenceUs.get(),
  )

  /**
   * True when the preview should spend a segmentation on this frame right now.
   *
   * Two rules, in this order:
   *  1. **Latency first.** If the mask on the GPU is not usable for this position (first frame after
   *     a seek or scrub, or the hold window expired) the analysis starts IMMEDIATELY - the throttle
   *     only applies while a usable mask is already on screen. That is the difference the user sees
   *     after moving the playhead: one inference instead of up to one interval of dead time.
   *  2. **Then the adaptive cadence.** While a usable mask is displayed the next analysis waits for
   *     [previewIntervalUs], which follows the measured frame rate and inference cost.
   */
  private fun shouldRequestMask(slot: Slot, frameKeyUs: Long): Boolean {
    if (!isFresh(slot, frameKeyUs)) return true
    return System.nanoTime() - slot.lastRequestNs >= previewIntervalUs() * 1000L
  }

  /**
   * Mask displacement (uv) to apply for [frameKeyUs]: the subject's estimated motion extrapolated
   * over the age of the mask. Clamped in magnitude and in age, and always zero for the export.
   *
   * This is a translation estimate, not per-frame segmentation: it keeps the matte's EDGES roughly
   * on a subject that moves steadily, and it deliberately gives up (returns zero) rather than guess
   * when the estimate is stale, non-finite or absurdly large.
   */
  private fun maskShiftUv(slot: Slot, frameKeyUs: Long, propagate: Boolean): FloatArray {
    if (!propagate) return ZERO_UV
    // A clip-level matte belongs to a still picture: there is no subject motion to extrapolate, and
    // sliding it would move the silhouette off the pixels it was computed for.
    if (slot.maskBucket == CLIP_LEVEL_BUCKET) return ZERO_UV
    val motion = slot.motionUvPerUs ?: return ZERO_UV
    if (slot.motionKeyUs == Long.MIN_VALUE || !motion[0].isFinite() || !motion[1].isFinite()) {
      return ZERO_UV
    }
    val ageUs = frameKeyUs - slot.motionKeyUs
    if (ageUs <= 0L || ageUs > MOTION_PROPAGATION_US) return ZERO_UV
    val sx = motion[0] * ageUs
    val sy = motion[1] * ageUs
    return floatArrayOf(
      sx.coerceIn(-MAX_MASK_SHIFT_UV, MAX_MASK_SHIFT_UV),
      sy.coerceIn(-MAX_MASK_SHIFT_UV, MAX_MASK_SHIFT_UV),
    )
  }

  /** True when the mask on the GPU belongs to a frame close enough to [frameKeyUs] to be shown. */
  private fun isFresh(slot: Slot, frameKeyUs: Long): Boolean {
    if (slot.maskKeyUs == Long.MIN_VALUE) return false
    val holdUs = MaskAnalysisCadence.holdUs(previewIntervalUs())
    val age = frameKeyUs - slot.maskKeyUs
    return age in -holdUs..holdUs
  }

  /** Publishes only a current, valid matte so geometry warps never guess on the background. */
  private fun publishRetouchMask(clipId: String, slot: Slot, fresh: Boolean) {
    val alpha = slot.lastAlpha ?: return
    if (!slot.hasMask || !fresh || slot.maskKeyUs == Long.MIN_VALUE ||
      slot.maskWidth <= 0 || slot.maskHeight <= 0 || alpha.size < slot.maskWidth * slot.maskHeight
    ) return
    SubjectMaskFrameCache.put(
      clipId,
      slot.maskKeyUs,
      SubjectMaskPixels(slot.maskWidth, slot.maskHeight, alpha.copyOf(slot.maskWidth * slot.maskHeight)),
    )
  }

  private fun publishWork(clipId: String, slot: Slot) {
    SubjectCutoutRegistry.noteWork(clipId, slot.analysed, slot.cacheHits)
  }

  /**
   * Makes sure a subject mask exists for [clipId] WITHOUT applying any cut look, so the
   * subject-effect runtimes can sample it the same frame. Returns true when a usable mask
   * texture is available right now (export: exact for this frame; preview: recent enough).
   * Must be used on the GL thread that owns the compositor.
   */
  fun ensureMask(
    clipId: String,
    srcTex: Int,
    analysisAspect: Float,
    analysisRotation: Int,
    frameKeyUs: Long,
    blocking: Boolean
  ): Boolean {
    if (disabled || srcTex <= 0) return false
    // The stage's own failure latch only covers the feature when NO segmentation model exists at
    // all. The bundled offline selfie model ships in the APK and is availability-independent, so
    // a stale UNAVAILABLE from an unrelated earlier failure must not silently kill the subject
    // effects (the device-verified "probe says Available but ensureMask is always false" bug).
    if (SubjectCutoutRegistry.status.value == CutoutStatus.UNAVAILABLE && !SubjectMaskWorker.isAvailable) return false

    // maintainMask/readBack rebind FBOs, viewport, program and texture units; the compositor
    // calls this mid-pipeline (between the grade and the VFX stack), so every piece of state
    // the analysis touches must be restored before returning — same contract as apply().
    val prevFbo = IntArray(1); GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, prevFbo, 0)
    val prevViewport = IntArray(4); GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, prevViewport, 0)
    val prevProgram = IntArray(1); GLES20.glGetIntegerv(GLES20.GL_CURRENT_PROGRAM, prevProgram, 0)
    val prevActive = IntArray(1); GLES20.glGetIntegerv(GLES20.GL_ACTIVE_TEXTURE, prevActive, 0)
    GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
    val prevTex1 = IntArray(1); GLES20.glGetIntegerv(GLES20.GL_TEXTURE_BINDING_2D, prevTex1, 0)
    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    val prevTex0 = IntArray(1); GLES20.glGetIntegerv(GLES20.GL_TEXTURE_BINDING_2D, prevTex0, 0)
    val prevVao = GlEsCompat.currentVao()
    val prevArrayBuf = IntArray(1); GLES20.glGetIntegerv(GLES20.GL_ARRAY_BUFFER_BINDING, prevArrayBuf, 0)
    val blendWasOn = GLES20.glIsEnabled(GLES20.GL_BLEND)
    val depthWasOn = GLES20.glIsEnabled(GLES20.GL_DEPTH_TEST)
    val scissorWasOn = GLES20.glIsEnabled(GLES20.GL_SCISSOR_TEST)

    return try {
      val epoch = SubjectCutoutRegistry.epoch
      val slot = slots.getOrPut(clipId) { Slot() }
      maintainSlotEpoch(slot, epoch, clipId)
      slot.lastEnsureNs = System.nanoTime()
      // MUST build the GL programs before readBack: ensureMask can be the stage's FIRST user
      // (a body mask effect with no background-removal look active never runs apply(), which
      // was the only ensureGl() caller). With copyProgram == 0 the readback drew through
      // program 0 — the device tests measured the result as a 65 ms "no mask" or an empty
      // mask that silently no-opped every mask-based effect (export diff = 0.0).
      ensureGl()
      // The analysis passes feed their quad from client memory, which is only legal on the
      // default VAO — and the compositor calls this MID-PIPELINE, where a caller-bound VAO,
      // blend or scissor state silently corrupted the readback: every mask request failed
      // with a GL error and every subject-effect preset passed frames through with no
      // explanation (apply() already sanitizes exactly like this).
      GlEsCompat.bindVao(0)
      GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
      GLES20.glDisable(GLES20.GL_BLEND)
      GLES20.glDisable(GLES20.GL_DEPTH_TEST)
      GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
      // Feed the same playback bookkeeping apply() uses: the hold below must only cover frames
      // that keep stepping forward, and the analysis cadence adapts to the measured interval.
      observeFrameInterval(frameKeyUs)
      notePlaybackStep(slot, frameKeyUs)
      // Deterministic (blocking) consumers wait a bounded time for the model probe instead of
      // failing three buckets in a row and latching the stage UNAVAILABLE during start-up.
      if (blocking && !SubjectMaskWorker.isAvailable) {
        SubjectMaskWorker.awaitProbeVerified(timeoutMs = 10_000L)
      }
      val bucket = maintainMask(slot, clipId, srcTex, analysisAspect, analysisRotation, frameKeyUs, blocking)
      // PREVIEW verdict mirrors apply(): a fresh mask OR the playback-hold. During continuous
      // playback a single segmentation worker cannot produce a mask for every 16/33 ms frame,
      // so the freshness window lapses on most frames — without the hold, ensureMask answered
      // false for whole stretches of playback and every committed body-mask preset (glowing
      // double, hand drawn, electric border/burn, flash glassing) rendered NOTHING while the
      // track existed. Background removal keeps its mask composited with exactly this policy.
      val fresh = if (blocking) slot.maskBucket == bucket else isFresh(slot, frameKeyUs)
      val held = !blocking && !fresh && slot.hasMask && slot.maskTex != 0 &&
        MaskAnalysisCadence.inPlaybackContinuation(slot.lastStepAtNs, System.nanoTime())
      publishRetouchMask(clipId, slot, fresh || held)
      slot.hasMask && slot.maskTex != 0 && (fresh || held)
    } catch (t: Throwable) {
      Log.e(TAG, "Subject mask ensure failed; subject effects pass through this frame", t)
      false
    } finally {
      GlEsCompat.bindVao(prevVao)
      GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, prevArrayBuf[0])
      GLES20.glUseProgram(prevProgram[0])
      GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
      GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, prevTex1[0])
      GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
      GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, prevTex0[0])
      GLES20.glActiveTexture(prevActive[0])
      GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, prevFbo[0])
      GLES20.glViewport(prevViewport[0], prevViewport[1], prevViewport[2], prevViewport[3])
      if (blendWasOn) GLES20.glEnable(GLES20.GL_BLEND)
      if (depthWasOn) GLES20.glEnable(GLES20.GL_DEPTH_TEST)
      if (scissorWasOn) GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
    }
  }

  /** The current mask texture for [clipId], or 0. Only meaningful right after [ensureMask] returned true. */
  fun latestMaskTexture(clipId: String): Int = slots[clipId]?.maskTex ?: 0

  // ---------------------------------------------------------------------------------------------
  // Analysis
  // ---------------------------------------------------------------------------------------------

  private fun analysisSize(aspect: Float): Pair<Int, Int> {
    val a = if (aspect.isFinite() && aspect > 0.05f) aspect else 1f
    return if (a >= 1f) {
      Pair(ANALYSIS_LONG_SIDE, max(16, (ANALYSIS_LONG_SIDE / a).roundToInt()))
    } else {
      Pair(max(16, (ANALYSIS_LONG_SIDE * a).roundToInt()), ANALYSIS_LONG_SIDE)
    }
  }

  /** Draws [srcTex] into a small FBO and reads it back (RGBA, rows bottom-up). */
  private fun readBack(slot: Slot, srcTex: Int, aspect: Float): ByteArray? {
    val (aw, ah) = analysisSize(aspect)
    slot.read.setup(aw, ah)
    val needed = aw * ah * 4
    var buf = slot.readBuf
    if (buf == null || buf.capacity() != needed) {
      buf = ByteBuffer.allocateDirect(needed)
      slot.readBuf = buf
    }
    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, slot.read.getFboId())
    GLES20.glViewport(0, 0, aw, ah)
    GLES20.glUseProgram(copyProgram)
    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, srcTex)
    GLES20.glUniform1i(cTex, 0)
    quad.draw(cAPos)
    buf!!.clear()
    GLES20.glReadPixels(0, 0, aw, ah, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
    val glErr = GLES20.glGetError()
    if (glErr != GLES20.GL_NO_ERROR) {
      // Name the actual status code: a bare null here was indistinguishable from a model failure.
      Log.w(TAG, String.format("Mask readback failed: GL error 0x%x (%dx%d)", glErr, aw, ah))
      return null
    }
    val bytes = ByteArray(needed)
    buf.rewind()
    buf.get(bytes)
    return bytes
  }

  private fun requestAsync(
    clipId: String,
    slot: Slot,
    srcTex: Int,
    aspect: Float,
    rotation: Int,
    bucket: Long,
    epoch: Int,
    frameKeyUs: Long
  ) {
    val bytes = readBack(slot, srcTex, aspect)
    if (bytes == null) {
      // Silent-drop repair: the readback used to return with no log, no failure record and no
      // inFlight flag — during PLAYBACK the next frame retried naturally, but a PAUSED preview
      // had nothing left to trigger a retry, so the fresh mask never landed and the mask-based
      // effect stayed invisible with zero explanation. Count the strike with a real reason so
      // the latch (and its honest chip) can fire instead.
      Log.w(TAG, "Async mask readback failed for clip=$clipId (GL error)")
      SubjectMaskWorker.reportExternalFailure("Person-mask readback failed (GL error); retrying.")
      noteFailure()
      return
    }
    val (aw, ah) = analysisSize(aspect)
    slot.inFlight.set(true)
    slot.lastRequestNs = System.nanoTime()
    jobs.incrementAndGet()
    if (SubjectCutoutRegistry.status.value != CutoutStatus.UNAVAILABLE) {
      SubjectCutoutRegistry.setStatus(CutoutStatus.WORKING)
    }
    SubjectMaskWorker.submit(Runnable {
      val startedNs = System.nanoTime()
      try {
        // Motion between the two most recent analysed frames (translation only, bounded search):
        // the preview extrapolates it while this result is on screen.
        val luma = MaskMotionEstimator.luma(bytes, aw, ah)
        val prevLuma = slot.lastLuma.getAndSet(luma)
        val prevKeyUs = slot.lastLumaKeyUs
        val gapUs = frameKeyUs - prevKeyUs
        // A 90/270 rotation swaps the mask's axes, so a measured (dx, dy) would push the mask in the
        // wrong direction. Rotation is rare (portrait clips only) and the matte still updates, so the
        // estimate is simply not used there instead of being transformed into a guess.
        val axesAligned = rotation % 180 == 0
        val motionUvPerUs = if (axesAligned && prevLuma != null && gapUs > 0L) {
          MaskMotionEstimator.estimate(prevLuma, luma)?.let { cells ->
            val uv = MaskMotionEstimator.toUv(cells)
            floatArrayOf(uv[0] / gapUs, uv[1] / gapUs)
          }
        } else null
        slot.lastLumaKeyUs = frameKeyUs
        val pixels = SubjectMaskWorker.analyse(bytes, aw, ah, rotation)
        if (pixels != null) {
          consecutiveFailures.set(0)
          slot.pending.set(SubjectMaskResult(pixels, bucket, epoch, motionUvPerUs, frameKeyUs))
          SubjectCutoutRegistry.onMaskReady?.invoke(clipId)
          // A success proves the model WORKS: demote a stale UNAVAILABLE latch (a 3-strike from
          // an earlier transient storm) so the panels' red chip matches reality. Without this
          // the chip stayed red forever after one bad stretch — requestAsync refuses to publish
          // WORKING while UNAVAILABLE is latched, and only a clip-key-set change or the manual
          // Retry cleared it, even though masks had been rendering the whole time.
          if (SubjectCutoutRegistry.status.value == CutoutStatus.UNAVAILABLE && SubjectMaskWorker.isAvailable) {
            SubjectCutoutRegistry.setStatus(CutoutStatus.IDLE)
          }
        } else if (SubjectMaskWorker.lastFailureWasEmptyFrame) {
          // "No person on this frame" is a CORRECT model verdict, not a failure: it must not
          // accumulate toward the 3-strike UNAVAILABLE latch (the person can walk back into
          // frame), and the UI reports the condition through the person-presence channel.
          consecutiveFailures.set(0)
        } else {
          noteFailure()
        }
      } catch (t: Throwable) {
        Log.w(TAG, "Mask job failed", t)
        noteFailure()
      } finally {
        noteInferenceUs((System.nanoTime() - startedNs) / 1000L)
        slot.inFlight.set(false)
        if (jobs.decrementAndGet() <= 0 && SubjectCutoutRegistry.status.value == CutoutStatus.WORKING) {
          SubjectCutoutRegistry.setStatus(CutoutStatus.IDLE)
        }
      }
    })
  }

  /** EMA of the real segmentation cost; drives the adaptive preview cadence ([previewIntervalUs]). */
  private fun noteInferenceUs(measuredUs: Long) {
    if (measuredUs <= 0L) return
    while (true) {
      val current = inferenceUs.get()
      val next = if (current == 0L) measuredUs else (current * 3L + measuredUs) / 4L
      if (inferenceUs.compareAndSet(current, next)) return
    }
  }

  private fun noteFailure() {
    // While the startup probe is still Checking, analyse() returns null with "still
    // initializing" — three preview frames (~100ms apart) used to latch UNAVAILABLE before
    // the model had its first real chance. That state is not a failure: skip the strike.
    if (SubjectMaskWorker.isProbeChecking) return
    if (consecutiveFailures.incrementAndGet() >= MAX_FAILURES) {
      // Report the real reason (model missing, timeout, decode failure) so the panel can tell the user
      // what to do instead of only greying the switch out.
      SubjectCutoutRegistry.setStatus(CutoutStatus.UNAVAILABLE, SubjectMaskWorker.lastFailure)
    }
  }

  // ---------------------------------------------------------------------------------------------
  // GL
  // ---------------------------------------------------------------------------------------------

  private fun uploadMask(slot: Slot, raw: SubjectMaskPixels, bucket: Long, blocking: Boolean, keyUs: Long) {
    val previous = slot.lastAlpha
    // The blend gap is a TIME gap. The bucket arithmetic is the same unit, so converting it back
    // keeps the filter's own tuning (which is expressed in analysis steps) meaningful: two masks
    // closer than [BLEND_MAX_GAP_US] may be averaged, anything older must stand on its own.
    val gapUs = if (slot.maskBucket == Long.MIN_VALUE) Long.MAX_VALUE
    else (bucket - slot.maskBucket) * BUCKET_US
    val blendable = !blocking && slot.hasMask && gapUs in 1..BLEND_MAX_GAP_US &&
      MaskTemporalFilter.canBlend(previous, raw.alpha.size, 1L)
    val smoothed = if (blendable) {
      MaskTemporalFilter.blend(previous, raw.alpha)
    } else raw.alpha
    slot.lastAlpha = smoothed
    // Cache the FINAL (temporally smoothed) bytes for this bucket: a cache hit must reproduce
    // exactly what was shown before, never a re-filtered variant.
    slot.analysed++
    val pixels = if (smoothed === raw.alpha) raw else SubjectMaskPixels(raw.width, raw.height, smoothed)
    slot.maskCache[bucket] = CachedMask(pixels, keyUs)
    uploadMaskBytes(slot, pixels.alpha, pixels.width, pixels.height, bucket)
    slot.maskKeyUs = keyUs
  }

  /** Re-uses a cached mask for [bucket] without touching the model (scrub-back / re-render). */
  private fun uploadCachedMask(slot: Slot, cached: CachedMask, bucket: Long) {
    uploadMaskBytes(slot, cached.pixels.alpha, cached.pixels.width, cached.pixels.height, bucket)
    slot.maskKeyUs = cached.timeUs
  }

  /**
   * Uploads [alpha] as a LUMINANCE mask.
   *
   * @param texOverride texture to upload into instead of the slot's per-frame mask (the clip-level
   *   path owns a second texture so a still clip's persistent matte and a subject-effect mask can
   *   coexist without fighting over one GL name).
   */
  private fun uploadMaskBytes(
    slot: Slot,
    alpha: ByteArray,
    w: Int,
    h: Int,
    bucket: Long,
    texOverride: Int = 0,
  ) {
    val tex = if (texOverride != 0) {
      texOverride
    } else {
      if (slot.maskTex == 0) {
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        slot.maskTex = t[0]
      }
      slot.maskTex
    }
    if (texOverride == 0) {
      slot.maskWidth = w
      slot.maskHeight = h
    }
    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
    val data = ByteBuffer.allocateDirect(alpha.size)
    data.put(alpha).position(0)
    GLES20.glTexImage2D(
      GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE,
      w, h, 0,
      GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, data
    )
    val uploadErr = GLES20.glGetError()
    if (uploadErr != GLES20.GL_NO_ERROR) {
      // A failed upload used to "install" anyway: hasMask/maskBucket were set, ensureMask then
      // reported a usable mask texture that sampled nothing (every mask preset rendered the
      // source frame unchanged). Report and refuse instead.
      Log.w(TAG, String.format("Mask texture upload failed: GL error 0x%x (%dx%d)", uploadErr, w, h))
      if (texOverride == 0) {
        slot.hasMask = false
        slot.maskBucket = Long.MIN_VALUE
      }
      return
    }
    if (texOverride == 0) {
      slot.hasMask = true
      slot.maskBucket = bucket
      slot.lastAlpha = alpha
    }
  }

  /**
   * THE BLACK-FRAME GATE for the cutout pass output (the ungated-adoption defect class the
   * shipped gates fix for the main pass / blit / body mask stage; 8-agent audit finding): GL
   * errors do not throw, so a driver-level failed cut draw would leave [Slot.out] with its
   * cleared (black) content and returning it composited BLACK where the video is — upstream of
   * every later gate. On any error return the ORIGINAL frame: the cutout is skipped for this
   * frame and the video is preserved (safe original-frame fallback).
   */
  private fun gatedCutOutput(slot: Slot, srcTex: Int, site: String): Int {
    val drawError = GLES20.glGetError()
    if (drawError == GLES20.GL_NO_ERROR) return slot.out.getTextureId()
    var guard = 0
    var last = drawError
    while (last != GLES20.GL_NO_ERROR && guard++ < 16) last = GLES20.glGetError()
    if (loggedCutDrawError.compareAndSet(false, true)) {
      Log.e(TAG, "Background-removal $site draw raised GL error 0x${Integer.toHexString(drawError)}; " +
        "passing the original frame through (logged once per session)")
    }
    return srcTex
  }
  private val loggedCutDrawError = java.util.concurrent.atomic.AtomicBoolean(false)

  private fun cut(
    slot: Slot,
    p: BgRemoveParams,
    srcTex: Int,
    width: Int,
    height: Int,
    isBaseLayer: Boolean,
    bgTextureId: Int,
    bgWidth: Int,
    bgHeight: Int,
    frameKeyUs: Long,
    propagateMotion: Boolean
  ) {
    // The brush corrections are rasterised BEFORE the cut pass is set up (they bind their own FBO and
    // program); the pass then samples the result on texture unit 3.
    val brushTex = ensureBrushTexture(slot, p, width, height)

    slot.out.setup(width, height)
    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, slot.out.getFboId())
    GLES20.glViewport(0, 0, width, height)
    GLES20.glClearColor(0f, 0f, 0f, 0f)
    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
    GLES20.glUseProgram(cutProgram)

    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, srcTex)
    GLES20.glUniform1i(uTex, 0)
    GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, slot.maskTex)
    GLES20.glUniform1i(uMask, 1)
    // Preview only: slide the mask with the subject between segmentations. The export segments
    // every frame and must stay deterministic, so it always passes zero.
    val shift = maskShiftUv(slot, frameKeyUs, propagateMotion)
    GLES20.glUniform2f(uMaskShift, shift[0], shift[1])

    // Matte refinement.
    GLES20.glUniform2f(
      uMaskTexel,
      1f / max(1, slot.maskWidth).toFloat(),
      1f / max(1, slot.maskHeight).toFloat()
    )
    GLES20.glUniform2f(uTexel, 1f / max(1, width).toFloat(), 1f / max(1, height).toFloat())
    // strength: higher = tighter cut. softness: wider feather around the cut line (anti-aliasing).
    val center = 0.25f + p.strength.coerceIn(0f, 1f) * 0.5f
    val half = 0.03f + p.softness.coerceIn(0f, 1f) * 0.27f
    GLES20.glUniform1f(uThreshold, center)
    GLES20.glUniform1f(uFeather, half)
    GLES20.glUniform1f(uExpand, p.expand.coerceIn(-1f, 1f))
    GLES20.glUniform1f(uHair, p.hair.coerceIn(0f, 1f))
    GLES20.glUniform1f(uDecon, p.decontaminate.coerceIn(0f, 1f))

    // Background.
    val mode = p.effectiveMode()
    GLES20.glUniform1i(uMode, mode)
    val c = p.bgColor
    GLES20.glUniform3f(
      uBgColor,
      ((c shr 16) and 0xFF) / 255f, ((c shr 8) and 0xFF) / 255f, (c and 0xFF) / 255f
    )
    val c2 = p.bgColor2
    GLES20.glUniform3f(
      uBgColor2,
      ((c2 shr 16) and 0xFF) / 255f, ((c2 shr 8) and 0xFF) / 255f, (c2 and 0xFF) / 255f
    )
    val usesTexture = bgTextureId > 0 && (mode == BgRemoveParams.MODE_IMAGE || mode == BgRemoveParams.MODE_VIDEO)
    if (usesTexture) {
      GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
      GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, bgTextureId)
      GLES20.glUniform1i(uBg, 2)
      val t = BgRemoveResolver.backgroundTransform(p, bgWidth, bgHeight, width, height)
      GLES20.glUniform4f(uBgTransform, t[0], t[1], t[2], t[3])
      GLES20.glUniform1f(uBgRotation, t[4] * DEG_TO_RAD)
      GLES20.glUniform1f(uBgAvailable, 1f)
    } else {
      GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
      GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
      GLES20.glUniform4f(uBgTransform, 1f, 1f, 0f, 0f)
      GLES20.glUniform1f(uBgRotation, 0f)
      GLES20.glUniform1f(uBgAvailable, 0f)
    }
    GLES20.glActiveTexture(GLES20.GL_TEXTURE3)
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, brushTex)
    GLES20.glUniform1i(uBrush, 3)
    GLES20.glUniform1f(uBrushOn, if (brushTex != 0) 1f else 0f)
    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    GLES20.glUniform1f(uBgOpacity, if (mode == BgRemoveParams.MODE_TRANSPARENT) 0f else p.bgOpacity.coerceIn(0f, 1f))
    // Circular blur kernel in UV units (3% .. 9% of the frame height, the previous look's range).
    val blurUv = BLUR_RADIUS + p.blurAmount.coerceIn(0f, 1f) * BLUR_RADIUS * 2f
    GLES20.glUniform2f(uBgBlur, blurUv * height.toFloat() / max(1, width), blurUv)
    GLES20.glUniform1f(uPremul, if (isBaseLayer) 1f else 0f)

    // Colour-key segmentation. `uKeyEnabled` is decided per frame (never left at the value of the
    // previous clip - the classic "the key colour of clip A shows on clip B"), and the colour is
    // converted from the ARGB the model stores to the shader's 0..1 RGB.
    val keyOn = p.usesColorKey
    GLES20.glUniform1f(uKeyEnabled, if (keyOn) 1f else 0f)
    if (keyOn) {
      val k = p.keyColor
      // 0 means "auto": the detector found nothing usable, so the key falls back to white - the
      // single most common plain background - instead of keying against black and eating shadows.
      val safe = if (k == 0) 0xFFFFFFFF.toInt() else k
      GLES20.glUniform3f(
        uKeyColor,
        ((safe shr 16) and 0xFF) / 255f, ((safe shr 8) and 0xFF) / 255f, (safe and 0xFF) / 255f
      )
      GLES20.glUniform1f(uKeyTolerance, p.keyTolerance.coerceIn(0f, 1f))
      GLES20.glUniform1f(uKeySoftness, p.keySoftness.coerceIn(0f, 1f))
    }

    quad.draw(aPos)

    GLES20.glActiveTexture(GLES20.GL_TEXTURE3)
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
    GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
    GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
  }

  private fun ensureGl() {
    if (copyProgram != 0 && cutProgram != 0 && brushProgram != 0) return
    copyProgram = GlUtil.createProgram(VS, COPY_FS)
    cAPos = GLES20.glGetAttribLocation(copyProgram, "aPos")
    cTex = GLES20.glGetUniformLocation(copyProgram, "uTex")

    cutProgram = GlUtil.createProgram(VS, CUT_FS)
    aPos = GLES20.glGetAttribLocation(cutProgram, "aPos")
    uTex = GLES20.glGetUniformLocation(cutProgram, "uTex")
    uMask = GLES20.glGetUniformLocation(cutProgram, "uMask")
    uMaskTexel = GLES20.glGetUniformLocation(cutProgram, "uMaskTexel")
    uTexel = GLES20.glGetUniformLocation(cutProgram, "uTexel")
    uThreshold = GLES20.glGetUniformLocation(cutProgram, "uThreshold")
    uFeather = GLES20.glGetUniformLocation(cutProgram, "uFeather")
    uExpand = GLES20.glGetUniformLocation(cutProgram, "uExpand")
    uHair = GLES20.glGetUniformLocation(cutProgram, "uHair")
    uDecon = GLES20.glGetUniformLocation(cutProgram, "uDecon")
    uMode = GLES20.glGetUniformLocation(cutProgram, "uMode")
    uBgColor = GLES20.glGetUniformLocation(cutProgram, "uBgColor")
    uBgColor2 = GLES20.glGetUniformLocation(cutProgram, "uBgColor2")
    uBg = GLES20.glGetUniformLocation(cutProgram, "uBg")
    uBgTransform = GLES20.glGetUniformLocation(cutProgram, "uBgTransform")
    uBgRotation = GLES20.glGetUniformLocation(cutProgram, "uBgRotation")
    uBgOpacity = GLES20.glGetUniformLocation(cutProgram, "uBgOpacity")
    uBgBlur = GLES20.glGetUniformLocation(cutProgram, "uBgBlur")
    uBgAvailable = GLES20.glGetUniformLocation(cutProgram, "uBgAvailable")
    uPremul = GLES20.glGetUniformLocation(cutProgram, "uPremul")
    uBrush = GLES20.glGetUniformLocation(cutProgram, "uBrush")
    uBrushOn = GLES20.glGetUniformLocation(cutProgram, "uBrushOn")
    uMaskShift = GLES20.glGetUniformLocation(cutProgram, "uMaskShift")
    uKeyEnabled = GLES20.glGetUniformLocation(cutProgram, "uKeyEnabled")
    uKeyColor = GLES20.glGetUniformLocation(cutProgram, "uKeyColor")
    uKeyTolerance = GLES20.glGetUniformLocation(cutProgram, "uKeyTolerance")
    uKeySoftness = GLES20.glGetUniformLocation(cutProgram, "uKeySoftness")

    brushProgram = GlUtil.createProgram(VS, BRUSH_FS)
    bAPos = GLES20.glGetAttribLocation(brushProgram, "aPos")
    // An array uniform is looked up by its first element.
    bPoints = GLES20.glGetUniformLocation(brushProgram, "uPoints[0]")
    bCount = GLES20.glGetUniformLocation(brushProgram, "uCount")
    bRadius = GLES20.glGetUniformLocation(brushProgram, "uRadius")
    bAspect = GLES20.glGetUniformLocation(brushProgram, "uAspect")
    bChannel = GLES20.glGetUniformLocation(brushProgram, "uChannel")
    bHardness = GLES20.glGetUniformLocation(brushProgram, "uHardness")
  }

  /**
   * Builds (or re-uses) the brush texture for [p]'s strokes and returns it, or 0 when the clip has
   * no brush strokes.
   *
   * Rebuilt only when the strokes (or the softness/opacity they were baked with) change, so painting
   * costs one rasterisation per pointer event and playback costs nothing. Strokes are converted to
   * GL space here (`v = 1 - y`, because the UI captures them top-down like every other overlay in the
   * app while the FBO's v axis runs bottom-up) and rasterised chunk by chunk with additive blending.
   */
  private fun ensureBrushTexture(slot: Slot, p: BgRemoveParams, width: Int, height: Int): Int {
    val strokes = p.brush
    if (strokes.isEmpty()) return 0
    // Same resolution as the matte: the brush can never be sharper than the mask it corrects. The
    // size is part of the cache key because the matte arrives a frame or two after the first paint.
    val bw = if (slot.maskWidth > 0) slot.maskWidth else max(64, width / 2)
    val bh = if (slot.maskHeight > 0) slot.maskHeight else max(64, height / 2)
    val key = CutoutBrushCodec.signature(strokes, p.brushHardness, p.brushOpacity) + "@" + bw + "x" + bh
    if (key == slot.brushKey && slot.brushW == bw && slot.brushH == bh) return slot.brush.getTextureId()
    slot.brush.setup(bw, bh)
    slot.brush.bind()
    GLES20.glViewport(0, 0, bw, bh)
    GLES20.glDisable(GLES20.GL_BLEND)
    GLES20.glClearColor(0f, 0f, 0f, 0f)
    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
    GLES20.glUseProgram(brushProgram)
    GLES20.glEnable(GLES20.GL_BLEND)
    GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE)
    GLES20.glUniform1f(bAspect, bw.toFloat() / max(1, bh).toFloat())
    GLES20.glUniform1f(bHardness, p.brushHardness.coerceIn(0f, 1f))

    val points = FloatArray(BRUSH_CHUNK * 2)
    var drawn = 0
    for (stroke in CutoutBrushStroke.sanitize(strokes)) {
      if (drawn >= MAX_BRUSH_CHUNKS) break
      val pts = stroke.points
      val n = pts.size / 2
      // GL space: y flipped (UI is top-down), radius is a fraction of the frame WIDTH.
      val gl = FloatArray(n * 2)
      for (i in 0 until n) {
        gl[i * 2] = pts[i * 2]
        gl[i * 2 + 1] = 1f - pts[i * 2 + 1]
      }
      // Channel = which correction this stroke makes and how strongly (brush opacity); the radius
      // is a fraction of the frame WIDTH, so it is scaled into the aspect-corrected space the
      // shader measures distances in (otherwise a portrait frame would get an oval brush).
      val strength = p.brushOpacity.coerceIn(0f, 1f)
      GLES20.glUniform2f(bChannel, if (stroke.erase) 0f else strength, if (stroke.erase) strength else 0f)
      val r = stroke.radius.coerceIn(CutoutBrushStroke.MIN_RADIUS, CutoutBrushStroke.MAX_RADIUS)
      GLES20.glUniform1f(bRadius, r * (bw.toFloat() / max(1, bh).toFloat()))
      if (n == 1) {
        points[0] = gl[0]; points[1] = gl[1]
        GLES20.glUniform2fv(bPoints, 1, points, 0)
        GLES20.glUniform1i(bCount, 1)
        quad.draw(bAPos)
        drawn++
        continue
      }
      // Chunks of BRUSH_CHUNK points; the last point of a chunk is repeated as the next chunk's
      // first, so the polyline stays continuous.
      var start = 0
      while (start < n - 1 && drawn < MAX_BRUSH_CHUNKS) {
        val count = min(BRUSH_CHUNK, n - start)
        for (i in 0 until count) {
          points[i * 2] = gl[(start + i) * 2]
          points[i * 2 + 1] = gl[(start + i) * 2 + 1]
        }
        GLES20.glUniform2fv(bPoints, count, points, 0)
        GLES20.glUniform1i(bCount, count)
        quad.draw(bAPos)
        drawn++
        if (start + count >= n) break
        start += count - 1
      }
    }

    GLES20.glDisable(GLES20.GL_BLEND)
    slot.brushW = bw
    slot.brushH = bh
    slot.brushKey = key
    return slot.brush.getTextureId()
  }

  /** Frees GL resources of clips that no longer have a cutout or a recent external mask consumer. */
  private fun pruneSlots(epoch: Int) {
    if (prunedEpoch == epoch) return
    prunedEpoch = epoch
    val staleBeforeNs = System.nanoTime() - EXTERNAL_MASK_HOLD_NS
    val it = slots.entries.iterator()
    while (it.hasNext()) {
      val e = it.next()
      val externallyConsumed = e.value.lastEnsureNs >= staleBeforeNs
      if (!SubjectCutoutRegistry.isActive(e.key) && !externallyConsumed) {
        releaseSlot(e.value, deleteGl = true)
        it.remove()
      }
    }
  }

  private fun releaseSlot(slot: Slot, deleteGl: Boolean) {
    if (deleteGl && slot.clipMaskTex != 0) GLES20.glDeleteTextures(1, intArrayOf(slot.clipMaskTex), 0)
    slot.clipMaskTex = 0
    if (deleteGl && slot.keyMaskTex != 0) GLES20.glDeleteTextures(1, intArrayOf(slot.keyMaskTex), 0)
    slot.keyMaskTex = 0
    slot.hasClipMask = false
    slot.clipMaskKey = ""
    slot.clipMaskAlpha = null
    slot.clipMaskScratch = null
    slot.clipMaskWidth = 0
    slot.clipMaskHeight = 0
    slot.brush.release()
    slot.brushKey = ""
    slot.brushW = 0
    slot.brushH = 0
    if (deleteGl) {
      slot.out.release()
      slot.read.release()
      if (slot.maskTex != 0) GLES20.glDeleteTextures(1, intArrayOf(slot.maskTex), 0)
    }
    slot.maskTex = 0
    slot.hasMask = false
    slot.maskBucket = Long.MIN_VALUE
    slot.maskKeyUs = Long.MIN_VALUE
    slot.lastAlpha = null
    slot.pending.set(null)
    slot.lastLuma.set(null)
    slot.lastLumaKeyUs = Long.MIN_VALUE
    slot.motionUvPerUs = null
    slot.motionKeyUs = Long.MIN_VALUE
    slot.lastStepKeyUs = Long.MIN_VALUE
    slot.lastStepAtNs = 0L
    slot.maskCache.clear()
  }

  /** GL context lost: all handles are dead; they are rebuilt lazily on the next frame. */
  fun onContextLost() {
    slots.values.forEach { releaseSlot(it, deleteGl = false) }
    slots.clear()
    copyProgram = 0
    cutProgram = 0
    brushProgram = 0
    disabled = false
    prunedEpoch = -1
    lastEpoch = Int.MIN_VALUE
  }

  fun release() {
    slots.values.forEach { releaseSlot(it, deleteGl = true) }
    slots.clear()
    if (copyProgram != 0) { GLES20.glDeleteProgram(copyProgram); copyProgram = 0 }
    if (cutProgram != 0) { GLES20.glDeleteProgram(cutProgram); cutProgram = 0 }
    if (brushProgram != 0) { GLES20.glDeleteProgram(brushProgram); brushProgram = 0 }
  }

  private companion object {
    const val TAG = "SubjectCutoutStage"

    /** Longest side of the analysis image. Small on purpose: fast segmentation, tiny mask. */
    const val ANALYSIS_LONG_SIDE = 384

    /**
     * Bucket id of a clip-level (still image) matte. Deliberately outside every timeline bucket, so
     * it can never collide with a per-frame mask and be mistaken for one.
     */
    const val CLIP_LEVEL_BUCKET = Long.MIN_VALUE + 7

    /** Timeline reference of a clip-level matte: the picture does not move, so this is arbitrary. */
    const val CLIP_LEVEL_KEY_US = 0L

    /**
     * Longest side of the mask grid a clip-level matte is resampled into. The matte itself is at most
     * [ANALYSIS_LONG_SIDE] px; 1024 keeps every sub-pixel edge of it without allocating a 4K buffer.
     */
    const val CLIP_MASK_MAX_LONG_SIDE = 1024

    /** Frames closer than this share one mask in the preview (about 30 fps). */
    const val BUCKET_US = MaskAnalysisCadence.FRAME_BUCKET_US

    /**
     * Upper bound of the preview's mask-hold window. The live value comes from
     * [MaskAnalysisCadence.holdUs] (2.5 cadence intervals, clamped to 180..400 ms); this constant is
     * the documented ceiling of that policy, not a fixed value any more.
     */
    const val HOLD_US = 400_000L

    /**
     * The temporal filter may only blend two masks that are close in TIME (the filter itself is
     * tuned on "gap in analysis steps"): beyond this, the subject may have moved and blending would
     * smear the old silhouette into the new frame.
     */
    const val BLEND_MAX_GAP_US = 120_000L

    /**
     * How far the mask may be extrapolated with the measured subject motion. Beyond this the
     * displacement is a guess, and a wrong guess slides the mask off the subject - worse than
     * holding it still.
     */
    const val MOTION_PROPAGATION_US = 150_000L

    /** Cap on the extrapolated shift, in uv (5% of the frame). */
    const val MAX_MASK_SHIFT_UV = 0.05f

    val ZERO_UV = floatArrayOf(0f, 0f)

    /** Masks kept per clip: scrubbing back over ~2 s at 30 fps never re-runs the model. */
    const val MASK_CACHE_MAX = 64

    /**
     * Floor of the preview cadence (one analysis per 33 ms) used to be the whole policy. It is kept
     * only as documentation: the live interval is [MaskAnalysisCadence.adaptiveIntervalUs].
     */
    const val MIN_INTERVAL_NS = MaskAnalysisCadence.PREVIEW_MIN_INTERVAL_US * 1000L

    /** After this many failed analyses in a row the feature reports UNAVAILABLE instead of retrying forever. */
    const val MAX_FAILURES = 3

    /** How long a subject-effect consumer's claim keeps a clip's mask slot alive across epochs. */
    const val EXTERNAL_MASK_HOLD_NS = 2_000_000_000L

    /** One log line per process, so a slow export's launcher can see the mask cadence it chose. */
    val cadenceLogged = java.util.concurrent.atomic.AtomicBoolean(false)

    const val BLUR_RADIUS = 0.03f

    /** Points per brush rasterisation pass (a uniform array, so a compile-time constant). */
    const val BRUSH_CHUNK = 32

    /** Hard cap on rasterisation passes per rebuild (strokes beyond this are ignored, not fatal). */
    const val MAX_BRUSH_CHUNKS = 400

    const val DEG_TO_RAD = 0.017453292f

    const val VS = """
      attribute vec2 aPos;
      varying vec2 vUv;
      void main() { vUv = aPos * 0.5 + 0.5; gl_Position = vec4(aPos, 0.0, 1.0); }
    """

    /**
     * Rasterises ONE chunk of one brush stroke (up to [BRUSH_CHUNK] points) into the brush texture.
     * Additive blending accumulates overlapping strokes; the distance is aspect-corrected so a
     * stroke keeps a circular tip on a non-square frame. Points arrive in GL space (v up).
     */
    const val BRUSH_FS = """
      precision highp float;
      varying vec2 vUv;
      uniform vec2 uPoints[32];   // BRUSH_CHUNK entries - the verifier pins this match
      uniform int uCount;
      uniform float uRadius;
      uniform float uAspect;
      uniform vec2 uChannel;
      uniform float uHardness;   // 0 = wide feather, 1 = hard rim (see the mix below)

      void main() {
        vec2 p = vUv * vec2(uAspect, 1.0);
        float d = 1e9;
        if (uCount == 1) {
          d = length(p - uPoints[0] * vec2(uAspect, 1.0));
        } else {
          for (int i = 0; i < 31; i++) {   // BRUSH_CHUNK - 1
            if (i + 1 >= uCount) break;
            vec2 a = uPoints[i] * vec2(uAspect, 1.0);
            vec2 b = uPoints[i + 1] * vec2(uAspect, 1.0);
            vec2 pa = p - a;
            vec2 ba = b - a;
            float h = clamp(dot(pa, ba) / max(dot(ba, ba), 1e-9), 0.0, 1.0);
            d = min(d, length(pa - ba * h));
          }
        }
        // HARDNESS 0 = soft: the feather starts at 15% of the radius and ramps out to the rim.
        // HARDNESS 1 = hard: the feather has no width, so the tip is a crisp disc.
        // The radius itself is untouched by hardness, so size and hardness stay independent.
        float inner = uRadius * mix(0.15, 1.0, clamp(uHardness, 0.0, 1.0));
        // smoothstep(x, x, d) is UNDEFINED in GLSL ES when both edges are equal, which is exactly
        // what hardness 1 produces. The same Hermite curve is written out with a guarded width so
        // the hardest setting is well defined on every driver.
        float edge = max(uRadius - inner, 1e-6);
        float t = clamp((d - inner) / edge, 0.0, 1.0);
        float cov = 1.0 - t * t * (3.0 - 2.0 * t);
        if (cov <= 0.002) discard;
        gl_FragColor = vec4(cov * uChannel.x, cov * uChannel.y, 0.0, 1.0);
      }
    """

    const val COPY_FS = """
      precision mediump float;
      varying vec2 vUv;
      uniform sampler2D uTex;
      void main() { gl_FragColor = texture2D(uTex, vUv); }
    """

    /**
     * Matte refinement + background compositing.
     *
     * `matte(uv)` turns the model's confidence into a real matte: cut point ([uThreshold]),
     * feather width ([uFeather]), expand/contract ([uExpand], a max/min ring), hair recovery
     * ([uHair], a sqrt lift that keeps 0 and 1 fixed) - a continuous 0..1 alpha, never a hard
     * black/white cut.
     *
     * `background()` produces what is drawn behind the subject: solid colour, gradient, the
     * blurred original, or an imported image/video with fit / zoom / position / rotation.
     * [uBgOpacity] fades the replacement toward the ORIGINAL pixels, so 0 means "no replacement".
     *
     * Edge decontamination ([uDecon]) un-mixes the removed background's colour from the subject's
     * edge pixels using an estimate of that background sampled just outside the matte, which is
     * what removes the classic coloured halo.
     */
    const val CUT_FS = """
      precision highp float;
      varying vec2 vUv;
      uniform sampler2D uTex;
      uniform sampler2D uMask;
      uniform sampler2D uBg;
      uniform vec2 uMaskTexel;
      uniform vec2 uTexel;
      uniform float uThreshold;
      uniform float uFeather;
      uniform float uExpand;
      uniform float uHair;
      uniform float uDecon;
      uniform int uMode;
      uniform vec3 uBgColor;
      uniform vec3 uBgColor2;
      uniform vec4 uBgTransform;   // x,y = fit*zoom scale, z,w = offset in frame space
      uniform float uBgRotation;   // radians
      uniform float uBgOpacity;
      uniform vec2 uBgBlur;
      uniform float uBgAvailable;
      uniform float uPremul;
      uniform sampler2D uBrush;    // R = "this is subject" (restore), G = "this is background" (erase)
      uniform float uBrushOn;
      // Extrapolated subject displacement (uv) since the mask was computed: the preview slides the
      // mask with the subject between segmentations instead of freezing it.
      uniform vec2 uMaskShift;
      // COLOUR-KEY segmentation (plain backgrounds, graphics, text, logos, icons). When uKeyEnabled
      // the matte is a function of the picture's own pixels instead of the subject model's mask, so
      // a line of type or a logo can be kept without any person being present in the picture.
      uniform float uKeyEnabled;
      uniform vec3 uKeyColor;
      uniform float uKeyTolerance;
      uniform float uKeySoftness;

      float maskAt(vec2 uv) { return texture2D(uMask, clamp(uv - uMaskShift, 0.0, 1.0)).r; }
      vec3 srcAt(vec2 uv) { return texture2D(uTex, clamp(uv, 0.0, 1.0)).rgb; }

      /**
       * 0 = exactly the key colour, 1 = as far from it as the cube allows. The channel weights make
       * the distance behave like a removal tolerance: near-white paper is close to a white key, and a
       * saturated subject is far from it, whatever its luminance happens to be.
       */
      float keyDistance(vec3 c) {
        vec3 d = (c - uKeyColor) * vec3(0.90, 1.20, 0.75);
        return clamp(length(d) / 1.56, 0.0, 1.0);
      }

      /** 1 = keep (far from the key colour), 0 = remove (the background itself). */
      float keyConfidence(vec3 c) {
        float d = keyDistance(c);
        // NAMED softnessHalf, NOT `half`: `half` is a RESERVED word in GLSL ES, and every
        // conformant driver (SwiftShader, Adreno, Mali) rejects the whole CUT_FS program at
        // link/compile time. ensureGl() builds this shader first thing, so the exception
        // killed ensureMask() AND apply() — the subject matte could never be produced and
        // every body/subject preset (and background removal) silently passed frames through
        // on devices whose GLSL compiler enforces the reserved-word list.
        float softnessHalf = uKeySoftness * 0.225;
        float lo = max(uKeyTolerance - softnessHalf, 0.0);
        float hi = min(uKeyTolerance + softnessHalf, 1.0);
        // smoothstep(x, x, d) is undefined in GLSL ES, and a zero-width ramp is exactly what
        // softness 0 asks for: keep the ramp at least one texel wide so the cut stays well defined.
        return smoothstep(lo, max(hi, lo + 1e-4), d);
      }

      /** The RAW foreground confidence before any refinement, from whichever source is active. */
      float rawMatte(vec2 uv) {
        if (uKeyEnabled > 0.5) return keyConfidence(srcAt(uv));
        return maskAt(uv);
      }

      /**
       * Confidence -> continuous matte (cut point, feather, expand/contract, hair recovery),
       * then the user's brush corrections: red forces subject, green forces background. Erase is
       * applied last, so an erase stroke always wins where the two overlap.
       */
      float matte(vec2 uv) {
        float m = rawMatte(uv);
        if (abs(uExpand) > 0.001) {
          vec2 r = uMaskTexel * (1.0 + 5.0 * abs(uExpand));
          float hi = m;
          float lo = m;
          float s0 = rawMatte(uv + vec2(r.x, 0.0));   hi = max(hi, s0); lo = min(lo, s0);
          float s1 = rawMatte(uv - vec2(r.x, 0.0));   hi = max(hi, s1); lo = min(lo, s1);
          float s2 = rawMatte(uv + vec2(0.0, r.y));   hi = max(hi, s2); lo = min(lo, s2);
          float s3 = rawMatte(uv - vec2(0.0, r.y));   hi = max(hi, s3); lo = min(lo, s3);
          float s4 = rawMatte(uv + r);                hi = max(hi, s4); lo = min(lo, s4);
          float s5 = rawMatte(uv - r);                hi = max(hi, s5); lo = min(lo, s5);
          float s6 = rawMatte(uv + vec2(r.x, -r.y));  hi = max(hi, s6); lo = min(lo, s6);
          float s7 = rawMatte(uv + vec2(-r.x, r.y));  hi = max(hi, s7); lo = min(lo, s7);
          m = (uExpand >= 0.0) ? mix(m, hi, uExpand) : mix(m, lo, -uExpand);
        }
        // Hair / thin-detail recovery: sqrt lifts the uncertain band (0 -> 0, 1 -> 1) so strands
        // and fingers survive, without inventing opacity where the model saw background.
        m = mix(m, sqrt(clamp(m, 0.0, 1.0)), uHair * 0.75);
        float a = smoothstep(uThreshold - uFeather, uThreshold + uFeather, m);
        if (uBrushOn > 0.5) {
          vec2 b = texture2D(uBrush, clamp(uv, 0.0, 1.0)).rg;
          a = mix(a, 1.0, clamp(b.r, 0.0, 1.0));
          a = mix(a, 0.0, clamp(b.g, 0.0, 1.0));
        }
        return a;
      }

      /** Background picture UV: fit + zoom, then offset, then rotation around the frame centre. */
      vec2 bgUv(vec2 uv) {
        vec2 p = uv - 0.5 - uBgTransform.zw;
        p /= vec2(max(uBgTransform.x, 0.001), max(uBgTransform.y, 0.001));
        if (abs(uBgRotation) > 0.0001) {
          float c = cos(uBgRotation);
          float s = sin(uBgRotation);
          p = vec2(c * p.x - s * p.y, s * p.x + c * p.y);
        }
        return p + 0.5;
      }

      /** Colours of the removed background just OUTSIDE the matte: the estimate decontamination needs. */
      vec3 backgroundEstimate(vec2 uv) {
        // Colour key: the removed background is a KNOWN colour, so that is the estimate - far more
        // accurate than sampling the neighbourhood, and it is what keeps a white halo off type.
        if (uKeyEnabled > 0.5) return uKeyColor;
        vec3 acc = vec3(0.0);
        float wsum = 0.0;
        for (int i = 0; i < 8; i++) {
          float ang = 0.7853981 * float(i);
          vec2 d = vec2(cos(ang), sin(ang));
          vec2 t = clamp(uv + d * uTexel * 9.0, vec2(0.0), vec2(1.0));
          float w = 1.0 - smoothstep(0.0, 0.45, maskAt(t));
          acc += srcAt(t) * w;
          wsum += w;
        }
        if (wsum < 0.001) return srcAt(uv);
        return acc / wsum;
      }

      /** Weighted blur of the ORIGINAL background only (subject pixels excluded). */
      vec3 blurredBackground(vec2 uv, float subject) {
        vec3 acc = srcAt(uv) * (1.0 - subject);
        float wsum = 1.0 - subject;
        for (int i = 0; i < 12; i++) {
          float ring = (i < 6) ? 0.5 : 1.0;
          float ang = 1.0471976 * float(i) + ((i < 6) ? 0.0 : 0.5235988);
          vec2 t = clamp(uv + vec2(cos(ang), sin(ang)) * ring * uBgBlur, vec2(0.0), vec2(1.0));
          // Raw confidence, not the refined matte: 12 taps x (matte + its 8-tap expand ring)
          // would be ~108 texture fetches per pixel just to weight a blur.
          float w = 1.0 - rawMatte(t);
          acc += srcAt(t) * w;
          wsum += w;
        }
        if (wsum < 0.001) return srcAt(uv);
        return acc / wsum;
      }

      /** What is drawn behind the subject for mode [uMode]. */
      vec3 background(vec2 uv, float subject, vec3 original) {
        if (uMode == 1) return uBgColor;
        // Gradient: an almost-vertical ramp (a 15% diagonal keeps it from looking like a flat band)
        // that reaches both endpoint colours in the corners.
        if (uMode == 3) return mix(uBgColor, uBgColor2, clamp(uv.y * 0.85 + uv.x * 0.15, 0.0, 1.0));
        if (uMode == 2) return blurredBackground(uv, subject);
        if ((uMode == 4 || uMode == 5) && uBgAvailable > 0.5) {
          vec2 t = bgUv(uv);
          float inside = step(0.0, t.x) * step(t.x, 1.0) * step(0.0, t.y) * step(t.y, 1.0);
          // Contain-fit gaps fall back to the original pixels instead of a black bar.
          return mix(srcAt(uv), texture2D(uBg, t).rgb, inside);
        }
        return original;
      }

      void main() {
        vec3 src = srcAt(vUv);
        float a = matte(vUv);

        // Decontaminate the subject's edge: un-mix the old background colour from the edge pixels.
        if (uDecon > 0.001 && a > 0.01 && a < 0.995) {
          vec3 est = backgroundEstimate(vUv);
          vec3 unmixed = (src - est * (1.0 - a)) / max(a, 0.15);
          float edge = 1.0 - abs(a * 2.0 - 1.0);
          src = mix(src, clamp(unmixed, 0.0, 1.0), clamp(uDecon * edge, 0.0, 1.0));
        }

        if (uMode == 0) {
          // Transparent: the layers BELOW this one show through (an overlay track, the project
          // background). The base layer has nothing below it, so it is written premultiplied.
          vec3 rgb = (uPremul > 0.5) ? src * a : src;
          gl_FragColor = vec4(rgb, a);
          return;
        }

        vec3 bg = background(vUv, a, src);
        bg = mix(src, bg, clamp(uBgOpacity, 0.0, 1.0));
        vec3 outRgb = mix(bg, src, a);
        float alpha = 1.0;
        if (uPremul > 0.5) outRgb = outRgb * alpha;
        gl_FragColor = vec4(outRgb, alpha);
      }
    """
  }
}
