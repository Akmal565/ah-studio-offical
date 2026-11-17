package com.example.engine.ai.cutout

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The mask cadence, on a plain JVM.
 *
 * This is the number that decides both how much of an export is spent segmenting the subject and
 * whether an exported frame can end up with a mask that was computed for a *different* frame.
 *
 * What is pinned here:
 *  - the export analyses one mask per frame, and two consecutive frames never share a bucket (a
 *    coarser 200 ms window existed at one point and produced exactly the stepping/lag this test
 *    prevents from coming back);
 *  - the preview uses the same per-frame bucket and is separately throttled by the stage, so its
 *    "hold the last mask" behaviour can never be mistaken for a stale-frame association;
 *  - the mapping is total, monotonic, deterministic and keeps negative positions negative.
 */
class MaskAnalysisCadenceTest {

  private val fps = 30

  /** Presentation time of frame [frame] of a 30 fps timeline, in microseconds. */
  private fun frameUs(frame: Int, rate: Int = fps): Long = frame * 1_000_000L / rate

  @Test
  fun theExportAnalysesOneMaskPerFrame() {
    assertEquals("frame 1 of 30fps is at 33ms", 33_333L, frameUs(1))
    // The bucket must be FINER than a frame, otherwise two frames share one mask.
    assertTrue(
      "the export bucket (${MaskAnalysisCadence.EXPORT_WINDOW_US}us) must be shorter than a frame",
      MaskAnalysisCadence.EXPORT_WINDOW_US < frameUs(1)
    )
    assertEquals(8_000L, MaskAnalysisCadence.EXPORT_WINDOW_US)
    assertEquals(MaskAnalysisCadence.FRAME_BUCKET_US, MaskAnalysisCadence.EXPORT_WINDOW_US)

    // Every frame of a 30 fps timeline gets its OWN bucket: no frame can be handed the mask that
    // belongs to another frame.
    var previous = MaskAnalysisCadence.exportBucketFor(frameUs(0))
    for (frame in 1 until 300) {
      val bucket = MaskAnalysisCadence.exportBucketFor(frameUs(frame))
      assertNotEquals("frames ${frame - 1} and $frame share a mask bucket", previous, bucket)
      assertTrue("the bucket must strictly advance with the frame", bucket > previous)
      previous = bucket
    }
  }

  @Test
  fun highFrameRatesStillGetOneMaskPerFrame() {
    // 60 fps -> 16.6 ms per frame and 120 fps -> 8.3 ms: both still get a distinct bucket.
    for (rate in intArrayOf(24, 25, 30, 50, 60, 120)) {
      var previous = MaskAnalysisCadence.exportBucketFor(frameUs(0, rate))
      for (frame in 1 until 120) {
        val bucket = MaskAnalysisCadence.exportBucketFor(frameUs(frame, rate))
        assertTrue("${rate}fps frame $frame shared a bucket with the previous frame", bucket > previous)
        previous = bucket
      }
    }
  }

  @Test
  fun previewUsesTheSameBucketFunctionAsTheExport() {
    assertEquals(0L, MaskAnalysisCadence.previewBucketFor(0L))
    assertEquals(0L, MaskAnalysisCadence.previewBucketFor(7_999L))
    assertEquals(1L, MaskAnalysisCadence.previewBucketFor(8_000L))
    assertEquals(4L, MaskAnalysisCadence.previewBucketFor(frameUs(1)))
    // Same window, so a frame always maps to one bucket regardless of which path asks: the two
    // paths differ in *freshness policy*, never in mask identity.
    for (frame in 0 until 60) {
      val us = frameUs(frame)
      assertEquals(MaskAnalysisCadence.exportBucketFor(us), MaskAnalysisCadence.previewBucketFor(us))
    }
  }

  @Test
  fun anExportPaysOneAnalysisPerFrame() {
    val tenMinutesUs = 10L * 60L * 1_000_000L
    assertEquals(18_000L, MaskAnalysisCadence.exportAnalysesFor(tenMinutesUs, fps))
    assertEquals(18_000L, MaskAnalysisCadence.frameAnalysesFor(tenMinutesUs, fps))
    // The last, partial frame is still exported.
    assertEquals(30L, MaskAnalysisCadence.exportAnalysesFor(1_000_000L, fps))
    assertEquals(30L, MaskAnalysisCadence.frameAnalysesFor(1_000_000L, fps))
    assertEquals(1L, MaskAnalysisCadence.exportAnalysesFor(1L, fps))
  }

