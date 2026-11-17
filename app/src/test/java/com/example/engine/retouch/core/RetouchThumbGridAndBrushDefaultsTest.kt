package com.example.engine.retouch.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Locks [RetouchBrushDefaults] and [RetouchThumbGrid] - the two constant sets that the retouch
 * panel used to carry as bare literals at their call sites.
 *
 * Both were real defects, not just tidiness:
 *  - the three brush numbers meant three different things (`0.7` = style arm, `0.8` = brush arm,
 *    `0.035` = stroke radius as a fraction of frame width) and were indistinguishable in review;
 *  - the thumbnail grid (100 x 64 = 1.5625:1) was drawn into a card declared `1.5:1`, so every
 *    thumbnail was squashed ~4% on one axis and unit-sized circles came out as ellipses.
 */
class RetouchThumbGridAndBrushDefaultsTest {

  // ---- 1. the grid is the one source of the card aspect ratio -------------------------------

  @Test
  fun aspectRatioIsTheGridsOwnRatio() {
    assertEquals(100f, RetouchThumbGrid.WIDTH, 0f)
    assertEquals(64f, RetouchThumbGrid.HEIGHT, 0f)
    assertEquals("aspect ratio must be WIDTH / HEIGHT", 100f / 64f, RetouchThumbGrid.ASPECT_RATIO, 1e-6f)
    // The old card literal. Pinned as a REGRESSION guard: 1.5 is NOT the grid ratio.
    assertTrue(
      "the retired 1.5f card ratio must stay distinguishable from the grid ratio " +
        "(it distorted every thumbnail by ~4%)",
      kotlin.math.abs(RetouchThumbGrid.ASPECT_RATIO - 1.5f) > 0.05f,
    )
  }

  // ---- 2. the mapping is exact and the two axes agree at the declared size ------------------

  @Test
  fun mappingIsExactAtTheDeclaredCardSize() {
    val w = 300f
    val h = RetouchThumbGrid.heightForWidth(w)
    assertTrue(
      "a canvas sized by heightForWidth must be undistorted",
      RetouchThumbGrid.isUndistorted(w, h),
    )
    // Full-grid extents land exactly on the canvas edges.
    assertEquals(w, 100f * RetouchThumbGrid.scaleX(w), 1e-4f)
    assertEquals(h, 64f * RetouchThumbGrid.scaleY(h), 1e-4f)
    // Radii: one grid unit is the SAME number of pixels on both axes at the right ratio, so a
    // circle drawn with unit() is round instead of an ellipse.
    assertEquals(RetouchThumbGrid.scaleX(w), RetouchThumbGrid.scaleY(h), 1e-4f)
    assertEquals(RetouchThumbGrid.scaleY(h), RetouchThumbGrid.unit(h), 1e-6f)
  }

  // ---- 3. the old card ratio is detected as distorted --------------------------------------

  @Test
  fun theRetiredOnePointFiveCardRatioIsFlaggedAsDistorted() {
    assertFalse(
      "a 1.5:1 card must be recognised as distorted for a 100:64 grid",
      RetouchThumbGrid.isUndistorted(300f, 200f),
    )
    assertTrue(
      "a card 1% taller than the grid ratio is within the painter's tolerance",
      RetouchThumbGrid.isUndistorted(300f, RetouchThumbGrid.heightForWidth(300f) * 1.01f),
    )
    assertFalse(
      "a card 3% off the grid ratio (past the 2% tolerance) is still flagged as distorted",
      RetouchThumbGrid.isUndistorted(300f, RetouchThumbGrid.heightForWidth(300f) * 1.03f),
    )
    assertFalse("degenerate canvases are never valid", RetouchThumbGrid.isUndistorted(0f, 0f))
    assertFalse("negative canvases are never valid", RetouchThumbGrid.isUndistorted(-10f, 10f))
  }

  // ---- 4. brush defaults: three distinct meanings, all in the legal domain -------------------

  @Test
  fun brushDefaultsAreDistinctAndInDomain() {
    assertEquals("style arm", 0.7f, RetouchBrushDefaults.STYLE_ARM_INTENSITY, 0f)
    assertEquals("brush arm", 0.8f, RetouchBrushDefaults.BRUSH_ARM_INTENSITY, 0f)
    assertEquals("stroke radius", 0.035f, RetouchBrushDefaults.STROKE_RADIUS, 0f)

    // The brush arm must be strong enough to be visible on the first stroke, and both arms must
    // respect the 0..1 tool domain (a >1 arm would be clamped by the tool spec and silently differ
    // from the number the panel writes).
    assertTrue("brush arm must be visible", RetouchBrushDefaults.BRUSH_ARM_INTENSITY > 0.5f)
    assertTrue("style arm <= 1", RetouchBrushDefaults.STYLE_ARM_INTENSITY <= 1f)
    assertTrue("brush arm <= 1", RetouchBrushDefaults.BRUSH_ARM_INTENSITY <= 1f)

    // A stroke radius is a fraction of the frame width: it must be legal, and small enough that a
    // stroke stays a brush and not a full-frame fill.
    assertTrue("default stroke radius is legal", RetouchBrushDefaults.isValidRadius(RetouchBrushDefaults.STROKE_RADIUS))
    assertTrue("default stroke radius stays a brush", RetouchBrushDefaults.STROKE_RADIUS <= 0.1f)
  }

  // ---- 5. radius validity rejects everything the engines cannot draw ------------------------

  @Test
  fun radiusValidityRejectsNonFiniteAndOutOfDomain() {
    assertFalse("NaN", RetouchBrushDefaults.isValidRadius(Float.NaN))
    assertFalse("+inf", RetouchBrushDefaults.isValidRadius(Float.POSITIVE_INFINITY))
    assertFalse("zero", RetouchBrushDefaults.isValidRadius(0f))
    assertFalse("negative", RetouchBrushDefaults.isValidRadius(-0.02f))
    assertTrue("max legal", RetouchBrushDefaults.isValidRadius(RetouchBrushDefaults.MAX_STROKE_RADIUS))
    assertFalse(
      "past max (wider than half the frame is not a brush)",
      RetouchBrushDefaults.isValidRadius(RetouchBrushDefaults.MAX_STROKE_RADIUS + 0.01f),
    )
  }
}
