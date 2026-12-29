package com.example.engine.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for the "FACE_MESH failed to initialize (NullPointerException)" root cause and
 * its recovery contract.
 *
 *  - [DetectorRetryGate]: a detector construction failure must THROTTLE retries, never latch them
 *    for the process lifetime (the old `by lazy` cached the failure forever).
 *  - [MlKitBootstrap]: without an application context the manual MlKitContext repair reports an
 *    honest false + reason (no crash, no fake success), and a registered failure survives until
 *    reset.
 */
class FaceMeshDetectorRecoveryTest {

  // ---------- DetectorRetryGate: throttled retry, never a permanent latch ----------

  @Test
  fun `first construction attempt is always allowed`() {
    val gate = DetectorRetryGate(minRetryIntervalMs = 4_000L)
    assertTrue(gate.shouldAttempt(nowMs = 1_000L))
  }

  @Test
  fun `failure throttles immediate retry attempts`() {
    val gate = DetectorRetryGate(minRetryIntervalMs = 4_000L)
    assertTrue(gate.shouldAttempt(0L))
    gate.recordFailure(nowMs = 0L, reason = "NullPointerException")
    assertFalse("retry inside the cooldown must be refused", gate.shouldAttempt(1_000L))
    assertFalse(gate.shouldAttempt(3_999L))
  }

  @Test
  fun `retry is allowed after the cooldown elapsed`() {
    val gate = DetectorRetryGate(minRetryIntervalMs = 4_000L)
    gate.recordFailure(nowMs = 0L, reason = "registry missing")
    assertTrue("cooldown elapsed - the gate must reopen", gate.shouldAttempt(4_000L))
    assertEquals(1, gate.failureCount)
  }

  @Test
  fun `success resets the gate and the failure count`() {
    val gate = DetectorRetryGate(minRetryIntervalMs = 4_000L)
    gate.recordFailure(0L, reason = "transient")
    gate.recordFailure(5_000L, reason = "still failing")
    assertEquals(2, gate.failureCount)
    gate.recordSuccess()
    assertEquals(0, gate.failureCount)
    assertTrue(gate.shouldAttempt(5_001L))
  }

  @Test
  fun `repeated failures keep counting and keep re-opening after each cooldown`() {
    val gate = DetectorRetryGate(minRetryIntervalMs = 4_000L)
    for (attempt in 0 until 5) {
      val nowMs = attempt * 4_000L
      assertTrue("attempt ${attempt + 1} must be allowed", gate.shouldAttempt(nowMs))
      gate.recordFailure(nowMs, reason = "device broken")
    }
    assertEquals(5, gate.failureCount)
    assertTrue(gate.shouldAttempt(5 * 4_000L))
  }

  // ---------- MlKitBootstrap: honest verdict without an application context ----------

  @Test
  fun `without a context the repair reports an honest failure, not a crash`() {
    MlKitBootstrap.resetForTest()
    // Plain JVM test: StudioApplication.instance is never initialized here, so the bootstrap has
    // no context. It must return false with a recorded reason - NOT throw, NOT claim success.
    val ok = MlKitBootstrap.ensureInitialized()
    assertFalse(ok)
    val reason = MlKitBootstrap.lastFailureReason
    assertNotNull("the honest reason must be recorded for the caller's failure log", reason)
    assertTrue(reason!!.contains("context"))
  }

  @Test
  fun `failure reason survives until reset`() {
    MlKitBootstrap.resetForTest()
    assertFalse(MlKitBootstrap.ensureInitialized())
    assertNotNull(MlKitBootstrap.lastFailureReason)
    MlKitBootstrap.resetForTest()
    assertEquals(null, MlKitBootstrap.lastFailureReason)
  }

  @Test
  fun `ensureInitialized is safe to call repeatedly from the detector accessor`() {
    MlKitBootstrap.resetForTest()
    // The face-mesh accessor calls this before every construction attempt; repeated calls in the
    // no-context state must be stable, never throw.
    assertFalse(MlKitBootstrap.ensureInitialized())
    assertFalse(MlKitBootstrap.ensureInitialized())
    assertFalse(MlKitBootstrap.ensureInitialized())
  }
}
