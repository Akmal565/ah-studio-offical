package com.example.engine.retouch.core

import com.ahstudio.face.core.Vec2
import com.example.engine.retouch.mesh.RetouchFaceMesh
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * CPU rasterizer that turns a [RetouchFaceMesh] into the per-region mask textures the retouch
 * shaders consume. Pure Kotlin (no Android graphics): output is RGBA byte buffers uploaded by
 * the render engine as GL textures.
 *
 * Channel packing (tex1 / tex2):
 *   tex1.R = skin (face area minus eyes/brows/lips, features dilated so they are protected)
 *   tex1.G = eye regions
 *   tex1.B = lip region
 *   tex1.A = under-eye bands
 *   tex2.R = teeth (inner mouth)
 *   tex2.G = eyebrows
 *   tex2.B = face-contour ring (shading band along the mesh boundary)
 *   tex2.A = foundation support (skin slightly dilated for makeup layers)
 *
 * All masks are feathered (2px box blur at the bake resolution) so edges blend naturally.
 */
object RetouchMaskBaker {

  class MaskBake(
    val tex1: ByteArray,
    val tex2: ByteArray,
    val edge: Int,
    val fingerprint: Long,
  ) {
    /** Rasterizes an arbitrary normalized-space polygon ring into a single-channel mask. */
    companion object {
      const val CH_SKIN = 0; const val CH_EYE = 1; const val CH_LIP = 2; const val CH_UNDER_EYE = 3
      const val CH_TEETH = 4; const val CH_BROW = 5; const val CH_CONTOUR = 6; const val CH_FOUNDATION = 7
    }
  }

