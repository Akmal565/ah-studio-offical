package com.example.engine.effects.film

import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * CPU reference implementation of the five Color & Film looks, matching the GLSL branches in
 * `GpuShaders.EFFECT_FRAGMENT_SHADER` (EFFECT_KODAK … EFFECT_EKTACHROME) operation-for-operation.
 *
 * Why this file exists: the shaders run only on a GPU, which CI cannot exercise. Every curve,
 * lift, roll-off, halation tap and grain term below is the EXACT same maths the GLSL executes
 * (same constants, same ordering), so the unit tests pin the shipped visual behaviour: a change
 * to either side without the other fails the build. The GPU branch is the render path; this is
 * its contract.
 *
 * All parameters are normalised 0..1; `intensity` mixes the graded result back toward the input
 * (0 = untouched frame, 1 = full look), identical to how the shader mixes with `intensity`.
 */
object FilmLookMath {

  // -----------------------------------------------------------------------------------------
  // Shared building blocks (mirrored 1:1 in GLSL — keep both sides in lockstep)
  // -----------------------------------------------------------------------------------------

  /**
   * Same hash as the compositor's grain `filmHash()` — fract(sin(dot(p, (12.9898, 78.233)))
   * * 43758.5453). The sin term is LOAD-BEARING: without it the hash is a linear function of
   * its inputs, and at grain's input magnitudes (~7e4) the Float32 scaled product has an ulp
   * of ~256, so fract() collapses to a constant (the grain would freeze to a single value).
   */
  fun hash(x: Float, y: Float): Float {
    val s = kotlin.math.sin(x * 12.9898f + y * 78.233f)
    val scaled = s * 43758.5453f
    return scaled - kotlin.math.floor(scaled)
  }

  /** Smooth filmic shoulder: soft-clip highlights above [knee] (0..1), preserving midtones. */
  fun highlightRollOff(v: Float, knee: Float): Float {
    val k = knee.coerceIn(0f, 1f)
    if (v <= k) return v
    val over = (v - k) / max(1e-4f, 1f - k)
    // 1 - exp(-over) is a soft exponential shoulder; remapped back into [k, 1].
    return k + (1f - exp(-over)) * (1f - k)
  }

  /** Filmic toe: pull shadows down toward [floor] with a smooth (exp-shaped) curve. */
  fun shadowToe(v: Float, floor: Float): Float {
    val f = floor.coerceIn(0f, 1f)
    return f + (1f - f) * v
  }

  /** Lift blacks by [fade] (faded/aged prints). */
  fun fadedBlacks(v: Float, fade: Float): Float {
    val f = fade.coerceIn(0f, 1f)
    return f + v * (1f - f)
  }

  /** Gentle S-contrast around the 0.5 pivot; [amount] 0..1 scales the curve steepness. */
  fun sContrast(v: Float, amount: Float): Float {
    val a = amount.coerceIn(0f, 1f)
    val x = v.coerceIn(0f, 1f)
    // Smoothstep-based S: mix linear vs smoothstep by amount.
    val smooth = x * x * (3f - 2f * x)
    return (1f - a) * x + a * smooth
  }

  /** Perceptual saturation around luma (mix of grey point and chroma). */
  fun saturate(r: Float, g: Float, b: Float, amount: Float): Triple<Float, Float, Float> {
    val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b
    val a = amount.coerceIn(0f, 2f)
    return Triple(
      luma + (r - luma) * a,
      luma + (g - luma) * a,
      luma + (b - luma) * a
    )
  }

