package com.example.engine.ai.cutout

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Brings a STILL IMAGE's persistent matte into the space the cutout shader samples.
 *
 * ## Why this is needed at all
 *
 * The live pipeline analyses whatever texture the clip currently occupies, so its mask already
 * lives in the viewport's UV space and the shader can sample it directly. A clip-level matte is
 * computed once from the SOURCE picture (that is what makes it independent of the playhead), and a
 * still image is usually NOT drawn full-bleed: `processMainVideoTo2D` fits it into the frame,
 * applies the clip's crop scale, keyframed position/scale/rotation and mirroring, and the region
 * outside the picture is transparent black.
 *
 * Sampling that source-space matte with viewport UVs would therefore slide the silhouette off the
 * displayed picture whenever the image does not exactly fill the frame, which is the "mask from
 * another frame" defect in a new costume. Instead the pass builds a **placeholder canvas**: it
 * writes `sourceRGBA(pictureUV) * mask(pictureUV)` into a viewport-sized FBO using the very same
 * `mvp * invFit * mirror` quad the compositor used for the clip, then feeds that canvas to the one
 * and only cut shader. The shader maths, the matte refinement, the brush, the background
 * compositing, the premultiply contract and the GL state handling are all unchanged — only the
 * source of the mask moved from "per frame, viewport space" to "per clip, source space".
 *
 * Everything here is pure arithmetic over 4x4 column-major matrices (Android's `Matrix` layout) so
 * a plain JVM test can prove the placeholder lands on exactly the pixels the clip drew.
 */
object ClipCutoutCanvas {

  /** Column-major 4x4 with the picture filling the quad: maps NDC quad space to texture UV. */
  private val IDENTITY_FIT = FloatArray(16).also { m ->
    m[0] = 1f; m[5] = 1f; m[10] = 1f; m[15] = 1f
  }

  /**
   * `invFit` maps a quad corner to the picture's own UV, for the fit the compositor applied.
   *
   * The compositor draws the clip quad with `scaleM(±screenFitX, ±screenFitY)`, i.e. quad `x`
   * spans `-screenFitX .. +screenFitX` in NDC. A picture UV of `u` must land on quad
   * `x = (2u - 1) * screenFit`, so the texture matrix is `u * 2 * screenFit - screenFit`:
   * scale `2 * screenFit` and bias `-screenFit`.
   *
   * @param fitX the on-screen half-extent the compositor used on x (0..1), negative when mirrored
   * @param fitY the on-screen half-extent on y, negative when mirrored
   */
  fun pictureFitMatrix(fitX: Float, fitY: Float): FloatArray {
    val sx = fitX.takeIf { it.isFinite() && abs(it) > 1e-5f } ?: 1f
    val sy = fitY.takeIf { it.isFinite() && abs(it) > 1e-5f } ?: 1f
    val m = FloatArray(16)
    m[0] = 2f * sx
    m[5] = 2f * sy
    m[10] = 1f
    m[15] = 1f
    m[12] = -sx
    m[13] = -sy
    return m
  }

  /**
   * The UV transform of the placeholder canvas: `quad = mvp * pictureFit`, where `mvp` is the
   * matrix the compositor used for the clip (already including user scale, keyframe transform,
   * rotation, offsets, mirroring and 3D animation).
   */
  fun canvasTexMatrix(mvp: FloatArray?, fitX: Float, fitY: Float): FloatArray {
    val fit = pictureFitMatrix(fitX, fitY)
    val base = mvp?.takeIf { it.size >= 16 } ?: IDENTITY_FIT
    return multiply(base, fit)
  }

  /**
   * Texture-space rect (`u0, v0, u1, v1`) the picture occupies, for diagnostics. Ordered, finite and
   * non-degenerate for every input, so a caller can never divide by a zero extent.
   *
   * NOTE: this is a diagnostics helper, not the placement. Real placement is
   * [ClipCutoutMasks.placementOf], because a rect cannot express a rotated or transposed picture.
   */
  fun pictureRect(texMatrix: FloatArray): FloatArray {
    if (texMatrix.size < 16) return floatArrayOf(0f, 0f, 1f, 1f)
    val xs = floatArrayOf(texMatrix[12], texMatrix[0] + texMatrix[12])
    val ys = floatArrayOf(texMatrix[13], texMatrix[5] + texMatrix[13])
    val u0 = min(xs[0], xs[1]); val u1 = max(xs[0], xs[1])
    val v0 = min(ys[0], ys[1]); val v1 = max(ys[0], ys[1])
    if (!u0.isFinite() || !v0.isFinite() || !u1.isFinite() || !v1.isFinite()) {
      return floatArrayOf(0f, 0f, 1f, 1f)
    }
    val du = (u1 - u0).let { if (it < 1e-4f) 1e-4f else it }
    val dv = (v1 - v0).let { if (it < 1e-4f) 1e-4f else it }
    return floatArrayOf(u0, v0, u0 + du, v0 + dv)
  }

  /**
   * 4x4 `a * b`, column-major, Android `Matrix` convention (`Matrix.multiplyMM(result, 0, a, 0,
   * b, 0)` computes `a * b`). Written out so the JVM test does not need Android's Matrix.
   */
  fun multiply(a: FloatArray, b: FloatArray): FloatArray {
    val out = FloatArray(16)
    for (col in 0 until 4) {
      for (row in 0 until 4) {
        var sum = 0f
        for (k in 0 until 4) sum += a[k * 4 + row] * b[col * 4 + k]
        out[col * 4 + row] = sum
      }
    }
    return out
  }

  /** Transforms one homogeneous point by [m] (column-major). Used by the tests and diagnostics. */
  fun transform(m: FloatArray, x: Float, y: Float): FloatArray {
    val tx = m[0] * x + m[4] * y + m[12]
    val ty = m[1] * x + m[5] * y + m[13]
    val tw = m[3] * x + m[7] * y + m[15]
    val w = if (abs(tw) < 1e-6f) 1f else tw
    return floatArrayOf(tx / w, ty / w)
  }

  /** Inverse of a 4x4 built from an affine 2D transform, or null when it is singular. */
  fun inverseAffine(m: FloatArray): FloatArray? {
    val a = m[0]; val b = m[4]; val tx = m[12]
    val c = m[1]; val d = m[5]; val ty = m[13]
    val det = a * d - b * c
    if (!det.isFinite() || abs(det) < 1e-9f) return null
    val out = FloatArray(16)
    out[0] = d / det
    out[4] = -b / det
    out[1] = -c / det
    out[5] = a / det
    out[12] = -(out[0] * tx + out[4] * ty)
    out[13] = -(out[1] * tx + out[5] * ty)
    out[10] = 1f
    out[15] = 1f
    return out
  }

  /**
   * Size of the placeholder canvas: the export / preview viewport, capped so an 8K project cannot
   * allocate a 33 Mpx FBO per cut-out clip. The canvas is only a carrier for a 384 px matte, so a
   * cap far above the matte resolution loses nothing.
   */
  fun canvasSize(width: Int, height: Int, maxLongSide: Int = 2048): Pair<Int, Int> {
    if (width <= 0 || height <= 0) return Pair(1, 1)
    val longSide = max(width, height)
    if (longSide <= maxLongSide) return Pair(width, height)
    val s = maxLongSide.toFloat() / longSide
    return Pair(max(1, (width * s).toInt()), max(1, (height * s).toInt()))
  }
}
