package com.example.engine.retouch

import com.example.engine.retouch.core.RetouchPresets
import com.example.engine.retouch.skin.SkinRetouchEngine
import com.example.engine.retouch.skin.SkinRetouchReference
import com.example.engine.retouch.state.RetouchState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

/**
 * JVM lock on the SKIN_FS v3 response curves (the CPU reference mirrors the shader 1:1).
 *
 * THE REGRESSION THIS CATCHES: the 2026-11-11 root cause - skin presets produced no visible
 * change on real devices because the frequency-separation radii were fixed FRAME texels, so
 * the effect strength scaled inversely with resolution. The 160px CI gate passed while a
 * 1080p preview measured 0.46-0.70/255 mean delta (invisible). These tests run the fixture at
 * DEVICE SCALE (540x960 frame, 238px face) and assert every preset's correction is measurably
 * above the visibility threshold exactly there - a fixed-texel regression drops the numbers
 * ~8x and fails immediately.
 *
 * Floors are set ~30-50% below the calibrated measurements (see SkinRetouchReferenceTest log):
 * smooth 4.81, blemish region 3.05/peak 20.6, acne 7.21/27.6, wrinkle 3.15/28.3,
 * tone_even 17.8, dark_circle strip 3.36/21.4, corners 0.000, monotonic response.
 */
class SkinRetouchReferenceTest {

  companion object {
    // Device-scale fixture geometry (same normalized layout as the GPU instrumented test).
    private const val W = 540
    private const val H = 960
    private const val FL = 0.28f
    private const val FT = 0.22f
    private const val FR = 0.72f
    private const val FB = 0.78f
    private const val EYE_Y_FRAC = 0.40f

    private val FACE_W = (FR - FL) * W          // 237.6 px
    private val FACE_H = (FB - FT) * H          // 537.6 px
    private val FX0 = FL * W; private val FX1 = FR * W
    private val FY0 = FT * H; private val FY1 = FB * H
    private val FACE_CX = (FX0 + FX1) / 2f
    private val EYE_Y = FY0 + FACE_H * EYE_Y_FRAC
    private val EYE_LX = FACE_CX - FACE_W * 0.22f
    private val EYE_RX = FACE_CX + FACE_W * 0.22f
  }

  // ------------------------------------------------------------------ fixture

  /** Skin-toned frame with pores, LF gradient, tone blotch, blemishes, acne, wrinkles, under-eye bags. */
  private fun fixture(): ByteArray {
    val rng = Random(0x5EED1234)
    fun blob(x: Float, y: Float, cx: Float, cy: Float, r: Float): Float {
      val dx = (x - cx) / r; val dy = (y - cy) / r
      return maxOf(0f, 1f - (dx * dx + dy * dy))
    }
    val foreheadY = FY0 + FACE_H * 0.16f
    val px = ByteArray(W * H * 4)
    var i = 0
    for (y in 0 until H) for (x in 0 until W) {
      val fx = x + 0.5f; val fy = y + 0.5f
      val inFace = fx >= FX0 && fx <= FX1 && fy >= FY0 && fy <= FY1
      val noise = (rng.nextFloat() - 0.5f) * 44f
      val r: Float; val g: Float; val b: Float
      if (inFace) {
        val grad = ((fx - FACE_CX) / FACE_W) * 12f
        val blemish = 46f * blob(fx, fy, FX0 + FACE_W * 0.30f, FY0 + FACE_H * 0.55f, 5.5f) +
          38f * blob(fx, fy, FACE_CX + FACE_W * 0.08f, FY0 + FACE_H * 0.68f, 4.5f)
        val acne = 40f * blob(fx, fy, FX0 + FACE_W * 0.68f, FY0 + FACE_H * 0.50f, 4f)
        val toneBlotch = 18f * blob(fx, fy, FX0 + FACE_W * 0.62f, FY0 + FACE_H * 0.30f, 22f)
        val wrinkle = if (abs(fy - (foreheadY + 3f)) < 0.9f || abs(fy - (foreheadY + 9f)) < 0.9f) 34f else 0f
        val bagL = 34f * blob(fx, fy, EYE_LX, EYE_Y + FACE_H * 0.13f, FACE_H * 0.020f)
        val bagR = 34f * blob(fx, fy, EYE_RX, EYE_Y + FACE_H * 0.13f, FACE_H * 0.020f)
        r = 224f + noise + grad - blemish * 0.9f - acne * 0.1f - toneBlotch - wrinkle - bagL - bagR
        g = 180f + noise * 1.1f + grad * 0.4f - blemish * 0.55f - acne * 0.75f - toneBlotch * 0.33f - (bagL + bagR) * 0.6f
        b = 152f + noise + grad * 0.2f - blemish * 0.45f - acne * 0.8f - toneBlotch * 0.22f - (bagL + bagR) * 0.45f
      } else {
        val bg = (rng.nextFloat() - 0.5f) * 12f
        r = 72f + bg; g = 92f + bg; b = 120f + bg
      }
      px[i++] = r.coerceIn(0f, 255f).toInt().toByte()
      px[i++] = g.coerceIn(0f, 255f).toInt().toByte()
      px[i++] = b.coerceIn(0f, 255f).toInt().toByte()
      px[i++] = 0xFF.toByte()
    }
    return px
  }

