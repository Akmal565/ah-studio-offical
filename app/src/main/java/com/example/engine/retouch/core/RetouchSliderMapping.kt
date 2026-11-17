package com.example.engine.retouch.core

/**
 * THE single mapping between an engine intensity and the 0..100 slider the panel draws.
 *
 * The panel used to carry these four conversions as private functions in `RetouchPanel.kt`
 * (`engineToSlider`, `sliderDisplay`, `applySliderValue`, `isToolEdited`), i.e. the readout,
 * the thumb position and the value written back were four separate copies of the same rule:
 *  - unsigned tools: slider 0..100 == engine 0..1;
 *  - signed tools (`signed` or a negative `min`): slider 50 is neutral, readout -100..+100;
 *  - Master Strength: engine 0..2 with 1.0 (100%) neutral, so slider 50 is neutral there too.
 *
 * Pure Kotlin (no Android imports) so the whole control law is executable in JVM tests:
 * `RetouchSliderMappingTest` locks the readout, the neutral position, the clamping and the
 * slider -> engine -> slider round trip for every shipped tool.
 */
object RetouchSliderMapping {

  const val SLIDER_MIN = 0f
  const val SLIDER_MAX = 100f

  /** Master Strength is the only engine value whose range is 0..2 (see RetouchCatalog). */
  const val MASTER_ID = "master"
  const val MASTER_NEUTRAL = 1f
  const val MASTER_ENGINE_MAX = 2f

  /** Below this the engine value is treated as "at its default" (UI only, never the renderer). */
  private const val EDIT_EPSILON = 0.001f

  fun isMaster(spec: RetouchToolSpec): Boolean =
    spec.category == RetouchCategory.ADVANCED && spec.id == MASTER_ID

  /** Signed tools have a neutral centre (50) instead of a zero start. */
  fun isSigned(spec: RetouchToolSpec): Boolean =
    !isMaster(spec) && (spec.signed || spec.min < 0f)

  /** Engine value -> slider position (0..100). */
  fun engineToSlider(spec: RetouchToolSpec, engine: Float): Float = when {
    isMaster(spec) -> (engine * 50f).coerceIn(SLIDER_MIN, SLIDER_MAX)
    isSigned(spec) -> (engine * 50f + 50f).coerceIn(SLIDER_MIN, SLIDER_MAX)
    else -> (engine * 100f).coerceIn(SLIDER_MIN, SLIDER_MAX)
  }

  /** Slider position (0..100) -> engine value, clamped to the tool's real range. */
  fun sliderToEngine(spec: RetouchToolSpec, slider: Float): Float {
    val s = slider.coerceIn(SLIDER_MIN, SLIDER_MAX)
    return when {
      // Master Strength is neutral at 50 (100%) and goes up to 200%.
      isMaster(spec) -> (s / 50f).coerceIn(0f, MASTER_ENGINE_MAX)
      isSigned(spec) -> ((s - 50f) / 50f).coerceIn(-1f, 1f)
      else -> (s / 100f).coerceIn(0f, 1f)
    }
  }

  /** Numeric readout next to the slider: signed tools show -100..+100, others percent-free too. */
  fun display(spec: RetouchToolSpec, engine: Float): String = "${(engine * 100).toInt()}"

  /** True when the tool is away from its default (drives the "Reset this tool" enable state). */
  fun isEdited(spec: RetouchToolSpec, engine: Float): Boolean =
    kotlin.math.abs(engine - neutral(spec)) > EDIT_EPSILON

  /** Neutral engine value of a tool (Master Strength's neutral is 1.0, not its 0 default). */
  fun neutral(spec: RetouchToolSpec): Float =
    if (isMaster(spec)) MASTER_NEUTRAL else spec.defaultValue
}
