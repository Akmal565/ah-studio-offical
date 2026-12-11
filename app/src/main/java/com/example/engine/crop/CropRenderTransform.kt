package com.example.engine.crop

import com.example.domain.model.CropSettings
import com.example.domain.model.CropCanvasMode
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Pixel-space transform applied to one clip's crop window before that layer is composited.
 * Translation uses screen coordinates (positive X right, positive Y down); rotation uses the
 * Crop Tool convention (positive clockwise). The GPU adapter converts this affine transform to
 * NDC, while Canvas and Compose use the same pixel values directly.
 */
data class CropRenderTransform(
  val zoom: Float,
  val translationX: Float,
  val translationY: Float,
  val rotationDegrees: Float,
  val flipHorizontal: Boolean = false,
  val flipVertical: Boolean = false
) {
  companion object {
    val IDENTITY = CropRenderTransform(1f, 0f, 0f, 0f)
  }
}

/** Pure, renderer-independent crop placement shared by GPU, Canvas and direct-player previews. */
object CropRenderTransformResolver {
  /**
   * Resolves the transform that maps [crop]'s selected source window into [targetHalfWidthPx] ×
   * [targetHalfHeightPx]. `baseHalf*` are the unedited full-source half extents after source-fit;
   * `currentHalf*` additionally include the clip's existing scale/rotation. Passing target extents
   * of the project canvas produces the main-track crop; passing the full overlay extents keeps a
   * cropped PIP at its existing placement and size.
   */
  fun resolve(
    crop: CropSettings?,
    baseHalfWidthPx: Float,
    baseHalfHeightPx: Float,
    currentHalfWidthPx: Float = baseHalfWidthPx,
    currentHalfHeightPx: Float = baseHalfHeightPx,
    targetHalfWidthPx: Float,
    targetHalfHeightPx: Float
  ): CropRenderTransform? {
    val settings = crop?.normalized() ?: return null
    if (settings.isFullFrame) return null
    if (baseHalfWidthPx <= 0f || baseHalfHeightPx <= 0f ||
      targetHalfWidthPx <= 0f || targetHalfHeightPx <= 0f) return null

    val windowHalfWidth = baseHalfWidthPx * settings.widthFraction
    val windowHalfHeight = baseHalfHeightPx * settings.heightFraction
    val fitX = targetHalfWidthPx / windowHalfWidth.coerceAtLeast(1e-3f)
    val fitY = targetHalfHeightPx / windowHalfHeight.coerceAtLeast(1e-3f)
    val zoom = when (settings.canvasMode) {
      CropCanvasMode.FIT -> min(fitX, fitY)
      CropCanvasMode.FILL -> max(fitX, fitY)
    }.coerceIn(0.01f, 100f)

    // In normalized source-frame coordinates the window centre is (left-right, top-bottom)
    // relative to the frame centre. Transform that offset by the crop-only mirror and rotation,
    // then move the picture in the opposite direction so the selected window centre stays pinned
    // to the target centre. Omitting this step made off-centre crops drift when the crop ruler or
    // crop-only flips were used.
    val centerOffsetX = currentHalfWidthPx * (settings.left - settings.right)
    val centerOffsetY = currentHalfHeightPx * (settings.top - settings.bottom)
    val flipX = if (settings.flipHorizontal) -1f else 1f
    val flipY = if (settings.flipVertical) -1f else 1f
    val radians = Math.toRadians(settings.rotationDegrees.toDouble())
    val c = cos(radians).toFloat()
    val s = sin(radians).toFloat()
    val transformedCenterX = zoom * (c * flipX * centerOffsetX - s * flipY * centerOffsetY)
    val transformedCenterY = zoom * (s * flipX * centerOffsetX + c * flipY * centerOffsetY)
    return CropRenderTransform(
      zoom = zoom,
      translationX = -transformedCenterX,
      translationY = -transformedCenterY,
      rotationDegrees = settings.rotationDegrees,
      flipHorizontal = settings.flipHorizontal,
      flipVertical = settings.flipVertical
    )
  }

  /** Axis-aligned physical-pixel bounds of a centered rectangle after [rotationDegrees]. */
  fun rotatedPhysicalHalfExtents(
    halfWidthPx: Float,
    halfHeightPx: Float,
    rotationDegrees: Float
  ): Pair<Float, Float> {
    val radians = Math.toRadians(rotationDegrees.toDouble())
    val c = abs(cos(radians).toFloat())
    val s = abs(sin(radians).toFloat())
    return (halfWidthPx * c + halfHeightPx * s) to
      (halfWidthPx * s + halfHeightPx * c)
  }

  /** Axis-aligned physical-pixel extents of a quad represented by NDC half-scales. */
  fun rotatedNdcHalfExtentsInPixels(
    ndcHalfX: Float,
    ndcHalfY: Float,
    rotationDegrees: Float,
    viewportWidth: Int,
    viewportHeight: Int
  ): Pair<Float, Float> {
    if (viewportWidth <= 0 || viewportHeight <= 0) return 0f to 0f
    val ndc = rotatedPhysicalHalfExtents(ndcHalfX, ndcHalfY, rotationDegrees)
    return ndc.first * viewportWidth * 0.5f to ndc.second * viewportHeight * 0.5f
  }

  /** Stable aspect ratio helper for frame handles and test assertions. */
  fun aspect(width: Float, height: Float): Float = width / max(height, 1e-3f)
}
