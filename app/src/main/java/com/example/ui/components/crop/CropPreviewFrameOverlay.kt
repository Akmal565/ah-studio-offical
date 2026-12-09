package com.example.ui.components.crop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import com.example.domain.model.CropSettings
import com.example.engine.crop.CropEditGeometry
import com.example.engine.crop.CropHandle
import com.example.ui.theme.CyanAccent
import kotlin.math.abs
import kotlin.math.hypot

/**
 * The media layer's placement inside the preview canvas, in the canvas' OWN local units.
 *
 * The crop frame is drawn as a sibling of the media layer, so it must reproduce that layer's
 * transform (keyframe scale/rotation/position, Flip-tool flips, effect motion and transition
 * pose) but WITHOUT the crop zoom/translation: the preview shows the full source while the Crop
 * tool is open, and the window the user drags is the real crop window.
 *
 * Translations are fractions of the canvas size, exactly like the media layer's
 * `posX * size.width` terms, so the overlay can resolve them against its own size.
 */
data class CropPreviewLayerTransform(
  val scaleX: Float,
  val scaleY: Float,
  val rotationDegrees: Float,
  val translationXFraction: Float,
  val translationYFraction: Float,
  val flipHorizontal: Boolean = false,
  val flipVertical: Boolean = false
) {
  companion object {
    /** Identity: the caller already sits inside the transformed layer (overlay PIP box). */
    val IDENTITY = CropPreviewLayerTransform(
      scaleX = 1f,
      scaleY = 1f,
      rotationDegrees = 0f,
      translationXFraction = 0f,
      translationYFraction = 0f
    )
  }
}

/**
 * Touch-controlled crop window drawn straight on the video preview.
 *
 * Replaces the Crop panel's small in-panel editor: the frame, grid and handles live on the real
 * picture, so "drag the frame, an edge, or pinch" works on the video screen itself. The window is
 * the same normalized [CropSettings] the renderers use; every gesture publishes a preview-only
 * draft through [onCropChanged] and Apply commits it as one undo step.
 */
@Composable
fun CropPreviewFrameOverlay(
  clipId: String,
  crop: CropSettings,
  /** Aspect of the contain-fitted source frame (natural-rotation-corrected width / height). */
  sourceAspectRatio: Float,
  transform: CropPreviewLayerTransform,
  lockedAspect: Float?,
  enabled: Boolean,
  onCropChanged: (CropSettings) -> Unit,
  /**
   * True on the full-canvas preview: a touch only becomes a crop gesture when it starts inside the
   * contain-fitted source frame, so the letterbox margins still reach the layers below (PIP
   * selection, tap-to-deselect) instead of being swallowed by this overlay.
   */
  startInsideFrame: Boolean = false,
  modifier: Modifier = Modifier
) {
  val latestCrop by rememberUpdatedState(crop)
  val latestAspect by rememberUpdatedState(lockedAspect)
  val latestCallback by rememberUpdatedState(onCropChanged)
  val latestTransform by rememberUpdatedState(transform)

  Canvas(
    modifier = modifier
      .fillMaxSize()
      .graphicsLayer {
        val t = latestTransform
        scaleX = t.scaleX * if (t.flipHorizontal) -1f else 1f
        scaleY = t.scaleY * if (t.flipVertical) -1f else 1f
        rotationZ = t.rotationDegrees
        translationX = t.translationXFraction * size.width
        translationY = t.translationYFraction * size.height
      }
      .testTag("crop_preview_frame_overlay")
      .then(
        if (enabled) {
          Modifier.pointerInput(clipId, sourceAspectRatio, lockedAspect, startInsideFrame) {
            detectCropWindowGestures(
              sourceAspectRatio = sourceAspectRatio,
              cropProvider = { latestCrop },
              aspectProvider = { latestAspect },
              onChanged = { latestCallback(it) },
              shouldStartGesture = { position, frame ->
                !startInsideFrame || frame.contains(position)
              }
            )
          }
        } else {
          Modifier
        }
      )
  ) {
    drawCropWindow(crop, sourceAspectRatio)
  }
}

