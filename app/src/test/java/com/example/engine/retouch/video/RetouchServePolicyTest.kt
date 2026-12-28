package com.example.engine.retouch.video

import com.example.engine.retouch.mesh.RetouchFaceMesh
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Locks the serve-strength decay that fixes the reported "mask moves away from the face when
 * playback starts" (BUG-B, 20-agent audit): during playback the async mesh analysis cannot keep
 * pace with the presentation clock, so the stage is served the nearest cached mesh within the
 * hold window. Rendering that stale mesh at FULL strength visibly moved the mask off the moving
 * face; the served strength now decays with mesh age (1.0 fresh -> 0.5 at the hold edge), while
 * exact analyses (paused frames, export blocking) stay at 1.0.
 */
class RetouchServePolicyTest {

  private fun mesh(timestampUs: Long) = RetouchFaceMesh(
    faceKey = "face_1", meshTrackId = 1L, vertices = FloatArray(3 * 3),
    regionIds = IntArray(3), triangles = IntArray(0),
    bounds = floatArrayOf(0.2f, 0.2f, 0.8f, 0.8f), confidence = 1f,
    timestampUs = timestampUs, isApproximate = false,
  )

  @Test
  fun freshAnalysisRendersAtFullStrength() {
    assertEquals(1f, RetouchServePolicy.strengthScale(0L), 1e-6f)
    assertEquals(1f, RetouchServePolicy.strengthScale(RetouchServePolicy.FULL_STRENGTH_AGE_US), 1e-6f)
  }

  @Test
  fun strengthDecaysMonotonicallyInsideTheHoldWindow() {
    val a = RetouchServePolicy.strengthScale(150_000L)
    val b = RetouchServePolicy.strengthScale(250_000L)
    val c = RetouchServePolicy.strengthScale(350_000L)
    assertTrue("the decay must be monotonic in age", a > b && b > c)
    assertTrue("a mid-hold mesh still renders most of its strength", a > 0.7f)
  }

  @Test
  fun holdEdgeServesHalfStrengthNeverFull() {
    assertEquals(
      "at the hold edge the mask is half-faded, not full-strength off-face",
      RetouchServePolicy.MIN_SERVE_SCALE,
      RetouchServePolicy.strengthScale(RetouchServePolicy.HALF_STRENGTH_AGE_US),
      1e-6f,
    )
    assertEquals(
      RetouchServePolicy.MIN_SERVE_SCALE,
      RetouchServePolicy.strengthScale(10_000_000L),
      1e-6f,
    )
  }

  @Test
  fun meshAgeIsTheStalestServedMeshRelativeToThePresentedFrame() {
    val presentedAt = 5_000_000L
    val meshes = listOf(mesh(presentedAt - 40_000L), mesh(presentedAt - 300_000L))
    assertEquals(300_000L, RetouchServePolicy.meshAgeUs(presentedAt, meshes))
    assertEquals(
      "a negative age (mesh analyzed AFTER the request) is not a decay signal",
      0L,
      RetouchServePolicy.meshAgeUs(1_000L, listOf(mesh(4_000L))),
    )
    assertEquals(0L, RetouchServePolicy.meshAgeUs(presentedAt, emptyList()))
  }
}
