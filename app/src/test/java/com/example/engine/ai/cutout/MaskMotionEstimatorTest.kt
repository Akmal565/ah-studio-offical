package com.example.engine.ai.cutout

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Inter-frame mask propagation, on a plain JVM.
 *
 * The preview cannot segment every frame, so between analyses the mask is *reprojected* with the
 * subject's measured translation. Two things must hold or the matte visibly slides off the subject:
 *
 *  - the estimator's sign convention (it returns `d` with `cur(x) ~= prev(x - d)`), and
 *  - the shader applying it the same way (`mask(uv - shift)`), which is asserted here by reproducing
 *    the lookup: a mask computed before the subject moved must be sampled where the subject WAS.
 *
 * The estimator is deliberately conservative: no texture, no improvement, no motion. Every
 * "rejected" case below is a case where guessing would look worse than holding still.
 */
class MaskMotionEstimatorTest {

  private val gw = MaskMotionEstimator.GRID_W
  private val gh = MaskMotionEstimator.GRID_H

  /** Opaque disc on a background that repeats along [bgAxis], so a shift along it is unambiguous. */
  private fun frame(cx: Int, cy: Int, bgAxis: Char = 'y'): ByteArray {
    val out = ByteArray(gw * gh)
    for (y in 0 until gh) {
      for (x in 0 until gw) {
        val inDisc = (x - cx) * (x - cx) + (y - cy) * (y - cy) <= 36
        val v = when {
          inDisc -> 210
          bgAxis == 'y' -> 20 + ((y * 5) % 11) * 6
          else -> 20 + ((x * 7) % 11) * 6
        }
        out[y * gw + x] = v.toByte()
      }
    }
    return out
  }

  @Test
  fun lumaAveragesEachCellAndRejectsAShortBuffer() {
    // 4x4 image, 2x2 grid: each cell is one solid colour, so the average is that colour's luma.
    val rgba = ByteArray(4 * 4 * 4)
    for (i in 0 until 4 * 4) {
      rgba[i * 4] = 255.toByte()       // R
      rgba[i * 4 + 1] = 0              // G
      rgba[i * 4 + 2] = 0              // B
      rgba[i * 4 + 3] = 255.toByte()   // A
    }
    val grid = MaskMotionEstimator.luma(rgba, 4, 4, gw = 2, gh = 2)
    assertEquals(4, grid.size)
    // 255 * 77 >> 8 = pure red luma, the same integer the shader-side maths would produce.
    for (v in grid) assertEquals(76, v.toInt() and 0xFF)

    assertEquals(0, MaskMotionEstimator.luma(ByteArray(15), 4, 4, 2, 2).size)
    assertEquals(0, MaskMotionEstimator.luma(rgba, 0, 4, 2, 2).size)
    // A scaled-down grid still covers the whole frame (no trailing rows dropped). The buffer must
    // match the declared 8x8 frame: the estimator rejects a buffer smaller than width*height*4, so
    // the fixture builds a real 8x8 frame (the old fixture reused the 4x4 buffer and the guard
    // correctly rejected it, failing the whole unit-test task).
    val big = ByteArray(8 * 8 * 4)
    for (i in 0 until 8 * 8) {
      big[i * 4] = 255.toByte()       // R
      big[i * 4 + 3] = 255.toByte()   // A
    }
    val full = MaskMotionEstimator.luma(big, 8, 8, gw = 4, gh = 3)
    assertEquals(12, full.size)
    for (v in full) assertEquals(76, v.toInt() and 0xFF)
  }

  @Test
  fun aTranslationOfTheSubjectIsMeasuredWithTheDocumentedSign() {
    val prev = frame(20, 18, bgAxis = 'y')
    val cur = frame(22, 18, bgAxis = 'y')
    val d = MaskMotionEstimator.estimate(prev, cur)
    assertNotNull("a +2 cell translation must be measurable", d)
    assertEquals("horizontal displacement", 2f, d!![0], 1e-6f)
    assertEquals("no vertical displacement", 0f, d[1], 1e-6f)

    // The convention: cur(x) ~= prev(x - d). Verified directly on the fixture, so a sign flip in the
    // estimator (or in its use) cannot pass unnoticed.
    assertEquals(prev[18 * gw + 20], cur[18 * gw + 22])
  }

