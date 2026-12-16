package com.example.engine.composition.gpu

/**
 * Single source of the hand-tuned GLSL hash/noise constants (DP-14 consolidation).
 *
 * The classic pseudo-random generator that seeds every noise-driven GPU effect (film grain,
 * glitch slicing, VHS tape noise, CRT, dissolve transitions, color-grading grain) used to be
 * hand-copied into eight shader strings across GpuShaders / Media3EffectPipeline /
 * ColorGradingGlEffect (plus the native NextGenGpuCompositionEngine); a drift there silently
 * changes the noise pattern per renderer. Every Kotlin shader now injects [RAND_VEC2_FN]
 * instead of redefining it.
 *
 * The native engine keeps its own copy (C++ cannot reference this constant); the exact
 * coordinate pair and scale it must match live inside [RAND_VEC2_FN], and
 * `toolchain/verify/verify_effect_shaders.py` asserts the pair stays identical everywhere.
 */
object GlslNoiseLib {
  /**
   * The canonical 2D pseudo-random function, shipped verbatim into every shader that needs
   * `rand(vec2)`. GLSL ES 1.00 and ES 3.00 compatible (plain float math only). This constant
   * is the ONLY place in the Kotlin sources that spells out the hash coordinate pair and
   * scale — the shader verifier enforces that invariant.
   */
  const val RAND_VEC2_FN: String = """float rand(vec2 co) {
  return fract(sin(dot(co.xy, vec2(12.9898, 78.233))) * 43758.5453);
}"""
}
