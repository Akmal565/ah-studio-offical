package com.example.engine.retouch.skin

import com.example.engine.retouch.state.RetouchFaceState

/**
 * Presentation model of the Skin Presets row + its adjustment sliders.
 *
 * WHY THIS EXISTS: the panel composable used to compute, inline and by hand, four things that
 * are really one decision each, and two of them were subtly WRONG or duplicated:
 *  1. the signed/unsigned slider split (`value * 50f + 50f` vs `value * 100f`) and the readout
 *     format were re-derived from the key string inside the composable - and the same knowledge
 *     was additionally stored in [SkinLookPresets.SIGNED_ADJUSTMENTS] plus a second copy of the
 *     ranges in the engine (`resolve`) and in the shader clamps;
 *  2. the preset card swatch was a hand-rolled colour formula in the UI file, so the gallery
 *     legend could silently disagree with the recipe the engine renders;
 *  3. "which card is applied" and "what does the slider show" were asked of the engine model from
 *     three call sites with different argument shapes ([SkinLookPresets.isActive] overloads).
 *
 * This object is the ONE place that answers those questions, in pure Kotlin, so the panel is a
 * dumb renderer of [presetCards] / [sliderRows] and the whole control law is executable in JVM
 * tests (`SkinLookPanelModelTest`) without Compose or a device.
 *
 * Nothing here is a second engine: every value is read through [SkinLookPresets], and every
 * write still goes through [SkinLookPresets.applyPreset] / [SkinLookPresets.setAdjustment].
 */
object SkinLookPanel {

  /**
   * Slider travel the panel draws (0..100). DERIVED from [RetouchSliderMapping] - the catalog
   * sliders and these adjustment sliders must never disagree about where the thumb can travel.
   */
  const val SLIDER_MAX = com.example.engine.retouch.core.RetouchSliderMapping.SLIDER_MAX

  /**
   * Neutral position of a signed adjustment (50). Signed catalog tools are neutral at the same
   * place (`slider = engine * 50 + 50`), so both rows put "no change" under the same pixel.
   */
  const val NEUTRAL_SLIDER = SLIDER_MAX / 2f

  /**
   * One row of the adjustment list. [signed] is the only per-key property the UI needs; the
   * slider position and the readout are derived from it here, not in the composable.
   */
  data class SliderRow(
    val key: String,
    val label: String,
    val signed: Boolean,
    /** Effective engine value in the key's own domain (-1..1 signed, 0..1 magnitude). */
    val value: Float,
  ) {
    /** Slider position 0..100 for [value]. */
    val slider: Float
      get() = if (signed) (value * (SLIDER_MAX / 2f) + NEUTRAL_SLIDER).coerceIn(0f, SLIDER_MAX)
      else (value * SLIDER_MAX).coerceIn(0f, SLIDER_MAX)

    /** Readout text: signed keys show -100..+100, magnitude keys show a percentage. */
    val readout: String
      get() = if (signed) "${(value * 100f).toInt()}" else "${(value * 100f).toInt()}%"
  }

  /** One card of the preset row. */
  data class PresetCard(
    val id: String,
    val label: String,
    /** True only for the face's active look at non-zero intensity (exactly one card ever). */
    val applied: Boolean,
    /** True for the card that is merely SELECTED (may differ from applied at intensity 0). */
    val selected: Boolean,
    /** Opaque tone swatch (0xRRGGBB) of the recipe, so the legend cannot drift from the render. */
    val swatchRgb: Int,
  )

  /** Slider position -> engine value for an adjustment key (the inverse of [SliderRow.slider]). */
  fun sliderToValue(key: String, slider: Float): Float {
    val s = slider.coerceIn(0f, SLIDER_MAX)
    return if (key in SkinLookPresets.SIGNED_ADJUSTMENTS) ((s - NEUTRAL_SLIDER) / (SLIDER_MAX / 2f)).coerceIn(-1f, 1f)
    else (s / SLIDER_MAX).coerceIn(0f, 1f)
  }

