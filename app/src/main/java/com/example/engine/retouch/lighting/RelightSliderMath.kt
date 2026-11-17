package com.example.engine.retouch.lighting

/**
 * Pure 0..100 slider <-> engine value conversions for the Relighting workspace's two-column
 * control grid. The sliders DISPLAY 0..100 for every parameter (professional UI contract);
 * this object is the single mapping point into the real RelightSource/face-lighting ranges the
 * GPU renders ([RelightLights] clamps + [com.example.engine.retouch.state.RelightSource] docs).
 *
 * Every function is total: out-of-range input clamps instead of throwing, so a stale project
 * file or an overshooting gesture can never push an illegal value into the render state.
 * Pure Kotlin, JVM unit-tested in RelightSliderMathTest.
 */
object RelightSliderMath {

  // Engine ranges (single source of truth: RelightLights constants + RelightSource docs).
  const val RADIUS_MIN = 0.03f
  const val RADIUS_MAX = 0.95f
  const val SPREAD_MIN = 0.05f
  const val SPREAD_MAX = 3.0f
  const val FEATHER_MIN = 0.02f
  const val INTENSITY_MAX = 1.5f
  const val ROTATION_MIN = -180f
  const val ROTATION_MAX = 180f
  const val TEMPERATURE_MIN = -1f
  const val TEMPERATURE_MAX = 1f
  /** Manual position usable range in vUv units: -0.5..1.5 allows the light beyond the frame. */
  const val POSITION_MIN = -0.5f
  const val POSITION_MAX = 1.5f
  /** Face-mode offset range in face-width units. */
  const val OFFSET_MIN = -4f
  const val OFFSET_MAX = 4f
  /** Face-level light height ("Light Range" slider): elevation 0..90 degrees. */
  const val ELEVATION_MAX = 90f

  private fun toSlider(v: Float, min: Float, max: Float): Float =
    (((v - min) / (max - min)) * 100f).coerceIn(0f, 100f)

  private fun fromSlider(s: Float, min: Float, max: Float): Float =
    (min + (s.coerceIn(0f, 100f) / 100f) * (max - min)).coerceIn(min, max)

  // Radius: fraction of the frame's smaller dimension.
  fun radiusToSlider(v: Float) = toSlider(v, RADIUS_MIN, RADIUS_MAX)
  fun radiusFromSlider(s: Float) = fromSlider(s, RADIUS_MIN, RADIUS_MAX)

  // Axis spreads: multipliers on radius.
  fun spreadToSlider(v: Float) = toSlider(v, SPREAD_MIN, SPREAD_MAX)
  fun spreadFromSlider(s: Float) = fromSlider(s, SPREAD_MIN, SPREAD_MAX)

  // Feather: outer boundary softness.
  fun featherToSlider(v: Float) = toSlider(v, FEATHER_MIN, 1f)
  fun featherFromSlider(s: Float) = fromSlider(s, FEATHER_MIN, 1f)

  // Falloff: interior decay shaping 0..1.
  fun falloffToSlider(v: Float) = toSlider(v, 0f, 1f)
  fun falloffFromSlider(s: Float) = fromSlider(s, 0f, 1f)

  // Intensity: strength 0..1.5.
  fun intensityToSlider(v: Float) = toSlider(v, 0f, INTENSITY_MAX)
  fun intensityFromSlider(s: Float) = fromSlider(s, 0f, INTENSITY_MAX)

  // Rotation: degrees -180..180.
  fun rotationToSlider(v: Float) = toSlider(v, ROTATION_MIN, ROTATION_MAX)
  fun rotationFromSlider(s: Float) = fromSlider(s, ROTATION_MIN, ROTATION_MAX)

  // Temperature: warm/cool tint -1..1.
  fun temperatureToSlider(v: Float) = toSlider(v, TEMPERATURE_MIN, TEMPERATURE_MAX)
  fun temperatureFromSlider(s: Float) = fromSlider(s, TEMPERATURE_MIN, TEMPERATURE_MAX)

  // Position: manual absolute coordinates OR face-mode offsets — selected by the light's mode.
  fun positionToSlider(mode: String, v: Float): Float =
    if (mode == com.example.engine.retouch.state.RelightSource.MODE_MANUAL) {
      toSlider(v, POSITION_MIN, POSITION_MAX)
    } else {
      toSlider(v, OFFSET_MIN, OFFSET_MAX)
    }

  fun positionFromSlider(mode: String, s: Float): Float =
    if (mode == com.example.engine.retouch.state.RelightSource.MODE_MANUAL) {
      fromSlider(s, POSITION_MIN, POSITION_MAX)
    } else {
      fromSlider(s, OFFSET_MIN, OFFSET_MAX)
    }

  // Face-level look controls of the shared light pass ("Light Softness" / "Light Range").
  fun softnessToSlider(v: Float) = toSlider(v, 0f, 1f)
  fun softnessFromSlider(s: Float) = fromSlider(s, 0f, 1f)
  fun rangeToSlider(v: Float) = toSlider(v, 0f, ELEVATION_MAX)
  fun rangeFromSlider(s: Float) = fromSlider(s, 0f, ELEVATION_MAX)
}
