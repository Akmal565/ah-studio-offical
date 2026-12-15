package com.example.engine.retouch.cleanup

import android.graphics.Bitmap
import android.graphics.Color
import android.util.Log
import com.example.engine.retouch.RetouchNative
import com.example.engine.retouch.core.RetouchConfig
import com.example.engine.retouch.mesh.RetouchFaceMesh
import com.example.engine.retouch.state.RetouchStroke

/**
 * Object & Detail Cleanup engine.
 *
 * Pipeline per evaluation bucket (mirrors the SubjectCutoutStage GPU->CPU->GPU pattern):
 *   1. Build the cleanup mask: painted strokes rasterized on CPU (normalized frame coords),
 *      optionally bound to the face box (tracks the face in video), plus AUTO spot detection
 *      (high-frequency red blobs inside the face region) for the Face Spots tool.
 *   2. Fill: native pyramid push-pull content-aware fill (retouch_jni.cpp); Kotlin fallback with
 *      the same semantics when libah_engine is unavailable.
 *   3. Cache the filled RGBA by (clipId, frameBucket, maskFingerprint) so scrubbing and playback
 *      reuse the work; export uses exact buckets and blocking execution.
 *
 * There is no trained inpainting model bundled (see RetouchModelManager): the fill is a real
 * classical algorithm - structure-propagating pyramid fill + masked diffusion, NOT a blurred patch.
 */
object ObjectCleanupEngine {

  private const val TAG = "ObjectCleanupEngine"
  private const val FILL_LONG_SIDE = 512

  private class CacheEntry(val fingerprint: Long, val bitmap: Bitmap)

  private val cache = LinkedHashMap<String, CacheEntry>()

  /** Mask fingerprint for the current strokes + auto spots.
   *  DP-06: mixed through the shared [com.example.engine.retouch.core.RetouchFingerprint]
   *  primitive (10000 quantization kept). */
  fun maskFingerprint(clipId: String, strokes: List<RetouchStroke>, epoch: Long, spots: List<FloatArray>): Long {
    var h = com.example.engine.retouch.core.RetouchFingerprint.hasher()
    fun mix(v: Int) { h = com.example.engine.retouch.core.RetouchFingerprint.mix(h, v) }
    mix(clipId.hashCode()); mix(epoch.toInt())
    strokes.forEach { s -> s.points.forEach { mix((it * 10000).toInt()) }; mix((s.radius * 10000).toInt()); mix(s.mode.hashCode()) }
    spots.forEach { arr -> arr.forEach { mix((it * 10000).toInt()) } }
    return h
  }

  /** Stroke modes carrying the painting tool id get per-tool semantics; legacy modes are untyped. */
  private val BG_TOOLS = setOf("background_distraction", "background_repair")