  /** Production-like skin mask: face area minus dilated eye/brow/lip features + under-eye bands. */
  private fun masks(): Pair<FloatArray, FloatArray> {
    val skin = FloatArray(W * H)
    val under = FloatArray(W * H)
    fun disc(x: Float, y: Float, cx: Float, cy: Float, rx: Float, ry: Float): Float {
      val dx = (x - cx) / rx; val dy = (y - cy) / ry
      return (1f - kotlin.math.sqrt(dx * dx + dy * dy)).coerceIn(0f, 1f)
    }
    val browY = EYE_Y - FACE_H * 0.07f
    val lipY = FY0 + FACE_H * 0.72f
    for (y in 0 until H) for (x in 0 until W) {
      val fx = x + 0.5f; val fy = y + 0.5f
      val i = y * W + x
      val inFace = if (fx >= FX0 && fx <= FX1 && fy >= FY0 && fy <= FY1) 1f else 0f
      val eyeEx = maxOf(disc(fx, fy, EYE_LX, EYE_Y, FACE_W * 0.13f, FACE_W * 0.09f),
        disc(fx, fy, EYE_RX, EYE_Y, FACE_W * 0.13f, FACE_W * 0.09f))
      val browEx = maxOf(disc(fx, fy, EYE_LX, browY, FACE_W * 0.14f, FACE_W * 0.05f),
        disc(fx, fy, EYE_RX, browY, FACE_W * 0.14f, FACE_W * 0.05f))
      val lipEx = disc(fx, fy, FACE_CX, lipY, FACE_W * 0.16f, FACE_W * 0.07f)
      skin[i] = (inFace * (1f - maxOf(eyeEx, maxOf(browEx, lipEx)))).coerceIn(0f, 1f)
      if (abs(fx - EYE_LX) <= FACE_W * 0.15f && fy >= EYE_Y + FACE_H * 0.06f && fy <= EYE_Y + FACE_H * 0.22f) under[i] = 1f
      if (abs(fx - EYE_RX) <= FACE_W * 0.15f && fy >= EYE_Y + FACE_H * 0.06f && fy <= EYE_Y + FACE_H * 0.22f) under[i] = 1f
    }
    return skin to under
  }

  // ------------------------------------------------------------------ metrics

  private fun inFacePixels(): IntArray {
    val out = ArrayList<Int>(W * H / 4)
    val x0 = (FL * W + 3).toInt(); val x1 = (FR * W - 3).toInt()
    val y0 = (FT * H + 3).toInt(); val y1 = (FB * H - 3).toInt()
    for (y in y0 until y1) for (x in x0 until x1) out.add(y * W + x)
    return out.toIntArray()
  }

