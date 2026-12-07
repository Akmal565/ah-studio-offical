package com.example.ui.components.ar

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ahstudio.face.overlay.ArAdjustmentMath
import com.ahstudio.face.overlay.ArAdjustmentSpec
import com.ahstudio.face.overlay.ArAdjustmentSpecs
import com.ahstudio.face.overlay.ArSliderMetrics
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Palette for the professional slim AR sliders: dark grey inactive rail, neon teal/cyan progress. */
object ArSliderPalette {
  val ActiveProgress = Color(0xFF00E5CC)
  val InactiveTrack = Color(0xFF2B3542)
  val DisabledTrack = Color(0xFF1D2530)
  val DisabledThumb = Color(0xFF475569)
  val ThumbRing = Color(0xFF06151B)
  val ThumbCoreDot = Color(0xFF05333A)
  val CenterTick = Color(0xFF64748B)
  val Label = Color(0xFFCBD5E1)
  val ValueDefault = Color(0xFFE2E8F0)
  val ValueEdited = Color(0xFF00E5CC)
  val Muted = Color(0xFF94A3B8)
}

/**
 * One professional AR adjustment row:
 * `[Label (68dp)] [Value (48dp, tabular, beside label)] [Slim slider (weight 1f)] [Reset (32dp)]`.
 *
 * Fixed label/value/reset column widths mean the slider track never resizes mid-drag when the
 * readout changes length (e.g. `0%` -> `-50%`), and every row's track shares identical start/end X.
 * The whole slider area is [ArSliderMetrics.TOUCH_ROW_HEIGHT_DP] (40dp) tall for comfortable touch,
 * while the visible rail stays [ArSliderMetrics.TRACK_DP] (4dp) with a 14dp circular thumb.
 */
@Composable
fun ArAdjustmentSlider(
  spec: ArAdjustmentSpec,
  value: Float,
  onValueChange: (Float) -> Unit,
  modifier: Modifier = Modifier,
  defaultValue: Float = spec.defaultValue,
  enabled: Boolean = true,
  sliderTestTag: String = "ar_slider_${spec.id}",
  onValueChangeFinished: (() -> Unit)? = null,
) {
  val quantized = ArAdjustmentMath.quantize(spec, value)
  val quantizedDefault = ArAdjustmentMath.quantize(spec, defaultValue)
  val edited = ArAdjustmentMath.isEdited(spec, quantized, quantizedDefault)
  val readout = ArAdjustmentMath.format(spec, quantized)

  Row(
    modifier = modifier
      .fillMaxWidth()
      .height(ArSliderMetrics.TOUCH_ROW_HEIGHT_DP.dp)
      .testTag("ar_row_${spec.id}"),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Text(
      text = spec.label,
      color = if (enabled) ArSliderPalette.Label else ArSliderPalette.Muted.copy(alpha = 0.5f),
      fontSize = 11.5.sp,
      fontWeight = FontWeight.Medium,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
      modifier = Modifier.width(ArSliderMetrics.LABEL_WIDTH_DP.dp),
    )
    Spacer(modifier = Modifier.width(ArSliderMetrics.LABEL_VALUE_GAP_DP.dp))
    Text(
      text = readout,
      color = when {
        !enabled -> ArSliderPalette.Muted.copy(alpha = 0.5f)
        edited -> ArSliderPalette.ValueEdited
        else -> ArSliderPalette.ValueDefault
      },
      fontSize = 11.5.sp,
      fontWeight = FontWeight.SemiBold,
      style = TextStyle(fontFeatureSettings = "tnum"),
      textAlign = TextAlign.End,
      maxLines = 1,
      modifier = Modifier
        .width(ArSliderMetrics.VALUE_WIDTH_DP.dp)
        .testTag("ar_value_${spec.id}"),
    )
    Spacer(modifier = Modifier.width(ArSliderMetrics.VALUE_TRACK_GAP_DP.dp))

    SlimArSlider(
      spec = spec,
      value = quantized,
      defaultValue = quantizedDefault,
      onValueChange = onValueChange,
      onValueChangeFinished = onValueChangeFinished,
      enabled = enabled,
      modifier = Modifier
        .weight(1f)
        .fillMaxHeight()
        .testTag(sliderTestTag),
    )

    // Fixed-width slot: hiding/showing the reset affordance never shifts the slider track.
    Box(
      modifier = Modifier
        .width(ArSliderMetrics.RESET_SLOT_DP.dp)
        .fillMaxHeight(),
      contentAlignment = Alignment.Center,
    ) {
      if (edited && enabled) {
        Icon(
          imageVector = Icons.Default.Refresh,
          contentDescription = "Reset ${spec.label}",
          tint = ArSliderPalette.Muted,
          modifier = Modifier
            .size(ArSliderMetrics.RESET_SLOT_DP.dp)
            .clip(CircleShape)
            .clickable {
              onValueChange(quantizedDefault)
              onValueChangeFinished?.invoke()
            }
            .padding(8.dp)
            .testTag("ar_reset_${spec.id}"),
        )
      }
    }
  }
}

