package com.example.engine.effects.film

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Pins the Color & Film look maths — the CPU reference ([FilmLookMath]) that mirrors the GLSL
 * branches in `GpuShaders.EFFECT_FRAGMENT_SHADER` (EFFECT_KODAK…EFFECT_EKTACHROME) operation for
 * operation. The GPU itself cannot run on CI, so these tests are the behavioural contract: any
 * change to a film look must keep both sides in lockstep and keep these assertions green.
 */
class FilmLookMathTest {

  private fun assertClose(a: Float, b: Float, eps: Float = 1e-4f) {
    assertTrue("expected $a ≈ $b (diff ${abs(a - b)})", abs(a - b) <= eps)
  }

  // ------------------------------------------------------------------ building blocks

  @Test
  fun highlightRollOff_leavesBelowKneeUntouched() {
    assertClose(0.3f, FilmLookMath.highlightRollOff(0.3f, knee = 0.7f))
    assertClose(0.7f, FilmLookMath.highlightRollOff(0.7f, knee = 0.7f))
  }

  @Test
  fun highlightRollOff_softClipsAboveKnee() {
    val rolled = FilmLookMath.highlightRollOff(0.95f, knee = 0.7f)
    assertTrue("roll-off must pull 0.95 below the raw value (got $rolled)", rolled < 0.95f)
    assertTrue("roll-off must never clip to the knee discontinuity (got $rolled)", rolled >= 0.7f)
  }

  @Test
  fun shadowToe_pullsTowardFloor() {
    assertClose(0.05f, FilmLookMath.shadowToe(0.0f, floor = 0.05f))
    assertClose(1.0f, FilmLookMath.shadowToe(1.0f, floor = 0.05f))
    val toed = FilmLookMath.shadowToe(0.2f, floor = 0.05f)
    assertTrue("toe must lift dark values (got $toed)", toed > 0.2f)
  }

  @Test
  fun fadedBlacks_liftsTheToe() {
    assertClose(0.12f, FilmLookMath.fadedBlacks(0.0f, fade = 0.12f))
    assertClose(1.0f, FilmLookMath.fadedBlacks(1.0f, fade = 0.12f))
    assertTrue(FilmLookMath.fadedBlacks(0.3f, 0.12f) > 0.3f)
  }

  @Test
  fun sContrast_isIdentityAtZeroAndSAtOne() {
    assertClose(0.25f, FilmLookMath.sContrast(0.25f, amount = 0f))
    assertClose(0.5f, FilmLookMath.sContrast(0.5f, amount = 1f)) // pivot stays fixed
    assertTrue("S-curve must darken below pivot", FilmLookMath.sContrast(0.25f, 1f) < 0.25f)
    assertTrue("S-curve must brighten above pivot", FilmLookMath.sContrast(0.75f, 1f) > 0.75f)
  }

  @Test
  fun grain_isZeroAtZeroAmount_andCentredOtherwise() {
    assertClose(0f, FilmLookMath.grain(0.37f, 0.81f, timeSec = 1.4f, amount = 0f))
    val g = FilmLookMath.grain(0.37f, 0.81f, timeSec = 1.4f, amount = 0.5f)
    assertTrue("grain must be mid-grey centred (got $g)", abs(g) <= 0.5f * 0.55f + 1e-3f)
    // Grain animates with time. Float32 fract() quantises the hash to ~256 buckets, so any
    // TWO samples can legitimately collide — assert that a sweep of ten timestamps produces
    // more than one distinct value (a frozen grain would produce exactly one).
    val sweep = (0..9).map { FilmLookMath.grain(0.37f, 0.81f, timeSec = it * 0.7f, amount = 0.5f) }
    assertTrue("grain must animate with time (got ${sweep.toSet().size} distinct)", sweep.toSet().size > 1)
  }

  @Test
  fun vignette_fallsOffFromCentre() {
    val centre = FilmLookMath.vignette(0.5f, 0.5f, strength = 0.8f)
    assertClose(1f, centre)
    val corner = FilmLookMath.vignette(0.0f, 0.0f, strength = 0.8f)
    assertTrue("corner must darken (got $corner)", corner < 1f)
    assertClose(1f, FilmLookMath.vignette(0.1f, 0.1f, strength = 0f))
  }