  @Test
  fun verticalMotionIsMeasuredOnTheRowAxis() {
    val prev = frame(20, 18, bgAxis = 'x')
    val up = frame(20, 21, bgAxis = 'x')
    val d = MaskMotionEstimator.estimate(prev, up)
    assertNotNull("a +3 row translation must be measurable", d)
    assertEquals(0f, d!![0], 1e-6f)
    assertEquals(3f, d[1], 1e-6f)
  }

  @Test
  fun noMotionIsReportedForIdenticalUnrelatedOrEmptyFrames() {
    val a = frame(20, 18)
    val still = MaskMotionEstimator.estimate(a, a)
    assertTrue("two identical frames must not report a shift: $still", still == null || (still[0] == 0f && still[1] == 0f))
    // No shift beats "do nothing" here, so the estimate must not invent one.
    val unrelated = MaskMotionEstimator.estimate(a, frame(44, 6))
    assertTrue("unrelated frames invented a shift: $unrelated", unrelated == null || (unrelated[0] == 0f && unrelated[1] == 0f))
    assertNull(MaskMotionEstimator.estimate(null, a))
    assertNull(MaskMotionEstimator.estimate(a, null))
    assertNull(MaskMotionEstimator.estimate(ByteArray(5), a))
    assertNull(MaskMotionEstimator.estimate(ByteArray(0), ByteArray(0)))
  }

  @Test
  fun aFlatFrameDoesNotJitter() {
    val flat = ByteArray(gw * gh) { 120 }
    val flat2 = ByteArray(gw * gh) { 120 }
    val d = MaskMotionEstimator.estimate(flat, flat2)
    assertTrue("a textureless frame must not report motion: $d", d == null || (d[0] == 0f && d[1] == 0f))
  }

  @Test
  fun cellsConvertToUniformUv() {
    val uv = MaskMotionEstimator.toUv(floatArrayOf(gw.toFloat(), gh.toFloat()))
    assertEquals(1f, uv[0], 1e-6f)
    assertEquals(1f, uv[1], 1e-6f)
    val half = MaskMotionEstimator.toUv(floatArrayOf(gw / 2f, gh / 2f))
    assertEquals(0.5f, half[0], 1e-6f)
    assertEquals(0.5f, half[1], 1e-6f)
    val zero = MaskMotionEstimator.toUv(floatArrayOf(0f, 0f))
    assertEquals(0f, zero[0], 1e-6f)
    assertEquals(0f, zero[1], 1e-6f)
  }

  @Test
  fun theShaderLookupLandsOnTheSubjectsPreviousPosition() {
    // End-to-end on the numbers: mask computed at t0 with the subject at cell 20, frame at t1 with
    // the subject at cell 22, one cadence interval later.
    val prev = frame(20, 18)
    val cur = frame(22, 18)
    val d = MaskMotionEstimator.estimate(prev, cur)!!
    val intervalUs = MaskAnalysisCadence.adaptiveIntervalUs(33_333L, 40_000L)
    val uvPerUs = MaskMotionEstimator.toUv(d)
    val ageUs = intervalUs
    val shiftU = (uvPerUs[0] / intervalUs) * ageUs
    val probeU = (22 + 0.5f) / gw
    // CUT_FS: maskAt(uv) = texture2D(uMask, uv - uMaskShift)
    val maskU = probeU - shiftU
    val maskCell = (maskU * gw).toInt()
    assertEquals("the mask must be sampled at the subject's OLD cell", 20, maskCell)
    // And the opposite sign would land elsewhere, so this assertion really tests the direction.
    val wrongCell = ((probeU + shiftU) * gw).toInt()
    assertTrue("the fixture cannot distinguish the two signs", wrongCell != 20)
  }
}