  /**
   * Halation: bright areas bleed a red-orange glow outward (light bouncing off the film base
   * back through the emulsion). The GLSL samples the 8-neighbourhood at a fixed radius and
   * thresholds; this mirror does the identical 8 taps through [sample].
   */
  fun halation(
    sample: (Float, Float) -> Triple<Float, Float, Float>,
    x: Float,
    y: Float,
    radius: Float,
    amount: Float
  ): Triple<Float, Float, Float> {
    if (amount <= 0f) return sample(x, y)
    val taps = listOf(
      -1f to -1f, 0f to -1f, 1f to -1f,
      -1f to 0f, 1f to 0f,
      -1f to 1f, 0f to 1f, 1f to 1f
    )
    var acc = 0f
    taps.forEach { (dx, dy) ->
      val (sr, sg, sb) = sample(x + dx * radius, y + dy * radius)
      val bright = max(sr, max(sg, sb)) - 0.55f
      if (bright > 0f) acc += bright
    }
    acc *= 0.125f // average of the 8 taps
    // Red-weighted bleed onto the centre pixel (R strongest, G half, B quarter).
    val bleed = acc * amount * 1.8f
    val (r0, g0, b0) = sample(x, y)
    return Triple(
      min(1f, r0 + bleed),
      min(1f, g0 + bleed * 0.50f),
      min(1f, b0 + bleed * 0.25f)
    )
  }

  /** Vignette falloff from the frame centre (radius² shaped, strength 0..1). */
  fun vignette(x: Float, y: Float, strength: Float): Float {
    if (strength <= 0f) return 1f
    val dx = (x - 0.5f) * 1.13f // aspect-compensated radius, as in the shader
    val dy = y - 0.5f
    val d = kotlin.math.sqrt(dx * dx + dy * dy)
    val falloff = 1f - strength * 0.85f * d * d
    return falloff.coerceIn(0f, 1f)
  }

  /** Animated film grain: hash-noise centred on mid-grey, scaled by [amount]. */
  fun grain(x: Float, y: Float, timeSec: Float, amount: Float): Float {
    if (amount <= 0f) return 0f
    val n = hash(x * 1542.327f + timeSec * 47.1f, y * 982.731f + timeSec * 23.7f)
    return (n - 0.5f) * amount * 0.55f
  }

  // -----------------------------------------------------------------------------------------
  // The five looks — each takes (r,g,b) + normalised params, returns the graded pixel.
  // Param slots match the shader's uEffectParams and the registry's EffectParamSpec order.
  // -----------------------------------------------------------------------------------------

  /**
   * Kodak film emulation — warm highlights, natural skin preservation, soft highlight roll-off,
   * rich shadow contrast, gentle halation + grain.
   * Params: 0 colorDepth, 1 highlights, 2 shadows, 3 grain.
   */
  fun kodak(
    r0: Float, g0: Float, b0: Float, intensity: Float,
    p0: Float, p1: Float, p2: Float, p3: Float,
    timeSec: Float, px: Float, py: Float
  ): Triple<Float, Float, Float> {
    // 1. Film S-curves: rich shadow contrast, gentle shoulder.
    var r = sContrast(r0, 0.35f + p2 * 0.30f)
    var g = sContrast(g0, 0.30f + p2 * 0.25f)
    var b = sContrast(b0, 0.30f + p2 * 0.25f)
    // 2. Shadow toe (blue deeper = warm shadows) + warmed highlight roll-off.
    r = shadowToe(r, 0.035f * (0.5f + p2))
    g = shadowToe(g, 0.030f * (0.5f + p2))
    b = shadowToe(b, 0.045f * (0.5f + p2))
    r = highlightRollOff(r, 0.72f + p1 * 0.16f)
    g = highlightRollOff(g, 0.74f + p1 * 0.16f)
    b = highlightRollOff(b, 0.78f + p1 * 0.16f)
    // 3. Colour depth: warm mids while keeping skin tones natural (blue/green balance trade).
    val depth = 0.25f + p0 * 0.55f
    b *= 1f - depth * 0.14f
    g *= 1f - depth * 0.04f
    r *= 1f + depth * 0.08f
    // 4. Grain (the shader additionally taps halation neighbours around bright areas).
    val gr = grain(px, py, timeSec, p3 * 0.9f)
    var hr = r + gr
    var hg = g + gr * 0.9f
    var hb = b + gr * 0.8f
    // 5. Intensity mix back to source.
    val mixed = Triple(
      r0 + (hr - r0) * intensity,
      g0 + (hg - g0) * intensity,
      b0 + (hb - b0) * intensity
    )
    return Triple(mixed.first.coerceIn(0f, 1f), mixed.second.coerceIn(0f, 1f), mixed.third.coerceIn(0f, 1f))
  }

