package com.example

import com.example.domain.model.AudioClip
import com.example.domain.model.ShapeClip
import com.example.domain.model.Timeline
import com.example.domain.model.VideoClip
import com.example.engine.TimelineEngine
import com.example.engine.timeline.TimelineTrackRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Regression tests for the 16-agent full-codebase audit timeline fixes:
 *  - multi-select duplicate / paste no longer drops all but the last copy (rebuild-from-original),
 *  - paste of a copied OVERLAY clip returns to an overlay lane instead of the packed main track,
 *  - single-selection duplicate of a main clip ripples instead of overlapping the next clip,
 *  - shiftTracks moves shape clips with everything else,
 *  - left-trim of a middle main clip re-packs the lane (no overlap / no hole),
 *  - audio volume keyframe drags are undoable.
 */
class TimelineAuditFixRegressionTest {

  private lateinit var timelineEngine: TimelineEngine

  @Before
  fun setUp() {
    timelineEngine = TimelineEngine()
    timelineEngine.loadTimeline(
      Timeline(
        videoClips = listOf(
          VideoClip(id = "v1", name = "V1", uri = "file:///v1.mp4", durationMs = 3000L, timelineStartMs = 0L),
          VideoClip(id = "v2", name = "V2", uri = "file:///v2.mp4", durationMs = 4000L, timelineStartMs = 3000L),
          VideoClip(id = "v3", name = "V3", uri = "file:///v3.mp4", durationMs = 5000L, timelineStartMs = 7000L)
        ),
        overlayClips = listOf(
          VideoClip(id = "o1", name = "O1", uri = "file:///o1.mp4", durationMs = 2000L, timelineStartMs = 1000L, trackIndex = 1)
        )
      )
    )
    timelineEngine.clearHistory()
  }

  @Test
  fun multiSelectDuplicateOfMainClipsKeepsEveryCopy() {
    val before = timelineEngine.timeline.value.videoClips.size
    timelineEngine.selectClip("v1")
    timelineEngine.toggleSelectClip("v2")

    assertTrue(timelineEngine.duplicateClips(setOf("v1", "v2")))

    val clips = timelineEngine.timeline.value.videoClips.sortedBy { it.timelineStartMs }
    // 3 originals + 2 duplicates - the old code dropped all but the LAST copy.
    assertEquals(before + 2, clips.size)
    // The duplicates ride at their host's end (ripple-insert) and the track stays packed.
    val ids = clips.map { it.id }.toSet()
    assertEquals(5, ids.size)
    for (i in 1 until clips.size) {
      assertEquals(
        "main track must stay back-to-back after multi duplicate",
        clips[i - 1].timelineStartMs + clips[i - 1].durationMs,
        clips[i].timelineStartMs
      )
    }
    // Undo restores the original state exactly.
    assertTrue(timelineEngine.undo())
    assertEquals(before, timelineEngine.timeline.value.videoClips.size)
  }

  @Test
  fun multiSelectPasteOfMainClipsKeepsEveryPastedClip() {
    timelineEngine.selectClip("v1")
    timelineEngine.toggleSelectClip("v2")
    timelineEngine.copySelectedClips()

    timelineEngine.seekTo(12000L) // after the packed main track
    assertTrue(timelineEngine.pasteClipsAtPlayhead())

    val clips = timelineEngine.timeline.value.videoClips.sortedBy { it.timelineStartMs }
    assertEquals(5, clips.size)
    // Both pasted clips exist at/after the playhead.
    assertEquals(2, clips.count { it.timelineStartMs >= 12000L })
    for (i in 1 until clips.size) {
      assertEquals(
        clips[i - 1].timelineStartMs + clips[i - 1].durationMs,
        clips[i].timelineStartMs
      )
    }
  }

  @Test
  fun pasteOfCopiedOverlayClipReturnsToOverlayLane() {
    timelineEngine.selectElement(
      com.example.engine.SelectedTrackElement.Overlay("o1")
    )
    timelineEngine.copySelectedClips()
    timelineEngine.seekTo(12000L)
    assertTrue(timelineEngine.pasteClipsAtPlayhead())

    // The pasted clip must be an overlay, NOT a main-track clip.
    val pasted = timelineEngine.timeline.value.overlayClips.filter { it.id != "o1" }
    assertEquals(1, pasted.size)
    assertEquals(12000L, pasted.single().timelineStartMs)
    // The main track is untouched (no ripple, no stray clip).
    assertEquals(3, timelineEngine.timeline.value.videoClips.size)
  }

  @Test
  fun singleDuplicateOfMiddleMainClipRipplesInsteadOfOverlapping() {
    timelineEngine.selectElement(com.example.engine.SelectedTrackElement.Video("v2"))
    assertTrue(timelineEngine.duplicateSelected())

    val clips = timelineEngine.timeline.value.videoClips.sortedBy { it.timelineStartMs }
    assertEquals(4, clips.size)
    // Packed: no overlap anywhere (the duplicate of v2 sits at 7000 and v3 moved to 11000).
    for (i in 1 until clips.size) {
      assertEquals(
        clips[i - 1].timelineStartMs + clips[i - 1].durationMs,
        clips[i].timelineStartMs
      )
    }
  }

