package com.example.engine.crop

import com.example.domain.model.CropGeometry
import com.example.domain.model.CropSettings
import kotlin.math.max

/** Which edge(s) of the crop window a one-finger gesture owns. */
data class CropHandle(
  val moveWindow: Boolean = false,
  val left: Boolean = false,
  val top: Boolean = false,
  val right: Boolean = false,
  val bottom: Boolean = false
) {
  companion object {
    val MOVE = CropHandle(moveWindow = true)
    val LEFT = CropHandle(left = true)
    val TOP = CropHandle(top = true)
    val RIGHT = CropHandle(right = true)
    val BOTTOM = CropHandle(bottom = true)
    val TOP_LEFT = CropHandle(left = true, top = true)
    val TOP_RIGHT = CropHandle(top = true, right = true)
    val BOTTOM_LEFT = CropHandle(left = true, bottom = true)
    val BOTTOM_RIGHT = CropHandle(right = true, bottom = true)
  }
}

/** Pure crop-edit reducers; pointer coordinates are normalized by the crop-window preview bounds. */
object CropEditGeometry {
  private const val MIN_WINDOW = 0.01f

  /**
   * Moves the selected window or one/more edges. [deltaX]/[deltaY] are full-source-frame
   * fractions (not output-canvas fractions). An optional [lockedAspect] is width/height in source
   * pixels and keeps the chosen preset while resizing.
   */
  fun drag(
    crop: CropSettings,
    handle: CropHandle,
    deltaX: Float,
    deltaY: Float,
    frameWidth: Float,
    frameHeight: Float,
    lockedAspect: Float? = null
  ): CropSettings {
    if (frameWidth <= 0f || frameHeight <= 0f) return crop
    val current = crop.normalized()
    val next = if (handle.moveWindow) {
      val width = current.widthFraction
      val height = current.heightFraction
      val left = (current.left + deltaX).coerceIn(0f, 1f - width)
      val top = (current.top + deltaY).coerceIn(0f, 1f - height)
      current.copy(left = left, top = top, right = 1f - left - width, bottom = 1f - top - height)
    } else {
      var left = current.left
      var top = current.top
      var right = current.right
      var bottom = current.bottom
      if (handle.left) left = (left + deltaX).coerceIn(0f, 1f - right - MIN_WINDOW)
      if (handle.right) right = (right - deltaX).coerceIn(0f, 1f - left - MIN_WINDOW)
      if (handle.top) top = (top + deltaY).coerceIn(0f, 1f - bottom - MIN_WINDOW)
      if (handle.bottom) bottom = (bottom - deltaY).coerceIn(0f, 1f - top - MIN_WINDOW)
      current.copy(left = left, top = top, right = right, bottom = bottom)
    }
    return constrain(next, frameWidth, frameHeight, lockedAspect)
  }

  /**
   * Pinch zooms the source beneath the crop frame; a spreading gesture (>1) narrows the source
   * window. Pan fractions are measured in the *current crop window* and move the selected window
   * in the direction of the fingers.
   */
  fun pinch(
    crop: CropSettings,
    zoom: Float,
    panXWindowFraction: Float,
    panYWindowFraction: Float,
    focusXInWindow: Float,
    focusYInWindow: Float,
    frameWidth: Float,
    frameHeight: Float,
    lockedAspect: Float? = null
  ): CropSettings {
    if (frameWidth <= 0f || frameHeight <= 0f) return crop
    val current = crop.normalized()
    val safeZoom = zoom.coerceIn(0.25f, 4f)
    val width = current.widthFraction
    val height = current.heightFraction
    val focalX = current.left + width * focusXInWindow.coerceIn(0f, 1f)
    val focalY = current.top + height * focusYInWindow.coerceIn(0f, 1f)
    val focusX = focusXInWindow.coerceIn(0f, 1f)
    val focusY = focusYInWindow.coerceIn(0f, 1f)
    val nextWidth = (width / safeZoom).coerceIn(MIN_WINDOW, 1f)
    val nextHeight = (height / safeZoom).coerceIn(MIN_WINDOW, 1f)
    // Keep the source detail under the centroid fixed as the window changes size, then move the
    // selection with the fingers. This is the inverse of panning the picture under a fixed frame.
    val left = (focalX - focusX * nextWidth + panXWindowFraction * width).coerceIn(0f, 1f - nextWidth)
    val top = (focalY - focusY * nextHeight + panYWindowFraction * height).coerceIn(0f, 1f - nextHeight)
    val next = current.copy(
      left = left,
      top = top,
      right = 1f - left - nextWidth,
      bottom = 1f - top - nextHeight
    )
    return constrain(next, frameWidth, frameHeight, lockedAspect)
  }

  /** Applies preset ratio and rotated-frame coverage constraints after every edit. */
  fun constrain(
    crop: CropSettings,
    frameWidth: Float,
    frameHeight: Float,
    lockedAspect: Float? = null
  ): CropSettings {
    val normalized = crop.normalized()
    val ratioAdjusted = lockedAspect?.takeIf { it > 0f }?.let {
      CropGeometry.enforceAspect(normalized, frameWidth, frameHeight, it)
    } ?: normalized
    return CropGeometry.clampWindow(ratioAdjusted, frameWidth, frameHeight)
      .normalized()
  }

  /** Prevents rounding from collapsing one axis after an extreme edge drag. */
  fun hasUsableWindow(crop: CropSettings): Boolean =
    crop.widthFraction >= MIN_WINDOW && crop.heightFraction >= MIN_WINDOW
}
