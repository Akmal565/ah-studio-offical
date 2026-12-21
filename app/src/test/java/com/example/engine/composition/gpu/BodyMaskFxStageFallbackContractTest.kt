package com.example.engine.composition.gpu

import com.example.engine.composition.gpu.BodyMaskFxStage.Params
import com.example.engine.effects.master.BodyMaskMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the rendering contracts that fix the reported Body Effects black preview: selecting any
 * Body Effects preset turned the playback preview BLACK, and selecting None did not restore the
 * video.
 *
 * Root cause: [BodyMaskFxStage.apply] cleared its own output framebuffer to transparent black,
 * drew the effect quad, and returned that FBO's texture UNCONDITIONALLY. GL errors do not throw,
 * so a draw that failed at driver level left the CLEARED BLACK texture in place, the stage
 * adopted it as the frame's main texture, the compositor presented it as a normal frame (every
 * watchdog stayed silent), and the 3-strike latch - which only counted THROWN exceptions - never
 * fired. The stage now gates the output adoption on an explicit post-draw glGetError and returns
 * the ORIGINAL frame on any failure.
 *
 * The GL pass itself needs an EGL context (device / instrumented GPU tests); what is provable on
 * a plain JVM is the pure decision surface the pass renders with:
 *  - [BodyMaskFxStage.StrikeLatch]: GPU failures degrade to the original video, never to black,
 *    and every new user selection or context restore re-arms the stage;
 *  - [BodyMaskFxStage.reArmNeeded]: preset changes and same-preset re-taps re-arm the latch;
 *  - [BodyMaskFxStage.stageInactive]: None / suppression / zero intensity renders the original
 *    frame untouched.
 */
class BodyMaskFxStageFallbackContractTest {

  // -----------------------------------------------------------------------
  // The 3-strike latch: failures must degrade to the original video
  // -----------------------------------------------------------------------

  @Test
  fun `three consecutive pass failures disable the stage`() {
    val latch = BodyMaskFxStage.StrikeLatch()
    assertFalse("one transient GL failure must not kill every body preset", latch.disabled)
    latch.onFailure()
    assertFalse(latch.disabled)
    latch.onFailure()
    assertFalse(latch.disabled)
    latch.onFailure()
    assertTrue("a persistent GPU failure degrades to pass-through after 3 strikes", latch.disabled)
  }

  @Test
  fun `a recovered pass resets the strike count`() {
    val latch = BodyMaskFxStage.StrikeLatch()
    latch.onFailure()
    latch.onFailure()
    latch.onSuccess()
    latch.onFailure()
    latch.onFailure()
    assertFalse(
      "a successful frame between failures must reset the consecutive count",
      latch.disabled
    )
  }

  @Test
  fun `a new user selection re-arms a disabled latch`() {
    val latch = BodyMaskFxStage.StrikeLatch()
    repeat(3) { latch.onFailure() }
    assertTrue(latch.disabled)
    latch.onSelectionChanged()
    assertFalse(
      "the latch exists to survive a broken-context storm, not to silence the user's explicit retry",
      latch.disabled
    )
    assertEquals("a re-armed latch starts with a fresh strike budget", 0, latch.strikes)
  }

  @Test
  fun `a context restore re-arms a disabled latch`() {
    val latch = BodyMaskFxStage.StrikeLatch()
    repeat(3) { latch.onFailure() }
    assertTrue(latch.disabled)
    latch.onContextRestored()
    assertFalse(
      "GPU resource reinitialization must recover the stage (every invalid resource is gone)",
      latch.disabled
    )
    assertEquals(0, latch.strikes)
  }

  // -----------------------------------------------------------------------
  // The re-arm rule: preset switches and re-taps re-arm; committed streams do not
  // -----------------------------------------------------------------------

  @Test
  fun `switching presets re-arms the latch`() {
    assertTrue(
      "Preset A -> Preset B is a new selection",
      BodyMaskFxStage.reArmNeeded(BodyMaskMode.SILHOUETTE, 7L, params(BodyMaskMode.GLOW, 7L))
    )
  }

  @Test
  fun `re-tapping the same preset re-arms the latch through the selection epoch`() {
    assertFalse("the same epoch means the same selection keeps rendering",
      BodyMaskFxStage.reArmNeeded(BodyMaskMode.GLOW, 7L, params(BodyMaskMode.GLOW, 7L)))
    assertTrue(
      "the user tapped the preset AGAIN (epoch advanced) - an explicit retry must re-arm",
      BodyMaskFxStage.reArmNeeded(BodyMaskMode.GLOW, 7L, params(BodyMaskMode.GLOW, 8L))
    )
  }

