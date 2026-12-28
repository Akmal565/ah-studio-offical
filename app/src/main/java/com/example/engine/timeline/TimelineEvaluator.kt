package com.example.engine.timeline

import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import com.example.domain.model.*
import com.example.engine.KeyframeInterpolator
import com.example.engine.composition.*
import com.example.engine.composition.ColorFilterGenerator
import com.example.engine.composition.VideoEffectRenderer
import com.example.engine.controller.PreviewMixPolicy
import com.example.engine.text.TextLayerRenderer

/**
 * Authoritative Timeline Evaluator.
 * Given an authoritative Timeline and timestamp, calculates the exact frame state.
 * Both Preview and Export must use this EXACT evaluator to guarantee preview/export parity.
 */
class TimelineEvaluator {

  fun evaluate(timeline: Timeline, timeMs: Long): TimelineFrameState {
    return com.example.engine.ai.TrackingEvalContext.withTimeline(timeline) {
      evaluateWithTrackingContext(timeline, timeMs)
    }
  }

  private fun evaluateWithTrackingContext(timeline: Timeline, timeMs: Long): TimelineFrameState {
    val posMs = timeMs.coerceAtLeast(0L)

    val isTextHidden = timeline.trackSettings[TrackType.TEXT]?.isHidden == true
    val isStickerHidden = timeline.trackSettings[TrackType.STICKER]?.isHidden == true
    val isEffectHidden = timeline.trackSettings[TrackType.EFFECT]?.isHidden == true

    // 1. Main Video Clip
    val activeClip = TimelineClipVisibility.mainAt(timeline, posMs)
    val sourcePosMs = activeClip?.timelineToSourceMs(posMs) ?: 0L
    val activeTransition = TimelineClipVisibility.transitionAt(timeline, posMs)?.let {
      ComposedTransition(it.transition.type, it.progress, it.clipBefore, it.clipAfter)
    }

    // Active overlays retain their legacy default order until a project specifies a visual stack.
    val overlays = TimelineClipVisibility.overlaysAt(timeline, posMs)
      .sortedWith(compareBy({ it.trackIndex }, { it.timelineStartMs })).map { clip ->
        val rel = posMs - clip.timelineStartMs
        val kf = KeyframeInterpolator.interpolate(clip, rel)
        ComposedOverlay(
          clip = clip,
          sourcePosMs = clip.timelineToSourceMs(posMs),
          posX = kf.posX,
          posY = kf.posY,
          scaleX = kf.scaleX,
          scaleY = kf.scaleY,
          rotation = kf.rotation,
          opacity = kf.opacity,
          blendMode = clip.blendMode,
          blur = kf.blur,
          brightness = kf.brightness,
          contrast = kf.contrast,
          saturation = kf.saturation,
          effectParam = kf.effectParam,
          rotationX = kf.rotationX,
          rotationY = kf.rotationY,
          depthZ = kf.depthZ,
          perspective = kf.perspective
        )
      }

    // 4. Active Text Layers
    val texts = if (!isTextHidden) {
      timeline.textClips.filter {
        !it.isHidden && TimelineClipVisibility.isActiveAt(posMs, it.timelineStartMs, it.durationMs)
      }.sortedWith(compareBy({ it.trackIndex }, { it.timelineStartMs })).map { clip ->
        val relMs = posMs - clip.timelineStartMs
        val kf = KeyframeInterpolator.interpolate(clip, relMs)
        val effectiveClip = if (clip.keyframes.isNotEmpty() || !clip.trackBindJson.isNullOrBlank() ||
          clip.anim3d.hasAnimation || clip.animation.hasAnimation
        ) {
          clip.copy(
            posX = kf.posX,
            posY = kf.posY,
            scale = kf.scale,
            rotation = kf.rotation,
            opacity = kf.opacity,
            trackBindJson = null,
            keyframes = emptyList(),
            // The fold above already consumed keyframes, the 3D animation and the settings-driven
            // Normal animation (they are inside kf). Clear them so TextLayerRenderer's own legacy
            // entrance block cannot apply the same motion a second time on top.
            anim3d = Clip3DAnimation(),
            animation = ClipAnimationSettings()
          )
        } else clip
        val state = TextLayerRenderer.evaluateAnimation(effectiveClip, posMs)
        ComposedText(
          clip = effectiveClip,
          posX = state.posX,
          posY = state.posY,
          scale = state.scale,
          rotation = state.rotation,
          opacity = state.opacity,
          currentPosMs = posMs,
          rotationX = kf.rotationX,
          rotationY = kf.rotationY,
          depthZ = kf.depthZ,
          perspective = kf.perspective
        )
      }
    } else emptyList()

    // 5. Active Stickers
    val stickers = if (!isStickerHidden) {
      timeline.stickerClips.filter {
        !it.isHidden && TimelineClipVisibility.isActiveAt(posMs, it.timelineStartMs, it.durationMs)
      }.map { clip ->
        val state = StickerLayerRenderer.evaluateAnimation(clip, posMs)
        ComposedSticker(
          clip = clip,
          posX = state.posX,
          posY = state.posY,
          scale = state.scale,
          rotation = state.rotation,
          opacity = state.opacity,
          rotationX = state.rotationX,
          rotationY = state.rotationY,
          depthZ = state.depthZ,
          perspective = state.perspective
        )
      }
    } else emptyList()

    // 6. Active Effects (Clip-local vs adjustment layer)
    val activeEffects = if (!isEffectHidden) {
      timeline.effectClips.filter { clip ->
        !clip.isHidden && when {
          clip.targetClipId != null &&
            com.example.engine.effects.master.MasterEffectRegistry.isClipBodyEffectType(clip.effectType) -> {
            // Body effects are real timeline segments, not clip-wide flags. The target can
            // also be a visible overlay; use the effect's own half-open interval in both
            // preview and export, rather than applying it for the whole main clip.
            val targetVisible = activeClip?.id == clip.targetClipId ||
              overlays.any { it.clip.id == clip.targetClipId }
            targetVisible && posMs >= clip.timelineStartMs &&
              posMs < clip.timelineStartMs + clip.durationMs
          }
          clip.targetClipId != null -> {
            // OVERLAY TARGETS (the audit's silent-no-op finding): a Video/Photo effect committed
            // onto an overlay clip used to match ONLY the main clip here, so the commit
            // succeeded and the effect never rendered in preview OR export. Mirror the body
            // branch: the target may be the active main clip or a visible overlay, and the
            // effect uses its OWN half-open window in both cases.
            val targetOverlay = overlays.firstOrNull { it.clip.id == clip.targetClipId }
            val targetVisible = (activeClip != null && activeClip.id == clip.targetClipId) ||
              targetOverlay != null
            val windowStart = targetOverlay?.clip?.timelineStartMs ?: activeClip?.timelineStartMs
            val windowDuration = targetOverlay?.clip?.durationMs ?: activeClip?.durationMs
            targetVisible && windowStart != null && windowDuration != null &&
              posMs >= windowStart && posMs < windowStart + windowDuration
          }
          else -> posMs >= clip.timelineStartMs && posMs < clip.timelineStartMs + clip.durationMs
        }
      }.sortedBy { it.timelineStartMs }.map { clip ->
        val relTime = (posMs - clip.timelineStartMs).coerceAtLeast(0L)
        val intensity = KeyframeInterpolator.interpolateEffectIntensity(clip, relTime)
        ComposedEffect(
          clip = clip,
          effectType = clip.effectType,
          intensity = intensity,
          timeInEffectMs = relTime,
          progress = (relTime.toFloat() / clip.durationMs.coerceAtLeast(1L)).coerceIn(0f, 1f)
        )
      }
    } else emptyList()

    // 7. Active Audio Clips (track mute/solo — hide does not silence, matching export mix)
    val hasClipSolo = timeline.audioClips.any { it.isSolo }
    val activeAudios = timeline.audioClips.filter { clip ->
      !clip.isHidden &&
        PreviewMixPolicy.audioClipGain(clip, timeline, hasClipSolo) > 0f &&
        posMs >= clip.timelineStartMs && posMs < clip.timelineStartMs + clip.durationMs
    }

    // 8. Adjustments & Color Filters
    val baseMatrix = ColorFilterGenerator.createCombinedMatrix(activeClip.effectiveAdjustments(timeline), FilterSettings(), activeClip?.filter)
    val colorMatrix = ColorMatrix(baseMatrix)
    if (activeEffects.isNotEmpty()) {
      // This colour filter paints the MAIN bitmap on the canvas fallback path. Only the effects
      // aimed at the whole frame (no target) or at the active main clip belong here: an effect
      // committed on an OVERLAY used to be concatenated into the main picture's filter too,
      // bleeding the overlay's look across the base layer. Overlays receive their own matrix in
      // VideoCompositionEngine.drawOverlay (canvas) / GpuCompositionRenderer (GPU path).
      val mainScopedClips = com.example.engine.composition.EffectTargetScoping
        .compositeWide(activeEffects, activeClip?.id)
        .map { it.clip }
      val effectMat = VideoEffectRenderer.calculateEffectColorMatrix(mainScopedClips, posMs)
      if (effectMat != null) {
        colorMatrix.postConcat(effectMat)
      }
    }
    val colorFilter = ColorMatrixColorFilter(colorMatrix)

    // 9. Keyframe Transform for Main Clip
    val activeClipTransform = if (activeClip != null) {
      val rel = posMs - activeClip.timelineStartMs
      KeyframeInterpolator.interpolate(activeClip, rel)
    } else null

    return TimelineFrameState(
      timestampMs = posMs,
      activeVideoClip = activeClip,
      clipSourcePosMs = sourcePosMs,
      activeOverlays = overlays,
      activeTexts = texts,
      activeStickers = stickers,
      activeEffects = activeEffects,
      activeAudios = activeAudios,
      activeTransition = activeTransition,
      activeClipTransform = activeClipTransform,
      colorMatrix = colorMatrix,
      colorFilter = colorFilter,
      activeMasks = activeClip?.let { clip ->
        mapOf(
          clip.id to com.example.engine.ai.OverlayTrackCodec.applyToMask(
            clip.mask,
            clip.motionTrackJson,
            sourcePosMs * 1000L
          )
        )
      } ?: emptyMap(),
      trackVisibility = timeline.trackSettings.mapValues { !it.value.isHidden },
      trackMute = timeline.trackSettings.mapValues { it.value.isMuted },
      trackSolo = timeline.trackSettings.mapValues { it.value.isSolo },
      zOrder = overlays.map { it.clip.trackIndex }.distinct(),
      visualLayerOrder = com.example.engine.layers.LayerOrdering.visualIds(timeline),
      activeShapes = timeline.shapeClips.filter {
        timeline.trackSettings[TrackType.SHAPE]?.isHidden != true && !it.isHidden &&
          TimelineClipVisibility.isActiveAt(posMs, it.timelineStartMs, it.durationMs)
      }
    )
  }
}
