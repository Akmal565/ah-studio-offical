package com.example.engine.ai.cutout

/**
 * How often a background-removal mask is analysed, expressed as a *time window* of the timeline
 * instead of a wall-clock interval, so the mapping from a frame to its mask is deterministic: the
 * same project always produces the same mask for the same timeline position.
 *
 * Two callers use it with different requirements:
 *
 *  - the PREVIEW asks with `blocking = false`. It analyses off the GL thread at an ADAPTIVE rate
 *    ([adaptiveIntervalUs]: one analysis per ~2 rendered frames, but never faster than this device's
 *    measured inference time allows, floored at 30/s and capped at 4/s) and keeps the last mask on
 *    screen while a new one is computed, so the frame on screen may be a mask or two old - it must
 *    never blink off mid-playback. Between analyses the mask is motion-compensated
 *    ([MaskMotionEstimator]) so its edges follow a moving subject;
 *  - the EXPORT asks with `blocking = true` and renders each frame exactly once, so it analyses
 *    **one mask per frame** ([FRAME_BUCKET_US]). A coarser export window was tried (one analysis
 *    per 200 ms of timeline, ~6x fewer segmentations) and removed: it made the exported matte step
 *    every sixth frame and lag the subject between steps, which is precisely the "mask flicker /
 *    mask from another frame" defect the engine is supposed to be free of. Correctness of the mask
 *    wins over export speed here.
 *
 * Pure arithmetic on purpose: the cadence decides how much time an export spends segmenting, so it
 * is pinned by `MaskAnalysisCadenceTest` on a plain JVM.
 */
object MaskAnalysisCadence {

  /**
   * The finest cadence: 8 ms, i.e. MORE buckets than frames at any rate up to 125 fps. It has to be
   * finer than a frame, otherwise two successive frames of a 60/120 fps timeline would map to the
   * same bucket and the export would hand one of them the other one's mask.
   */
  const val FRAME_BUCKET_US = 8_000L

  /**
   * Export cadence: one segmentation per frame. Equal to [FRAME_BUCKET_US] on purpose - the export
   * renders every frame once, so anything coarser is a mask that belongs to a different frame.
   * Kept as a named constant because the export path states its cadence explicitly.
   */
  const val EXPORT_WINDOW_US = FRAME_BUCKET_US

  /**
   * Hard floor / ceiling of the preview cadence, in microseconds (frame interval and inference
   * cost are both measured in the same unit by the stage).
   *
   * - 33 ms (30 analyses per second) is the floor: segmenting faster than that buys nothing the eye
   *   can see and would keep a mid-range phone's GPU/NNAPI queue saturated;
   * - 250 ms (4 per second) is the ceiling: even on a device where one inference takes ~100 ms the
   *   matte must still update several times a second, otherwise the motion compensation would have
   *   to extrapolate so far that it stops being an estimate.
   */
  const val PREVIEW_MIN_INTERVAL_US = 33_000L
  const val PREVIEW_MAX_INTERVAL_US = 250_000L

  /**
   * How often the preview should run the segmenter, given what the device is actually doing.
   *
   * @param frameIntervalUs measured interval between two rendered frames on the timeline time base
   *   (the effective rate the compositor is presenting at; 0 when unknown).
   * @param inferenceUs measured duration of one segmentation (0 when not measured yet).
   *
   * The rule: aim for one analysis every ~2 frames, but never schedule them closer than 2.5x the
   * inference time (that would queue work the device cannot finish, which is what makes a preview
   * stutter), and stay inside [PREVIEW_MIN_INTERVAL_US]..[PREVIEW_MAX_INTERVAL_US].
   */
  fun adaptiveIntervalUs(frameIntervalUs: Long, inferenceUs: Long): Long {
    val byFrames = if (frameIntervalUs > 0L) frameIntervalUs * 2L else PREVIEW_MIN_INTERVAL_US
    val byDevice = if (inferenceUs > 0L) (inferenceUs * 5L) / 2L else PREVIEW_MIN_INTERVAL_US
    return maxOf(byFrames, byDevice).coerceIn(PREVIEW_MIN_INTERVAL_US, PREVIEW_MAX_INTERVAL_US)
  }

  /**
   * How old a mask may be and still be shown, given the cadence [intervalUs].
   *
   * Two and a half intervals covers the current analysis plus one that is still in flight (with the
   * margin a slow device needs so the matte never blinks off), clamped to 180..400 ms: beyond ~0.4 s
   * the position is no longer the one the mask was computed for, and holding it would composite the
   * wrong silhouette - the bug this window exists to prevent.
   */
  fun holdUs(intervalUs: Long): Long =
    if (intervalUs <= 0L) 400_000L
    else ((intervalUs * 5L) / 2L).coerceIn(180_000L, 400_000L)

