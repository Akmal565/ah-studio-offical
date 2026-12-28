package com.example.engine.retouch.render

import com.example.engine.retouch.video.SkinPlan

/**
 * THE skin preset -> shader uniform mapping, as pure Kotlin.
 *
 * Extracted from RetouchStage's skin bind block so the wiring of every Skin Retouch preset is
 * unit-lockable without a GL context (RetouchSkinIntegrationTest): for each catalog tool the test
 * proves plan field == slider value, the mapped uniform exists in SKIN_FS, and the float pair
 * this binder produces carries the master-scaled value. RetouchStage executes exactly these pairs
 * on the ONE shared pass that serves BOTH the live preview and the export, so the tested mapping
 * IS the rendered mapping.
 *
 * Kept in lockstep with [RetouchShaders.SKIN_FS]:
 *  - the 14 plan uniforms below (one per skin tool),
 *  - plus uMaster (constant 1f - the master strength is already folded into every scaled value),
 *  - uUseBrush / uFeather stay stage-side (they depend on the brush texture and the global
 *    feather, not on the plan).
 */
object SkinUniforms {

  /**
   * Float uniforms of the skin pass computed from the plan (texture/affine uniforms excluded).
   *
   * Natural-skin clamps (2026-12-28, 20-agent audit): master strength runs 0..2 and used to
   * post-multiply the texture terms unclamped - uSmooth*2 annihilated the fine texture band
   * (the "solid painted surface" bug), uPores*master > 1 turned the fine keep factor into an
   * HF amplifier (>1 = halos), and uBlemish/uWrinkle/uDetail > 1 drove `mid *= 1-x` negative.
   * Every strength-like uniform is therefore clamped to its shader-safe range after the master
   * multiply; the shader additionally carries an unconditional fine-band floor of 0.18.
   */
  fun floats(skin: SkinPlan, master: Float): List<Pair<String, Float>> = listOf(
    "uSmooth" to (skin.smooth * master).coerceIn(0f, 0.92f),
    "uBlemish" to (skin.blemish * master).coerceIn(0f, 1f),
    "uAcne" to (skin.acne * master).coerceIn(0f, 1f),
    "uPores" to (skin.poreKeep * master).coerceIn(0f, 1f),
    "uWrinkle" to (skin.wrinkle * master).coerceIn(0f, 1f),
    "uRestore" to (skin.textureRestore * master).coerceIn(0f, 1f),
    "uToneEven" to skin.toneEven * master,
    "uDarkCircle" to (skin.darkCircle * master).coerceIn(0f, 1f),
    // Adaptive modulates HOW smoothing is shaped (texture-variance gate inside uSmooth's term);
    // it is a shaping parameter, not an effect strength, so it intentionally does not scale
    // with master: with master = 0 the smoothing term it shapes is 0 anyway.
    "uAdaptive" to skin.adaptive,
    "uDetail" to (skin.detail * master).coerceIn(0f, 1f),
    "uLowFreq" to skin.lowFreq * master,
    "uHighFreq" to skin.highFreq * master,
    "uLocalized" to skin.localized * master,
    "uNatural" to skin.natural * master,
    // ---- SKIN LOOK PRESETS. uLookAmount is the effect strength and must obey the global
    // master control just like texture tools. The tone terms are absolute parameters inside
    // the grade (not effect strengths), so only the blend amount is master-scaled.
    "uLookAmount" to skin.lookAmount * master,
    "uLookBrightness" to skin.toneBrightness,
    "uLookExposure" to skin.toneExposure,
    "uLookContrast" to skin.toneContrast,
    "uLookSaturation" to skin.toneSaturation,
    "uLookWarmth" to skin.toneWarmth,
    "uLookTemperature" to skin.toneTemperature,
    "uLookTint" to skin.toneTint,
    "uLookSkinTone" to skin.toneSkinTone,
    "uMaster" to 1f,
  )

  /** Uniform names the stage sets from the plan (superset check target for the shader test). */
  val NAMES: Set<String> = floats(SkinPlan(
    smooth = 0f, blemish = 0f, acne = 0f, poreKeep = 0f, wrinkle = 0f, textureRestore = 0f,
    toneEven = 0f, darkCircle = 0f, adaptive = 0f, detail = 0f, lowFreq = 0f, highFreq = 0f,
    natural = 0f, brushMaskIndex = -1, localized = 0f,
  ), 1f).map { it.first }.toSet()
}
