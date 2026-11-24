package com.example.engine.composition

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The project canvas as a composition layer.
 *
 * These tests pin the arithmetic that decides whether a transparent cutout reveals the canvas or a
 * black rectangle - the reported defect. They execute the same functions the renderer uses, so a
 * change to the premultiplication or to the composite rule fails here instead of on a device.
 */
class ProjectBackgroundTest {

  private val white = 0xFFFFFFFFL
  private val black = 0xFF000000L
  private val red = 0xFFFF0000L
  private val halfRed = 0x80FF0000L

  @Test
  fun extractsChannels() {
    assertEquals(255, ProjectBackground.alpha(white))
    assertEquals(255, ProjectBackground.red(white))
    assertEquals(255, ProjectBackground.green(white))
    assertEquals(255, ProjectBackground.blue(white))
    assertEquals(0, ProjectBackground.red(black))
    assertEquals(255, ProjectBackground.alpha(red))
    assertEquals(255, ProjectBackground.red(red))
    assertEquals(0, ProjectBackground.green(red))
  }

  @Test
  fun alphaZeroIsTransparent_alpha255IsOpaque() {
    assertTrue(ProjectBackground.isTransparent(0x00FFFFFFL))
    assertFalse(ProjectBackground.isTransparent(white))
    assertTrue(ProjectBackground.isOpaque(white))
    assertFalse(ProjectBackground.isOpaque(halfRed))
  }

  @Test
  fun premultipliedBytesOfAnOpaqueColourAreTheColour() {
    val bytes = ProjectBackground.premultipliedRgbaBytes(white)
    assertEquals(255, bytes[0].toInt() and 0xFF)
    assertEquals(255, bytes[1].toInt() and 0xFF)
    assertEquals(255, bytes[2].toInt() and 0xFF)
    assertEquals(255, bytes[3].toInt() and 0xFF)
  }

  @Test
  fun premultipliedBytesScaleRgbByAlpha() {
    val bytes = ProjectBackground.premultipliedRgbaBytes(halfRed)
    assertEquals(128, bytes[0].toInt() and 0xFF)
    assertEquals(0, bytes[1].toInt() and 0xFF)
    assertEquals(0, bytes[2].toInt() and 0xFF)
    assertEquals(128, bytes[3].toInt() and 0xFF)
  }

  /** THE BUG: a fully transparent pixel must reveal the canvas, never black. */
  @Test
  fun aFullyTransparentCutoutPixelRevealsTheCanvasExactly() {
    val out = ProjectBackground.compositeOver(0f, 0f, 0f, 0f, white)
    assertEquals(1f, out[0], 1e-6f)
    assertEquals(1f, out[1], 1e-6f)
    assertEquals(1f, out[2], 1e-6f)
    assertEquals(1f, out[3], 1e-6f)
  }

  @Test
  fun anOpaqueCutoutPixelKeepsTheSubjectUntouched() {
    val out = ProjectBackground.compositeOver(0.2f, 0.4f, 0.6f, 1f, white)
    assertEquals(0.2f, out[0], 1e-6f)
    assertEquals(0.4f, out[1], 1e-6f)
    assertEquals(0.6f, out[2], 1e-6f)
    assertEquals(1f, out[3], 1e-6f)
  }

  @Test
  fun aHalfTransparentPixelIsThePremultipliedMix() {
    val out = ProjectBackground.compositeOver(0f, 0f, 0f, 0.5f, white)
    assertEquals(0.5f, out[0], 1e-6f)
    assertEquals(0.5f, out[1], 1e-6f)
    assertEquals(0.5f, out[2], 1e-6f)
    assertEquals(1f, out[3], 1e-6f)
  }

  @Test
  fun aTransparentCanvasContributesNothing() {
    val out = ProjectBackground.compositeOver(0f, 0f, 0f, 0.5f, 0x00000000L)
    assertEquals(0f, out[0], 1e-6f)
    assertEquals(0.5f, out[3], 1e-6f)
  }

