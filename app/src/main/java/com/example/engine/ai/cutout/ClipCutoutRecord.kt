package com.example.engine.ai.cutout

import com.example.domain.model.VideoClip

/**
 * PERSISTENT, CLIP-LEVEL background-removal data.
 *
 * ## The bug this type exists to kill
 *
 * Background removal used to be a *frame* decision: [SubjectCutoutStage] asked the segmenter for a
 * mask identified by the timeline position it was rendered at, kept the last one in GPU memory with
 * a freshness window, and fell back to the RAW frame whenever that window lapsed. For a video the
 * subject is different on every frame, so per-frame masks are the only correct answer. For a STILL
 * image the subject is the *same rectangle of pixels for the whole clip* — and yet every one of the
 * following made the removed background come back:
 *
 *  - the freshness window (180..400 ms) lapsed as soon as playback moved a few frames past the
 *    position the mask was computed at, and the stage then drew the untouched picture;
 *  - a seek cleared the slot (a new epoch / a new clip id), so scrubbing re-entered the raw frame
 *    until a new segmentation landed;
 *  - the mask was keyed by `frameKeyUs`, so *extending* the clip produced new keys that had never
 *    been analysed — the extended part showed the original background again;
 *  - the mask existed only as a GL texture attached to one `SubjectCutoutStage` instance, so a
 *    process restart, a project reopen or a new GL context lost it completely.
 *
 * A still image therefore gets a *clip-level* result: ONE matte computed once for the source
 * picture, stored in app-managed storage, referenced by the clip, and reused at every timeline
 * position, after trimming, after extending, after a reopen and in the export.
 *
 * ## What is stored
 *
 *  - [matteFileName] — the alpha mask, one byte per pixel, at [analysisWidth] x [analysisHeight],
 *    in the clip's own UV space (the same orientation the live segmenter produces: the source
 *    picture laid out upright inside the clip rectangle). It is a real segmentation output, not a
 *    cached render: the shader still applies cut point / feather / expand / hair / decontamination
 *    and the brush on top, so changing a slider never needs the model again.
 *  - [sourceSignature] — identifies the exact pixels the matte was computed from (`uri|sourceStart|
 *    sourceEnd|w|h|rotation`). If the user replaces the media, slips the clip or the picture
 *    changes, the signature stops matching and the matte is reprocessed instead of being applied to
 *    the wrong picture.
 *  - [paramsSignature] — the matte-affecting part of [BgRemoveParams]. Pure background controls
 *    (colour, fit, background media ...) do not change the matte, so they must never invalidate it;
 *    the matte controls (strength/softness/expand/hair/decontaminate/brush) do, because the user
 *    changed the removal itself.
 *  - [modelId] / [modelVersion] — which on-device segmenter produced the bytes, and [engineVersion]
 *    the refinement ABI, so a different engine or model regenerates rather than mis-composites.
 *
 * The original image is never modified: this is an additional mask beside a non-destructive clip.
 */

/**
 * Lifecycle of a clip's persistent cutout.
 *
 *  - [IDLE] — nothing requested (the clip is not a still image, or removal was just switched on and
 *    nothing has been asked for yet).
 *  - [PENDING] — a request has been queued; playback keeps the last usable mask if there is one and
 *    otherwise shows the untouched picture for the frames before the first result (initial state
 *    only — never after a mask existed).
 *  - [PROCESSING] — the segmenter is running for this clip right now.
 *  - [READY] — [ClipCutoutRecord.matteFileName] exists and matches the current source + parameters.
 *  - [UNAVAILABLE] — the on-device model cannot run (not installed / failed). The frames pass
 *    through untouched AND the panel is told why; the state is re-armable by Retry.
 */
enum class CutoutProcessState(val wireName: String) {
  IDLE("idle"),
  PENDING("pending"),
  PROCESSING("processing"),
  READY("ready"),
  UNAVAILABLE("unavailable");

  companion object {
    fun fromWire(value: String?): CutoutProcessState =
      entries.firstOrNull { it.wireName == value } ?: IDLE
  }
}

/**
 * Immutable description of a still-image clip's persistent background removal.
 *
 * Stored on the clip ([VideoClip.cutoutClip]) so it saves, loads, undoes and redoes with the
 * timeline, and read by the preview renderer and the export renderer through the very same
 * [ClipCutoutStore]. All fields are plain data: no bitmap, no thread, no GL handle — the model can
 * be serialized, compared and copied (duplicate / split) safely.
 */
