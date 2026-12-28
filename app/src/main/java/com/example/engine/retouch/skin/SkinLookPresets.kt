package com.example.engine.retouch.skin

import com.example.engine.retouch.state.RetouchFaceState
import com.example.engine.retouch.state.RetouchState

/**
 * The REAL skin presets (Natural / Smooth / Soft / Clear / Bright / Matte / Glow / Porcelain /
 * Beauty / Professional / Radiance / Tone Correction plus the original Fair / Warm / Golden /
 * Rosy / Fresh looks) and the ten adjustments for the selected preset.
 *
 * This is configuration data - there is NO second engine here. Every preset resolves to the
 * SAME [SkinPlan] that the shared per-frame evaluation
 * (`RetouchFrameProcessor.buildPlan`) hands to the ONE skin fragment shader, which is executed
 * by the single `RetouchStage` used by the live preview AND the export. A preset therefore can
 * never be "name-only": the values below land on real GLSL uniforms that measurably change the
 * skin pixels inside the face mask.
 *
 * Two orthogonal groups per preset:
 *  - TEXTURE (frequency separation): [smoothness], [blemish], [toneEven], [poreKeep], [detail].
 *    These scale linearly with the preset intensity (the shader's `keep`/`lf` terms are plain
 *    multipliers, so intensity 0 collapses them to the identity).
 *  - TONE GRADE (skin-confined grade in SKIN_FS): [brightness], [exposure], [contrast],
 *    [saturation], [warmth], [temperature], [tint], [skinTone]. These are ABSOLUTE parameters
 *    applied through the `uLookAmount` blend, so the intensity slider cross-fades the whole
 *    grade (monotonic), and intensity 0 is an exact pass-through.
 *
 * All arithmetic is pure Kotlin (no Android imports) so the whole preset -> uniform mapping is
 * executable in JVM tests.
 */
object SkinLookPresets {

  // ---- adjustment keys (the exact control ids the panel sliders write) ---------------------

  const val ADJ_INTENSITY = "intensity"
  const val ADJ_SMOOTHNESS = "smoothness"
  const val ADJ_BRIGHTNESS = "skin_brightness"
  const val ADJ_EXPOSURE = "exposure"
  const val ADJ_CONTRAST = "contrast"
  const val ADJ_SATURATION = "saturation"
  const val ADJ_WARMTH = "warmth"
  const val ADJ_TEMPERATURE = "temperature"
  const val ADJ_TINT = "tint"
  const val ADJ_SKIN_TONE = "skin_tone"

  /**
   * ONE declaration per adjustment: its key, its panel label and whether it is signed.
   *
   * Everything else about the sliders is DERIVED from this list - the panel order
   * ([ADJUSTMENT_KEYS]), the labels ([ADJUSTMENT_LABELS]), the signed set
   * ([SIGNED_ADJUSTMENTS]) and the clamp range ([rangeOf]). Before this table existed the same
   * ten controls were spelled out four times (key list, label map, signed set, and the clamp
   * branches in `setAdjustment`/`resolve`), so a typo in one of them produced a slider that was
   * signed in the UI but unsigned in the engine (or vice versa) with no test able to tell.
   */
  data class AdjustmentSpec(val key: String, val label: String, val signed: Boolean)

  val ADJUSTMENTS: List<AdjustmentSpec> = listOf(
    AdjustmentSpec(ADJ_INTENSITY, "Intensity", signed = false),
    AdjustmentSpec(ADJ_SMOOTHNESS, "Smoothness", signed = false),
    AdjustmentSpec(ADJ_BRIGHTNESS, "Skin Brightness", signed = false),
    AdjustmentSpec(ADJ_EXPOSURE, "Exposure", signed = true),
    AdjustmentSpec(ADJ_CONTRAST, "Contrast", signed = true),
    AdjustmentSpec(ADJ_SATURATION, "Saturation", signed = true),
    AdjustmentSpec(ADJ_WARMTH, "Warmth", signed = true),
    AdjustmentSpec(ADJ_TEMPERATURE, "Temperature", signed = true),
    AdjustmentSpec(ADJ_TINT, "Tint", signed = true),
    AdjustmentSpec(ADJ_SKIN_TONE, "Skin Tone", signed = true),
  )

  private val byKey: Map<String, AdjustmentSpec> = ADJUSTMENTS.associateBy { it.key }

  /** Panel order of the adjustment sliders (one universal row per key). */
  val ADJUSTMENT_KEYS: List<String> = ADJUSTMENTS.map { it.key }