  /**
   * Rasterizes strokes into a mask byte array ([outMask], mw x mh). When [bindFace] is set and a
   * face is present, stroke coordinates are face-relative (0..1 inside the face box) so cleanup
   * tracks the face across frames.
   *
   * Per-tool semantics (stroke.mode carries the painting tool id):
   *  - local_removal   -> precise small radius (x0.55)
   *  - object_eraser   -> automatic local mask growth (x1.5)
   *  - background_*    -> painted area is RESTRICTED to the region outside the (dilated) face box
   *  - smart_select    -> tap seeds are GROWN by color-consistent flood select over [floodPixels]
   */
  fun buildMask(
    strokes: List<RetouchStroke>,
    autoSpots: List<FloatArray>,
    outMask: ByteArray,
    mw: Int,
    mh: Int,
    bindFace: Boolean,
    face: RetouchFaceMesh?,
    floodPixels: ByteArray? = null,
    frameW: Int = 0,
    frameH: Int = 0,
    floodTolerance: Float = 0.18f,
  ) {
    java.util.Arrays.fill(outMask, 0)
    val hasBackgroundStrokes = strokes.any { it.mode in BG_TOOLS }
    val bgMask = if (hasBackgroundStrokes) ByteArray(mw * mh) else null
    val fx = face?.let { it.bounds[0] } ?: 0f
    val fy = face?.let { it.bounds[1] } ?: 0f
    val fw = face?.let { (it.bounds[2] - it.bounds[0]).coerceAtLeast(1e-3f) } ?: 1f
    val fh = face?.let { (it.bounds[3] - it.bounds[1]).coerceAtLeast(1e-3f) } ?: 1f

    fun targetFor(mode: String): ByteArray = if (mode in BG_TOOLS && bgMask != null) bgMask else outMask

    fun paint(cx: Float, cy: Float, radius: Float, soft: Boolean, target: ByteArray) {
      val px = (cx * mw).toInt().coerceIn(0, mw - 1)
      val py = (cy * mh).toInt().coerceIn(0, mh - 1)
      val pr = (radius * mw).toInt().coerceAtLeast(1)
      for (y in (py - pr).coerceAtLeast(0)..(py + pr).coerceAtMost(mh - 1)) {
        for (x in (px - pr).coerceAtLeast(0)..(px + pr).coerceAtMost(mw - 1)) {
          val dx = (x - px) / pr.toFloat(); val dy = (y - py) / pr.toFloat()
          val d = kotlin.math.sqrt(dx * dx + dy * dy)
          if (d > 1f) continue
          val v = if (soft) (1f - d).coerceIn(0f, 1f) else 1f
          val i = y * mw + x
          val cur = target[i].toInt() and 0xFF
          val nv = (v * 255f).toInt().coerceIn(0, 255)
          if (nv > cur) target[i] = nv.toByte()
        }
      }
    }

    for (stroke in strokes) {
      if (!stroke.isValid()) continue
      val pts = stroke.points
      val target = targetFor(stroke.mode)
      // Per-tool radius semantics.
      val radius = when (stroke.mode) {
        "local_removal" -> stroke.radius * 0.55f
        "object_eraser" -> stroke.radius * 1.5f
        else -> stroke.radius
      }
      // Paint along the polyline with the stroke radius.
      val step = 2
      var i = 0
      while (i + 1 < pts.size) {
        val x = if (bindFace) fx + pts[i] * fw else pts[i]
        val y = if (bindFace) fy + pts[i + 1] * fh else pts[i + 1]
        paint(x, y, radius, soft = true, target = target)
        if (i + 3 < pts.size) {
          val nx = if (bindFace) fx + pts[i + 2] * fw else pts[i + 2]
          val ny = if (bindFace) fy + pts[i + 3] * fh else pts[i + 3]
          val dist = kotlin.math.hypot((nx - x).toDouble(), (ny - y).toDouble())
          val steps = (dist * mw / step).toInt().coerceIn(1, 64)
          for (s in 1 until steps) {
            val t = s.toFloat() / steps
            paint(x + (nx - x) * t, y + (ny - y) * t, radius, soft = true, target = target)
          }
        }
        i += 2
      }
    }
    for (spot in autoSpots) {
      if (spot.size < 3) continue
      val cx = if (bindFace) fx + spot[0] * fw else spot[0]
      val cy = if (bindFace) fy + spot[1] * fh else spot[1]
      paint(cx, cy, spot[2], soft = false, target = outMask)
    }

    // Background-restricted strokes: keep only what is OUTSIDE the 8%-dilated face box.
    if (bgMask != null && face != null) {
      val ex = fw * 0.08f; val ey = fh * 0.08f
      val l = (fx - ex).coerceIn(0f, 1f); val r = (fx + fw + ex).coerceIn(0f, 1f)
      val t = (fy - ey).coerceIn(0f, 1f); val b = (fy + fh + ey).coerceIn(0f, 1f)
      for (y in 0 until mh) {
        val ny = y / mh.toFloat()
        for (x in 0 until mw) {
          val nx = x / mw.toFloat()
          val inside = nx >= l && nx <= r && ny >= t && ny <= b
          val i = y * mw + x
          if (inside) {
            bgMask[i] = 0
          } else {
            val cur = outMask[i].toInt() and 0xFF
            val v = bgMask[i].toInt() and 0xFF
            if (v > cur) outMask[i] = bgMask[i]
          }
        }
      }
    } else if (bgMask != null) {
      // No face detected: background restriction is impossible - keep the painted area as-is.
      for (i in 0 until mw * mh) {
        val cur = outMask[i].toInt() and 0xFF
        val v = bgMask[i].toInt() and 0xFF
        if (v > cur) outMask[i] = bgMask[i]
      }
    }

    // Smart Select: grow each tap seed into a color-consistent region over the frame pixels.
    if (floodPixels != null && frameW > 1 && frameH > 1) {
      for (stroke in strokes) {
        if (stroke.mode != "smart_select" || !stroke.isValid()) continue
        val sx = (stroke.points[0] * frameW).toInt().coerceIn(0, frameW - 1)
        val sy = (stroke.points[1] * frameH).toInt().coerceIn(0, frameH - 1)
        val grown = RetouchNative.floodSelect(floodPixels, frameW, frameH, sx, sy, floodTolerance) ?: continue
        for (gy in 0 until mh) {
          val py = (gy * frameH / mh).coerceIn(0, frameH - 1)
          for (gx in 0 until mw) {
            val px = (gx * frameW / mw).coerceIn(0, frameW - 1)
            val v = grown[py * frameW + px].toInt() and 0xFF
            if (v > 0) {
              val i = gy * mw + gx
              val cur = outMask[i].toInt() and 0xFF
              if (v > cur) outMask[i] = v.toByte()
            }
          }
        }
      }
    }
  }

