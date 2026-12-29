package com.example.engine.export

import com.example.domain.model.FrameRate
import com.example.domain.model.Timeline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Regression tests for Mission 3 of the crash investigation: "Ensure only one export session can
 * run at a time" - and, specifically, the ORDERING defect where a duplicate startExport used to
 * reset the RUNNING session's cancel flag (the active export became uncancellable).
 */
class ExportSessionGuardTest {

  @Test
  fun `first begin wins, second begin is refused`() {
    val guard = ExportSessionGuard()
    assertTrue("the first caller owns the session", guard.tryBegin())
    assertFalse("a concurrent second caller must be refused", guard.tryBegin())
    assertTrue(guard.isActive)
  }

  @Test
  fun `finish releases ownership and allows a new session`() {
    val guard = ExportSessionGuard()
    assertTrue(guard.tryBegin())
    guard.finish()
    assertFalse("ownership must be released", guard.isActive)
    assertTrue("a new export must be able to start", guard.tryBegin())
  }

  @Test
  fun `finish is idempotent`() {
    val guard = ExportSessionGuard()
    assertTrue(guard.tryBegin())
    guard.finish()
    guard.finish()
    guard.finish()
    assertFalse(guard.isActive)
    assertTrue(guard.tryBegin())
  }

  @Test
  fun `exactly one of many concurrent callers wins`() {
    val guard = ExportSessionGuard()
    val pool: ExecutorService = Executors.newFixedThreadPool(8)
    val startGate = CountDownLatch(1)
    val winners = AtomicInteger(0)
    val losers = AtomicInteger(0)
    val futures = (1..16).map {
      pool.submit(java.util.concurrent.Callable {
        startGate.await()
        if (guard.tryBegin()) winners.incrementAndGet() else losers.incrementAndGet()
      })
    }
    startGate.countDown()
    futures.forEach { it.get(5, TimeUnit.SECONDS) }
    pool.shutdown()
    assertEquals("exactly one session owner", 1, winners.get())
    assertEquals(15, losers.get())
    assertTrue(guard.isActive)
    guard.finish()
  }

  @Test
  fun `repeated sessions serialize correctly`() {
    val guard = ExportSessionGuard()
    repeat(10) { round ->
      assertTrue("session $round must be able to start", guard.tryBegin())
      assertTrue(guard.isActive)
      guard.finish()
    }
  }
}

/**
 * Engine-level regression: the busy loser of the single-session CAS must NEVER mutate the winner's
 * state. The old `export()` reset `cancelled=false` BEFORE the CAS, so a duplicate startExport
 * cleared the running export's cancel flag and the cancel button stopped working.
 */
@RunWith(RobolectricTestRunner::class)
class ExportSingleSessionRegressionTest {

  private fun tempFile(name: String) =
    java.nio.file.Files.createTempDirectory("ah_export_test").resolve(name).toFile()

  private fun busyEngine(): ProfessionalExportEngine {
    val engine = ProfessionalExportEngine(
      androidx.test.core.app.ApplicationProvider.getApplicationContext()
    )
    // Simulate the RUNNING session: it owns the guard and the user asked to cancel it.
    assertTrue(engine.exportSession.tryBegin())
    engine.cancel()
    return engine
  }

  @Test
  fun `duplicate export while busy returns the single-session failure`() {
    kotlinx.coroutines.runBlocking {
      val engine = busyEngine()
      val result = engine.export(
        projectName = "regression",
        timeline = Timeline(),
        config = com.example.engine.export.ExportConfig(frameRate = FrameRate.FPS_30),
        outputFile = tempFile("busy_path.mp4")
      )
      assertTrue("the busy call must fail, not start a second session", result.isFailure)
      val message = result.exceptionOrNull()?.message ?: ""
      assertTrue(
        "the failure must name the running session (got: $message)",
        message.contains("already running")
      )
      engine.exportSession.finish()
    }
  }

  @Test
  fun `busy export call must not clear the running session's cancel flag`() {
    kotlinx.coroutines.runBlocking {
      val engine = busyEngine()
      assertTrue("precondition: the running session is cancelled", engine.isCancelledForTest)
      engine.export(
        projectName = "regression",
        timeline = Timeline(),
        config = com.example.engine.export.ExportConfig(frameRate = FrameRate.FPS_30),
        outputFile = tempFile("busy_cancel.mp4")
      )
      // THE REGRESSION: the old reset-before-CAS order cleared the flag here, so the running
      // export ignored every subsequent cancel request.
      assertTrue(
        "a rejected duplicate export must not reset the running session's cancel flag",
        engine.isCancelledForTest
      )
      engine.exportSession.finish()
    }
  }

  @Test
  fun `session ownership is released after a failed (non-busy) export`() {
    kotlinx.coroutines.runBlocking {
      val engine = ProfessionalExportEngine(
        androidx.test.core.app.ApplicationProvider.getApplicationContext()
      )
      // An empty timeline fails honestly ("no renderable duration") - the session must still be
      // released, or every later export would be refused forever.
      val result = engine.export(
        projectName = "regression",
        timeline = Timeline(),
        config = com.example.engine.export.ExportConfig(frameRate = FrameRate.FPS_30),
        outputFile = tempFile("empty.mp4")
      )
      assertTrue(result.isFailure)
      assertFalse("the failed attempt must release the session", engine.exportSession.isActive)
    }
  }
}
