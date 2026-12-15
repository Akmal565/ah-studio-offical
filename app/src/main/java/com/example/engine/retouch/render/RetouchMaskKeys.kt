package com.example.engine.retouch.render

import com.example.engine.retouch.mesh.RetouchFaceMesh
import com.example.engine.retouch.state.RetouchStroke

/**
 * Content keys for the retouch texture caches (mask textures and brush masks).
 *
 * WHY THIS EXISTS (live-preview accuracy contract, "masks stable during face movement" +
 * "no flicker while adjusting"):
 *
 * The two GPU texture caches used to be keyed by the clip's retouch STATE fingerprint
 * (RetouchEngineHost.fingerprintFor), which is wrong in BOTH directions because neither cache's
 * content depends on the state:
 *
 *  1. Mask textures (RetouchMaskBaker.bake / bakeDepth / bakeSupport) depend ONLY on the detected
 *     face GEOMETRY. With a state key, a moving face kept the FIRST frame's masks while the state
 *     stayed constant (the skin effect stayed behind while the face moved away), and every slider
 *     tick re-baked all four textures on the GL thread (jank + one-frame flicker while dragging).
 *  2. Brush masks (BrushMaskStore / RetouchRenderEngine.brushFor) depend ONLY on the painted
 *     STROKES. With a state key, dragging ANY slider changed the key, the painted region vanished
 *     for a beat (preview returns no texture until the async raster lands) and identical strokes
 *     re-rasterized per tick.
 *
 * Mask keys are PROXIMITY-based, not hash-based: [geometryDelta] measures the largest per-vertex
 * move between two meshes of the same face slot. The mask cache (RetouchRenderEngine) reuses the
 * cached masks while the face stays within [GEOMETRY_TOLERANCE] of the cached geometry and re-bakes
 * once real motion exceeds it. A fixed quantization grid cannot give this guarantee - with 1404
 * quantized coordinates a sub-pixel detector jitter ALWAYS eventually crosses a grid boundary and
 * re-bakes; the delta test never has false rebuilds.
 *
 * Brush keys remain exact content hashes ([strokesFingerprint]): strokes only change by explicit
 * user action, so an exact hash is both stable and precise.
 *
 * Pure Kotlin: the contract is locked by RetouchSkinIntegrationTest.
 */
object RetouchMaskKeys {

  /**
   * Max per-vertex move (frame-normalized) served by the cached masks. ~1px at the 256px bake
   * edge, ~2.5px at 640px analysis: below this the region rasters are visually identical.
   */
  const val GEOMETRY_TOLERANCE = 0.004f

  /**
   * Chebyshev distance between two meshes' geometry: max |delta| over bounds and every vertex
   * (x, y, z). Returns [Float.MAX_VALUE] when the meshes belong to different face slots or
   * different approximation levels - those never share masks.
   */
  fun geometryDelta(a: RetouchFaceMesh, b: RetouchFaceMesh): Float {
    if (a.faceKey != b.faceKey || a.isApproximate != b.isApproximate) return Float.MAX_VALUE
    var maxD = 0f
    val n = minOf(a.bounds.size, b.bounds.size)
    for (i in 0 until n) {
      val d = kotlin.math.abs(a.bounds[i] - b.bounds[i])
      if (d > maxD) maxD = d
    }
    val count = minOf(a.vertexCount, b.vertexCount)
    if (count != a.vertexCount || count != b.vertexCount) return Float.MAX_VALUE
    for (i in 0 until count) {
      val dx = kotlin.math.abs(a.vx(i) - b.vx(i))
      val dy = kotlin.math.abs(a.vy(i) - b.vy(i))
      val dz = kotlin.math.abs(a.vz(i) - b.vz(i))
      val d = maxOf(dx, dy, dz)
      if (d > maxD) maxD = d
    }
    return maxD
  }

  /** True when [b]'s masks may be served for [a] (same slot, same approximation, within tolerance). */
  fun isSameGeometry(a: RetouchFaceMesh, b: RetouchFaceMesh): Boolean =
    geometryDelta(a, b) <= GEOMETRY_TOLERANCE

  /** Exact content fingerprint of painted strokes (points, radius, mode) - nothing else.
   *  DP-06: mixed through the shared [RetouchFingerprint] primitive (4096 quantization kept). */
  fun strokesFingerprint(strokes: List<RetouchStroke>): Long {
    var h = com.example.engine.retouch.core.RetouchFingerprint.hasher()
    fun mix(v: Int) { h = com.example.engine.retouch.core.RetouchFingerprint.mix(h, v) }
    mix(strokes.size)
    for (s in strokes) {
      mix(s.pointCount())
      mix((s.radius * 4096f).toInt())
      mix(s.mode.hashCode())
      for (p in s.points) mix((p * 4096f).toInt())
    }
    return h
  }
}
