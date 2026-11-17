package com.example.engine.retouch

import com.ahstudio.face.core.FaceBounds
import com.ahstudio.face.core.FaceLandmarks
import com.ahstudio.face.core.FaceRotation
import com.ahstudio.face.core.FaceTrackId
import com.ahstudio.face.core.FaceTrackState
import com.ahstudio.face.core.TrackedFace
import com.example.engine.retouch.core.RetouchMaskBaker
import com.example.engine.retouch.mesh.RetouchFallbackMesh
import com.example.engine.retouch.mesh.RetouchFaceMesh
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Quality locks for the REAL skin mask that every skin preset renders through.
 *
 * The mask is what confines the smoothing and the skin-tone grade: if it is empty nothing
 * renders, if it is fragmented only part of the face responds, and if the feature exclusions
 * leak, eyes/lips/brows/nostrils/hair get smoothed or recoloured. These are CPU assertions on
 * the production [RetouchMaskBaker] output (the same bytes uploaded as the shader's uMaskTex).
 */
class SkinMaskQualityTest {

  private fun trackedFace() = TrackedFace(
    trackId = FaceTrackId(1), detectorTrackId = 1, timestampUs = 0L,
    bounds = FaceBounds(0.28f, 0.18f, 0.72f, 0.82f),
    rotation = FaceRotation(0f, 0f, 0f),
    landmarks = FaceLandmarks(emptyMap()),
    classification = null, confidence = 0.95f, state = FaceTrackState.DETECTED,
    interOcular = 0.12f,
  )

  private fun fallbackMesh() = RetouchFallbackMesh.fromTrackedFace(trackedFace(), "face_1")

  private fun channel(tex: ByteArray, channel: Int): IntArray {
    val out = IntArray(tex.size / 4)
    for (i in out.indices) out[i] = tex[i * 4 + channel].toInt() and 0xFF
    return out
  }

  // ---- 1. the mask actually covers the face ----------------------------------------------------

  @Test
  fun skinMaskCoversTheFaceInsteadOfIsolatedRegionBlobs() {
    val edge = 128
    val bake = RetouchMaskBaker.bake(fallbackMesh(), edge, 1L)
    val skin = channel(bake.tex1, 0)
    val covered = skin.count { it > 96 }
    val total = edge * edge
    assertTrue(
      "skin mask covers only ${covered * 100 / total}% of the mask - a preset cannot read as a face effect",
      covered > total * 12 / 100,
    )
    assertTrue("skin mask collapsed onto the whole frame ($covered/$total)", covered < total * 70 / 100)

    // No interior holes: for every row inside the face's vertical span the mask must be
    // continuous (a fragmented foundation shows up as isolated zero runs between covered runs).
    var holesInsideRows = 0
    for (y in edge * 30 / 100 until edge * 70 / 100) {
      var seenCovered = false
      var seenGap = false
      for (x in 0 until edge) {
        val v = skin[y * edge + x]
        if (!seenCovered && v > 96) {
          if (seenGap) holesInsideRows++
          seenCovered = true
        } else if (seenCovered && v <= 8) {
          seenGap = true
        }
      }
    }
    assertTrue("the face mask has $holesInsideRows interior hole(s) - region-label fragmentation",
      holesInsideRows == 0)
  }

  // ---- 2. THE fragmentation regression lock ---------------------------------------------------

  /**
   * A mesh whose region labels alternate from vertex to vertex is exactly what a real 468-point
   * mesh looks like at every region boundary (labels are position-derived, triangles are not).
   * The old foundation rasterizer kept only triangles whose three vertices shared ONE label, so
   * this mesh baked an almost EMPTY skin mask. Rasterizing the mesh surface itself must cover
   * the grid.
   */
  @Test
  fun regionLabelFragmentationCannotEmptyTheSkinMask() {
    val n = 12
    val verts = FloatArray(n * n * 3)
    val regions = IntArray(n * n)
    for (y in 0 until n) for (x in 0 until n) {
      val i = y * n + x
      verts[i * 3] = 0.3f + x * 0.03f
      verts[i * 3 + 1] = 0.3f + y * 0.03f
      verts[i * 3 + 2] = 0f
      // Alternate labels so NO triangle can have three equal region ids.
      regions[i] = if ((x + y) % 2 == 0) RetouchFaceMesh.REGION_CHEEK else RetouchFaceMesh.REGION_OTHER
    }
    val tris = ArrayList<Int>()
    for (y in 0 until n - 1) for (x in 0 until n - 1) {
      val i = y * n + x
      tris.add(i); tris.add(i + 1); tris.add(i + n)
      tris.add(i + 1); tris.add(i + n + 1); tris.add(i + n)
    }
    val mesh = RetouchFaceMesh(
      faceKey = "fragmented", meshTrackId = 1L,
      vertices = verts, regionIds = regions, triangles = tris.toIntArray(),
      bounds = floatArrayOf(0.3f, 0.3f, 0.63f, 0.63f),
      confidence = 0.9f, timestampUs = 0L, isApproximate = false,
    )
    val edge = 128
    val bake = RetouchMaskBaker.bake(mesh, edge, 2L)
    val skin = channel(bake.tex1, 0)
    val covered = skin.count { it > 96 }
    val total = edge * edge
    assertTrue(
      "a continuous mesh with alternating region labels baked only $covered/$total skin pixels - " +
        "the foundation is being built from region-labelled sub-triangles instead of the mesh surface",
      covered > total * 8 / 100,
    )
  }

  @Test
  fun triangleLessMeshFallsBackToTheLandmarkOval() {
    val base = fallbackMesh()
    val mesh = RetouchFaceMesh(
      faceKey = base.faceKey, meshTrackId = 0L,
      vertices = base.vertices, regionIds = base.regionIds,
      triangles = IntArray(0),
      bounds = base.bounds, confidence = base.confidence,
      timestampUs = 0L, isApproximate = true,
    )
    val bake = RetouchMaskBaker.bake(mesh, 128, 3L)
    val skin = channel(bake.tex1, 0)
    assertTrue(
      "a mesh without triangles must fall back to the landmark oval, not bake an empty mask",
      skin.count { it > 96 } > 128 * 128 * 6 / 100,
    )
  }

  // ---- 3. eyes / brows / lips / nostrils are excluded ------------------------------------------

  @Test
  fun eyesBrowsAndLipsNeverLeakIntoTheSkinMask() {
    val bake = RetouchMaskBaker.bake(fallbackMesh(), 128, 4L)
    val skin = channel(bake.tex1, 0)
    val eye = channel(bake.tex1, 1)
    val lip = channel(bake.tex1, 2)
    val brow = channel(bake.tex2, 1)
    var eyeLeak = 0
    var lipLeak = 0
    var browLeak = 0
    for (i in skin.indices) {
      if (eye[i] > 200 && skin[i] > 200) eyeLeak++
      if (lip[i] > 200 && skin[i] > 200) lipLeak++
      if (brow[i] > 200 && skin[i] > 200) browLeak++
    }
    assertEquals("eye pixels are inside the skin mask - they would be smoothed", 0, eyeLeak)
    assertEquals("lip pixels are inside the skin mask - they would be smoothed", 0, lipLeak)
    assertEquals("brow pixels are inside the skin mask - they would be smoothed", 0, browLeak)
    assertTrue("the eye channel itself must not be empty", eye.any { it > 96 })
    assertTrue("the lip channel itself must not be empty", lip.any { it > 96 })
    assertTrue("the brow channel itself must not be empty", brow.any { it > 96 })
  }

  @Test
  fun nostrilsAreExcludedFromTheSkinMask() {
    val mesh = fallbackMesh()
    val nostrils = mesh.nostrilRegions()
    assertTrue("the detector geometry must yield two nostril regions", nostrils.size == 2)
    val edge = 128
    val bake = RetouchMaskBaker.bake(mesh, edge, 5L)
    val skin = channel(bake.tex1, 0)

    fun boxMean(box: FloatArray): Float {
      val x0 = (box[0] * edge).toInt().coerceIn(0, edge - 1)
      val x1 = (box[2] * edge).toInt().coerceIn(0, edge - 1)
      val y0 = (box[1] * edge).toInt().coerceIn(0, edge - 1)
      val y1 = (box[3] * edge).toInt().coerceIn(0, edge - 1)
      var sum = 0L
      var n = 0
      for (y in y0..y1) for (x in x0..x1) { sum += skin[y * edge + x]; n++ }
      return if (n == 0) 0f else sum.toFloat() / n
    }

    // Reference: the mean of the SOLID skin of the whole face (everything the mask keeps).
    val solid = skin.filter { it > 96 }
    val solidMean = solid.sum().toFloat() / solid.size.coerceAtLeast(1)
    for (box in nostrils) {
      val nostrilMean = boxMean(box)
      assertTrue(
        "nostril band mean ${nostrilMean.toInt()} vs solid skin ${solidMean.toInt()}: the nostrils " +
          "are still inside the skin mask (they would be smoothed and recoloured)",
        nostrilMean < solidMean * 0.80f,
      )
      assertTrue("nostril band is fully skin (${nostrilMean.toInt()})", nostrilMean < 200f)
    }
  }

  // ---- 4. soft boundaries ---------------------------------------------------------------------

  @Test
  fun theMaskBoundaryIsFeatheredNotBinary() {
    val bake = RetouchMaskBaker.bake(fallbackMesh(), 128, 6L)
    val skin = channel(bake.tex1, 0)
    val mid = skin.count { it in 30..225 }
    assertTrue("mask has no feather band ($mid gradient pixels) - a hard boundary ring would show", mid > 200)
    assertTrue("mask has no solid interior", skin.any { it > 245 })
  }

  @Test
  fun theFoundationChannelStillFeedsTheLightAndMakeupPasses() {
    val bake = RetouchMaskBaker.bake(fallbackMesh(), 128, 7L)
    val foundation = channel(bake.tex2, 3)
    assertTrue(
      "tex2.A (foundation) is empty - the light/makeup passes would gate to nothing",
      foundation.count { it > 96 } > 128 * 128 * 10 / 100,
    )
  }
}
