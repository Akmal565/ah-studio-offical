package com.example.engine.retouch.lighting

/**
 * Pure ARGB <-> HSV conversions for the Relighting color picker. The picker edits in HSV
 * space (hue bar + saturation/value square, the professional color-editing contract) while
 * the engine stores 0xRRGGBB in [com.example.engine.retouch.state.RelightSource.colorArgb];
 * these two functions are the single lossless bridge between the two.
 *
 * Pure Kotlin (no Android or Compose types), JVM unit-tested in RelightSliderMathTest.
 */
object RelightColorMath {

  /** 0xRRGGBB -> (h 0..360, s 0..1, v 0..1). */
  fun argbToHsv(argb: Long): Triple<Float, Float, Float> {
    val r = ((argb shr 16) and 0xFFL).toFloat() / 255f
    val g = ((argb shr 8) and 0xFFL).toFloat() / 255f
    val b = (argb and 0xFFL).toFloat() / 255f
    val max = maxOf(r, g, b)
    val min = minOf(r, g, b)
    val delta = max - min
    val h = when {
      delta <= 1e-6f -> 0f
      max == r -> 60f * (((g - b) / delta) % 6f)
      max == g -> 60f * (((b - r) / delta) + 2f)
      else -> 60f * (((r - g) / delta) + 4f)
    }.let { if (it < 0f) it + 360f else it }
    val s = if (max <= 1e-6f) 0f else delta / max
    return Triple(h.coerceIn(0f, 360f), s.coerceIn(0f, 1f), max.coerceIn(0f, 1f))
  }

  /** (h 0..360, s 0..1, v 0..1) -> packed 0xRRGGBB. */
  fun hsvToArgb(h: Float, s: Float, v: Float): Long {
    val hh = ((h % 360f + 360f) % 360f) / 60f
    val i = hh.toInt()
    val f = hh - i
    val sv = s.coerceIn(0f, 1f)
    val vv = v.coerceIn(0f, 1f)
    val p = vv * (1f - sv)
    val q = vv * (1f - sv * f)
    val t = vv * (1f - sv * (1f - f))
    val (r, g, b) = when (i % 6) {
      0 -> Triple(vv, t, p)
      1 -> Triple(q, vv, p)
      2 -> Triple(p, vv, t)
      3 -> Triple(p, q, vv)
      4 -> Triple(t, p, vv)
      else -> Triple(vv, p, q)
    }
    fun u8(x: Float) = ((x * 255f) + 0.5f).toInt().coerceIn(0, 255).toLong()
    return (u8(r) shl 16) or (u8(g) shl 8) or u8(b)
  }
}