  /**
   * Face interior deep enough that the face-relative LF blur (5.5% of face width reach) cannot
   * mix in the background: pixels near the rim legitimately change because blurL blends the
   * frame edge - the flat-frame flood test must judge the INTERIOR where blurL == src.
   */
  private fun faceCorePixels(): IntArray {
    val inset = (FACE_W * 0.10f).toInt().coerceAtLeast(20)
    val out = ArrayList<Int>(W * H / 8)
    val x0 = (FL * W).toInt() + inset; val x1 = (FR * W).toInt() - inset
    val y0 = (FT * H).toInt() + (inset * 2); val y1 = (FB * H).toInt() - (inset * 2)
    for (y in y0 until y1) for (x in x0 until x1) out.add(y * W + x)
    return out.toIntArray()
  }

  private fun cornerPixels(): IntArray {
    val out = ArrayList<Int>(4 * 12 * 12)
    val m = 12
    for (y in 0 until m) for (x in 0 until m) {
      out.add(y * W + x); out.add(y * W + (W - 1 - x))
      out.add((H - 1 - y) * W + x); out.add((H - 1 - y) * W + (W - 1 - x))
    }
    return out.toIntArray()
  }

  private fun boxRegion(cx: Float, cy: Float, rx: Float, ry: Float): IntArray {
    val out = ArrayList<Int>()
    for (y in (cy - ry).toInt()..(cy + ry).toInt())
      for (x in (cx - rx).toInt()..(cx + rx).toInt())
        if (x in 0 until W && y in 0 until H) out.add(y * W + x)
    return out.toIntArray()
  }

  private fun underEyeStrip(): IntArray {
    val out = ArrayList<Int>()
    for (ex in floatArrayOf(EYE_LX, EYE_RX))
      for (y in (EYE_Y + FACE_H * 0.075f).toInt()..(EYE_Y + FACE_H * 0.185f).toInt())
        for (x in (ex - 12.5f).toInt()..(ex + 12.5f).toInt())
          if (x in 0 until W && y in 0 until H) out.add(y * W + x)
    return out.toIntArray()
  }

  private fun wrinkleRegion(): IntArray {
    val out = ArrayList<Int>()
    val foreheadY = FY0 + FACE_H * 0.16f
    for (wy in floatArrayOf(foreheadY + 3f, foreheadY + 9f))
      for (y in (wy - 3f).toInt()..(wy + 3f).toInt())
        for (x in (FL * W + 3).toInt()..(FR * W - 3).toInt())
          if (y in 0 until H) out.add(y * W + x)
    return out.toIntArray()
  }

  private class Stats(val mean: Float, val changed: Float, val peak: Float)

  private fun stats(a: ByteArray, b: ByteArray, pixels: IntArray, thr: Int): Stats {
    var sum = 0.0; var changed = 0; var peak = 0f
    for (p in pixels) {
      val o = p * 4
      val d = maxOf(
        abs((a[o].toInt() and 0xFF) - (b[o].toInt() and 0xFF)),
        abs((a[o + 1].toInt() and 0xFF) - (b[o + 1].toInt() and 0xFF)),
        abs((a[o + 2].toInt() and 0xFF) - (b[o + 2].toInt() and 0xFF)),
      )
      sum += d
      if (d >= thr) changed++
      if (d > peak) peak = d.toFloat()
    }
    return Stats((sum / pixels.size).toFloat(), changed.toFloat() / pixels.size, peak)
  }

  private fun planOf(toolId: String) = SkinRetouchEngine.build(
    RetouchPresets.applyToState(RetouchState(), RetouchState.FACE_PRIMARY, RetouchPresets.configFor(toolId)!!)
      .faceState(RetouchState.FACE_PRIMARY).skin,
    -1,
  ) ?: error("preset $toolId produced no plan (must be renderable)")

  // ------------------------------------------------------------------ tests

