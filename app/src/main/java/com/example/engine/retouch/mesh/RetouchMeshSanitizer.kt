package com.example.engine.retouch.mesh

/**
 * Pure usability predicate for [RetouchFaceMesh] results (JVM-testable, no Android deps).
 *
 * WHY THIS EXISTS (the "face detect ni kr raha" defect class): a detection layer can return a
 * mesh-shaped object that is geometrically DEGENERATE - all vertices at (0,0) because the model
 * returned a bounding box only, or an inverted (width<=0) box after a partial conversion. Such
 * a mesh is not "no face" and not "a face": the mask baker produces an empty/garbage mask, the
 * retouch pass renders pass-through, AND because the mesh list stayed non-empty the honest
 * box-level fallback in RetouchDetection.meshesAt never engaged - the user sees a selected
 * preset with zero visible effect. Rejecting degenerate meshes at the tracker boundary makes
 * the result honestly EMPTY so the fallback chain (real detection geometry) runs, and makes
 * the SKIN_DETECTION_RESULT / NO_FACE reporting tell the truth.
 */
object RetouchMeshSanitizer {

  /**
   * Minimum normalized extent (fraction of the frame) for a face box to be usable. A real face
   * occupying the frame is typically 0.05+ wide; anything below this is a degenerate conversion
   * artifact (all-zero vertices collapse to a zero-width box).
   */
  const val MIN_EXTENT = 0.01f

  /**
   * Feature-subgroup guard (2026-12-28, 20-agent audit - BUG-A "solid painted colour" defect #4):
   * a 468-point mesh whose EYE or MOUTH label set came back EMPTY is a degraded ML Kit output -
   * the mask baker carves eye/brow/lip holes FROM those labels, so a mesh without them bakes a
   * hole-less skin mask and every skin preset floods the whole face (eyes and lips included)
   * with the preset colour. Such a mesh is rejected as unusable so the honest box-level
   * fallback (which always carries anatomical feature rings) engages instead.
   */
  const val REQUIRE_FEATURE_LABELS = true

  /** A mesh is usable when its vertices span a real, non-inverted, non-collapsed region. */
  fun isUsable(mesh: RetouchFaceMesh): Boolean {
    if (mesh.vertexCount < 3) return false
    val bounds = mesh.bounds
    if (bounds.size < 4) return false
    val l = bounds[0]; val t = bounds[1]; val r = bounds[2]; val b = bounds[3]
    if (r - l < MIN_EXTENT || b - t < MIN_EXTENT) return false
    // Vertex extent sanity: the vertices must actually span the bounds (a conversion that
    // lost its points reports bounds from zeros - caught by the extent check above - but a
    // conversion that clamped everything into a line is caught here).
    var vl = Float.MAX_VALUE; var vt = Float.MAX_VALUE; var vr = -Float.MAX_VALUE; var vb = -Float.MAX_VALUE
    var hasEye = false; var hasMouth = false
    for (i in 0 until mesh.vertexCount) {
      val x = mesh.vx(i); val y = mesh.vy(i)
      if (x < vl) vl = x
      if (y < vt) vt = y
      if (x > vr) vr = x
      if (y > vb) vb = y
      when (mesh.regionOf(i)) {
        RetouchFaceMesh.REGION_EYE -> hasEye = true
        RetouchFaceMesh.REGION_MOUTH -> hasMouth = true
      }
    }
    if ((vr - vl) < MIN_EXTENT || (vb - vt) < MIN_EXTENT) return false
    // Degraded-label rejection (see [REQUIRE_FEATURE_LABELS]): the eye/mouth carve-outs cannot
    // be built from this mesh, so it must not reach the mask baker as a "real" mesh.
    return !REQUIRE_FEATURE_LABELS || (hasEye && hasMouth)
  }

  /** Filters a mesh list to usable meshes only (order preserved). */
  fun usableOnly(meshes: List<RetouchFaceMesh>): List<RetouchFaceMesh> = meshes.filter { isUsable(it) }
}