  /** Display label per adjustment key (panel + diagnostics, one source of truth). */
  val ADJUSTMENT_LABELS: Map<String, String> =
    ADJUSTMENTS.associateTo(LinkedHashMap()) { it.key to it.label }

  /** Signed adjustments (-1..1); the rest are 0..1. Drives slider mapping + tests. */
  val SIGNED_ADJUSTMENTS: Set<String> =
    ADJUSTMENTS.filter { it.signed }.mapTo(LinkedHashSet()) { it.key }

  /** The spec of [key], or null for an unknown control id (never fabricated). */
  fun specOf(key: String): AdjustmentSpec? = byKey[key]

  /** Clamp range of one adjustment: -1..1 signed, 0..1 magnitude. */
  fun rangeOf(key: String): ClosedFloatingPointRange<Float> =
    if (key in SIGNED_ADJUSTMENTS) -1f..1f else 0f..1f

  /** Skin preset id (`RetouchFaceState.skinLook`) used by the tone-only quick looks. */
  data class SkinLook(
    val id: String,
    val label: String,
    /** Default overall strength written when the card is tapped (0..1). */
    val intensity: Float,
    /** Frequency-separation smoothing (0..1). */
    val smoothness: Float,
    /** HF outlier suppression - blemishes (0..1). */
    val blemish: Float,
    /** Low-frequency chroma normalization (0..1). */
    val toneEven: Float,
    /** HF retention floor of the smoothing pass (0..1). */
    val poreKeep: Float,
    /** Detail re-injection after smoothing (0..1). */
    val detail: Float,
    /** Skin brightness lift, highlight protected (0..1). */
    val brightness: Float,
    /** Exposure in stops (-1..1). */
    val exposure: Float,
    /** Contrast around mid-grey (-1..1). */
    val contrast: Float,
    /** Saturation around luma (-1..1). */
    val saturation: Float,
    /** Golden/amber red-blue balance of the preset itself (-1..1). */
    val warmth: Float,
    /** User temperature offset, additive with [warmth] in the shader (-1..1). */
    val temperature: Float,
    /** Green/magenta balance (-1..1, + = magenta). */
    val tint: Float,
    /** Skin tone: -1 pale/cool <-> +1 tan/warm chroma (luma preserved) (-1..1). */
    val skinTone: Float,
  )