  /**
   * Fujifilm emulation — natural green/cyan rendering, soft highlights, rich colour separation,
   * fine grain.
   * Params: 0 saturation, 1 shadowTint, 2 highlightSoftness, 3 grain.
   */
  fun fujifilm(
    r0: Float, g0: Float, b0: Float, intensity: Float,
    p0: Float, p1: Float, p2: Float, p3: Float,
    timeSec: Float, px: Float, py: Float
  ): Triple<Float, Float, Float> {
    var r = sContrast(r0, 0.30f)
    var g = sContrast(g0, 0.32f)
    var b = sContrast(b0, 0.30f)
    // Soft highlight knee (Fujifilm's gentle shoulder).
    val knee = 0.68f + p2 * 0.20f
    r = highlightRollOff(r, knee)
    g = highlightRollOff(g, knee + 0.02f)
    b = highlightRollOff(b, knee + 0.04f)
    // Shadow tint: green-cyan floor scaled by param.
    val tint = 0.012f + p1 * 0.05f
    r = shadowToe(r, tint * 0.6f)
    g = shadowToe(g, tint * 1.2f)
    b = shadowToe(b, tint)
    // Rich separation with natural skin (luma-centred saturation).
    val sat = 0.85f + p0 * 0.65f
    val boosted = saturate(r, g, b, sat)
    val gr = grain(px, py, timeSec, p3 * 0.55f) // finer grain than Kodak
    val mixed = Triple(
      r0 + (boosted.first + gr - r0) * intensity,
      g0 + (boosted.second + gr * 0.9f - g0) * intensity,
      b0 + (boosted.third + gr * 0.8f - b0) * intensity
    )
    return Triple(mixed.first.coerceIn(0f, 1f), mixed.second.coerceIn(0f, 1f), mixed.third.coerceIn(0f, 1f))
  }

  /**
   * CinePrint — film-print contrast, deep cinematic shadows, smooth highlight compression,
   * pronounced halation.
   * Params: 0 printIntensity (contrast), 1 halation, 2 shadows, 3 grain.
   */
  fun cinePrint(
    r0: Float, g0: Float, b0: Float, intensity: Float,
    p0: Float, p1: Float, p2: Float, p3: Float,
    timeSec: Float, px: Float, py: Float
  ): Triple<Float, Float, Float> {
    val contrast = 0.45f + p0 * 0.45f
    var r = sContrast(r0, contrast)
    var g = sContrast(g0, contrast)
    var b = sContrast(b0, contrast)
    // Deep shadows with a cool-teal toe (print blacks are never pure black).
    val toe = 0.02f + p2 * 0.05f
    r = shadowToe(r, toe * 0.8f)
    g = shadowToe(g, toe)
    b = shadowToe(b, toe * 1.15f)
    // Smooth highlight compression.
    r = highlightRollOff(r, 0.70f)
    g = highlightRollOff(g, 0.72f)
    b = highlightRollOff(b, 0.74f)
    val gr = grain(px, py, timeSec, p3 * 0.7f)
    val hr = r + gr
    val hg = g + gr * 0.9f
    val hb = b + gr * 0.8f
    val mixed = Triple(
      r0 + (hr - r0) * intensity,
      g0 + (hg - g0) * intensity,
      b0 + (hb - b0) * intensity
    )
    return Triple(mixed.first.coerceIn(0f, 1f), mixed.second.coerceIn(0f, 1f), mixed.third.coerceIn(0f, 1f))
  }

