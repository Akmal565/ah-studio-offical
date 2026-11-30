package com.example.engine.layers

import com.example.domain.model.*
import com.example.engine.SelectedTrackElement
import com.example.engine.timeline.TimelineSelection
import com.example.engine.history.TimelineActionManager
import com.example.engine.history.TimelineActionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class LayerArrangementTest {
  private fun project() = Timeline(
    videoClips = listOf(VideoClip(id = "v", name = "v", uri = "v.mp4", timelineStartMs = 50)),
    overlayClips = listOf(VideoClip(id = "image", name = "image", uri = "i.png", isVideo = false),
      VideoClip(id = "pip", name = "pip", uri = "pip.mp4", trackIndex = 3)),
    textClips = listOf(TextClip(id = "t1", text = "First", trackIndex = 2),
      TextClip(id = "t2", text = "Second", trackIndex = 2)),
    stickerClips = listOf(StickerClip(id = "s1"), StickerClip(id = "s2")),
    shapeClips = listOf(ShapeClip(id = "shape")),
    audioClips = listOf(AudioClip(id = "a", title = "a", uri = "a.wav"), AudioClip(id = "b", title = "b", uri = "b.wav"))
  )

  @Test fun frontAndBackCrossEveryTypeBoundary() {
    val before = project()
    val front = LayerOrdering.move(before, "v", Int.MAX_VALUE)
    assertEquals("v", LayerOrdering.buildLayers(front).first().id)
    val back = LayerOrdering.move(front, "t2", 0)
    assertEquals("t2", LayerOrdering.visualIds(back).first())
    assertEquals(LayerOrdering.visualIds(back).reversed(),
      LayerOrdering.buildLayers(back).filter { it.trackType != TrackType.AUDIO }.map { it.id })
  }

  @Test fun forwardAndBackwardAreExactlyOnePositionForEveryVisualType() {
    val before = project()
    val ids = LayerOrdering.visualIds(before)
    for ((index, id) in ids.withIndex()) {
      if (index < ids.lastIndex) {
        val next = LayerOrdering.visualIds(LayerOrdering.move(before, id, index + 1))
        assertEquals(id, next[index + 1])
        assertEquals(ids[index + 1], next[index])
        assertEquals(ids, LayerOrdering.visualIds(LayerOrdering.move(
          LayerOrdering.move(before, id, index + 1), id, index)))
      }
      if (index > 0) {
        val next = LayerOrdering.visualIds(LayerOrdering.move(before, id, index - 1))
        assertEquals(id, next[index - 1])
        assertEquals(ids[index - 1], next[index])
      }
    }
  }

  @Test fun duplicateLanesAndMultipleSameTypeLayersRemainIndependent() {
    val before = project()
    for (id in listOf("t1", "t2", "s1", "s2", "image", "shape")) {
      val next = LayerOrdering.move(before, id, 0)
      assertEquals(id, LayerOrdering.visualIds(next).first())
      assertEquals(LayerOrdering.visualIds(before).toSet(), LayerOrdering.visualIds(next).toSet())
    }
  }

  @Test fun rearrangingChangesOnlyVisualOrderNotOneClipPropertyOrSourceList() {
    val before = project().copy(
      transitions = listOf(Transition(clipIndexBefore = 0, type = TransitionType.FADE)),
      textClips = project().textClips.map { it.copy(opacity = 0.37f, rotation = 23f,
        timelineStartMs = 120, durationMs = 1234, keyframes = listOf(ClipKeyframe(timeMs = 40))) }
    )
    for (id in LayerOrdering.visualIds(before)) {
      val next = LayerOrdering.move(before, id, Int.MAX_VALUE)
      assertEquals(before, next.copy(visualLayerOrder = before.visualLayerOrder))
      assertTrue(before.audioClips === next.audioClips)
      assertTrue(before.videoClips === next.videoClips)
    }
  }

  @Test fun audioNeverParticipatesAndMixInputsKeepTheirExactOrder() {
    val before = project()
    assertEquals(before, LayerOrdering.move(before, "a", 0))
    assertFalse(LayerOrdering.isReorderable(before, "b"))
    val next = LayerOrdering.move(before, "shape", 0)
    assertEquals(before.audioClips, next.audioClips)
    assertEquals(listOf("a", "b"), LayerOrdering.buildLayers(next).takeLast(2).map { it.id })
  }

  @Test fun clipAndTrackLocksRejectMoves() {
    val before = project().copy(textClips = listOf(TextClip(id = "locked", isLocked = true)))
    assertFalse(LayerOrdering.isReorderable(before, "locked"))
    assertEquals(before, LayerOrdering.move(before, "locked", 0))
    val trackLocked = before.copy(trackSettings = before.trackSettings +
      (TrackType.STICKER to TrackSettings(type = TrackType.STICKER, isLocked = true)))
    assertEquals(trackLocked, LayerOrdering.move(trackLocked, "s1", 0))
  }

  @Test fun emptySingleMissingAndBoundaryMovesAreNoOps() {
    val empty = Timeline()
    assertEquals(empty, LayerOrdering.move(empty, "none", 1))
    val single = Timeline(textClips = listOf(TextClip(id = "one")))
    assertEquals(single, LayerOrdering.move(single, "one", -99))
    assertEquals(single, LayerOrdering.move(single, "one", 99))
    val before = project()
    val ids = LayerOrdering.visualIds(before)
    assertEquals(before, LayerOrdering.move(before, ids.first(), -10))
    assertEquals(before, LayerOrdering.move(before, ids.last(), 999))
    assertEquals(before, LayerOrdering.move(before, "missing", 2))
  }

  @Test fun persistedOrderSurvivesCopyAndStaleDuplicateIdsAreResolvedSafely() {
    val before = project().copy(visualLayerOrder = listOf("s2", "deleted", "t1", "s2"))
    val resolved = LayerOrdering.visualIds(before)
    assertEquals(listOf("s2", "t1"), resolved.take(2))
    assertEquals(8, resolved.size)
    assertEquals(resolved, LayerOrdering.visualIds(before.copy()))
  }

  @Test fun hideShowAndOrderMayRefreshWithoutSeekingButStructuralAndMixEditsCannot() {
    val t = project().copy(effectClips = listOf(EffectClip(id = "fx")))
    val moved = LayerOrdering.move(t, "v", Int.MAX_VALUE)
    val ids = LayerOrdering.buildLayers(t).map { it.id }
    for (id in ids) {
      val hidden = com.example.engine.timeline.TimelineClipVisibility.toggle(moved, id)
      assertEquals(listOf(id), LayerOrdering.buildLayers(hidden).filterNot { it.visible }.map { it.id })
      assertEquals(moved.visualLayerOrder, hidden.visualLayerOrder)
      assertTrue(LayerOrdering.isPresentationOnlyEdit(moved, hidden))
      assertTrue(LayerOrdering.isPresentationOnlyEdit(hidden, moved)) // undo/show
      assertEquals(moved, com.example.engine.timeline.TimelineClipVisibility.toggle(hidden, id))
    }
    assertTrue(moved === com.example.engine.timeline.TimelineClipVisibility.toggle(moved, "deleted"))
    assertTrue(LayerOrdering.isPresentationOnlyEdit(t, moved))
    assertTrue(LayerOrdering.isPresentationOnlyEdit(t, t.copy(trackSettings = t.trackSettings +
      (TrackType.TEXT to TrackSettings(TrackType.TEXT, isHidden = true)))))
    assertFalse(LayerOrdering.isPresentationOnlyEdit(t, t))
    for (different in listOf(moved.copy(videoClips = t.videoClips.map { it.copy(durationMs = 123) }),
      moved.copy(textClips = t.textClips.reversed()), moved.copy(overlayClips = emptyList()),
      moved.copy(videoClips = t.videoClips.map { it.copy(uri = "new.mp4") }),
      moved.copy(trackSettings = t.trackSettings + (TrackType.MAIN_VIDEO to TrackSettings(TrackType.MAIN_VIDEO, isMuted = true))))) {
      assertFalse(LayerOrdering.isPresentationOnlyEdit(t, different))
    }
  }

  @Test fun canvasOnlyExceptionRequiresAnExplicitlyHiddenStack() {
    val t = Timeline(textClips = listOf(TextClip(id = "t", isHidden = true)))
    assertEquals(t.canvasBackgroundColor, LayerOrdering.hiddenStackCanvas(t))
    assertTrue(LayerOrdering.hiddenStackCanvas(t.copy(shapeClips = listOf(ShapeClip(id = "visible")))) == null)
    assertTrue(LayerOrdering.hiddenStackCanvas(Timeline()) == null)
  }

  @Test fun hiddenLayersKeepTheirStackPosition() {
    val before = project().copy(stickerClips = listOf(StickerClip(id = "hidden", isHidden = true)))
    val next = LayerOrdering.move(before, "hidden", 0)
    assertEquals("hidden", LayerOrdering.visualIds(next).first())
    assertFalse(LayerOrdering.buildLayers(next).first { it.id == "hidden" }.visible)
  }

  @Test fun historyRestoresExactOrderAndDoesNotRecordNoOps() {
    val history = TimelineActionManager()
    val before = project()
    val after = LayerOrdering.move(before, "v", Int.MAX_VALUE)
    history.recordAction(TimelineActionType.MOVE_CLIP, "Reorder Layers", before, after, setOf("v"))
    history.recordAction(TimelineActionType.MOVE_CLIP, "Reorder Layers", after, after)
    assertEquals(1, history.actionHistory.value.size)
    assertEquals(before, history.undo(after))
    assertFalse(history.canUndo.value)
    assertEquals(after, history.redo(before))
    assertFalse(history.canRedo.value)
  }

  @Test fun shapesUseTheSameTimelineSelectionAndSurviveReorderAndUndoPruning() {
    var timeline = project()
    val selection = TimelineSelection { timeline }
    val element = LayerSelection.elementFor(timeline, "shape")
    assertEquals(SelectedTrackElement.Shape("shape"), element)
    selection.select(requireNotNull(element))
    assertEquals("shape", selection.selectedElement.value.clipIdOrNull)
    assertEquals(setOf("shape"), selection.selectedClipIds.value)
    val before = timeline
    timeline = LayerOrdering.move(timeline, "shape", Int.MAX_VALUE)
    selection.pruneMissing()
    assertEquals(element, selection.selectedElement.value)
    timeline = before
    selection.pruneMissing()
    assertEquals(element, selection.selectedElement.value)
    timeline = timeline.copy(shapeClips = emptyList())
    selection.pruneMissing()
    assertEquals(SelectedTrackElement.None, selection.selectedElement.value)
    assertTrue(selection.selectedClipIds.value.isEmpty())
  }

  @Test fun selectAllIncludesShapesAndUsesNoPanelSpecificSelection() {
    val timeline = project()
    val selection = TimelineSelection { timeline }
    selection.selectAll()
    assertTrue("shape" in selection.selectedClipIds.value)
    selection.selectClip("shape")
    assertEquals(SelectedTrackElement.Shape("shape"), selection.selectedElement.value)
    assertEquals(setOf("shape"), selection.selectedClipIds.value)
  }


  @Test fun laneSpecificLocksRejectOnlyTheirOwnVisualLayers() {
    val before = project().copy(tracks = listOf(
      NleTrack(trackId = "pip-lane", trackType = TrackType.OVERLAY, zOrder = 3, isLocked = true)
    ))
    assertFalse(LayerOrdering.isReorderable(before, "pip"))
    assertTrue(LayerOrdering.isReorderable(before, "image"))
    assertEquals(before, LayerOrdering.move(before, "pip", Int.MAX_VALUE))
    assertEquals("image", LayerOrdering.visualIds(LayerOrdering.move(before, "image", 0)).first())
    assertEquals(before.tracks, LayerOrdering.move(before, "image", 0).tracks)
  }

}
