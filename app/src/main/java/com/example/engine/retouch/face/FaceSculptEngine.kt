package com.example.engine.retouch.face

import com.ahstudio.face.core.Vec2
import com.ahstudio.face.deformation.WarpOp
import com.ahstudio.face.deformation.WarpType
import com.example.engine.retouch.core.RetouchConfig
import com.example.engine.retouch.mesh.RetouchFaceMesh
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Face Sculpt engine: translates the 14 sculpt tools into GPU warp ops executed by the existing
 * [com.ahstudio.face.rendering.FaceWarpPass] (the project's proven inverse radial-warp engine -
 * reused per the no-duplicate-engines rule, NOT reimplemented).
 *
 * Unlike the legacy Face Reshape (box + 12 landmarks), every op here is anchored on the REAL
 * 468-point mesh: cheek/jaw/chin/forehead/nose points come from the mesh regions, so the
 * deformation follows the actual face. Background protection comes from the warp falloff:
 * ops are anchored inside the face with radii bounded by the face size, so background lines
 * outside the falloff never move.
 */
object FaceSculptEngine {

  fun build(mesh: RetouchFaceMesh, params: Map<String, Float>, refine: Float): List<WarpOp> {
    fun v(id: String): Float = params[id] ?: 0f
    val ops = ArrayList<WarpOp>(16)

    val iod = interOcular(mesh) ?: (mesh.width() * 0.38f)
    val b = mesh.bounds
    val bl = b[0]; val bt = b[1]; val br = b[2]; val bb = b[3]
    val faceW = br - bl; val faceH = bb - bt

    val cheekL = boundarySidePoint(mesh, leftSide = true) ?: Vec2(bl + 0.16f * faceW, bt + 0.60f * faceH)
    val cheekR = boundarySidePoint(mesh, leftSide = false) ?: Vec2(br - 0.16f * faceW, bt + 0.60f * faceH)
    val jawL = boundarySidePoint(mesh, leftSide = true, lowerHalf = true) ?: Vec2(bl + 0.28f * faceW, bt + 0.82f * faceH)
    val jawR = boundarySidePoint(mesh, leftSide = false, lowerHalf = true) ?: Vec2(br - 0.28f * faceW, bt + 0.82f * faceH)
    val chin = mesh.regionCentroid(RetouchFaceMesh.REGION_CHIN) ?: Vec2((bl + br) * 0.5f, bb - 0.05f * faceH)
    val forehead = mesh.regionCentroid(RetouchFaceMesh.REGION_FOREHEAD) ?: Vec2((bl + br) * 0.5f, bt + 0.14f * faceH)
    val noseC = mesh.regionCentroid(RetouchFaceMesh.REGION_NOSE) ?: Vec2((bl + br) * 0.5f, bt + 0.62f * faceH)
    val eyes = mesh.irisDiscs()
    val eyeL = eyes.getOrNull(0)?.first ?: Vec2(bl + 0.30f * faceW, bt + 0.40f * faceH)
    val eyeR = eyes.getOrNull(1)?.first ?: Vec2(br - 0.30f * faceW, bt + 0.40f * faceH)
    val lips = mesh.regionCentroid(RetouchFaceMesh.REGION_MOUTH) ?: Vec2((bl + br) * 0.5f, bt + 0.78f * faceH)

    // Face Slim: lateral pushes at the mesh cheek boundary.
    val slim = v("slim")
    if (slim > 0.001f) {
      ops += WarpOp(WarpType.SLIM_LATERAL, cheekL, iod * 1.35f, slim * 0.055f, Vec2(1f, 0f))
      ops += WarpOp(WarpType.SLIM_LATERAL, cheekR, iod * 1.35f, slim * 0.055f, Vec2(-1f, 0f))
    }
    // Jawline: pushes at the lower boundary sides.
    val jaw = v("jawline")
    if (jaw > 0.001f) {
      ops += WarpOp(WarpType.SLIM_LATERAL, jawL, iod * 1.0f, jaw * 0.045f, Vec2(0.85f, 0.55f))
      ops += WarpOp(WarpType.SLIM_LATERAL, jawR, iod * 1.0f, jaw * 0.045f, Vec2(-0.85f, 0.55f))
    }
    // Cheekbone enhance: lift the upper cheek points (content moves up-outward).
    val cheekbone = v("cheekbone")
    if (cheekbone > 0.001f) {
      ops += WarpOp(WarpType.PUSH, Vec2(cheekL.x, cheekL.y - faceH * 0.12f), iod * 0.7f, cheekbone * 0.022f, Vec2(0.15f, -1f))
      ops += WarpOp(WarpType.PUSH, Vec2(cheekR.x, cheekR.y - faceH * 0.12f), iod * 0.7f, cheekbone * 0.022f, Vec2(-0.15f, -1f))
    }
    // Chin shape (signed): positive extends, negative shortens.
    val chinV = v("chin")
    if (abs(chinV) > 0.001f) {
      ops += WarpOp(WarpType.PUSH, chin, iod * 0.65f, abs(chinV) * 0.04f, Vec2(0f, if (chinV > 0) 1f else -1f))
    }
    // Forehead (signed): positive taller, negative shorter.
    val foreheadV = v("forehead")
    if (abs(foreheadV) > 0.001f) {
      ops += WarpOp(WarpType.PUSH, forehead, iod * 1.1f, abs(foreheadV) * 0.035f, Vec2(0f, if (foreheadV > 0) -1f else 1f))
    }
    // Nose slim: pull the mesh nose flanks to the centre line.
    val noseSlim = v("nose_slim")
    if (noseSlim > 0.001f) {
      ops += WarpOp(WarpType.SLIM_LATERAL, Vec2(noseC.x - iod * 0.20f, noseC.y), iod * 0.45f, noseSlim * 0.05f, Vec2(1f, 0f))
      ops += WarpOp(WarpType.SLIM_LATERAL, Vec2(noseC.x + iod * 0.20f, noseC.y), iod * 0.45f, noseSlim * 0.05f, Vec2(-1f, 0f))
    }
    // Nose bridge (signed): push bridge content in (narrow) or shade it out (widen).
    val bridge = v("nose_bridge")
    if (abs(bridge) > 0.001f) {
      ops += WarpOp(WarpType.PUSH, Vec2(noseC.x, noseC.y - faceH * 0.08f), iod * 0.4f, abs(bridge) * 0.028f,
        Vec2(0f, if (bridge > 0) 1f else -1f))
    }
    // Nose tip (signed).
    val tip = v("nose_tip")
    if (abs(tip) > 0.001f) {
      ops += WarpOp(WarpType.PUSH, noseC, iod * 0.35f, abs(tip) * 0.026f, Vec2(0f, if (tip > 0) -1f else 1f))
    }
    // Face symmetry: measure left/right boundary offsets about the face axis and apply
    // corrective mirrored pushes proportional to the measured asymmetry.
    val symmetry = v("face_symmetry")
    if (symmetry > 0.001f) {
      val axis = (bl + br) * 0.5f
      val (offL, offR) = measureAsymmetry(mesh, axis)
      val corr = (offR - offL) * 0.5f * symmetry
      if (abs(corr) > 0.0015f) {
        ops += WarpOp(WarpType.PUSH, Vec2(cheekL.x, cheekL.y), iod * 0.9f, abs(corr).coerceAtMost(0.03f),
          Vec2(if (corr > 0) 1f else -1f, 0f))
        ops += WarpOp(WarpType.PUSH, Vec2(cheekR.x, cheekR.y), iod * 0.9f, abs(corr).coerceAtMost(0.03f),
          Vec2(if (corr > 0) -1f else 1f, 0f))
      }
    }
    // Face width (signed): temples in/out.
    val width = v("face_width")
    if (abs(width) > 0.001f) {
      val sign = if (width > 0) -1f else 1f // positive narrows (in), negative widens (out)
      ops += WarpOp(WarpType.SLIM_LATERAL, Vec2(bl + 0.05f * faceW, bt + 0.42f * faceH), iod * 1.2f, abs(width) * 0.04f, Vec2(-sign, 0f))
      ops += WarpOp(WarpType.SLIM_LATERAL, Vec2(br - 0.05f * faceW, bt + 0.42f * faceH), iod * 1.2f, abs(width) * 0.04f, Vec2(sign, 0f))
    }
    // Face height (signed).
    val height = v("face_height")
    if (abs(height) > 0.001f) {
      val up = if (height > 0) -1f else 1f
      ops += WarpOp(WarpType.PUSH, Vec2((bl + br) * 0.5f, bt + 0.10f * faceH), iod * 1.3f, abs(height) * 0.03f, Vec2(0f, up))
      ops += WarpOp(WarpType.PUSH, Vec2((bl + br) * 0.5f, bb - 0.04f * faceH), iod * 1.3f, abs(height) * 0.03f, Vec2(0f, -up))
    }
    // Proportion: balanced combined micro-reshapes toward canonical proportions.
    val prop = v("proportion")
    if (prop > 0.001f) {
      ops += WarpOp(WarpType.SLIM_LATERAL, cheekL, iod * 1.1f, prop * 0.02f, Vec2(1f, 0f))
      ops += WarpOp(WarpType.SLIM_LATERAL, cheekR, iod * 1.1f, prop * 0.02f, Vec2(-1f, 0f))
      ops += WarpOp(WarpType.PUSH, chin, iod * 0.7f, prop * 0.015f, Vec2(0f, 1f))
      ops += WarpOp(WarpType.PUSH, forehead, iod * 0.9f, prop * 0.012f, Vec2(0f, -1f))
    }
    // Cheek adjust (signed): fullness in/out.
    val cheekV = v("cheek")
    if (abs(cheekV) > 0.001f) {
      val dirIn = cheekV > 0
      ops += WarpOp(WarpType.PUSH, Vec2(cheekL.x, cheekL.y + faceH * 0.05f), iod * 0.85f, abs(cheekV) * 0.03f,
        Vec2(if (dirIn) 1f else -1f, 0f))
      ops += WarpOp(WarpType.PUSH, Vec2(cheekR.x, cheekR.y + faceH * 0.05f), iod * 0.85f, abs(cheekV) * 0.03f,
        Vec2(if (dirIn) -1f else 1f, 0f))
    }

    // Eye/lip tools that are geometric are appended by the eyes engine into the same op list.
    val refined = if (refine > 0.5f) ops.map { WarpOp(it.type, it.center, it.radius * 0.8f, it.strength, it.dir) } else ops
    return prioritize(refined, RetouchConfig.MAX_WARP_OPS)
  }

