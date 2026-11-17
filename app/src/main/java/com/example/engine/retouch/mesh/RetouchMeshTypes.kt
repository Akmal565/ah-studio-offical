package com.example.engine.retouch.mesh

import com.ahstudio.face.core.TrackedFace
import com.ahstudio.face.core.Vec2
import kotlin.math.cos
import kotlin.math.sin

/**
 * One detected face for the retouch engine, in NORMALIZED frame space (x,y in 0..1, y down,
 * z in the mesh's relative scale) with per-vertex region labels.
 *
 * [faceKey] is the temporally stable slot ("face_1", "face_2", ...) assigned by
 * [FaceIdentityTracker]; retouch parameters are stored per face key so settings never switch
 * between people. [meshTrackId] is the per-session detector id (informational only).
 *
 * [isApproximate] marks faces built from the box/landmark fallback (no 468-point mesh available);
 * processing is still real and detection-driven, but region boundaries are coarser.
 */
class RetouchFaceMesh(
  val faceKey: String,
  val meshTrackId: Long,
  val vertices: FloatArray,
  val regionIds: IntArray,
  val triangles: IntArray,
  val bounds: FloatArray,
  val confidence: Float,
  val timestampUs: Long,
  val isApproximate: Boolean,
) {
  val vertexCount: Int get() = vertices.size / 3

  fun vx(i: Int): Float = vertices[i * 3]
  fun vy(i: Int): Float = vertices[i * 3 + 1]
  fun vz(i: Int): Float = vertices[i * 3 + 2]

  fun regionOf(i: Int): Int = if (i < regionIds.size) regionIds[i] else REGION_OTHER

  fun centerX(): Float = (bounds[0] + bounds[2]) * 0.5f
  fun centerY(): Float = (bounds[1] + bounds[3]) * 0.5f
  fun width(): Float = (bounds[2] - bounds[0]).coerceAtLeast(1e-4f)
  fun height(): Float = (bounds[3] - bounds[1]).coerceAtLeast(1e-4f)

  fun vertex(i: Int): Vec2 = Vec2(vx(i), vy(i))

  /** Centroid of all vertices whose region matches [region]. */
  fun regionCentroid(region: Int): Vec2? {
    var sx = 0f; var sy = 0f; var n = 0
    for (i in 0 until vertexCount) {
      if (regionOf(i) == region) { sx += vx(i); sy += vy(i); n++ }
    }
    return if (n == 0) null else Vec2(sx / n, sy / n)
  }

  /** Triangles whose three vertices all belong to [region]. */
  fun trianglesOfRegion(region: Int): List<Int> {
    val out = ArrayList<Int>()
    var t = 0
    while (t + 2 < triangles.size) {
      val a = triangles[t]; val b = triangles[t + 1]; val c = triangles[t + 2]
      if (regionOf(a) == region && regionOf(b) == region && regionOf(c) == region) {
        out.add(a); out.add(b); out.add(c)
      }
      t += 3
    }
    return out
  }

  /** Bounding box of a region (normalized l,t,r,b). */
  fun regionBounds(region: Int): FloatArray? {
    var l = 1f; var t = 1f; var r = 0f; var b = 0f; var n = 0
    for (i in 0 until vertexCount) {
      if (regionOf(i) == region) {
        l = minOf(l, vx(i)); t = minOf(t, vy(i)); r = maxOf(r, vx(i)); b = maxOf(b, vy(i)); n++
      }
    }
    return if (n == 0) null else floatArrayOf(l, t, r, b)
  }

  /**
   * Estimates the two iris discs (center + radius, normalized units) from the eye-region
   * geometry. The ML Kit 468-point mesh does not carry dedicated iris points, so the disc is
   * derived geometrically from the eye polygon (center = polygon centroid, radius ~= 0.32 of the
   * eye width) - a documented approximation that still tracks the real detected eye.
   */
  fun irisDiscs(): List<Pair<Vec2, Float>> {
    val left = regionBounds(REGION_EYE) ?: return emptyList()
    // Left/right eye bounds overlap in the flat bounds union; split by x position of eye vertices.
    val xsEye = ArrayList<Float>(); val ysEye = ArrayList<Float>()
    for (i in 0 until vertexCount) if (regionOf(i) == REGION_EYE) { xsEye.add(vx(i)); ysEye.add(vy(i)) }
    if (xsEye.size < 6) return emptyList()
    val minX = xsEye.min(); val maxX = xsEye.max()
    val mid = (minX + maxX) * 0.5f
    val eyes = ArrayList<Pair<Vec2, Float>>(2)
    val groups = listOf({ v: Float -> v < mid }, { v: Float -> v >= mid })
    for (g in groups) {
      var sx = 0f; var sy = 0f; var n = 0
      var gMinX = 1f; var gMaxX = 0f
      for (k in xsEye.indices) {
        if (g(xsEye[k])) { sx += xsEye[k]; sy += ysEye[k]; n++; gMinX = minOf(gMinX, xsEye[k]); gMaxX = maxOf(gMaxX, xsEye[k]) }
      }
      if (n >= 3) {
        val cx = sx / n; val cy = sy / n
        eyes.add(Vec2(cx, cy) to ((gMaxX - gMinX) * 0.32f).coerceIn(0.008f, 0.12f))
      }
    }
    return eyes
  }

  /** One centroid per eyebrow (brow-region vertices split at the face mid-line). */
  fun browCentroids(): List<Vec2> {
    val midX = centerX()
    var lsx = 0f; var lsy = 0f; var ln = 0
    var rsx = 0f; var rsy = 0f; var rn = 0
    for (i in 0 until vertexCount) {
      if (regionOf(i) != REGION_EYEBROW) continue
      if (vx(i) < midX) { lsx += vx(i); lsy += vy(i); ln++ } else { rsx += vx(i); rsy += vy(i); rn++ }
    }
    val out = ArrayList<Vec2>(2)
    if (ln >= 3) out.add(Vec2(lsx / ln, lsy / ln))
    if (rn >= 3) out.add(Vec2(rsx / rn, rsy / rn))
    return out
  }

  /** Inner mouth region (teeth area) derived from the lip polygon extents. */
  fun teethRegion(): FloatArray? {
    val lb = regionBounds(REGION_MOUTH) ?: return null
    val cx = (lb[0] + lb[2]) * 0.5f; val cy = (lb[1] + lb[3]) * 0.5f
    val w = (lb[2] - lb[0]) * 0.52f
    val h = (lb[3] - lb[1]) * 0.30f
    return floatArrayOf(cx - w, cy - h, cx + w, cy + h)
  }

  /**
   * Nostril regions: two small ellipses at the base of the detected nose. The mask baker carves
   * them out of the skin mask (spec: nostrils must never be smoothed/recoloured - doing so
   * fattens the nose and its dark interior smears colour into the skin tone grade).
   *
   * Geometry comes from the REAL nose region when the detector provides one; the fallback mesh
   * always marks a nose base ring, so both detection paths have it. Returns an empty list when
   * no nose geometry exists (never a guessed position at the frame centre).
   */
  fun nostrilRegions(): List<FloatArray> {
    val nb = regionBounds(REGION_NOSE) ?: return emptyList()
    val w = (nb[2] - nb[0]).coerceAtLeast(width() * 0.01f)
    val h = (nb[3] - nb[1]).coerceAtLeast(height() * 0.01f)
    val cx = (nb[0] + nb[2]) * 0.5f
    // Impact: the nostril band is sized from the nose WIDTH (the nose region's height is
    // dominated by the bridge, so scaling by it would carve half the nose).
    val rx = w * 0.16f
    val ry = w * 0.26f
    val cy = nb[3] - ry * 1.1f
    return listOf(
      floatArrayOf(cx - w * 0.22f - rx, cy - ry, cx - w * 0.22f + rx, cy + ry),
      floatArrayOf(cx + w * 0.22f - rx, cy - ry, cx + w * 0.22f + rx, cy + ry),
    )
  }

  /**
   * Convex hull (monotone chain) of the face-boundary vertices, as an ordered normalized ring.
   *
   * Used by the mask baker as a robust face-region fill when a mesh carries no usable triangles.
   * A hull never pinches or self-intersects on the near-convex face outline, unlike an
   * angle-sorted point list (the fallback mesh also carries an interior fan anchor which would
   * corrupt such a list).
   */
  fun faceOvalHull(): List<Vec2> {
    val pts = ArrayList<Vec2>()
    for (i in 0 until vertexCount) if (regionOf(i) == REGION_FACE_BOUNDARY) pts.add(Vec2(vx(i), vy(i)))
    if (pts.size < 3) return emptyList()
    val sorted = pts.sortedWith(compareBy({ it.x }, { it.y }))
    fun cross(o: Vec2, a: Vec2, b: Vec2): Float =
      (a.x - o.x) * (b.y - o.y) - (a.y - o.y) * (b.x - o.x)
    val lower = ArrayList<Vec2>()
    for (p in sorted) {
      while (lower.size >= 2 && cross(lower[lower.size - 2], lower[lower.size - 1], p) <= 0f) {
        lower.removeAt(lower.size - 1)
      }
      lower.add(p)
    }
    val upper = ArrayList<Vec2>()
    for (i in sorted.indices.reversed()) {
      val p = sorted[i]
      while (upper.size >= 2 && cross(upper[upper.size - 2], upper[upper.size - 1], p) <= 0f) {
        upper.removeAt(upper.size - 1)
      }
      upper.add(p)
    }
    lower.removeAt(lower.size - 1)
    upper.removeAt(upper.size - 1)
    return lower + upper
  }

  /** Under-eye bands: horizontal strips below each eye region (eye-bag area). */
  fun underEyeBands(): List<FloatArray> {
    val eyes = irisDiscs()
    if (eyes.isEmpty()) return emptyList()
    return eyes.map { (c, _) ->
      val w = width() * 0.30f; val h = height() * 0.10f
      floatArrayOf(c.x - w * 0.5f, c.y + h * 0.6f, c.x + w * 0.5f, c.y + h * 2.2f)
    }
  }

  companion object {
    // Region ids mirror AdvancedHumanAnalysis.FaceRegion ordinals so no mapping is needed.
    const val REGION_FACE_BOUNDARY = 0
    const val REGION_FOREHEAD = 1
    const val REGION_EYEBROW = 2
    const val REGION_EYE = 3
    const val REGION_NOSE = 4
    const val REGION_CHEEK = 5
    const val REGION_MOUTH = 6
    const val REGION_JAW = 7
    const val REGION_CHIN = 8
    const val REGION_OTHER = 9

    /** Regions that constitute skin (face area minus features). */
    val SKIN_REGIONS = intArrayOf(REGION_FACE_BOUNDARY, REGION_FOREHEAD, REGION_CHEEK, REGION_NOSE, REGION_JAW, REGION_CHIN, REGION_OTHER)
    val FEATURE_REGIONS = intArrayOf(REGION_EYE, REGION_EYEBROW, REGION_MOUTH)
  }
}

