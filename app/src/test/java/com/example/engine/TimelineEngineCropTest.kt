package com.example.engine

import com.example.domain.model.CropSettings
import com.example.domain.model.Timeline
import com.example.domain.model.VideoClip
import com.example.engine.history.TimelineActionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TimelineEngineCropTest {

  @Test
  fun cropCommitIsOneUndoStepAndLeavesSourceAndTimelineTimingUntouched() {
    val clip = VideoClip(
      id = "main",
      name = "Main video",
      uri = "file:///main.mp4",
      timelineStartMs = 750L,
      durationMs = 2400L,
      sourceStartMs = 300L,
      sourceEndMs = 2700L
    )
    val engine = TimelineEngine().apply { loadTimeline(Timeline(videoClips = listOf(clip))) }
    val crop = CropSettings(left = 0.12f, right = 0.08f, presetId = "custom")
    val historyBefore = engine.actionHistory.value.size

    assertTrue(engine.setClipCrop(clip.id, crop))
    assertEquals(historyBefore + 1, engine.actionHistory.value.size)
    val committed = engine.timeline.value.videoClips.single()
    assertEquals(crop, committed.crop)
    assertEquals(clip.timelineStartMs, committed.timelineStartMs)
    assertEquals(clip.durationMs, committed.durationMs)
    assertEquals(clip.sourceStartMs, committed.sourceStartMs)
    assertEquals(clip.sourceEndMs, committed.sourceEndMs)
    assertEquals(TimelineActionType.CROP_EDIT, engine.actionHistory.value.last().type)

    assertTrue(engine.undo())
    assertNull(engine.timeline.value.videoClips.single().crop)
    assertEquals(clip.timelineStartMs, engine.timeline.value.videoClips.single().timelineStartMs)
    assertTrue(engine.redo())
    assertEquals(crop, engine.timeline.value.videoClips.single().crop)
  }

  @Test
  fun cropCanBeCommittedOnAnOverlayAndLockedClipsRejectEdits() {
    val overlay = VideoClip(
      id = "overlay",
      name = "PIP",
      uri = "file:///pip.mp4",
      trackIndex = 2,
      isLocked = false
    )
    val locked = VideoClip(
      id = "locked",
      name = "Locked",
      uri = "file:///locked.mp4",
      isLocked = true
    )
    val engine = TimelineEngine().apply {
      loadTimeline(Timeline(videoClips = listOf(locked), overlayClips = listOf(overlay)))
    }
    val crop = CropSettings(top = 0.15f, bottom = 0.1f)

    assertTrue(engine.setClipCrop(overlay.id, crop))
    assertEquals(crop, engine.timeline.value.overlayClips.single().crop)
    assertFalse(engine.setClipCrop(locked.id, crop))
    assertNull(engine.timeline.value.videoClips.single().crop)
  }

  @Test
  fun untouchedFreeCropClearsInsteadOfCreatingAHistoryEntry() {
    val clip = VideoClip(id = "photo", name = "Photo", isVideo = false)
    val engine = TimelineEngine().apply { loadTimeline(Timeline(videoClips = listOf(clip))) }
    val historyBefore = engine.actionHistory.value.size

    assertTrue(engine.setClipCrop(clip.id, CropSettings()))
    assertNull(engine.timeline.value.videoClips.single().crop)
    assertEquals(historyBefore, engine.actionHistory.value.size)
  }
}