  fun bake(mesh: RetouchFaceMesh, edge: Int, fingerprint: Long): MaskBake {
    val tex1 = ByteArray(edge * edge * 4)
    val tex2 = ByteArray(edge * edge * 4)
    val skin = FloatArray(edge * edge)
    val eye = FloatArray(edge * edge)
    val lip = FloatArray(edge * edge)
    val underEye = FloatArray(edge * edge)
    val teeth = FloatArray(edge * edge)
    val brow = FloatArray(edge * edge)
    val contour = FloatArray(edge * edge)
    val foundation = FloatArray(edge * edge)
    val nostril = FloatArray(edge * edge)

    // 1) Feature + face regions.
    rasterizeRegion(mesh, RetouchFaceMesh.REGION_EYE, edge, eye)
    fillFeatureLoops(mesh, RetouchFaceMesh.REGION_EYE, edge, eye, splitLeftRight = true, hullShrink = EYE_HULL_SHRINK)
    rasterizeRegion(mesh, RetouchFaceMesh.REGION_MOUTH, edge, lip)
    fillFeatureHull(mesh, RetouchFaceMesh.REGION_MOUTH, edge, lip)
    rasterizeRegionMajority(mesh, RetouchFaceMesh.REGION_EYEBROW, 2, edge, brow)
    //
    // FACE REGION (root cause of the "preset applied but the skin barely changes" report):
    // the previous version rasterized the foundation from the SKIN-REGION VOCABULARY -
    // triangles whose three vertices ALL shared one label (foundation/boundary, forehead,
    // cheek, nose, jaw, chin, other). A real 468-point mesh is tessellated continuously, so
    // every triangle that straddles two region labels was dropped: the foundation mask came
    // out as a patchwork of region-sized islands instead of the face. Only the interior of
    // each blob carried the effect, the rest of the cheek/forehead/jaw was untouched, and
    // after feathering the mask amplitude collapsed - a selected skin preset changed a
    // fraction of the face instead of the face.
    //
    // The mesh triangles ARE the face surface (ML Kit's FACE_MESH triangulation covers the
    // face oval and the feature interiors, never hair or background), so the foundation is
    // rasterized from ALL triangles and the features are then CARVED OUT by the exclusion
    // masks below. Region labels are still used for the feature masks and as a fallback when
    // a detector reports no triangles at all (then the landmark oval hull is filled).
    rasterizeAllTriangles(mesh, edge, foundation)
    if (isEmptyMask(foundation)) {
      for (r in RetouchFaceMesh.SKIN_REGIONS) rasterizeRegion(mesh, r, edge, foundation)
      fillPolygon(mesh.faceOvalHull(), edge, foundation)
    }
    // 468-point FaceMesh FACE_OVAL stops just above the eyebrows, leaving the upper forehead
    // unmasked. When detected eye/chin geometry shows a truncated forehead, bridge a smooth
    // face-oriented forehead arch up to the anatomical hairline proportion.
    extendForeheadIfNeeded(mesh, edge, foundation)

    // Nostrils are excluded from the skin mask (they are never smoothed/recoloured).
    for (n in mesh.nostrilRegions()) fillEllipseBand(n, edge, nostril)

    // Scale feature protection and boundary feathering to the face's actual pixel size in the
    // bake grid so distant/small faces do not get swallowed by dilation and close-ups stay smooth.
    // Mask-coverage audit 2026-11-24: the eye dilation is capped at 1px (was up to 3) and the
    // brow dilation at 2px (was up to 3) - a 2-3px swell of BOTH feature rings at the 256px bake
    // resolution swallowed the narrow band of eyelid/socket skin between the brow bottom and the
    // eye top (the reported "skin around both eyes is missing"). The eyeball itself stays fully
    // protected: its exclusion is the eye triangles + a slightly shrunk hull + 1px dilation.
    val facePx = (mesh.width() * edge).coerceAtLeast(8f)
    val eyeDilatePx = (facePx * 0.014f).toInt().coerceIn(1, 1)
    val browDilatePx = (facePx * 0.014f).toInt().coerceIn(1, 2)
    val lipDilatePx = (facePx * 0.014f).toInt().coerceIn(1, 3)
    val nostrilDilatePx = (facePx * 0.008f).toInt().coerceIn(1, 2)
    val regionFeatherPasses = when {
      facePx < 48f -> 1
      facePx < 90f -> 2
      else -> FEATHER_PASSES_REGION
    }
    val featureFeatherPasses = if (facePx < 64f) 1 else FEATHER_PASSES_FEATURE

    // Skin = face area minus features (with a small dilation of the exclusions so eyes, brows,
    // lashes, lips and nostrils are protected from smoothing).
    val eyeD = FloatArray(edge * edge); val browD = FloatArray(edge * edge); val lipD = FloatArray(edge * edge)
    val nostrilD = FloatArray(edge * edge)
    dilate(eye, edge, eyeDilatePx, eyeD); dilate(brow, edge, browDilatePx, browD); dilate(lip, edge, lipDilatePx, lipD)
    dilate(nostril, edge, nostrilDilatePx, nostrilD)
    for (i in skin.indices) {
      val excl = max(max(eyeD[i], browD[i]), max(lipD[i], nostrilD[i]))
      skin[i] = (foundation[i] * (1f - excl)).coerceIn(0f, 1f)
    }

    // 2) Under-eye bands (below each iris).
    val bands = mesh.underEyeBands()
    for (bnd in bands) fillEllipseBand(bnd, edge, underEye)

    // 3) Teeth = inner mouth ellipse.
    mesh.teethRegion()?.let { fillEllipseBand(it, edge, teeth) }

    // 4) Face-contour shading ring: boundary band = erode(foundation) subtracted from foundation.
    val inner = FloatArray(edge * edge)
    erode(foundation, edge, CONTOUR_BAND_PX, inner)
    for (i in contour.indices) contour[i] = (foundation[i] - inner[i]).coerceIn(0f, 1f)

    // 5) Feather everything, then pack. Skin/foundation/contour get a smooth feather; feature
    //    masks stay tighter so eyes/brows/lips remain protected without a hard step.
    blur(skin, edge, regionFeatherPasses); blur(eye, edge, featureFeatherPasses)
    blur(lip, edge, featureFeatherPasses); blur(underEye, edge, featureFeatherPasses)
    blur(teeth, edge, featureFeatherPasses); blur(brow, edge, featureFeatherPasses)
    blur(contour, edge, regionFeatherPasses); blur(foundation, edge, regionFeatherPasses)
    pack(tex1, edge, skin, eye, lip, underEye)
    pack(tex2, edge, teeth, brow, contour, foundation)
    return MaskBake(tex1, tex2, edge, fingerprint)
  }