  /**
   * Every non-brush skin preset measurably corrects its target structures at DEVICE SCALE
   * (540x960, 238px face - what a phone actually renders), and never touches the background.
   */
  @Test
  fun everySkinPresetIsVisiblyMeasurableAtDeviceScale() {
    val rgba = fixture()
    val (skin, under) = masks()
    val ref = SkinRetouchReference(W, H, rgba, FACE_W / W, FACE_W / W * W / H)
    val face = inFacePixels(); val corners = cornerPixels()
    val blemRegion = boxRegion(FX0 + FACE_W * 0.30f, FY0 + FACE_H * 0.55f, 7f, 7f) +
      boxRegion(FACE_CX + FACE_W * 0.08f, FY0 + FACE_H * 0.68f, 6f, 6f)
    val acneRegion = boxRegion(FX0 + FACE_W * 0.68f, FY0 + FACE_H * 0.50f, 6f, 6f)
    val toneRegion = boxRegion(FX0 + FACE_W * 0.62f, FY0 + FACE_H * 0.30f, 18f, 18f)
    val strip = underEyeStrip(); val wrinkle = wrinkleRegion()

    val tools = com.example.engine.retouch.core.RetouchCatalog.SKIN_TOOLS.filter { !it.needsBrush }
    assertEquals("13 self-sufficient skin presets", 13, tools.size)
    for (tool in tools) {
      val out = ref.apply(skin, under, null, planOf(tool.id))
      val fm = stats(rgba, out, face, 4)
      val cm = stats(rgba, out, corners, 1)
      val msg = "${tool.id}: faceMean=${fm.mean} changed=${fm.changed} corner=${cm.mean}"
      // Face-wide visibility (localized tools have low face-wide means BY DESIGN - their
      // region assertions below carry the proof). tone_even: the 2026-12-28 flood fix removed
      // the chroma DOUBLING that produced the old faceMean 17.8 (the doubling WAS the reported
      // solid-colour bug); the tool's honest even-tone effect on small-scale chroma deviations
      // is subtle but present (pinned by the blemish-region assertion below).
      val faceFloor = when (tool.id) {
        "dark_circle" -> 0.10f
        "blemish", "acne", "wrinkle" -> 0.05f
        "tone_even" -> 0.50f
        else -> 1.50f
      }
      val changedFloor = when (tool.id) {
        "dark_circle" -> 0.02f
        "blemish", "acne", "wrinkle" -> 0.03f
        "tone_even" -> 0.03f
        else -> 0.08f
      }
      assertTrue("$msg faceMean < $faceFloor", fm.mean >= faceFloor)
      assertTrue("$msg changed < $changedFloor", fm.changed >= changedFloor)
      assertEquals("$msg corners must stay byte-identical", 0f, cm.changed, 1e-6f)
      when (tool.id) {
        "blemish" -> {
          val r = stats(rgba, out, blemRegion, 3)
          assertTrue("blemish region mean ${r.mean}", r.mean >= 1.5f)
          assertTrue("blemish region changed ${r.changed}", r.changed >= 0.15f)
          assertTrue("blemish region peak ${r.peak}", r.peak >= 10f)
        }
        "acne" -> {
          val r = stats(rgba, out, acneRegion, 3)
          assertTrue("acne region mean ${r.mean}", r.mean >= 4.0f)
          assertTrue("acne region changed ${r.changed}", r.changed >= 0.30f)
          assertTrue("acne region peak ${r.peak}", r.peak >= 12f)
        }
        "wrinkle" -> {
          val r = stats(rgba, out, wrinkle, 3)
          assertTrue("wrinkle region mean ${r.mean}", r.mean >= 1.5f)
          assertTrue("wrinkle region changed ${r.changed}", r.changed >= 0.15f)
          assertTrue("wrinkle region peak ${r.peak}", r.peak >= 10f)
        }
        "tone_even" -> {
          // 2026-12-28 flood fix: the broad 22px blotch is LOW-frequency (its chroma lives in
          // blurL, which even tone must never touch twice) - the old "blotch mean 17.8" was the
          // chroma DOUBLING itself. The honest correction target is the HF-scale blemish
          // chroma (small colour deviations below the LF radius).
          val r = stats(rgba, out, blemRegion, 3)
          assertTrue("tone_even small-scale chroma correction mean ${r.mean}", r.mean >= 1.0f)
          assertTrue("tone_even small-scale chroma correction changed ${r.changed}", r.changed >= 0.10f)
        }
        "dark_circle" -> {
          val r = stats(rgba, out, strip, 3)
          assertTrue("dark_circle strip mean ${r.mean}", r.mean >= 2.0f)
          assertTrue("dark_circle strip changed ${r.changed}", r.changed >= 0.25f)
          assertTrue("dark_circle strip peak ${r.peak}", r.peak >= 10f)
        }
      }
    }
  }

