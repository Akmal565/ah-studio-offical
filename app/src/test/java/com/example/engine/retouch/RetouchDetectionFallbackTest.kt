package com.example.engine.retouch

import com.ahstudio.face.core.FaceBounds
import com.ahstudio.face.core.FaceRotation
import com.ahstudio.face.core.FaceTrackId
import com.ahstudio.face.core.FaceTrackState
import com.ahstudio.face.core.TrackedFace
import com.ahstudio.face.deformation.FaceWarpFaceSource
import com.example.engine.retouch.detection.RetouchDetection
import com.example.engine.retouch.mesh.RetouchFaceMesh
import com.example.engine.retouch.mesh.RetouchFallbackMesh
import com.example.engine.retouch.mesh.RetouchMeshSanitizer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Locks the RetouchDetection fallback CONTRACT that makes face detection usable even when the
 * preferred mesh source produces nothing usable:
 *  - a real mesh result wins (box source NOT consulted);
 *  - an empty OR degenerate mesh result falls through to the box-level source -> real
 *    detection-driven approximate geometry (RetouchFallbackMesh) -> retouch has a real face
 *    region to work on;
 *  - neither source -> honestly empty (NO_FACE reporting stays truthful).
 */
class RetouchDetectionFallbackTest {

  private class FakeMeshSource(private val result: List<RetouchFaceMesh>) :
    com.example.engine.retouch.mesh.RetouchFaceSource {
    var asked = false
    override fun meshAt(clipId: String, sourceTimeUs: Long, blocking: Boolean) = result.also { asked = true }
    override fun warmAll(clipId: String, timesUs: List<Long>, deadlineMs: Long) = 0
  }

  private class FakeBoxSource(private val faces: List<TrackedFace>) : FaceWarpFaceSource {
    var asked = false
    override fun facesAt(clipId: String, sourceTimeUs: Long, blocking: Boolean) = faces.also { asked = true }
  }

  private fun realMesh(): RetouchFaceMesh {
    val verts = floatArrayOf(0.3f, 0.3f, 0f, 0.6f, 0.3f, 0f, 0.3f, 0.6f, 0f, 0.6f, 0.6f, 0f)
    return RetouchFaceMesh(
      "face_1", 1L, verts,
      // Real meshes carry eye+mouth feature labels (the degraded-label guard requires them -
      // a label-less mesh is a degraded ML Kit output that must fall back, not mask).
      intArrayOf(
        RetouchFaceMesh.REGION_EYE, RetouchFaceMesh.REGION_MOUTH,
        RetouchFaceMesh.REGION_EYE, RetouchFaceMesh.REGION_MOUTH,
      ),
      IntArray(0),
      floatArrayOf(0.3f, 0.3f, 0.6f, 0.6f), 1f, 0L, false,
    )
  }

  private fun degenerateMesh(): RetouchFaceMesh = RetouchFaceMesh(
    "face_1", 1L, FloatArray(468 * 3), IntArray(468), IntArray(0),
    floatArrayOf(0f, 0f, 0f, 0f), 1f, 0L, false,
  )

  private fun trackedFace() = TrackedFace(
    trackId = FaceTrackId(1L), detectorTrackId = 1, timestampUs = 0L,
    bounds = FaceBounds(0.3f, 0.3f, 0.6f, 0.6f), rotation = FaceRotation(0f, 0f, 0f),
    landmarks = null, classification = null, confidence = 0.95f,
    state = FaceTrackState.DETECTED, interOcular = 0.12f,
  )

  @After fun restore() {
    RetouchDetection.meshSource = null
    RetouchDetection.boxSource = null
  }

  @Test
  fun `real mesh result is used and the box source is not consulted`() {
    val mesh = FakeMeshSource(listOf(realMesh()))
    val box = FakeBoxSource(listOf(trackedFace()))
    RetouchDetection.meshSource = mesh
    RetouchDetection.boxSource = box
    val out = RetouchDetection.meshesAt("clip", 0L, false)
    assertEquals(1, out.size)
    assertFalse(out[0].isApproximate)
    assertTrue("box fallback must stay idle while the mesh source delivers", !box.asked)
  }

  @Test
  fun `empty mesh result engages the box-level fallback`() {
    val mesh = FakeMeshSource(emptyList())
    val box = FakeBoxSource(listOf(trackedFace()))
    RetouchDetection.meshSource = mesh
    RetouchDetection.boxSource = box
    val out = RetouchDetection.meshesAt("clip", 0L, false)
    assertEquals(1, out.size)
    assertTrue("fallback geometry must be honestly marked approximate", out[0].isApproximate)
    assertTrue(RetouchMeshSanitizer.isUsable(out[0]))
  }

  @Test
  fun `degenerate mesh result does NOT block the box-level fallback`() {
    val mesh = FakeMeshSource(listOf(degenerateMesh()))
    val box = FakeBoxSource(listOf(trackedFace()))
    RetouchDetection.meshSource = mesh
    RetouchDetection.boxSource = box
    val out = RetouchDetection.meshesAt("clip", 0L, false)
    assertTrue("a point-less mesh must not masquerade as detection success", out.isNotEmpty())
    assertTrue(out.all { it.isApproximate })
  }

  @Test
  fun `no sources at all is honestly empty`() {
    RetouchDetection.meshSource = null
    RetouchDetection.boxSource = null
    assertEquals(emptyList<RetouchFaceMesh>(), RetouchDetection.meshesAt("clip", 0L, false))
  }

  @Test
  fun `fallback geometry is real detection-driven layout with distinct regions`() {
    val box = FakeBoxSource(listOf(trackedFace()))
    RetouchDetection.meshSource = null
    RetouchDetection.boxSource = box
    val out = RetouchDetection.meshesAt("clip", 0L, false)
    val m = out.single()
    // The fallback mesh must carry the FEATURE regions (eyes/brows/mouth) the mask baker
    // needs for exclusions - a flat single-region blob would smooth over the eyes.
    val regions = (0 until m.vertexCount).map { m.regionOf(it) }.toSet()
    assertTrue("eyes must be a distinct region", regions.contains(RetouchFaceMesh.REGION_EYE))
    assertTrue("mouth must be a distinct region", regions.contains(RetouchFaceMesh.REGION_MOUTH))
    assertTrue(
      "skin regions must exist for the skin mask",
      regions.any { it in RetouchFaceMesh.SKIN_REGIONS },
    )
    // And the geometry must be usable end-to-end (what the mask baker consumes).
    assertTrue(RetouchMeshSanitizer.isUsable(m))
    assertEquals(RetouchFallbackMesh.fromTrackedFace(trackedFace(), "face_1").vertexCount, m.vertexCount)
  }
}