  /**
   * Makeup support texture (tex3): derived feature geometry the makeup layers need beyond the
   * semantic mesh regions. R = cheek discs (blush/highlight/cheek contour), G = lid bands
   * (eyeshadow/eyeliner), B = nose-side strips (nose contour), A = zero (custom brush mask is
   * uploaded separately by the render engine).
   */
  fun bakeSupport(mesh: RetouchFaceMesh, edge: Int, fingerprint: Long): ByteArray {
    val tex = ByteArray(edge * edge * 4)
    val cheek = FloatArray(edge * edge)
    val lid = FloatArray(edge * edge)
    val nose = FloatArray(edge * edge)

    val b = mesh.bounds
    val w = (b[2] - b[0]).coerceAtLeast(1e-4f)
    val h = (b[3] - b[1]).coerceAtLeast(1e-4f)
    val cheekL = mesh.regionCentroid(RetouchFaceMesh.REGION_CHEEK)
      ?: com.ahstudio.face.core.Vec2(b[0] + w * 0.28f, b[1] + h * 0.55f)
    val cheekR = com.ahstudio.face.core.Vec2(b[0] + w - (cheekL.x - b[0]), cheekL.y)
    // Cheek discs (radial falloff, soft edges).
    for (c in listOf(cheekL, cheekR)) {
      val cx = c.x * edge; val cy = c.y * edge
      val rx = w * 0.22f * edge; val ry = h * 0.16f * edge
      fillDisc(cheek, edge, cx, cy, rx, ry)
    }
    // Lid bands: upper half of each eye region dilated upward.
    val eyes = mesh.irisDiscs()
    for ((c, _) in eyes) {
      val cx = c.x * edge; val cy = (c.y - h * 0.015f) * edge
      val rx = w * 0.13f * edge; val ry = h * 0.055f * edge
      fillDisc(lid, edge, cx, cy, rx, ry)
    }
    // Nose-side strips.
    val noseC = mesh.regionCentroid(RetouchFaceMesh.REGION_NOSE) ?: com.ahstudio.face.core.Vec2(b[0] + w * 0.5f, b[1] + h * 0.6f)
    val nx = noseC.x * edge; val ny = noseC.y * edge
    val off = w * 0.07f * edge
    fillDisc(nose, edge, nx - off, ny, w * 0.035f * edge, h * 0.10f * edge)
    fillDisc(nose, edge, nx + off, ny, w * 0.035f * edge, h * 0.10f * edge)

    blur(cheek, edge, FEATHER_PASSES_REGION); blur(lid, edge, FEATHER_PASSES_FEATURE); blur(nose, edge, FEATHER_PASSES_FEATURE)
    var o = 0
    for (i in 0 until edge * edge) {
      tex[o] = toByte(cheek[i]); tex[o + 1] = toByte(lid[i]); tex[o + 2] = toByte(nose[i]); tex[o + 3] = 0
      o += 4
    }
    return tex
  }

  private fun fillDisc(out: FloatArray, edge: Int, cx: Float, cy: Float, rx: Float, ry: Float) {
    val minX = max(0, (cx - rx).toInt()); val maxX = min(edge - 1, (cx + rx).toInt() + 1)
    val minY = max(0, (cy - ry).toInt()); val maxY = min(edge - 1, (cy + ry).toInt() + 1)
    for (py in minY..maxY) for (px in minX..maxX) {
      val dx = (px + 0.5f - cx) / rx; val dy = (py + 0.5f - cy) / ry
      val d = sqrt(dx * dx + dy * dy)
      if (d <= 1f) {
        val v = (1f - d).coerceIn(0f, 1f)
        val i = py * edge + px
        if (v > out[i]) out[i] = v
      }
    }
  }