  /**
   * Timeline-time key [frameKeyUs] belongs to, for a window of [windowUs]. Uses floor division, so
   * the mapping is total, monotonic and never collapses a negative position onto bucket 0.
   */
  fun bucketFor(frameKeyUs: Long, windowUs: Long): Long =
    Math.floorDiv(frameKeyUs, if (windowUs > 0L) windowUs else FRAME_BUCKET_US)

  /** Bucket of [frameKeyUs] at the preview's per-frame cadence. */
  fun previewBucketFor(frameKeyUs: Long): Long = bucketFor(frameKeyUs, FRAME_BUCKET_US)

  /** Bucket of [frameKeyUs] at the export's per-frame cadence. */
  fun exportBucketFor(frameKeyUs: Long): Long = bucketFor(frameKeyUs, EXPORT_WINDOW_US)

  /**
   * Segmentations a timeline of [durationUs] at [frameRate] needs at the EXPORT cadence: one per
   * frame (rounded up, because the last frame is still exported).
   */
  fun exportAnalysesFor(durationUs: Long, frameRate: Int): Long {
    if (durationUs <= 0L || frameRate <= 0) return 0L
    return (durationUs * frameRate + 999_999L) / 1_000_000L
  }

  /** Segmentations a timeline of [durationUs] at [frameRate] has: one per frame (floor). */
  fun frameAnalysesFor(durationUs: Long, frameRate: Int): Long {
    if (durationUs <= 0L || frameRate <= 0) return 0L
    return durationUs * frameRate / 1_000_000L
  }

  // -------------------------------------------------------------------------------------------
  // Playback-hold policy: the removed background must never come back mid-playback.
  //
  // A real device's segmenter (one worker thread) cannot produce a mask for EVERY 16/33 ms
  // playback frame, so the preview's freshness window lapses on most frames of a played clip.
  // The stage therefore distinguishes a CONTINUOUS PLAYBACK (rendered frames keep stepping
  // forward by a frame interval) from a SEEK / PAUSE, and holds the last mask during playback
  // instead of exposing the raw, un-cut frame - which was exactly the reported defect: the
  // background the user removed showed again at every other point of the playback. A seek or a
  // paused position still waits for its OWN mask, because holding across a jump would composite
  // another position's silhouette (the "mask from another frame" defect).
  // -------------------------------------------------------------------------------------------

  /** Widest forward delta between two rendered frames that still counts as a playback step. */
  const val PLAYBACK_STEP_MAX_US = 100_000L

  /**
   * How long after the last forward frame step continuous playback is still considered running.
   * Longer than any single dropped frame (a 30/60 fps preview steps every 16-33 ms) and shorter
   * than a pause: a paused preview re-renders the SAME key, never steps, so the hold lapses.
   */
  const val PLAYBACK_CONTINUATION_WINDOW_NS = 300_000_000L

  /**
   * True when timeline key [keyUs] continues [prevKeyUs] as a forward playback step. A step is a
   * strictly positive advance of at most [PLAYBACK_STEP_MAX_US]: frame intervals of 10..250 fps
   * (and the 0-delta re-renders of a paused preview or a half-rate compositor gate are simply not
   * steps - the NEXT real frame step refreshes the continuation instead). A seek (a jump beyond
   * the window or backwards) is not a step and must not extend the hold.
   */
  fun isPlaybackStep(prevKeyUs: Long, keyUs: Long): Boolean {
    if (prevKeyUs == Long.MIN_VALUE) return false
    val delta = keyUs - prevKeyUs
    return delta in 1..PLAYBACK_STEP_MAX_US
  }

  /**
   * True when the last forward frame step ([lastStepAtNs], wall clock) is recent enough that
   * continuous playback is still running. A paused preview stops stepping, so its hold lapses.
   * Total for any input: a never-stepped slot (0) and a clock from the future hold nothing.
   */
  fun inPlaybackContinuation(lastStepAtNs: Long, nowNs: Long): Boolean {
    if (lastStepAtNs <= 0L) return false
    val elapsedNs = nowNs - lastStepAtNs
    return elapsedNs >= 0L && elapsedNs < PLAYBACK_CONTINUATION_WINDOW_NS
  }
}
