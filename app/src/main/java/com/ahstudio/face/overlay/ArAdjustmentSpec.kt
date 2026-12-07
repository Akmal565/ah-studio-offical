package com.ahstudio.face.overlay

import kotlin.math.abs
import kotlin.math.round
import kotlin.math.roundToInt

/**
 * How an AR adjustment readout is rendered beside its label.
 *
 * Pure Kotlin (no Android / Compose imports) so the complete slider control law — readout, thumb
 * position, quantisation and reset threshold — is executable on a plain JVM.
 */
enum class ArAdjustmentFormat {
  /** Unsigned percentage, e.g. `125%` (Scale, Opacity, Face Reshape). */
  PERCENT,

  /** Signed percentage with an explicit sign away from zero, e.g. `+12%`, `-8%`, `0%`. */
  SIGNED_PERCENT,

  /** Signed degrees with an explicit sign away from zero, e.g. `+45°`, `-30°`, `0°`. */
  DEGREES,
}

/**
 * Single source of truth for one AR slider row.
 *
 * @property id Stable identifier used for test tags and semantics (`scale`, `offset_x`, ...).
 * @property label Short row label shown to the left of the value readout.
 * @property min Inclusive engine minimum.
 * @property max Inclusive engine maximum.
 * @property step Engine increment matching one displayed unit (1% or 1°).
 * @property defaultValue Neutral engine value (Scale / Offset Y use the filter's own default).
 * @property bipolar When true, active progress grows from the neutral centre tick instead of the
 *   left edge (Offset X/Y, Rotation).
 */
data class ArAdjustmentSpec(
  val id: String,
  val label: String,
  val min: Float,
  val max: Float,
  val step: Float,
  val defaultValue: Float,
  val format: ArAdjustmentFormat,
  val bipolar: Boolean = false,
) {
  init {
    require(max > min) { "Slider $id must have max > min" }
    require(step > 0f && step <= max - min) { "Slider $id step must be inside its range" }
    require(defaultValue in min..max) { "Slider $id default must be inside its range" }
  }

  /** Compose `ProgressBarRangeInfo.steps` (number of discrete intervals minus one). */
  val steps: Int get() = (((max - min) / step).roundToInt() - 1).coerceAtLeast(0)

  fun withDefault(value: Float): ArAdjustmentSpec = copy(defaultValue = value.coerceIn(min, max))
}

/** Every AR Face Filters panel slider, matching the ranges the panel and engine already use. */
object ArAdjustmentSpecs {
  /** Range previously hardcoded in `ArEffectSelectorPanel`: 0.5f..2.0f. */
  val SCALE = ArAdjustmentSpec(
    id = "scale", label = "Scale",
    min = 0.5f, max = 2.0f, step = 0.01f, defaultValue = 1.0f,
    format = ArAdjustmentFormat.PERCENT,
  )

  /** Horizontal face-box shift as a fraction of upright frame width (mirrors Offset Y). */
  val OFFSET_X = ArAdjustmentSpec(
    id = "offset_x", label = "Offset X",
    min = -0.5f, max = 0.5f, step = 0.01f, defaultValue = 0.0f,
    format = ArAdjustmentFormat.SIGNED_PERCENT, bipolar = true,
  )

  /** Range previously hardcoded in `ArEffectSelectorPanel`: -0.5f..0.5f. */
  val OFFSET_Y = ArAdjustmentSpec(
    id = "offset_y", label = "Offset Y",
    min = -0.5f, max = 0.5f, step = 0.01f, defaultValue = 0.0f,
    format = ArAdjustmentFormat.SIGNED_PERCENT, bipolar = true,
  )

  /** Additional clockwise art rotation on top of the tracked face roll, in degrees. */
  val ROTATION = ArAdjustmentSpec(
    id = "rotation", label = "Rotation",
    min = -180f, max = 180f, step = 1f, defaultValue = 0f,
    format = ArAdjustmentFormat.DEGREES, bipolar = true,
  )

