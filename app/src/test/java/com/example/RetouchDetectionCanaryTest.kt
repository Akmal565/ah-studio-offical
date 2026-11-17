package com.example

import com.example.diagnostics.RetouchDetectionCanary
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

/**
 * Native-crash canary contract for the retouch detection stack (the real-device
 * "app closes when the Retouch panel opens and NO crash report shows" class):
 *
 * The marker must behave exactly like an "analysis in flight" latch that survives
 * process death:
 *  - while an analysis runs (markStart, no markDone) the NEXT process must see it;
 *  - a completed analysis (markStart + markDone) must NOT be seen as a death;
 *  - consumePreviousDeath must CONSUME the marker (one degraded session, then re-probe);
 *  - all of this must hold across a simulated "restart" (fresh reads of the same file).
 */
class RetouchDetectionCanaryTest {

  @Test
  fun `process death during analysis is detected by the next launch`() {
    val dir = Files.createTempDirectory("canary-death").toFile()
    RetouchDetectionCanary.useDirectoryForTest(dir)
    try {
      // Session 1: an analysis starts, then the process dies natively (no markDone).
      RetouchDetectionCanary.markStart()
      // Session 2 (fresh launch): must recognize the death.
      assertTrue("marker lost across sessions", RetouchDetectionCanary.consumePreviousDeath())
      // The death marker is consumed: session 2 runs the fallback, session 3 re-probes.
      assertFalse("marker not consumed", RetouchDetectionCanary.consumePreviousDeath())
    } finally {
      RetouchDetectionCanary.useDirectoryForTest(null)
    }
  }

  @Test
  fun `completed analysis is not treated as a death`() {
    val dir = Files.createTempDirectory("canary-clean").toFile()
    RetouchDetectionCanary.useDirectoryForTest(dir)
    try {
      RetouchDetectionCanary.markStart()
      RetouchDetectionCanary.markDone()
      assertFalse("a finished analysis must not disable the mesh stack",
        RetouchDetectionCanary.consumePreviousDeath())
    } finally {
      RetouchDetectionCanary.useDirectoryForTest(null)
    }
  }

  @Test
  fun `java exception during analysis still clears the marker (only process death latches)`() {
    val dir = Files.createTempDirectory("canary-exception").toFile()
    RetouchDetectionCanary.useDirectoryForTest(dir)
    try {
      // ClipMeshTracker clears the marker in a finally block, so a recoverable Java
      // exception inside analysis must leave no marker - last_crash.txt carries that case.
      RetouchDetectionCanary.markStart()
      try {
        throw IllegalStateException("recoverable analysis failure")
      } catch (t: Throwable) {
        // caller logs, then the finally in analyzeBlocking always runs:
      } finally {
        RetouchDetectionCanary.markDone()
      }
      assertFalse(RetouchDetectionCanary.consumePreviousDeath())
    } finally {
      RetouchDetectionCanary.useDirectoryForTest(null)
    }
  }

  @Test
  fun `no marker at all reads as a healthy previous session`() {
    val dir = Files.createTempDirectory("canary-fresh").toFile()
    RetouchDetectionCanary.useDirectoryForTest(dir)
    try {
      assertFalse(RetouchDetectionCanary.consumePreviousDeath())
      // And an empty-directory consume is repeatable.
      assertFalse(RetouchDetectionCanary.consumePreviousDeath())
    } finally {
      RetouchDetectionCanary.useDirectoryForTest(null)
    }
  }

  @Test
  fun `concurrent analyses share one latch - last completion clears it`() {
    val dir = Files.createTempDirectory("canary-parallel").toFile()
    RetouchDetectionCanary.useDirectoryForTest(dir)
    try {
      // Two pool threads run analyses in parallel (ClipMeshTracker's pool); the marker is
      // a latch, so overlapping start/done pairs must end with the marker CLEARED.
      val threads = (1..4).map { n ->
        Thread {
          RetouchDetectionCanary.markStart()
          Thread.sleep(5L * n)
          RetouchDetectionCanary.markDone()
        }
      }
      threads.forEach { it.start() }
      threads.forEach { it.join(5000) }
      assertFalse("overlapping analyses left the death marker behind",
        RetouchDetectionCanary.consumePreviousDeath())
    } finally {
      RetouchDetectionCanary.useDirectoryForTest(null)
    }
  }
}
