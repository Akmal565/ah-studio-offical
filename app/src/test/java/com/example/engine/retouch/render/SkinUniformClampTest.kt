package com.example.engine.retouch.render

import com.example.engine.retouch.video.SkinPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Locks the natural-skin uniform clamps (2026-12-28, 20-agent audit - BUG-A "solid painted
 * surface"): the Master Strength control runs 0..2 and used to post-multiply the texture terms
 * UNCLAMPED - uSmooth*2 annihilated the fine texture band (output = pure low-frequency blur,
 * the literal solid painted surface), uPores*master > 1 amplified high-frequency detail into
 * halos, and uBlemish/uWrinkle/uDetail > 1 drove the mid-band keep factor negative. Every
 * strength-like uniform is clamped to its shader-safe range after the master multiply, and the
 * shader additionally carries an unconditional 0.18 fine-band floor.
 */
class SkinUniformClampTest {

  private fun plan(
    smooth: Float = 0f, blemish: Float = 0f, acne: Float = 0f, poreKeep: Float = 0f,
    wrinkle: Float = 0f, textureRestore: Float = 0f, toneEven: Float = 0f, darkCircle: Float = 0f,
    detail: Float = 0f, lookAmount: Float = 0f,
  ) = SkinPlan(
    smooth = smooth, blemish = blemish, acne = acne, poreKeep = poreKeep, wrinkle = wrinkle,
    textureRestore = textureRestore, toneEven = toneEven, darkCircle = darkCircle, adaptive = 0f,
    detail = detail, lowFreq = 0f, highFreq = 0f, natural = 0f, brushMaskIndex = -1,
    localized = 0f, lookAmount = lookAmount,
  )

  private fun value(uniforms: List<Pair<String, Float>>, name: String): Float =
    uniforms.single { it.first == name }.second

  @Test
  fun masterTwoCanNeverAnnihilateTheSmoothTerm() {
    val uniforms = SkinUniforms.floats(plan(smooth = 0.88f), master = 2f)
    val uSmooth = value(uniforms, "uSmooth")
    assertTrue(
      "uSmooth=plan*master used to reach 1.76 - the fine band collapsed to the pore floor and " +
        "the output became a pure blur (the solid painted surface)",
      uSmooth <= 0.92f,
    )
    assertTrue(uSmooth > 0.92f - 0.01f)
  }

  @Test
  fun masterOneKeepsTheExactPlanValue() {
    val uniforms = SkinUniforms.floats(plan(smooth = 0.55f, toneEven = 0.6f), master = 1f)
    assertEquals(0.55f, value(uniforms, "uSmooth"), 1e-6f)
    assertEquals(0.6f, value(uniforms, "uToneEven"), 1e-6f)
  }

  @Test
  fun strengthUniformsNeverExceedOne() {
    val uniforms = SkinUniforms.floats(
      plan(blemish = 0.9f, acne = 0.9f, poreKeep = 0.9f, wrinkle = 0.9f, detail = 0.9f, darkCircle = 0.9f),
      master = 2f,
    )
    for (name in listOf("uBlemish", "uAcne", "uPores", "uWrinkle", "uDetail", "uDarkCircle")) {
      assertTrue("$name must stay in the shader-safe range (mid *= 1-x went negative above 1)", value(uniforms, name) <= 1f)
    }
    assertTrue(value(uniforms, "uPores") > 1f - 0.01f)
  }

  @Test
  fun lookAmountStillScalesWithMaster() {
    val uniforms = SkinUniforms.floats(plan(lookAmount = 0.5f), master = 2f)
    assertEquals(1.0f, value(uniforms, "uLookAmount"), 1e-6f)
  }
}
