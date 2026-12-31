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

    // Shapes are evaluated before effects so a targeted Body Effect can use the shape's own
    // visibility and timeline bounds, just like a sticker or overlay.
    val shapes = if (timeline.trackSettings[TrackType.SHAPE]?.isHidden != true) {
      timeline.shapeClips.filter {
        !it.isHidden && TimelineClipVisibility.isActiveAt(posMs, it.timelineStartMs, it.durationMs)
      }
    } else emptyList()

    // 6. Active Effects (Clip-local vs adjustment layer)
    val activeEffects = if (!isEffectHidden) {
      timeline.effectClips.filter { clip ->
        if (clip.isHidden) return@filter false
        val targetId = clip.targetClipId
        if (targetId == null) {
          return@filter TimelineClipVisibility.isActiveAt(posMs, clip.timelineStartMs, clip.durationMs)
        }
        val target = com.example.engine.effects.master.EffectLayerTarget.fromTimeline(timeline, targetId)
        val targetVisible = when (target?.kind) {
          com.example.engine.effects.master.EffectLayerKind.MAIN -> activeClip?.id == targetId
          com.example.engine.effects.master.EffectLayerKind.OVERLAY -> overlays.any { it.clip.id == targetId }
          com.example.engine.effects.master.EffectLayerKind.STICKER -> stickers.any { it.clip.id == targetId }
          com.example.engine.effects.master.EffectLayerKind.SHAPE -> shapes.any { it.id == targetId }
          null -> false
        }
        if (!targetVisible) return@filter false
        // Body presets are independently timed segments. Video/Photo looks retain their
        // historic host-clip window; both use the target's own bounds, never the main clip's.
        val bodySegment = com.example.engine.effects.master.MasterEffectRegistry.isClipBodyEffectType(clip.effectType)
        val windowStart = if (bodySegment) clip.timelineStartMs else target?.timelineStartMs ?: clip.timelineStartMs
        val windowDuration = if (bodySegment) clip.durationMs else target?.durationMs ?: clip.durationMs
        TimelineClipVisibility.isActiveAt(posMs, windowStart, windowDuration)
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
      activeShapes = shapes
    )
  }
}
