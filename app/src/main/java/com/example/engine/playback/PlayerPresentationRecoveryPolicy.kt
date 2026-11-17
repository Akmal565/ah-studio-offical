package com.example.engine.playback

/**
 * Per-pass decision of the player-path presentation recovery that runs after a compositor exit —
 * the "deleted the effect and now Play does nothing / the preview stays a small frozen picture"
 * bug. The compositor's last frame used to stay painted over the player path while the player's
 * video track re-enabled and its surface re-bound, and the unforced present was skipped by the
 * 40 ms/same-position throttle.
 *
 * The recovery loop in [VideoPlaybackEngine] re-evaluates this policy on every pass (bounded
 * budget) and acts on the decision:
 *
 *  - [Decision.ABORT]         — the reason for recovery is gone (compositor re-activated, trim
 *                               preview took over, export suspended the preview). Stop silently.
 *  - [Decision.DONE]          — presentation VERIFIED: playback runs (frames flowing) or a
 *                               rendered-first-frame event is fresh. Success stop.
 *  - [Decision.REBIND_SURFACE]— the TextureView reports no bound surface (the exact silent no-op
 *                               that used to leave the player audio-only). Re-bind the remembered
 *                               primary surface and spend this pass on it.
 *  - [Decision.FORCE_PRESENT] — surface bound, nothing presented yet: force one UNTHROTTLED
 *                               paused-frame present (the throttle would skip it).
 *
 * Pure and side-effect free so the delete-effect → play-restored contract is pinned by JVM tests.
 */
object PlayerPresentationRecoveryPolicy {

  enum class Decision { ABORT, DONE, REBIND_SURFACE, FORCE_PRESENT }

  /**
   * @param compositorActive   the GPU compositor is active again (recovery is pointless).
   * @param trimPreviewMode    a trim preview owns the transport/surface.
   * @param suspendedForExport an export suspended the preview.
   * @param playing            playback is actually running (frames present continuously).
   * @param firstFrameFresh    onRenderedFirstFrame fired within the freshness window (proof the
   *                           player path put a real frame on the bound surface).
   * @param surfaceBound       the player currently has a bound output surface.
   */
  fun decide(
    compositorActive: Boolean,
    trimPreviewMode: Boolean,
    suspendedForExport: Boolean,
    playing: Boolean,
    firstFrameFresh: Boolean,
    surfaceBound: Boolean,
  ): Decision = when {
    compositorActive || trimPreviewMode || suspendedForExport -> Decision.ABORT
    playing -> Decision.DONE
    firstFrameFresh -> Decision.DONE
    !surfaceBound -> Decision.REBIND_SURFACE
    else -> Decision.FORCE_PRESENT
  }
}