  @Test
  fun halation_brightNeighboursBleedRed() {
    // Bright-but-not-saturated input (1.0 would clamp every channel at 1 and hide the
    // red-dominance order we are asserting).
    val bright: (Float, Float) -> Triple<Float, Float, Float> = { _, _ -> Triple(0.75f, 0.75f, 0.75f) }
    val (r, g, b) = FilmLookMath.halation(bright, 0.5f, 0.5f, radius = 0.01f, amount = 1f)
    // 8 taps at 0.75 − 0.55 threshold → (0.75−0.55)*8*0.125 = 0.2 avg; bleed = 0.2*1*1.8 = 0.36
    // r = 0.75+0.36 = 1.0 (clamped), g = 0.93, b = 0.84 — strictly red-dominant.
    assertClose(1f, r, eps = 1e-3f)
    assertTrue("halation bleeds red strongest (r=$r, g=$g, b=$b)", g < r && b < g)
    val black: (Float, Float) -> Triple<Float, Float, Float> = { _, _ -> Triple(0f, 0f, 0f) }
    val (br, bg, bb) = FilmLookMath.halation(black, 0.5f, 0.5f, radius = 0.01f, amount = 1f)
    assertClose(0f, br); assertClose(0f, bg); assertClose(0f, bb)
  }

  // ------------------------------------------------------------------ the five looks

  /** Every pixel through every look at full intensity: output stays in gamut. */
  @Test
  fun allLooks_keepOutputInGamut() {
    val samples = listOf(0f to 0f, 0.5f to 0.5f, 1f to 1f, 0.2f to 0.9f, 0.83f to 0.11f)
    val looks = listOf(
      FilmLookMath::kodak, FilmLookMath::fujifilm, FilmLookMath::cinePrint,
      FilmLookMath::vintage, FilmLookMath::ektachrome
    )
    for (look in looks) {
      for ((px, py) in samples) {
        for (input in listOf(0f, 0.25f, 0.5f, 0.75f, 1f)) {
          val (r, g, b) = look(input, input, input, 1f, 0.5f, 0.5f, 0.5f, 0.5f, 1f, px, py)
          assertTrue("out of gamut r=$r at in=$input", r in 0f..1f)
          assertTrue("out of gamut g=$g at in=$input", g in 0f..1f)
          assertTrue("out of gamut b=$b at in=$input", b in 0f..1f)
        }
      }
    }
  }

  /** intensity=0 must return the input pixel unchanged for all five looks (no-op guard). */
  @Test
  fun allLooks_areIdentityAtZeroIntensity() {
    val looks = listOf(
      FilmLookMath::kodak, FilmLookMath::fujifilm, FilmLookMath::cinePrint,
      FilmLookMath::vintage, FilmLookMath::ektachrome
    )
    for (look in looks) {
      val (r, g, b) = look(0.4f, 0.55f, 0.7f, 0f, 0.5f, 0.5f, 0.5f, 0.5f, 1f, 0.5f, 0.5f)
      assertClose(0.4f, r); assertClose(0.55f, g); assertClose(0.7f, b)
    }
  }

  /** intensity=1 must actually change the image for all five looks (never a silent no-op). */
  @Test
  fun allLooks_changeTheImageAtFullIntensity() {
    val looks = listOf(
      FilmLookMath::kodak, FilmLookMath::fujifilm, FilmLookMath::cinePrint,
      FilmLookMath::vintage, FilmLookMath::ektachrome
    )
    for (look in looks) {
      val (r, g, b) = look(0.4f, 0.55f, 0.7f, 1f, 0.5f, 0.5f, 0.5f, 0.5f, 1f, 0.5f, 0.5f)
      val changed = abs(r - 0.4f) > 1e-3f || abs(g - 0.55f) > 1e-3f || abs(b - 0.7f) > 1e-3f
      assertTrue("look must visibly grade at intensity 1", changed)
    }
  }

  @Test
  fun kodak_isWarmerThanNeutralAtFullIntensity() {
    // Blue toe + blue shoulder + blue gain cut ⇒ the graded blue channel drops vs red.
    val (r, g, b) = FilmLookMath.kodak(0.5f, 0.5f, 0.5f, 1f, 0.6f, 0.55f, 0.5f, 0.35f, 1f, 0.5f, 0.5f)
    assertTrue("Kodak must grade warm (r=$r g=$g b=$b)", r > b)
  }

