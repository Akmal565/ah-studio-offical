package com.example.engine.ai.cutout

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Geometry tests for the matrix helpers that place a stored matte on the picture.
 *
 * Conventions these tests pin down (getting any of them wrong is visible as a silhouette that has
 * slid off the subject, or a mask that covers the whole frame):
 *
 *  - [ClipCutoutCanvas.pictureFitMatrix] maps PICTURE UV (0..1) to NDC quad coordinates
 *    (-fit..+fit). `u = 0` sits at the quad's left edge, `u = 1` at its right edge.
 *  - [ClipCutoutCanvas.transform] transforms a point by a column-major 4x4 and returns NDC.
 *  - `placementOf` in [ClipCutoutMasks] is the INVERSE direction (frame UV -> picture UV), which is
 *    what the resampler walks.
 *  - `flipYForEncoder` and the `-1` v scale are NOT part of this maths: those belong to the encoder
 *    orientation policy, and the matte is resampled in the same space the shader samples.
 */
class ClipCutoutCanvasTest {

  private fun identity() = FloatArray(16).also { m ->
    m[0] = 1f; m[5] = 1f; m[10] = 1f; m[15] = 1f
  }

  @Test
  fun fitMatrixMapsPictureUvToTheQuad() {
    // A 2:1 picture inside a square frame: the compositor draws it at +-1 on x and +-0.5 on y.
    val fit = ClipCutoutCanvas.pictureFitMatrix(1f, 0.5f)
    // Picture UV (0,0) is the quad's bottom-left.
    val bottomLeft = ClipCutoutCanvas.transform(fit, 0f, 0f)
    assertEquals(-1f, bottomLeft[0], 1e-4f)
    assertEquals(-0.5f, bottomLeft[1], 1e-4f)
    // Picture UV (1,1) is the quad's top-right.
    val topRight = ClipCutoutCanvas.transform(fit, 1f, 1f)
    assertEquals(1f, topRight[0], 1e-4f)
    assertEquals(0.5f, topRight[1], 1e-4f)
    // The centre stays the centre.
    val centre = ClipCutoutCanvas.transform(fit, 0.5f, 0.5f)
    assertEquals(0f, centre[0], 1e-4f)
    assertEquals(0f, centre[1], 1e-4f)
  }

  @Test
  fun fitMatrixHandlesAMirroredPicture() {
    val fit = ClipCutoutCanvas.pictureFitMatrix(-1f, 0.5f)
    // Mirrored on x: picture u = 0 now sits on the quad's RIGHT edge.
    val u0 = ClipCutoutCanvas.transform(fit, 0f, 0f)
    val u1 = ClipCutoutCanvas.transform(fit, 1f, 0f)
    assertEquals(1f, u0[0], 1e-4f)
    assertEquals(-1f, u1[0], 1e-4f)
    // y is untouched.
    assertEquals(-0.5f, u0[1], 1e-4f)
  }

  @Test
  fun aDegenerateFitFallsBackToTheWholeQuad() {
    // A zero / NaN fit must not produce a matrix that maps the picture to a point.
    for (bad in listOf(0f, Float.NaN, Float.POSITIVE_INFINITY)) {
      val fit = ClipCutoutCanvas.pictureFitMatrix(bad, bad)
      val corner = ClipCutoutCanvas.transform(fit, 1f, 1f)
      assertTrue("fit=$bad produced a degenerate matrix: ${corner.toList()}", corner.all { it.isFinite() })
      assertEquals(1f, corner[0], 1e-4f)
    }
  }

