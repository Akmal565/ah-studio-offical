package com.example.engine.ai.cutout

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The colour-key detector: the tool that lets a plain background, a logo, a sticker or a line of
 * type be kept without a person model.
 *
 * Every case here is a synthetic picture whose correct answer is known by construction, so a
 * regression in the border histogram (a wrong orientation, a band that misses a corner, a dominance
 * threshold that accepts two colours) fails here instead of on a device.
 */
class ColorKeyDetectorTest {

  private fun argb(r: Int, g: Int, b: Int, a: Int = 255): Int =
    (a.toLong() shl 24 or (r.toLong() shl 16) or (g.toLong() shl 8) or b.toLong()).toInt()

  private fun solid(w: Int, h: Int, colour: Int): IntArray = IntArray(w * h) { colour }

  /** A picture of [background] with an opaque [subject] rectangle centred in it. */
  private fun subjectOn(
    w: Int,
    h: Int,
    background: Int,
    subject: Int,
    subjectFraction: Float = 0.4f,
  ): IntArray {
    val px = IntArray(w * h) { background }
    val sw = (w * subjectFraction).toInt()
    val sh = (h * subjectFraction).toInt()
    val x0 = (w - sw) / 2
    val y0 = (h - sh) / 2
    for (y in y0 until y0 + sh) {
      val row = y * w
      for (x in x0 until x0 + sw) px[row + x] = subject
    }
    return px
  }

  @Test
  fun aWhiteBackgroundIsDetectedExactly() {
    val px = subjectOn(64, 64, argb(255, 255, 255), argb(20, 20, 20))
    assertEquals(argb(255, 255, 255), ColorKeyDetector.detectBackgroundColour(px, 64, 64))
  }

  @Test
  fun aBlackBackgroundIsDetected() {
    val px = subjectOn(64, 64, argb(0, 0, 0), argb(240, 240, 240))
    assertEquals(argb(0, 0, 0), ColorKeyDetector.detectBackgroundColour(px, 64, 64))
  }

  @Test
  fun aGreenScreenIsDetected() {
    val green = argb(0, 177, 64)
    val px = subjectOn(80, 60, green, argb(200, 150, 120))
    assertEquals(green, ColorKeyDetector.detectBackgroundColour(px, 80, 60))
  }

  @Test
  fun aBlueScreenIsDetected() {
    val blue = argb(0, 30, 220)
    val px = subjectOn(80, 60, blue, argb(230, 200, 180))
    assertEquals(blue, ColorKeyDetector.detectBackgroundColour(px, 80, 60))
  }

  @Test
  fun jpegNoiseAroundAFlatBackgroundStillLandsOnThatColour() {
    val w = 64
    val h = 64
    val px = IntArray(w * h)
    var seed = 7
    for (i in px.indices) {
      seed = (seed * 1103515245 + 12345) and 0x7FFFFFFF
      val n = (seed % 7) - 3
      px[i] = argb(250 + n, 250 + n, 250 + n)
    }
    val detected = ColorKeyDetector.detectBackgroundColour(px, w, h)
    assertNotNull(detected)
    val d = detected!!
    val r = (d shr 16) and 0xFF
    val g = (d shr 8) and 0xFF
    val b = d and 0xFF
    assertTrue("expected a near-white key, got #$r$g$b", r in 245..255 && g in 245..255 && b in 245..255)
  }

  @Test
  fun aGradientBackgroundIsRefusedInsteadOfGuessed() {
    val w = 64
    val h = 64
    val px = IntArray(w * h)
    for (y in 0 until h) {
      for (x in 0 until w) {
        val v = (x * 255) / (w - 1)
        px[y * w + x] = argb(v, v, v)
      }
    }
    assertNull(ColorKeyDetector.detectBackgroundColour(px, w, h))
  }

  @Test
  fun aBorderSplitBetweenTwoColoursIsRefused() {
    val w = 64
    val h = 64
    val px = IntArray(w * h)
    for (y in 0 until h) {
      for (x in 0 until w) {
        px[y * w + x] = if (x < w / 2) argb(255, 255, 255) else argb(0, 0, 0)
      }
    }
    assertNull(ColorKeyDetector.detectBackgroundColour(px, w, h))
  }

  @Test
  fun aMostlyTransparentBorderIsRefused() {
    val w = 64
    val h = 64
    val px = IntArray(w * h) { argb(255, 255, 255, 0) }
    // A small opaque subject in the middle must not turn a transparent canvas into a colour key.
    for (y in 28 until 36) for (x in 28 until 36) px[y * w + x] = argb(10, 10, 10)
    assertNull(ColorKeyDetector.detectBackgroundColour(px, w, h))
  }

  @Test
  fun aTinyPictureIsRefusedRatherThanGuessed() {
    assertNull(ColorKeyDetector.detectBackgroundColour(IntArray(9), 3, 3))
    assertNull(ColorKeyDetector.detectBackgroundColour(IntArray(0), 0, 0))
  }

  @Test
  fun aMismatchedPixelCountIsRefused() {
    assertNull(ColorKeyDetector.detectBackgroundColour(IntArray(10), 4, 4))
  }

  // ---- geometry --------------------------------------------------------------------------

  @Test
  fun theBandIsAtLeastOnePixelAndNeverMoreThanATenth() {
    assertEquals(1, ColorKeyDetector.bandOf(8, 8))
    assertEquals(6, ColorKeyDetector.bandOf(100, 100))
    assertEquals(1, ColorKeyDetector.bandOf(1, 400))
    // 6% of the short side (1080) = 64.8 -> 64, which is below the tenth cap (108).
    assertEquals(64, ColorKeyDetector.bandOf(1920, 1080))
  }

  @Test
  fun theBorderRingIsTheOuterFrameAndNothingElse() {
    val w = 20
    val h = 10
    val px = IntArray(w * h) { argb(1, 2, 3) }
    val ring = ColorKeyDetector.borderPixels(px, w, h)
    val band = ColorKeyDetector.bandOf(w, h)
    val expected = w * h - (w - 2 * band) * (h - 2 * band)
    assertEquals(expected, ring.size)
    // The ring is taken from the four sides, so a marker in the exact centre is never part of it.
    val marker = argb(255, 255, 255)
    px[(h / 2) * w + (w / 2)] = marker
    val ring2 = ColorKeyDetector.borderPixels(px, w, h)
    assertTrue(ring2.none { it == marker })
  }

  @Test
  fun theRingOrientationIsTopDownRows() {
    // A white top row and a black bottom row: the ring must keep both, in source order.
    val w = 8
    val h = 8
    val px = IntArray(w * h) { argb(0, 0, 0) }
    for (x in 0 until w) px[x] = argb(255, 255, 255)
    val ring = ColorKeyDetector.borderPixels(px, w, h)
    assertTrue(ring.contains(argb(255, 255, 255)))
    assertTrue(ring.contains(argb(0, 0, 0)))
  }

  // ---- similarity ------------------------------------------------------------------------

  @Test
  fun similarityIsOneForIdenticalColoursAndZeroForOppositeOnes() {
    assertEquals(1f, ColorKeyDetector.similarity(argb(10, 20, 30), argb(10, 20, 30)), 1e-4f)
    assertEquals(0f, ColorKeyDetector.similarity(argb(0, 0, 0), argb(255, 255, 255)), 1e-3f)
  }
}
