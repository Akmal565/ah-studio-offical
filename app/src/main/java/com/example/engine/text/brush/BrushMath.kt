package com.example.engine.text.brush

import kotlin.math.pow
import kotlin.math.sin

/**
 * Pure deterministic math for the brush / paint text templates.
 * No Android imports — unit-testable on the plain JVM and identical between
 * the live preview, the animated thumbnails and the export renderer.
 */
object BrushMath {

  const val PI_F: Float = Math.PI.toFloat()

  /** Hermite smoothstep, clamped. Returns 0 before [edge0] and 1 after [edge1]. */
  fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
    if (edge1 <= edge0) return if (x >= edge1) 1f else 0f
    val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
  }

  /** Cubic ease-out — fast start, soft landing. */
  fun easeOutCubic(p: Float): Float {
    val t = p.coerceIn(0f, 1f)
    return 1f - (1f - t).pow(3)
  }

  /**
   * Normalized 0..1 eased progress of [p] inside the `[start, end]` window.
   * Before the window it is 0, after the window it is 1 — the standard way every
   * brush template staggers strokes / blobs / droplets on one shared timeline.
   */
  fun window(p: Float, start: Float, end: Float): Float {
    if (end <= start) return if (p >= end) 1f else 0f
    return easeOutCubic((p - start) / (end - start))
  }

  /**
   * Ease-out-back pop: 0 -> 1 with a ~10% overshoot around p≈0.66.
   * Used for paint blobs and text that "lands" like a splat.
   */
  fun overshoot(p: Float): Float {
    val t = p.coerceIn(0f, 1f)
    val c1 = 1.70158f
    val c3 = c1 + 1f
    val u = t - 1f
    return 1f + c3 * u * u * u + c1 * u * u
  }

  /**
   * Deterministic seed for the procedural art. Same clip + text always produce
   * the same swash / splatter layout, so preview and export match frame for frame.
   */
  fun seedFor(id: String, text: String): Int = 31 * id.hashCode() + text.hashCode()

  /** Sum of a few seeded sine waves — the rough edge profile of a brush stroke. */
  fun edgeNoise(t: Float, amps: FloatArray, freqs: FloatArray, phases: FloatArray): Float {
    var n = 0f
    for (i in amps.indices) {
      if (i >= freqs.size || i >= phases.size) break
      n += amps[i] * sin((t * freqs[i] + phases[i]) * 2f * PI_F)
    }
    return n
  }
}