  /** Depth proxy: interpolates vertex z over the face triangles (drives the relighting normals). */
  fun bakeDepth(mesh: RetouchFaceMesh, edge: Int): FloatArray {
    val depth = FloatArray(edge * edge)
    var zMin = Float.MAX_VALUE; var zMax = -Float.MAX_VALUE
    for (i in 0 until mesh.vertexCount) {
      val z = mesh.vz(i)
      if (z < zMin) zMin = z
      if (z > zMax) zMax = z
    }
    val range = (zMax - zMin).coerceAtLeast(1e-5f)
    var t = 0
    while (t + 2 < mesh.triangles.size) {
      rasterizeTri(mesh, mesh.triangles[t], mesh.triangles[t + 1], mesh.triangles[t + 2], edge) { px, py, w0, w1, w2 ->
        val i = py * edge + px
        val z = mesh.vz(mesh.triangles[t]) * w0 + mesh.vz(mesh.triangles[t + 1]) * w1 + mesh.vz(mesh.triangles[t + 2]) * w2
        val nz = ((z - zMin) / range).coerceIn(0f, 1f)
        if (nz > depth[i]) depth[i] = nz
      }
      t += 3
    }
    blur(depth, edge)
    // Fill remaining holes inside the face with the nearest value via a few push passes.
    for (pass in 0 until 6) {
      val copy = depth.copyOf()
      for (y in 1 until edge - 1) for (x in 1 until edge - 1) {
        val i = y * edge + x
        if (copy[i] <= 0f) {
          val n = maxOf(copy[i - 1], copy[i + 1], copy[i - edge], copy[i + edge])
          depth[i] = n
        }
      }
    }
    return depth
  }

  // ---- triangle rasterization ---------------------------------------------------------------

  private inline fun rasterizeTri(
    mesh: RetouchFaceMesh, a: Int, b: Int, c: Int, edge: Int,
    onPixel: (px: Int, py: Int, w0: Float, w1: Float, w2: Float) -> Unit,
  ) {
    val ax = mesh.vx(a) * edge; val ay = mesh.vy(a) * edge
    val bx = mesh.vx(b) * edge; val by = mesh.vy(b) * edge
    val cx = mesh.vx(c) * edge; val cy = mesh.vy(c) * edge
    val minX = max(0, min(min(ax, bx), cx).toInt()); val maxX = min(edge - 1, max(max(ax, bx), cx).toInt() + 1)
    val minY = max(0, min(min(ay, by), cy).toInt()); val maxY = min(edge - 1, max(max(ay, by), cy).toInt() + 1)
    val area = (bx - ax) * (cy - ay) - (by - ay) * (cx - ax)
    if (kotlin.math.abs(area) < 1e-6f) return
    val inv = 1f / area
    for (py in minY..maxY) {
      val pyf = py + 0.5f
      for (px in minX..maxX) {
        val pxf = px + 0.5f
        val w0 = ((bx - pxf) * (cy - pyf) - (by - pyf) * (cx - pxf)) * inv
        val w1 = ((cx - pxf) * (ay - pyf) - (cy - pyf) * (ax - pxf)) * inv
        val w2 = 1f - w0 - w1
        if (w0 >= -0.02f && w1 >= -0.02f && w2 >= -0.02f) onPixel(px, py, w0, w1, w2)
      }
    }
  }

  private fun rasterizeRegion(mesh: RetouchFaceMesh, region: Int, edge: Int, out: FloatArray) {
    val tris = mesh.trianglesOfRegion(region)
    var t = 0
    while (t + 2 < tris.size) {
      rasterizeTri(mesh, tris[t], tris[t + 1], tris[t + 2], edge) { px, py, _, _, _ ->
        out[py * edge + px] = 1f
      }
      t += 3
    }
  }

