package com.example

import com.example.domain.model.TextClip
import com.example.domain.model.Timeline
import com.example.domain.model.VideoClip
import com.example.engine.TimelineEngine
import com.example.engine.timeline.TimelineEvaluator
import com.example.ui.components.timeline.LaneKind
import com.example.ui.components.timeline.TrackLaneManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Text Track Creation & Track Placement guarantees (user requirement):
 * 1. every NEW text add creates a NEW text track;
 * 2. the new track is inserted AFTER (below) all existing text tracks;
 * 3. existing text clips keep their position, duration, animation and styling untouched;
 * 4. the new text clip starts at the user's selected playhead time (vertically separate lane);
 * 6. an existing track is never reused and a new text never merges with another text clip —
 *    two texts may share the same horizontal time but must live on vertically separate tracks.
 */
class TextTrackPlacementTest {

  private fun engine(tl: Timeline) = TimelineEngine().also { it.loadTimeline(tl) }

  private fun video() = VideoClip(id = "v1", name = "Video", durationMs = 10_000L)

  @Test
  fun everyNewTextGetsItsOwnFreshTrackBelowExistingTextTracks() {
    val e = engine(Timeline(videoClips = listOf(video())))

    e.addTextClip(text = "Text 1")
    e.addTextClip(text = "Text 2")
    e.addTextClip(text = "Text 3")

    val tracks = e.timeline.value.textClips.map { it.trackIndex }
    assertEquals(listOf(1, 2, 3), tracks)
    // Strictly increasing => the newest text lane always renders BELOW every older text lane.
    assertEquals(tracks, tracks.sorted())
    assertEquals(3, tracks.distinct().size)
  }

  @Test
  fun twoTextsAtTheSamePlayheadTimeStayOnSeparateTracksAndBothRender() {
    val e = engine(Timeline(videoClips = listOf(video())))
    e.setPosition(5_000L)

    e.addTextClip(text = "SALE")
    e.addTextClip(text = "50% OFF")

    val clips = e.timeline.value.textClips
    assertEquals(2, clips.size)
    // Same horizontal position...
    assertEquals(5_000L, clips[0].timelineStartMs)
    assertEquals(5_000L, clips[1].timelineStartMs)
    // ...but vertically separate tracks, never merged.
    assertNotEquals(clips[0].trackIndex, clips[1].trackIndex)

    // Both texts are active in the composed frame at that instant (preview AND export render both).
    val frame = TimelineEvaluator().evaluate(e.timeline.value, 5_000L)
    assertEquals(2, frame.activeTexts.size)
    assertEquals(setOf("SALE", "50% OFF"), frame.activeTexts.map { it.clip.text }.toSet())
  }

  @Test
  fun addingNewTextLeavesExistingTextClipsUntouched() {
    val existing = TextClip(
      id = "t-old",
      text = "Old Title",
      timelineStartMs = 1_000L,
      durationMs = 4_000L,
      trackIndex = 1,
      fontSizeSp = 42f,
      textColor = 0xFF00FF00,
      animationType = "Pop",
      hasGlow = true,
      glowColor = 0xFF112233
    )
    val e = engine(Timeline(videoClips = listOf(video()), textClips = listOf(existing)))

    e.setPosition(6_000L)
    e.addTextClip(text = "New Title")

    val after = e.timeline.value.textClips
    assertEquals(2, after.size)
    // The pre-existing clip must be byte-for-byte identical (position, duration, animation, styling).
    assertEquals(existing, after.first { it.id == "t-old" })
    val added = after.first { it.id != "t-old" }
    assertEquals("New Title", added.text)
    assertEquals(6_000L, added.timelineStartMs)
  }

  @Test
  fun newTextStartsExactlyAtTheAuthoritativePlayhead() {
    val e = engine(Timeline(videoClips = listOf(video())))
    e.setPosition(7_500L)
    e.addTextClip(text = "Playhead Text")
    assertEquals(7_500L, e.timeline.value.textClips.single().timelineStartMs)

    // An explicitly provided start (templates) must be honored as-is.
    e.addTextClip(text = "Template Text", timelineStartMs = 2_000L)
    assertEquals(2_000L, e.timeline.value.textClips.last().timelineStartMs)
  }