  @Test
  fun pictureRectIsOrderedAndFiniteForEveryMatrix() {
    // The rect is ordered (min/max), finite, and its extent is bounded away from zero so callers
    // never divide by it. It is diagnostic (`placementOf` does the real placement).
    val matrices = listOf(
      identity(),
      identity().also { it[0] = 2f; it[12] = 0.25f },
      identity().also { it[0] = -1f },
      FloatArray(16),
    )
    for (m in matrices) {
      val rect = ClipCutoutCanvas.pictureRect(m)
      assertEquals(4, rect.size)
      for (v in rect) assertTrue("non-finite rect $rect for ${m.toList()}", v.isFinite())
      assertTrue("rect must be ordered: $rect", rect[2] >= rect[0] && rect[3] >= rect[1])
    }
    // With the quad corners at 0..1 in UV, `pivot` gives the extent between them: a matrix that
    // scales by 2 spreads them to 0..2.
    val doubled = ClipCutoutCanvas.pictureRect(identity().also { it[0] = 2f })
    assertEquals(0f, doubled[0], 1e-6f)
    assertEquals(2f, doubled[2], 1e-6f)
    // A translation moves the whole rect.
    val moved = ClipCutoutCanvas.pictureRect(identity().also { it[12] = 0.5f })
    assertEquals(0.5f, moved[0], 1e-6f)
    assertEquals(1.5f, moved[2], 1e-6f)
  }

  @Test
  fun inverseAffineRecoversTheForwardTransform() {
    val m = identity()
    m[0] = 2f
    m[12] = 0.3f
    val inv = ClipCutoutCanvas.inverseAffine(m)
    assertNotNull(inv)
    val forward = ClipCutoutCanvas.transform(m, 0.25f, 0.5f)
    val back = ClipCutoutCanvas.transform(inv!!, forward[0], forward[1])
    assertEquals(0.25f, back[0], 1e-4f)
    assertEquals(0.5f, back[1], 1e-4f)
    // A singular transform reports honestly instead of returning NaNs.
    assertNull(ClipCutoutCanvas.inverseAffine(FloatArray(16)))
  }

  @Test
  fun canvasSizeIsCappedButKeepsTheAspect() {
    assertEquals(Pair(1080, 1920), ClipCutoutCanvas.canvasSize(1080, 1920))
    val (w, h) = ClipCutoutCanvas.canvasSize(7680, 4320, maxLongSide = 2048)
    assertEquals(2048, w)
    assertTrue("the aspect must be preserved, got ${w}x$h", h in 1150..1156)
    val (dw, dh) = ClipCutoutCanvas.canvasSize(0, 0)
    assertTrue(dw >= 1 && dh >= 1)
  }

  @Test
  fun multiplyMatchesTheColumnMajorContract() {
    val a = identity().also { it[12] = 0.5f } // translate x by 0.5
    val scale = identity().also { it[0] = 2f }
    val composed = ClipCutoutCanvas.multiply(a, scale) // a * scale: scale first, then translate
    val p = ClipCutoutCanvas.transform(composed, 0.25f, 0f)
    assertEquals(1.0f, p[0], 1e-4f)
  }

  @Test
  fun placementIsTheInverseOfTheFitForAFullFramePicture() {
    // The two directions must compose to the identity, or the matte is resampled through a
    // transform that does not match the pixels.
    val mvp = identity()
    val placement = ClipCutoutMasks.placementOf(mvp, 1f, 1f)
    assertNotNull(placement)
    // frame UV (u,v) -> picture UV must be the identity here.
    assertEquals(0f, placement!![2], 1e-5f)
    assertEquals(0f, placement[5], 1e-5f)
    assertEquals(1f, placement[0], 1e-5f)
    assertEquals(1f, placement[4], 1e-5f)
  }

  @Test
  fun placementAccountsForTheFitBakedIntoTheMatrix() {
    // The compositor's matrix already contains the fit (`localScaleX = screenFitX * userScaleX`), so
    // placementOf must be given the quad's own +-1 corners. For a 2:1 picture letterboxed in a
    // square frame, frame v 0.25..0.75 maps onto picture v 0..1.
    val mvp = identity()
    mvp[5] = 0.5f
    val placement = ClipCutoutMasks.placementOf(mvp, 1f, 1f)!!
    val bottom = placement[3] * 0f + placement[4] * 0.25f + placement[5]
    val top = placement[3] * 0f + placement[4] * 0.75f + placement[5]
    assertEquals(0f, bottom, 1e-3f)
    assertEquals(1f, top, 1e-3f)
    assertTrue("the picture only fills the middle half of the frame", !ClipCutoutMasks.fillsFrame(placement))
  }
}
