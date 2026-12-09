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
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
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
import com.example.domain.model.CropPreset
import com.example.domain.model.CropSettings
import com.example.domain.model.StickerClip
import com.example.domain.model.TextClip
import com.example.domain.model.TrackType
import com.example.domain.model.VideoClip
import com.example.engine.SelectedTrackElement
import com.example.engine.gestures.TransformGestureMath
import com.example.engine.composition.StickerDisplayMetrics
import com.example.engine.composition.ComposedFrame
import com.example.engine.composition.ShapeLayerRenderer
import com.example.engine.composition.VideoEffectRenderer
import com.example.engine.composition.StickerLayerRenderer
import com.example.engine.composition.StickerUserTransform
import com.example.engine.crop.CropDraftRegistry
import com.example.engine.crop.CropEditSession
import com.example.engine.crop.CropRenderTransformResolver
import com.example.engine.crop.resolvedCropForPresentation
import com.example.engine.crop.resolvedCropOf
import com.example.ui.components.crop.detectCropWindowGestures
import com.example.ui.components.crop.drawCropWindow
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
 * Direct Manipulation Touch Gesture Detector — the ONE gesture engine for every preview element
 * (video/PIP overlays, stickers/elements, text).
 *
 * Strict gesture separation, driven by an explicit per-gesture state machine
 * (`PRESSING -> DRAGGING -> MULTI`), reset on every gesture end so no state can ever stick:
 *
 * - 1-Finger Drag: ONLY updates position (pan); scale and rotation are strictly unchanged.
 *   The delta is read per pointer (never mixed across pointers) and mapped local -> screen with
 *   the element's SIGNED layer scale + visual rotation (`TransformGestureMath`), so the object
 *   tracks the finger 1:1 at any preview size, any element zoom, flip or committed rotation.
 * - 2-Finger Pinch/Twist: ONLY updates scale and rotation (optionally angle-snapped), around the
 *   gesture FOCAL POINT, with pointer-ID tracking: any membership change (finger added, lifted
 *   or replaced) re-baselines WITHOUT emitting, so a finger swap can never jump the object.
 *   Sub-threshold deltas are accumulated and flushed, so slow pinches still scale.
 * - Single-Tap selects the element; Double-Tap opens the editor. The tap is consumed so the
 *   parent canvas never misreads an element tap as a deselect or a preview zoom.
 * - Every real transform opens exactly ONE undo transaction (`onTransformStart` / `onTransformEnd`).
 *
 * All drag events are consumed so parent views never scroll or zoom accidentally.
 */