  @Test
  fun addTextClipObjectNeverReusesAnExistingTrackEvenWhenCallerSetsOne() {
    val e = engine(
      Timeline(
        videoClips = listOf(video()),
        textClips = listOf(TextClip(id = "t1", text = "A", trackIndex = 1))
      )
    )

    // Caller (template/AI) pre-sets a colliding trackIndex — the engine must re-allocate a fresh lane.
    e.addTextClipObject(TextClip(id = "t2", text = "B", trackIndex = 1))

    val tracks = e.timeline.value.textClips.associate { it.id to it.trackIndex }
    assertEquals(1, tracks["t1"])
    assertEquals(2, tracks["t2"])
  }

  @Test
  fun captionBatchSharesOneFreshTrackBelowExistingTextTracks() {
    val e = engine(
      Timeline(
        videoClips = listOf(video()),
        textClips = listOf(TextClip(id = "t1", text = "Title", trackIndex = 1))
      )
    )

    val batch = (1..5).map { i ->
      TextClip(id = "cap$i", text = "Caption $i", timelineStartMs = (i - 1) * 1_500L, durationMs = 1_500L)
    }
    e.addTextClipBatchAsSingleTrack(batch)

    val clips = e.timeline.value.textClips
    assertEquals(6, clips.size)
    // Whole caption run lives on ONE brand-new lane below every existing text lane.
    val capTracks = clips.filter { it.id.startsWith("cap") }.map { it.trackIndex }.distinct()
    assertEquals(listOf(2), capTracks)
    // Ids, texts and timings pass through untouched.
    assertEquals((1..5).map { "cap$it" }, clips.drop(1).map { it.id })
    assertEquals("Caption 3", clips.first { it.id == "cap3" }.text)
    assertEquals(3_000L, clips.first { it.id == "cap3" }.timelineStartMs)
    // The manual title keeps its own lane.
    assertEquals(1, clips.first { it.id == "t1" }.trackIndex)
  }

  @Test
  fun everyDistinctTextTrackRendersAsItsOwnRowWithoutMergingLegacyZeroIndexClips() {
    // Legacy projects saved caption runs with trackIndex 0. A later manual text lands on lane 1.
    // The timeline UI must show TWO rows (track_text_0, track_text_1) — never merge them.
    val timeline = Timeline(
      videoClips = listOf(video()),
      textClips = listOf(
        TextClip(id = "cap-legacy", text = "Legacy caption", timelineStartMs = 0L, durationMs = 2_000L, trackIndex = 0),
        TextClip(id = "t-new", text = "New Text", timelineStartMs = 3_000L, durationMs = 2_000L, trackIndex = 1)
      )
    )

    val lanes = TrackLaneManager.computeLanes(timeline).filter { it.kind == LaneKind.TEXT }
    assertEquals(2, lanes.size)
    assertEquals(listOf("track_text_0", "track_text_1"), lanes.map { it.trackId })
    assertEquals(setOf("cap-legacy"), lanes[0].clips.map { it.id }.toSet())
    assertEquals(setOf("t-new"), lanes[1].clips.map { it.id }.toSet())
  }

  @Test
  fun textLanesRenderInAscendingTrackOrderSoNewTracksAppearBelowOlderOnes() {
    val timeline = Timeline(
      videoClips = listOf(video()),
      textClips = listOf(
        TextClip(id = "t3", text = "Third", trackIndex = 3),
        TextClip(id = "t1", text = "First", trackIndex = 1),
        TextClip(id = "t2", text = "Second", trackIndex = 2)
      )
    )

    val textLaneIds = TrackLaneManager.computeLanes(timeline)
      .filter { it.kind == LaneKind.TEXT }
      .map { it.trackId }
    assertEquals(listOf("track_text_1", "track_text_2", "track_text_3"), textLaneIds)
    assertTrue(textLaneIds.last() == "track_text_3")
  }
}
