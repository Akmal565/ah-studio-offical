package com.example.engine.text.effects

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.PorterDuffXfermode
import android.text.Layout
import java.util.Random
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max

/**
 * Shared procedural material factory for [TextEffectPainter]: tileable value-noise tiles,
 * colour-ramped texture tiles, glyph alpha masks and the glyph bottom-edge profiles used by
 * the drip / icicle effects.
 *
 * Every tile is generated once from a fixed seed and cached for the process lifetime, so
 * preview, thumbnails and export all sample byte-identical textures (deterministic output,
 * no per-frame regeneration cost).
 */
internal object TextEffectMaterials {

  // ----------------------------------------------------------------------------------------
  // Tileable value noise
  // ----------------------------------------------------------------------------------------

  private fun smoothstep(t: Float): Float = t * t * (3f - 2f * t)

  /** Tileable 2D value noise on a wrapped [cells] lattice, normalised to 0..1. */
  private fun valueNoise(seed: Long, size: Int, cells: Int): FloatArray {
    val rnd = Random(seed)
    val lattice = FloatArray(cells * cells) { rnd.nextFloat() }
    val out = FloatArray(size * size)
    val scale = cells.toFloat() / size.toFloat()
    for (y in 0 until size) {
      val fy = y * scale
      val y0 = fy.toInt()
      val ty = smoothstep(fy - y0)
      val y1 = (y0 + 1) % cells
      val row0 = (y0 % cells) * cells
      val row1 = y1 * cells
      for (x in 0 until size) {
        val fx = x * scale
        val x0 = fx.toInt()
        val tx = smoothstep(fx - x0)
        val x1 = (x0 + 1) % cells
        val v00 = lattice[row0 + x0]
        val v10 = lattice[row0 + x1]
        val v01 = lattice[row1 + x0]
        val v11 = lattice[row1 + x1]
        val a = v00 + (v10 - v00) * tx
        val b = v01 + (v11 - v01) * tx
        out[y * size + x] = a + (b - a) * ty
      }
    }
    return out
  }

  /** Fractal Brownian motion over [valueNoise] octaves, result normalised to 0..1. */
  private fun fbm(seed: Long, size: Int, baseCells: Int, octaves: Int, persistence: Float): FloatArray {
    val out = FloatArray(size * size)
    var amp = 1f
    var total = 0f
    var cells = baseCells
    var s = seed
    for (o in 0 until octaves) {
      val n = valueNoise(s, size, cells)
      for (i in out.indices) out[i] += n[i] * amp
      total += amp
      amp *= persistence
      cells = (cells * 2).coerceAtMost(size / 2)
      s = s * 31L + 17L
    }
    var min = Float.MAX_VALUE
    var maxV = -Float.MAX_VALUE
    for (v in out) {
      if (v < min) min = v
      if (v > maxV) maxV = v
    }
    val inv = 1f / max(1e-6f, maxV - min)
    for (i in out.indices) out[i] = (out[i] - min) * inv
    return out
  }