  @Test
  fun shiftTracksMovesShapeClipsWithEverythingElse() {
    val tl = Timeline(
      videoClips = listOf(VideoClip(id = "v", name = "v", uri = "u", durationMs = 1000L, timelineStartMs = 0L)),
      shapeClips = listOf(ShapeClip(id = "s", timelineStartMs = 500L, durationMs = 400L))
    )
    val shifted = TimelineTrackRules.shiftTracks(tl, 700L, { true })
    assertEquals(700L, shifted.videoClips.single().timelineStartMs)
    assertEquals("shapes must shift with the rest of the timeline", 1200L, shifted.shapeClips.single().timelineStartMs)
  }

  @Test
  fun leftTrimOfMiddleMainClipKeepsLanePacked() {
    // v2 spans 3000..7000. Trim its LEFT edge right by 1s (start 4000, duration 3000).
    timelineEngine.trimClipLeft("v2", 4000L, snap = false)
    val clips = timelineEngine.timeline.value.videoClips.sortedBy { it.timelineStartMs }
    // The packed invariant must hold: no hole, no overlap after the trim.
    for (i in 1 until clips.size) {
      assertEquals(
        clips[i - 1].timelineStartMs + clips[i - 1].durationMs,
        clips[i].timelineStartMs
      )
    }
  }

  @Test
  fun audioVolumeKeyframeDragIsUndoable() {
    val audioId = "aKf"
    timelineEngine.loadTimeline(
      Timeline(
        audioClips = listOf(
          AudioClip(id = audioId, uri = "file:///a.mp3", title = "A", durationMs = 8000L, timelineStartMs = 0L, sourceEndMs = 8000L)
        )
      )
    )
    timelineEngine.clearHistory()
    timelineEngine.addAudioVolumeKeyframe(audioId, 2000L, 0.8f)
    val kfId = timelineEngine.timeline.value.audioClips.single().keyframes.single().id
    val beforeUndo = timelineEngine.timeline.value.audioClips.single().keyframes

    timelineEngine.updateAudioVolumeKeyframe(audioId, kfId, 4000L, 1.2f)
    val moved = timelineEngine.timeline.value.audioClips.single().keyframes.single()
    assertEquals(4000L, moved.timeMs)
    assertEquals(1.2f, moved.volume, 0.001f)

    // Undo must restore the keyframe's pre-drag position (the drag previously bypassed history).
    assertTrue(timelineEngine.undo())
    val restored = timelineEngine.timeline.value.audioClips.single().keyframes
    assertEquals(beforeUndo.map { it.timeMs }, restored.map { it.timeMs })
    assertEquals(beforeUndo.map { it.volume }, restored.map { it.volume })
  }

  @Test
  fun multiSelectDuplicateCarriesEffectRowsToTheTrueDuplicatePosition() {
    // QA finding: the carry shift must be the duplicate's TRUE offset (earlier duplicates of the
    // same operation ripple later hosts). Packed A(0..3s)+B(3..6s), B carries a row at 3..6s:
    // A' lands at 3s, B ripples to 6s, B' lands at 9s - the carried row must sit at 9s on B'.
    timelineEngine.loadTimeline(
      Timeline(
        videoClips = listOf(
          VideoClip(id = "A", name = "A", uri = "u", durationMs = 3000L, timelineStartMs = 0L),
          VideoClip(id = "B", name = "B", uri = "u", durationMs = 3000L, timelineStartMs = 3000L)
        ),
        effectClips = listOf(
          com.example.domain.model.EffectClip(
            id = "e",
            effectType = com.example.domain.model.EffectType.GLOW,
            timelineStartMs = 3000L,
            durationMs = 3000L,
            targetClipId = "B"
          )
        )
      )
    )
    timelineEngine.clearHistory()
    assertTrue(timelineEngine.duplicateClips(setOf("A", "B")))

    val clips = timelineEngine.timeline.value.videoClips.sortedBy { it.timelineStartMs }
    val bCopy = clips.first { it.id != "A" && it.id != "B" && it.timelineStartMs >= 6000L }
    val carried = timelineEngine.timeline.value.effectClips.first { it.id != "e" }
    assertEquals("carried row must target the duplicate host", bCopy.id, carried.targetClipId)
    assertEquals("carried row must ride to the duplicate's TRUE position", bCopy.timelineStartMs, carried.timelineStartMs)
  }

  @Test
  fun undoDoesNotResurrectCrossProjectHistoryAfterTemplateLoad() {
    // The applyTemplate fix clears history after loadTimeline; emulate the same contract here.
    timelineEngine.selectClip("v1")
    timelineEngine.toggleSelectClip("v2")
    assertTrue(timelineEngine.duplicateClips(setOf("v1", "v2")))
    timelineEngine.loadTimeline(
      Timeline(
        videoClips = listOf(
          VideoClip(id = "t1", name = "T1", uri = "u", durationMs = 1000L, timelineStartMs = 0L)
        )
      )
    )
    timelineEngine.clearHistory()
    // With the history cleared there is nothing to undo: the previous project's timeline must
    // never come back over the new one.
    org.junit.Assert.assertFalse("history must be empty", timelineEngine.canUndo.value)
  }
}
