package com.example.engine.ai.cutout

import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Finds the background colour of a picture that has one: the plain white behind a product photo, the
 * green of a chroma screen, the flat colour behind a logo or a line of text.
 *
 * ## Why this is a real algorithm and not a guess
 *
 * The estimate is a **border histogram**: every pixel of the outer ring is quantised to 5 bits per
 * channel, the most populated bucket wins, and the reported colour is the exact mean of the pixels
 * that fell into that bucket. That is deterministic, needs no model, and is exactly the statistic a
 * plain background satisfies - the background touches the border on all four sides while a subject
 * usually touches it on at most one or two.
 *
 * It is deliberately conservative:
 *
 *  - a ring that is not dominated by ONE colour (a photo whose background is a gradient, a scene, a
 *    wall with shadows) returns `null` instead of a colour that would eat the subject. The caller
 *    then keeps its previous key and the panel tells the user to pick one;
 *  - a picture whose border is mostly transparent (a PNG sticker on a transparent canvas) returns
 *    `null` - there is no background colour to remove, and the alpha channel is already the matte.
 *
 * Pure Kotlin: the JVM tests drive it with synthetic pictures and the verifier mirrors the maths.
 */
object ColorKeyDetector {

  /** Outermost fraction of each side that makes up the sampling ring. */
  const val RING_FRACTION = 0.06f

  /** Minimum share of the ring the winning bucket must hold to be trusted. */
  const val MIN_DOMINANCE = 0.55f

  /** How many pixels a bucket needs before it can win (a 3-pixel "majority" is noise). */
  const val MIN_BUCKET_PIXELS = 24

  /** 5 bits per channel: coarse enough to group JPEG noise, fine enough to separate colours. */
  private const val QUANT_BITS = 5
  private const val QUANT_LEVELS = 1 shl QUANT_BITS

  /**
   * The background colour of [argb] (top-down rows, `width * height` pixels) or null when the border
   * does not belong to one dominant colour.
   */
  fun detectBackgroundColour(argb: IntArray, width: Int, height: Int): Int? {
    if (argb.size < width * height || width < 4 || height < 4) return null
    val ring = borderPixels(argb, width, height)
    if (ring.size < MIN_BUCKET_PIXELS) return null

    val counts = HashMap<Int, Int>()
    val sums = HashMap<Int, LongArray>()
    var opaque = 0
    for (p in ring) {
      val a = (p ushr 24) and 0xFF
      if (a < 32) continue
      opaque++
      val bucket = bucketOf(p)
      counts[bucket] = (counts[bucket] ?: 0) + 1
      val acc = sums.getOrPut(bucket) { LongArray(3) }
      acc[0] += (p ushr 16) and 0xFF
      acc[1] += (p ushr 8) and 0xFF
      acc[2] += p and 0xFF
    }
    if (opaque < MIN_BUCKET_PIXELS) return null
    // A border that is mostly transparent is an alpha-matte picture, not a colour-key one.
    if (opaque < ring.size * 0.5f) return null

    var bestBucket = -1
    var bestCount = 0
    for ((bucket, count) in counts) {
      if (count > bestCount) {
        bestCount = count
        bestBucket = bucket
      }
    }
    if (bestBucket < 0 || bestCount < MIN_BUCKET_PIXELS) return null
    if (bestCount < opaque * MIN_DOMINANCE) return null

    val acc = sums[bestBucket] ?: return null
    val n = bestCount.toLong()
    val r = (acc[0] / n).toInt().coerceIn(0, 255)
    val g = (acc[1] / n).toInt().coerceIn(0, 255)
    val b = (acc[2] / n).toInt().coerceIn(0, 255)
    return ((0xFFL shl 24) or (r.toLong() shl 16) or (g.toLong() shl 8) or b.toLong()).toInt()
  }

  /**
   * The sampling ring: the outermost [RING_FRACTION] of every side. Row-major, top-down, exactly the
   * orientation of a decoded bitmap and of the matte the renderer stores.
   */
  fun borderPixels(argb: IntArray, width: Int, height: Int): IntArray {
    val band = bandOf(width, height)
    val out = IntArray(width * height)
    var n = 0
    for (y in 0 until height) {
      val inBand = y < band || y >= height - band
      val row = y * width
      for (x in 0 until width) {
        if (inBand || x < band || x >= width - band) {
          out[n++] = argb[row + x]
        }
      }
    }
    return out.copyOf(n)
  }

  /** Ring thickness in pixels: at least 1, never more than a tenth of the short side. */
  fun bandOf(width: Int, height: Int): Int {
    val short = minOf(width, height)
    return (short * RING_FRACTION).toInt().coerceIn(1, (short / 10).coerceAtLeast(1))
  }

  private fun bucketOf(argb: Int): Int {
    val r = ((argb ushr 16) and 0xFF) shr (8 - QUANT_BITS)
    val g = ((argb ushr 8) and 0xFF) shr (8 - QUANT_BITS)
    val b = (argb and 0xFF) shr (8 - QUANT_BITS)
    return (r * QUANT_LEVELS + g) * QUANT_LEVELS + b
  }

  /**
   * Confidence that two colours are "the same background", 0..1, used by the panel to explain an
   * unusable detection and by the tests to pin the tolerance semantics.
   */
  fun similarity(argb0: Int, argb1: Int): Float {
    val dr = ((argb0 ushr 16) and 0xFF) - ((argb1 ushr 16) and 0xFF)
    val dg = ((argb0 ushr 8) and 0xFF) - ((argb1 ushr 8) and 0xFF)
    val db = (argb0 and 0xFF) - (argb1 and 0xFF)
    val d = sqrt((dr * dr + dg * dg + db * db).toDouble()).toFloat() / 441.7f
    return (1f - d).coerceIn(0f, 1f)
  }
}