data class ClipCutoutRecord(
  /** Clip whose pixels this matte belongs to. Cross-checked on read so a copied record cannot leak. */
  val clipId: String = "",
  /** File name inside [ClipCutoutStore]'s directory (never an absolute path: it stays valid if the app is reinstalled). */
  val matteFileName: String = "",
  /** Matte width in pixels (analysis resolution, not the source resolution). */
  val analysisWidth: Int = 0,
  /** Matte height in pixels. */
  val analysisHeight: Int = 0,
  /** Signature of the source PIXELS the matte was computed from (see [ClipCutoutSignature]). */
  val sourceSignature: String = "",
  /** Signature of the matte-affecting parameters (see [ClipCutoutSignature]). */
  val paramsSignature: String = "",
  /** Which on-device model produced the mask (e.g. `mlkit-subject-segmentation`). */
  val modelId: String = "",
  /** Version of that model, for diagnostics and to invalidate on a model change. */
  val modelVersion: String = "",
  /** Refinement ABI version: bumping [ClipCutoutEngine.VERSION] regenerates every matte. */
  val engineVersion: Int = 0,
  /**
   * Bytes actually written to [matteFileName]. The pixels themselves are NEVER stored in the
   * project file: they live in app-managed storage and only this reference + its length survive a
   * save. A truncated / replaced file is detected by comparing the length, and the clip is
   * reprocessed instead of being composited from an unknown mask.
   */
  val byteLength: Int = 0,
  /** First [MAGIC_BYTES] of the matte file, so a same-length different file is caught too. */
  val magic: String = "",
  val state: CutoutProcessState = CutoutProcessState.IDLE,
  /** Wall clock (ms) the mask was produced at; 0 = never. Shown in the panel, never used for logic. */
  val processedAtMs: Long = 0L,
  /** Last real failure, in words the panel can show. Null when the last attempt succeeded. */
  val failure: String? = null,
  /** Attempts since the last success; bounds the automatic retry so a broken model cannot loop. */
  val attempts: Int = 0,
) {
  /** True when a real matte is present and the engine that wrote it is still the current one. */
  val hasMatte: Boolean
    get() = state == CutoutProcessState.READY &&
      matteFileName.isNotBlank() &&
      analysisWidth > 0 &&
      analysisHeight > 0 &&
      byteLength > 0

  /** True when this matte can be used for [sourceSig] / [paramsSig] without reprocessing. */
  fun isValidFor(sourceSig: String, paramsSig: String): Boolean =
    hasMatte && sourceSignature == sourceSig && paramsSignature == paramsSig &&
      engineVersion == ClipCutoutEngine.VERSION

  /** True when the matte's pixels are still the right ones and only non-matte settings changed. */
  fun matchesSource(sourceSig: String): Boolean =
    hasMatte && sourceSignature == sourceSig && engineVersion == ClipCutoutEngine.VERSION

  // Hand-written equality: every field participates, and none of them is a mutable array (a
  // data-class array field would compare references and make two equal records look different).
  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is ClipCutoutRecord) return false
    return clipId == other.clipId &&
      matteFileName == other.matteFileName &&
      analysisWidth == other.analysisWidth &&
      analysisHeight == other.analysisHeight &&
      sourceSignature == other.sourceSignature &&
      paramsSignature == other.paramsSignature &&
      modelId == other.modelId &&
      modelVersion == other.modelVersion &&
      engineVersion == other.engineVersion &&
      byteLength == other.byteLength &&
      magic == other.magic &&
      state == other.state &&
      processedAtMs == other.processedAtMs &&
      failure == other.failure &&
      attempts == other.attempts
  }

  override fun hashCode(): Int {
    var result = clipId.hashCode()
    result = 31 * result + matteFileName.hashCode()
    result = 31 * result + analysisWidth
    result = 31 * result + analysisHeight
    result = 31 * result + sourceSignature.hashCode()
    result = 31 * result + paramsSignature.hashCode()
    result = 31 * result + modelId.hashCode()
    result = 31 * result + modelVersion.hashCode()
    result = 31 * result + engineVersion
    result = 31 * result + byteLength
    result = 31 * result + magic.hashCode()
    result = 31 * result + state.hashCode()
    result = 31 * result + processedAtMs.hashCode()
    result = 31 * result + (failure?.hashCode() ?: 0)
    result = 31 * result + attempts
    return result
  }
}