  /** An all-zero plan is byte-identical to the input (no hidden global processing). */
  @Test
  fun zeroPlanIsByteIdentical() {
    val rgba = fixture()
    val (skin, under) = masks()
    val ref = SkinRetouchReference(W, H, rgba, FACE_W / W, FACE_W / W * W / H)
    val out = ref.apply(skin, under, null, SkinRetouchEngine.build(emptyMap(), -1) ?: return)
    for (i in rgba.indices) assertEquals("byte $i must be identical", rgba[i], out[i])
  }

  /** Intensity 0.15 / 0.5 / 0.9 must produce a strictly growing, measurable response. */
  @Test
  fun smoothIntensityResponseIsMonotonicAndMeasurable() {
    val rgba = fixture()
    val (skin, under) = masks()
    val ref = SkinRetouchReference(W, H, rgba, FACE_W / W, FACE_W / W * W / H)
    val face = inFacePixels()
    fun meanFor(strength: Float): Float {
      val plan = SkinRetouchEngine.build(mapOf("smooth" to strength), -1)!!
      return stats(rgba, ref.apply(skin, under, null, plan), face, 1).mean
    }
    val low = meanFor(0.15f); val mid = meanFor(0.5f); val high = meanFor(0.9f)
    assertTrue("minimum intensity must be measurable (low=$low)", low >= 0.8f)
    assertTrue("response must grow (low=$low mid=$mid)", mid > low * 1.5f)
    assertTrue("response must keep growing (mid=$mid high=$high)", high > mid * 1.15f)
  }

  /** Master intensity scales the effect (0 = original, higher = stronger). */
  @Test
  fun masterIntensityScalesTheEffect() {
    val rgba = fixture()
    val (skin, under) = masks()
    val ref = SkinRetouchReference(W, H, rgba, FACE_W / W, FACE_W / W * W / H)
    val face = inFacePixels()
    val plan = planOf("smooth")
    val d0 = stats(rgba, ref.apply(skin, under, null, plan, master = 0f), face, 1).mean
    val d1 = stats(rgba, ref.apply(skin, under, null, plan, master = 1f), face, 1).mean
    val d2 = stats(rgba, ref.apply(skin, under, null, plan, master = 2f), face, 1).mean
    assertTrue("master 0 must be the original frame (d=$d0)", d0 < 0.05f)
    assertTrue("master 2 must be stronger than master 1 (d1=$d1 d2=$d2)", d2 > d1)
  }

  // ------------------------------------------------------------------ skin LOOK presets

