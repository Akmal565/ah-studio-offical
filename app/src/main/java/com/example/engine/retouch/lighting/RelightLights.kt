package com.example.engine.retouch.lighting

import com.example.engine.retouch.state.RelightKeyframe
import com.example.engine.retouch.state.RelightSource
import com.example.engine.retouch.video.PositionalLight
import kotlin.math.abs

/**
 * Pure-Kotlin evaluator for the positional relight sources of [com.example.engine.retouch.state.RetouchLightingState].
 *
 * Responsibilities (mirrored by LIGHT_FS in the shader - change both together):
 *  - per-property keyframe evaluation (linear interpolation between samples, clamped hold
 *    before the first / after the last sample);
 *  - clamping every parameter to its documented range so a corrupted project file can never
 *    push a NaN or a negative radius into the GL thread;
 *  - resolving the light CENTER for the two positioning modes. Face-anchored lights are
 *    offset from the tracked face center in FACE-WIDTH units - the offset scales with the
 *    face across frames, while the light SHAPE (radius x spreads) stays expressed in frame
 *    units so "expand to the shoulders" means the same thing on every face size. Manual lights
 *    are absolute frame coordinates and never move with the face. Face tracking only anchors
 *    the center; it never restricts the light mask.
 *
 * The stage calls [buildAll] once per frame (via PortraitLightingEngine) and then resolves the
 * face-anchored centers against the live mesh; the UI handle overlay reads the same numbers
 * through the stage's layout cache, so the handles the user drags are the parameters the GPU
 * actually renders.
 */
object RelightLights {

  /** Upper bound, kept in sync with [RelightSource.MAX_LIGHTS] and the shader's uniform arrays. */
  const val MAX_LIGHTS = RelightSource.MAX_LIGHTS

  // Parameter ranges (documented in RelightSource; enforced here as the single clamp point).
  const val RADIUS_MIN = 0.03f
  const val RADIUS_MAX = 0.95f
  const val SPREAD_MIN = 0.05f
  const val SPREAD_MAX = 3.0f
  const val INTENSITY_MAX = 1.5f

  /** Evaluated, clamped per-frame parameters of one light (before face-center resolution). */
  data class Params(
    val bindFace: Boolean,
    val x: Float, val y: Float,             // manual absolute position (vUv space)
    val offsetX: Float, val offsetY: Float, // face-mode offset (face-width units)
    val radius: Float,
    val spreadX: Float, val spreadY: Float,
    val rotationDeg: Float,
    val intensity: Float,
    val feather: Float,
    val falloff: Float,
    val temperature: Float,
    val colorR: Float, val colorG: Float, val colorB: Float,
  )

  // ---- keyframes --------------------------------------------------------------------------

  /** Linear-interpolated keyframe evaluation; holds the boundary values outside the range. */
  fun evaluateKeyframes(samples: List<RelightKeyframe>, tMs: Long, fallback: Float): Float {
    if (samples.isEmpty()) return fallback
    val sorted = samples.sortedBy { it.tMs }
    if (tMs <= sorted.first().tMs) return sorted.first().value
    if (tMs >= sorted.last().tMs) return sorted.last().value
    for (i in 0 until sorted.size - 1) {
      val a = sorted[i]; val b = sorted[i + 1]
      if (tMs in a.tMs..b.tMs) {
        val span = (b.tMs - a.tMs).coerceAtLeast(1L)
        val f = ((tMs - a.tMs).toFloat() / span).coerceIn(0f, 1f)
        return a.value + (b.value - a.value) * f
      }
    }
    return sorted.last().value
  }

  private fun keyf(
    light: RelightSource, key: String, tMs: Long, fallback: Float,
    min: Float = -Float.MAX_VALUE, max: Float = Float.MAX_VALUE,
  ): Float =
    evaluateKeyframes(light.keyframes[key].orEmpty(), tMs, fallback).coerceIn(min, max)

  // ---- per-frame parameters ---------------------------------------------------------------

  /** Effective parameters of one light at [tMs] (keyframes applied, everything clamped). */
  fun params(light: RelightSource, tMs: Long): Params {
    val color = argbToRgb(light.colorArgb)
    val manual = light.mode == RelightSource.MODE_MANUAL
    // KEY_POS_X / KEY_POS_Y animate the pair the light actually uses: absolute x/y in manual
    // mode, the face-relative offset in face mode.
    val px = keyf(light, RelightSource.KEY_POS_X, tMs, if (manual) light.x else light.offsetX, -4f, 4f)
    val py = keyf(light, RelightSource.KEY_POS_Y, tMs, if (manual) light.y else light.offsetY, -4f, 4f)
    return Params(
      bindFace = !manual,
      x = if (manual) px.coerceIn(-0.5f, 1.5f) else light.x.coerceIn(-0.5f, 1.5f),
      y = if (manual) py.coerceIn(-0.5f, 1.5f) else light.y.coerceIn(-0.5f, 1.5f),
      offsetX = if (manual) light.offsetX.coerceIn(-4f, 4f) else px,
      offsetY = if (manual) light.offsetY.coerceIn(-4f, 4f) else py,
      radius = keyf(light, RelightSource.KEY_RADIUS, tMs, light.radius, RADIUS_MIN, RADIUS_MAX),
      spreadX = keyf(light, RelightSource.KEY_SPREAD_X, tMs, light.spreadX, SPREAD_MIN, SPREAD_MAX),
      spreadY = keyf(light, RelightSource.KEY_SPREAD_Y, tMs, light.spreadY, SPREAD_MIN, SPREAD_MAX),
      rotationDeg = keyf(light, RelightSource.KEY_ROTATION, tMs, light.rotation, -180f, 180f),
      intensity = keyf(light, RelightSource.KEY_INTENSITY, tMs, light.intensity, 0f, INTENSITY_MAX),
      feather = keyf(light, RelightSource.KEY_FEATHER, tMs, light.feather, 0.02f, 1f),
      // Falloff is a look constant (not in the animatable set); clamp only.
      falloff = light.falloff.coerceIn(0f, 1f),
      temperature = keyf(light, RelightSource.KEY_TEMPERATURE, tMs, light.temperature, -1f, 1f),
      colorR = color[0], colorG = color[1], colorB = color[2],
    )
  }

