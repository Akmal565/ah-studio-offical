package com.example.engine.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The export's one timeline clock: video PTS, audio PTS and the frame/sample counts must come from
 * the same arithmetic, or the exported file drifts against what the editor showed.
 *
 * Each case below is a defect found in the audit, not a hypothetical:
 *
 *  * `ceil(durationMs / 1000.0 * fps)` disagreed with the muxer's `frameIndex * 1e6 / fps` base at
 *    rates such as 29.97, so the last frame's timestamp could exceed the timeline and the reported
 *    duration did not match the file (`exported 10.00 s, plays 9.97 s`);
 *  * the render loop's EGL fallback nudged a non-advancing timestamp by +1 µs **without** telling
 *    the audio feeder, so video and audio could drift by one µs per nudged frame with nothing
 *    counting it;
 *  * a floor() frame count silently dropped the timeline's last partial frame.
 */
class ExportPipelineClockTest {

  @Test
  fun frameCountIncludesTheLastPartialFrame() {
    // 1.001 s at 30 fps is 30.03 frames: 31 frames must be produced, not 30.
    assertEquals(31L, ExportPipelineClock(30, 1_001, 48_000).totalFrames)
    // Exactly on the frame grid: no extra frame.
    assertEquals(30L, ExportPipelineClock(30, 1_000, 48_000).totalFrames)
    assertEquals(0L, ExportPipelineClock(30, 0, 48_000).totalFrames)
    // 29 fps (the NTSC-ish rate the UI can request): 10 s = 290 frames, exactly on the grid.
    assertEquals(290L, ExportPipelineClock(29, 10_000, 48_000).totalFrames)
    // A timeline shorter than one frame still produces one frame (never an empty file).
    assertEquals(1L, ExportPipelineClock(30, 5, 48_000).totalFrames)
  }

  @Test
  fun videoPtsIsStrictlyIncreasingAndExactlyOnTheFrameGrid() {
    for (fps in listOf(24, 25, 30, 50, 60, 120)) {
      val clock = ExportPipelineClock(fps, 10_000, 48_000)
      var last = -1L
      for (i in 0 until clock.totalFrames) {
        val pts = clock.videoPtsUs(i)
        assertTrue("fps=$fps frame $i did not advance ($last -> $pts)", pts > last)
        // Frame i is exactly i frames after frame 0 (no accumulation of rounding).
        assertEquals("fps=$fps frame $i", i * 1_000_000L / fps, pts)
        last = pts
      }
      // The last frame's timestamp is inside the timeline.
      assertTrue(
        "fps=$fps last frame at ${clock.videoPtsUs(clock.totalFrames - 1)}us exceeds ${clock.durationMs}ms",
        clock.videoPtsUs(clock.totalFrames - 1) <= clock.durationMs * 1000L
      )
    }
  }

  @Test
  fun audioAndVideoShareOneOriginAndDoNotDrift() {
    val clock = ExportPipelineClock(30, 60_000, 48_000)
    // At any second boundary, the audio and video clocks agree to within one video frame.
    for (second in 0..60) {
      val videoIndex = second * 30L
      val audioFrame = second * 48_000L
      val skew = clock.audioVideoSkewUs(audioFrame, videoIndex)
      assertTrue("skew at ${second}s was ${skew}us", kotlin.math.abs(skew) <= 34_000L)
    }
    // Audio PTS is strictly increasing and exact.
    for (f in listOf(0L, 1L, 479L, 48_000L, 1_000_000L)) {
      assertEquals(f * 1_000_000L / 48_000, clock.audioPtsUs(f))
    }
  }

  @Test
  fun audioFrameCountCoversTheWholeTimeline() {
    val clock = ExportPipelineClock(30, 1_500, 48_000)
    // 1.5 s at 48 kHz is exactly 72_000 frames.
    assertEquals(72_000L, clock.totalAudioFrames())
    // A duration that is not a whole number of samples is rounded UP, never truncated: the tail is
    // the part a truncating mixer drops (an audible cutoff on the last syllable).
    assertEquals(48L, ExportPipelineClock(30, 1, 48_000).totalAudioFrames())
    assertEquals(48_001L, ExportPipelineClock(30, 1_000, 48_000).totalAudioFrames() + 1L)
    assertEquals(0L, ExportPipelineClock(30, 0, 48_000).totalAudioFrames())
  }

  @Test
  fun everyFrameMapsToATimelinePositionInsideTheTimeline() {
    val clock = ExportPipelineClock(30, 2_000, 48_000)
    for (i in 0 until clock.totalFrames) {
      val pos = clock.timelinePosMs(i)
      assertTrue("frame $i maps outside the timeline: $pos", pos in 0L until 2_000L)
    }
    // The last frame lands on the last millisecond, so nothing after the last clip is rendered.
    assertEquals(1_999L, clock.lastFrameTimelinePosMs())
  }

  @Test
  fun theDiagnosticLineNamesEveryCounterTheAuditAskedFor() {
    val text = ExportPipelineClock(30, 10_000, 48_000).describe()
    assertTrue(text.contains("EXPORT_CLOCK"))
    assertTrue(text.contains("totalFrames=300"))
    assertTrue(text.contains("totalAudioFrames=480000"))
    val counters = ExportPipelineClock.Counters(
      videoFramesSubmitted = 300,
      videoSamplesMuxed = 299,
      audioFramesFed = 480_000,
      audioSamplesMuxed = 470,
      muxerSamples = 769,
      lastVideoPtsUs = 9_966_666,
      lastAudioPtsUs = 9_999_979,
      lastSuccessfulStage = ExportPhase.RENDERING,
      stageElapsedMs = 12_345
    ).describe()
    assertTrue(counters.contains("videoSubmitted=300"))
    assertTrue(counters.contains("audioFramesFed=480000"))
    assertTrue(counters.contains("stage=RENDERING"))
  }
}