  /**
   * LOCKS THE MISSING-GRADE DEFECT.
   *
   * `SkinRetouchReference.apply()` had no `skinLookGrade()` at all: it mirrored only the
   * frequency separation. Every look preset (Natural / Warm / Golden / Rosy / Bright / Fair /
   * Fresh / ...) therefore measured as "no change" in the JVM harness, so the harness could
   * never have caught - and in fact certified - the production bug where SKIN_FS did not
   * compile and no preset changed a pixel. These tests fail immediately if the grade term is
   * removed or its constants drift from the shader.
   */
  @Test
  fun skinLookGradeChangesSkinButNeverProtectedOrBackgroundPixels() {
    val rgba = fixture()
    val (skin, under) = masks()
    val ref = SkinRetouchReference(W, H, rgba, FACE_W / W, FACE_W / W * W / H)
    val face = inFacePixels(); val corners = cornerPixels()
    val base = ref.apply(skin, under, null, planOf("smooth"), master = 1f, feather = 0.65f)

    for (look in listOf("warm", "golden", "bright", "fair", "rosy")) {
      val cfg = com.example.engine.retouch.skin.SkinLookPresets.byId(look)
        ?: error("look preset $look missing from the catalog")
      val st = RetouchState().faceState(RetouchState.FACE_PRIMARY).let { f ->
        f.copy(
          skinLook = look,
          skinAdjust = mapOf(com.example.engine.retouch.skin.SkinLookPresets.ADJ_INTENSITY to 1f),
        )
      }
      val plan = SkinRetouchEngine.buildForFace(st, -1) ?: error("look $look produced no plan")
      assertTrue("$look: plan must carry a non-zero lookAmount", plan.lookAmount > 0.01f)
      val out = ref.apply(skin, under, null, plan, master = 1f, feather = 0.65f)
      val faceDelta = stats(base, out, face, thr = 2)
      val cornerDelta = stats(base, out, corners, thr = 2)
      assertTrue(
        "$look: look grade must visibly change face skin (mean=%.2f peak=%.1f)".format(faceDelta.mean, faceDelta.peak),
        faceDelta.mean > 1.0f && faceDelta.peak > 3,
      )
      // `changed` is a Float fraction (0..1); compare like the byte-identical check above does.
      assertEquals("$look: background must stay untouched", 0f, cornerDelta.changed, 1e-6f)
      // Sanity on the catalog: the plan really carries the preset's own constants.
      assertEquals("$look warmth", cfg.warmth, plan.toneWarmth, 1e-4f)
      assertEquals("$look brightness", cfg.brightness, plan.toneBrightness, 1e-4f)
    }
  }

  /** Intensity 0 of a look preset must be byte-identical to no look at all. */
  @Test
  fun skinLookAtZeroIntensityIsByteIdentical() {
    val rgba = fixture()
    val (skin, under) = masks()
    val ref = SkinRetouchReference(W, H, rgba, FACE_W / W, FACE_W / W * W / H)
    val st = RetouchState().faceState(RetouchState.FACE_PRIMARY)
      .copy(
        skinLook = "golden",
        skinAdjust = mapOf(com.example.engine.retouch.skin.SkinLookPresets.ADJ_INTENSITY to 0f),
      )
    val plan = SkinRetouchEngine.buildForFace(st, -1)
    val base = ref.apply(skin, under, null, planOf("smooth"), master = 1f, feather = 0.65f)
    val out = if (plan == null) base else ref.apply(skin, under, null, plan, master = 1f, feather = 0.65f)
    var maxDiff = 0
    for (i in base.indices) maxDiff = maxOf(maxDiff, abs(base[i].toInt() - out[i].toInt()))
    assertEquals("look at intensity 0 must be a byte-exact pass-through", 0, maxDiff)
  }

  /** A flat, noise-free skin frame: the frequency deviation the HF layer carries is ZERO. */
  private fun flatFixture(): ByteArray {
    val px = ByteArray(W * H * 4)
    var i = 0
    for (y in 0 until H) for (x in 0 until W) {
      val fx = x + 0.5f; val fy = y + 0.5f
      val inFace = fx >= FX0 && fx <= FX1 && fy >= FY0 && fy <= FY1
      // Solid warm skin (200,155,130) on a neutral background - NO noise, so hfRe == 0 and any
      // chroma the even-tone term adds would be pure double-counted LF chroma (the flood).
      val r = if (inFace) 200f else 72f
      val g = if (inFace) 155f else 92f
      val b = if (inFace) 130f else 120f
      px[i++] = r.toInt().toByte(); px[i++] = g.toInt().toByte(); px[i++] = b.toInt().toByte()
      px[i++] = 0xFF.toByte()
    }
    return px
  }