  /** Range previously hardcoded in `ArEffectSelectorPanel`: 0.1f..1.0f. */
  val OPACITY = ArAdjustmentSpec(
    id = "opacity", label = "Opacity",
    min = 0.1f, max = 1.0f, step = 0.01f, defaultValue = 1.0f,
    format = ArAdjustmentFormat.PERCENT,
  )

  /** Filter transform sliders in their top-to-bottom panel order. */
  val FILTER_ORDER: List<ArAdjustmentSpec> = listOf(SCALE, OFFSET_X, OFFSET_Y, ROTATION, OPACITY)

  private fun reshape(id: String, label: String) = ArAdjustmentSpec(
    id = id, label = label,
    min = 0.0f, max = 1.0f, step = 0.01f, defaultValue = 0.0f,
    format = ArAdjustmentFormat.PERCENT,
  )

  val RESHAPE_EYES = reshape("eyes", "Big Eyes")
  val RESHAPE_SLIM = reshape("slim", "Slim Face")
  val RESHAPE_JAW = reshape("jaw", "Jawline")
  val RESHAPE_NOSE = reshape("nose", "Nose")
  val RESHAPE_CHIN = reshape("chin", "Chin")
  val RESHAPE_SMILE = reshape("smile", "Smile")

  /** Live mesh-warp sliders in their existing panel order (range preserved at 0f..1f). */
  val RESHAPE_ORDER: List<ArAdjustmentSpec> = listOf(
    RESHAPE_EYES, RESHAPE_SLIM, RESHAPE_JAW, RESHAPE_NOSE, RESHAPE_CHIN, RESHAPE_SMILE,
  )
}

/**
 * THE single mapping between engine floats, thumb fractions and readout strings for AR sliders.
 *
 * Keeping these together fixes the drift where the thumb used continuous floats while the label
 * truncated `(v * 100).toInt()`, so the displayed value and the stored value could disagree and
 * dragging jittered as label width changed.
 */
object ArAdjustmentMath {

  private const val EPSILON = 1e-4f

  /** Clamps [raw] to the spec range and snaps to the spec's display step; never returns `-0.0`. */
  fun quantize(spec: ArAdjustmentSpec, raw: Float): Float {
    if (raw.isNaN()) return spec.defaultValue
    val clamped = raw.coerceIn(spec.min, spec.max)
    val snapped = spec.min + round((clamped - spec.min) / spec.step) * spec.step
    val result = snapped.coerceIn(spec.min, spec.max)
    return if (abs(result) < EPSILON) 0f else result
  }

  /** Engine value -> normalised thumb fraction in 0..1. */
  fun fraction(spec: ArAdjustmentSpec, value: Float): Float {
    val v = value.coerceIn(spec.min, spec.max)
    return ((v - spec.min) / (spec.max - spec.min)).coerceIn(0f, 1f)
  }

  /** Normalised thumb fraction (0..1) -> quantised engine value. */
  fun fromFraction(spec: ArAdjustmentSpec, fraction: Float): Float {
    val f = if (fraction.isNaN()) 0f else fraction.coerceIn(0f, 1f)
    return quantize(spec, spec.min + f * (spec.max - spec.min))
  }

  /** Thumb fraction at which bipolar progress starts (neutral centre). */
  fun originFraction(spec: ArAdjustmentSpec): Float =
    if (spec.bipolar) fraction(spec, 0f.coerceIn(spec.min, spec.max)) else 0f

  /** Fixed-width friendly readout beside the label; zero never carries a `-` or `+` sign. */
  fun format(spec: ArAdjustmentSpec, value: Float): String {
    val scaled = when (spec.format) {
      ArAdjustmentFormat.PERCENT, ArAdjustmentFormat.SIGNED_PERCENT ->
        (quantize(spec, value) * 100f).roundToInt()
      ArAdjustmentFormat.DEGREES -> quantize(spec, value).roundToInt()
    }
    val intValue = if (scaled == 0) 0 else scaled
    val suffix = if (spec.format == ArAdjustmentFormat.DEGREES) "°" else "%"
    return when (spec.format) {
      ArAdjustmentFormat.PERCENT -> "$intValue$suffix"
      ArAdjustmentFormat.SIGNED_PERCENT, ArAdjustmentFormat.DEGREES ->
        if (intValue > 0) "+$intValue$suffix" else "$intValue$suffix"
    }
  }