  /**
   * Resolve the light center in vUv space. Face-anchored lights: face center + offset scaled
   * by the face's own width/height in UV units (the offset grows and shrinks with the face).
   * Manual lights: the stored absolute position, untouched by the face.
   */
  fun resolvePosition(
    p: Params,
    faceCenterX: Float, faceCenterY: Float,
    faceWidthUv: Float, faceHeightUv: Float,
  ): Pair<Float, Float> {
    return if (p.bindFace) {
      val fx = faceCenterX + p.offsetX * faceWidthUv.coerceAtLeast(1e-5f)
      val fy = faceCenterY + p.offsetY * faceHeightUv.coerceAtLeast(1e-5f)
      fx to fy
    } else {
      p.x to p.y
    }
  }

  /** Build the render-ready light (null when the light contributes nothing this frame). */
  fun build(light: RelightSource, tMs: Long = 0L): PositionalLight? {
    if (!light.enabled || !light.isValid()) return null
    val p = params(light, tMs)
    if (p.intensity <= 0.001f) return null
    val tempR = 1f + p.temperature * 0.22f
    val tempB = 1f - p.temperature * 0.22f
    return PositionalLight(
      id = light.id,
      bindFace = p.bindFace,
      x = p.x, y = p.y,
      offsetX = p.offsetX, offsetY = p.offsetY,
      radius = p.radius, spreadX = p.spreadX, spreadY = p.spreadY,
      rotationDeg = p.rotationDeg,
      intensity = p.intensity,
      feather = p.feather, falloff = p.falloff,
      temperature = p.temperature,
      colorR = (p.colorR * tempR).coerceIn(0f, 4f),
      colorG = p.colorG,
      colorB = (p.colorB * tempB).coerceIn(0f, 4f),
    )
  }

  /** All active lights of a clip's lighting state, capped at [MAX_LIGHTS]. */
  fun buildAll(lights: List<RelightSource>, tMs: Long): List<PositionalLight> =
    lights.asSequence()
      .filter { it.enabled && it.isValid() }
      .mapNotNull { build(it, tMs) }
      .take(MAX_LIGHTS)
      .toList()

  /** 0xRRGGBB(AA) long -> linear rgb floats (alpha ignored). */
  fun argbToRgb(argb: Long): FloatArray {
    val v = argb and 0xFFFFFFL
    val r = ((v shr 16) and 0xFFL).toFloat() / 255f
    val g = ((v shr 8) and 0xFFL).toFloat() / 255f
    val b = (v and 0xFFL).toFloat() / 255f
    return floatArrayOf(r, g, b)
  }

  /** Distance metric helper shared with tests: elliptical radius ratio in rotated space. */
  fun ellipseRatio(
    dx: Float, dy: Float, halfExtentX: Float, halfExtentY: Float, rotationDeg: Float,
  ): Float {
    val rad = Math.toRadians(rotationDeg.toDouble())
    val c = kotlin.math.cos(rad).toFloat(); val s = kotlin.math.sin(rad).toFloat()
    // Rotate the DELTA by -rotation into the ellipse's frame.
    val rx = dx * c + dy * s
    val ry = -dx * s + dy * c
    val ex = rx / halfExtentX.coerceAtLeast(1e-6f)
    val ey = ry / halfExtentY.coerceAtLeast(1e-6f)
    return kotlin.math.sqrt(ex * ex + ey * ey)
  }

  /** True when two parameter snapshots differ meaningfully (cache/refresh decisions). */
  fun differ(a: Params, b: Params): Boolean {
    fun f(x: Float, y: Float) = abs(x - y) > 1e-4f
    return a.bindFace != b.bindFace || f(a.x, b.x) || f(a.y, b.y) ||
      f(a.offsetX, b.offsetX) || f(a.offsetY, b.offsetY) ||
      f(a.radius, b.radius) || f(a.spreadX, b.spreadX) || f(a.spreadY, b.spreadY) ||
      f(a.rotationDeg, b.rotationDeg) || f(a.intensity, b.intensity) ||
      f(a.feather, b.feather) || f(a.falloff, b.falloff) ||
      f(a.temperature, b.temperature) || f(a.colorR, b.colorR) || f(a.colorG, b.colorG) ||
      f(a.colorB, b.colorB)
  }
}
