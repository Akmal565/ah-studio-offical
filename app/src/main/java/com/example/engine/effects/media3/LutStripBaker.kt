package com.example.engine.effects.media3

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import com.ahstudio.color.lut.CubeParser
import com.ahstudio.color.lut.Lut3D
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/**
 * Bakes a bundled .cube LUT into the Media3 vertical-strip format (N × N²)
 * so ExoPlayer live preview can run the same look the export ColorGradeStage uses.
 */
object LutStripBaker {
  private const val DEFAULT_SIZE = 16
  private val bitmaps = ConcurrentHashMap<String, Bitmap>()
  private val cubes = ConcurrentHashMap<String, Lut3D>()

  fun loadCube(context: Context, lutId: String): Lut3D? {
    cubes[lutId]?.let { return it }
    // DP-04: single validated .cube parser (com.ahstudio.color.lut.CubeParser). The lenient
    // com.vfx parser accepted 4-token rows and skipped unknown keywords - the same LUT file
    // could parse differently on different code paths.
    val lut = runCatching {
      context.applicationContext.assets.open("luts/$lutId.cube").bufferedReader().use {
        CubeParser.parse(it, lutId)
      }
    }.getOrNull() as? Lut3D
    if (lut != null) cubes[lutId] = lut
    return lut
  }

  fun bitmapFor(context: Context, lutId: String): Bitmap? {
    bitmaps[lutId]?.takeIf { !it.isRecycled }?.let { return it }
    val lut = loadCube(context, lutId) ?: return null
    val bmp = toVerticalStrip(lut, DEFAULT_SIZE)
    bitmaps[lutId] = bmp
    return bmp
  }

  fun toVerticalStrip(lut: Lut3D, cubeLength: Int = DEFAULT_SIZE): Bitmap {
    val n = cubeLength.coerceIn(8, 32)
    val w = n
    val h = n * n
    val pixels = IntArray(w * h)
    val sample = FloatArray(3)
    val step = 1f / (n - 1).coerceAtLeast(1)
    for (r in 0 until n) {
      val rNorm = r * step
      for (g in 0 until n) {
        val gNorm = g * step
        for (b in 0 until n) {
          val bNorm = b * step
          val sample = com.ahstudio.color.lut.LutSampler.sampleTrilinear(lut, rNorm, gNorm, bNorm)
          val color = Color.argb(
            255,
            (sample[0].coerceIn(0f, 1f) * 255f).roundToInt(),
            (sample[1].coerceIn(0f, 1f) * 255f).roundToInt(),
            (sample[2].coerceIn(0f, 1f) * 255f).roundToInt()
          )
          pixels[(r * n + g) * w + b] = color
        }
      }
    }
    return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
  }
}