  private fun toBitmap(values: FloatArray, size: Int): Bitmap {
    val px = IntArray(size * size)
    for (i in px.indices) {
      val v = (values[i] * 255f).toInt().coerceIn(0, 255)
      px[i] = 0xFF000000.toInt() or (v shl 16) or (v shl 8) or v
    }
    return Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888)
  }

  /**
   * Greyscale tileable fBm tile. [yStretch] > 1 stretches the pattern vertically (flames
   * lick upwards), implemented by sampling the square tile anisotropically.
   */
  fun noiseTile(key: String, seed: Long, size: Int = 128, baseCells: Int = 4, octaves: Int = 4, persistence: Float = 0.55f): Bitmap {
    tileCache.get(key)?.let { return it }
    val bmp = toBitmap(fbm(seed, size, baseCells, octaves, persistence), size)
    tileCache.put(key, bmp)
    return bmp
  }

  /** Ridged noise (1 - |2n-1|): bright thin veins on dark ground - lava cracks. */
  fun ridgedTile(key: String, seed: Long, size: Int = 128, baseCells: Int = 5, octaves: Int = 4): Bitmap {
    tileCache.get(key)?.let { return it }
    val n = fbm(seed, size, baseCells, octaves, 0.5f)
    val out = FloatArray(n.size)
    var min = Float.MAX_VALUE
    var maxV = -Float.MAX_VALUE
    for (i in n.indices) {
      out[i] = 1f - abs(2f * n[i] - 1f)
      if (out[i] < min) min = out[i]
      if (out[i] > maxV) maxV = out[i]
    }
    val inv = 1f / max(1e-6f, maxV - min)
    for (i in out.indices) out[i] = (out[i] - min) * inv
    val bmp = toBitmap(out, size)
    tileCache.put(key, bmp)
    return bmp
  }

  /** Horizontal brushed-steel grain: streaky per-row 1D noise. */
  fun brushedTile(key: String, seed: Long, size: Int = 96): Bitmap {
    tileCache.get(key)?.let { return it }
    val rnd = Random(seed)
    val rowPhase = FloatArray(size) { rnd.nextFloat() * 64f }
    val rowBright = FloatArray(size) { 0.55f + rnd.nextFloat() * 0.45f }
    val px = IntArray(size * size)
    val samples = FloatArray(size)
    for (row in 0 until size) {
      // 1D value noise along x for this row (wrapped), amplitude varies per row.
      val cells = 16
      val lattice = FloatArray(cells) { rnd.nextFloat() }
      for (x in 0 until size) {
        val fx = x / size.toFloat() * cells
        val x0 = fx.toInt() % cells
        val x1 = (x0 + 1) % cells
        val tx = smoothstep(fx - x0.toInt())
        samples[x] = (lattice[x0] + (lattice[x1] - lattice[x0]) * tx)
      }
      for (x in 0 until size) {
        val v = ((samples[(x + rowPhase[row].toInt()) % size] * 0.65f + rowBright[row] * 0.35f) * 255f).toInt().coerceIn(0, 255)
        px[row * size + x] = 0xFF000000.toInt() or (v shl 16) or (v shl 8) or v
      }
    }
    val bmp = Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888)
    tileCache.put(key, bmp)
    return bmp
  }

  // ----------------------------------------------------------------------------------------
  // Colour ramps (map tile luminance -> ARGB, alpha included)
  // ----------------------------------------------------------------------------------------

  /** Maps each pixel's luminance through [stops] (position 0..1 -> ARGB, alpha honoured). */
  fun ramp(src: Bitmap, stops: List<Pair<Float, Int>>): Bitmap {
    val key = "ramp:${System.identityHashCode(src)}:${stops.hashCode()}"
    tileCache.get(key)?.let { return it }
    val w = src.width
    val h = src.height
    val srcPx = IntArray(w * h)
    src.getPixels(srcPx, 0, w, 0, 0, w, h)
    val outPx = IntArray(w * h)
    val sorted = stops.sortedBy { it.first }
    for (i in srcPx.indices) {
      val v = (srcPx[i] and 0xFF) / 255f
      var c0 = sorted.first()
      var c1 = sorted.last()
      var t = 0f
      if (v <= sorted.first().first) {
        c0 = sorted.first(); c1 = sorted.first()
      } else if (v >= sorted.last().first) {
        c0 = sorted.last(); c1 = sorted.last()
      } else {
        for (j in 0 until sorted.size - 1) {
          if (v >= sorted[j].first && v <= sorted[j + 1].first) {
            c0 = sorted[j]; c1 = sorted[j + 1]
            t = (v - c0.first) / max(1e-6f, c1.first - c0.first)
            break
          }
        }
      }
      val a = lerp(c0.second ushr 24, c1.second ushr 24, t)
      val r = lerp((c0.second shr 16) and 0xFF, (c1.second shr 16) and 0xFF, t)
      val g = lerp((c0.second shr 8) and 0xFF, (c1.second shr 8) and 0xFF, t)
      val b = lerp(c0.second and 0xFF, c1.second and 0xFF, t)
      outPx[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
    }
    val out = Bitmap.createBitmap(outPx, w, h, Bitmap.Config.ARGB_8888)
    tileCache.put(key, out)
    return out
  }

  private fun lerp(a: Int, b: Int, t: Float): Int = (a + ((b - a) * t).toInt().coerceIn(-(1 shl 20), 1 shl 20)).coerceIn(0, 255)

  // ----------------------------------------------------------------------------------------
  // Glyph masks and compositing
  // ----------------------------------------------------------------------------------------

  /**
   * Renders [layout] as an opaque white glyph mask sized (w + 2*pad) x (h + 2*pad).
   * [blurPx] > 0 feathers the mask (smoke). The layout draws through the caller's paint,
   * exactly like TextLayerRenderer's own passes do.
   */
  fun buildMask(layout: Layout, paint: Paint, w: Float, h: Float, pad: Float, blurPx: Float = 0f): Bitmap {
    val bw = ceil(w + pad * 2f).toInt().coerceIn(1, 2048)
    val bh = ceil(h + pad * 2f).toInt().coerceIn(1, 2048)
    val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
    val c = Canvas(bmp)
    val savedColor = paint.color
    val savedStyle = paint.style
    val savedShader = paint.shader
    val savedFilter = paint.maskFilter
    val savedShadow = paint as? Paint
    paint.color = 0xFFFFFFFF.toInt()
    paint.style = Paint.Style.FILL
    paint.shader = null
    paint.maskFilter = if (blurPx > 0.2f) BlurMaskFilter(blurPx, BlurMaskFilter.Blur.NORMAL) else null
    c.save()
    c.translate(pad, pad)
    layout.draw(c)
    c.restore()
    paint.color = savedColor
    paint.style = savedStyle
    paint.shader = savedShader
    paint.maskFilter = savedFilter
    return bmp
  }

  /** Composites [drawFill] (fills the whole layer) masked down to [mask] (DST_IN). */
  fun maskFill(mask: Bitmap, drawFill: (Canvas) -> Unit): Bitmap {
    val out = Bitmap.createBitmap(mask.width, mask.height, Bitmap.Config.ARGB_8888)
    val c = Canvas(out)
    drawFill(c)
    val xfer = Paint(Paint.ANTI_ALIAS_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) }
    c.drawBitmap(mask, 0f, 0f, xfer)
    return out
  }

  /** Draws [bmp] tinted with [tint] (SRC_IN filter), preserving its alpha shape. */
  fun tintedPaint(tint: Int, alphaScale: Float = 1f): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    colorFilter = PorterDuffColorFilter(tint, PorterDuff.Mode.SRC_IN)
    alpha = (alphaScale * 255f).toInt().coerceIn(0, 255)
  }

  /**
   * Bottom silhouette of a glyph mask: for every column, the lowest row with alpha > [thr].
   * Used to anchor blood/paint drips and ice icicles to the real letterforms.
   * Returns an IntArray of length bitmap width (value -1 = empty column).
   */
  fun bottomProfile(mask: Bitmap, thr: Int = 48): IntArray {
    val w = mask.width
    val h = mask.height
    val px = IntArray(w * h)
    mask.getPixels(px, 0, w, 0, 0, w, h)
    val out = IntArray(w) { -1 }
    for (x in 0 until w) {
      for (y in h - 1 downTo 0) {
        if ((px[y * w + x] ushr 24) > thr) {
          out[x] = y
          break
        }
      }
    }
    return out
  }

  /** Top silhouette - used by rising sparks and smoke wisps. */
  fun topProfile(mask: Bitmap, thr: Int = 48): IntArray {
    val w = mask.width
    val h = mask.height
    val px = IntArray(w * h)
    mask.getPixels(px, 0, w, 0, 0, w, h)
    val out = IntArray(w) { -1 }
    for (x in 0 until w) {
      for (y in 0 until h) {
        if ((px[y * w + x] ushr 24) > thr) {
          out[x] = y
          break
        }
      }
    }
    return out
  }

  /** Picks [count] random points strictly inside the glyph mask (alpha > 128). */
  fun insidePoints(mask: Bitmap, count: Int, rnd: Random): List<Pair<Float, Float>> {
    val w = mask.width
    val h = mask.height
    val px = IntArray(w * h)
    mask.getPixels(px, 0, w, 0, 0, w, h)
    val inside = mutableListOf<Pair<Float, Float>>()
    for (y in 0 until h) {
      for (x in 0 until w) {
        if ((px[y * w + x] ushr 24) > 128) inside.add((x + 0.5f) to (y + 0.5f))
      }
    }
    if (inside.isEmpty()) return emptyList()
    val out = mutableListOf<Pair<Float, Float>>()
    repeat(count) { out.add(inside[rnd.nextInt(inside.size)]) }
    return out
  }

  /** Picks up to [count] well-spread columns whose profile entry is >= [minY]. */
  fun pickAnchors(profile: IntArray, count: Int, minSpacing: Int, rnd: Random, minY: Int): List<Int> {
    val candidates = profile.withIndex().filter { it.value >= minY }.map { it.index }
    if (candidates.isEmpty()) return emptyList()
    val chosen = mutableListOf<Int>()
    var guard = 0
    while (chosen.size < count && guard < count * 40) {
      guard++
      val x = candidates[rnd.nextInt(candidates.size)]
      if (chosen.all { abs(it - x) >= minSpacing }) chosen.add(x)
    }
    return chosen
  }

  // ----------------------------------------------------------------------------------------
  // Layer cache (composed effect bitmaps reused across frames)
  // ----------------------------------------------------------------------------------------

  private val tileCache = android.util.LruCache<String, Bitmap>(24)

  /** A composed effect layer plus the padding (px) around the glyph box it was built with. */
  class CachedLayer(
    val bmp: Bitmap,
    val padLeft: Float,
    val padTop: Float,
    val padRight: Float,
    val padBottom: Float
  )

  /**
   * LRU for composed per-clip effect layers. Keyed by effect + text + geometry so a static
   * playing clip hits the cache every frame; the byte budget keeps worst-case memory ~32MB.
   */
  val layerCache = object : android.util.LruCache<String, CachedLayer>(32 * 1024 * 1024) {
    override fun sizeOf(key: String, value: CachedLayer): Int = value.bmp.byteCount
  }

  fun clearCaches() {
    tileCache.evictAll()
    layerCache.evictAll()
  }
}
