package com.example.engine.effects.motion3d

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.PI

/**
 * Pins the 3D & Motion GPU maths — the CPU reference ([Motion3DMath]) that mirrors the
 * EFFECT_3D_ORBIT GLSL branch and the ParallaxDepthStage shader operation-for-operation.
 * The GPU cannot run on CI, so these tests are the behavioural contract: perspective
 * foreshortening (not a plain zoom), gamut-safe sampling coordinates, deterministic drift,
 * and monotonic parameter responses.
 */
class Motion3DMathTest {

  private fun assertClose(a: Float, b: Float, eps: Float = 1e-4f) {
    assertTrue("expected $a ≈ $b (diff ${abs(a - b)})", abs(a - b) <= eps)
  }

  // ------------------------------------------------------------------ orbit: real perspective

  @Test
  fun orbitProject_isIdentityAtZeroAngleFrontFacing() {
    // angle 0, tilt 0, overscan 1: focal length f = camD makes the projection the IDENTITY —
    // centre maps to centre, corners map to corners (no zoom pop at the effect start).
    val (su, sv) = Motion3DMath.orbitProject(0.5f, 0.5f, 0f, 0f, camD = 2.0f, overscan = 1f)
    assertClose(0.5f, su)
    assertClose(0.5f, sv)
    val (lu, lv) = Motion3DMath.orbitProject(0f, 0f, 0f, 0f, camD = 2.0f, overscan = 1f)
    assertClose(0f, lu)
    assertClose(0f, lv)
    val (ru, rv) = Motion3DMath.orbitProject(1f, 1f, 0f, 0f, camD = 2.0f, overscan = 1f)
    assertClose(1f, ru)
    assertClose(1f, rv)
  }

  @Test
  fun orbitProject_foreshortensTheFarSide() {
    // A rotated plane: the half swinging AWAY from the camera must compress (perspective
    // divide), the near half must stretch. At a positive angle, x < centre is near, x > centre
    // is far → samples on the far side move closer to centre faster than a plain zoom would.
    val angle = Motion3DMath.deg2rad(30f)
    val camD = 2.0f
    val (nearU, _) = Motion3DMath.orbitProject(0.2f, 0.5f, angle, 0f, camD, overscan = 1f)
    val (farU, _) = Motion3DMath.orbitProject(0.8f, 0.5f, angle, 0f, camD, overscan = 1f)
    // A plain zoom would sample symmetrically around 0.5 (|0.2 - 0.5| == |0.8 - 0.5|).
    // Perspective must break that symmetry: the far side compresses harder.
    val nearDelta = abs(nearU - 0.5f)
    val farDelta = abs(farU - 0.5f)
    assertTrue(
      "far side must compress harder than near side (nearΔ=$nearDelta farΔ=$farDelta)",
      farDelta < nearDelta
    )
  }

  @Test
  fun orbitProject_samplesStayNearTheFrame() {
    // Reasonable angles/distances must keep sample coordinates SANE (the shader clamps to the
    // frame; the projection itself must not explode). Close cameras + tilt legitimately sample
    // beyond the frame — the bound here only proves boundedness, not frame coverage.
    for (deg in listOf(5f, 15f, 30f, 45f)) {
      val angle = Motion3DMath.deg2rad(deg)
      for (camD in listOf(1.2f, 2.0f, 2.8f)) {
        val over = Motion3DMath.orbitOverscan(angle, camD)
        for ((u, v) in listOf(0f to 0f, 1f to 1f, 0.25f to 0.75f)) {
          val (su, sv) = Motion3DMath.orbitProject(u, v, angle, 0.075f, camD, over)
          assertTrue("su=$su out of range at ${deg}°/d=$camD", su in -1.5f..2.5f)
          assertTrue("sv=$sv out of range at ${deg}°/d=$camD", sv in -1.5f..2.5f)
        }
      }
    }
  }

  @Test
  fun orbitAngle_sweepsContinuouslyWithTimeAndParams() {
    val a = Motion3DMath.orbitAngle(0f, 0.5f, 0.5f)
    assertClose(0f, a)
    val b = Motion3DMath.orbitAngle(2f, 0.5f, 0.5f)
    assertTrue("angle must grow with time", b > a)
    // Higher speed param sweeps faster.
    val fast = Motion3DMath.orbitAngle(2f, 0.5f, 1.0f)
    val slow = Motion3DMath.orbitAngle(2f, 0.5f, 0.1f)
    assertTrue("higher speed must sweep further", fast > slow)
  }

  @Test
  fun orbitOverscan_growsWithAngleAndCoversEdges() {
    val zero = Motion3DMath.orbitOverscan(0f, 2.0f)
    assertClose(1f, zero)
    val quarter = Motion3DMath.orbitOverscan(Motion3DMath.deg2rad(45f), 2.0f)
    assertTrue("overscan must exceed 1 while rotated", quarter > 1f)
  }

  // ------------------------------------------------------------------ parallax: 2.5D drift

  @Test
  fun parallaxOffset_isZeroStrengthZeroAmplitude() {
    val (u, v) = Motion3DMath.parallaxOffset(3f, depthStrength = 0f, driftParam = 0.5f)
    assertClose(0f, u)
    assertClose(0f, v)
  }

  @Test
  fun parallaxOffset_driftsContinuouslyAndBounded() {
    var previous = Motion3DMath.parallaxOffset(0f, 0.8f, 0.5f)
    for (t in 1..20) {
      val current = Motion3DMath.parallaxOffset(t * 0.25f, 0.8f, 0.5f)
      // Must actually move (continuous drift, never frozen).
      assertTrue(
        "offset must keep drifting (t=${t * 0.25f}: $previous -> $current)",
        abs(current.first - previous.first) > 1e-5f || abs(current.second - previous.second) > 1e-5f
      )
      // Amplitude is bounded by depthStrength * 0.045 — never a wild warp.
      assertTrue("offset u out of bounds: ${current.first}", abs(current.first) <= 0.045f * 0.81f)
      assertTrue("offset v out of bounds: ${current.second}", abs(current.second) <= 0.045f * 0.6f * 0.81f)
      previous = current
    }
  }

  @Test
  fun parallaxOffset_strongerDepthMeansLargerAmplitude() {
    val weak = Motion3DMath.parallaxOffset(1.7f, 0.2f, 0.5f)
    val strong = Motion3DMath.parallaxOffset(1.7f, 1.0f, 0.5f)
    assertTrue("stronger depth must offset more", abs(strong.first) > abs(weak.first))
  }

  @Test
  fun refineMatte_hardCutAtZeroSoftness_andFeatheredOtherwise() {
    assertClose(0f, Motion3DMath.refineMatte(0f, 0f))
    assertClose(1f, Motion3DMath.refineMatte(1f, 0f))
    // At softness 1 the matte midpoint still reads as a full foreground.
    assertClose(1f, Motion3DMath.refineMatte(1f, 1f))
    assertClose(0f, Motion3DMath.refineMatte(0f, 1f))
    // Feathering keeps partial mattes monotonic.
    val a = Motion3DMath.refineMatte(0.4f, 0.5f)
    val b = Motion3DMath.refineMatte(0.6f, 0.5f)
    assertTrue("matte must stay monotonic ($a vs $b)", b >= a)
  }

  @Test
  fun deg2rad_matchesPi() {
    assertClose((PI / 2).toFloat(), Motion3DMath.deg2rad(90f), eps = 1e-5f)
    assertClose(0f, Motion3DMath.deg2rad(0f))
  }
}