/**
 * Custom slim horizontal slider: 4dp rounded rail, 14dp circular thumb (16dp while pressed/dragged),
 * centre-origin progress + neutral tick for bipolar controls (Offset X/Y, Rotation).
 *
 * Interaction contract (premium editor behaviour):
 *  - A horizontal drag on/near the thumb is relative (no jump to finger X).
 *  - A horizontal drag starting away from the thumb seeks to the touch point, then continues.
 *  - A vertical drag is left unconsumed so the bottom sheet can scroll.
 *  - Single tap seeks; double tap restores [defaultValue].
 *  - Recomposition during a drag NEVER restarts the pointer coroutine (`rememberUpdatedState`).
 *  - TalkBack `setProgress`, keyboard Left/Right, and RTL layouts all use [ArAdjustmentMath].
 */
@Composable
internal fun SlimArSlider(
  spec: ArAdjustmentSpec,
  value: Float,
  defaultValue: Float,
  onValueChange: (Float) -> Unit,
  onValueChangeFinished: (() -> Unit)?,
  enabled: Boolean,
  modifier: Modifier = Modifier,
) {
  val latestSpec by rememberUpdatedState(spec)
  val latestValue by rememberUpdatedState(ArAdjustmentMath.quantize(spec, value))
  val latestDefault by rememberUpdatedState(ArAdjustmentMath.quantize(spec, defaultValue))
  val latestOnValueChange by rememberUpdatedState(onValueChange)
  val latestOnFinished by rememberUpdatedState(onValueChangeFinished)
  val latestEnabled by rememberUpdatedState(enabled)
  val layoutDirection = LocalLayoutDirection.current
  val isRtl = layoutDirection == LayoutDirection.Rtl
  val latestRtl by rememberUpdatedState(isRtl)
  val haptics = LocalHapticFeedback.current

  val interactionSource = remember { MutableInteractionSource() }
  val isFocused by interactionSource.collectIsFocusedAsState()
  var dragging by remember { mutableStateOf(false) }
  var pressed by remember { mutableStateOf(false) }

  val readout = ArAdjustmentMath.format(spec, latestValue)
  val active = dragging || pressed || isFocused

  Box(
    modifier = modifier
      .semantics(mergeDescendants = true) {
        contentDescription = spec.label
        stateDescription = readout
        if (!enabled) disabled()
        progressBarRangeInfo = ProgressBarRangeInfo(latestValue, spec.min..spec.max, spec.steps)
        setProgress { target ->
          if (!latestEnabled) {
            false
          } else {
            val resolved = ArAdjustmentMath.quantize(latestSpec, target)
            if (resolved == latestValue) {
              false
            } else {
              latestOnValueChange(resolved)
              latestOnFinished?.invoke()
              true
            }
          }
        }
      }
      .onKeyEvent { event ->
        if (!enabled || event.type != KeyEventType.KeyDown) return@onKeyEvent false
        val direction = if (isRtl) -1f else 1f
        val delta = when (event.key) {
          Key.DirectionLeft -> -spec.step * direction
          Key.DirectionRight -> spec.step * direction
          else -> return@onKeyEvent false
        }
        val next = ArAdjustmentMath.quantize(spec, latestValue + delta)
        if (next != latestValue) {
          onValueChange(next)
          onValueChangeFinished?.invoke()
        }
        true
      }
      .focusable(enabled = enabled, interactionSource = interactionSource)
      .pointerInput(Unit) {
        // One gesture owner so tap and drag cannot consume each other's downs. Vertical movement
        // past slop is left unconsumed so the sheet's verticalScroll can take the pointer.
        // Negative sentinel, not 0 and not Long.MIN_VALUE. Uptime 0 is a real first tap on
        // Robolectric, and subtracting Long.MIN_VALUE overflows into a negative gap that still
        // looks like a double-tap — the first track tap then resets instead of seeking.
        var lastTapUptime = -1L
        val slop = viewConfiguration.touchSlop
        val doubleTapTimeout = viewConfiguration.doubleTapTimeoutMillis
        awaitEachGesture {
          val down = awaitFirstDown(requireUnconsumed = false)
          if (!latestEnabled) return@awaitEachGesture
          pressed = true
          val pointerId = down.id
          val width = size.width.toFloat()
          val restingR = ArSliderMetrics.THUMB_DP.dp.toPx() / 2f
          var totalX = 0f
          var totalY = 0f
          var horizontal = false
          var anchor = latestValue

          while (true) {
            val event = awaitPointerEvent()
            val change = event.changes.firstOrNull { it.id == pointerId }
            if (change == null || change.changedToUp() || !change.pressed) {
              pressed = false
              dragging = false
              if (latestEnabled && change != null && !horizontal) {
                val isDouble = ArAdjustmentMath.isDoubleTap(
                  down.uptimeMillis, lastTapUptime, doubleTapTimeout
                )
                // A completed double-tap consumes the pair. Reset to the negative sentinel so the
                // next tap is a seek even when the clock is still inside doubleTapTimeout of 0.
                lastTapUptime = if (isDouble) -1L else down.uptimeMillis
                if (isDouble) {
                  latestOnValueChange(latestDefault)
                } else {
                  val visualX = if (latestRtl) width - down.position.x else down.position.x
                  latestOnValueChange(
                    ArAdjustmentMath.fromFraction(latestSpec, xToFraction(visualX, width, restingR))
                  )
                }
                latestOnFinished?.invoke()
              } else if (horizontal && latestEnabled) {
                latestOnFinished?.invoke()
              }
              break
            }
            val delta = change.positionChange()
            totalX += delta.x
            totalY += delta.y
            if (!horizontal) {
              if (abs(totalY) > slop && abs(totalY) > abs(totalX)) {
                // Vertical wins: do not consume, so the parent sheet scrolls.
                pressed = false
                break
              }
              if (abs(totalX) <= slop) continue
              horizontal = true
              dragging = true
              val (startX, endX) = thumbTravel(width, restingR)
              val frac = ArAdjustmentMath.fraction(latestSpec, latestValue)
              val thumbVisualX = startX + frac * (endX - startX)
              val thumbCanvasX = if (latestRtl) width - thumbVisualX else thumbVisualX
              val grabRadiusPx = (ArSliderMetrics.DRAG_THUMB_DP.dp.toPx() / 2f) + 12.dp.toPx()
              val onThumb = abs(down.position.x - thumbCanvasX) <= grabRadiusPx
              anchor = if (onThumb) {
                latestValue
              } else {
                val visualX = if (latestRtl) width - down.position.x else down.position.x
                val seeked = ArAdjustmentMath.fromFraction(latestSpec, xToFraction(visualX, width, restingR))
                latestOnValueChange(seeked)
                seeked
              }
            }
            change.consume()
            val (startX, endX) = thumbTravel(width, restingR)
            val travel = (endX - startX).coerceAtLeast(1f)
            val signed = if (latestRtl) -totalX else totalX
            val raw = anchor + (signed / travel) * (latestSpec.max - latestSpec.min)
            val next = ArAdjustmentMath.quantize(latestSpec, raw)
            if (next != latestValue) {
              if (latestSpec.bipolar && (latestValue == 0f) != (next == 0f)) {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
              }
              latestOnValueChange(next)
            }
          }
        }
      },
  ) {
    Canvas(modifier = Modifier.fillMaxSize()) {
      val width = size.width
      val cy = size.height / 2f
      val trackH = ArSliderMetrics.TRACK_DP.dp.toPx()
      val restingR = ArSliderMetrics.THUMB_DP.dp.toPx() / 2f
      val visualR = (if (active) ArSliderMetrics.DRAG_THUMB_DP else ArSliderMetrics.THUMB_DP).dp.toPx() / 2f
      val (startX, endX) = thumbTravel(width, restingR)

      val frac = ArAdjustmentMath.fraction(spec, latestValue)
      val originFrac = ArAdjustmentMath.originFraction(spec)
      val thumbVisualX = startX + frac * (endX - startX)
      val originVisualX = startX + originFrac * (endX - startX)
      val thumbX = if (isRtl) width - thumbVisualX else thumbVisualX
      val originX = if (isRtl) width - originVisualX else originVisualX
      val railStart = if (isRtl) width - startX else startX
      val railEnd = if (isRtl) width - endX else endX

      val trackColor = if (enabled) ArSliderPalette.InactiveTrack else ArSliderPalette.DisabledTrack
      val progressColor = if (enabled) ArSliderPalette.ActiveProgress else ArSliderPalette.DisabledThumb

      // Focus ring around the touch band (keyboard / D-pad navigation).
      if (isFocused && enabled) {
        drawRoundRect(
          color = ArSliderPalette.ActiveProgress.copy(alpha = 0.45f),
          topLeft = Offset(0f, 3.dp.toPx()),
          size = Size(width, size.height - 6.dp.toPx()),
          cornerRadius = CornerRadius(6.dp.toPx()),
          style = Stroke(width = 1.dp.toPx()),
        )
      }

      // 1. Full 4dp dark-grey inactive rail.
      drawLine(
        color = trackColor,
        start = Offset(railStart, cy),
        end = Offset(railEnd, cy),
        strokeWidth = trackH,
        cap = StrokeCap.Round,
      )

      // 2. Neon teal/cyan active progress (from left/start edge, or from neutral centre if bipolar).
      if (abs(thumbX - originX) > 0.5f) {
        drawLine(
          color = progressColor,
          start = Offset(min(thumbX, originX), cy),
          end = Offset(max(thumbX, originX), cy),
          strokeWidth = trackH,
          cap = StrokeCap.Round,
        )
      }

      // 3. Neutral centre notch for signed controls (drawn under the thumb).
      if (spec.bipolar) {
        val tickHalf = ArSliderMetrics.CENTER_TICK_HEIGHT_DP.dp.toPx() / 2f
        drawLine(
          color = ArSliderPalette.CenterTick,
          start = Offset(originX, cy - tickHalf),
          end = Offset(originX, cy + tickHalf),
          strokeWidth = ArSliderMetrics.CENTER_TICK_WIDTH_DP.dp.toPx(),
          cap = StrokeCap.Round,
        )
      }

      // 4. Soft halo while interacting + circular thumb with hairline separation ring.
      if (active && enabled) {
        drawCircle(
          color = ArSliderPalette.ActiveProgress.copy(alpha = 0.18f),
          radius = ArSliderMetrics.HALO_DP.dp.toPx() / 2f,
          center = Offset(thumbX, cy),
        )
      }
      val center = Offset(thumbX, cy)
      drawCircle(color = ArSliderPalette.ThumbRing, radius = visualR + 1.dp.toPx(), center = center)
      drawCircle(
        color = if (enabled) ArSliderPalette.ActiveProgress else ArSliderPalette.DisabledThumb,
        radius = visualR,
        center = center,
      )
      if (enabled) {
        drawCircle(
          color = ArSliderPalette.ThumbCoreDot.copy(alpha = 0.45f),
          radius = 1.8.dp.toPx(),
          center = center,
        )
      }
    }
  }
}