  /**
   * Rasterizes triangles where at least [minCount] vertices belong to [region]. Prevents thin
   * contour bands (e.g. eyebrows on 468-point meshes) from dropping straddling triangles.
   */
  private fun rasterizeRegionMajority(
    mesh: RetouchFaceMesh, region: Int, minCount: Int, edge: Int, out: FloatArray,
  ) {
    val tris = mesh.triangles
    var t = 0
    while (t + 2 < tris.size) {
      val a = tris[t]; val b = tris[t + 1]; val c = tris[t + 2]
      var cnt = 0
      if (mesh.regionOf(a) == region) cnt++
      if (mesh.regionOf(b) == region) cnt++
      if (mesh.regionOf(c) == region) cnt++
      if (cnt >= minCount) {
        rasterizeTri(mesh, a, b, c, edge) { px, py, _, _, _ -> out[py * edge + px] = 1f }
      }
      t += 3
    }
  }

  /** Fills closed convex hulls of left/right feature clusters (e.g. eye interiors). */
  private fun fillFeatureLoops(
    mesh: RetouchFaceMesh, region: Int, edge: Int, out: FloatArray, splitLeftRight: Boolean,
    hullShrink: Float = 1f,
  ) {
    val pts = ArrayList<Vec2>()
    for (i in 0 until mesh.vertexCount) if (mesh.regionOf(i) == region) pts.add(mesh.vertex(i))
    if (pts.size < 3) return
    if (!splitLeftRight) {
      fillPolygon(shrinkHull(convexHull(pts), hullShrink), edge, out)
      return
    }
    var minX = 1f; var maxX = 0f; var minY = 1f; var maxY = 0f
    for (p in pts) {
      if (p.x < minX) minX = p.x; if (p.x > maxX) maxX = p.x
      if (p.y < minY) minY = p.y; if (p.y > maxY) maxY = p.y
    }
    val splitByX = (maxX - minX) >= (maxY - minY)
    val mid = if (splitByX) (minX + maxX) * 0.5f else (minY + maxY) * 0.5f
    val g1 = pts.filter { if (splitByX) it.x < mid else it.y < mid }
    val g2 = pts.filter { if (splitByX) it.x >= mid else it.y >= mid }
    if (g1.size >= 3) fillPolygon(shrinkHull(convexHull(g1), hullShrink), edge, out)
    if (g2.size >= 3) fillPolygon(shrinkHull(convexHull(g2), hullShrink), edge, out)
  }

  /**
   * Pulls a convex hull's vertices toward the hull centroid by [shrink] (1 = unchanged).
   *
   * Eye-socket fix (mask-coverage audit 2026-11-24): the eye exclusion used the FULL convex
   * hull of the eye-region points. A 468-point mesh's eye group includes the upper/lower lid
   * rings, so the hull is the widest almond the detector draws - dilated on top, it covered the
   * eyelid skin and the socket rim around the eyeball, leaving a hard "no retouch" ring around
   * each eye. The hull is now pulled 12% toward its centroid ([EYE_HULL_SHRINK] = 0.88): the
   * eyeball interior stays fully excluded (the eye triangles are rasterized first and the hull
   * is the fallback fill for meshes without eye triangles), while the socket skin between the
   * lid rings and the brows/cheeks returns to the skin mask.
   */
  private fun shrinkHull(hull: List<Vec2>, shrink: Float): List<Vec2> {
    if (hull.size < 3 || shrink >= 0.999f) return hull
    var sx = 0f; var sy = 0f
    for (p in hull) { sx += p.x; sy += p.y }
    val cx = sx / hull.size; val cy = sy / hull.size
    return hull.map { Vec2(cx + (it.x - cx) * shrink, cy + (it.y - cy) * shrink) }
  }

  private fun fillFeatureHull(mesh: RetouchFaceMesh, region: Int, edge: Int, out: FloatArray) {
    fillFeatureLoops(mesh, region, edge, out, splitLeftRight = false)
  }