  /**
   * Every look has its own texture + tone recipe. Clear prioritizes blemish/tone-evening;
   * Matte reduces high-frequency sheen while preserving pores; Glow / Radiance use distinct
   * midtone lift and warmth; Porcelain is smoother/cooler; Beauty and Professional retain
   * more texture/detail; Tone Correction emphasizes chroma normalization. The original looks
   * remain available for backward compatibility with saved projects.
   */
  val ALL: List<SkinLook> = listOf(
    SkinLook(
      id = "natural", label = "Natural Skin", intensity = 0.65f,
      smoothness = 0.30f, blemish = 0.16f, toneEven = 0.20f, poreKeep = 0.55f, detail = 0.10f,
      brightness = 0.10f, exposure = 0.00f, contrast = 0.02f, saturation = 0.02f,
      warmth = 0.06f, temperature = 0.00f, tint = 0.00f, skinTone = 0.02f,
    ),
    SkinLook(
      id = "smooth", label = "Smooth Skin", intensity = 0.80f,
      smoothness = 0.88f, blemish = 0.34f, toneEven = 0.26f, poreKeep = 0.22f, detail = 0.00f,
      brightness = 0.08f, exposure = 0.00f, contrast = 0.00f, saturation = 0.00f,
      warmth = 0.00f, temperature = 0.00f, tint = 0.00f, skinTone = 0.00f,
    ),
    SkinLook(
      id = "soft", label = "Soft Skin", intensity = 0.75f,
      smoothness = 0.62f, blemish = 0.22f, toneEven = 0.38f, poreKeep = 0.38f, detail = 0.05f,
      brightness = 0.15f, exposure = 0.04f, contrast = -0.06f, saturation = -0.05f,
      warmth = 0.03f, temperature = 0.00f, tint = 0.02f, skinTone = 0.00f,
    ),
    SkinLook(
      id = "fair", label = "Fair Skin", intensity = 0.78f,
      smoothness = 0.52f, blemish = 0.26f, toneEven = 0.42f, poreKeep = 0.32f, detail = 0.03f,
      brightness = 0.32f, exposure = 0.10f, contrast = -0.05f, saturation = -0.08f,
      warmth = -0.05f, temperature = 0.00f, tint = -0.06f, skinTone = -0.55f,
    ),
    SkinLook(
      id = "warm", label = "Warm Skin", intensity = 0.70f,
      smoothness = 0.36f, blemish = 0.15f, toneEven = 0.30f, poreKeep = 0.48f, detail = 0.05f,
      brightness = 0.16f, exposure = 0.02f, contrast = 0.02f, saturation = 0.06f,
      warmth = 0.55f, temperature = 0.00f, tint = 0.00f, skinTone = 0.35f,
    ),
    SkinLook(
      id = "golden", label = "Golden Skin", intensity = 0.72f,
      smoothness = 0.40f, blemish = 0.18f, toneEven = 0.26f, poreKeep = 0.42f, detail = 0.06f,
      brightness = 0.22f, exposure = 0.05f, contrast = 0.07f, saturation = 0.11f,
      warmth = 0.85f, temperature = 0.00f, tint = 0.04f, skinTone = 0.62f,
    ),
    SkinLook(
      id = "rosy", label = "Rosy Skin", intensity = 0.70f,
      smoothness = 0.46f, blemish = 0.20f, toneEven = 0.36f, poreKeep = 0.36f, detail = 0.04f,
      brightness = 0.18f, exposure = 0.02f, contrast = 0.02f, saturation = 0.13f,
      warmth = 0.18f, temperature = 0.00f, tint = 0.30f, skinTone = -0.10f,
    ),
    SkinLook(
      id = "bright", label = "Bright Skin", intensity = 0.75f,
      smoothness = 0.34f, blemish = 0.20f, toneEven = 0.32f, poreKeep = 0.44f, detail = 0.08f,
      brightness = 0.38f, exposure = 0.13f, contrast = 0.06f, saturation = 0.05f,
      warmth = 0.05f, temperature = 0.00f, tint = 0.00f, skinTone = 0.00f,
    ),
    SkinLook(
      id = "fresh", label = "Fresh Skin", intensity = 0.72f,
      smoothness = 0.42f, blemish = 0.30f, toneEven = 0.46f, poreKeep = 0.36f, detail = 0.06f,
      brightness = 0.20f, exposure = 0.05f, contrast = 0.03f, saturation = 0.04f,
      warmth = -0.10f, temperature = 0.00f, tint = -0.04f, skinTone = -0.10f,
    ),
    // Additional requested looks are recipes on the same real frequency-separation + skin-tone
    // shader path. Each combines texture preservation/correction with an individually tuned
    // grade; none is a card-only alias for a generic brightness or blur operation.
    SkinLook(
      id = "clear", label = "Clear Skin", intensity = 0.72f,
      smoothness = 0.22f, blemish = 0.68f, toneEven = 0.58f, poreKeep = 0.62f, detail = 0.10f,
      brightness = 0.06f, exposure = 0.00f, contrast = 0.02f, saturation = -0.04f,
      warmth = 0.00f, temperature = 0.00f, tint = -0.02f, skinTone = 0.00f,
    ),
    SkinLook(
      id = "matte", label = "Matte Skin", intensity = 0.70f,
      smoothness = 0.36f, blemish = 0.18f, toneEven = 0.26f, poreKeep = 0.68f, detail = 0.12f,
      brightness = 0.01f, exposure = -0.03f, contrast = -0.13f, saturation = -0.05f,
      warmth = -0.02f, temperature = 0.00f, tint = 0.00f, skinTone = -0.02f,
    ),
    SkinLook(
      id = "glow", label = "Glow Skin", intensity = 0.68f,
      smoothness = 0.28f, blemish = 0.16f, toneEven = 0.22f, poreKeep = 0.58f, detail = 0.08f,
      brightness = 0.30f, exposure = 0.06f, contrast = -0.04f, saturation = 0.08f,
      warmth = 0.10f, temperature = 0.00f, tint = 0.02f, skinTone = 0.05f,
    ),
    SkinLook(
      id = "porcelain", label = "Porcelain Skin", intensity = 0.68f,
      smoothness = 0.72f, blemish = 0.32f, toneEven = 0.44f, poreKeep = 0.42f, detail = 0.10f,
      brightness = 0.30f, exposure = 0.04f, contrast = -0.08f, saturation = -0.12f,
      warmth = -0.08f, temperature = 0.02f, tint = -0.03f, skinTone = -0.48f,
    ),
    SkinLook(
      id = "beauty", label = "Beauty Skin", intensity = 0.70f,
      smoothness = 0.48f, blemish = 0.28f, toneEven = 0.40f, poreKeep = 0.48f, detail = 0.10f,
      brightness = 0.18f, exposure = 0.02f, contrast = 0.01f, saturation = 0.04f,
      warmth = 0.04f, temperature = 0.00f, tint = 0.01f, skinTone = 0.08f,
    ),
    SkinLook(
      id = "professional", label = "Professional Skin", intensity = 0.66f,
      smoothness = 0.26f, blemish = 0.34f, toneEven = 0.46f, poreKeep = 0.78f, detail = 0.18f,
      brightness = 0.08f, exposure = 0.00f, contrast = 0.06f, saturation = -0.03f,
      warmth = 0.01f, temperature = 0.00f, tint = 0.00f, skinTone = 0.02f,
    ),
    SkinLook(
      id = "radiance", label = "Radiance", intensity = 0.70f,
      smoothness = 0.20f, blemish = 0.18f, toneEven = 0.32f, poreKeep = 0.56f, detail = 0.16f,
      brightness = 0.36f, exposure = 0.08f, contrast = 0.04f, saturation = 0.10f,
      warmth = 0.12f, temperature = 0.00f, tint = 0.03f, skinTone = 0.12f,
    ),
    SkinLook(
      id = "tone_correction", label = "Skin Tone Correction", intensity = 0.74f,
      smoothness = 0.14f, blemish = 0.20f, toneEven = 0.72f, poreKeep = 0.72f, detail = 0.12f,
      brightness = 0.04f, exposure = 0.00f, contrast = 0.01f, saturation = -0.02f,
      warmth = 0.03f, temperature = 0.00f, tint = 0.00f, skinTone = 0.18f,
    ),
  )

