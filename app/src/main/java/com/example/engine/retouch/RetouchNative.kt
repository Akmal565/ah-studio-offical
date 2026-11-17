package com.example.engine.retouch

import android.graphics.Bitmap
import android.graphics.Color
import android.util.Log

/**
 * JNI bindings for the native retouch primitives (libah_engine, retouch_jni.cpp).
 * Loading never throws: the Kotlin fallbacks below run when the native library is absent.
 */
object RetouchNative {
  private const val TAG = "RetouchNative"

  @Volatile private var loaded = false

  @Synchronized
  private fun ensureLoaded(): Boolean {
    if (loaded) return true
    loaded = runCatching { System.loadLibrary("ah_engine") }.isSuccess
    if (!loaded) Log.w(TAG, "libah_engine unavailable; retouch cleanup uses the Kotlin fallback")
    return loaded
  }

  /** Content-aware fill of [mask] (0..255 hole probability) into [rgba] (w*h*4, modified in place). */
  external fun nativePyramidFill(rgba: ByteArray, w: Int, h: Int, mask: ByteArray, mw: Int, mh: Int, iterations: Int)

  /** Flood select from a seed point; returns a w*h byte mask of 0/255. */
  external fun nativeFloodSelect(rgba: ByteArray, w: Int, h: Int, sx: Int, sy: Int, tolerance: Float): ByteArray?

  /**
   * Kotlin fallback fill: coarse pyramid push-pull on a downsampled copy (approximate but real
   * structure propagation). Used only when libah_engine failed to load.
   */
  fun pyramidFill(rgba: ByteArray, w: Int, h: Int, mask: ByteArray, mw: Int, mh: Int, iterations: Int) {
    if (ensureLoaded()) {
      runCatching { nativePyramidFill(rgba, w, h, mask, mw, mh, iterations) }
        .onFailure { Log.w(TAG, "nativePyramidFill failed; Kotlin fallback", it); kotlinFill(rgba, w, h, mask, mw, mh) }
      return
    }
    kotlinFill(rgba, w, h, mask, mw, mh)
  }

  fun floodSelect(rgba: ByteArray, w: Int, h: Int, sx: Int, sy: Int, tolerance: Float): ByteArray? {
    if (ensureLoaded()) {
      return runCatching { nativeFloodSelect(rgba, w, h, sx, sy, tolerance) }
        .onFailure { Log.w(TAG, "nativeFloodSelect failed", it) }
        .getOrNull()
    }
    return kotlinFloodSelect(rgba, w, h, sx, sy, tolerance)
  }

  // ---- Kotlin fallbacks (smaller scale, same semantics) ----------------------------------------

  private fun kotlinFill(rgba: ByteArray, w: Int, h: Int, mask: ByteArray, mw: Int, mh: Int) {
    // Multi-scale push-pull at /8 then /4 then /2 with bilinear re-imposition; enough for the
    // fallback path (the native path is the production algorithm).
    for (step in intArrayOf(16, 8, 4, 2)) {
      val sw = (w / step).coerceAtLeast(2)
      val sh = (h / step).coerceAtLeast(2)
      val small = FloatArray(sw * sh * 3)
      val weight = FloatArray(sw * sh)
      for (y in 0 until sh) for (x in 0 until sw) {
        val sx0 = x * step; val sy0 = y * step
        var wsum = 0f; var r = 0f; var g = 0f; var b = 0f
        for (dy in 0 until step) for (dx in 0 until step) {
          val px = sx0 + dx; val py = sy0 + dy
          if (px >= w || py >= h) continue
          val mi = (py * mh / h) * mw + (px * mw / w)
          val known = 1f - (mask[mi].toInt() and 0xFF) / 255f
          if (known <= 0f) continue
          val i = (py * w + px) * 4
          wsum += known
          r += (rgba[i].toInt() and 0xFF) * known
          g += (rgba[i + 1].toInt() and 0xFF) * known
          b += (rgba[i + 2].toInt() and 0xFF) * known
        }
        val si = (y * sw + x) * 3
        if (wsum > 0f) {
          small[si] = r / wsum; small[si + 1] = g / wsum; small[si + 2] = b / wsum
          weight[y * sw + x] = 1f
        }
      }
      // Push: fill holes from neighbors iteratively.
      for (it in 0 until 24) {
        var changed = false
        for (y in 0 until sh) for (x in 0 until sw) {
          val si = y * sw + x
          if (weight[si] > 0f) continue
          var n = 0f; var r = 0f; var g = 0f; var b = 0f
          for ((dx, dy) in listOf(-1 to 0, 1 to 0, 0 to -1, 0 to 1)) {
            val nx = x + dx; val ny = y + dy
            if (nx < 0 || ny < 0 || nx >= sw || ny >= sh) continue
            val ni = ny * sw + nx
            if (weight[ni] > 0f) {
              n++
              r += small[ni * 3]; g += small[ni * 3 + 1]; b += small[ni * 3 + 2]
            }
          }
          if (n > 0) {
            small[si * 3] = r / n; small[si * 3 + 1] = g / n; small[si * 3 + 2] = b / n
            weight[si] = 1f
            changed = true
          }
        }
        if (!changed) break
      }
      // Pull: write back into masked holes with feathering.
      for (y in 0 until h) for (x in 0 until w) {
        val mi = (y * mh / h) * mw + (x * mw / w)
        val m = (mask[mi].toInt() and 0xFF) / 255f
        if (m <= 0.004f) continue
        val sx = (x * sw / w).coerceIn(0, sw - 1); val sy = (y * sh / h).coerceIn(0, sh - 1)
        if (weight[sy * sw + sx] <= 0f) continue
        val i = (y * w + x) * 4
        val si = (sy * sw + sx) * 3
        for (ch in 0 until 3) {
          val filled = small[si + ch]
          val orig = (rgba[i + ch].toInt() and 0xFF).toFloat()
          rgba[i + ch] = (orig * (1f - m) + filled * m).toInt().coerceIn(0, 255).toByte()
        }
      }
    }
  }