  /**
   * Extends the forehead arch upward when a 468-point mesh's FACE_OVAL stops just above the
   * eyebrows, ensuring full forehead coverage aligned with the face's orientation and width.
   */
  private fun extendForeheadIfNeeded(mesh: RetouchFaceMesh, edge: Int, foundation: FloatArray) {
    val eyes = mesh.irisDiscs()
    if (eyes.size != 2) return
    val boundary = ArrayList<Vec2>()
    for (i in 0 until mesh.vertexCount) {
      if (mesh.regionOf(i) == RetouchFaceMesh.REGION_FACE_BOUNDARY) boundary.add(mesh.vertex(i))
    }
    if (boundary.size < 6) return
    val mouthC = mesh.regionCentroid(RetouchFaceMesh.REGION_MOUTH)
      ?: mesh.regionCentroid(RetouchFaceMesh.REGION_CHIN)
      ?: return

    val e0 = eyes[0].first
    val e1 = eyes[1].first
    val dx = e1.x - e0.x; val dy = e1.y - e0.y
    val eyeDist = hypot(dx, dy)
    if (eyeDist < 1e-4f) return
    var ux = dx / eyeDist; var uy = dy / eyeDist
    var vx = -uy; var vy = ux
    val eyeMidX = (e0.x + e1.x) * 0.5f
    val eyeMidY = (e0.y + e1.y) * 0.5f
    if ((mouthC.x - eyeMidX) * vx + (mouthC.y - eyeMidY) * vy < 0f) {
      ux = -ux; uy = -uy
      vx = -vx; vy = -vy
    }

    var vTop = Float.MAX_VALUE; var vBot = -Float.MAX_VALUE
    var uMinBand = Float.MAX_VALUE; var uMaxBand = -Float.MAX_VALUE
    var uMinAll = Float.MAX_VALUE; var uMaxAll = -Float.MAX_VALUE
    var bandCount = 0
    for (p in boundary) {
      val rx = p.x - eyeMidX; val ry = p.y - eyeMidY
      val u = rx * ux + ry * uy
      val v = rx * vx + ry * vy
      if (v < vTop) vTop = v
      if (v > vBot) vBot = v
      if (u < uMinAll) uMinAll = u
      if (u > uMaxAll) uMaxAll = u
    }
    // Forehead-coverage gate (mask-coverage audit 2026-11-24): the extension used to skip
    // whenever the oval top reached HALF the chin distance above the eyes (0.50), which left a
    // strip of upper forehead uncovered whenever the detected oval stopped between the brows
    // and the arch's own reach (0.56) - exactly the "forehead partially uncovered" report. The
    // gate now skips only when the oval already covers the FULL arch reach, so any truncation
    // is bridged all the way to the anatomical hairline proportion.
    if (vBot <= eyeDist * 0.6f || vTop <= -vBot * FOREHEAD_ARCH_REACH) return

    for (p in boundary) {
      val rx = p.x - eyeMidX; val ry = p.y - eyeMidY
      val u = rx * ux + ry * uy
      val v = rx * vx + ry * vy
      if (v in (-vBot * 0.38f)..(vBot * 0.28f)) {
        if (u < uMinBand) uMinBand = u
        if (u > uMaxBand) uMaxBand = u
        bandCount++
      }
    }
    val uMin = if (bandCount >= 4) uMinBand else uMinAll
    val uMax = if (bandCount >= 4) uMaxBand else uMaxAll
    val templeHalfW = ((uMax - uMin) * 0.5f).coerceAtLeast(eyeDist * 0.90f)
    val uMid = (uMin + uMax) * 0.5f

    val vHair = -vBot * FOREHEAD_ARCH_REACH
    val vBase = maxOf(vTop + vBot * 0.08f, -vBot * 0.04f)
    val archH = (vBase - vHair).coerceAtLeast(1e-4f)
    val arch = ArrayList<Vec2>(18)
    val steps = 14
    for (s in 0..steps) {
      // theta goes from PI (left temple) -> PI/2 (hairline center) -> 0 (right temple).
      val theta = Math.PI.toFloat() * (1f - s.toFloat() / steps)
      val u = uMid + cos(theta) * templeHalfW * 0.94f
      // Superellipse-like rounded brow-to-hairline forehead arch.
      val sinT = sin(theta).coerceAtLeast(0f)
      val v = vBase - sqrt(sinT) * archH
      arch.add(Vec2((eyeMidX + u * ux + v * vx).coerceIn(0f, 1f), (eyeMidY + u * uy + v * vy).coerceIn(0f, 1f)))
    }
    fillPolygon(arch, edge, foundation)
  }