suspend fun PointerInputScope.detectElementTouchGestures(
  /** Read every event (not once per detector): the visual rotation changes while a gesture runs. */
  rotationDegreesProvider: () -> Float,
  parentWidthPx: Float,
  parentHeightPx: Float,
  onSelect: () -> Unit,
  onMoveDelta: (deltaNormX: Float, deltaNormY: Float) -> Unit,
  onTwoFingerTransform: ((scaleFactor: Float, rotationDeltaDeg: Float, focalNormX: Float, focalNormY: Float) -> Unit)? = null,
  onTransformStart: (() -> Unit)? = null,
  onTransformEnd: ((didTransform: Boolean) -> Unit)? = null,
  onTap: (() -> Unit)? = null,
  onDoubleTap: (() -> Unit)? = null,
  /**
   * Fills the scratch array with the element's CURRENT geometry so gesture maths can map
   * local <-> parent coordinates exactly (see [TransformGestureMath.GEO_*] index layout):
   * center in parent px, local half extents, SIGNED layer scale per axis (carries the flip).
   * Refreshed per event, because scale/rotation/position all move DURING a gesture.
   * null = unit scale, axis-aligned, full-parent geometry (rotation-only text boxes).
   */
  elementGeometryProvider: ((FloatArray) -> Unit)? = null,
  /** Optional two-finger angle snapping interval in degrees; 0 (default) = off. */
  rotationSnapDegrees: Float = 0f
) {
  var lastTapTime = 0L

  awaitEachGesture {
    // Gesture-local scratch: one allocation per gesture, never per pointer event.
    val geo = FloatArray(TransformGestureMath.GEO_SIZE)
    val out = FloatArray(2)

    awaitFirstDown(requireUnconsumed = false)

    // Gesture state machine. PHASE_PRESSING = finger down, under slop (tap candidate).
    // PHASE_DRAGGING = one finger past slop, moving the object. PHASE_MULTI = two+ fingers.
    var phase = PHASE_PRESSING
    var transformStarted = false
    var totalDragDist = 0f
    val touchSlop = viewConfiguration.touchSlop
    val downTime = System.currentTimeMillis()

    // Two-finger baseline state — the EXACT pointer ids that form the current spread, so a
    // lifted/replaced finger re-baselines instead of feeding its geometry into the old pair.
    var pinchId0 = -1L
    var pinchId1 = -1L
    var prevDist = 0f
    var prevAngle = 0f

    // Sub-threshold accumulators: a slow pinch emits nothing per event, but the accumulated
    // change is flushed the moment either deadband is crossed (the old per-event gate silently
    // dropped slow pinches — the object felt frozen).
    var accumScale = 1f
    var accumRotDeg = 0f
    var cumRotDeg = 0f
    var emittedRotDeg = 0f

    do {
      val event = awaitPointerEvent()
      val changes = event.changes

      // Refresh the element mapping for THIS event: scale, position and rotation all change
      // while a gesture runs (pinch -> drag in one touch), a per-gesture snapshot drifts.
      val rotationDegrees = rotationDegreesProvider()
      val rad = Math.toRadians(rotationDegrees.toDouble())
      val cosVal = cos(rad).toFloat()
      val sinVal = sin(rad).toFloat()
      var centerX = parentWidthPx / 2f
      var centerY = parentHeightPx / 2f
      var halfW = parentWidthPx / 2f
      var halfH = parentHeightPx / 2f
      var scaleX = 1f
      var scaleY = 1f
      if (elementGeometryProvider != null) {
        elementGeometryProvider.invoke(geo)
        centerX = geo[TransformGestureMath.GEO_CENTER_X]
        centerY = geo[TransformGestureMath.GEO_CENTER_Y]
        halfW = geo[TransformGestureMath.GEO_HALF_WIDTH]
        halfH = geo[TransformGestureMath.GEO_HALF_HEIGHT]
        scaleX = geo[TransformGestureMath.GEO_SCALE_X]
        scaleY = geo[TransformGestureMath.GEO_SCALE_Y]
      }

      // Pressed pointers, indexed loop (no per-event list allocation).
      var pressed = 0
      var c0: PointerInputChange? = null
      var c1: PointerInputChange? = null
      for (i in changes.indices) {
        val c = changes[i]
        if (c.pressed) {
          if (pressed == 0) c0 = c else if (pressed == 1) c1 = c
          pressed++
        }
      }

      if (pressed == 1) {
        val change = c0!!
        if (phase == PHASE_MULTI) {
          // 2 -> 1: continue dragging with the remaining finger. Its delta is its OWN movement
          // since the previous event, so re-anchoring is jump-free; reset the pinch baseline.
          phase = PHASE_DRAGGING
          pinchId0 = -1L
          pinchId1 = -1L
          prevDist = 0f
          prevAngle = 0f
          accumScale = 1f
          accumRotDeg = 0f
        }
        val dx = change.position.x - change.previousPosition.x
        val dy = change.position.y - change.previousPosition.y
        val dragDist = hypot(dx, dy)
        if (phase == PHASE_PRESSING) {
          totalDragDist += dragDist
          if (totalDragDist > touchSlop) {
            phase = PHASE_DRAGGING
            onSelect()
          }
        }
        if (phase == PHASE_DRAGGING && (dx != 0f || dy != 0f)) {
          change.consume()
          if (!transformStarted) {
            transformStarted = true
            onTransformStart?.invoke()
          }
          // Local layer space -> parent screen -> normalized pose units (1:1 with the finger).
          TransformGestureMath.mapLocalDeltaToScreen(dx, dy, scaleX, scaleY, cosVal, sinVal, out)
          TransformGestureMath.screenDeltaToNormalized(out[0], out[1], parentWidthPx, parentHeightPx, out)
          onMoveDelta(out[0], out[1])
        }
      } else if (pressed >= 2) {
        val p1 = c0!!
        val p2 = c1!!
        // Consume in EVERY multi-pointer case — including locked elements without a transform
        // callback — so fingers landing on an element never fall through to the parent canvas
        // as an accidental preview zoom/pan.
        for (i in changes.indices) {
          val c = changes[i]
          if (c.pressed) c.consume()
        }
        val id0 = p1.id.value
        val id1 = p2.id.value
        val dist = TransformGestureMath.pointerSpread(p1.position.x, p1.position.y, p2.position.x, p2.position.y)
        val angle = Math.toDegrees(
          atan2((p2.position.y - p1.position.y).toDouble(), (p2.position.x - p1.position.x).toDouble())
        ).toFloat()
        val pairChanged = phase != PHASE_MULTI || id0 != pinchId0 || id1 != pinchId1
        if (onTwoFingerTransform != null) {
          if (phase != PHASE_MULTI) {
            phase = PHASE_MULTI
            if (!transformStarted) {
              onSelect()
              transformStarted = true
              onTransformStart?.invoke()
            }
            // The first multi event only establishes the baseline — never emits.
          } else if (pairChanged) {
            // Finger lifted/replaced mid-gesture: re-baseline to the NEW pair without emitting
            // (the old spread belongs to a different pair of pointers — emitting it would jump).
          } else if (
            prevDist > TransformGestureMath.PINCH_BASELINE_MIN_PX &&
            dist > TransformGestureMath.PINCH_BASELINE_MIN_PX
          ) {
            accumScale *= dist / prevDist
            accumRotDeg += TransformGestureMath.angleDeltaDegrees(angle, prevAngle)
            if (
              abs(accumScale - 1f) > TransformGestureMath.SCALE_FLUSH_THRESHOLD ||
              abs(accumRotDeg) > TransformGestureMath.ROTATION_FLUSH_THRESHOLD_DEG
            ) {
              // Gesture focal point: midpoint of the two fingers, mapped local -> parent ->
              // normalized pose units, so the picture stays under the fingers while scaling.
              TransformGestureMath.mapLocalPointToScreen(
                (p1.position.x + p2.position.x) / 2f,
                (p1.position.y + p2.position.y) / 2f,
                centerX, centerY, halfW, halfH, scaleX, scaleY, cosVal, sinVal, out
              )
              TransformGestureMath.screenPointToNormalized(out[0], out[1], parentWidthPx, parentHeightPx, out)
              cumRotDeg += accumRotDeg
              val flushRot: Float
              if (rotationSnapDegrees > 0f) {
                // Snap the CUMULATIVE rotation to the grid: emitted deltas compensate back to
                // the nearest multiple, so the object rests exactly on a snap line.
                val target = TransformGestureMath.snapDegrees(cumRotDeg, rotationSnapDegrees)
                flushRot = target - emittedRotDeg
                emittedRotDeg = target
              } else {
                flushRot = accumRotDeg
              }
              onTwoFingerTransform(accumScale, flushRot, out[0], out[1])
              accumScale = 1f
              accumRotDeg = 0f
            }
          }
        }
        pinchId0 = id0
        pinchId1 = id1
        prevDist = dist
        prevAngle = angle
      }

      var anyPressed = false
      for (i in changes.indices) {
        if (changes[i].pressed) {
          anyPressed = true
          break
        }
      }
      if (!anyPressed) {
        // ACTION_UP / ACTION_CANCEL for every pointer: close the gesture. A cancelled gesture
        // commits what was applied so far (a half-drag) instead of leaving the transaction open.
        if (transformStarted) {
          onTransformEnd?.invoke(true)
        }
        if (phase == PHASE_PRESSING && totalDragDist <= touchSlop) {
          val now = System.currentTimeMillis()
          if (now - downTime < 400L) {
            // Consume the UP so the parent's deselect / preview-zoom tap detectors stay quiet.
            for (i in changes.indices) {
              changes[i].consume()
            }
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
    } while (anyPressed)
  }
}

/** Gesture state machine phases used by [detectElementTouchGestures]. */
private const val PHASE_PRESSING = 0
private const val PHASE_DRAGGING = 1
private const val PHASE_MULTI = 2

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
  /** Publishes a preview-only crop draft while the Crop tool frames an overlay (PIP) clip. */
  onCropOverlayChanged: (String, CropSettings) -> Unit = { _, _ -> },
  onUpdateSticker: (StickerClip) -> Unit,
  onDeleteClip: (String) -> Unit,
  onDuplicateClip: (String) -> Unit,
  /** Opens the ONE undo transaction for a whole transform gesture (drag / pinch / rotate / handle). */
  onTransformStart: () -> Unit = {},
  /** Closes it; commits one undo step only when the gesture actually changed the timeline. */
  onTransformEnd: () -> Unit = {},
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
  val configuration = LocalConfiguration.current
  val deviceScreenAspect = if (configuration.screenHeightDp > 0) {
    configuration.screenWidthDp.toFloat() / configuration.screenHeightDp.toFloat()
  } else CropPreset.FALLBACK_5_8_ASPECT
  // A crop draft may be the only state changing during a paused preview; observe its generation so
  // the non-compositor fallback pixels and edit bounds follow the same live window.
  val cropDraftVersion by CropDraftRegistry.version.collectAsState()
  // Crop tool open on one clip: that overlay shows the full picture with the crop window and owns
  // the crop gestures instead of the transform gestures.
  val cropSessionClipId by CropEditSession.suppressedClipId.collectAsState()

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

      // EXACTLY the layer scale the preview graphicsLayer applies (uniform kf.scale, the same
      // 3D depth factor, the flip riding on the sign) — the drag delta mapping must cancel the
      // very transform the pointer coordinates were measured through.
      // ComposedOverlay (the arena's per-layer pose) has no has3D flag: the depth zoom factor
      // only depends on depthZ, exactly as the graphicsLayer below computes it.
      val overlayDepthScale = if (kf.depthZ != 0f) {
        kf.perspective / (kf.perspective - kf.depthZ).coerceAtLeast(0.1f)
      } else 1f
      val overlayCropTransform = remember(
        overlay.id, overlay.crop, cropDraftVersion, cropSessionClipId, baseWidthPx, baseHeightPx,
        kf.scaleX, kf.scaleY, kf.rotation, overlay.rotationDegrees, overlayDepthScale
      ) {
        val crop = resolvedCropForPresentation(overlay, includeDrafts = true)
        if (crop == null) null else {
          val totalRotation = kf.rotation + overlay.rotationDegrees
          val baseHalf = CropRenderTransformResolver.rotatedPhysicalHalfExtents(
            baseWidthPx * 0.5f, baseHeightPx * 0.5f, totalRotation
          )
          val currentHalf = CropRenderTransformResolver.rotatedPhysicalHalfExtents(
            baseWidthPx * 0.5f * abs(kf.scaleX * overlayDepthScale),
            baseHeightPx * 0.5f * abs(kf.scaleY * overlayDepthScale),
            totalRotation
          )
          CropRenderTransformResolver.resolve(
            crop = crop,
            baseHalfWidthPx = baseHalf.first,
            baseHalfHeightPx = baseHalf.second,
            currentHalfWidthPx = currentHalf.first,
            currentHalfHeightPx = currentHalf.second,
            targetHalfWidthPx = baseHalf.first,
            targetHalfHeightPx = baseHalf.second
          )
        }
      }
      // Live geometry for the gesture detector's local <-> parent mapping. Refreshed on every
      // recomposition (i.e. on every transform write), read per pointer event: the object moves
      // WHILE the gesture runs, so a per-gesture snapshot would drift out from under the finger.
      val overlayGeometry = remember(overlay.id) { FloatArray(TransformGestureMath.GEO_SIZE) }
      overlayGeometry[TransformGestureMath.GEO_CENTER_X] = centerXPx + (overlayCropTransform?.translationX ?: 0f)
      overlayGeometry[TransformGestureMath.GEO_CENTER_Y] = centerYPx + (overlayCropTransform?.translationY ?: 0f)
      overlayGeometry[TransformGestureMath.GEO_HALF_WIDTH] = baseWidthPx / 2f
      overlayGeometry[TransformGestureMath.GEO_HALF_HEIGHT] = baseHeightPx / 2f
      val currentOverlayCropTransform by rememberUpdatedState(overlayCropTransform)
      // Per-axis, matching the graphicsLayer EXACTLY (it uses kf.scaleX/scaleY, not the average).
      overlayGeometry[TransformGestureMath.GEO_SCALE_X] = kf.scaleX * overlayDepthScale *
        (if (overlay.flipHorizontal) -1f else 1f) * (overlayCropTransform?.zoom ?: 1f) *
        (if (overlayCropTransform?.flipHorizontal == true) -1f else 1f)
      overlayGeometry[TransformGestureMath.GEO_SCALE_Y] = kf.scaleY * overlayDepthScale *
        (if (overlay.flipVertical) -1f else 1f) * (overlayCropTransform?.zoom ?: 1f) *
        (if (overlayCropTransform?.flipVertical == true) -1f else 1f)

      // Crop tool targeting this overlay: the box shows the FULL picture (the crop transform is
      // suppressed) and the crop window is drawn on it, with the crop gestures replacing the
      // transform gestures for the duration of the session.
      val isCropTarget = overlay.id == cropSessionClipId
      val overlayCropSettings = remember(overlay.id, overlay.crop, cropDraftVersion) {
        resolvedCropOf(overlay, includeDrafts = true)?.normalized() ?: CropSettings()
      }
      val currentOverlayCropSettings by rememberUpdatedState(overlayCropSettings)
      val overlayCropPreset = CropPreset.byId(overlayCropSettings.presetId) ?: CropPreset.CUSTOM
      val currentOverlayCropLockedAspect by rememberUpdatedState(
        overlayCropPreset.resolvedAspect(deviceScreenAspect)
      )
      val currentOnCropOverlayChanged by rememberUpdatedState(onCropOverlayChanged)
      val overlayBoxAspect = (baseWidthPx / baseHeightPx.coerceAtLeast(1f)).coerceIn(0.05f, 20f)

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
            val cropTransform = currentOverlayCropTransform
            val cropZoom = cropTransform?.zoom ?: 1f
            val cropFlipX = if (cropTransform?.flipHorizontal == true) -1f else 1f
            val cropFlipY = if (cropTransform?.flipVertical == true) -1f else 1f
            scaleX = kf.scaleX * depthScale * flipScaleX * cropZoom * cropFlipX
            scaleY = kf.scaleY * depthScale * flipScaleY * cropZoom * cropFlipY
            rotationZ = kf.rotation + clipRotationDegrees + (cropTransform?.rotationDegrees ?: 0f)
            translationX = cropTransform?.translationX ?: 0f
            translationY = cropTransform?.translationY ?: 0f
          }
          .border(
            width = if (isSelected) 2.dp else 1.dp,
            color = when {
              isSelected -> if (overlay.isLocked) RedAccent else AmberAccent
              else -> Color.Transparent
            },
            shape = RoundedCornerShape(8.dp)
          )
          .pointerInput(overlay.id, overlay.isLocked, isCropTarget, overlayBoxAspect) {
            if (isCropTarget && !overlay.isLocked) {
              // Crop session on this PIP: the box is the crop window's frame, so the same detector
              // as the main preview drives it; the transform gestures are suspended.
              detectCropWindowGestures(
                sourceAspectRatio = overlayBoxAspect,
                cropProvider = { currentOverlayCropSettings },
                aspectProvider = { currentOverlayCropLockedAspect },
                onChanged = { currentOnCropOverlayChanged(overlay.id, it) }
              )
              return@pointerInput
            }
            // Keyed on identity only: including kf.rotation/kf.scale here restarted the detector
            // on every transform callback, so a pinch applied exactly one increment and then died
            // (the restarted detector waits in awaitFirstDown for a NEW touch).
            detectElementTouchGestures(
              // Visual rotation of the layer = keyframe rotation + the Flip-tool committed
              // rotation. The old provider missed clip.rotationDegrees, so the drag delta was
              // un-rotated by the wrong angle whenever the Rotate ops were used.
              rotationDegreesProvider = {
                currentKf.rotation + currentOverlay.rotationDegrees +
                  (currentOverlayCropTransform?.rotationDegrees ?: 0f)
              },
              parentWidthPx = parentWidthPx,
              parentHeightPx = parentHeightPx,
              elementGeometryProvider = { out -> System.arraycopy(overlayGeometry, 0, out, 0, TransformGestureMath.GEO_SIZE) },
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
              onTwoFingerTransform = if (overlay.isLocked) null else { scaleFactor, rotDelta, focalX, focalY ->
                val clip = currentOverlay
                val rel = currentPosMsState - clip.timelineStartMs
                val activeKf = clip.keyframes.find { abs(it.timeMs - rel) <= 150L }
                if (activeKf != null) {
                  val updatedKeyframes = clip.keyframes.map { kfItem ->
                    if (kfItem.id == activeKf.id) {
                      kfItem.copy(
                        // Scale around the gesture focal point: the pose AT the fingers stays
                        // under them instead of the picture drifting out from the pinch.
                        posX = TransformGestureMath.focalScaledPosition(focalX, kfItem.posX, scaleFactor).coerceIn(-1.8f, 1.8f),
                        posY = TransformGestureMath.focalScaledPosition(focalY, kfItem.posY, scaleFactor).coerceIn(-1.8f, 1.8f),
                        scaleX = (kfItem.scaleX * scaleFactor).coerceIn(0.15f, 8.0f),
                        scaleY = (kfItem.scaleY * scaleFactor).coerceIn(0.15f, 8.0f),
                        rotation = (kfItem.rotation + rotDelta) % 360f
                      )
                    } else kfItem
                  }
                  currentOnUpdateOverlay(clip.copy(keyframes = updatedKeyframes))
                } else {
                  val newScale = (clip.cropScale * scaleFactor).coerceIn(0.15f, 8.0f)
                  val newX = TransformGestureMath.focalScaledPosition(focalX, clip.cropOffsetX, scaleFactor).coerceIn(-1.8f, 1.8f)
                  val newY = TransformGestureMath.focalScaledPosition(focalY, clip.cropOffsetY, scaleFactor).coerceIn(-1.8f, 1.8f)
                  val newRot = ((clip.rotationDegrees + rotDelta) % 360f).toInt()
                  currentOnUpdateOverlay(
                    clip.copy(cropScale = newScale, cropOffsetX = newX, cropOffsetY = newY, rotationDegrees = newRot)
                  )
                }
              },
              onTransformStart = onTransformStart,
              onTransformEnd = { onTransformEnd() },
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

        // Crop session: draw the crop window over the full PIP picture. The box's own
        // graphicsLayer already carries the PIP transform; the crop zoom is suppressed.
        if (isCropTarget) {
          Canvas(Modifier.fillMaxSize()) {
            drawCropWindow(currentOverlayCropSettings, overlayBoxAspect)
          }
        }
      }

      // If Overlay is Selected, Render Interactive Transform Handles around it (hidden while the
      // Crop tool owns this overlay's gestures and its window is the edit target).
      if (isSelected && !overlay.isLocked && !isCropTarget) {
        TransformHandlesBox(
          centerXPx = centerXPx,
          centerYPx = centerYPx,
          baseWidthPx = baseWidthPx,
          baseHeightPx = baseHeightPx,
          scale = kf.scale,
          // Same composed rotation the preview graphicsLayer applies (keyframe + Flip-tool ops);
          // passing only kf.rotation left the selection box and its handles misaligned with the
          // rendered element and made the corner-handle scale/rotate maths use wrong corners.
          rotation = kf.rotation + overlay.rotationDegrees,
          onDelete = { onDeleteClip(overlay.id) },
          onDuplicate = { onDuplicateClip(overlay.id) },
          onReset = {
            onTransformStart()
            onUpdateOverlay(overlay.copy(cropScale = 1.0f, rotationDegrees = 0))
            onTransformEnd()
          },
          onTransformStart = onTransformStart,
          onTransformEnd = onTransformEnd,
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

      // Live geometry for the gesture detector (see the overlay site comment): refreshed per
      // recomposition, read per pointer event. The sticker layer chain is
      // scale(animState.scale) x rotate x [3D depth scale], so the pointer coordinates the
      // detector receives were measured through exactly that product.
      val stickerGeometry = remember(sticker.id) { FloatArray(TransformGestureMath.GEO_SIZE) }
      val stickerDepthScale = if (animState.perspective > 0f && animState.depthZ != 0f) {
        animState.perspective / (animState.perspective - animState.depthZ).coerceAtLeast(0.1f)
      } else 1f
      stickerGeometry[TransformGestureMath.GEO_CENTER_X] = centerXPx
      stickerGeometry[TransformGestureMath.GEO_CENTER_Y] = centerYPx
      stickerGeometry[TransformGestureMath.GEO_HALF_WIDTH] = baseWidthPx / 2f
      stickerGeometry[TransformGestureMath.GEO_HALF_HEIGHT] = baseHeightPx / 2f
      stickerGeometry[TransformGestureMath.GEO_SCALE_X] = animState.scale * stickerDepthScale
      stickerGeometry[TransformGestureMath.GEO_SCALE_Y] = animState.scale * stickerDepthScale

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
              elementGeometryProvider = { out -> System.arraycopy(stickerGeometry, 0, out, 0, TransformGestureMath.GEO_SIZE) },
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
              onTwoFingerTransform = if (sticker.isLocked) null else { scaleFactor, rotDelta, focalX, focalY ->
                currentOnUpdateSticker(
                  StickerUserTransform.applyScaleRotation(
                    currentSticker,
                    scaleFactor,
                    rotDelta,
                    currentPosMsState,
                    focalX,
                    focalY
                  )
                )
              },
              onTransformStart = onTransformStart,
              onTransformEnd = { onTransformEnd() },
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
            onTransformStart()
            onUpdateSticker(sticker.copy(scale = 1.0f, rotation = 0f))
            onTransformEnd()
          },
          onTransformStart = onTransformStart,
          onTransformEnd = onTransformEnd,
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

      // Live geometry for the gesture detector (see the overlay site comment). The text touch
      // box is sized to the RENDERED bounds (the text's scale is already inside the measured
      // size) and only rotates, so the layer scale is exactly 1 on both axes.
      val textGeometry = remember(textClip.id) { FloatArray(TransformGestureMath.GEO_SIZE) }
      textGeometry[TransformGestureMath.GEO_CENTER_X] = centerXPx
      textGeometry[TransformGestureMath.GEO_CENTER_Y] = centerYPx
      textGeometry[TransformGestureMath.GEO_HALF_WIDTH] = currentWidthPx / 2f
      textGeometry[TransformGestureMath.GEO_HALF_HEIGHT] = currentHeightPx / 2f
      textGeometry[TransformGestureMath.GEO_SCALE_X] = 1f
      textGeometry[TransformGestureMath.GEO_SCALE_Y] = 1f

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
              elementGeometryProvider = { out -> System.arraycopy(textGeometry, 0, out, 0, TransformGestureMath.GEO_SIZE) },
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
              onTwoFingerTransform = if (textClip.isLocked) null else { scaleFactor, rotDelta, focalX, focalY ->
                val clip = currentTextClip
                // Raised upper bound from 10.0f to 50.0f so the boundary box keeps
                // growing with the text instead of stalling at a fixed ceiling.
                val newScale = (clip.scale * scaleFactor).coerceIn(0.15f, 50.0f)
                val newRot = if (rotDelta != 0f) (clip.rotation + rotDelta) % 360f else clip.rotation
                // Scale around the gesture focal point, matching the overlay/sticker behaviour.
                val newX = TransformGestureMath.focalScaledPosition(focalX, clip.posX, scaleFactor).coerceIn(-1.8f, 1.8f)
                val newY = TransformGestureMath.focalScaledPosition(focalY, clip.posY, scaleFactor).coerceIn(-1.8f, 1.8f)
                currentOnUpdateText(clip.copy(posX = newX, posY = newY, scale = newScale, rotation = newRot))
              },
              onTransformStart = onTransformStart,
              onTransformEnd = { onTransformEnd() },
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
          onTransformStart = onTransformStart,
          onTransformEnd = onTransformEnd,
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
  /** Opens/closes the ONE undo transaction while a corner handle is being dragged. */
  onTransformStart: () -> Unit = {},
  onTransformEnd: () -> Unit = {},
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
              onTransformStart()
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
            },
            onDragEnd = { onTransformEnd() },
            onDragCancel = { onTransformEnd() }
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
              onTransformStart()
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
            },
            onDragEnd = { onTransformEnd() },
            onDragCancel = { onTransformEnd() }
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
  /** Opens/closes the ONE undo transaction while the corner transform handle is dragged. */
  onTransformStart: () -> Unit = {},
  onTransformEnd: () -> Unit = {},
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
              onTransformStart()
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
            },
            onDragEnd = { onTransformEnd() },
            onDragCancel = { onTransformEnd() }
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

