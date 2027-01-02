package com.example.engine.effects.master

import com.example.domain.model.ShapeClip
import com.example.domain.model.StickerClip
import com.example.domain.model.Timeline
import com.example.domain.model.VideoClip

/** The concrete timeline layer an EffectClip can be attached to. */
enum class EffectLayerKind {
  MAIN,
  OVERLAY,
  SHAPE,
  STICKER,
}

/**
 * A target-independent view of a timeline layer.
 *
 * EffectClip already persists `targetClipId` as a string, but the old Effects engine only knew
 * about VideoClip (main + overlay). Shapes and stickers use different model classes and therefore
 * could not be committed or evaluated even though their ids are valid timeline ids. Keeping this
 * descriptor in one place lets the panel, engine and renderer agree on the target without changing
 * the persisted project format.
 */
data class EffectLayerTarget(
  val id: String,
  val kind: EffectLayerKind,
  val timelineStartMs: Long,
  val durationMs: Long,
  val videoClip: VideoClip? = null,
  val shapeClip: ShapeClip? = null,
  val stickerClip: StickerClip? = null,
) {
  val isVideo: Boolean get() = videoClip?.isVideo == true
  val isImage: Boolean get() = videoClip?.isVideo == false
  val isMedia: Boolean get() = videoClip != null

  /** Bundled character elements are the sticker family for which pose detection is meaningful. */
  val isHumanCharacterSticker: Boolean
    get() = stickerClip?.let { sticker ->
      sticker.elementCategory?.equals("characters", ignoreCase = true) == true ||
        sticker.elementId?.startsWith("characters_", ignoreCase = true) == true ||
        sticker.category?.equals("characters", ignoreCase = true) == true
    } == true

  /** Every visual layer can be rasterised for detection; a miss simply yields no pose. */
  val supportsPersonDetection: Boolean
    get() = videoClip != null || kind == EffectLayerKind.SHAPE || kind == EffectLayerKind.STICKER

  /**
   * The active clip-based BODY presets are verified on video and compositor-rasterised layers.
   * PHOTO clips are included too (20-agent compositing audit, Agent 07): a photo VideoClip
   * renders through the same mask stage chain as video, and its cutout is clip-level (analysed
   * once per clip, not per frame), so the still-image media path is a real pipeline, not an
   * unverified one. A ShapeClip/StickerClip is not a photo VideoClip.
   */
  val supportsBodyClipEffect: Boolean
    get() = isVideo || isImage || kind == EffectLayerKind.SHAPE || kind == EffectLayerKind.STICKER

  /** Shapes and stickers have a useful alpha/content mask even when no person is present. */
  val supportsContentMask: Boolean
    get() = kind == EffectLayerKind.SHAPE || kind == EffectLayerKind.STICKER || isImage

  /**
   * Whether this exact layer can execute [definition]. The layer-wide BODY capability above is
   * deliberately broader: mask FX can use layer alpha, while landmark overlays still need a real
   * video, photo, or character-sticker detection source. Keeping the definition in this check
   * prevents a successful commit from becoming a silent no-op on an arbitrary geometric shape.
   */
  fun supportsBodyEffect(definition: MasterEffectDefinition): Boolean = when {
    definition.bodyPreset != null || definition.processor == EffectProcessorKind.POSE_MESH_WARP -> isVideo
    definition.processor == EffectProcessorKind.POSE_CANVAS_OVERLAY -> isVideo || isImage || isHumanCharacterSticker
    definition.processor == EffectProcessorKind.BODY_SEGMENTATION_FX -> supportsBodyClipEffect
    else -> false
  }

  companion object {
    /** Resolves every supported layer type by its persisted timeline id. */
    fun fromTimeline(timeline: Timeline, id: String): EffectLayerTarget? {
      // MAIN_VIDEO and OVERLAY are different timeline lists. A VideoClip's trackIndex is a
      // lane/ordering hint, not a reliable type discriminator (main-track clips can be moved or
      // restored with a non-zero index). Resolve by list membership instead.
      timeline.videoClips.find { it.id == id }?.let { clip ->
        return forVideoClip(clip, overlay = false)
      }
      timeline.overlayClips.find { it.id == id }?.let { clip ->
        return forVideoClip(clip, overlay = true)
      }
      timeline.shapeClips.find { it.id == id }?.let { clip ->
        return EffectLayerTarget(
          id = id, kind = EffectLayerKind.SHAPE, timelineStartMs = clip.timelineStartMs,
          durationMs = clip.durationMs, shapeClip = clip,
        )
      }
      timeline.stickerClips.find { it.id == id }?.let { clip ->
        return EffectLayerTarget(
          id = id, kind = EffectLayerKind.STICKER, timelineStartMs = clip.timelineStartMs,
          durationMs = clip.durationMs, stickerClip = clip,
        )
      }
      return null
    }

    fun forVideoClip(clip: VideoClip, overlay: Boolean = false): EffectLayerTarget =
      EffectLayerTarget(
        id = clip.id,
        kind = if (overlay) EffectLayerKind.OVERLAY else EffectLayerKind.MAIN,
        timelineStartMs = clip.timelineStartMs,
        durationMs = clip.durationMs,
        videoClip = clip,
      )
  }
}
