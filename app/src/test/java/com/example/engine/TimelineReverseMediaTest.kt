package com.example.engine

import com.example.domain.model.FilterSettings
import com.example.domain.model.FilterType
import com.example.domain.model.MaskSettings
import com.example.domain.model.MaskShape
import com.example.domain.model.Timeline
import com.example.domain.model.TrackType
import com.example.domain.model.VideoClip
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Timeline side of the Reverse tool: applying a reversed file must swap ONLY the media reference,
 * must keep every other clip property and every other clip, must be exactly one Undo step, and must
 * be fully undoable / redoable.
 *
 * The engine that produces the file is exercised on a device; these tests pin the contract that
 * decides whether the reversed picture reaches the preview AND the export (they both read
 * `VideoClip.uri`).
 */
class TimelineReverseMediaTest {

  private val reversedUri = "file:///data/user/0/app/files/project_media/reversed_123.mp4"
  private val originalUri = "file:///data/user/0/app/files/project_media/clip_original.mp4"

  private fun clip(
    id: String = "v1",
    timelineStartMs: Long = 2_000L,
    durationMs: Long = 4_000L
  ) = VideoClip(
    id = id,
    uri = originalUri,
    name = "Beach",
    isVideo = true,
    timelineStartMs = timelineStartMs,
    durationMs = durationMs,
    sourceStartMs = 1_000L,
    sourceEndMs = 5_000L,
    sourceTotalDurationMs = 20_000L,
    speed = 0.5f,
    rotationDegrees = 90,
    flipHorizontal = true,
    cropScale = 1.4f,
    opacity = 0.8f,
    blendMode = "Screen",
    width = 1920,
    height = 1080,
    naturalRotation = 0,
    frameRate = 30f,
    hasAudio = true,
    isMuted = false,
    filter = FilterSettings(type = FilterType.BLACK_AND_WHITE, intensity = 0.7f),
    mask = MaskSettings(enabled = true, shape = MaskShape.CIRCLE, width = 0.4f, height = 0.4f),
    keyframes = emptyList(),
    isReversed = true
  )

  private fun engineWith(vararg clips: VideoClip): TimelineEngine {
    val engine = TimelineEngine()
    engine.loadTimeline(Timeline(videoClips = clips.toList()))
    return engine
  }

  @Test
  fun reversedMediaSwapsTheSourceAndOnlyTheSource() {
    val engine = engineWith(clip())
    val before = engine.timeline.value.videoClips.first()

    val applied = engine.applyReversedMedia(
      clipId = "v1",
      reversedUri = reversedUri,
      reversedDurationMs = 4_000L,
      hasAudio = true,
      width = 1920,
      height = 1080,
      frameRate = 30f,
      naturalRotation = 0
    )
    assertTrue(applied)

    val after = engine.timeline.value.videoClips.first { it.id == "v1" }
    // Media swapped...
    assertEquals(reversedUri, after.uri)
    assertEquals(originalUri, after.reverseSourceUri)
    assertEquals(0L, after.sourceStartMs)
    assertEquals(4_000L, after.sourceEndMs)
    assertEquals(4_000L, after.sourceTotalDurationMs)
    // ...the baked file is already reversed, so the playback flag must be cleared (no double flip).
    assertFalse(after.isReversed)
    assertTrue(after.name.endsWith(TimelineEngine.REVERSED_NAME_SUFFIX))

    // Everything a reverse must NOT touch.
    assertEquals(before.timelineStartMs, after.timelineStartMs)
    assertEquals(before.durationMs, after.durationMs)
    assertEquals(before.speed, after.speed, 0f)
    assertEquals(before.trackIndex, after.trackIndex)
    assertEquals(before.rotationDegrees, after.rotationDegrees)
    assertEquals(before.flipHorizontal, after.flipHorizontal)
    assertEquals(before.cropScale, after.cropScale, 0f)
    assertEquals(before.opacity, after.opacity, 0f)
    assertEquals(before.blendMode, after.blendMode)
    assertEquals(before.filter, after.filter)
    assertEquals(before.mask, after.mask)
    assertEquals(before.keyframes, after.keyframes)
  }

  @Test
  fun reverseTouchesExactlyOneClip() {
    val a = clip(id = "v1")
    val b = clip(id = "v2", timelineStartMs = 8_000L)
    val engine = engineWith(a, b)
    engine.applyReversedMedia("v1", reversedUri, 4_000L, true)
    val clips = engine.timeline.value.videoClips
    assertEquals(reversedUri, clips.first { it.id == "v1" }.uri)
    assertEquals(originalUri, clips.first { it.id == "v2" }.uri)
    assertNull(clips.first { it.id == "v2" }.reverseSourceUri)
  }