  @Test
  fun theMappingIsMonotonicAndNeverCollapsesANegativePositionOntoZero() {
    var previous = Long.MIN_VALUE
    var us = -1_000_000L
    while (us <= 1_000_000L) {
      val bucket = MaskAnalysisCadence.exportBucketFor(us)
      assertTrue("bucket must not walk backwards at ${us}us", bucket >= previous)
      previous = bucket
      us += 33_333L
    }
    // Floor division: a negative key can never be mistaken for "current", because the temporal
    // filter only blends inside a gap of 1..4 buckets.
    assertEquals(-1L, MaskAnalysisCadence.exportBucketFor(-1L))
    assertEquals(-26L, MaskAnalysisCadence.exportBucketFor(-200_001L))
    assertEquals(0L, MaskAnalysisCadence.exportBucketFor(0L))
  }

  @Test
  fun anEmptyTimelineOrABogusWindowIsStillTotal() {
    assertEquals(0L, MaskAnalysisCadence.exportAnalysesFor(0L, fps))
    assertEquals(0L, MaskAnalysisCadence.exportAnalysesFor(-5_000L, fps))
    assertEquals(0L, MaskAnalysisCadence.exportAnalysesFor(10_000_000L, 0))
    assertEquals(0L, MaskAnalysisCadence.frameAnalysesFor(10_000_000L, 0))
    // A window of 0 must fall back to the per-frame bucket instead of dividing by zero.
    assertEquals(MaskAnalysisCadence.previewBucketFor(90_000L), MaskAnalysisCadence.bucketFor(90_000L, 0L))
    assertEquals(MaskAnalysisCadence.previewBucketFor(90_000L), MaskAnalysisCadence.bucketFor(90_000L, -1L))
    // The bucket of a given time is stable: a re-render of the same frame asks for the same mask.
    assertEquals(
      MaskAnalysisCadence.exportBucketFor(12_345_678L),
      MaskAnalysisCadence.exportBucketFor(12_345_678L)
    )
  }

  @Test
  fun thePreviewCadenceFollowsTheFrameRateAndTheDevice() {
    // 30 fps -> one analysis per two frames; that is 30 analyses per second at worst and 15 at best.
    assertEquals(66_666L, MaskAnalysisCadence.adaptiveIntervalUs(frameIntervalUs = 33_333L, inferenceUs = 0L))
    // 60 fps -> two frames is 33 ms, exactly the floor.
    assertEquals(33_334L, MaskAnalysisCadence.adaptiveIntervalUs(16_667L, 0L))
    // 240 fps must not be "two frames" (8 ms): the floor keeps the queue sane.
    assertEquals(
      MaskAnalysisCadence.PREVIEW_MIN_INTERVAL_US,
      MaskAnalysisCadence.adaptiveIntervalUs(4_167L, 0L)
    )
    // A device whose inference takes 120 ms gets 2.5x that time: queueing faster would just stutter.
    assertEquals(300_000L - 50_000L, MaskAnalysisCadence.adaptiveIntervalUs(33_333L, 120_000L))
    // ... but never slower than 4 analyses per second.
    assertEquals(
      MaskAnalysisCadence.PREVIEW_MAX_INTERVAL_US,
      MaskAnalysisCadence.adaptiveIntervalUs(33_333L, 400_000L)
    )
    // Unknown inputs start at the floor instead of stalling the preview.
    assertEquals(
      MaskAnalysisCadence.PREVIEW_MIN_INTERVAL_US,
      MaskAnalysisCadence.adaptiveIntervalUs(0L, 0L)
    )
    // Monotonic in the device cost: a slower device is never asked to segment MORE often.
    var previous = 0L
    for (inference in longArrayOf(0L, 5_000L, 10_000L, 20_000L, 40_000L, 80_000L, 160_000L)) {
      val interval = MaskAnalysisCadence.adaptiveIntervalUs(33_333L, inference)
      assertTrue("cadence went backwards at inference=$inference", interval >= previous)
      previous = interval
    }
    // Always inside the documented bounds, for any input.
    for (frame in longArrayOf(0L, 4_167L, 8_333L, 16_667L, 33_333L, 1_000_000L)) {
      for (inference in longArrayOf(0L, 1_000L, 100_000L, 10_000_000L)) {
        val interval = MaskAnalysisCadence.adaptiveIntervalUs(frame, inference)
        assertTrue(
          "cadence $interval outside [${MaskAnalysisCadence.PREVIEW_MIN_INTERVAL_US}, " +
            "${MaskAnalysisCadence.PREVIEW_MAX_INTERVAL_US}] for ($frame, $inference)",
          interval in MaskAnalysisCadence.PREVIEW_MIN_INTERVAL_US..MaskAnalysisCadence.PREVIEW_MAX_INTERVAL_US
        )
      }
    }
  }

