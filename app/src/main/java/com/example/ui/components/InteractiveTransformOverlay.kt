package com.example.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.CropRotate
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.OpenInFull
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.viewinterop.AndroidView
import android.widget.FrameLayout
import android.view.ViewGroup
import com.example.engine.effects.media3.LivePreviewLook
import com.example.engine.effects.media3.PreviewDisplayFilter
import com.example.engine.effects.media3.PreviewLookPolicy
import com.example.domain.model.Timeline
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.example.domain.model.StickerClip
import com.example.domain.model.TextClip
import com.example.domain.model.TrackType
import com.example.domain.model.VideoClip
import com.example.engine.SelectedTrackElement
import com.example.engine.composition.StickerDisplayMetrics
import com.example.engine.composition.ComposedFrame
import com.example.engine.composition.ShapeLayerRenderer
import com.example.engine.composition.VideoEffectRenderer
import com.example.engine.composition.StickerLayerRenderer
import com.example.engine.composition.StickerUserTransform
import com.example.engine.text.TextLayerRenderer
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import com.example.ui.theme.AmberAccent
import com.example.ui.theme.CyanAccent
import com.example.ui.theme.PurpleAccent
import com.example.ui.theme.RedAccent
import com.example.ui.theme.StudioBorder
import com.example.ui.theme.TextPrimary
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Direct Manipulation Touch Gesture Detector.
 *
 * Strict gesture separation:
 * - 1-Finger Drag: ONLY updates position (pan). Scale and rotation are strictly unchanged.
 *   Uses inverse rotation/scale matrix mapping so drag delta is 1:1 with screen pixels.
 * - 2-Finger Pinch/Twist: ONLY updates scale and rotation with deadband thresholds.
 * - Single-Tap: selects element.
 * - Double-Tap: opens editor.
 *
 * All drag events are consumed so parent views never scroll or zoom accidentally.
 */
suspend fun PointerInputScope.detectElementTouchGestures(
  /** Read once per gesture (not per detector): rotation changes while the detector stays alive. */
  rotationDegreesProvider: () -> Float,
  parentWidthPx: Float,
  parentHeightPx: Float,
  onSelect: () -> Unit,
  onMoveDelta: (deltaNormX: Float, deltaNormY: Float) -> Unit,
  onTwoFingerTransform: ((scaleFactor: Float, rotationDeltaDeg: Float) -> Unit)? = null,
  onTap: (() -> Unit)? = null,
  onDoubleTap: (() -> Unit)? = null
) {
  var lastTapTime = 0L

  awaitEachGesture {
    // Refresh the rotation for THIS gesture: a rotate handle may have changed it since the
    // detector (keyed on element identity only) was started.
    val rotationDegrees = rotationDegreesProvider()
    val rad = Math.toRadians(rotationDegrees.toDouble())
    val cosVal = cos(rad).toFloat()
    val sinVal = sin(rad).toFloat()

    val down = awaitFirstDown(requireUnconsumed = false)

    var isDrag = false
    var totalDragDist = 0f
    val touchSlop = viewConfiguration.touchSlop
    var prevDist = 0f
    var prevAngle = 0f
    val downTime = System.currentTimeMillis()

    do {
      val event = awaitPointerEvent()
      val pressedPointers = event.changes.filter { it.pressed }
      val pointerCount = pressedPointers.size

      if (pointerCount == 1) {
        // SINGLE FINGER: MOVE ONLY (Position update only, never scale or rotate)
        val change = pressedPointers[0]
        val localDelta = change.position - change.previousPosition
        val dragDist = hypot(localDelta.x, localDelta.y)
        totalDragDist += dragDist

        if (totalDragDist > touchSlop) {
          if (!isDrag) {
            isDrag = true
            onSelect()
          }
        }

        if (isDrag && (localDelta.x != 0f || localDelta.y != 0f)) {
          change.consume()
          // Convert from rotated local space back to parent screen space
          val screenDx = (localDelta.x * cosVal - localDelta.y * sinVal)
          val screenDy = (localDelta.x * sinVal + localDelta.y * cosVal)

          val deltaNormX = (screenDx * 2f) / parentWidthPx
          val deltaNormY = (screenDy * 2f) / parentHeightPx
          onMoveDelta(deltaNormX, deltaNormY)
        }
        prevDist = 0f
        prevAngle = 0f
      } else if (pointerCount >= 2 && onTwoFingerTransform != null) {
        // TWO FINGERS: SCALE & ROTATE ONLY
        if (!isDrag) {
          isDrag = true
          onSelect()
        }
        val p1 = pressedPointers[0]
        val p2 = pressedPointers[1]
        val dx = p2.position.x - p1.position.x
        val dy = p2.position.y - p1.position.y
        val currentDist = hypot(dx, dy)
        val currentAngle = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()

        if (prevDist > 10f) {
          val scaleFactor = currentDist / prevDist
          val rotDelta = currentAngle - prevAngle

          val significantZoom = abs(scaleFactor - 1f) > 0.003f
          val significantRot = abs(rotDelta) > 1.0f

          if (significantZoom || significantRot) {
            onTwoFingerTransform(scaleFactor, if (significantRot) rotDelta else 0f)
          }
        }
        prevDist = currentDist
        prevAngle = currentAngle
        pressedPointers.forEach { it.consume() }
      }
    } while (event.changes.any { it.pressed })

    // Handle Tap vs Drag
    if (!isDrag && totalDragDist <= touchSlop) {
      val now = System.currentTimeMillis()
      if (now - downTime < 400L) {
        onSelect()
        if (onDoubleTap != null && (now - lastTapTime < 350L)) {
          onDoubleTap()
          lastTapTime = 0L
        } else {
          lastTapTime = now
          onTap?.invoke()
        }
      }
    }
  }
}

/**
 * Touch-Based Interactive Transformation Canvas.
 * Supports direct touch Drag, Pinch Scale, Two-Finger Rotation, Corner Transform Handles,
 * Freehand Edge Position Coercion, Selection Switching, and Undo-Compatible Timeline State Updates.
 */