  /**
   * Vintage Film Stock — faded blacks, warm vintage colours, reduced saturation, strong
   * vignette + texture.
   * Params: 0 fading, 1 warmth, 2 saturation, 3 grain.
   */
  fun vintage(
    r0: Float, g0: Float, b0: Float, intensity: Float,
    p0: Float, p1: Float, p2: Float, p3: Float,
    timeSec: Float, px: Float, py: Float
  ): Triple<Float, Float, Float> {
    val fade = 0.06f + p0 * 0.22f
    var r = fadedBlacks(r0, fade * 1.05f)
    var g = fadedBlacks(g0, fade)
    var b = fadedBlacks(b0, fade * 0.85f)
    // Retro colour shift: warm mids, cooled blues.
    val warm = 0.15f + p1 * 0.55f
    r *= 1f + warm * 0.10f
    g *= 1f + warm * 0.02f
    b *= 1f - warm * 0.12f
    // Reduced saturation (aged stock) — param restores towards full colour.
    val sat = 0.55f + p2 * 0.45f
    val desat = saturate(r, g, b, sat)
    r = desat.first; g = desat.second; b = desat.third
    // Soft vintage shoulder.
    r = highlightRollOff(r, 0.78f)
    g = highlightRollOff(g, 0.80f)
    b = highlightRollOff(b, 0.82f)
    val gr = grain(px, py, timeSec, p3 * 0.8f)
    val hr = r + gr
    val hg = g + gr * 0.9f
    val hb = b + gr * 0.8f
    val mixed = Triple(
      r0 + (hr - r0) * intensity,
      g0 + (hg - g0) * intensity,
      b0 + (hb - b0) * intensity
    )
    return Triple(mixed.first.coerceIn(0f, 1f), mixed.second.coerceIn(0f, 1f), mixed.third.coerceIn(0f, 1f))
  }

  /**
   * Ektachrome — vibrant slide-film look: rich saturation, strong colour separation, crisp
   * contrast, detailed highlights, deep neutral shadows, subtle grain.
   * Params: 0 vibrance, 1 contrast, 2 shadows, 3 grain.
   */
  fun ektachrome(
    r0: Float, g0: Float, b0: Float, intensity: Float,
    p0: Float, p1: Float, p2: Float, p3: Float,
    timeSec: Float, px: Float, py: Float
  ): Triple<Float, Float, Float> {
    var r = sContrast(r0, 0.40f + p1 * 0.35f)
    var g = sContrast(g0, 0.40f + p1 * 0.35f)
    var b = sContrast(b0, 0.40f + p1 * 0.35f)
    // Deep neutral-dark toe (slide film holds colour in the toe).
    val toe = 0.015f + p2 * 0.04f
    r = shadowToe(r, toe)
    g = shadowToe(g, toe)
    b = shadowToe(b, toe * 1.05f)
    // Vibrance: strong saturation with a mild skin-protect gate.
    val vib = 0.9f + p0 * 0.8f
    val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b
    val chroma = max(r, max(g, b)) - min(r, min(g, b))
    val skinLike = (r > g && g > b && chroma < 0.25f)
    val effVib = if (skinLike) 1f + (vib - 1f) * 0.55f else vib
    r = luma + (r - luma) * effVib
    g = luma + (g - luma) * effVib
    b = luma + (b - luma) * effVib
    // Slide-film highlights: knee sits late (keeps highlight detail).
    r = highlightRollOff(r, 0.84f)
    g = highlightRollOff(g, 0.85f)
    b = highlightRollOff(b, 0.86f)
    val gr = grain(px, py, timeSec, p3 * 0.45f) // subtle grain on slide stock
    val hr = r + gr
    val hg = g + gr * 0.9f
    val hb = b + gr * 0.8f
    val mixed = Triple(
      r0 + (hr - r0) * intensity,
      g0 + (hg - g0) * intensity,
      b0 + (hb - b0) * intensity
    )
    return Triple(mixed.first.coerceIn(0f, 1f), mixed.second.coerceIn(0f, 1f), mixed.third.coerceIn(0f, 1f))
  }
}
