package com.example.ui.components.animation

import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf

/**
 * Shared state between the Animation tool panels (bottom sheet) and the video preview surface.
 *
 * The Advanced Animation panel flips these modes; the [AnimationPreviewOverlay] mounted on the
 * preview reacts to them:
 *
 *  - [keyframeEditMode]: dragging anywhere on the preview moves the SELECTED object and records
 *    the position into a keyframe at the current playhead (direct manipulation, no panel round-trip).
 *  - [motionPathDrawMode]: the preview becomes a canvas; the user draws the motion path with
 *    their finger, the stroke grows live, then Confirm/Redraw/Cancel finishes it.
 *
 * All coordinates are engine space: X/Y normalized to the frame, -1..1, +Y pointing DOWN (the
 * same space posX/posY use everywhere in the render pipeline), so paths and keyframes are
 * aspect-ratio independent and identical between preview and export.
 */
object AnimationPanelBridge {

  /** Direct keyframe drag mode (Keyframes category). */
  var keyframeEditMode = mutableStateOf(false)

  /** Motion Path drawing mode (Motion Path category). */
  var motionPathDrawMode = mutableStateOf(false)

  /** True while a stroke is being drawn or waiting for Confirm/Redraw/Cancel. */
  var pathStrokePending = mutableStateOf(false)

  /** Live freehand stroke (engine space -1..1, +Y down) while drawing on the preview. */
  val strokePoints = mutableStateListOf<Pair<Float, Float>>()

  /** Last confirmed stroke, kept so Smoothness/Duration changes can re-apply the same shape. */
  var lastStroke = mutableStateOf<List<Pair<Float, Float>>>(emptyList())

  /** Whether the selected clip currently has a motion path (drives the guide rendering). */
  var hasMotionPath = mutableStateOf(false)

  /**
   * The clip the Animation panel is CURRENTLY targeting, resolved by the panel (real selection
   * or fallback). The preview overlay and the confirm path use it whenever the engine selection
   * is None, so a drawn path can never be silently discarded for lack of a selection.
   */
  var targetClipId = mutableStateOf<String?>(null)

  /** Display name of [targetClipId] ("Overlay: ...", "Text: ...", ...) for user feedback. */
  var targetName = mutableStateOf<String?>(null)

  /** Keyframe count of the selected clip (drives the Keyframes info line). */
  var keyframeCount = mutableStateOf(0)

  // ---- Motion Path settings (the ONLY three controls of the Motion Path category) ----

  /** Total movement time of the path, ms (Duration setting). */
  var pathDurationMs = mutableStateOf(3000L)

  /** Movement speed multiplier (Speed setting); travel span = duration / speed. */
  var pathSpeed = mutableStateOf(1.0f)

  /** 0..1 (Smoothness setting): higher = fewer nodes = smoother interpolation of the stroke. */
  var pathSmoothness = mutableStateOf(0.5f)

  /** Duration of the selected clip, used as the default travel-span ceiling. */
  var activeClipDuration = mutableStateOf(3000L)

  fun startPathDraw() {
    keyframeEditMode.value = false
    motionPathDrawMode.value = true
    pathStrokePending.value = true
    strokePoints.clear()
  }

  fun cancelPathDraw() {
    motionPathDrawMode.value = false
    pathStrokePending.value = false
    strokePoints.clear()
  }

  fun confirmPathStroke(): List<Pair<Float, Float>> {
    val stroke = strokePoints.toList()
    lastStroke.value = stroke
    motionPathDrawMode.value = false
    pathStrokePending.value = false
    strokePoints.clear()
    return stroke
  }

  fun redrawPath() {
    strokePoints.clear()
    pathStrokePending.value = true
    motionPathDrawMode.value = true
  }

  fun clearPath() {
    lastStroke.value = emptyList()
    hasMotionPath.value = false
    strokePoints.clear()
    pathStrokePending.value = false
    motionPathDrawMode.value = false
  }

  /** Leaves every preview edit mode (called when the panel closes or the category changes). */
  fun reset() {
    keyframeEditMode.value = false
    motionPathDrawMode.value = false
    pathStrokePending.value = false
    strokePoints.clear()
    targetClipId.value = null
    targetName.value = null
  }

  // ---- Path maths (object members - a companion inside an object is illegal) ----

  /**
   * Travel span for a confirmed path: Duration / Speed, capped by the clip duration so the
   * path always plays fully inside the selected object's own timeline window.
   */
  fun effectivePathSpanMs(): Long {
    val clipDur = activeClipDuration.value.coerceAtLeast(200L)
    val speed = pathSpeed.value.coerceIn(0.25f, 4f)
    return (pathDurationMs.value / speed).toLong().coerceIn(200L, clipDur)
  }

  /** Duration of the selected animatable clip (video/overlay/text/sticker) for path maths. */
  fun activeClipDurationMs(
    viewModel: com.example.ui.StudioViewModel,
    clipId: String
  ): Long {
    val t = viewModel.timelineEngine.timeline.value
    return t.videoClips.find { it.id == clipId }?.durationMs
      ?: t.overlayClips.find { it.id == clipId }?.durationMs
      ?: t.textClips.find { it.id == clipId }?.durationMs
      ?: t.stickerClips.find { it.id == clipId }?.durationMs
      ?: 3000L
  }
}
