package com.example.engine.gestures

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure, Android-free maths for the editor's ONE touch-gesture detector
 * (`InteractiveTransformOverlay.detectElementTouchGestures`). Kept in the engine package (not in
 * the UI) so the JVM test harness executes the exact same formulas the device uses — a regression
 * in the drag mapping or the focal-point scaling fails here instead of only on a phone.
 *
 * ## Coordinate convention (the ONE rule this object enforces)
 *
 * Every visual object is posed in NORMALIZED CENTERED units: `pos = (parentPx - parentCenter) /
 * (parentHalf)`, so `pos = 0` is the preview center and `pos = 1` is the parent's edge. The
 * gesture detector receives pointer positions in the element's LOCAL layer space (Compose applies
 * the element's `graphicsLayer` scale + rotation to hit-tested children), so every conversion is:
 *
 * - delta:  `screen = S(sx, sy) · R(rotation) · local`
 * - point:  `screen = center + S · R · (local - localHalf)`   (pivot = element center)
 * - focal:  `focalNorm = (screenPx · 2 / parentSize) - 1`
 *
 * Never mix raw screen pixels with pose units — that mixing was the root cause of the old
 * "object does not stay under the finger" bugs.
 */
object TransformGestureMath {

  /** Index layout of the geometry scratch array the UI layer fills per gesture. */
  const val GEO_CENTER_X = 0
  const val GEO_CENTER_Y = 1
  const val GEO_HALF_WIDTH = 2
  const val GEO_HALF_HEIGHT = 3
  const val GEO_SCALE_X = 4
  const val GEO_SCALE_Y = 5
  const val GEO_SIZE = 6

  /** Two-finger gesture is a transform only past this spread (px); below it we only baseline. */
  const val PINCH_BASELINE_MIN_PX = 10f

  /** Per-flush deadbands: accumulated scale change / rotation change that triggers a commit. */
  const val SCALE_FLUSH_THRESHOLD = 0.003f
  const val ROTATION_FLUSH_THRESHOLD_DEG = 1.0f

  /**
   * Maps a LOCAL layer-space delta to the parent-screen delta the finger really travelled:
   * `screen = S(sx, sy) · R(rot) · local`. The rotation matrix uses the same Y-down,
   * clockwise-positive convention as Compose `rotationZ`, so no sign flip is needed.
   * Results are written into [out] (`out[0] = dx`, `out[1] = dy`) — allocation-free for the
   * per-event hot path.
   */
  fun mapLocalDeltaToScreen(
    localDx: Float,
    localDy: Float,
    scaleX: Float,
    scaleY: Float,
    cosDeg: Float,
    sinDeg: Float,
    out: FloatArray
  ) {
    val rx = localDx * cosDeg - localDy * sinDeg
    val ry = localDx * sinDeg + localDy * cosDeg
    out[0] = rx * scaleX
    out[1] = ry * scaleY
  }

  /**
   * Maps an absolute LOCAL layer-space point to the parent-screen point. The layer pivots on the
   * element center, so the local point is expressed relative to the element's half extents
   * ([localHalfWidth]/[localHalfHeight]) before the scale/rotation is applied.
   */
  fun mapLocalPointToScreen(
    localX: Float,
    localY: Float,
    centerX: Float,
    centerY: Float,
    localHalfWidth: Float,
    localHalfHeight: Float,
    scaleX: Float,
    scaleY: Float,
    cosDeg: Float,
    sinDeg: Float,
    out: FloatArray
  ) {
    val relX = localX - localHalfWidth
    val relY = localY - localHalfHeight
    val rx = (relX * cosDeg - relY * sinDeg) * scaleX
    val ry = (relX * sinDeg + relY * cosDeg) * scaleY
    out[0] = centerX + rx
    out[1] = centerY + ry
  }

  /**
   * Converts a parent-screen point to the normalized centered pose units every clip's
   * `posX`/`posY` use. Results into [out] (`out[0] = x`, `out[1] = y`).
   */
  fun screenPointToNormalized(
    screenX: Float,
    screenY: Float,
    parentWidthPx: Float,
    parentHeightPx: Float,
    out: FloatArray
  ) {
    out[0] = (screenX * 2f) / parentWidthPx - 1f
    out[1] = (screenY * 2f) / parentHeightPx - 1f
  }

  /** Converts a parent-screen DELTA to the same normalized centered units (no centering offset). */
  fun screenDeltaToNormalized(
    screenDx: Float,
    screenDy: Float,
    parentWidthPx: Float,
    parentHeightPx: Float,
    out: FloatArray
  ) {
    out[0] = (screenDx * 2f) / parentWidthPx
    out[1] = (screenDy * 2f) / parentHeightPx
  }

  /**
   * Scales a pose around a focal point: the pose value AT [focalNorm] stays exactly where it is
   * while everything else stretches away from it. `[focalNorm]` = 0 is the CANVAS center (the
   * normalized units are centered), so `pos * factor` scales about the canvas — passing the
   * element's own position as the focal keeps the element pinned under the fingers. Callers
   * without a gesture focal (corner-handle drags) must pass the current position (or keep the
   * pose unchanged), never 0. This is what keeps the picture under the user's fingers during a
   * pinch instead of drifting out from under them.
   */
  fun focalScaledPosition(focalNorm: Float, posNorm: Float, factor: Float): Float =
    focalNorm + (posNorm - focalNorm) * factor

  /**
   * Unwraps an atan2 angle delta to (-180, 180]: crossing the ±180° branch cut reads as a ~-360°
   * jump on the raw subtraction; the unwrap turns it back into the small real rotation so the
   * object never snaps a full turn when the two-finger line crosses the horizontal axis.
   */
  fun angleDeltaDegrees(currentDegrees: Float, previousDegrees: Float): Float {
    var delta = currentDegrees - previousDegrees
    while (delta <= -180f) delta += 360f
    while (delta > 180f) delta -= 360f
    return delta
  }

  /**
   * Snaps [angleDegrees] to the nearest multiple of [snapStepDegrees]. A step of
   * `<= 0` disables snapping (returns the angle unchanged) — snapping is opt-in per call site.
   */
  fun snapDegrees(angleDegrees: Float, snapStepDegrees: Float): Float {
    if (snapStepDegrees <= 0f) return angleDegrees
    return (angleDegrees / snapStepDegrees).roundToInt().toFloat() * snapStepDegrees
  }

  /** Clamps a user scale into [minScale, maxScale]. */
  fun clampScale(scale: Float, minScale: Float, maxScale: Float): Float =
    scale.coerceIn(minScale, maxScale)

  /** Pointer spread between the two active fingers (px). */
  fun pointerSpread(x1: Float, y1: Float, x2: Float, y2: Float): Float =
    kotlin.math.hypot(x2 - x1, y2 - y1).let { if (it.isNaN()) 0f else it }
}
