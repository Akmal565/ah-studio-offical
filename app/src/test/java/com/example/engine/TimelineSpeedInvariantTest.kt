package com.example.engine

import com.example.domain.model.AudioClip
import com.example.domain.model.ClipKeyframe
import com.example.domain.model.Timeline
import com.example.domain.model.VideoClip
import com.example.engine.timeline.ClipTrimMath
import com.example.engine.timeline.TimelineClipQueries
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * TL-08 / TL-07 / TL-11 regression tests.
 *
 * - TL-08: a speed change must hold the speed/duration/source invariant
 *   `sourceSpanMs == durationMs * speed` (see [ClipTrimMath] and `timelineToSourceMs`), including
 *   when the 200 ms minimum-duration floor kicks in, and keyframe times must follow the speed
 *   rescale so animations stay on the same media moment.
 * - TL-07: a reversed AUDIO clip must map the playhead through its source window backwards
 *   (sourceEnd -> sourceStart) in the AudioSyncInfo the preview/composition graph consumes -
 *   the same direction the export mixer uses.
 * - TL-11: one [TimelineEngine.trimClip] call = exactly one undo step.
 */
class TimelineSpeedInvariantTest {

  private lateinit var engine: TimelineEngine

  @Before
  fun setUp() {
    engine = TimelineEngine()
  }

  @Test
  fun setClipSpeed_keepsSourceWindowInvariant() {
    engine.loadTimeline(
      Timeline(
        videoClips = listOf(
          VideoClip(
            id = "v1", name = "V1", uri = "uri1",
            timelineStartMs = 0L, durationMs = 3000L, sourceStartMs = 0L, sourceEndMs = 3000L
          )
        )
      )
    )

    assertTrue(engine.setClipSpeed(clipId = "v1", speed = 2f))
    val clip = engine.timeline.value.videoClips.single()
    assertEquals(2f, clip.speed, 0.0001f)
    assertEquals(1500L, clip.durationMs)
    // Invariant: the whole source window still maps exactly onto the (shorter) clip.
    assertEquals((clip.sourceEndMs - clip.sourceStartMs).toLong(), (clip.durationMs * clip.speed).toLong())
  }

  @Test
  fun setClipSpeed_floorRecomputesSpeedInsteadOfBreakingInvariant() {
    // 300ms window: at 2x the clip would be 150ms - below the 200ms floor. The floor must be
    // reached by RECOMPUTING the speed (300/200 = 1.5x), not by letting the clip outrun its
    // source window (the old code kept speed 2x with a 200ms clip -> split/trim math diverged).
    engine.loadTimeline(
      Timeline(
        videoClips = listOf(
          VideoClip(
            id = "v1", name = "V1", uri = "uri1",
            timelineStartMs = 0L, durationMs = 300L, sourceStartMs = 0L, sourceEndMs = 300L
          )
        )
      )
    )

    assertTrue(engine.setClipSpeed(clipId = "v1", speed = 2f))
    val clip = engine.timeline.value.videoClips.single()
    assertEquals(ClipTrimMath.MIN_TRIM_DURATION_MS, clip.durationMs)
    assertEquals(1.5f, clip.speed, 0.0001f)
    assertEquals((clip.sourceEndMs - clip.sourceStartMs).toLong(), (clip.durationMs * clip.speed).toLong())
  }

  @Test
  fun setClipSpeed_rescalesKeyframeTimes() {
    engine.loadTimeline(
      Timeline(
        videoClips = listOf(
          VideoClip(
            id = "v1", name = "V1", uri = "uri1",
            timelineStartMs = 0L, durationMs = 3000L, sourceStartMs = 0L, sourceEndMs = 3000L,
            keyframes = listOf(ClipKeyframe(timeMs = 1000L))
          )
        )
      )
    )

    assertTrue(engine.setClipSpeed(clipId = "v1", speed = 2f))
    val clip = engine.timeline.value.videoClips.single()
    // 1000ms into the old 3000ms clip is media moment 1000ms; the 1500ms clip reaches it at 500ms.
    assertEquals(500L, clip.keyframes.single().timeMs)
    assertTrue("rescaled keyframes stay inside the new duration", clip.keyframes.single().timeMs <= clip.durationMs)
  }

  @Test
  fun reversedAudioClip_mapsPlayheadBackwardsThroughSourceWindow() {
    // source window 1000..4000 played reversed over a 3000ms timeline span: the clip starts at
    // the source OUT point (4000) and walks backwards to the source IN point (1000).
    val clip = AudioClip(
      id = "a1", title = "reversed", uri = "uri_a",
      timelineStartMs = 0L, durationMs = 3000L,
      sourceStartMs = 1000L, sourceEndMs = 4000L,
      isReversed = true
    )
    val timeline = Timeline(audioClips = listOf(clip))

    val atStart = TimelineClipQueries.getActiveAudioSyncInfoAt(timeline, 0L).single()
    assertEquals(4000L, atStart.sourcePosMs)
    // Clip visibility is END-EXCLUSIVE (isActiveAt uses posMs < startMs+durationMs), so the last
    // active timeline ms is 2999; the source IN point (1000) is reached asymptotically there.
    val atEnd = TimelineClipQueries.getActiveAudioSyncInfoAt(timeline, 2999L).single()
    assertEquals(1001L, atEnd.sourcePosMs)

    // Same mapping with speed: a 2x reversed clip consumes source at 2ms per timeline ms.
    val fast = clip.copy(durationMs = 1500L, speed = 2f)
    val fastTimeline = Timeline(audioClips = listOf(fast))
    val halfway = TimelineClipQueries.getActiveAudioSyncInfoAt(fastTimeline, 750L).single()
    assertEquals(2500L, halfway.sourcePosMs)
  }

  @Test
  fun forwardAudioClip_keepsForwardMapping() {
    val clip = AudioClip(
      id = "a1", title = "forward", uri = "uri_a",
      timelineStartMs = 0L, durationMs = 3000L,
      sourceStartMs = 1000L, sourceEndMs = 4000L,
      isReversed = false
    )
    val timeline = Timeline(audioClips = listOf(clip))
    assertEquals(1000L, TimelineClipQueries.getActiveAudioSyncInfoAt(timeline, 0L).single().sourcePosMs)
    // End-exclusive visibility: last active ms is 2999 -> source 3999 (walks toward 4000).
    assertEquals(3999L, TimelineClipQueries.getActiveAudioSyncInfoAt(timeline, 2999L).single().sourcePosMs)
  }

  @Test
  fun trimClip_recordsExactlyOneUndoStep() {
    val loaded = Timeline(
      audioClips = listOf(
        AudioClip(
          id = "a1", title = "A1", uri = "uri_a",
          timelineStartMs = 3000L, durationMs = 3000L,
          sourceStartMs = 0L, sourceEndMs = 3000L
        )
      )
    )
    engine.loadTimeline(loaded)

    engine.trimClip("a1", newStartMs = 3200L, newDurationMs = 2000L)

    val trimmed = engine.timeline.value.audioClips.single()
    assertEquals(3200L, trimmed.timelineStartMs)
    assertEquals(2000L, trimmed.durationMs)

    // One trim = one undo step (plus the loadTimeline snapshot below it), and a single Undo
    // restores the exact pre-trim timeline - not an intermediate half-trimmed state.
    assertEquals(2, engine.actionHistory.value.size)
    assertTrue(engine.undo())
    assertEquals(loaded, engine.timeline.value)
  }
}