  private val byId: Map<String, SkinLook> = ALL.associateBy { it.id }

  fun byId(id: String?): SkinLook? = if (id == null) null else byId[id]

  /** Preset ids in panel order. */
  val IDS: List<String> = ALL.map { it.id }

  /**
   * Effective parameter set for [look] after the user's [adjust] overrides.
   *
   * Contract (locked by tests):
   *  - an absent key uses the preset's configured value, so a reloaded project shows the same
   *    slider positions it was saved with;
   *  - an explicit key REPLACES the preset's value (the control the user touches is the one in
   *    charge - no hidden preset value sneaking back in);
   *  - [ADJ_INTENSITY] is clamped to 0..1, signed keys to -1..1, magnitude keys to 0..1;
   *  - texture terms are multiplied by the intensity (they are plain shader multipliers);
   *  - tone terms stay ABSOLUTE and are cross-faded by `uLookAmount` in the shader, which makes
   *    the intensity response monotonic and intensity 0 an exact pass-through.
   */
  data class Resolved(
    val intensity: Float,
    val smoothness: Float,
    val blemish: Float,
    val toneEven: Float,
    val poreKeep: Float,
    val detail: Float,
    val brightness: Float,
    val exposure: Float,
    val contrast: Float,
    val saturation: Float,
    val warmth: Float,
    val temperature: Float,
    val tint: Float,
    val skinTone: Float,
  )

  fun resolve(look: SkinLook, adjust: Map<String, Float>): Resolved {
    fun magnitude(key: String, base: Float): Float =
      (adjust[key] ?: base).coerceIn(rangeOf(key))
    fun signed(key: String, base: Float): Float =
      (adjust[key] ?: base).coerceIn(rangeOf(key))

    val intensity = magnitude(ADJ_INTENSITY, look.intensity)
    val smooth = magnitude(ADJ_SMOOTHNESS, look.smoothness) * intensity
    return Resolved(
      intensity = intensity,
      smoothness = smooth,
      blemish = look.blemish * intensity,
      toneEven = look.toneEven * intensity,
      poreKeep = look.poreKeep,
      detail = look.detail * intensity,
      brightness = magnitude(ADJ_BRIGHTNESS, look.brightness),
      exposure = signed(ADJ_EXPOSURE, look.exposure),
      contrast = signed(ADJ_CONTRAST, look.contrast),
      saturation = signed(ADJ_SATURATION, look.saturation),
      warmth = signed(ADJ_WARMTH, look.warmth),
      temperature = signed(ADJ_TEMPERATURE, look.temperature),
      tint = signed(ADJ_TINT, look.tint),
      skinTone = signed(ADJ_SKIN_TONE, look.skinTone),
    )
  }