  /** True when [value] differs from [default] by at least one display step (drives reset affordance). */
  fun isEdited(spec: ArAdjustmentSpec, value: Float, default: Float = spec.defaultValue): Boolean =
    abs(quantize(spec, value) - quantize(spec, default)) >= spec.step - EPSILON

  /**
   * True only when a previous tap exists and the gap is inside [timeoutMillis].
   *
   * [lastTapUptime] must be negative when no tap has been seen. `0` is a real uptime
   * (Robolectric's clock starts at boot 0) and `Long.MIN_VALUE` underflows
   * `downUptime - last`, so both sentinels classify the first tap as a double-tap reset.
   */
  fun isDoubleTap(downUptimeMillis: Long, lastTapUptime: Long, timeoutMillis: Long): Boolean {
    if (lastTapUptime < 0L || timeoutMillis < 0L) return false
    val gap = downUptimeMillis - lastTapUptime
    return gap in 0L..timeoutMillis
  }
}

/**
 * Visual + touch geometry contract shared by the slider composable, layout tests and verifiers.
 *
 * Values are dp. Track is 4dp (inside the required 4–5dp band); resting thumb is 14dp and pressed
 * thumb is 16dp (inside the required 12–16dp band). Each row's touch band is 40dp tall with a 4dp
 * gap between rows, so neighbouring rows never overlap visually or in touch hit-testing while a
 * thumb still has a comfortable vertical grab area on phones.
 */
object ArSliderMetrics {
  const val TRACK_DP = 4f
  const val THUMB_DP = 14f
  const val DRAG_THUMB_DP = 16f
  const val TOUCH_ROW_HEIGHT_DP = 40f
  const val ROW_SPACING_DP = 4f
  const val LABEL_WIDTH_DP = 68f
  const val VALUE_WIDTH_DP = 52f
  const val RESET_SLOT_DP = 32f
  const val LABEL_VALUE_GAP_DP = 4f
  const val VALUE_TRACK_GAP_DP = 8f
  const val SECTION_HORIZONTAL_PADDING_DP = 12f
  const val CENTER_TICK_WIDTH_DP = 1.5f
  const val CENTER_TICK_HEIGHT_DP = 10f
  const val HALO_DP = 24f

  /** Centre-to-centre pitch of adjacent slider rows (touch bands never overlap). */
  const val ROW_PITCH_DP = TOUCH_ROW_HEIGHT_DP + ROW_SPACING_DP

  /** Width left for the slider track + thumb at a given screen width in dp. */
  fun sliderWidthDp(screenWidthDp: Float): Float {
    val chrome = 2 * SECTION_HORIZONTAL_PADDING_DP +
      LABEL_WIDTH_DP + LABEL_VALUE_GAP_DP +
      VALUE_WIDTH_DP + VALUE_TRACK_GAP_DP +
      RESET_SLOT_DP
    return (screenWidthDp - chrome).coerceAtLeast(0f)
  }

  /** Vertical bounds `[topDp, bottomDp)` of zero-based row [index] in a slider list. */
  fun rowBoundsDp(index: Int): Pair<Float, Float> {
    require(index >= 0)
    val top = index * ROW_PITCH_DP
    return top to top + TOUCH_ROW_HEIGHT_DP
  }

  /** Total height of [count] slider rows including inter-row spacing. */
  fun listHeightDp(count: Int): Float =
    if (count <= 0) 0f else count * TOUCH_ROW_HEIGHT_DP + (count - 1) * ROW_SPACING_DP
}
