package com.example.engine.composition.gpu

import com.ahstudio.face.core.Vec2
import com.example.engine.effects.BodyPose
import com.example.engine.effects.master.BodyPoseOverlaySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-math contract of the pose-canvas Body Effects: trails are timestamp-windowed and ordered,
 * particles are a pure function of (history, now) so preview and export render identically.
 */
class BodyPoseCanvasMathTest {

  private fun pose(x: Float, y: Float): BodyPose = BodyPose(
    leftShoulder = Vec2(x, y),
    rightShoulder = Vec2(x + 0.1f, y),
    leftHip = Vec2(x, y + 0.2f),
    rightHip = Vec2(x + 0.1f, y + 0.2f),
    leftKnee = null, rightKnee = null, leftAnkle = null, rightAnkle = null,
    confidence = 1f,
    leftWrist = Vec2(x, y),
    rightWrist = Vec2(x + 0.1f, y),
  )

  private val anchor: (BodyPose) -> Vec2? = { BodyPoseOverlaySpec.trailAnchor(it) }

  @Test
  fun trailAnchorPrefersTheTrackedHands() {
    val a = anchor(pose(0.3f, 0.4f))!!
    assertEquals(0.35f, a.x, 0.0001f)
    assertEquals(0.4f, a.y, 0.0001f)
  }

  @Test
  fun trailPointsAreOrderedOldToNewAndWindowed() {
    val history = listOf(
      2_000_000L to pose(0.05f, 0.05f),  // 3s old — outside the 1.2s window, dropped
      5_000_000L to pose(0.1f, 0.1f),
      4_000_000L to pose(0.2f, 0.2f),
      4_500_000L to pose(0.3f, 0.3f),
    )
    val now = 5_000_000L
    val points = BodyPoseCanvasMath.trailPoints(history, BodyPoseOverlaySpec.TRAIL_WINDOW_US, now, anchor)
    // Oldest first; only samples inside [now - window, now] survive.
    assertEquals(listOf(4_000_000L, 4_500_000L, 5_000_000L), points.map { it.tUs })
  }

  @Test
  fun staleTrailPointsAreClearedOnSeek() {
    val history = listOf(
      10_000_000L to pose(0.1f, 0.1f),
      10_500_000L to pose(0.2f, 0.2f),
    )
    // Seeked back to t=2s: nothing within the window may be drawn (no stale trail).
    val points = BodyPoseCanvasMath.trailPoints(history, BodyPoseOverlaySpec.TRAIL_WINDOW_US, 2_000_000L, anchor)
    assertTrue(points.isEmpty())
  }

  @Test
  fun particlesAreAPureFunctionOfHistoryAndTime() {
    val history = listOf(
      4_000_000L to pose(0.2f, 0.3f),
      4_300_000L to pose(0.25f, 0.32f),
      4_600_000L to pose(0.3f, 0.34f),
    )
    val now = 4_800_000L
    val a = BodyPoseCanvasMath.particles(history, now, BodyPoseOverlaySpec.PARTICLE_LIFETIME_US, anchor)
    val b = BodyPoseCanvasMath.particles(history, now, BodyPoseOverlaySpec.PARTICLE_LIFETIME_US, anchor)
    assertEquals(a, b)
    assertEquals(history.size, a.size)
    // Every particle carries its emission time (timestamp-keyed, not wall-clock).
    assertEquals(history.map { it.first }, a.map { it.bornUs })
  }

  @Test
  fun expiredParticlesDisappearAndMotionIsDeterministic() {
    val history = listOf(1_000_000L to pose(0.2f, 0.3f))
    val lifetime = BodyPoseOverlaySpec.PARTICLE_LIFETIME_US
    assertTrue(BodyPoseCanvasMath.particles(history, 1_000_000L + lifetime + 1, lifetime, anchor).isEmpty())

    val p = BodyPoseCanvasMath.particles(history, 1_000_000L, lifetime, anchor).single()
    val (x1, y1) = p.positionAt(1_000_000L)
    val (x2, y2) = p.positionAt(1_000_000L)
    assertEquals(x1, x2, 0f)
    assertEquals(y1, y2, 0f)
    // The particle actually moves over its life (driven by the deterministic velocity).
    val (x3, y3) = p.positionAt(1_000_000L + lifetime / 2)
    assertTrue(x1 != x3 || y1 != y3)
  }

  @Test
  fun emptyHistoryRendersNothing() {
    assertTrue(BodyPoseCanvasMath.trailPoints(emptyList(), 1_000_000L, 5_000_000L, anchor).isEmpty())
    assertTrue(BodyPoseCanvasMath.particles(emptyList(), 5_000_000L, 1_000_000L, anchor).isEmpty())
  }
}