  /** Resolved values of the face's ACTIVE look, or null when no preset is applied. */
  fun resolvedFor(face: RetouchFaceState): Resolved? {
    val preset = byId(face.skinLook) ?: return null
    return resolve(preset, face.skinAdjust)
  }

  /** Resolved values of the face's active look, or null. Convenience for the UI layer. */
  fun resolvedFor(state: RetouchState, faceKey: String): Resolved? =
    resolvedFor(state.faceState(faceKey))

  /**
   * True when [id] is the face's active skin look AND its intensity is non-zero - the "applied"
   * badge contract of the preset row (exactly one card checks at a time).
   */
  fun isActive(face: RetouchFaceState, id: String): Boolean {
    if (face.skinLook != id) return false
    val preset = byId(id) ?: return false
    return resolve(preset, face.skinAdjust).intensity > 0f
  }

  fun isActive(state: RetouchState, faceKey: String, id: String): Boolean =
    isActive(state.faceState(faceKey), id)

  /**
   * Applies preset [id] to [face]: replaces any other skin look (single active preset), stores
   * its default intensity, and DROPS overrides that belonged to the previous preset so the new
   * card starts from its own configured recipe. Unknown ids are ignored (never fabricated).
   */
  fun applyPreset(face: RetouchFaceState, id: String): RetouchFaceState {
    val preset = byId(id) ?: return face
    // Skin exclusivity (2026-12-28, 20-agent audit): the look row also REPLACES gallery SKIN
    // tool values - the two namespaces used to ADD together in SkinRetouchEngine.buildForFace
    // (manual + look clamped at 1.0), so tapping a look on top of a gallery preset pushed
    // uSmooth to the full texture-wipe ceiling ("solid painted surface"). Painted brush
    // strokes survive (orthogonal work, same rule RetouchPresets.replaceSkinLook applies).
    val keepBrush = face.skin.filterKeys { key ->
      com.example.engine.retouch.core.RetouchCatalog.toolOf(key)?.needsBrush == true
    }
    return face.copy(skin = keepBrush, skinLook = preset.id, skinAdjust = emptyMap())
  }

  /** Clears the active skin look and its overrides (one commit in the caller). */
  fun clearPreset(face: RetouchFaceState): RetouchFaceState =
    if (face.skinLook == null) face else face.copy(skinLook = null, skinAdjust = emptyMap())

  /**
   * Writes ONE adjustment of the currently selected preset. Returns the face unchanged when no
   * preset is active or the key is not an adjustment (a slider can never write state that
   * renders nothing). Values are stored clamped - ALWAYS, including a value that happens to
   * equal the preset default, so dragging Intensity to 0 stays at 0 (a dropped override would
   * snap back to the recipe on the next recomposition). [applyPreset] is what clears overrides.
   */
  fun setAdjustment(face: RetouchFaceState, key: String, value: Float): RetouchFaceState {
    val preset = byId(face.skinLook) ?: return face
    if (key !in ADJUSTMENT_KEYS) return face
    val clamped = value.coerceIn(rangeOf(key))
    val next = LinkedHashMap(face.skinAdjust)
    next[key] = clamped
    return face.copy(skinAdjust = next)
  }

  /** Effective value of [key] for the face's active look (panel slider position). */
  fun adjustmentValue(face: RetouchFaceState, key: String): Float {
    val preset = byId(face.skinLook) ?: return 0f
    val r = resolve(preset, face.skinAdjust)
    return when (key) {
      ADJ_INTENSITY -> r.intensity
      // The slider writes a magnitude, not an intensity-scaled value: show what it wrote (or the
      // recipe default) instead of dividing by the intensity, which showed 0 at Intensity 0.
      ADJ_SMOOTHNESS -> face.skinAdjust[ADJ_SMOOTHNESS] ?: preset.smoothness
      ADJ_BRIGHTNESS -> r.brightness
      ADJ_EXPOSURE -> r.exposure
      ADJ_CONTRAST -> r.contrast
      ADJ_SATURATION -> r.saturation
      ADJ_WARMTH -> r.warmth
      ADJ_TEMPERATURE -> r.temperature
      ADJ_TINT -> r.tint
      ADJ_SKIN_TONE -> r.skinTone
      else -> 0f
    }
  }
}