@Composable
fun InteractiveTransformOverlay(
  frame: ComposedFrame,
  allowOffscreenTextHandles: Boolean,
  selectedElement: SelectedTrackElement,
  onSelectElement: (SelectedTrackElement) -> Unit,
  onUpdateText: (TextClip) -> Unit,
  onUpdateOverlay: (VideoClip) -> Unit,
  onUpdateSticker: (StickerClip) -> Unit,
  onDeleteClip: (String) -> Unit,
  onDuplicateClip: (String) -> Unit,
  onEditText: ((TextClip) -> Unit)? = null,
  getOverlayPlayer: ((String) -> androidx.media3.exoplayer.ExoPlayer?)? = null,
  /**
   * Overlay clips whose player exists. Passing the id set (instead of only the lookup lambda)
   * makes the video PIP layer recompose as soon as the player is created — before, a freshly
   * added PIP video kept showing the image placeholder until something else recomposed.
   */
  overlayPlayerIds: Set<String> = emptySet(),
  /** False when the GPU owns all project pixels; edit targets remain interactive. */
  drawLayerPixels: Boolean,
  /** Clock-driven overlay decoder surface (no per-clip ExoPlayer). */
  onBindOverlaySurface: ((String, android.view.TextureView) -> Unit)? = null,
  timeline: Timeline = Timeline(),
  liveLook: LivePreviewLook? = null,
  modifier: Modifier = Modifier,
  mediaContent: @Composable () -> Unit
) {
  val context = LocalContext.current
  val currentPosMs = frame.timelinePosMs

  val currentOnSelectElement by rememberUpdatedState(onSelectElement)
  val currentOnUpdateText by rememberUpdatedState(onUpdateText)
  val currentOnUpdateOverlay by rememberUpdatedState(onUpdateOverlay)
  val currentOnUpdateSticker by rememberUpdatedState(onUpdateSticker)
  val currentOnEditText by rememberUpdatedState(onEditText)
  val currentOnDeleteClip by rememberUpdatedState(onDeleteClip)
  val currentOnDuplicateClip by rememberUpdatedState(onDuplicateClip)

  BoxWithConstraints(
    modifier = modifier
      .fillMaxSize()
      .then(
        if (selectedElement != SelectedTrackElement.None) {
          Modifier.pointerInput(selectedElement) {
            // Tap on empty canvas background to deselect active transform frame
            detectTapGestures {
              currentOnSelectElement(SelectedTrackElement.None)
            }
          }
        } else {
          Modifier
        }
      )
  ) {
    val parentWidthPx = constraints.maxWidth.toFloat()
    val parentHeightPx = constraints.maxHeight.toFloat()
    val density = LocalDensity.current

    if (parentWidthPx <= 0f || parentHeightPx <= 0f) return@BoxWithConstraints

    // Live playhead for gesture callbacks: a pointerInput detector keyed on element identity only
    // must not keep using the playhead captured when it (re)started.
    val currentPosMsState by rememberUpdatedState(currentPosMs)

    // Main media, the compositor surface, and editable layers are siblings: Compose zIndex
    // only orders siblings. All layer ranks below come from the evaluated frame, not the UI.
    mediaContent()

    // 1. Render Active Overlays (PIP / Picture-in-Picture)
    frame.activeOverlays.forEachLayer({ it.clip.id }) { kf ->
      val overlay = kf.clip
      val isSelected = selectedElement is SelectedTrackElement.Overlay &&
        (selectedElement as SelectedTrackElement.Overlay).clipId == overlay.id

      val currentOverlay by rememberUpdatedState(overlay)
      // Live interpolated transform for gesture math (the detector is not restarted on updates).
      val currentKf by rememberUpdatedState(kf)

      // Base unscaled size — SAME geometry as the GPU compositor and the export renderer
      // (GpuCompositionRenderer overlay pass): the media's display aspect contain-fitted into
      // the canvas aspect, at half the canvas size, times the clip's cropScale. The old fixed
      // 160x100dp box cropped every overlay (ContentScale.Crop) and disagreed with what the
      // compositor/export drew — most visibly after switching the canvas to 16:9, where the
      // canvas-fitted overlay grows far past the stale editor box (perceived as a
      // disproportionate zoom). naturalRotation-aware: a rot90 phone video displays with
      // swapped dimensions, exactly like the GPU path's raw-transposed handling.
      val ovRot = if (overlay.naturalRotation != 0) overlay.naturalRotation else overlay.rotationDegrees
      val ovTransposed = (ovRot == 90 || ovRot == 270)
      val ovRawW = if (overlay.width > 0) overlay.width else parentWidthPx.toInt().coerceAtLeast(1)
      val ovRawH = if (overlay.height > 0) overlay.height else parentHeightPx.toInt().coerceAtLeast(1)
      val ovDispW = if (ovTransposed) ovRawH else ovRawW
      val ovDispH = if (ovTransposed) ovRawW else ovRawH
      val ovMediaAspect = ovDispW.toFloat() / ovDispH.coerceAtLeast(1)
      val canvasAspect = parentWidthPx / parentHeightPx
      val ovFitX = if (ovMediaAspect > canvasAspect) 1f else ovMediaAspect / canvasAspect
      val ovFitY = if (ovMediaAspect > canvasAspect) canvasAspect / ovMediaAspect else 1f

      val baseWidthPx = ovFitX * parentWidthPx * 0.5f * overlay.cropScale
      val baseHeightPx = ovFitY * parentHeightPx * 0.5f * overlay.cropScale
      val baseWidthDp = with(density) { baseWidthPx.toDp() }
      val baseHeightDp = with(density) { baseHeightPx.toDp() }

      // Normalized coordinates (-1f..1f) to Screen Center Offset
      val centerXPx = (parentWidthPx / 2f) + (kf.posX * parentWidthPx / 2f)
      val centerYPx = (parentHeightPx / 2f) + (kf.posY * parentHeightPx / 2f)

      val centerXDp = with(density) { centerXPx.toDp() }
      val centerYDp = with(density) { centerYPx.toDp() }

      Box(
        modifier = Modifier
          .zIndex(frame.visualZ(overlay.id).toFloat())
          .offset(
            x = centerXDp - (baseWidthDp / 2f),
            y = centerYDp - (baseHeightDp / 2f)
          )
          .size(baseWidthDp, baseHeightDp)
          // Flip Tool / Rotate ops commit flipHorizontal / flipVertical / rotationDegrees on
          // the overlay clip itself (NOT on its keyframes). The GPU compositor reads those same
          // three fields when it is active, but the Compose preview path below (TextureView for
          // video overlays, AsyncImage for image overlays) did not honour them — a flip or
          // rotate on an overlay did nothing visibly until some other effect switched the
          // compositor on. Merging scale + rotate + 3D + flip into ONE graphicsLayer keeps the
          // GPU's matrix order (translate -> rotate -> scale, scale carries the flip sign) so
          // the non-compositor preview matches the compositor exactly: the flip rides on scale
          // (applied first), the combined rotation (kf.rotation + clip.rotationDegrees) is
          // applied after, identical to the export renderer's `R * S * P` maths.
          .graphicsLayer {
            alpha = kf.opacity.coerceIn(0f, 1f)
            val flipScaleX = if (overlay.flipHorizontal) -1f else 1f
            val flipScaleY = if (overlay.flipVertical) -1f else 1f
            val clipRotationDegrees = overlay.rotationDegrees.toFloat()
            var depthScale = 1f
            if (kf.perspective != 0f || kf.rotationX != 0f || kf.rotationY != 0f || kf.depthZ != 0f) {
              rotationX = kf.rotationX
              rotationY = kf.rotationY
              cameraDistance = (kf.perspective.coerceAtLeast(0.5f) * parentHeightPx * 0.5f) / this.density
              if (kf.depthZ != 0f) {
                depthScale = kf.perspective / (kf.perspective - kf.depthZ).coerceAtLeast(0.1f)
              }
            }
            scaleX = kf.scaleX * depthScale * flipScaleX
            scaleY = kf.scaleY * depthScale * flipScaleY
            rotationZ = kf.rotation + clipRotationDegrees
          }
          .border(
            width = if (isSelected) 2.dp else 1.dp,
            color = when {
              isSelected -> if (overlay.isLocked) RedAccent else AmberAccent
              else -> Color.Transparent
            },
            shape = RoundedCornerShape(8.dp)
          )
          .pointerInput(overlay.id, overlay.isLocked) {
            // Keyed on identity only: including kf.rotation/kf.scale here restarted the detector
            // on every transform callback, so a pinch applied exactly one increment and then died
            // (the restarted detector waits in awaitFirstDown for a NEW touch).
            detectElementTouchGestures(
              rotationDegreesProvider = { currentKf.rotation },
              parentWidthPx = parentWidthPx,
              parentHeightPx = parentHeightPx,
              onSelect = {
                currentOnSelectElement(SelectedTrackElement.Overlay(currentOverlay.id))
              },
              onMoveDelta = { deltaNormX, deltaNormY ->
                if (currentOverlay.isLocked) return@detectElementTouchGestures
                val clip = currentOverlay
                val rel = currentPosMsState - clip.timelineStartMs
                val activeKf = clip.keyframes.find { abs(it.timeMs - rel) <= 150L }
                if (activeKf != null) {
                  val updatedKeyframes = clip.keyframes.map { kfItem ->
                    if (kfItem.id == activeKf.id) {
                      kfItem.copy(
                        posX = (kfItem.posX + deltaNormX).coerceIn(-1.8f, 1.8f),
                        posY = (kfItem.posY + deltaNormY).coerceIn(-1.8f, 1.8f)
                      )
                    } else kfItem
                  }
                  currentOnUpdateOverlay(clip.copy(keyframes = updatedKeyframes))
                } else {
                  val newX = (clip.cropOffsetX + deltaNormX).coerceIn(-1.8f, 1.8f)
                  val newY = (clip.cropOffsetY + deltaNormY).coerceIn(-1.8f, 1.8f)
                  currentOnUpdateOverlay(clip.copy(cropOffsetX = newX, cropOffsetY = newY))
                }
              },
              onTwoFingerTransform = if (overlay.isLocked) null else { scaleFactor, rotDelta ->
                val clip = currentOverlay
                val rel = currentPosMsState - clip.timelineStartMs
                val activeKf = clip.keyframes.find { abs(it.timeMs - rel) <= 150L }
                if (activeKf != null) {
                  val updatedKeyframes = clip.keyframes.map { kfItem ->
                    if (kfItem.id == activeKf.id) {
                      val newScaleX = (kfItem.scaleX * scaleFactor).coerceIn(0.15f, 8.0f)
                      val newScaleY = (kfItem.scaleY * scaleFactor).coerceIn(0.15f, 8.0f)
                      val newRot = (kfItem.rotation + rotDelta) % 360f
                      kfItem.copy(scaleX = newScaleX, scaleY = newScaleY, rotation = newRot)
                    } else kfItem
                  }
                  currentOnUpdateOverlay(clip.copy(keyframes = updatedKeyframes))
                } else {
                  val newScale = (clip.cropScale * scaleFactor).coerceIn(0.15f, 8.0f)
                  val newRot = ((clip.rotationDegrees + rotDelta) % 360f).toInt()
                  currentOnUpdateOverlay(clip.copy(cropScale = newScale, rotationDegrees = newRot))
                }
              },
              onTap = {
                currentOnSelectElement(SelectedTrackElement.Overlay(currentOverlay.id))
              }
            )
          }
      ) {
        val overlayLookApplies = PreviewLookPolicy.appliesTo(liveLook, overlay.id)
        val overlayAdjustments = if (overlayLookApplies && liveLook != null) {
          liveLook.adjustments
        } else {
          overlay.adjustments ?: timeline.adjustments
        }
        val overlayFilter = if (overlayLookApplies && liveLook != null) {
          liveLook.filter
        } else {
          overlay.filter ?: timeline.filter
        }
        val overlayDisplayMatrix = remember(overlayAdjustments, overlayFilter) {
          PreviewDisplayFilter.matrixFor(overlayAdjustments, overlayFilter)
        }
        val overlayColorFilter = remember(overlayDisplayMatrix) {
          overlayDisplayMatrix?.let { m ->
            androidx.compose.ui.graphics.ColorFilter.colorMatrix(androidx.compose.ui.graphics.ColorMatrix(m.array))
          }
        }

        // The engine publishes IDs for its actual picture decoders. A cached probe of the
        // ORIGINAL file here could hide a valid proxy/relinked PIP indefinitely.
        val hasVideoOutput = drawLayerPixels && overlay.isVideo && overlay.id in overlayPlayerIds
        val overlayPlayer = if (hasVideoOutput) getOverlayPlayer?.invoke(overlay.id) else null
        val bindCompositorSurface = hasVideoOutput && overlayPlayer == null && onBindOverlaySurface != null

        if (!drawLayerPixels) {
          // GPU compositor already drew this overlay; only the edit frame remains.
        } else if (bindCompositorSurface) {
          AndroidView(
            factory = { ctx ->
              android.view.TextureView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(
                  ViewGroup.LayoutParams.MATCH_PARENT,
                  ViewGroup.LayoutParams.MATCH_PARENT
                )
                onBindOverlaySurface?.invoke(overlay.id, this)
                PreviewDisplayFilter.apply(this, overlayDisplayMatrix)
              }
            },
            update = { tv ->
              onBindOverlaySurface?.invoke(overlay.id, tv)
              PreviewDisplayFilter.apply(tv, overlayDisplayMatrix)
            },
            onReset = { /* Keep texture view intact */ },
            modifier = Modifier.fillMaxSize()
          )
        } else if (overlayPlayer != null) {
          AndroidView(
            factory = { ctx ->
              android.view.TextureView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(
                  ViewGroup.LayoutParams.MATCH_PARENT,
                  ViewGroup.LayoutParams.MATCH_PARENT
                )
                com.example.ui.components.player.PreviewVideoSurfaceRegistry.bind(overlayPlayer, this)
                PreviewDisplayFilter.apply(this, overlayDisplayMatrix)
              }
            },
            update = { tv ->
              com.example.ui.components.player.PreviewVideoSurfaceRegistry.bind(overlayPlayer, tv)
              PreviewDisplayFilter.apply(tv, overlayDisplayMatrix)
            },
            onReset = { /* Keep texture view intact */ },
            onRelease = { tv ->
              com.example.ui.components.player.PreviewVideoSurfaceRegistry.release(overlayPlayer, tv)
            },
            modifier = Modifier.fillMaxSize()
          )
        } else {
          AsyncImage(
            model = overlay.uri,
            contentDescription = overlay.name,
            // The box already has the media's aspect (GPU-parity fit above), so Fit draws the
            // full image uncropped; Crop would still shave pixels on rounding mismatches.
            contentScale = ContentScale.Fit,
            colorFilter = overlayColorFilter,
            modifier = Modifier.fillMaxSize()
          )
        }

        // No auto-drawn label here: overlays show ONLY their media content.
        // (The old "PIP"/"LOCKED" badge, media-type icon and file-name text were
        // removed on purpose — selection state is conveyed by the border above.)
      }

      // If Overlay is Selected, Render Interactive Transform Handles around it
      if (isSelected && !overlay.isLocked) {
        TransformHandlesBox(
          centerXPx = centerXPx,
          centerYPx = centerYPx,
          baseWidthPx = baseWidthPx,
          baseHeightPx = baseHeightPx,
          scale = kf.scale,
          rotation = kf.rotation,
          onDelete = { onDeleteClip(overlay.id) },
          onDuplicate = { onDuplicateClip(overlay.id) },
          onReset = {
            onUpdateOverlay(overlay.copy(cropScale = 1.0f, rotationDegrees = 0))
          },
          onTransformHandleDrag = { deltaScale, deltaRotation ->
            val clip = currentOverlay
            val newScale = (clip.cropScale * deltaScale).coerceIn(0.15f, 8.0f)
            val newRot = ((clip.rotationDegrees + deltaRotation) % 360f).toInt()
            currentOnUpdateOverlay(clip.copy(cropScale = newScale, rotationDegrees = newRot))
          }
        )
      }
    }

    // 2. Render Active Stickers
    frame.activeStickers.forEachLayer({ it.clip.id }) { animState ->
      val sticker = animState.clip
      val isSelected = selectedElement is SelectedTrackElement.Sticker &&
        (selectedElement as SelectedTrackElement.Sticker).clipId == sticker.id

      val currentSticker by rememberUpdatedState(sticker)
      val isBadge = sticker.badgeType != null
      val isElement = sticker.elementId != null
      val defaultBoxPx = StickerDisplayMetrics.baseSizePx(parentWidthPx, parentHeightPx)
      val baseWidthDp = when {
        isBadge -> with(density) { (defaultBoxPx * 1.4f).toDp() }
        isElement -> when (sticker.elementCategory) {
          "tables" -> with(density) { (defaultBoxPx * 1.35f).toDp() }
          "charts" -> with(density) { (defaultBoxPx * 1.25f).toDp() }
          "frames" -> with(density) { (defaultBoxPx * 1.2f).toDp() }
          "graphics" -> with(density) { defaultBoxPx.toDp() }
          else -> with(density) { (defaultBoxPx * 0.95f).toDp() }
        }
        else -> with(density) { defaultBoxPx.toDp() }
      }
      val baseHeightDp = when {
        isBadge -> with(density) { (defaultBoxPx * 0.58f).toDp() }
        isElement -> when (sticker.elementCategory) {
          "tables" -> with(density) { (defaultBoxPx * 0.9f).toDp() }
          "charts" -> with(density) { (defaultBoxPx * 0.95f).toDp() }
          "frames" -> with(density) { (defaultBoxPx * 1.2f).toDp() }
          "graphics" -> with(density) { defaultBoxPx.toDp() }
          else -> with(density) { (defaultBoxPx * 0.95f).toDp() }
        }
        else -> with(density) { defaultBoxPx.toDp() }
      }
      val baseWidthPx = with(density) { baseWidthDp.toPx() }
      val baseHeightPx = with(density) { baseHeightDp.toPx() }

      // Live animated transform for gesture math (detector is not restarted on updates).
      val currentAnimState by rememberUpdatedState(animState)

      val centerXPx = (parentWidthPx / 2f) + (animState.posX * parentWidthPx / 2f)
      val centerYPx = (parentHeightPx / 2f) + (animState.posY * parentHeightPx / 2f)

      val centerXDp = with(density) { centerXPx.toDp() }
      val centerYDp = with(density) { centerYPx.toDp() }

      Box(
        modifier = Modifier
          .zIndex(frame.visualZ(sticker.id).toFloat())
          .offset(
            x = centerXDp - (baseWidthDp / 2f),
            y = centerYDp - (baseHeightDp / 2f)
          )
          .size(width = baseWidthDp, height = baseHeightDp)
          .scale(animState.scale)
          .rotate(animState.rotation)
          // Real 3D (Advanced Animation 3D presets) parity with the export renderer, same
          // perspective-camera model the GPU pipeline uses (Perspective3D).
          .graphicsLayer {
            if (animState.perspective > 0f || animState.rotationX != 0f || animState.rotationY != 0f) {
              rotationX = animState.rotationX
              rotationY = animState.rotationY
              cameraDistance = (animState.perspective.coerceAtLeast(0.5f) * parentHeightPx * 0.5f) / this.density
              if (animState.depthZ != 0f) {
                val depthScale = animState.perspective /
                  (animState.perspective - animState.depthZ).coerceAtLeast(0.1f)
                scaleX = depthScale
                scaleY = depthScale
              }
            }
          }
          .border(
            width = if (isSelected) 2.dp else 0.dp,
            color = if (isSelected) (if (sticker.isLocked) RedAccent else AmberAccent) else Color.Transparent,
            shape = RoundedCornerShape(12.dp)
          )
          .pointerInput(sticker.id, sticker.isLocked) {
            // Identity-only keys (see the overlay detector comment): animState.rotation/.scale
            // change on every callback and used to restart the detector mid-gesture.
            detectElementTouchGestures(
              rotationDegreesProvider = { currentAnimState.rotation },
              parentWidthPx = parentWidthPx,
              parentHeightPx = parentHeightPx,
              onSelect = {
                currentOnSelectElement(SelectedTrackElement.Sticker(currentSticker.id))
              },
              onMoveDelta = { deltaNormX, deltaNormY ->
                if (currentSticker.isLocked) return@detectElementTouchGestures
                currentOnUpdateSticker(
                  StickerUserTransform.applyPositionDelta(
                    currentSticker,
                    deltaNormX,
                    deltaNormY,
                    currentPosMsState
                  )
                )
              },
              onTwoFingerTransform = if (sticker.isLocked) null else { scaleFactor, rotDelta ->
                currentOnUpdateSticker(
                  StickerUserTransform.applyScaleRotation(
                    currentSticker,
                    scaleFactor,
                    rotDelta,
                    currentPosMsState
                  )
                )
              },
              onTap = {
                currentOnSelectElement(SelectedTrackElement.Sticker(currentSticker.id))
              }
            )
          },
        contentAlignment = Alignment.Center
      ) {
        if (drawLayerPixels) Canvas(modifier = Modifier.fillMaxSize()) {
          drawIntoCanvas { composeCanvas ->
            val nativeCanvas = composeCanvas.nativeCanvas
            StickerLayerRenderer.drawSprite(
              canvas = nativeCanvas,
              clip = sticker,
              width = size.width.toInt(),
              height = size.height.toInt(),
              opacity = animState.opacity
            )
          }
        }
      }

      if (isSelected && !sticker.isLocked) {
        TransformHandlesBox(
          centerXPx = centerXPx,
          centerYPx = centerYPx,
          baseWidthPx = baseWidthPx,
          baseHeightPx = baseHeightPx,
          scale = animState.scale,
          rotation = animState.rotation,
          onDelete = { onDeleteClip(sticker.id) },
          onDuplicate = { onDuplicateClip(sticker.id) },
          onReset = {
            onUpdateSticker(sticker.copy(scale = 1.0f, rotation = 0f))
          },
          onTransformHandleDrag = { deltaScale, deltaRotation ->
            currentOnUpdateSticker(
              StickerUserTransform.applyScaleRotation(
                currentSticker,
                deltaScale,
                deltaRotation,
                currentPosMs
              )
            )
          }
        )
      }
    }

    if (drawLayerPixels) {
      frame.activeEffects.forEachLayer({ it.clip.id }) { effect ->
        Canvas(Modifier.fillMaxSize().zIndex(frame.visualZ(effect.clip.id).toFloat())) {
          drawIntoCanvas { canvas ->
            VideoEffectRenderer.renderEffectsOnCanvas(canvas.nativeCanvas,
              listOf(effect.clip.copy(intensity = effect.intensity)), currentPosMs, size.width.toInt(), size.height.toInt())
          }
        }
      }
      frame.activeShapes.forEachLayer({ it.id }) { shape ->
        Canvas(Modifier.fillMaxSize().zIndex(frame.visualZ(shape.id).toFloat())) {
          drawIntoCanvas { canvas ->
            ShapeLayerRenderer.draw(canvas.nativeCanvas, shape, currentPosMs, size.width.toInt(), size.height.toInt())
          }
        }
      }
      // In legacy order all text is contiguous: keep the existing single Canvas pass. An
      // explicit order may interleave a text with media or shapes; give each its actual rank.
      if (frame.activeTexts.isNotEmpty()) {
        val groups = if (timeline.visualLayerOrder.isEmpty()) listOf(frame.activeTexts)
          else frame.activeTexts.map { listOf(it) }
        groups.forEachLayer({ it.first().clip.id }) { texts ->
          Canvas(Modifier.fillMaxSize().zIndex(frame.visualZ(texts.first().clip.id).toFloat())) {
            drawIntoCanvas { canvas ->
              for (text in texts) TextLayerRenderer.draw(canvas.nativeCanvas, text.clip, currentPosMs,
                size.width.toInt(), size.height.toInt(), context = context)
            }
          }
        }
      }
    }

    // Edit ORIGINAL clips by ID, not the evaluator's keyframe-folded text copies. A paused
    // off-range selection can retain its controls, but never contributes pixels to the frame.
    val originals = remember(timeline.textClips) { timeline.textClips.associateBy { it.id } }
    val editableTexts = frame.activeTexts.mapNotNull { originals[it.clip.id] }.toMutableList()
    if (allowOffscreenTextHandles && selectedElement is SelectedTrackElement.Text &&
      timeline.trackSettings[TrackType.TEXT]?.isHidden != true) {
      originals[selectedElement.clipId]?.takeIf { !it.isHidden && it !in editableTexts }?.let(editableTexts::add)
    }
    editableTexts.forEachLayer({ it.id }) { textClip ->
      val isSelected = selectedElement is SelectedTrackElement.Text &&
        (selectedElement as SelectedTrackElement.Text).clipId == textClip.id

      val currentTextClip by rememberUpdatedState(textClip)

      // Calculate authoritative rendered bounds using TextLayerRenderer
      val textBounds = remember(
        textClip.text,
        textClip.fontFamily,
        textClip.customFontPath,
        textClip.fontSizeSp,
        textClip.fontWeight,
        textClip.isItalic,
        textClip.isUnderline,
        textClip.isAllCaps,
        textClip.letterSpacing,
        textClip.lineSpacing,
        textClip.alignment,
        textClip.scale,
        textClip.rotation,
        textClip.posX,
        textClip.posY,
        textClip.hasBackground,
        textClip.bgPadding,
        textClip.strokeWidth,
        textClip.animationType,
        textClip.animDurationMs,
        textClip.timelineStartMs,
        currentPosMs,
        parentWidthPx,
        parentHeightPx
      ) {
        TextLayerRenderer.measureTextBounds(
          clip = textClip,
          currentPosMs = currentPosMs,
          width = parentWidthPx.toInt(),
          height = parentHeightPx.toInt(),
          context = context
        )
      }

      val currentWidthPx = textBounds.widthPx
      val currentHeightPx = textBounds.heightPx

      // Live measured bounds for gesture math (detector is not restarted on updates).
      val currentTextBounds by rememberUpdatedState(textBounds)

      val currentWidthDp = with(density) { currentWidthPx.toDp() }
      val currentHeightDp = with(density) { currentHeightPx.toDp() }

      val centerXPx = textBounds.centerXPx
      val centerYPx = textBounds.centerYPx

      val centerXDp = with(density) { centerXPx.toDp() }
      val centerYDp = with(density) { centerYPx.toDp() }

      // Touch Target Bounding Box positioned at exact text coordinates
      Box(
        modifier = Modifier
          .zIndex(frame.visualZ(textClip.id).toFloat())
          .offset(
            x = centerXDp - (currentWidthDp / 2f),
            y = centerYDp - (currentHeightDp / 2f)
          )
          .size(currentWidthDp, currentHeightDp)
          .rotate(textBounds.rotation)
          .pointerInput(textClip.id, textClip.isLocked) {
            // Identity-only keys (see the overlay detector comment): textBounds.rotation and
            // textClip.scale change on every callback and used to restart the detector mid-gesture.
            detectElementTouchGestures(
              rotationDegreesProvider = { currentTextBounds.rotation },
              parentWidthPx = parentWidthPx,
              parentHeightPx = parentHeightPx,
              onSelect = {
                currentOnSelectElement(SelectedTrackElement.Text(currentTextClip.id))
              },
              onMoveDelta = { deltaNormX, deltaNormY ->
                if (currentTextClip.isLocked) return@detectElementTouchGestures
                val clip = currentTextClip
                val newX = (clip.posX + deltaNormX).coerceIn(-1.8f, 1.8f)
                val newY = (clip.posY + deltaNormY).coerceIn(-1.8f, 1.8f)
                currentOnUpdateText(clip.copy(posX = newX, posY = newY))
              },
              onTwoFingerTransform = if (textClip.isLocked) null else { scaleFactor, rotDelta ->
                val clip = currentTextClip
                // Raised upper bound from 10.0f to 50.0f so the boundary box keeps
                // growing with the text instead of stalling at a fixed ceiling.
                val newScale = (clip.scale * scaleFactor).coerceIn(0.15f, 50.0f)
                val newRot = if (rotDelta != 0f) (clip.rotation + rotDelta) % 360f else clip.rotation
                currentOnUpdateText(clip.copy(scale = newScale, rotation = newRot))
              },
              onTap = {
                currentOnSelectElement(SelectedTrackElement.Text(currentTextClip.id))
              },
              onDoubleTap = {
                currentOnSelectElement(SelectedTrackElement.Text(currentTextClip.id))
                if (!currentTextClip.isLocked) {
                  currentOnEditText?.invoke(currentTextClip)
                }
              }
            )
          }
      )

      // When text is selected: display Four-Corner Controls around selected text
      if (isSelected && !textClip.isLocked) {
        TextFourCornerControlsBox(
          parentWidthPx = parentWidthPx,
          parentHeightPx = parentHeightPx,
          centerXPx = centerXPx,
          centerYPx = centerYPx,
          widthPx = currentWidthPx,
          heightPx = currentHeightPx,
          rotation = textBounds.rotation,
          onEdit = {
            currentOnSelectElement(SelectedTrackElement.Text(currentTextClip.id))
            currentOnEditText?.invoke(currentTextClip)
          },
          onDelete = {
            currentOnDeleteClip(textClip.id)
          },
          onDuplicate = {
            currentOnDuplicateClip(textClip.id)
          },
          onResizeDrag = { deltaScale ->
            val clip = currentTextClip
            val newScale = (clip.scale * deltaScale).coerceIn(0.15f, 50.0f)
            currentOnUpdateText(clip.copy(scale = newScale))
          },
          onTransformHandleDrag = { deltaScale, deltaRotation ->
            val clip = currentTextClip
            val newScale = (clip.scale * deltaScale).coerceIn(0.15f, 50.0f)
            val newRot = (clip.rotation + deltaRotation) % 360f
            currentOnUpdateText(clip.copy(scale = newScale, rotation = newRot))
          }
        )
      }
    }
  }
}

