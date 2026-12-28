package com.example.engine.retouch.skin

import com.example.engine.retouch.video.SkinPlan

/**
 * CPU reference implementation of the skin frequency-separation pass (SKIN_FS v3).
 *
 * This is the JVM-side CONTRACT of the GPU shader - the same decomposition, the same response
 * curves, the same constants - so the preset visibility/monotonicity/identity properties are
 * unit-lockable without a GL context (SkinRetouchReferenceTest), exactly like ChromaKeyMath
 * mirrors CHROMA_KEY_GLSL. The GPU RetouchStage remains the production path; the GPU
 * instrumented tests (SkinRetouchGpuPixelDiffInstrumentedTest + the device-scale case) prove
 * the real driver, this reference locks the MATH.
 *
 * Parity notes:
 *  - sampling is nearest-neighbour with clamp-to-edge (GPU uses bilinear; the LF/hf band
 *    energies are statistically identical, which is what the floors assert);
 *  - the broad LF reference here is computed at full resolution (GPU stores it in a half-res
 *    FBO and samples with LINEAR - same UV space, same reach);
 *  - every constant below must be changed TOGETHER with RetouchShaders.SKIN_FS.
 */
class SkinRetouchReference(
  private val width: Int,
  private val height: Int,
  rgba: ByteArray,
  private val faceTexelX: Float,
  private val faceTexelY: Float,
) {

  /** Frame bands precomputed once (they depend only on src + face scale, not on the plan). */
  private val src: Array<FloatArray> = Array(width * height) { FloatArray(3) }
  private val blurS: Array<FloatArray> = Array(width * height) { FloatArray(3) }
  private val blurL: Array<FloatArray> = Array(width * height) { FloatArray(3) }
  private val hfMidMag: FloatArray = FloatArray(width * height)
  private val hfFineMag: FloatArray = FloatArray(width * height)
  private val hfAllMag: FloatArray = FloatArray(width * height)

  init {
    require(rgba.size == width * height * 4) { "rgba must be width*height*4" }
    for (i in 0 until width * height) {
      src[i][0] = (rgba[i * 4].toInt() and 0xFF) / 255f
      src[i][1] = (rgba[i * 4 + 1].toInt() and 0xFF) / 255f
      src[i][2] = (rgba[i * 4 + 2].toInt() and 0xFF) / 255f
    }
    computeBands()
  }

  // ------------------------------------------------------------------ sampling

  private fun sample(img: Array<FloatArray>, px: Float, py: Float, out: FloatArray) {
    val x = (px.toInt()).coerceIn(0, width - 1)
    val y = (py.toInt()).coerceIn(0, height - 1)
    val o = y * width + x
    out[0] = img[o][0]; out[1] = img[o][1]; out[2] = img[o][2]
  }

  /** Pore-scale 5-tap box: radius = max(1% face width, 1.25 texels), per axis. */
  private fun blurSmall(img: Array<FloatArray>, out: Array<FloatArray>, oxPx: Float = 0f, oyPx: Float = 0f) {
    val rx = maxOf(faceTexelX * 0.010f, 1.25f / width) * width + oxPx
    val ry = maxOf(faceTexelY * 0.010f, 1.25f / height) * height + oyPx
    val c = FloatArray(3)
    for (y in 0 until height) for (x in 0 until width) {
      var r = 0f; var g = 0f; var b = 0f
      sample(img, x + 0.5f + oxPx, y + 0.5f + oyPx, c); r += c[0]; g += c[1]; b += c[2]
      sample(img, x + 0.5f + oxPx + rx, y + 0.5f + oyPx, c); r += c[0]; g += c[1]; b += c[2]
      sample(img, x + 0.5f + oxPx - rx, y + 0.5f + oyPx, c); r += c[0]; g += c[1]; b += c[2]
      sample(img, x + 0.5f + oxPx, y + 0.5f + oyPx + ry, c); r += c[0]; g += c[1]; b += c[2]
      sample(img, x + 0.5f + oxPx, y + 0.5f + oyPx - ry, c); r += c[0]; g += c[1]; b += c[2]
      out[y * width + x][0] = r / 5f; out[y * width + x][1] = g / 5f; out[y * width + x][2] = b / 5f
    }
  }

  /** 9-tap separable gaussian (the GPU's BLUR_FS H+V), reach = faceTexel * LF_FRACTION. */
  private fun separableGauss(): Array<FloatArray> {
    val stepX = faceTexelX * LF_RADIUS_FRACTION / LF_TAPS * width
    val stepY = faceTexelY * LF_RADIUS_FRACTION / LF_TAPS * height
    val tmp = Array(width * height) { FloatArray(3) }
    val out = Array(width * height) { FloatArray(3) }
    val c = FloatArray(3)
    for (y in 0 until height) for (x in 0 until width) {
      var r = 0f; var g = 0f; var b = 0f
      for ((wgt, o) in GAUSS) {
        sample(src, x + 0.5f + stepX * o, y + 0.5f, c)
        r += wgt * c[0]; g += wgt * c[1]; b += wgt * c[2]
        if (o != 0) {
          sample(src, x + 0.5f - stepX * o, y + 0.5f, c)
          r += wgt * c[0]; g += wgt * c[1]; b += wgt * c[2]
        }
      }
      tmp[y * width + x][0] = r; tmp[y * width + x][1] = g; tmp[y * width + x][2] = b
    }
    for (y in 0 until height) for (x in 0 until width) {
      var r = 0f; var g = 0f; var b = 0f
      for ((wgt, o) in GAUSS) {
        sample(tmp, x + 0.5f, y + 0.5f + stepY * o, c)
        r += wgt * c[0]; g += wgt * c[1]; b += wgt * c[2]
        if (o != 0) {
          sample(tmp, x + 0.5f, y + 0.5f - stepY * o, c)
          r += wgt * c[0]; g += wgt * c[1]; b += wgt * c[2]
        }
      }
      out[y * width + x][0] = r; out[y * width + x][1] = g; out[y * width + x][2] = b
    }
    return out
  }

  private fun computeBands() {
    separableGauss().let { for (i in blurL.indices) { blurL[i][0] = it[i][0]; blurL[i][1] = it[i][1]; blurL[i][2] = it[i][2] } }
    blurSmall(src, blurS)
    for (i in 0 until width * height) {
      val mx0 = blurS[i][0] - blurL[i][0]; val my0 = blurS[i][1] - blurL[i][1]; val mz0 = blurS[i][2] - blurL[i][2]
      val fx0 = src[i][0] - blurS[i][0]; val fy0 = src[i][1] - blurS[i][1]; val fz0 = src[i][2] - blurS[i][2]
      hfMidMag[i] = kotlin.math.sqrt(mx0 * mx0 + my0 * my0 + mz0 * mz0)
      hfFineMag[i] = kotlin.math.sqrt(fx0 * fx0 + fy0 * fy0 + fz0 * fz0)
      hfAllMag[i] = kotlin.math.sqrt(
        (mx0 + fx0) * (mx0 + fx0) + (my0 + fy0) * (my0 + fy0) + (mz0 + fz0) * (mz0 + fz0),
      )
    }
  }

  // ------------------------------------------------------------------ the pass

  /**
   * Runs the skin pass for one plan. [skinMask]/[underEyeMask] are per-pixel 0..1 in the same
   * top-down order as the baked mask channels (tex1.R / tex1.A); [brushMask] mirrors the
   * uploaded brush texture (null = uUseBrush 0).
   */
  /**
   * CPU mirror of SKIN_FS `skinLookGrade()` - the SKIN LOOK PRESET grade.
   *
   * THIS FUNCTION WAS MISSING and that omission is why the preset system looked healthy on
   * paper while doing nothing on a device: the JVM harness / parity probes compared against a
   * reference that had no grade term at all, so "preset produces the expected delta" could
   * never be asserted. Every constant below is a literal copy of the shader block - change
   * them together or verify_effect_shaders.py's parity checks will drift.
   */
  private fun skinLookGrade(c: FloatArray, skinW: Float, plan: SkinPlan): FloatArray {
    val out = floatArrayOf(c[0], c[1], c[2])
    if (plan.lookAmount <= 0.001f || skinW <= 0.001f) return out
    // Exposure in stops, gated to 60% strength (mirrors SKIN_FS 2026-12-28: a full-strength EV
    // shift over the uniform mask interior read as a flat veil on top of the tone grade).
    val ev = exp2(clamp(plan.toneExposure, -1f, 1f) * 0.6f)
    out[0] *= ev; out[1] *= ev; out[2] *= ev
    // Contrast around mid-grey.
    val k = clamp(1f + plan.toneContrast * 0.85f, 0.1f, 2f)
    for (i in 0..2) out[i] = 0.5f + (out[i] - 0.5f) * k
    // Saturation around the pixel's own luma.
    val gLuma = LUMA_R * out[0] + LUMA_G * out[1] + LUMA_B * out[2]
    val sat = clamp(1f + plan.toneSaturation, 0f, 2.2f)
    for (i in 0..2) out[i] = gLuma + (out[i] - gLuma) * sat
    // Warmth + user temperature (additive, bounded), highlight-protected: mirrors SKIN_FS -
    // the amber shift tapers to 55% strength across the top of the skin's luma range so
    // specular highlights never pick up the full amber cast (natural-skin fix 2026-11-24).
    val warm = clamp(plan.toneWarmth + plan.toneTemperature, -1f, 1f)
    val warmScale = 1f - smoothStep(0.72f, 0.97f, gLuma) * 0.45f
    out[0] += 0.055f * warm * warmScale; out[1] += 0.016f * warm * warmScale; out[2] += -0.048f * warm * warmScale
    // Tint: green <-> magenta (+ = magenta).
    val tint = clamp(plan.toneTint, -1f, 1f)
    out[0] += 0.026f * tint; out[1] += -0.042f * tint; out[2] += 0.026f * tint
    // Skin tone: chroma richness + hue warmth, luma preserved.
    val toneW = clamp(plan.toneSkinTone, -1f, 1f)
    val tLuma = LUMA_R * out[0] + LUMA_G * out[1] + LUMA_B * out[2]
    val richness = 1f + toneW * 0.22f
    for (i in 0..2) out[i] = tLuma + (out[i] - tLuma) * richness
    val toneWgt = toneW * (1f - smoothStep(0.75f, 0.98f, tLuma))
    out[0] += 0.030f * toneWgt; out[1] += 0.011f * toneWgt; out[2] += -0.024f * toneWgt
    // Skin brightness: highlight-protected lift.
    val lift = clamp(plan.toneBrightness, 0f, 1f) * 0.16f * (1f - smoothStep(0.70f, 0.97f, tLuma))
    for (i in 0..2) out[i] += lift
    for (i in 0..2) out[i] = clamp(out[i], 0f, 1f)
    // cross-fade src -> graded by skin mask * intensity
    val w = clamp(skinW * plan.lookAmount, 0f, 1f)
    for (i in 0..2) out[i] = c[i] + (out[i] - c[i]) * w
    return out
  }

  private fun exp2(v: Float): Float = Math.pow(2.0, v.toDouble()).toFloat()

  fun apply(
    skinMask: FloatArray,
    underEyeMask: FloatArray,
    brushMask: FloatArray?,
    plan: SkinPlan,
    master: Float = 1f,
    feather: Float = 0.65f,
  ): ByteArray {
    val out = ByteArray(width * height * 4)
    val useBrush = brushMask != null && plan.localized > 0f
    for (i in 0 until width * height) {
      val edgeLow = clamp(0.14f - feather * 0.10f, 0.02f, 0.30f)
      val edgeHigh = clamp(0.76f + feather * 0.14f, 0.55f, 0.95f)
      val skin = smoothStep(edgeLow, edgeHigh, skinMask[i]) * master
      val brush = (brushMask?.get(i) ?: 0f) * if (useBrush) 1f else 0f
      val zone = maxOf(skin, brush * plan.localized)
      val px = i * 4
      if (zone < 0.004f) {
        out[px] = byteOf(src[i][0]); out[px + 1] = byteOf(src[i][1]); out[px + 2] = byteOf(src[i][2]); out[px + 3] = 0xFF.toByte()
        continue
      }

      // uSmooth exactly as the GPU pipeline computes it: SkinUniforms.floats master-scales and
      // clamps to 0.92 BEFORE the shader sees it (2026-12-28 natural-skin fix - unclamped
      // master*2 annihilated the fine band). The reference mirrors the uniform, not the plan.
      val uSmooth = clamp(plan.smooth * master, 0f, 0.92f)
      var mid = 1f - uSmooth
      mid -= plan.adaptive * uSmooth * (1f - clamp(hfAllMag[i] * 7f, 0.12f, 1f)) * 0.6f
      mid = maxOf(mid, 0f)
      if (plan.blemish > 0f) {
        val ratio = hfMidMag[i] / maxOf(hfFineMag[i], 0.02f)
        val redness = src[i][0] - (src[i][1] + src[i][2]) * 0.5f
        val blem = smoothStep(0.85f, 1.4f, ratio) * smoothStep(0.02f, 0.08f, redness)
        mid *= 1f - plan.blemish * blem
      }
      var fine = maxOf(mid, 1f - uSmooth * (1f - plan.poreKeep * 0.65f) * 0.55f)
      fine = maxOf(fine, plan.poreKeep * 0.35f)
      // Natural-skin floor (2026-12-28, mirrors SKIN_FS): no parameter combination may flatten
      // the skin to a colour plate - the fine band keeps an unconditional texture floor.
      fine = maxOf(fine, 0.18f)
      if (plan.wrinkle > 0f) {
        val wrx = maxOf(faceTexelX * 0.012f, 2f / width) * width
        val wry = maxOf(faceTexelY * 0.012f, 2f / height) * height
        val bx = (i % width).toFloat() + 0.5f; val by = (i / width).toFloat() + 0.5f
        val sx = FloatArray(3); sample(blurS, bx + wrx, by, sx)
        val sy = FloatArray(3); sample(blurS, bx, by + wry, sy)
        val hfDx = len3(src[i][0] - sx[0], src[i][1] - sx[1], src[i][2] - sx[2])
        val hfDy = len3(src[i][0] - sy[0], src[i][1] - sy[1], src[i][2] - sy[2])
        val aniso = clamp(kotlin.math.abs(hfDx - hfDy) * 10f, 0f, 1f)
        mid *= 1f - plan.wrinkle * aniso * 0.85f
        fine *= 1f - plan.wrinkle * aniso * 0.45f
      }
      var redBlob = 0f
      if (plan.acne > 0f) {
        val redness2 = src[i][0] - (src[i][1] + src[i][2]) * 0.5f
        redBlob = smoothStep(0.05f, 0.16f, redness2) * smoothStep(0.04f, 0.18f, hfAllMag[i])
        mid *= 1f - plan.acne * 0.5f * redBlob
      }
      mid = mid * (1f - plan.highFreq * 0.5f) + plan.highFreq * 0.5f
      mid = clamp(mid + plan.textureRestore * 0.25f, 0f, 1f)
      mid *= 1f - plan.natural * 0.45f
      fine *= 1f - plan.natural * 0.45f

      // LF layer + acne desaturation
      var lr = blurL[i][0]; var lg = blurL[i][1]; var lb = blurL[i][2]
      if (plan.acne > 0f) {
        val w = clamp(plan.acne * redBlob * 0.75f, 0f, 1f)
        val lfLuma = LUMA_R * lr + LUMA_G * lg + LUMA_B * lb
        lr += (lfLuma - lr) * w; lg += (lfLuma - lg) * w; lb += (lfLuma - lb) * w
      }

      // recombined HF (mid + fine bands with their keep factors)
      var hr = (blurS[i][0] - blurL[i][0]) * mid + (src[i][0] - blurS[i][0]) * fine
      var hg = (blurS[i][1] - blurL[i][1]) * mid + (src[i][1] - blurS[i][1]) * fine
      var hb = (blurS[i][2] - blurL[i][2]) * mid + (src[i][2] - blurS[i][2]) * fine
      if (plan.toneEven > 0f) {
        // Natural-skin fix (2026-12-28, mirrors SKIN_FS): the HF chroma deviation is scaled
        // DOWN toward the local chroma - which the LF layer (blurL) already carries exactly
        // once - so the total skin chroma is never doubled (the solid-color flood).
        val w = clamp(plan.toneEven * 0.85f, 0f, 0.95f)
        val hfLuma = LUMA_R * hr + LUMA_G * hg + LUMA_B * hb
        hr = hfLuma + (hr - hfLuma) * (1f - w)
        hg = hfLuma + (hg - hfLuma) * (1f - w)
        hb = hfLuma + (hb - hfLuma) * (1f - w)
      }

      var or_ = lr + hr; var og = lg + hg; var ob = lb + hb
      val luma = LUMA_R * src[i][0] + LUMA_G * src[i][1] + LUMA_B * src[i][2]
      if (plan.lowFreq > 0.001f) {
        val lfMean = LUMA_R * blurL[i][0] + LUMA_G * blurL[i][1] + LUMA_B * blurL[i][2]
        val d = (lfMean - luma) * clamp(plan.lowFreq, 0f, 1f) * 0.5f
        or_ += d; og += d; ob += d
      }
      if (plan.darkCircle > 0f) {
        val under = underEyeMask[i]
        val deLift = clamp(plan.darkCircle * under + plan.darkCircle * brush * 0.5f, 0f, 1f)
        val broadLuma = LUMA_R * blurL[i][0] + LUMA_G * blurL[i][1] + LUMA_B * blurL[i][2]
        val deficit = maxOf(0f, broadLuma - luma)
        val lift = minOf(deficit * 0.85f, 0.14f)
        // Mirrors SKIN_FS's adaptive lift tint: the LOCAL LF skin chroma (blurL normalized to
        // its own luma) instead of a fixed peach, so the correction adopts the person's actual
        // skin colour on every tone (natural-skin fix 2026-11-24).
        val inv = 1f / maxOf(broadLuma, 0.06f)
        or_ += blurL[i][0] * inv * lift * deLift
        og += blurL[i][1] * inv * lift * deLift
        ob += blurL[i][2] * inv * lift * deLift
      }
      // detail recovery + natural mid-frequency reinjection + localized lift
      val dA = plan.detail * 1.4f * skin
      or_ += ((src[i][0] - blurS[i][0]) + (blurS[i][0] - blurL[i][0])) * dA
      og += ((src[i][1] - blurS[i][1]) + (blurS[i][1] - blurL[i][1])) * dA
      ob += ((src[i][2] - blurS[i][2]) + (blurS[i][2] - blurL[i][2])) * dA
      if (plan.natural > 0f) {
        val nA = plan.natural * 0.12f * skin
        or_ += (src[i][0] - blurL[i][0]) * nA
        og += (src[i][1] - blurL[i][1]) * nA
        ob += (src[i][2] - blurL[i][2]) * nA
      }
      if (plan.localized > 0f && useBrush) {
        val a = 0.028f * plan.localized * brush * (1f - smoothStep(0.2f, 0.5f, luma)) * 2f
        or_ += a; og += a; ob += a
      }

      // Skin-look preset grade, cross-faded on the (un-graded) retouched colour by the same
      // skin weight the shader uses, then blended onto the frame by `zone`. Mirrors
      // SKIN_FS: outColor = skinLookGrade(outColor, skin); mix(src, outColor, zone).
      val graded = skinLookGrade(floatArrayOf(or_, og, ob), skin, plan)
      val z = clamp(zone, 0f, 1f)
      out[px] = byteOf(src[i][0] + (graded[0] - src[i][0]) * z)
      out[px + 1] = byteOf(src[i][1] + (graded[1] - src[i][1]) * z)
      out[px + 2] = byteOf(src[i][2] + (graded[2] - src[i][2]) * z)
      out[px + 3] = 0xFF.toByte()
    }
    return out
  }

  companion object {
    private const val LF_RADIUS_FRACTION = 0.055f
    private const val LF_TAPS = 4f
    private const val LUMA_R = 0.299f
    private const val LUMA_G = 0.587f
    private const val LUMA_B = 0.114f

    /** 9-tap gaussian weights (center + 4 taps per side) - keep in lockstep with BLUR_FS. */
    private val GAUSS = listOf(
      0.227027f to 0,
      0.1945946f to 1,
      0.1216216f to 2,
      0.054054f to 3,
      0.016216f to 4,
    )

    fun smoothStep(e0: Float, e1: Float, x: Float): Float {
      val t = clamp((x - e0) / (e1 - e0), 0f, 1f)
      return t * t * (3f - 2f * t)
    }

    fun clamp(v: Float, lo: Float, hi: Float): Float = if (v < lo) lo else if (v > hi) hi else v
    private fun len3(a: Float, b: Float, c: Float): Float = kotlin.math.sqrt(a * a + b * b + c * c)
    private fun byteOf(v: Float): Byte = (clamp(v, 0f, 1f) * 255f + 0.5f).toInt().toByte()
  }
}