  /** Picks the strongest ops (by |strength|) so the warp never exceeds the 16-op hardware limit. */
  fun prioritize(ops: List<WarpOp>, max: Int): List<WarpOp> =
    if (ops.size <= max) ops
    else ops.sortedByDescending { abs(it.strength) }.take(max)

  fun interOcular(mesh: RetouchFaceMesh): Float? {
    val eyes = mesh.irisDiscs()
    if (eyes.size < 2) return null
    val (l, _) = eyes[0]; val (r, _) = eyes[1]
    return hypot(l.x - r.x, l.y - r.y).takeIf { it > 1e-4f }
  }

  /** Boundary point on the requested side; optionally restricted to the lower face (jaw). */
  private fun boundarySidePoint(mesh: RetouchFaceMesh, leftSide: Boolean, lowerHalf: Boolean = false): Vec2? {
    var best: Vec2? = null
    var bestScore = -Float.MAX_VALUE
    val b = mesh.bounds
    val midY = (b[1] + b[3]) * 0.5f
    for (i in 0 until mesh.vertexCount) {
      if (mesh.regionOf(i) != RetouchFaceMesh.REGION_FACE_BOUNDARY) continue
      val x = mesh.vx(i); val y = mesh.vy(i)
      if (lowerHalf && y < midY) continue
      val score = if (leftSide) -x else x
      if (score > bestScore) { bestScore = score; best = Vec2(x, y) }
    }
    return best
  }

  /** Mean |x - axis| of boundary vertices on each side. */
  private fun measureAsymmetry(mesh: RetouchFaceMesh, axis: Float): Pair<Float, Float> {
    var sl = 0f; var nl = 0; var sr = 0f; var nr = 0
    for (i in 0 until mesh.vertexCount) {
      if (mesh.regionOf(i) != RetouchFaceMesh.REGION_FACE_BOUNDARY) continue
      val x = mesh.vx(i)
      if (x < axis) { sl += axis - x; nl++ } else { sr += x - axis; nr++ }
    }
    val ml = if (nl == 0) 0f else sl / nl
    val mr = if (nr == 0) 0f else sr / nr
    return ml to mr
  }
}