  /**
   * Automatic face-spot detection on the analysis bitmap: high-frequency red-dominant blobs
   * inside the face bounds. Returns normalized (x, y, radius) boxes for the mask builder.
   */
  fun detectFaceSpots(bitmap: Bitmap, mesh: RetouchFaceMesh?, maxSpots: Int = 24): List<FloatArray> {
    if (mesh == null || bitmap.width < 32 || bitmap.height < 32) return emptyList()
    val out = ArrayList<FloatArray>(maxSpots)
    val b = mesh.bounds
    val w = bitmap.width; val h = bitmap.height
    val x0 = (b[0] * w).toInt().coerceIn(0, w - 3)
    val x1 = (b[2] * w).toInt().coerceIn(x0 + 2, w - 1)
    val y0 = (b[1] * h).toInt().coerceIn(0, h - 3)
    val y1 = (b[3] * h).toInt().coerceIn(y0 + 2, h - 1)
    val step = maxOf(2, (x1 - x0) / 160)
    val radiusNorm = 0.012f + (0.5f / (mesh.width() * w)) * 0.01f
    var y = y0
    while (y < y1 - step) {
      var x = x0
      while (x < x1 - step) {
        val c = bitmap.getPixel(x, y)
        val cl = bitmap.getPixel((x - step).coerceAtLeast(0), y)
        val cr = bitmap.getPixel((x + step).coerceAtMost(w - 1), y)
        val cu = bitmap.getPixel(x, (y - step).coerceAtLeast(0))
        val cd = bitmap.getPixel(x, (y + step).coerceAtMost(h - 1))
        val red = Color.red(c); val green = Color.green(c); val blue = Color.blue(c)
        val neighborhood = (Color.red(cl) + Color.red(cr) + Color.red(cu) + Color.red(cd)) / 4f
        val highFreq = red - neighborhood
        val redDominance = red - (green + blue) / 2f
        if (highFreq > 26f && redDominance > 34f && red > 90) {
          out.add(floatArrayOf((x + 0.5f) / w, (y + 0.5f) / h, radiusNorm))
          if (out.size >= maxSpots) return out
          x += step * 3 // skip past the detected blob
        }
        x += step
      }
      y += step
    }
    return out
  }

  /**
   * Fills [source] through [mask] (mw x mh bytes) and returns the filled bitmap.
   * Runs on a worker thread (NEVER the GL thread); blocking callers wait for the future.
   */
  fun fill(source: Bitmap, mask: ByteArray, mw: Int, mh: Int, iterations: Int): Bitmap? {
    return try {
      // Scale to the fill budget (interactive responsiveness); the result is upscaled on draw.
      val scale = FILL_LONG_SIDE.toFloat() / maxOf(source.width, source.height).coerceAtLeast(1)
      val sw = (source.width * scale.coerceAtMost(1f)).toInt().coerceAtLeast(16)
      val sh = (source.height * scale.coerceAtMost(1f)).toInt().coerceAtLeast(16)
      val small = if (sw != source.width || sh != source.height)
        Bitmap.createScaledBitmap(source, sw, sh, true) else source
      val pixels = IntArray(sw * sh)
      small.getPixels(pixels, 0, sw, 0, 0, sw, sh)
      val rgba = ByteArray(sw * sh * 4)
      for (i in pixels.indices) {
        val c = pixels[i]
        rgba[i * 4] = Color.red(c).toByte()
        rgba[i * 4 + 1] = Color.green(c).toByte()
        rgba[i * 4 + 2] = Color.blue(c).toByte()
        rgba[i * 4 + 3] = Color.alpha(c).toByte()
      }
      RetouchNative.pyramidFill(rgba, sw, sh, mask, mw, mh, iterations)
      val outPixels = IntArray(sw * sh)
      for (i in outPixels.indices) {
        val r = rgba[i * 4].toInt() and 0xFF
        val g = rgba[i * 4 + 1].toInt() and 0xFF
        val b = rgba[i * 4 + 2].toInt() and 0xFF
        val a = rgba[i * 4 + 3].toInt() and 0xFF
        outPixels[i] = Color.argb(a, r, g, b)
      }
      val filled = Bitmap.createBitmap(outPixels, sw, sh, Bitmap.Config.ARGB_8888)
      if (filled.width != source.width || filled.height != source.height) {
        val up = Bitmap.createScaledBitmap(filled, source.width, source.height, true)
        if (filled !== small && filled !== source) filled.recycle()
        up
      } else filled
    } catch (t: Throwable) {
      Log.w(TAG, "cleanup fill failed", t)
      null
    }
  }

  /** Cache helpers keyed by (clipId, bucket, fingerprint). */
  @Synchronized
  fun cachedFill(clipId: String, bucketUs: Long, fingerprint: Long): Bitmap? {
    val e = cache["$clipId|$bucketUs"] ?: return null
    return if (e.fingerprint == fingerprint) e.bitmap else null
  }

  @Synchronized
  fun putFill(clipId: String, bucketUs: Long, fingerprint: Long, bitmap: Bitmap) {
    cache["$clipId|$bucketUs"] = CacheEntry(fingerprint, bitmap)
    while (cache.size > RetouchConfig.CLEANUP_CACHE_ENTRIES) {
      val first = cache.entries.iterator()
      first.next(); first.remove()
    }
  }

  @Synchronized
  fun invalidate(clipId: String) {
    cache.keys.removeAll { it.startsWith("$clipId|") }
  }

  /** Export bucket quantization (deterministic per export frame grid). */
  fun exportBucketUs(frameKeyUs: Long): Long = frameKeyUs / 100_000L * 100_000L

  /** Preview bucket (coarser, mirrors MaskAnalysisCadence philosophy). */
  fun previewBucketUs(frameKeyUs: Long): Long = frameKeyUs / 200_000L * 200_000L
}
