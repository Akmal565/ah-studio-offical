package com.example.engine.ai.cutout

/**
 * Temporal propagation for the preview matte: a tiny, bounded global-motion estimator that keeps the
 * mask's edges on a moving subject BETWEEN segmentations.
 *
 * The segmenter runs at an adaptive rate (see [MaskAnalysisCadence.adaptiveIntervalUs]), so on a
 * fast-moving subject the mask that is on screen was computed for an earlier frame. Re-running the
 * model for every frame is not possible on the preview's budget, so the mask is *reprojected*: the
 * displacement between the two most recent analysed frames is estimated here (normalised cross
 * correlation is overkill for a matte - a mean-absolute-difference block search is enough and costs
 * ~100k byte comparisons) and the compositor offsets its mask lookups by that displacement,
 * extrapolated over the mask's age.
 *
 * What this is NOT: it is not per-frame segmentation, it is not a learned optical-flow field, and it
 * cannot follow a subject that deforms, rotates, scales or occludes between analyses. Translation
 * only, clamped, and it is switched off for the export (which segments every frame anyway).
 *
 * Pure Kotlin (no Android APIs) so the JVM harness and the Python verifier can execute it.
 */
object MaskMotionEstimator {

  /** Analysis grid: 64x36 stays under one cache line per row and is 1/36 of a 384x216 readback. */
  const val GRID_W = 64
  const val GRID_H = 36

  /** Search radius on the grid, in cells. 3 cells of a 64-wide grid is ~4.7% of the frame width. */
  const val SEARCH = 3

  /**
   * Luma grid of an RGBA readback (rows in the SAME order as the buffer: GL bottom-up).
   *
   * Box-averages each cell so a single noisy pixel cannot bias the match.
   */
  fun luma(rgba: ByteArray, width: Int, height: Int, gw: Int = GRID_W, gh: Int = GRID_H): ByteArray {
    if (width <= 0 || height <= 0 || gw <= 0 || gh <= 0) return ByteArray(0)
    if (rgba.size < width * height * 4) return ByteArray(0)
    val out = ByteArray(gw * gh)
    val cellW = width.toFloat() / gw
    val cellH = height.toFloat() / gh
    for (gy in 0 until gh) {
      val y0 = (gy * cellH).toInt().coerceIn(0, height - 1)
      val y1 = ((gy + 1) * cellH).toInt().coerceIn(y0 + 1, height)
      for (gx in 0 until gw) {
        val x0 = (gx * cellW).toInt().coerceIn(0, width - 1)
        val x1 = ((gx + 1) * cellW).toInt().coerceIn(x0 + 1, width)
        var sum = 0
        var n = 0
        for (y in y0 until y1) {
          var idx = (y * width + x0) * 4
          for (x in x0 until x1) {
            // Integer luma (0.299 R + 0.587 G + 0.114 B), kept in 8 bits like the mask.
            sum += (rgba[idx].toInt() and 0xFF) * 77 +
              (rgba[idx + 1].toInt() and 0xFF) * 150 +
              (rgba[idx + 2].toInt() and 0xFF) * 29
            n++
            idx += 4
          }
        }
        out[gy * gw + gx] = if (n == 0) 0 else ((sum / n) shr 8).coerceIn(0, 255).toByte()
      }
    }
    return out
  }

  /**
   * Displacement of the CONTENT between [prev] and [cur] in grid cells: `[dx, dy]` such that
   * `cur(x, y) ~= prev(x - dx, y - dy)`, i.e. the subject moved by (+dx, +dy).
   *
   * Returns null when nothing can be estimated (size mismatch, empty grid) or when the best match is
   * not clearly better than "no motion" - a flat or pure-noise pair must not invent a shift.
   */
  fun estimate(prev: ByteArray?, cur: ByteArray?, gw: Int = GRID_W, gh: Int = GRID_H): FloatArray? {
    if (prev == null || cur == null) return null
    if (prev.size != gw * gh || cur.size != gw * gh || prev.isEmpty()) return null
    val margin = 1
    val zeroCost = cost(prev, cur, 0, 0, gw, gh, margin)
    var best = zeroCost
    var bestDx = 0
    var bestDy = 0
    for (dy in -SEARCH..SEARCH) {
      for (dx in -SEARCH..SEARCH) {
        if (dx == 0 && dy == 0) continue
        val c = cost(prev, cur, dx, dy, gw, gh, margin)
        if (c < best) {
          best = c
          bestDx = dx
          bestDy = dy
        }
      }
    }
    if (bestDx == 0 && bestDy == 0) return floatArrayOf(0f, 0f)
    // Require the winning shift to be meaningfully better than standing still, otherwise a static
    // or textureless frame would jitter the mask around.
    if (zeroCost <= 0 || best > zeroCost * (1f - MIN_IMPROVEMENT)) return null
    return floatArrayOf(bestDx.toFloat(), bestDy.toFloat())
  }

  /** Grid-cell displacement -> normalised uv displacement (used per microsecond by the stage). */
  fun toUv(shiftCells: FloatArray, gw: Int = GRID_W, gh: Int = GRID_H): FloatArray =
    floatArrayOf(shiftCells[0] / gw.coerceAtLeast(1), shiftCells[1] / gh.coerceAtLeast(1))

  /** Mean absolute difference between [cur] and [prev] shifted by (dx, dy), over the overlap. */
  private fun cost(
    prev: ByteArray,
    cur: ByteArray,
    dx: Int,
    dy: Int,
    gw: Int,
    gh: Int,
    margin: Int,
  ): Int {
    var sum = 0
    var n = 0
    val y0 = margin.coerceAtLeast(if (dy > 0) dy else 0)
    val y1 = (gh - margin).coerceAtMost(gh + (if (dy < 0) dy else 0))
    val x0 = margin.coerceAtLeast(if (dx > 0) dx else 0)
    val x1 = (gw - margin).coerceAtMost(gw + (if (dx < 0) dx else 0))
    if (x1 <= x0 || y1 <= y0) return Int.MAX_VALUE
    for (y in y0 until y1) {
      for (x in x0 until x1) {
        val a = cur[y * gw + x].toInt() and 0xFF
        val b = prev[(y - dy) * gw + (x - dx)].toInt() and 0xFF
        sum += if (a > b) a - b else b - a
        n++
      }
    }
    return if (n == 0) Int.MAX_VALUE else sum / n
  }

  /** The best shift must cut the mean error by at least this fraction to be trusted. */
  const val MIN_IMPROVEMENT = 0.15f
}
