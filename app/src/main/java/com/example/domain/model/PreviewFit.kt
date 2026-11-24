package com.example.domain.model

import kotlin.math.abs
import kotlin.math.min

/**
 * The ONE place that decides how a picture is fitted into a box for the editor preview.
 *
 * ## Why this object exists (the 16:9 "first clip looks zoomed out" bug)
 *
 * `EditorScreen.VideoPreviewSurface` sized the preview canvas with
 *
 * ```kotlin
 * Modifier.fillMaxHeight(0.98f).aspectRatio(aspectRatio.ratio, matchHeightConstraintsFirst = true)
 * ```
 *
 * `Modifier.aspectRatio()` resolves its size by matching ONE incoming constraint and deriving the
 * other axis from the ratio ([androidx.compose.foundation.layout.AspectRatioNode.findSize]). With
 * `matchHeightConstraintsFirst = true` it tried the - already forced - HEIGHT first: for a 16:9
 * project inside a portrait editor that asks for a canvas ~2.2x wider than the screen. The
 * width-bounded alternatives then fail (they would violate the forced height), so the modifier
 * falls through to its `enforceConstraints = false` branch, measures the content at the oversized
 * size and lets `layout()` coerce only the *reported* size. The content therefore stays oversized
 * and is clipped: the user sees a slice of the frame instead of the whole 16:9 composition, and the
 * picture reads as wrongly scaled / off-centre rather than at its normal display size.
 *
 * A canvas must be sized by the opposite rule: the largest box of the project aspect ratio that
 * fits the area. [containSize] is that rule, and [containsProjectCanvas] / [coverage] pin it so the
 * regression cannot return.
 *
 * Pure Kotlin (domain models only, no Android / Compose types) so the JVM tests and
 * `toolchain/verify/run_logic_tests.sh` execute the geometry that decides what the user sees.
 */
object PreviewFit {

  /**
   * Largest box with [aspect] (width / height) that fits [areaWidth] x [areaHeight], centred by the
   * caller. Never overflows the area on either axis and never shrinks below what the area allows -
   * one of the two returned sides always equals its area side.
   *
   * Non-positive inputs return `0f to 0f` (a first measurement pass / a parent that gives no room);
   * callers keep their previous layout in that case.
   */
  fun containSize(areaWidth: Float, areaHeight: Float, aspect: Float): Pair<Float, Float> {
    if (areaWidth <= 0f || areaHeight <= 0f) return 0f to 0f
    val safeAspect = if (aspect.isFinite() && aspect > 0f) aspect else 1f
    return if (areaWidth / safeAspect <= areaHeight) {
      areaWidth to areaWidth / safeAspect
    } else {
      areaHeight * safeAspect to areaHeight
    }
  }

  /**
   * Contain fit of a picture into a box as per-axis scales, the form a `TextureView` transform (or
   * any bitmap/graphics layer) needs: the axis with room to spare letters, the other is 1f.
   *
   * The preview player layer used to inline this arithmetic; it lives here so the player, the tests
   * and the documented contract cannot drift apart. Aspect ratio is always preserved - the two
   * factors are uniform in effect because the smaller one is what bounds the picture.
   */
  fun fitAxes(contentWidth: Float, contentHeight: Float, boxWidth: Float, boxHeight: Float): Pair<Float, Float> {
    if (contentWidth <= 0f || contentHeight <= 0f || boxWidth <= 0f || boxHeight <= 0f) return 1f to 1f
    val contentAspect = contentWidth / contentHeight
    val boxAspect = boxWidth / boxHeight
    return if (contentAspect > boxAspect) {
      // Content is wider than the box -> letterbox top & bottom.
      1f to boxAspect / contentAspect
    } else {
      // Content is taller than the box -> pillarbox left & right.
      contentAspect / boxAspect to 1f
    }
  }

  /**
   * Uniform contain (FIT) scale of a picture into a box: 1f means the picture already fills the box
   * on one axis and shows completely with bars on the other. This is the "normal" size - the scale a
   * clip must have when it is first added, with no extra zoom-out factor applied on top.
   */
  fun fitScale(
    contentWidth: Float,
    contentHeight: Float,
    boxWidth: Float,
    boxHeight: Float
  ): Float {
    if (contentWidth <= 0f || contentHeight <= 0f || boxWidth <= 0f || boxHeight <= 0f) return 1f
    return min(boxWidth / contentWidth, boxHeight / contentHeight)
  }

  /**
   * True when ([canvasWidth], [canvasHeight]) really is the contain size of a [expectedAspect]
   * canvas inside [areaWidth] x [areaHeight]: it fits on both axes (within [tolerancePx] of
   * rounding), keeps the project aspect (within [aspectTolerance] relative error) and one axis
   * touches its area side - i.e. the user sees the WHOLE composition at the largest size the area
   * allows, not a clipped or needlessly small slice of it.
   */
  fun containsProjectCanvas(
    canvasWidth: Float,
    canvasHeight: Float,
    areaWidth: Float,
    areaHeight: Float,
    expectedAspect: Float,
    tolerancePx: Float = 1.5f,
    aspectTolerance: Float = 0.01f
  ): Boolean {
    if (canvasWidth <= 0f || canvasHeight <= 0f || areaWidth <= 0f || areaHeight <= 0f) return false
    if (canvasWidth > areaWidth + tolerancePx) return false
    if (canvasHeight > areaHeight + tolerancePx) return false
    if (expectedAspect.isFinite() && expectedAspect > 0f) {
      val actual = canvasWidth / canvasHeight
      if (abs(actual - expectedAspect) > aspectTolerance * expectedAspect) return false
    }
    val fitsWidth = abs(canvasWidth - areaWidth) <= tolerancePx
    val fitsHeight = abs(canvasHeight - areaHeight) <= tolerancePx
    return fitsWidth || fitsHeight
  }

  /** Fraction of the preview area the canvas covers per axis; 1f means it fills that axis. */
  fun coverage(canvasWidth: Float, canvasHeight: Float, areaWidth: Float, areaHeight: Float): Pair<Float, Float> {
    if (areaWidth <= 0f || areaHeight <= 0f) return 0f to 0f
    return (canvasWidth / areaWidth) to (canvasHeight / areaHeight)
  }

  /**
   * Display dimensions of a source after its rotation is applied - the size the compositor and the
   * player layer fit into the project canvas. A clip's coded frame is `width x height`, so a
   * 90/270 rotation (metadata or a user rotate) shows with swapped axes. Takes primitives rather
   * than a clip so this file stays pure geometry with no timeline-model dependency.
   */
  fun displaySize(width: Int, height: Int, rotationDegrees: Int): Pair<Int, Int> =
    AspectRatio.resolveEffectiveDimensions(width, height, rotationDegrees)

  /** Aspect the source is actually displayed with (rotation applied); 1f for a missing size. */
  fun displayAspect(width: Int, height: Int, rotationDegrees: Int = 0): Float {
    val (w, h) = displaySize(width, height, rotationDegrees)
    return if (h > 0) w.toFloat() / h else 1f
  }
}