  private fun kotlinFloodSelect(rgba: ByteArray, w: Int, h: Int, sx: Int, sy: Int, tolerance: Float): ByteArray? {
    if (sx < 0 || sy < 0 || sx >= w || sy >= h) return null
    val out = ByteArray(w * h)
    val visited = BooleanArray(w * h)
    val si = (sy * w + sx) * 4
    val sr = (rgba[si].toInt() and 0xFF) / 255f
    val sg = (rgba[si + 1].toInt() and 0xFF) / 255f
    val sb = (rgba[si + 2].toInt() and 0xFF) / 255f
    val tol2 = tolerance * tolerance * 3f
    val stack = ArrayDeque<Int>()
    stack.addLast(sy * w + sx)
    visited[sy * w + sx] = true
    while (stack.isNotEmpty()) {
      val idx = stack.removeLast()
      val i = idx * 4
      val dr = (rgba[i].toInt() and 0xFF) / 255f - sr
      val dg = (rgba[i + 1].toInt() and 0xFF) / 255f - sg
      val db = (rgba[i + 2].toInt() and 0xFF) / 255f - sb
      if (dr * dr + dg * dg + db * db > tol2) continue
      out[idx] = 255.toByte()
      val x = idx % w; val y = idx / w
      if (x > 0 && !visited[idx - 1]) { visited[idx - 1] = true; stack.addLast(idx - 1) }
      if (x < w - 1 && !visited[idx + 1]) { visited[idx + 1] = true; stack.addLast(idx + 1) }
      if (y > 0 && !visited[idx - w]) { visited[idx - w] = true; stack.addLast(idx - w) }
      if (y < h - 1 && !visited[idx + w]) { visited[idx + w] = true; stack.addLast(idx + w) }
    }
    return out
  }

  /** Utility: samples the average color inside a stroke circle (hair-color seed). */
  fun sampleColor(bitmap: Bitmap, cx: Float, cy: Float, radius: Float): Int {
    var r = 0L; var g = 0L; var b = 0L; var n = 0L
    val x0 = (cx - radius).toInt().coerceIn(0, bitmap.width - 1)
    val x1 = (cx + radius).toInt().coerceIn(0, bitmap.width - 1)
    val y0 = (cy - radius).toInt().coerceIn(0, bitmap.height - 1)
    val y1 = (cy + radius).toInt().coerceIn(0, bitmap.height - 1)
    for (y in y0..y1) for (x in x0..x1) {
      val dx = (x - cx) / radius; val dy = (y - cy) / radius
      if (dx * dx + dy * dy > 1f) continue
      val c = bitmap.getPixel(x, y)
      r += Color.red(c); g += Color.green(c); b += Color.blue(c); n++
    }
    if (n == 0L) return Color.GRAY
    return Color.rgb((r / n).toInt(), (g / n).toInt(), (b / n).toInt())
  }
}
