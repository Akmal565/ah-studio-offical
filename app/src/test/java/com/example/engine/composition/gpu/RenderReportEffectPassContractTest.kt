package com.example.engine.composition.gpu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the render-report contract that fixes the reported "applying an Effects-tool effect turns
 * the playback preview black; setting it back to None brings the video back" bug.
 *
 * The GPU compositor's post-process effect pass clears its output framebuffer BEFORE drawing.
 * When the effect draw fails for any reason (the effect shader program did not compile on the
 * device, or the draw raised a GL error), the pass must NOT hand back that cleared texture: the
 * composed frame is kept instead (the same honest identity fallback the player path uses), and
 * the skip travels through [GpuCompositionRenderer.RenderReport.effectPassFailure] so the export
 * validator and the preview diagnostics can tell "effect draw failed" apart from a clean frame.
 *
 * The GL loop itself needs an EGL context (the render methods are exercised on devices and by the
 * instrumented GPU tests); what is provable on a plain JVM is the REPORT contract every caller
 * depends on, plus the shape checks of the verifier that keeps the GL loop honest.
 */
class RenderReportEffectPassContractTest {

  @Test
  fun `a skipped effect pass is visible in the report`() {
    val report = GpuCompositionRenderer.RenderReport(
      layersDrawn = 2,
      compositedTexture = 42,
      usedNativeCompositor = false,
      effectPassFailure = "effect pass GLITCH drew nothing (programEffect=MISSING, glDetail=none)"
    )
    assertFalse("the frame still carries the composed picture", report.drewNothing)
    assertTrue(
      "describe() must surface the effect-pass failure",
      report.describe().contains("effectPassFailure={")
    )
    assertTrue(report.describe().contains("GLITCH"))
  }

  @Test
  fun `a clean frame reports no effect-pass failure`() {
    val report = GpuCompositionRenderer.RenderReport(
      layersDrawn = 3,
      compositedTexture = 7,
      usedNativeCompositor = true
    )
    assertNull(report.effectPassFailure)
    assertFalse(
      "a clean frame must not claim a skipped pass",
      report.describe().contains("effectPassFailure=")
    )
  }

  @Test
  fun `the failure field defaults stay backward compatible for existing callers`() {
    // Existing constructions (export engine, compositor) pass no effectPassFailure: the field
    // must default to null so every pre-existing call site compiles and behaves unchanged.
    val legacy = GpuCompositionRenderer.RenderReport(
      layersDrawn = 0,
      compositedTexture = 0,
      usedNativeCompositor = false,
      failure = "the Kotlin compositor drew nothing (program2D=false)"
    )
    assertNull(legacy.effectPassFailure)
    assertFalse("the main-pass flag defaults to false", legacy.mainTextureFailed)
    assertFalse("the blit flag defaults to false", legacy.blitFailed)
    assertTrue(legacy.drewNothing)
    assertTrue(legacy.describe().contains("failure=\"the Kotlin compositor drew nothing"))
    assertFalse(legacy.describe().contains("effectPassFailure="))
  }

  @Test
  fun `a failed main video pass makes the frame empty no matter what else drew`() {
    // The reported "selecting a Body Effects preset turns the playback preview black; None does
    // not restore it" bug, final layer: the main OES→2D conversion cleared its FBO, a failed draw
    // left the CLEARED BLACK texture in place, and the whole downstream chain processed black.
    // Even when overlay/text layers did draw (or the composition kept a real texture id), the
    // frame has NO real video input and must count as drawn-nothing, so the preview compositor
    // refuses to present it and the engine's watchdogs recover through the player path.
    val mainFailed = GpuCompositionRenderer.RenderReport(
      layersDrawn = 3,
      compositedTexture = 42,
      usedNativeCompositor = true,
      mainTextureFailed = true
    )
    assertTrue("a frame without its video input is not a picture", mainFailed.drewNothing)
    assertTrue(mainFailed.describe().contains("mainTextureFailed=true"))
  }

  @Test
  fun `a failed final blit makes the frame empty even with a real composited texture`() {
    // Framebuffer 0 is cleared opaque black right before the blit: a blit that failed or was
    // skipped (missing program, dead texture) leaves the DESTINATION black while the report
    // still names a real compositedTexture. The flag must turn that frame into drawn-nothing.
    val blitFailed = GpuCompositionRenderer.RenderReport(
      layersDrawn = 2,
      compositedTexture = 9,
      usedNativeCompositor = false,
      blitFailed = true
    )
    assertTrue("a surface that kept its cleared colour is not a presented picture", blitFailed.drewNothing)
    assertTrue(blitFailed.describe().contains("blitFailed=true"))
  }

  @Test
  fun `a clean frame with both new flags false is not drawn-nothing`() {
    val clean = GpuCompositionRenderer.RenderReport(
      layersDrawn = 1,
      compositedTexture = 5,
      usedNativeCompositor = false
    )
    assertFalse(clean.drewNothing)
    assertFalse(clean.describe().contains("mainTextureFailed=true"))
    assertFalse(clean.describe().contains("blitFailed=true"))
  }

  @Test
  fun `the verifier still guards the effect-pass black-frame contract`() {
    // The GL loop is device-only code; the static verifier (verify_black_frame_recovery.py) is
    // the drift guard that keeps it honest. This test pins that the guard exists and actually
    // checks the fix, so deleting either side of the contract fails a CI-visible check.
    val repoRoot = generateSequence(java.nio.file.Paths.get(System.getProperty("user.dir")).toAbsolutePath()) {
      it.parent
    }.firstOrNull { java.nio.file.Files.exists(it.resolve("gradlew")) }
      ?: error("repo root with gradlew not found above ${System.getProperty("user.dir")}")
    val verifier = repoRoot.resolve("toolchain").resolve("verify")
      .resolve("verify_black_frame_recovery.py")
    val text = java.nio.file.Files.readString(verifier)
    assertTrue(
      "the verifier must keep checking that a failed effect pass never adopts its cleared output",
      "the live preview's effect pass never swaps a black output for the composed frame" in text &&
        "a failed pass is recorded for the RenderReport instead of silently blackening the frame" in text
    )
  }
}