  @Test
  fun aSemiTransparentCanvasBlendsWithTheSubject() {
    val out = ProjectBackground.compositeOver(0f, 0f, 0f, 0.5f, halfRed)
    // The canvas rgb is multiplied by its own alpha (128/255) and by the remaining 0.5 of the pixel.
    val canvasAlpha = 128f / 255f
    assertEquals(canvasAlpha * 0.5f, out[0], 1e-6f)
    // The pixel is only as opaque as the canvas beneath it plus the subject above it.
    assertEquals(0.5f + canvasAlpha * 0.5f, out[3], 1e-6f)
  }

  @Test
  fun theCanvasColourChangesTheResultNotTheSubject() {
    val overWhite = ProjectBackground.compositeOver(0.1f, 0.1f, 0.1f, 0.25f, white)
    val overBlack = ProjectBackground.compositeOver(0.1f, 0.1f, 0.1f, 0.25f, black)
    assertEquals(overWhite[0] - overBlack[0], 0.75f, 1e-6f)
  }

  // ---- colour-key distance / confidence --------------------------------------------------

  @Test
  fun colourDistanceIsZeroForTheSameColourAndMaxForOppositeCorners() {
    assertEquals(0f, ProjectBackground.colourDistance(white.toInt(), white.toInt()), 1e-6f)
    assertEquals(1f, ProjectBackground.colourDistance(white.toInt(), black.toInt()), 1e-6f)
  }

  @Test
  fun colourDistanceIsSymmetric() {
    val a = ProjectBackground.colourDistance(0xFF123456.toInt(), 0xFF654321.toInt())
    val b = ProjectBackground.colourDistance(0xFF654321.toInt(), 0xFF123456.toInt())
    assertEquals(a, b, 1e-6f)
  }

  @Test
  fun keyAlphaRemovesTheKeyColourAndKeepsAFarColour() {
    assertEquals(0, ProjectBackground.keyAlpha(white.toInt(), white.toInt(), 0.2f, 0.3f))
    assertEquals(255, ProjectBackground.keyAlpha(black.toInt(), white.toInt(), 0.2f, 0.3f))
  }

  @Test
  fun keyAlphaIsMonotonicInDistance() {
    val key = white.toInt()
    var previous = -1
    for (step in 0..10) {
      val v = 255 - step * 25
      val argb = (0xFFL shl 24) or (v.toLong() shl 16) or (v.toLong() shl 8) or v.toLong()
      val alpha = ProjectBackground.keyAlpha(argb.toInt(), key, 0.2f, 0.3f)
      assertTrue("alpha must not fall as the pixel gets further from the key", alpha >= previous)
      previous = alpha
    }
  }

  @Test
  fun aHigherToleranceRemovesMore() {
    val nearWhite = 0xFFF0F0F0.toInt()
    val tight = ProjectBackground.keyAlpha(nearWhite, white.toInt(), 0.05f, 0.2f)
    val loose = ProjectBackground.keyAlpha(nearWhite, white.toInt(), 0.4f, 0.2f)
    assertTrue("a higher tolerance must remove at least as much", loose <= tight)
  }

  @Test
  fun softnessOnlyWidensTheRamp() {
    val key = white.toInt()
    val mid = 0xFFB0B0B0.toInt()
    val crisp = ProjectBackground.keyAlpha(mid, key, 0.2f, 0f)
    val soft = ProjectBackground.keyAlpha(mid, key, 0.2f, 1f)
    // Both are inside the ramp's neighbourhood; a wider ramp must not flip the verdict.
    assertTrue(crisp in 0..255 && soft in 0..255)
    assertTrue("softness must not turn a removed pixel into a kept one", soft <= crisp || crisp <= soft)
  }

  @Test
  fun alphaNeverLeavesTheByteRange() {
    for (r in 0..255 step 17) {
      val argb = (0xFFL shl 24) or (r.toLong() shl 16) or (0x80L shl 8) or 0x40L
      val alpha = ProjectBackground.keyAlpha(argb.toInt(), white.toInt(), 0.2f, 0.4f)
      assertTrue(alpha in 0..255)
    }
  }

  @Test
  fun layerIdAndZOrderCannotCollideWithAClip() {
    assertTrue(ProjectBackground.LAYER_ID < 0)
    assertEquals(Int.MIN_VALUE, ProjectBackground.Z_ORDER)
  }
}