  /**
   * BUG-A root cause #1 (2026-12-28, 20-agent audit): the even-tone term used to ADD the local
   * skin chroma on top of the LF layer that already carries it - total chroma = (1+w) x local,
   * a flat saturation flood over the whole mask interior, shipped by EVERY preset
   * (tone_correction x1.45 at defaults). On a flat face the HF deviation is zero, so with the
   * corrected term the even-tone path must be a near-no-op: no channel moves more than a
   * rounding step, corners stay byte-identical, and the skin chroma ratio stays bounded.
   */
  @Test
  fun flatFrameToneEvenCannotFloodSolidColor() {
    val rgba = flatFixture()
    val (skin, under) = masks()
    val ref = SkinRetouchReference(W, H, rgba, FACE_W / W, FACE_W / W * W / H)
    val base = rgba
    val core = faceCorePixels(); val corners = cornerPixels()
    // The gallery even-tone TOOL (toneEven 0.6) and the heaviest even-tone LOOK
    // ("tone_correction", toneEven 0.72) - the two shipped paths that used to flood.
    val plans = listOf(
      "tool tone_even" to planOf("tone_even"),
      "look tone_correction" to (
        SkinRetouchEngine.buildForFace(
          RetouchState().faceState(RetouchState.FACE_PRIMARY)
            .copy(skinLook = "tone_correction"),
          -1,
        ) ?: error("look tone_correction produced no plan")
      ),
    )
    for ((label, plan) in plans) {
      val out = ref.apply(skin, under, null, plan, master = 1f, feather = 0.65f)
      val faceDelta = stats(base, out, core, thr = 1)
      val cornerDelta = stats(base, out, corners, thr = 1)
      // The gallery tool must be a near-no-op on a flat face (no look grade, hf deviation 0).
      // A LOOK preset legitimately grades tone by design (its own exposure/warmth recipe) -
      // but bounded: the old chroma flood pushed flat-frame deltas to ~+19 levels (x1.53
      // chroma), a real tone recipe moves ~3.
      val peakBound = if (label.startsWith("tool")) 2 else 8
      val cornerDeltaChanged = cornerDelta.changed
      assertTrue(
        "$label on a flat face must not repaint the skin as a solid colour (mean=%.2f peak=%.1f bound=$peakBound)".format(
          faceDelta.mean, faceDelta.peak,
        ),
        faceDelta.peak <= peakBound,
      )
      assertEquals("$label: background must stay untouched", 0f, cornerDeltaChanged, 1e-6f)
      // Chroma ratio (R - luma): the flood multiplied it by (1 + w). Bounded now.
      fun chromaRatio(px: ByteArray): Float {
        var sumChroma = 0.0
        for (p in core) {
          val o = p * 4
          val r = (px[o].toInt() and 0xFF).toFloat()
          val g = (px[o + 1].toInt() and 0xFF).toFloat()
          val b = (px[o + 2].toInt() and 0xFF).toFloat()
          sumChroma += r - 0.299f * r - 0.587f * g - 0.114f * b
        }
        return (sumChroma / core.size).toFloat()
      }
      val inRatio = chromaRatio(base); val outRatio = chromaRatio(out)
      assertTrue(
        "$label: skin chroma ratio must stay bounded (in=%.2f out=%.2f - the old math reached x1.45+)".format(
          inRatio, outRatio,
        ),
        outRatio <= inRatio * 1.05f + 0.5f,
      )
    }
  }

  /**
   * Guard against over-correction: even tone must still measurably correct HF-SCALE chroma
   * deviations (small colour blemishes, below the 5.5%-face LF radius). The broad 22px test
   * blotch is LOW-frequency - its chroma lives in the LF layer that even tone must never touch
   * twice - so the honest correction target is the small-scale blemish chroma.
   */
  @Test
  fun texturedToneEvenStillCorrectsSmallScaleColourDeviations() {
    val rgba = fixture()
    val (skin, under) = masks()
    val ref = SkinRetouchReference(W, H, rgba, FACE_W / W, FACE_W / W * W / H)
    val blemRegion = boxRegion(FX0 + FACE_W * 0.30f, FY0 + FACE_H * 0.55f, 7f, 7f) +
      boxRegion(FACE_CX + FACE_W * 0.08f, FY0 + FACE_H * 0.68f, 6f, 6f)
    val plan = planOf("tone_even")
    val out = ref.apply(skin, under, null, plan, master = 1f, feather = 0.65f)
    val blem = stats(rgba, out, blemRegion, thr = 2)
    assertTrue(
      "even tone must still correct small-scale colour deviations (mean=%.2f changed=%.2f)".format(
        blem.mean, blem.changed,
      ),
      blem.changed > 0.10f,
    )
  }

}
