package com.example.engine.playback

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pins the per-pass decision contract of the post-compositor-exit presentation recovery — the
 * engine half of the "deleted the effect and now Play does nothing / the preview stays a small
 * frozen picture" bug. The engine acts on exactly these decisions; the tests pin WHAT it acts on:
 *
 *  - any takeover (compositor back on, trim preview, export suspension) aborts silently;
 *  - real presentation evidence (playback running / fresh rendered-first-frame) stops as DONE;
 *  - an unbound surface is re-bound first (the silent audio-only no-op);
 *  - a bound surface with no presented frame gets one forced, unthrottled present.
 */
class PlayerPresentationRecoveryPolicyTest {

  private fun decide(
    compositorActive: Boolean = false,
    trimPreviewMode: Boolean = false,
    suspendedForExport: Boolean = false,
    playing: Boolean = false,
    firstFrameFresh: Boolean = false,
    surfaceBound: Boolean = true,
  ) = PlayerPresentationRecoveryPolicy.decide(
    compositorActive, trimPreviewMode, suspendedForExport,
    playing, firstFrameFresh, surfaceBound,
  )

  // --- The delete-effect transition itself -----------------------------------------------------

  @Test
  fun `deleted effect - compositor just exited, surface still bound - forces a present`() {
    // The exact state right after exitCompositorMode(): player path active, nothing presented yet.
    assertEquals(PlayerPresentationRecoveryPolicy.Decision.FORCE_PRESENT, decide())
  }

  @Test
  fun `deleted effect - surface lost during teardown - rebinds before presenting`() {
    assertEquals(PlayerPresentationRecoveryPolicy.Decision.REBIND_SURFACE, decide(surfaceBound = false))
  }

  // --- Takeover aborts (never a refresh loop over an active owner) ------------------------------

  @Test
  fun `compositor re-activated - abort`() {
    assertEquals(PlayerPresentationRecoveryPolicy.Decision.ABORT, decide(compositorActive = true))
  }

  @Test
  fun `trim preview owns the surface - abort`() {
    assertEquals(PlayerPresentationRecoveryPolicy.Decision.ABORT, decide(trimPreviewMode = true))
  }

  @Test
  fun `export suspended the preview - abort`() {
    assertEquals(PlayerPresentationRecoveryPolicy.Decision.ABORT, decide(suspendedForExport = true))
  }

  // --- Presentation evidence stops the recovery as success --------------------------------------

  @Test
  fun `playback actually running - done`() {
    assertEquals(PlayerPresentationRecoveryPolicy.Decision.DONE, decide(playing = true))
  }

  @Test
  fun `fresh rendered-first-frame event - done even when paused`() {
    // A paused seek that presented the original frame is the successful end state after a delete.
    assertEquals(PlayerPresentationRecoveryPolicy.Decision.DONE, decide(firstFrameFresh = true))
  }

  @Test
  fun `stale first-frame event with no surface - still rebinds (freshness window expired)`() {
    assertEquals(
      PlayerPresentationRecoveryPolicy.Decision.REBIND_SURFACE,
      decide(firstFrameFresh = false, surfaceBound = false),
    )
  }

  // --- Priority order ---------------------------------------------------------------------------

  @Test
  fun `abort wins over every other signal`() {
    assertEquals(
      PlayerPresentationRecoveryPolicy.Decision.ABORT,
      decide(compositorActive = true, playing = true, firstFrameFresh = true, surfaceBound = true),
    )
  }

  @Test
  fun `playing wins over a lost surface`() {
    // Frames are flowing — a re-bind would only disturb a working presentation.
    assertEquals(
      PlayerPresentationRecoveryPolicy.Decision.DONE,
      decide(playing = true, surfaceBound = false),
    )
  }

  @Test
  fun `fresh first frame wins over a lost surface`() {
    assertEquals(
      PlayerPresentationRecoveryPolicy.Decision.DONE,
      decide(firstFrameFresh = true, surfaceBound = false),
    )
  }
}