/** Dimmed outside, rule-of-thirds grid, cyan window border and the eight frame handles. */
fun DrawScope.drawCropWindow(crop: CropSettings, sourceAspectRatio: Float) {
  val safeAspect = sourceAspectRatio.coerceIn(0.05f, 20f)
  val frame = cropFrameRect(size.width, size.height, safeAspect)
  val window = cropWindowRect(frame, crop.normalized())
  val dim = Color.Black.copy(alpha = 0.56f)
  if (window.top > frame.top) {
    drawRect(dim, Offset(frame.left, frame.top), androidx.compose.ui.geometry.Size(frame.width, window.top - frame.top))
  }
  if (window.bottom < frame.bottom) {
    drawRect(dim, Offset(frame.left, window.bottom), androidx.compose.ui.geometry.Size(frame.width, frame.bottom - window.bottom))
  }
  if (window.left > frame.left) {
    drawRect(dim, Offset(frame.left, window.top), androidx.compose.ui.geometry.Size(window.left - frame.left, window.height))
  }
  if (window.right < frame.right) {
    drawRect(dim, Offset(window.right, window.top), androidx.compose.ui.geometry.Size(frame.right - window.right, window.height))
  }

  drawRect(
    Color.White.copy(alpha = 0.58f),
    Offset(frame.left, frame.top),
    androidx.compose.ui.geometry.Size(frame.width, frame.height),
    style = Stroke(1.dp.toPx())
  )

  val gridColor = Color.White.copy(alpha = 0.5f)
  for (i in 1..2) {
    val x = window.left + window.width * i / 3f
    val y = window.top + window.height * i / 3f
    drawLine(gridColor, Offset(x, window.top), Offset(x, window.bottom), strokeWidth = 0.8.dp.toPx())
    drawLine(gridColor, Offset(window.left, y), Offset(window.right, y), strokeWidth = 0.8.dp.toPx())
  }

  drawRect(
    CyanAccent,
    Offset(window.left, window.top),
    androidx.compose.ui.geometry.Size(window.width, window.height),
    style = Stroke(1.6.dp.toPx())
  )

  val handleRadius = 4.dp.toPx()
  val points = listOf(
    Offset(window.left, window.top),
    Offset(window.center.x, window.top),
    Offset(window.right, window.top),
    Offset(window.right, window.center.y),
    Offset(window.right, window.bottom),
    Offset(window.center.x, window.bottom),
    Offset(window.left, window.bottom),
    Offset(window.left, window.center.y)
  )
  points.forEach { point ->
    drawCircle(Color.White, handleRadius, point)
    drawCircle(CyanAccent, handleRadius, point, style = Stroke(1.dp.toPx()))
  }
}

/**
 * The ONE crop gesture detector, shared by the preview overlay and an overlay (PIP) clip's box.
 *
 * - drag inside the window moves it, drag an edge/corner resizes it (aspect-locked when a preset
 *   is active);
 * - two fingers pinch to zoom the source under the fixed window and pan it with the centroid.
 *
 * Pointer positions are in the node's local coordinates, i.e. the contain-fitted source frame, so
 * the same reducer contract as the old panel editor applies unchanged.
 *
 * [shouldStartGesture] decides whether a touch that BEGAN at [Offset] (local coordinates, same
 * space as [frame]) is a crop gesture at all. Returning false leaves the touch unconsumed, so the
 * layers underneath - a PIP box, tap-to-deselect - still receive it. That is what keeps the
 * full-canvas preview crop overlay from swallowing every other layer's gestures.
 */
