package com.example.engine.composition.gpu

import com.example.domain.model.VideoClip
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Cleanup face-geometry time contract.
 *
 * RetouchStage.applyCleanup keys its FILL bucket by TIMELINE position (stable across replays)
 * but must query face geometry at the SOURCE time - `faceSourceTimeUs` (speed / trim /
 * reverse / freeze aware), the same helper FaceWarpStage / FaceBeautyStage / ArOverlayStage /
 * BodyWarpStage use. The historical bug passed `timelinePosMs` to RetouchDetection as if it
 * were source MICROseconds, binding auto face-spot / bind-to-face cleanup masks to frame ~0
 * on trimmed or speed-adjusted clips. These locks pin the semantics of the time base the
 * cleanup path now shares with every other face stage.
 */
class RetouchCleanupTimeContractTest {

  @Test
  fun untrimmedOneXTimelineMsEqualsSourceUs() {
    val clip = VideoClip(id = "c", name = "a", durationMs = 3000L)
    assertEquals(1500L * 1000L, faceSourceTimeUs(clip, 1500L))
  }

  @Test
  fun trimmedClipStartsAtTheTrimInPointNotAtZero() {
    // 3 s source trimmed to start at 10 s into the media: timeline 1.5 s is source 11.5 s.
    val clip = VideoClip(
      id = "c", name = "a", durationMs = 3000L,
      sourceStartMs = 10_000L, sourceEndMs = 13_000L,
    )
    assertEquals(11_500L * 1000L, faceSourceTimeUs(clip, 1500L))
    // The historical bug queried detection at 1500 US (= 1.5 ms) here - frame ~0.
    assertTrue(faceSourceTimeUs(clip, 1500L) != 1500L)
  }

  @Test
  fun speedTwoXAdvancesTheSourceTwiceAsFast() {
    val clip = VideoClip(id = "c", name = "a", durationMs = 3000L, speed = 2f)
    assertEquals(3000L * 1000L, faceSourceTimeUs(clip, 1500L))
  }

  @Test
  fun reversedClipWalksTheSourceBackward() {
    val clip = VideoClip(
      id = "c", name = "a", durationMs = 3000L,
      sourceStartMs = 0L, sourceEndMs = 3000L, isReversed = true,
    )
    assertEquals(1500L * 1000L, faceSourceTimeUs(clip, 1500L))
    assertEquals(3000L * 1000L, faceSourceTimeUs(clip, 0L))
    assertEquals(0L * 1000L, faceSourceTimeUs(clip, 3000L))
  }

  @Test
  fun freezeFramePinsTheSourceTime() {
    val clip = VideoClip(id = "c", name = "a", durationMs = 3000L, freezeFrameAtMs = 2_500L)
    assertEquals(2500L * 1000L, faceSourceTimeUs(clip, 0L))
    assertEquals(2500L * 1000L, faceSourceTimeUs(clip, 2999L))
  }
}
