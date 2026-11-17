package com.example.engine.retouch.skin

import com.example.engine.retouch.state.RetouchFaceState
import com.example.engine.retouch.video.SkinPlan

/**
 * Skin Retouch engine (frequency separation + skin-look tone grade).
 *
 * The tools map onto the two-layer model used by professional retouching:
 *  - LOW frequency (color/tone): tone evenness, dark-circle lift, localized correction and the
 *    skin-look tone grade (brightness / exposure / contrast / saturation / warmth / temperature
 *    / tint / skin tone).
 *  - HIGH frequency (texture): smoothing, blemish/acne/wrinkle suppression, pore preservation,
 *    texture restore, detail recovery.
 *
 * The actual pixel work runs in the skin fragment shader (separable blur approximations +
 * outlier-aware high-frequency transfer) gated by the AI skin mask baked from the 468-point
 * mesh, so eyes/brows/lashes/lips/nostrils/facial hair are never blurred and the smoothing is
 * texture-adaptive instead of a blanket blur.
 *
 * TWO entry points, ONE evaluation:
 *  - [build] keeps the historical per-tool contract (a map of tool intensities) and is what the
 *    per-tool sliders have always written;
 *  - [buildForFace] adds the skin-look presets and their ten adjustments on top of the same
 *    fields, so a preset is never a separate rendering path.
 * Both produce a [SkinPlan] consumed by the single shared skin pass.
 */
object SkinRetouchEngine {

  fun build(params: Map<String, Float>, brushMaskIndex: Int): SkinPlan? {
    fun v(id: String): Float = params[id] ?: 0f
    val anyActive = params.values.any { it != 0f }
    if (!anyActive) return null
    val plan = SkinPlan(
      smooth = v("smooth"),
      blemish = v("blemish"),
      acne = v("acne"),
      poreKeep = v("pores"),
      wrinkle = v("wrinkle"),
      textureRestore = v("texture_restore"),
      toneEven = v("tone_even"),
      darkCircle = v("dark_circle"),
      adaptive = v("adaptive"),
      detail = v("detail"),
      lowFreq = v("low_freq"),
      highFreq = v("high_freq"),
      natural = v("natural"),
      brushMaskIndex = brushMaskIndex,
      localized = v("localized"),
    )
    return plan
  }

  /**
   * FULL evaluation for one face: the per-tool slider values PLUS the active skin-look preset
   * and its adjustments.
   *
   * Composition rules (locked by JVM tests):
   *  - texture terms ADD the look's contribution to the manual tool values (a user can layer a
   *    preset under a manual Blemish/Wrinkle pass); the shader clamps them;
   *  - the look's intensity scales its texture contribution and cross-fades its tone grade;
   *  - with no preset, this returns EXACTLY [build]'s plan (no behaviour change for existing
   *    projects);
   *  - a preset at intensity 0 with no manual tools and no brush strokes returns **null** - the
   *    stage then skips the pass entirely, so "Intensity 0 = original pixels" is structural,
   *    not a near-miss;
   *  - a brush-only Localized preset without strokes keeps its historical honest no-op.
   */
  fun buildForFace(face: RetouchFaceState, brushMaskIndex: Int): SkinPlan? {
    val look = SkinLookPresets.resolvedFor(face)
    if (look == null) return build(face.skin, brushMaskIndex)

    fun v(id: String): Float = face.skin[id] ?: 0f
    val manual = face.skin.values.any { it != 0f }
    if (!manual && brushMaskIndex < 0 && look.intensity <= 0f) return null

    val plan = SkinPlan(
      // Texture: manual tool value + the preset's contribution (presets are mutually exclusive,
      // so only one look ever contributes).
      smooth = clamp01(v("smooth") + look.smoothness),
      blemish = clamp01(v("blemish") + look.blemish),
      acne = clamp01(v("acne")),
      poreKeep = clamp01(maxOf(v("pores"), look.poreKeep * look.intensity)),
      wrinkle = clamp01(v("wrinkle")),
      textureRestore = clamp01(v("texture_restore")),
      toneEven = clamp01(v("tone_even") + look.toneEven),
      darkCircle = clamp01(v("dark_circle")),
      adaptive = clamp01(v("adaptive")),
      detail = clamp01(v("detail") + look.detail),
      lowFreq = clamp01(v("low_freq")),
      highFreq = clamp01(v("high_freq")),
      natural = clamp01(v("natural")),
      brushMaskIndex = brushMaskIndex,
      localized = clamp01(v("localized")),
      // Tone grade (skin-confined in SKIN_FS): absolute values, cross-faded by lookAmount.
      lookAmount = clamp01(look.intensity),
      toneBrightness = look.brightness,
      toneExposure = look.exposure,
      toneContrast = look.contrast,
      toneSaturation = look.saturation,
      toneWarmth = look.warmth,
      toneTemperature = look.temperature,
      toneTint = look.tint,
      toneSkinTone = look.skinTone,
    )
    if (plan.isEmptyLookOnly) return null
    return plan
  }

  /** Combined per-tool validity check used by the UI status line. */
  fun describe(plan: SkinPlan): List<String> {
    val out = ArrayList<String>()
    if (plan.smooth > 0f) out.add("smooth ${(plan.smooth * 100).toInt()}%")
    if (plan.blemish > 0f) out.add("blemishes")
    if (plan.acne > 0f) out.add("acne")
    if (plan.toneEven > 0f) out.add("tone")
    if (plan.darkCircle > 0f) out.add("under-eye")
    if (plan.lookAmount > 0f) out.add("skin look ${(plan.lookAmount * 100).toInt()}%")
    return out
  }

  private fun clamp01(v: Float): Float = v.coerceIn(0f, 1f)
}