suspend fun PointerInputScope.detectCropWindowGestures(
  sourceAspectRatio: Float,
  cropProvider: () -> CropSettings,
  aspectProvider: () -> Float?,
  onChanged: (CropSettings) -> Unit,
  shouldStartGesture: (Offset, Rect) -> Boolean = { _, _ -> true }
) {
  awaitEachGesture {
    val down = awaitFirstDown(requireUnconsumed = false)
    val safeSourceAspect = sourceAspectRatio.coerceIn(0.05f, 20f)
    val frame = cropFrameRect(size.width.toFloat(), size.height.toFloat(), safeSourceAspect)
    if (!shouldStartGesture(down.position, frame)) return@awaitEachGesture
    var gestureCrop = cropProvider().normalized()
    var activeHandle = cropHandleAt(down.position, cropWindowRect(frame, gestureCrop), 26.dp.toPx())
    var lastSingle = down.position
    var previousCount = 1
    var previousId0 = -1L
    var previousId1 = -1L
    var previousCentroid = down.position
    var previousSpan = 0f
    down.consume()

    do {
      val event = awaitPointerEvent()
      val pressed = event.changes.filter { it.pressed }.sortedBy { it.id.value }
      when {
        pressed.size >= 2 -> {
          val first = pressed[0]
          val second = pressed[1]
          val centroid = Offset(
            (first.position.x + second.position.x) * 0.5f,
            (first.position.y + second.position.y) * 0.5f
          )
          val span = hypot(
            second.position.x - first.position.x,
            second.position.y - first.position.y
          )
          val idsChanged = first.id.value != previousId0 || second.id.value != previousId1
          if (previousCount < 2 || idsChanged || previousSpan < 10f || span < 10f) {
            previousCentroid = centroid
            previousSpan = span
            previousId0 = first.id.value
            previousId1 = second.id.value
          } else {
            val currentWindow = cropWindowRect(frame, gestureCrop)
            val deltaX = centroid.x - previousCentroid.x
            val deltaY = centroid.y - previousCentroid.y
            val next = CropEditGeometry.pinch(
              crop = gestureCrop,
              zoom = span / previousSpan,
              panXWindowFraction = deltaX / currentWindow.width.coerceAtLeast(1f),
              panYWindowFraction = deltaY / currentWindow.height.coerceAtLeast(1f),
              focusXInWindow = ((centroid.x - currentWindow.left) / currentWindow.width.coerceAtLeast(1f)).coerceIn(0f, 1f),
              focusYInWindow = ((centroid.y - currentWindow.top) / currentWindow.height.coerceAtLeast(1f)).coerceIn(0f, 1f),
              frameWidth = frame.width,
              frameHeight = frame.height,
              lockedAspect = aspectProvider()
            )
            if (next != gestureCrop) {
              gestureCrop = next
              onChanged(next)
            }
            previousCentroid = centroid
            previousSpan = span
          }
          previousCount = 2
          pressed.forEach { it.consume() }
        }

        pressed.size == 1 -> {
          val pointer = pressed[0]
          if (previousCount != 1) {
            lastSingle = pointer.position
          } else {
            val dx = pointer.position.x - lastSingle.x
            val dy = pointer.position.y - lastSingle.y
            if (dx != 0f || dy != 0f) {
              val next = CropEditGeometry.drag(
                crop = gestureCrop,
                handle = activeHandle,
                deltaX = dx / frame.width.coerceAtLeast(1f),
                deltaY = dy / frame.height.coerceAtLeast(1f),
                frameWidth = frame.width,
                frameHeight = frame.height,
                lockedAspect = aspectProvider()
              )
              if (next != gestureCrop) {
                gestureCrop = next
                onChanged(next)
              }
            }
            lastSingle = pointer.position
          }
          previousCount = 1
          previousId0 = -1L
          previousId1 = -1L
          previousSpan = 0f
          pointer.consume()
        }

        else -> {
          previousCount = 0
          previousId0 = -1L
          previousId1 = -1L
          previousSpan = 0f
        }
      }
    } while (event.changes.any { it.pressed })
  }
}

private fun cropFrameRect(width: Float, height: Float, aspect: Float): Rect {
  if (width <= 0f || height <= 0f) return Rect.Zero
  val frameWidth: Float
  val frameHeight: Float
  if (width / height > aspect) {
    frameHeight = height
    frameWidth = height * aspect
  } else {
    frameWidth = width
    frameHeight = width / aspect
  }
  val left = (width - frameWidth) * 0.5f
  val top = (height - frameHeight) * 0.5f
  return Rect(left, top, left + frameWidth, top + frameHeight)
}

private fun cropWindowRect(frame: Rect, crop: CropSettings): Rect {
  val normalized = crop.normalized()
  return Rect(
    frame.left + frame.width * normalized.left,
    frame.top + frame.height * normalized.top,
    frame.right - frame.width * normalized.right,
    frame.bottom - frame.height * normalized.bottom
  )
}

private fun cropHandleAt(position: Offset, window: Rect, radius: Float): CropHandle {
  val nearLeft = abs(position.x - window.left) <= radius
  val nearRight = abs(position.x - window.right) <= radius
  val nearTop = abs(position.y - window.top) <= radius
  val nearBottom = abs(position.y - window.bottom) <= radius
  return when {
    nearLeft && nearTop -> CropHandle.TOP_LEFT
    nearRight && nearTop -> CropHandle.TOP_RIGHT
    nearLeft && nearBottom -> CropHandle.BOTTOM_LEFT
    nearRight && nearBottom -> CropHandle.BOTTOM_RIGHT
    nearLeft -> CropHandle.LEFT
    nearRight -> CropHandle.RIGHT
    nearTop -> CropHandle.TOP
    nearBottom -> CropHandle.BOTTOM
    else -> CropHandle.MOVE
  }
}