  private fun convexHull(pts: List<Vec2>): List<Vec2> {
    if (pts.size < 3) return pts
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

  /** Every mesh triangle (the actual detected face surface, independent of region labels). */
  private fun rasterizeAllTriangles(mesh: RetouchFaceMesh, edge: Int, out: FloatArray) {
    val tris = mesh.triangles
    var t = 0
    while (t + 2 < tris.size) {
      rasterizeTri(mesh, tris[t], tris[t + 1], tris[t + 2], edge) { px, py, _, _, _ ->
        out[py * edge + px] = 1f
      }
      t += 3
    }
  }

  private fun isEmptyMask(mask: FloatArray): Boolean {
    for (v in mask) if (v > 0f) return false
    return true
  }

  /**
   * Scanline fill of an ordered normalized polygon ring (even-odd rule at pixel centres).
   * Used only as the triangle-less fallback, so the cost (one pass over the 2562 grid) is paid
   * at most once per geometry bake.
   */
  private fun fillPolygon(ring: List<com.ahstudio.face.core.Vec2>, edge: Int, out: FloatArray) {
    if (ring.size < 3) return
    val xs = FloatArray(ring.size)
    for (y in 0 until edge) {
      val py = (y + 0.5f) / edge
      var n = 0
      for (i in ring.indices) {
        val a = ring[i]
        val b = ring[(i + 1) % ring.size]
        // Half-open crossing rule: counts each edge once per scanline.
        if ((a.y <= py && b.y > py) || (b.y <= py && a.y > py)) {
          val t = (py - a.y) / (b.y - a.y)
          if (n < xs.size) xs[n++] = a.x + t * (b.x - a.x)
        }
      }
      if (n < 2) continue
      java.util.Arrays.sort(xs, 0, n)
      var i = 0
      while (i + 1 < n) {
        val x0 = (xs[i].coerceIn(0f, 1f) * edge).toInt()
        val x1 = (xs[i + 1].coerceIn(0f, 1f) * edge).toInt()
        var x = max(0, x0)
        val end = min(edge - 1, x1)
        while (x <= end) {
          out[y * edge + x] = 1f
          x++
        }
        i += 2
      }
    }
  }

  private fun fillEllipseBand(box: FloatArray, edge: Int, out: FloatArray) {
    val cx = ((box[0] + box[2]) * 0.5f) * edge
    val cy = ((box[1] + box[3]) * 0.5f) * edge
    // Clamp in PIXEL space, not normalized space: the previous `coerceAtLeast(1f)` applied to
    // the NORMALIZED half-size, so every band smaller than 2.0 (all of them) became edge-wide
    // and the under-eye / teeth masks covered the WHOLE FRAME - "Dark Circles" lifted dark
    // pixels across the entire video and teeth whitening brightened everything pale.
    val rx = ((box[2] - box[0]) * 0.5f * edge).coerceAtLeast(1f)
    val ry = ((box[3] - box[1]) * 0.5f * edge).coerceAtLeast(1f)
    val minX = max(0, (cx - rx).toInt()); val maxX = min(edge - 1, (cx + rx).toInt() + 1)
    val minY = max(0, (cy - ry).toInt()); val maxY = min(edge - 1, (cy + ry).toInt() + 1)
    for (py in minY..maxY) for (px in minX..maxX) {
      val dx = (px + 0.5f - cx) / rx; val dy = (py + 0.5f - cy) / ry
      val d = sqrt(dx * dx + dy * dy)
      if (d <= 1f) out[py * edge + px] = max(out[py * edge + px], 1f - kotlin.math.abs(d - 0.85f) * 1.2f)
    }
    // Core area fully on (ellipse fill with soft 15% rim).
    for (py in minY..maxY) for (px in minX..maxX) {
      val dx = (px + 0.5f - cx) / rx; val dy = (py + 0.5f - cy) / ry
      if (sqrt(dx * dx + dy * dy) <= 0.85f) out[py * edge + px] = 1f
    }
  }

  // ---- morphology helpers ---------------------------------------------------------------------

  private fun dilate(src: FloatArray, edge: Int, radiusPx: Int, out: FloatArray) {
    for (y in 0 until edge) for (x in 0 until edge) {
      var m = 0f
      val y0 = max(0, y - radiusPx); val y1 = min(edge - 1, y + radiusPx)
      val x0 = max(0, x - radiusPx); val x1 = min(edge - 1, x + radiusPx)
      for (yy in y0..y1) for (xx in x0..x1) {
        val v = src[yy * edge + xx]
        if (v > m) m = v
      }
      out[y * edge + x] = m
    }
  }

  private fun erode(src: FloatArray, edge: Int, radiusPx: Int, out: FloatArray) {
    for (y in 0 until edge) for (x in 0 until edge) {
      var m = 1f
      val y0 = max(0, y - radiusPx); val y1 = min(edge - 1, y + radiusPx)
      val x0 = max(0, x - radiusPx); val x1 = min(edge - 1, x + radiusPx)
      for (yy in y0..y1) for (xx in x0..x1) {
        val v = src[yy * edge + xx]
        if (v < m) m = v
      }
      out[y * edge + x] = m
    }
  }

  private fun blur(src: FloatArray, edge: Int, passes: Int = 1) {
    val tmp = FloatArray(src.size)
    repeat(passes.coerceAtLeast(1)) {
      // horizontal
      for (y in 0 until edge) for (x in 0 until edge) {
        val l = src[y * edge + max(0, x - 1)]
        val c = src[y * edge + x]
        val r = src[y * edge + min(edge - 1, x + 1)]
        tmp[y * edge + x] = (l + c + r) / 3f
      }
      // vertical
      for (y in 0 until edge) for (x in 0 until edge) {
        val u = tmp[max(0, y - 1) * edge + x]
        val c = tmp[y * edge + x]
        val d = tmp[min(edge - 1, y + 1) * edge + x]
        src[y * edge + x] = (u + c + d) / 3f
      }
    }
  }

  private fun pack(dst: ByteArray, edge: Int, r: FloatArray, g: FloatArray, b: FloatArray, a: FloatArray) {
    var o = 0
    for (i in 0 until edge * edge) {
      dst[o] = toByte(r[i]); dst[o + 1] = toByte(g[i]); dst[o + 2] = toByte(b[i]); dst[o + 3] = toByte(a[i])
      o += 4
    }
  }

  private fun toByte(v: Float): Byte = (v.coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()

  private const val CONTOUR_BAND_PX = 3

  /**
   * Forehead arch reach, as a fraction of the chin distance BELOW the eye line (the arch goes
   * the same fraction ABOVE it). Ties the arch top and the "oval already covers it" skip gate
   * to ONE constant so they can never drift apart again - the old gate (0.50) skipped below the
   * arch's own reach (0.56) and left the strip in between uncovered.
   */
  private const val FOREHEAD_ARCH_REACH = 0.56f

  /**
   * Eye-exclusion hull shrink (1 = full hull). See [shrinkHull] - frees the eyelid/socket rim
   * skin around the eyeball while the eye triangles + dilation keep the eyeball protected.
   */
  private const val EYE_HULL_SHRINK = 0.88f

  /** Feather iterations for the wide face-region masks (skin/foundation/contour/cheek). */
  private const val FEATHER_PASSES_REGION = 3

  /** Feather iterations for feature masks (eyes/brows/lips/teeth/lids) - tighter protection. */
  private const val FEATHER_PASSES_FEATURE = 2
}
