package com.example.engine.retouch

import com.example.engine.retouch.mesh.RetouchFaceMesh
import com.example.engine.retouch.mesh.RetouchMeshSanitizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Locks the degenerate-mesh rejection that keeps the face-detection fallback chain honest
 * (the "face detect ni kr raha" defect class): a point-less / collapsed / inverted detection
 * used to travel through the whole pipeline as a "real" face - the non-empty list blocked the
 * box-level fallback while every mask it baked was empty, so a selected preset visibly did
 * nothing and detection looked dead.
 */
class RetouchMeshSanitizerTest {

  private fun mesh(
    vertices: FloatArray,
    bounds: FloatArray = floatArrayOf(0.2f, 0.2f, 0.8f, 0.8f),
    labels: ((index: Int) -> Int)? = null,
  ) = RetouchFaceMesh(
    faceKey = "face_1", meshTrackId = 1L, vertices = vertices,
    regionIds = IntArray(vertices.size / 3) { idx ->
      // Default labels carry eye+mouth feature points so the fixture mirrors a REAL 468-point
      // mesh (the degraded-label guard requires eye AND mouth labels to consider a mesh real).
      labels?.invoke(idx) ?: when (idx % 3) {
        0 -> RetouchFaceMesh.REGION_EYE
        1 -> RetouchFaceMesh.REGION_MOUTH
        else -> RetouchFaceMesh.REGION_FACE_BOUNDARY
      }
    },
    triangles = IntArray(0), bounds = bounds, confidence = 1f, timestampUs = 0L, isApproximate = false,
  )

  private fun realMesh(): FloatArray {
    // A small but real face quad spanning a 0.3x0.3 region.
    return floatArrayOf(
      0.3f, 0.3f, 0f, 0.6f, 0.3f, 0f, 0.3f, 0.6f, 0f, 0.6f, 0.6f, 0f,
    )
  }

  @Test
  fun `real mesh passes the sanitizer`() {
    assertTrue(RetouchMeshSanitizer.isUsable(mesh(realMesh())))
  }

  @Test
  fun `all-zero vertices (BOUNDING_BOX_ONLY-style result) are rejected`() {
    val degenerate = FloatArray(468 * 3) // every vertex at (0,0,0)
    val m = mesh(degenerate, bounds = floatArrayOf(0f, 0f, 0f, 0f))
    assertFalse("a point-less mesh must not masquerade as a detected face", RetouchMeshSanitizer.isUsable(m))
  }

  @Test
  fun `collapsed bounds are rejected even when vertices span a region`() {
    // Inverted/collapsed BOX with real vertices: the conversion lost the box (width 0).
    assertFalse(
      RetouchMeshSanitizer.isUsable(mesh(realMesh(), bounds = floatArrayOf(0.5f, 0.5f, 0.5f, 0.5f))),
    )
  }

  @Test
  fun `inverted bounds are rejected`() {
    assertFalse(
      RetouchMeshSanitizer.isUsable(mesh(realMesh(), bounds = floatArrayOf(0.8f, 0.2f, 0.2f, 0.8f))),
    )
  }

  @Test
  fun `vertices clamped into a line are rejected`() {
    // Bounds LOOK real but every vertex was clamped onto one x line (conversion artifact).
    val line = floatArrayOf(0.5f, 0.3f, 0f, 0.5f, 0.6f, 0f, 0.5f, 0.45f, 0f)
    val m = mesh(line, bounds = floatArrayOf(0.3f, 0.3f, 0.6f, 0.6f))
    assertFalse("a line of vertices is not a face region", RetouchMeshSanitizer.isUsable(m))
  }

  @Test
  fun `fewer than three vertices are rejected`() {
    val twoPoints = floatArrayOf(0.3f, 0.3f, 0f, 0.6f, 0.6f, 0f)
    assertFalse(RetouchMeshSanitizer.isUsable(mesh(twoPoints)))
  }

  @Test
  fun `usableOnly preserves order and drops only degenerate entries`() {
    val good = mesh(realMesh())
    val bad = mesh(FloatArray(468 * 3), floatArrayOf(0f, 0f, 0f, 0f))
    val out = RetouchMeshSanitizer.usableOnly(listOf(bad, good, bad))
    assertEquals(listOf(good), out)
  }
}