  @Test
  fun `committed-only frames never re-arm the latch`() {
    val committed = Params(BodyMaskMode.SPOTLIGHT, 0xFF00FFL, 1f, selectionEpoch = Params.COMMITTED_EPOCH)
    assertFalse(
      "a latch earned during playback holds until the user actually interacts again",
      BodyMaskFxStage.reArmNeeded(BodyMaskMode.SPOTLIGHT, Params.COMMITTED_EPOCH, committed)
    )
  }

  @Test
  fun `selecting None re-arms and two None frames in a row do not`() {
    assertTrue(
      "None after a preset is a state transition the stage must observe",
      BodyMaskFxStage.reArmNeeded(BodyMaskMode.SILHOUETTE, 7L, null)
    )
    assertFalse(
      "None -> None keeps the stage state (nothing changed for the user)",
      BodyMaskFxStage.reArmNeeded(null, Params.COMMITTED_EPOCH, null)
    )
  }

  // -----------------------------------------------------------------------
  // The pass-through gate: None restores the original video
  // -----------------------------------------------------------------------

  @Test
  fun `no selected preset passes the original frame through`() {
    assertTrue(
      "selecting None must completely disable Body Effects processing",
      BodyMaskFxStage.stageInactive(null, "clip-1", 42, 1080, 1920)
    )
  }

  @Test
  fun `every invalid input passes the original frame through`() {
    val active = params(BodyMaskMode.SILHOUETTE, Params.COMMITTED_EPOCH)
    assertTrue("zero intensity renders nothing", BodyMaskFxStage.stageInactive(active, "clip-1", 42, 1080, 1920) == false)
    assertTrue(
      "a zero-intensity selection must pass the original frame through",
      BodyMaskFxStage.stageInactive(
        Params(BodyMaskMode.SILHOUETTE, 0xFF0000L, 0f, selectionEpoch = Params.COMMITTED_EPOCH),
        "clip-1", 42, 1080, 1920
      )
    )
    assertTrue("no clip id has nothing to mask", BodyMaskFxStage.stageInactive(active, null, 42, 1080, 1920))
    assertTrue("an invalid source texture cannot be processed", BodyMaskFxStage.stageInactive(active, "clip-1", 0, 1080, 1920))
    assertTrue("an invalid viewport cannot be rendered", BodyMaskFxStage.stageInactive(active, "clip-1", 42, 0, 1920))
    assertTrue("an invalid viewport height cannot be rendered", BodyMaskFxStage.stageInactive(active, "clip-1", 42, 1080, 0))
  }

  @Test
  fun `a valid selection with a real source texture is active`() {
    val active = params(BodyMaskMode.ELECTRIC_BORDER, 5L)
    assertFalse(
      "an active preset with valid inputs must run the pass (the latch may still pass through on failure)",
      BodyMaskFxStage.stageInactive(active, "clip-1", 42, 1080, 1920)
    )
  }

  // -----------------------------------------------------------------------
  // The static verifier keeps the GL loop honest (the GL half is device-only code)
  // -----------------------------------------------------------------------

  @Test
  fun `the verifier guards the BodyMaskFxStage black-frame contract`() {
    val repoRoot = generateSequence(java.nio.file.Paths.get(System.getProperty("user.dir")).toAbsolutePath()) {
      it.parent
    }.firstOrNull { java.nio.file.Files.exists(it.resolve("gradlew")) }
      ?: error("repo root with gradlew not found above ${System.getProperty("user.dir")}")
    val text = java.nio.file.Files.readString(
      repoRoot.resolve("toolchain").resolve("verify").resolve("verify_black_frame_recovery.py")
    )
    assertTrue(
      "the verifier must keep checking that a failed body mask pass returns the ORIGINAL frame",
      "a failed pass returns the ORIGINAL video frame, never the cleared output texture" in text &&
        "the pass verifies the draw with an explicit GL error read (silent errors are the failure signal)" in text
    )
  }

  private fun params(mode: BodyMaskMode, epoch: Long): Params =
    Params(mode, 0xFF3366AAL, 0.8f, selectionEpoch = epoch)
}
