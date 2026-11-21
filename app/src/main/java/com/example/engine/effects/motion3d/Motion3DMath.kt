package com.example.engine.effects.motion3d

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * CPU reference for the 3D & Motion GPU maths — mirrors the GLSL in
 * `GpuShaders.EFFECT_FRAGMENT_SHADER` (EFFECT_3D_ORBIT) and `ParallaxDepthStage`
 * operation-for-operation, exactly like [com.example.engine.effects.film.FilmLookMath] does for
 * the film looks. The GPU cannot run on CI; these functions are the behavioural contract the
 * unit tests pin. Change the GLSL and this file together.
 */
object Motion3DMath {

  // -----------------------------------------------------------------------------------------
  // 3D Camera Orbit — real perspective projection of a plane rotated about the virtual camera
  // -----------------------------------------------------------------------------------------

  /**
   * Projects a frame point through a camera-orbiting plane.
   *
   * The frame is treated as a plane in 3D, rotated by [angleRad] about the vertical axis (plus
   * a small [tiltRad] about the horizontal axis), viewed by a perspective camera at [camD]
   * distance with focal length f = camD — so at angle 0 the projection is the IDENTITY (the
   * frame fills the screen exactly; no zoom pop at the effect start), and as the plane rotates
   * the far side compresses harder than the near side (real foreshortening, not a zoom).
   *
   * Maths (identical to the GLSL branch): x' = x·cosθ, z' = x·sinθ, then
   * u = camD·x' / (z' + camD) + 0.5, v = camD·y' / (z' + camD) + 0.5.
   *
   * @param u,v      output pixel in 0..1 (0.5 = frame centre)
   * @param angleRad current orbit angle (0 = front-facing / identity)
   * @param tiltRad  vertical tilt component
   * @param camD     camera distance (>= 1.2; smaller = stronger perspective)
   * @param overscan pre-zoom that keeps the rotated plane covering the frame
   * @return         (srcU, srcV) sample coordinates, unclamped (caller clamps)
   */
  fun orbitProject(
    u: Float, v: Float,
    angleRad: Float, tiltRad: Float,
    camD: Float, overscan: Float
  ): Pair<Float, Float> {
    // Pre-zoom (overscan) so the rotated plane still covers the frame edges.
    val x = (u - 0.5f) * overscan
    val y = (v - 0.5f) * overscan
    // Vertical tilt first (rotate about X): y' = y·cosφ, z' = y·sinφ.
    val yt = y * cos(tiltRad)
    val zt = y * sin(tiltRad)
    // Orbit about Y: x' = x·cosθ, z' = x·sinθ + zt.
    val xp = x * cos(angleRad)
    val zp = x * sin(angleRad) + zt
    // Perspective divide with focal length f = camD (identity at angle 0 — no zoom pop).
    val denom = max(zp + camD, 0.2f)
    val su = camD * xp / denom + 0.5f
    val sv = camD * yt / denom + 0.5f
    return su to sv
  }

  /** The overscan factor the shader applies for a given angle + camera distance. */
  fun orbitOverscan(angleRad: Float, camD: Float): Float =
    1f + 0.32f * abs(sin(angleRad)) * (1f + (2.8f - camD.coerceIn(1.2f, 2.8f)) * 0.25f)

  /** Orbit angle at [timeSec] — a continuous sweep: rate = speed-param × base rate. */
  fun orbitAngle(timeSec: Float, angleParam: Float, speedParam: Float): Float =
    timeSec * (0.18f + speedParam * 0.55f) * (0.4f + angleParam * 0.85f)

  // -----------------------------------------------------------------------------------------
  // 3D Parallax Depth — 2.5D camera drift between the mask-separated layers
  // -----------------------------------------------------------------------------------------

  /**
   * The background layer's sampling offset for the virtual camera drift at [timeSec].
   * A slow Lissajous-style drift (the foreground stays anchored): amplitude scales with
   * [depthStrength], speed with [driftParam]. The GLSL stage applies the identical offset.
   */
  fun parallaxOffset(
    timeSec: Float,
    depthStrength: Float,
    driftParam: Float
  ): Pair<Float, Float> {
    val amp = depthStrength * 0.045f
    val rate = 0.25f + driftParam * 0.55f
    val u = cos(timeSec * rate) * amp
    val v = sin(timeSec * rate * 0.62f) * amp * 0.6f
    return u to v
  }

  /** Edge-refined matte: feather the raw mask by [softness] (0 = hard cut, 1 = very soft). */
  fun refineMatte(rawMatte: Float, softness: Float): Float {
    val s = softness.coerceIn(0f, 1f)
    if (s <= 0.001f) return rawMatte.coerceIn(0f, 1f)
    val lo = s * 0.35f
    val hi = 1f - s * 0.35f
    val t = ((rawMatte - lo) / max(1e-4f, hi - lo)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
  }

  /** Degrees → radians helper shared with the shader (GLSL uses radians() on degrees). */
  fun deg2rad(deg: Float): Float = (deg / 180f * PI).toFloat()
}