/** Retain decoder surfaces and gesture state with their clip when siblings hide or move. */
@Composable
private fun <T> List<T>.forEachLayer(id: (T) -> String, content: @Composable (T) -> Unit) {
  for (item in this) key(id(item)) { content(item) }
}

/**
 * Four-Corner Controls for Selected Text (Matching CapCut & Pro Mobile Editor UX):
 * - Top-left corner — Edit/Pen 🖊️: Reopens the Text Editing Panel.
 * - Top-right corner — Delete ✕: Removes the selected text immediately.
 * - Bottom-left corner — Resize: Drag to scale smaller/larger while maintaining position.
 * - Bottom-right corner — Copy ❐: Tapping creates one duplicate with preserved properties. Drag scales & rotates.
 * - Crisp rectangular bounding border tightly matching rendered text.
 * - Handles are intelligently constrained to visible preview viewport when text reaches edges.
 */
@Composable
private fun TextFourCornerControlsBox(
  parentWidthPx: Float,
  parentHeightPx: Float,
  centerXPx: Float,
  centerYPx: Float,
  widthPx: Float,
  heightPx: Float,
  rotation: Float,
  onEdit: () -> Unit,
  onDelete: () -> Unit,
  onDuplicate: () -> Unit,
  onResizeDrag: (deltaScale: Float) -> Unit,
  onTransformHandleDrag: (deltaScale: Float, deltaRotation: Float) -> Unit
) {
  val density = LocalDensity.current

  val currentWidthDp = with(density) { widthPx.toDp() }
  val currentHeightDp = with(density) { heightPx.toDp() }

  val centerXDp = with(density) { centerXPx.toDp() }
  val centerYDp = with(density) { centerYPx.toDp() }

  // CapCut-style compact handle: small circle + small icon so the controls never
  // visually dominate the text. Previous 32.dp circles + 16.dp icons made the
  // handles bigger than short text labels.
  val handleSizeDp = 22.dp
  val halfHandleDp = handleSizeDp / 2f
  val halfHandlePx = with(density) { halfHandleDp.toPx() }
  val marginPx = with(density) { 4.dp.toPx() }

  val minX = halfHandlePx + marginPx
  val maxX = (parentWidthPx - halfHandlePx - marginPx).coerceAtLeast(minX)
  val minY = halfHandlePx + marginPx
  val maxY = (parentHeightPx - halfHandlePx - marginPx).coerceAtLeast(minY)

  Box(
    modifier = Modifier.fillMaxSize().zIndex(Float.MAX_VALUE)
  ) {
    // 1. White Crisp Bounding Border Box (exact rendered text bounds)
    Box(
      modifier = Modifier
        .offset(
          x = centerXDp - (currentWidthDp / 2f),
          y = centerYDp - (currentHeightDp / 2f)
        )
        .size(currentWidthDp, currentHeightDp)
        .rotate(rotation)
        .border(
          width = 1.dp,
          color = Color.White,
          shape = RoundedCornerShape(2.dp)
        )
    )

    // Corner Positions relative to center with rotation applied
    val rad = Math.toRadians(rotation.toDouble())
    val halfW = widthPx / 2f
    val halfH = heightPx / 2f

    // Top-Left Corner (Edit / Pen 🖊️)
    val rawTlX = centerXPx + ((-halfW) * cos(rad) - (-halfH) * sin(rad)).toFloat()
    val rawTlY = centerYPx + ((-halfW) * sin(rad) + (-halfH) * cos(rad)).toFloat()

    // Top-Right Corner (Delete ✕)
    val rawTrX = centerXPx + (halfW * cos(rad) - (-halfH) * sin(rad)).toFloat()
    val rawTrY = centerYPx + (halfW * sin(rad) + (-halfH) * cos(rad)).toFloat()

    // Bottom-Left Corner (Resize)
    val rawBlX = centerXPx + ((-halfW) * cos(rad) - (halfH) * sin(rad)).toFloat()
    val rawBlY = centerYPx + ((-halfW) * sin(rad) + (halfH) * cos(rad)).toFloat()

    // Bottom-Right Corner (Copy / Duplicate ❐ & Rotate/Scale)
    val rawBrX = centerXPx + (halfW * cos(rad) - (halfH) * sin(rad)).toFloat()
    val rawBrY = centerYPx + (halfW * sin(rad) + (halfH) * cos(rad)).toFloat()

    // Live corner/center positions for the gesture closures: pointerInput(Unit) never restarts,
    // so its lambdas kept the coordinates captured by the FIRST composition - every drag after
    // the element moved/scaled/rotated measured against a stale pivot and jumped.
    val liveCenterXPx by rememberUpdatedState(centerXPx)
    val liveCenterYPx by rememberUpdatedState(centerYPx)
    val liveRawBlX by rememberUpdatedState(rawBlX)
    val liveRawBlY by rememberUpdatedState(rawBlY)
    val liveRawBrX by rememberUpdatedState(rawBrX)
    val liveRawBrY by rememberUpdatedState(rawBrY)

    // Clamp handle rendering coordinates to visible viewport so buttons are never clipped
    val tlX = rawTlX.coerceIn(minX, maxX)
    val tlY = rawTlY.coerceIn(minY, maxY)

    val trX = rawTrX.coerceIn(minX, maxX)
    val trY = rawTrY.coerceIn(minY, maxY)

    val blX = rawBlX.coerceIn(minX, maxX)
    val blY = rawBlY.coerceIn(minY, maxY)

    val brX = rawBrX.coerceIn(minX, maxX)
    val brY = rawBrY.coerceIn(minY, maxY)

    // Convert corners to DP
    val tlXDp = with(density) { tlX.toDp() }
    val tlYDp = with(density) { tlY.toDp() }

    val trXDp = with(density) { trX.toDp() }
    val trYDp = with(density) { trY.toDp() }

    val blXDp = with(density) { blX.toDp() }
    val blYDp = with(density) { blY.toDp() }

    val brXDp = with(density) { brX.toDp() }
    val brYDp = with(density) { brY.toDp() }

    // --- CORNER 1: TOP-LEFT (Edit / Pen 🖊️) ---
    Surface(
      onClick = onEdit,
      shape = CircleShape,
      color = Color(0xFF1E222D),
      shadowElevation = 2.dp,
      border = androidx.compose.foundation.BorderStroke(1.dp, Color.White),
      modifier = Modifier
        .offset(x = tlXDp - halfHandleDp, y = tlYDp - halfHandleDp)
        .size(handleSizeDp)
        .testTag("text_handle_edit_button")
    ) {
      Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
        Icon(
          imageVector = Icons.Default.Edit,
          contentDescription = "Edit Text",
          tint = Color.White,
          modifier = Modifier.size(12.dp)
        )
      }
    }

    // --- CORNER 2: TOP-RIGHT (Delete ✕) ---
    Surface(
      onClick = onDelete,
      shape = CircleShape,
      color = Color(0xFF1E222D),
      shadowElevation = 2.dp,
      border = androidx.compose.foundation.BorderStroke(1.dp, Color.White),
      modifier = Modifier
        .offset(x = trXDp - halfHandleDp, y = trYDp - halfHandleDp)
        .size(handleSizeDp)
        .testTag("text_handle_delete_button")
    ) {
      Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
        Icon(
          imageVector = Icons.Default.Close,
          contentDescription = "Delete Text",
          tint = Color.White,
          modifier = Modifier.size(12.dp)
        )
      }
    }

    // --- CORNER 3: BOTTOM-LEFT (Resize) ---
    var blTouchXPx by remember { mutableFloatStateOf(0f) }
    var blTouchYPx by remember { mutableFloatStateOf(0f) }
    var blTouchDist by remember { mutableFloatStateOf(0f) }

    Surface(
      shape = CircleShape,
      color = Color(0xFF1E222D),
      shadowElevation = 2.dp,
      border = androidx.compose.foundation.BorderStroke(1.dp, Color.White),
      modifier = Modifier
        .offset(x = blXDp - halfHandleDp, y = blYDp - halfHandleDp)
        .size(handleSizeDp)
        .pointerInput(Unit) {
          detectDragGestures(
            onDragStart = { offset ->
              blTouchXPx = liveRawBlX + offset.x
              blTouchYPx = liveRawBlY + offset.y
              val dx = blTouchXPx - liveCenterXPx
              val dy = blTouchYPx - liveCenterYPx
              blTouchDist = hypot(dx, dy).coerceAtLeast(10f)
            },
            onDrag = { change, dragAmount ->
              change.consume()
              blTouchXPx += dragAmount.x
              blTouchYPx += dragAmount.y
              val dx = blTouchXPx - liveCenterXPx
              val dy = blTouchYPx - liveCenterYPx
              val currentDist = hypot(dx, dy).coerceAtLeast(10f)

              if (blTouchDist > 0f) {
                val deltaScale = currentDist / blTouchDist
                onResizeDrag(deltaScale)
              }
              blTouchDist = currentDist
            }
          )
        }
        .testTag("text_handle_resize_button")
    ) {
      Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
        Icon(
          imageVector = Icons.Default.OpenInFull,
          contentDescription = "Resize Text",
          tint = Color.White,
          modifier = Modifier.size(12.dp)
        )
      }
    }

    // --- CORNER 4: BOTTOM-RIGHT (Copy ❐ & Rotate/Scale) ---
    var brTouchXPx by remember { mutableFloatStateOf(0f) }
    var brTouchYPx by remember { mutableFloatStateOf(0f) }
    var brTouchDist by remember { mutableFloatStateOf(0f) }
    var brTouchAngle by remember { mutableFloatStateOf(0f) }

    Surface(
      onClick = onDuplicate,
      shape = CircleShape,
      color = Color(0xFF1E222D),
      shadowElevation = 2.dp,
      border = androidx.compose.foundation.BorderStroke(1.dp, Color.White),
      modifier = Modifier
        .offset(x = brXDp - halfHandleDp, y = brYDp - halfHandleDp)
        .size(handleSizeDp)
        .pointerInput(Unit) {
          detectDragGestures(
            onDragStart = { offset ->
              brTouchXPx = liveRawBrX + offset.x
              brTouchYPx = liveRawBrY + offset.y
              val dx = brTouchXPx - liveCenterXPx
              val dy = brTouchYPx - liveCenterYPx
              brTouchDist = hypot(dx, dy).coerceAtLeast(10f)
              brTouchAngle = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
            },
            onDrag = { change, dragAmount ->
              change.consume()
              brTouchXPx += dragAmount.x
              brTouchYPx += dragAmount.y
              val dx = brTouchXPx - liveCenterXPx
              val dy = brTouchYPx - liveCenterYPx

              val currentDist = hypot(dx, dy).coerceAtLeast(10f)
              val currentAngle = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()

              if (brTouchDist > 0f) {
                val deltaScale = currentDist / brTouchDist
                val deltaRotation = currentAngle - brTouchAngle
                onTransformHandleDrag(deltaScale, deltaRotation)
              }

              brTouchDist = currentDist
              brTouchAngle = currentAngle
            }
          )
        }
        .testTag("text_handle_copy_button")
    ) {
      Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
        Icon(
          imageVector = Icons.Default.ContentCopy,
          contentDescription = "Copy Text",
          tint = Color.White,
          modifier = Modifier.size(12.dp)
        )
      }
    }
  }
}