/**
 * Stateless Filter Adjustments section (Scale, Offset X, Offset Y, Rotation, Opacity).
 *
 * `ArEffectSelectorPanel` binds this directly to `StudioViewModel`'s StateFlows and setters; UI
 * tests mount the exact same composable at multiple screen widths to verify row spacing,
 * independent dragging, real-time readouts and reset behaviour.
 */
@Composable
fun ArFilterAdjustmentControls(
  scale: Float,
  offsetX: Float,
  offsetY: Float,
  rotation: Float,
  opacity: Float,
  defaultScale: Float,
  defaultOffsetY: Float,
  onScaleChange: (Float) -> Unit,
  onOffsetXChange: (Float) -> Unit,
  onOffsetYChange: (Float) -> Unit,
  onRotationChange: (Float) -> Unit,
  onOpacityChange: (Float) -> Unit,
  onResetAll: () -> Unit,
  modifier: Modifier = Modifier,
  title: String = "Adjustments",
) {
  val scaleSpec = remember(defaultScale) { ArAdjustmentSpecs.SCALE.withDefault(defaultScale) }
  val offsetYSpec = remember(defaultOffsetY) { ArAdjustmentSpecs.OFFSET_Y.withDefault(defaultOffsetY) }
  val anyEdited =
    ArAdjustmentMath.isEdited(scaleSpec, scale) ||
      ArAdjustmentMath.isEdited(ArAdjustmentSpecs.OFFSET_X, offsetX) ||
      ArAdjustmentMath.isEdited(offsetYSpec, offsetY) ||
      ArAdjustmentMath.isEdited(ArAdjustmentSpecs.ROTATION, rotation) ||
      ArAdjustmentMath.isEdited(ArAdjustmentSpecs.OPACITY, opacity)

  Column(
    modifier = modifier.fillMaxWidth().testTag("ar_adjustments_section"),
  ) {
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .height(24.dp),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Text(
        text = title,
        color = Color.White,
        fontSize = 12.sp,
        fontWeight = FontWeight.Bold,
      )
      if (anyEdited) {
        Text(
          text = "Reset",
          color = ArSliderPalette.ActiveProgress,
          fontSize = 11.sp,
          fontWeight = FontWeight.SemiBold,
          modifier = Modifier
            .clip(CircleShape)
            .clickable(onClick = onResetAll)
            .padding(horizontal = 8.dp, vertical = 3.dp)
            .testTag("ar_adjustments_reset_all"),
        )
      }
    }
    Spacer(modifier = Modifier.height(2.dp))
    Column(
      modifier = Modifier.fillMaxWidth(),
      verticalArrangement = Arrangement.spacedBy(ArSliderMetrics.ROW_SPACING_DP.dp),
    ) {
      ArAdjustmentSlider(
        spec = scaleSpec,
        value = scale,
        defaultValue = scaleSpec.defaultValue,
        onValueChange = onScaleChange,
      )
      ArAdjustmentSlider(
        spec = ArAdjustmentSpecs.OFFSET_X,
        value = offsetX,
        onValueChange = onOffsetXChange,
      )
      ArAdjustmentSlider(
        spec = offsetYSpec,
        value = offsetY,
        defaultValue = offsetYSpec.defaultValue,
        onValueChange = onOffsetYChange,
      )
      ArAdjustmentSlider(
        spec = ArAdjustmentSpecs.ROTATION,
        value = rotation,
        onValueChange = onRotationChange,
      )
      ArAdjustmentSlider(
        spec = ArAdjustmentSpecs.OPACITY,
        value = opacity,
        onValueChange = onOpacityChange,
      )
    }
  }
}

/** Thumb centre travel `[startX, endX]` so the resting thumb never overhangs either rail end. */
private fun thumbTravel(widthPx: Float, restingThumbRadiusPx: Float): Pair<Float, Float> {
  val start = restingThumbRadiusPx.coerceAtMost(widthPx / 2f)
  val end = (widthPx - restingThumbRadiusPx).coerceAtLeast(start)
  return start to end
}

/** Maps a visual (LTR-oriented) X coordinate to 0..1 using the exact same travel as the Canvas. */
private fun xToFraction(x: Float, widthPx: Float, restingThumbRadiusPx: Float): Float {
  val (start, end) = thumbTravel(widthPx, restingThumbRadiusPx)
  if (end <= start) return 0f
  return ((x - start) / (end - start)).coerceIn(0f, 1f)
}