  @Test
  fun reversedMediaIsUndoableAndRedoable() {
    val engine = engineWith(clip())
    engine.applyReversedMedia("v1", reversedUri, 4_000L, true)

    assertTrue(engine.canUndo.value)
    assertTrue(engine.undo())
    val undone = engine.timeline.value.videoClips.first()
    assertEquals(originalUri, undone.uri)
    assertEquals(4_000L, undone.durationMs)
    // The playback flag comes back with the restored snapshot (state fidelity, not a special case).
    assertTrue(undone.isReversed)
    assertNull(undone.reverseSourceUri)

    assertTrue(engine.canRedo.value)
    assertTrue(engine.redo())
    val redone = engine.timeline.value.videoClips.first()
    assertEquals(reversedUri, redone.uri)
    // The reversed file's own window starts at 0 (the trim in-point lives in the old source only).
    assertEquals(0L, redone.sourceStartMs)
  }

  @Test
  fun repeatedApplyOfTheSameFileAddsNoHistoryStep() {
    val engine = engineWith(clip())
    assertTrue(engine.applyReversedMedia("v1", reversedUri, 4_000L, true))
    // A second identical apply is a no-op: no duplicate history, no state churn.
    assertFalse(engine.applyReversedMedia("v1", reversedUri, 4_000L, true))
    assertTrue(engine.undo())
    assertEquals(originalUri, engine.timeline.value.videoClips.first().uri)
  }

  @Test
  fun lockedTrackRejectsTheReversedMedia() {
    val engine = engineWith(clip())
    engine.setTrackLocked(TrackType.MAIN_VIDEO, true)
    assertFalse(engine.applyReversedMedia("v1", reversedUri, 4_000L, true))
    assertEquals(originalUri, engine.timeline.value.videoClips.first().uri)
  }

  @Test
  fun unknownClipAndBlankUriAreRejected() {
    val engine = engineWith(clip())
    assertFalse(engine.applyReversedMedia("missing", reversedUri, 4_000L, true))
    assertFalse(engine.applyReversedMedia("v1", "", 4_000L, true))
    assertFalse(engine.applyReversedMedia("v1", reversedUri, 0L, true))
    assertEquals(originalUri, engine.timeline.value.videoClips.first().uri)
  }

  @Test
  fun restoreBringsBackThePreReverseMediaAsOneUndoStep() {
    val engine = engineWith(clip())
    engine.applyReversedMedia("v1", reversedUri, 4_000L, true)

    assertTrue(engine.restoreOriginalClipMedia("v1", durationMs = 20_000L, hasAudio = true))
    val restored = engine.timeline.value.videoClips.first()
    assertEquals(originalUri, restored.uri)
    // TL-04: Restore Original brings back the EXACT pre-reverse TRIMMED window (1000..5000,
    // persisted by applyReversedMedia) - NOT the whole 20 s file. The old behaviour wrote the
    // whole-file duration into the window, so a 10 s trimmed clip came back as a 30 s window
    // played at 1/3 speed on a 10 s slot. The 20 s probe result only fills sourceTotalDurationMs.
    assertEquals(1_000L, restored.sourceStartMs)
    assertEquals(5_000L, restored.sourceEndMs)
    assertEquals(20_000L, restored.sourceTotalDurationMs)
    assertNull(restored.reverseSourceUri)
    assertFalse(restored.name.endsWith(TimelineEngine.REVERSED_NAME_SUFFIX))

    // Undo puts the reversed file back (the artifact is kept on disk for exactly this reason).
    assertTrue(engine.undo())
    assertEquals(reversedUri, engine.timeline.value.videoClips.first().uri)
    assertNotNull(engine.timeline.value.videoClips.first().reverseSourceUri)
  }

  @Test
  fun overlayClipsCanBeReversedToo() {
    val engine = TimelineEngine()
    val overlay = clip(id = "o1").copy(uri = "file:///tmp/overlay.mp4", trackIndex = 1)
    engine.loadTimeline(Timeline(overlayClips = listOf(overlay)))
    assertTrue(engine.applyReversedMedia("o1", reversedUri, 4_000L, false))
    val after = engine.timeline.value.overlayClips.first()
    assertEquals(reversedUri, after.uri)
    assertFalse(after.hasAudio)
    assertEquals(1, after.trackIndex)
  }

  @Test
  fun legacyFlagToggleNoLongerPushesEmptyHistory() {
    val engine = engineWith(clip())
    engine.clearHistory()
    // Nothing selected: the toggle must not create an undo step.
    assertFalse(engine.toggleReverseSelectedClip("does-not-exist"))
    assertFalse(engine.canUndo.value)

    engine.selectElement(SelectedTrackElement.Video("v1"))
    assertTrue(engine.toggleReverseSelectedClip())
    assertFalse(engine.timeline.value.videoClips.first().isReversed)
    assertTrue(engine.canUndo.value)
  }
}