/** Supplies tracked face meshes for a clip at a source timestamp (FaceWarpFaceSource analogue). */
interface RetouchFaceSource {
  /**
   * @param blocking true on the export path (deterministic; throws on timeout), false for live
   *                 preview (may return an empty list while analysis runs; holds the last result).
   */
  fun meshAt(clipId: String, sourceTimeUs: Long, blocking: Boolean): List<RetouchFaceMesh>

  /** Bulk-bake the exact export timestamps before the render loop (CapCut-style prewarm). */
  fun warmAll(clipId: String, timesUs: List<Long>, deadlineMs: Long): Int

  /** Fire-and-forget prefetch during the render loop. Must never block or throw. */
  fun requestAhead(clipId: String, timesUs: List<Long>) = Unit
}

/**
 * Assigns temporally stable face slots from per-frame detections. This is temporal tracking
 * consistency (spec section 10) - NOT biometric identity: slots track by centroid continuity
 * with coasts and re-detection, so a face keeps its retouch settings across frames and the
 * settings never silently switch between people.
 */
class FaceIdentityTracker {
  private data class Slot(val key: String, var x: Float, var y: Float, var lastSeenUs: Long)

  private val slots = HashMap<String, HashMap<String, Slot>>() // clipId -> slotKey -> slot
  private val counters = HashMap<String, Int>()