  @Test
  fun theHoldWindowCoversTheInFlightAnalysisWithoutShowingTheWrongFrame() {
    // One interval may be in flight while the previous mask is still on screen.
    for (interval in longArrayOf(33_000L, 66_000L, 100_000L, 160_000L, 250_000L)) {
      val hold = MaskAnalysisCadence.holdUs(interval)
      assertTrue("hold $hold is shorter than its cadence $interval", hold >= interval)
      assertTrue("hold $hold exceeds the 400 ms ceiling", hold <= 400_000L)
      assertTrue(
        "hold $hold cannot cover the current analysis plus one in flight ($interval)",
        hold >= 2 * interval || hold == 400_000L
      )
    }
    assertEquals(180_000L, MaskAnalysisCadence.holdUs(33_000L))
    assertEquals(400_000L, MaskAnalysisCadence.holdUs(250_000L))
    // An unknown cadence falls back to the documented ceiling instead of 0 (which would blink).
    assertEquals(400_000L, MaskAnalysisCadence.holdUs(0L))
    assertEquals(400_000L, MaskAnalysisCadence.holdUs(-1L))
  }

  @Test
  fun aForwardFrameStepIsPlaybackButAPauseOrASeekIsNot() {
    // Two consecutive frames of a 30 fps timeline: a forward step of ~33 ms -> playback.
    assertTrue(MaskAnalysisCadence.isPlaybackStep(frameUs(0), frameUs(1)))
    assertTrue(MaskAnalysisCadence.isPlaybackStep(frameUs(100), frameUs(101)))
    // The very first observed frame has no predecessor: no continuation can exist yet.
    assertFalse(MaskAnalysisCadence.isPlaybackStep(Long.MIN_VALUE, frameUs(0)))
    // A paused preview re-renders the SAME key: not a step, so the hold must lapse.
    assertFalse(MaskAnalysisCadence.isPlaybackStep(frameUs(10), frameUs(10)))
    // A seek — a jump beyond one frame interval, or backwards — is not a step.
    assertFalse(
      "a jump beyond the step window is a seek, not playback",
      MaskAnalysisCadence.isPlaybackStep(frameUs(0), frameUs(0) + MaskAnalysisCadence.PLAYBACK_STEP_MAX_US + 1)
    )
    assertFalse("rewinding is not playback", MaskAnalysisCadence.isPlaybackStep(frameUs(10), frameUs(9)))
    // The step window boundaries: 1 us .. 100 ms is a step (10..250 fps playback), nothing outside.
    assertTrue(MaskAnalysisCadence.isPlaybackStep(0L, 1L))
    assertTrue(MaskAnalysisCadence.isPlaybackStep(0L, MaskAnalysisCadence.PLAYBACK_STEP_MAX_US))
    assertFalse(MaskAnalysisCadence.isPlaybackStep(0L, MaskAnalysisCadence.PLAYBACK_STEP_MAX_US + 1))
    // Real frame intervals of common playback rates always count as steps.
    for (rate in intArrayOf(10, 24, 25, 30, 50, 60, 120, 250)) {
      assertTrue(
        "a ${rate}fps frame step must count as playback",
        MaskAnalysisCadence.isPlaybackStep(frameUs(0, rate), frameUs(1, rate))
      )
    }
  }

  @Test
  fun thePlaybackHoldLapsesWhenFramesStopStepping() {
    val now = 1_000_000_000L
    // Mid-playback: the last step was 16 ms ago -> the last mask stays composited.
    assertTrue(MaskAnalysisCadence.inPlaybackContinuation(now - 16_000_000L, now))
    // Even one dropped frame (200 ms) is still the same running playback.
    assertTrue(MaskAnalysisCadence.inPlaybackContinuation(now - 200_000_000L, now))
    // Paused: no step for as long as the continuation window -> wait for the position's own mask.
    assertFalse(
      "a paused preview must not hold a stale mask",
      MaskAnalysisCadence.inPlaybackContinuation(now - MaskAnalysisCadence.PLAYBACK_CONTINUATION_WINDOW_NS, now)
    )
    assertFalse(
      MaskAnalysisCadence.inPlaybackContinuation(now - 10L * MaskAnalysisCadence.PLAYBACK_CONTINUATION_WINDOW_NS, now)
    )
    // A slot that never stepped (0) and a timestamp from the future hold nothing.
    assertFalse(MaskAnalysisCadence.inPlaybackContinuation(0L, now))
    assertFalse(MaskAnalysisCadence.inPlaybackContinuation(now + 1L, now))
  }
}