  @Test
  fun vintage_liftsBlacksMoreThanOtherLooks() {
    val blacks = listOf(
      FilmLookMath.kodak(0.02f, 0.02f, 0.02f, 1f, 0.5f, 0.5f, 0.5f, 0.1f, 1f, 0.5f, 0.5f).first,
      FilmLookMath.fujifilm(0.02f, 0.02f, 0.02f, 1f, 0.5f, 0.5f, 0.5f, 0.1f, 1f, 0.5f, 0.5f).first,
      FilmLookMath.cinePrint(0.02f, 0.02f, 0.02f, 1f, 0.5f, 0.5f, 0.5f, 0.1f, 1f, 0.5f, 0.5f).first,
      FilmLookMath.vintage(0.02f, 0.02f, 0.02f, 1f, 0.6f, 0.5f, 0.5f, 0.1f, 1f, 0.5f, 0.5f).first,
      FilmLookMath.ektachrome(0.02f, 0.02f, 0.02f, 1f, 0.5f, 0.5f, 0.5f, 0.1f, 1f, 0.5f, 0.5f).first
    )
    assertTrue(
      "vintage must lift blacks hardest (faded-blacks signature), got $blacks",
      blacks[3] >= blacks.maxOrNull()!! - 1e-3f
    )
    assertTrue("vintage blacks must be clearly lifted", blacks[3] > 0.05f)
  }

  @Test
  fun ektachrome_isMoreSaturatedThanVintage() {
    // A coloured patch: the slide-film look must keep more chroma than the aged stock.
    fun chroma(look: (Float, Float, Float, Float, Float, Float, Float, Float, Float, Float, Float) -> Triple<Float, Float, Float>): Float {
      val (r, g, b) = look(0.55f, 0.35f, 0.25f, 1f, 0.7f, 0.5f, 0.5f, 0.1f, 1f, 0.5f, 0.5f)
      val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b
      return kotlin.math.sqrt(
        ((r - luma) * (r - luma) + (g - luma) * (g - luma) + (b - luma) * (b - luma)) / 3f
      )
    }
    val ekta = chroma(FilmLookMath::ektachrome)
    val vin = chroma(FilmLookMath::vintage)
    assertTrue("Ektachrome ($ekta) must out-saturate Vintage ($vin)", ekta > vin)
  }

  @Test
  fun cinePrint_printParamDrivesContrast() {
    val low = FilmLookMath.cinePrint(0.3f, 0.3f, 0.3f, 1f, 0.0f, 0.0f, 0.5f, 0.0f, 1f, 0.5f, 0.5f).first
    val high = FilmLookMath.cinePrint(0.3f, 0.3f, 0.3f, 1f, 1.0f, 0.0f, 0.5f, 0.0f, 1f, 0.5f, 0.5f).first
    assertTrue("higher print intensity must push dark pixels darker ($low vs $high)", high < low)
  }

  @Test
  fun fujifilm_saturationParamDrivesSeparation() {
    val low = FilmLookMath.fujifilm(0.55f, 0.35f, 0.25f, 1f, 0.0f, 0.5f, 0.5f, 0.0f, 1f, 0.5f, 0.5f)
    val high = FilmLookMath.fujifilm(0.55f, 0.35f, 0.25f, 1f, 1.0f, 0.5f, 0.5f, 0.0f, 1f, 0.5f, 0.5f)
    val chromaOf: (Triple<Float, Float, Float>) -> Float = { (r, g, b) ->
      val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b
      kotlin.math.abs(r - luma)
    }
    assertTrue("higher saturation param must widen r-luma separation", chromaOf(high) > chromaOf(low))
  }

  /** Every look must be deterministic: identical inputs give identical outputs. */
  @Test
  fun allLooks_areDeterministic() {
    val looks = listOf(
      FilmLookMath::kodak, FilmLookMath::fujifilm, FilmLookMath::cinePrint,
      FilmLookMath::vintage, FilmLookMath::ektachrome
    )
    for (look in looks) {
      val a = look(0.42f, 0.61f, 0.33f, 0.9f, 0.5f, 0.5f, 0.5f, 0.4f, 2.0f, 0.25f, 0.75f)
      val b = look(0.42f, 0.61f, 0.33f, 0.9f, 0.5f, 0.5f, 0.5f, 0.4f, 2.0f, 0.25f, 0.75f)
      assertEquals(a, b)
    }
  }
}