  /** One [SliderRow] per adjustment key, in panel order, read from the face's active preset. */
  fun sliderRows(face: RetouchFaceState): List<SliderRow> =
    SkinLookPresets.ADJUSTMENT_KEYS.map { key ->
      SliderRow(
        key = key,
        label = SkinLookPresets.ADJUSTMENT_LABELS[key] ?: key,
        signed = key in SkinLookPresets.SIGNED_ADJUSTMENTS,
        value = SkinLookPresets.adjustmentValue(face, key),
      )
    }

  /** One [PresetCard] per shipped preset, in panel order. */
  fun presetCards(face: RetouchFaceState): List<PresetCard> =
    SkinLookPresets.ALL.map { preset ->
      PresetCard(
        id = preset.id,
        label = preset.label,
        // The badge decision lives in RetouchBadges (one source for every gallery row), so the
        // look row and the catalog gallery cannot disagree about what "applied" means.
        applied = com.example.engine.retouch.core.RetouchBadges.skinLookCardApplied(face, preset.id),
        selected = face.skinLook == preset.id,
        swatchRgb = swatchRgb(preset),
      )
    }

  /** True when the panel should show the adjustment block at all. */
  fun hasActivePreset(face: RetouchFaceState): Boolean = SkinLookPresets.byId(face.skinLook) != null

  /**
   * Tone swatch of a preset: a skin base colour pushed by the preset's OWN terms - brightness
   * lift, red/blue warmth, green/magenta tint and tan/pale skin tone (the grade), plus a small
   * chroma/contrast/softness contribution from the TEXTURE terms. Pure math on the recipe - the
   * renderer never reads this, it is the gallery legend only.
   *
   * The texture terms are included on purpose: presets that share a grade but differ in
   * frequency-separation (e.g. Smooth and Professional both lift brightness by 0.08) would
   * otherwise draw the SAME dot, i.e. one card would look like a placeholder of the other.
   */
  fun swatchRgb(preset: SkinLookPresets.SkinLook): Int {
    val warm = preset.warmth
    val tint = preset.tint
    val tone = preset.skinTone * SWATCH_TONE_GAIN
    val r0 = SWATCH_BASE_R + warm * 0.10f + tone * 0.06f
    val g0 = SWATCH_BASE_G + warm * 0.03f - tint * 0.06f + tone * 0.02f
    val b0 = SWATCH_BASE_B - warm * 0.09f + tint * 0.06f - tone * 0.05f
    // Texture terms: chroma widening from saturation, mid-grey contrast, and a soft veil from
    // smoothing (with detail re-injection pulling the veil back).
    val chroma = 1f + preset.saturation * SWATCH_CHROMA_GAIN
    val mid = (r0 + g0 + b0) / 3f
    val contrast = 1f + preset.contrast * SWATCH_CONTRAST_GAIN
    val veil = (preset.smoothness - preset.detail) * SWATCH_VEIL_GAIN
    val lift = preset.brightness * SWATCH_LIFT_GAIN + veil
    fun shade(v: Float): Float = ((mid + (v - mid) * chroma - mid) * contrast + mid) + lift
    return (channel(shade(r0)) shl 16) or (channel(shade(g0)) shl 8) or channel(shade(b0))
  }

  private fun channel(v: Float): Int = (v.coerceIn(0f, 1f) * 255f).toInt()

  // Base skin the swatch is built from, and the two gains that scale the recipe terms.
  private const val SWATCH_BASE_R = 0.78f
  private const val SWATCH_BASE_G = 0.61f
  private const val SWATCH_BASE_B = 0.50f
  private const val SWATCH_LIFT_GAIN = 0.40f
  private const val SWATCH_TONE_GAIN = 0.10f
  private const val SWATCH_CHROMA_GAIN = 0.22f
  private const val SWATCH_CONTRAST_GAIN = 0.35f
  private const val SWATCH_VEIL_GAIN = 0.05f
}