/**
 * Renders high-contrast bounding box and 4 corner touch handles (Delete, Scale/Rotate, Duplicate, Reset)
 * around the active element.
 */
@Composable
private fun TransformHandlesBox(
  centerXPx: Float,
  centerYPx: Float,
  baseWidthPx: Float,
  baseHeightPx: Float,
  scale: Float,
  rotation: Float,
  onDelete: () -> Unit,
  onDuplicate: () -> Unit,
  onReset: () -> Unit,
  onTransformHandleDrag: (deltaScale: Float, deltaRotation: Float) -> Unit
) {
  val density = LocalDensity.current

  val currentWidthPx = baseWidthPx * scale
  val currentHeightPx = baseHeightPx * scale

  val currentWidthDp = with(density) { currentWidthPx.toDp() }
  val currentHeightDp = with(density) { currentHeightPx.toDp() }

  val centerXDp = with(density) { centerXPx.toDp() }
  val centerYDp = with(density) { centerYPx.toDp() }

  val handleSizeDp = 28.dp
  val halfHandleDp = handleSizeDp / 2f

  Box(
    modifier = Modifier.fillMaxSize().zIndex(Float.MAX_VALUE)
  ) {
    // 1. Dashed/Solid Accent Bounding Border Box
    Box(
      modifier = Modifier
        .offset(
          x = centerXDp - (currentWidthDp / 2f),
          y = centerYDp - (currentHeightDp / 2f)
        )
        .size(currentWidthDp, currentHeightDp)
        .rotate(rotation)
        .border(
          width = 2.dp,
          color = CyanAccent,
          shape = RoundedCornerShape(8.dp)
        )
    )

    // Corner Positions relative to center with rotation applied
    val rad = Math.toRadians(rotation.toDouble())
    val halfW = currentWidthPx / 2f
    val halfH = currentHeightPx / 2f

    // Corner Offsets from Center
    // Top-Right Corner (Delete)
    val trX = centerXPx + (halfW * cos(rad) - (-halfH) * sin(rad)).toFloat()
    val trY = centerYPx + (halfW * sin(rad) + (-halfH) * cos(rad)).toFloat()

    // Bottom-Right Corner (Scale & Rotate Handle)
    val brX = centerXPx + (halfW * cos(rad) - (halfH) * sin(rad)).toFloat()
    val brY = centerYPx + (halfW * sin(rad) + (halfH) * cos(rad)).toFloat()

    // Top-Left Corner (Duplicate / Copy)
    val tlX = centerXPx + ((-halfW) * cos(rad) - (-halfH) * sin(rad)).toFloat()
    val tlY = centerYPx + ((-halfW) * sin(rad) + (-halfH) * cos(rad)).toFloat()

    // Bottom-Left Corner (Reset Scale/Rotation)
    val blX = centerXPx + ((-halfW) * cos(rad) - (halfH) * sin(rad)).toFloat()
    val blY = centerYPx + ((-halfW) * sin(rad) + (halfH) * cos(rad)).toFloat()

    // Live corner/center positions for the gesture closures (pointerInput(Unit) never restarts,
    // so without these every drag after the first one measured against the FIRST composition's
    // pivot and the scale/rotation jumped erratically).
    val liveBrX by rememberUpdatedState(brX)
    val liveBrY by rememberUpdatedState(brY)
    val liveCenterXPx by rememberUpdatedState(centerXPx)
    val liveCenterYPx by rememberUpdatedState(centerYPx)

    // Convert corners to DP
    val trXDp = with(density) { trX.toDp() }
    val trYDp = with(density) { trY.toDp() }

    val brXDp = with(density) { brX.toDp() }
    val brYDp = with(density) { brY.toDp() }

    val tlXDp = with(density) { tlX.toDp() }
    val tlYDp = with(density) { tlY.toDp() }

    val blXDp = with(density) { blX.toDp() }
    val blYDp = with(density) { blY.toDp() }

    // 2. Corner Handle Buttons
    // Top-Right: Delete
    Surface(
      onClick = onDelete,
      shape = CircleShape,
      color = Color(0xFFFF5252),
      shadowElevation = 4.dp,
      modifier = Modifier
        .offset(x = trXDp - halfHandleDp, y = trYDp - halfHandleDp)
        .size(handleSizeDp)
        .testTag("handle_delete_button")
    ) {
      Icon(
        Icons.Default.Close,
        contentDescription = "Delete Clip",
        tint = Color.White,
        modifier = Modifier
          .padding(4.dp)
          .fillMaxSize()
      )
    }

    // Top-Left: Duplicate
    Surface(
      onClick = onDuplicate,
      shape = CircleShape,
      color = PurpleAccent,
      shadowElevation = 4.dp,
      modifier = Modifier
        .offset(x = tlXDp - halfHandleDp, y = tlYDp - halfHandleDp)
        .size(handleSizeDp)
        .testTag("handle_duplicate_button")
    ) {
      Icon(
        Icons.Default.ContentCopy,
        contentDescription = "Duplicate Clip",
        tint = Color.White,
        modifier = Modifier
          .padding(5.dp)
          .fillMaxSize()
      )
    }

    // Bottom-Left: Reset Scale & Rotation
    Surface(
      onClick = onReset,
      shape = CircleShape,
      color = Color.DarkGray,
      shadowElevation = 4.dp,
      modifier = Modifier
        .offset(x = blXDp - halfHandleDp, y = blYDp - halfHandleDp)
        .size(handleSizeDp)
        .testTag("handle_reset_button")
    ) {
      Icon(
        Icons.Default.RestartAlt,
        contentDescription = "Reset Transform",
        tint = Color.White,
        modifier = Modifier
          .padding(4.dp)
          .fillMaxSize()
      )
    }

    // Bottom-Right: Single-Finger Drag Scale & Rotation Handle
    var touchPointXPx by remember { mutableFloatStateOf(0f) }
    var touchPointYPx by remember { mutableFloatStateOf(0f) }
    var lastTouchDist by remember { mutableFloatStateOf(0f) }
    var lastTouchAngle by remember { mutableFloatStateOf(0f) }

    Surface(
      shape = CircleShape,
      color = CyanAccent,
      shadowElevation = 6.dp,
      modifier = Modifier
        .offset(x = brXDp - halfHandleDp, y = brYDp - halfHandleDp)
        .size(handleSizeDp + 4.dp) // slightly larger for touch ease
        .pointerInput(Unit) {
          detectDragGestures(
            onDragStart = { offset ->
              touchPointXPx = liveBrX + offset.x
              touchPointYPx = liveBrY + offset.y
              val dx = touchPointXPx - liveCenterXPx
              val dy = touchPointYPx - liveCenterYPx
              lastTouchDist = hypot(dx, dy).coerceAtLeast(10f)
              lastTouchAngle = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
            },
            onDrag = { change, dragAmount ->
              change.consume()
              touchPointXPx += dragAmount.x
              touchPointYPx += dragAmount.y
              val dx = touchPointXPx - liveCenterXPx
              val dy = touchPointYPx - liveCenterYPx

              val currentDist = hypot(dx, dy).coerceAtLeast(10f)
              val currentAngle = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()

              if (lastTouchDist > 0f) {
                val deltaScale = currentDist / lastTouchDist
                val deltaRotation = currentAngle - lastTouchAngle
                onTransformHandleDrag(deltaScale, deltaRotation)
              }

              lastTouchDist = currentDist
              lastTouchAngle = currentAngle
            }
          )
        }
        .testTag("handle_transform_button")
    ) {
      Icon(
        Icons.Default.CropRotate,
        contentDescription = "Drag to Resize and Rotate",
        tint = Color.Black,
        modifier = Modifier
          .padding(4.dp)
          .fillMaxSize()
      )
    }
  }
}

