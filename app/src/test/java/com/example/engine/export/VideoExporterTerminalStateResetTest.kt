package com.example.engine.export

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Pins the fix for the "first video's complete export page reappears" bug.
 *
 * Reported scenario (Roman Urdu): user exports video A, completes, goes back to the editor,
 * edits video B, taps Export — and the Export screen shows A's "Export Complete" page again
 * instead of the fresh configuration form. Root cause: after [VideoExporter.completeExternalExport]
 * set [ExportState.Success], nothing ever reset the in-memory state back to [ExportState.Idle]
 * until either a new export was started (which goes straight to Rendering) or the export coroutine
 * threw a CancellationException. So a Success/Error state lived forever across export sessions
 * and the panel showed a stale snapshot.
 *
 * The fix is [VideoExporter.dismissTerminalExportResult]: called from
 * [com.example.ui.StudioViewModel.navigateTo] whenever the user leaves the Export screen, it
 * clears Success/Error back to Idle, leaves a still-running Rendering untouched (so a render
 * the user navigated away from mid-flight survives), and is a no-op on Idle.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VideoExporterTerminalStateResetTest {

  private fun newExporter(): VideoExporter = VideoExporter(ApplicationProvider.getApplicationContext())

  @Test
  fun freshExporter_isIdle() {
    val exporter = newExporter()
    assertEquals(ExportState.Idle, exporter.exportState.value)
  }

  @Test
  fun dismissTerminalExportResult_resetsSuccessToIdle() {
    val exporter = newExporter()
    val fakeFile = File.createTempFile("exportA", ".mp4").apply { writeBytes(ByteArray(64)) }
    try {
      exporter.completeExternalExport(fakeFile, durationMs = 5_000L, wallClockMs = 1_200L)
      // Sanity: the Success state really landed with the file we passed.
      val success = exporter.exportState.value
      assertTrue("expected Success after completeExternalExport, got $success", success is ExportState.Success)
      assertEquals(fakeFile, (success as ExportState.Success).file)

      // The fix: dismissal drops the in-memory snapshot back to Idle.
      exporter.dismissTerminalExportResult()
      assertEquals(ExportState.Idle, exporter.exportState.value)
    } finally {
      fakeFile.delete()
    }
  }

  @Test
  fun dismissTerminalExportResult_resetsErrorToIdle() {
    val exporter = newExporter()
    exporter.failExternalExport("Encoder init failed")
    assertTrue("expected Error after failExternalExport, got ${exporter.exportState.value}",
      exporter.exportState.value is ExportState.Error)

    exporter.dismissTerminalExportResult()
    assertEquals(ExportState.Idle, exporter.exportState.value)
  }

  /**
   * Critical: dismissal MUST NOT abort a render the user navigated away from. The Close button on
   * the export process page intentionally leaves the export running in the background — if the user
   * then hops to Home / Library / Notifications and comes back, the render page must still show.
   */
  @Test
  fun dismissTerminalExportResult_doesNotTouchRenderingState() {
    val exporter = newExporter()
    exporter.beginExternalExport(
      ExportConfig(
        resolution = com.example.domain.model.Resolution.RES_1080P,
        frameRate = com.example.domain.model.FrameRate.FPS_30,
        quality = com.example.domain.model.ExportQuality.HIGH,
        customBitrateKbps = 12_000,
        codecProfile = CodecProfile.AUTO
      )
    )
    val rendering = exporter.exportState.value
    assertTrue("expected Rendering after beginExternalExport, got $rendering",
      rendering is ExportState.Rendering)

    // A navigation event during the render must not destroy the in-flight Rendering state.
    exporter.dismissTerminalExportResult()

    val after = exporter.exportState.value
    assertTrue("Rendering must survive dismissal (got $after)", after is ExportState.Rendering)
    assertEquals(rendering, after)
  }

  @Test
  fun dismissTerminalExportResult_isIdempotentOnIdle() {
    val exporter = newExporter()
    // Already Idle — calling dismiss must be a no-op (no spurious state churn, no exception).
    exporter.dismissTerminalExportResult()
    exporter.dismissTerminalExportResult()
    assertEquals(ExportState.Idle, exporter.exportState.value)
  }

  /**
   * Guards the second half of the user's report: "jb dosri vedio export kr rhy han to uska alag se
   * page open ho" — when the second export starts, its own Rendering page must take over cleanly
   * even if a stale Success somehow survived (defensive: in production the navigateTo hook
   * already clears it, but beginExternalExport must also overwrite on its own).
   */
  @Test
  fun beginExternalExport_overwritesStaleSuccessState() {
    val exporter = newExporter()
    val fileA = File.createTempFile("exportA", ".mp4").apply { writeBytes(ByteArray(64)) }
    try {
      exporter.completeExternalExport(fileA, durationMs = 3_000L, wallClockMs = 800L)
      assertTrue(exporter.exportState.value is ExportState.Success)

      exporter.beginExternalExport(
        ExportConfig(
          resolution = com.example.domain.model.Resolution.RES_1080P,
          frameRate = com.example.domain.model.FrameRate.FPS_30,
          quality = com.example.domain.model.ExportQuality.HIGH,
          customBitrateKbps = 12_000,
          codecProfile = CodecProfile.AUTO
        )
      )
      val after = exporter.exportState.value
      assertTrue("new export must overwrite stale Success (got $after)", after is ExportState.Rendering)
      // The old file reference is no longer held in the state — only the new render's metadata.
      assertEquals(0, (after as ExportState.Rendering).currentFrame)
    } finally {
      fileA.delete()
    }
  }
}