/**
 * Cache keys and change detection for the persistent cutout, as pure functions.
 *
 * Separated from [ClipCutoutStore] (which touches the file system) so a plain JVM test can pin the
 * two rules that matter:
 *
 *  1. a matte is reused for the WHOLE clip — the key contains no timeline position, duration or
 *     playhead, so extending / trimming / moving the clip cannot invalidate it;
 *  2. a matte is only invalidated by a change that really changes the mask — the source pixels or
 *     the matte controls — never by a background colour, a fit or a background picture.
 */
object ClipCutoutSignature {

  /**
   * The exact pixels this matte describes. `sourceStartMs`/`sourceEndMs` participate because they
   * select which part of the media is on screen (an image clip can be slipped within its own file),
   * and the analysis geometry + rotation because they decide how the picture is laid out in UV.
   *
   * No timeline start / duration / playhead on purpose: those are the values the old per-frame key
   * used, and they are exactly what made the effect vanish when the clip was extended.
   */
  fun source(
    clip: VideoClip,
    analysisWidth: Int,
    analysisHeight: Int,
    analysisRotation: Int,
  ): String = buildString {
    append(clip.uri.trim()).append('|')
    append(clip.sourceStartMs).append('|')
    append(clip.sourceEndMs).append('|')
    append(clip.width).append('x').append(clip.height).append('|')
    append(clip.isVideo).append('|')
    append(analysisWidth).append('x').append(analysisHeight).append('|')
    append(((analysisRotation % 360) + 360) % 360)
  }

  /**
   * The matte-affecting half of the look. `bgUri`, `mode`, colours, fit, zoom, offset, rotation,
   * opacity and blur are deliberately absent: they change what is drawn BEHIND the subject, which
   * the shader computes from the same mask every frame, so they must never invalidate the mask.
   */
  fun params(p: BgRemoveParams): String = buildString {
    append(p.strength.fixed(3)).append(',')
    append(p.softness.fixed(3)).append(',')
    append(p.expand.fixed(3)).append(',')
    append(p.hair.fixed(3)).append(',')
    append(p.decontaminate.fixed(3)).append(',')
    append(p.brushHardness.fixed(3)).append(',')
    append(p.brushOpacity.fixed(3)).append(',')
    // The stroke list is part of the mask the user sees; its compact codec is already canonical.
    append(CutoutBrushCodec.signature(p.brush, p.brushHardness, p.brushOpacity)).append(',')
    // The segmentation METHOD and the colour-key settings decide WHICH pixels are foreground, so
    // they are matte inputs exactly like the cut point (a different key colour is a different mask).
    append(p.method).append(',')
    append(p.keyColor).append(',')
    append(p.keyTolerance.fixed(3)).append(',')
    append(p.keySoftness.fixed(3))
  }

  /** Rounds to [digits] decimals so a slider's float noise cannot trigger a re-segmentation. */
  private fun Float.fixed(digits: Int): String {
    if (!isFinite()) return "0"
    var scale = 1f
    repeat(digits) { scale *= 10f }
    return (kotlin.math.round(this * scale) / scale).toString()
  }
}

/**
 * The refinement engine's version. Part of every stored record: a matte produced by an older
 * refinement ABI is regenerated instead of being fed to a shader that now expects something else.
 */
object ClipCutoutEngine {
  const val VERSION = 1

  /** Longest side used for a still-image matte. Matches the live analysis resolution. */
  const val ANALYSIS_LONG_SIDE = 384

  /** Analysis grid for a still picture of [aspect] (width / height), never degenerate. */
  fun analysisSize(aspect: Float): Pair<Int, Int> {
    val a = if (aspect.isFinite() && aspect > 0.05f) aspect else 1f
    return if (a >= 1f) {
      Pair(ANALYSIS_LONG_SIDE, maxOf(16, kotlin.math.round(ANALYSIS_LONG_SIDE / a).toInt()))
    } else {
      Pair(maxOf(16, kotlin.math.round(ANALYSIS_LONG_SIDE * a).toInt()), ANALYSIS_LONG_SIDE)
    }
  }

  /** True when a clip's removal should be resolved once for the whole clip instead of per frame. */
  fun isClipLevel(clip: VideoClip?): Boolean = clip != null && !clip.isVideo && clip.isBackgroundRemoved
}
