package com.example.ui.components.filter

import android.content.Context
import android.graphics.Bitmap
import com.ahstudio.color.lut.CubeParser
import com.ahstudio.color.lut.Lut3D
import java.util.concurrent.ConcurrentHashMap

/**
 * CPU preview of a bundled .cube LUT on a small thumbnail, so each LUT look card shows the
 * look it will actually produce (trilinear sampling, same maths as the GPU path). Thumbnails are
 * tiny (96px), so this is a few thousand samples; callers run it off the main thread.
 */
object LutLookPreview {
  private val luts = ConcurrentHashMap<String, Lut3D>()

  fun loadLut(context: Context, lutId: String): Lut3D? {
    luts[lutId]?.let { return it }
    val lut = runCatching {
      // DP-04: single validated .cube parser (see LutStripBaker).
      context.applicationContext.assets.open("luts/$lutId.cube").bufferedReader().use {
        CubeParser.parse(it, lutId) as? Lut3D ?: throw IllegalArgumentException("1D LUTs are not supported for looks")
      }
    }.getOrNull()
    if (lut != null) luts[lutId] = lut
    return lut
  }

  /** Returns a new bitmap graded by [lut]; the source is never modified. */
  fun apply(source: Bitmap, lut: Lut3D): Bitmap {
    val w = source.width
    val h = source.height
    val px = IntArray(w * h)
    source.getPixels(px, 0, w, 0, 0, w, h)
    for (i in px.indices) {
      val c = px[i]
      val out = com.ahstudio.color.lut.LutSampler.sampleTrilinear(
        lut, ((c shr 16) and 0xFF) / 255f, ((c shr 8) and 0xFF) / 255f, (c and 0xFF) / 255f
      )
      val r = (out[0].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
      val g = (out[1].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
      val b = (out[2].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
      px[i] = (c and 0xFF000000.toInt()) or (r shl 16) or (g shl 8) or b
    }
    return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
  }
}