  /** Assigns/updates stable keys for the faces of one frame (in frame order). */
  @Synchronized
  fun assign(clipId: String, centroids: List<Vec2>, timestampUs: Long): List<String> {
    val perClip = slots.getOrPut(clipId) { HashMap() }
    val used = HashSet<String>()
    val out = ArrayList<String>(centroids.size)
    for (c in centroids) {
      var best: Slot? = null; var bestD = Float.MAX_VALUE
      for ((key, slot) in perClip) {
        if (key in used) continue
        val d = (slot.x - c.x) * (slot.x - c.x) + (slot.y - c.y) * (slot.y - c.y)
        if (d < bestD) { bestD = d; best = slot }
      }
      val maxDist = MAX_SLOT_DISTANCE * MAX_SLOT_DISTANCE
      val key = if (best != null && bestD <= maxDist) {
        best!!.x = c.x; best!!.y = c.y; best!!.lastSeenUs = timestampUs; best.key
      } else {
        val n = (counters[clipId] ?: 0) + 1
        counters[clipId] = n
        val k = "face_$n"
        perClip[k] = Slot(k, c.x, c.y, timestampUs)
        k
      }
      used.add(key)
      out.add(key)
    }
    // Expire slots unseen for a while so re-entering faces get fresh slots (bounded map growth).
    // Symmetric |dt| handles backward scrubbing and out-of-order background pre-warming safely.
    val it = perClip.entries.iterator()
    while (it.hasNext()) {
      val e = it.next()
      if (kotlin.math.abs(timestampUs - e.value.lastSeenUs) > SLOT_TTL_US) it.remove()
    }
    return out
  }

  @Synchronized
  fun reset(clipId: String) { slots.remove(clipId); counters.remove(clipId) }

  companion object {
    /** Max centroid jump (fraction of frame) for considering two detections the same face. */
    const val MAX_SLOT_DISTANCE = 0.20f

    /**
     * Audit E3: 3 s used to orphan a slot whenever a face left the frame for longer (an
     * occlusion, a camera pan) - the re-entering person got a FRESH key and silently lost
     * their retouch settings in 2+ face scenes (the single-face alias only covers 1 face).
     * 10 s keeps the slot through normal occlusions while still bounding map growth.
     */
    const val SLOT_TTL_US = 10_000_000L
  }
}
