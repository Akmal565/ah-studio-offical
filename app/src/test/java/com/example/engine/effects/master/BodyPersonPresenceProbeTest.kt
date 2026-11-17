package com.example.engine.effects.master

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pins the honest person-presence contract used by Body Effect previews:
 *
 *  - a person counts as PRESENT only when at least one of the 8 CORE joints passes the same
 *    0.35 likelihood gate ClipBodyTracker renders with — "probe says present" and "the effect
 *    can draw" must always agree;
 *  - an empty / fully-rejected detection is decisively ABSENT (the panel then says so instead
 *    of showing a silently unchanged preview);
 *  - missing landmarks (null) are never counted as evidence in either direction.
 */
class BodyPersonPresenceProbeTest {

  @Test
  fun `at least one core joint past the gate means present`() {
    assertEquals(BodyPersonPresenceProbe.Presence.PRESENT, BodyPersonPresenceProbe.decide(1))
    assertEquals(BodyPersonPresenceProbe.Presence.PRESENT, BodyPersonPresenceProbe.decide(8))
  }

  @Test
  fun `zero core joints past the gate is decisively absent`() {
    assertEquals(BodyPersonPresenceProbe.Presence.ABSENT, BodyPersonPresenceProbe.decide(0))
  }

  @Test
  fun `counting uses the exact ClipBodyTracker likelihood gate`() {
    val atGate = List(8) { BodyPersonPresenceProbe.MIN_JOINT_LIKELIHOOD }
    assertEquals(8, BodyPersonPresenceProbe.countCoreJoints(atGate))

    val justBelow = List(8) { BodyPersonPresenceProbe.MIN_JOINT_LIKELIHOOD - 0.001f }
    assertEquals(0, BodyPersonPresenceProbe.countCoreJoints(justBelow))
  }

  @Test
  fun `missing landmarks are never evidence`() {
    assertEquals(0, BodyPersonPresenceProbe.countCoreJoints(List(8) { null }))
    // Strong joints beyond the core 8 (eyes, nose, wrists) do not make a body pose.
    val extendedOnly = List(15) { if (it < 8) null else 0.99f }
    assertEquals(0, BodyPersonPresenceProbe.countCoreJoints(extendedOnly))
    // Only the FIRST 8 entries are core: a strong 9th entry cannot rescue an absent core.
    val mixed = List(8) { null } + 0.99f
    assertEquals(0, BodyPersonPresenceProbe.countCoreJoints(mixed))
  }

  @Test
  fun `mixed core evidence counts only what passed`() {
    val likelihoods = listOf<Float?>(
      0.9f, 0.9f,             // shoulders pass
      0.1f, 0.2f,             // hips rejected
      null, null,             // knees missing
      BodyPersonPresenceProbe.MIN_JOINT_LIKELIHOOD, 0.5f, // ankle at gate + one pass
    )
    assertEquals(4, BodyPersonPresenceProbe.countCoreJoints(likelihoods))
    assertEquals(
      BodyPersonPresenceProbe.Presence.PRESENT,
      BodyPersonPresenceProbe.decide(BodyPersonPresenceProbe.countCoreJoints(likelihoods)),
    )
  }

  @Test
  fun `the gate matches the renderer's tracker so probe and drawing always agree`() {
    // The contract that matters: BodyPoseCanvasStage / mask effects draw when ClipBodyTracker
    // accepts a pose (>= 1 core joint at >= 0.35). The probe must use the SAME numbers.
    assertEquals(0.35f, BodyPersonPresenceProbe.MIN_JOINT_LIKELIHOOD)
    assertEquals(8, BodyPersonPresenceProbe.CORE_JOINT_COUNT)
  }
}
