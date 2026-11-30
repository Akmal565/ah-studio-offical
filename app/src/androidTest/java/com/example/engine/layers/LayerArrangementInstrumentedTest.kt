package com.example.engine.layers

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.example.data.local.AppDatabase
import com.example.data.local.TimelineSerializer
import com.example.data.repository.ProjectRepository
import com.example.engine.composition.graph.SharedCompositionGraph
import kotlinx.coroutines.runBlocking
import com.example.domain.model.*
import com.example.engine.TimelineEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Actual TimelineEngine + serializer integration; no extracted methods or fake history manager. */
@RunWith(AndroidJUnit4::class)
class LayerArrangementInstrumentedTest {
  private fun project() = Timeline(
    videoClips = listOf(VideoClip(id = "v", name = "Video", uri = "v.mp4")),
    overlayClips = listOf(VideoClip(id = "image", name = "Image", uri = "i.png", isVideo = false)),
    textClips = listOf(TextClip(id = "t1", text = "One"), TextClip(id = "t2", text = "Two")),
    stickerClips = listOf(StickerClip(id = "s1"), StickerClip(id = "s2")),
    shapeClips = listOf(ShapeClip(id = "shape")),
    audioClips = listOf(AudioClip(id = "a", title = "Audio", uri = "a.wav"))
  )

  @Test fun allFourEngineOperationsAreGlobalAndExactlyOneUndoStepEach() {
    for (id in LayerOrdering.visualIds(project())) {
      val engine = TimelineEngine().apply { loadTimeline(project()) }
      for (operation in listOf<(String) -> Boolean>(engine::bringLayerToFront,
        engine::sendLayerBackward, engine::bringLayerForward, engine::sendLayerToBack)) {
        val before = engine.timeline.value
        val beforeIds = LayerOrdering.visualIds(before)
        val historySize = engine.actionHistory.value.size
        val changed = operation(id)
        val after = engine.timeline.value
        val afterIds = LayerOrdering.visualIds(after)
        assertEquals(changed, beforeIds != afterIds)
        assertEquals(historySize + if (changed) 1 else 0, engine.actionHistory.value.size)
        assertEquals(before, after.copy(visualLayerOrder = before.visualLayerOrder))
        if (changed) {
          assertTrue(engine.undo())
          assertEquals(before, engine.timeline.value)
          assertTrue(engine.redo())
          assertEquals(after, engine.timeline.value)
        }
      }
    }
  }

  @Test fun dragAndButtonsShareOrderWithoutDuplicateHistory() {
    val engine = TimelineEngine().apply { loadTimeline(project()) }
    val before = engine.timeline.value
    val historySize = engine.actionHistory.value.size
    engine.beginLayerReorderGesture()
    assertTrue(engine.moveLayerToPosition("t2", 0))
    assertTrue(engine.moveLayerToPosition("t2", 2))
    assertEquals(historySize, engine.actionHistory.value.size)
    assertTrue(engine.endLayerReorderGesture())
    assertEquals(historySize + 1, engine.actionHistory.value.size)
    val afterDrag = engine.timeline.value
    assertTrue(engine.undo())
    assertEquals(before, engine.timeline.value)
    assertTrue(engine.redo())
    assertEquals(afterDrag, engine.timeline.value)
    assertTrue(engine.bringLayerToFront("t2"))
    assertEquals("t2", LayerOrdering.buildLayers(engine.timeline.value).first().id)
    assertTrue(engine.undo())
    assertEquals(afterDrag, engine.timeline.value)
    engine.beginLayerReorderGesture()
    assertFalse(engine.endLayerReorderGesture())
  }

  @Test fun lockedLayersAudioAndBoundariesDoNotPolluteHistory() {
    val locked = project().copy(textClips = listOf(TextClip(id = "locked", isLocked = true)),
      trackSettings = project().trackSettings +
        (TrackType.STICKER to TrackSettings(type = TrackType.STICKER, isLocked = true)))
    val engine = TimelineEngine().apply { loadTimeline(locked) }
    val historySize = engine.actionHistory.value.size
    for (id in listOf("locked", "s1", "a", "missing")) {
      assertFalse(engine.bringLayerToFront(id))
      assertFalse(engine.sendLayerToBack(id))
      assertFalse(engine.bringLayerForward(id))
      assertFalse(engine.sendLayerBackward(id))
    }
    assertEquals(locked, engine.timeline.value)
    assertEquals(historySize, engine.actionHistory.value.size)
  }

  @Test fun shapesShareEngineSelectionVisibilityAndLockBehavior() {
    val engine = TimelineEngine().apply { loadTimeline(project()) }
    engine.selectElement(requireNotNull(LayerSelection.elementFor(engine.timeline.value, "shape")))
    assertEquals("shape", engine.selectedElement.value.clipIdOrNull)
    engine.toggleClipHide("shape")
    assertTrue(engine.timeline.value.shapeClips.single().isHidden)
    engine.toggleClipLock("shape")
    assertTrue(engine.timeline.value.shapeClips.single().isLocked)
    assertFalse(engine.bringLayerToFront("shape"))
    engine.toggleClipLock("shape")
    assertTrue(engine.bringLayerToFront("shape"))
  }

  @Test fun projectSaveLoadRestoresCrossTypeOrderAndLegacyProjectsStillLoad() {
    val engine = TimelineEngine().apply { loadTimeline(project()) }
    engine.sendLayerToBack("t2")
    engine.bringLayerToFront("v")
    val before = engine.timeline.value
    val serializer = TimelineSerializer
    val loaded = serializer.fromJson(serializer.toJson(before))
    assertEquals(before.visualLayerOrder, loaded.visualLayerOrder)
    assertEquals(LayerOrdering.visualIds(before), LayerOrdering.visualIds(loaded))
    assertTrue(serializer.fromJson("{}").visualLayerOrder.isEmpty())
  }

  @Test fun hideShowAcrossTypesAndReopenTheStoredProject() {
    val engine = TimelineEngine().apply { loadTimeline(project().copy(effectClips = listOf(EffectClip(id = "fx")))) }
    assertTrue(engine.moveLayerToLayer("t1", "v"))
    assertFalse(engine.moveLayerToLayer("t1", "a-deleted-target"))
    val order = LayerOrdering.visualIds(engine.timeline.value)
    for (id in order) {
      engine.toggleClipHide(id)
      fun active() = SharedCompositionGraph.evaluate(engine.timeline.value, 500).composedFrame.visualIds()
      assertEquals(order - id, active())
      assertTrue(engine.undo()); assertEquals(order, active())
      assertTrue(engine.redo()); assertEquals(order - id, active())
      engine.toggleClipHide(id); assertEquals(order, active())
    }
    engine.toggleClipHide("s1"); engine.toggleClipHide("image"); engine.toggleClipHide("t2")
    val expected = engine.timeline.value
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val name = "layers-${System.nanoTime()}.db"
    fun database() = Room.databaseBuilder(context, AppDatabase::class.java, name).build()
    try {
      val writer = database()
      try { runBlocking {
        ProjectRepository(writer).saveProject("project", "Layer test", expected.totalDurationMs, "",
          expected.aspectRatio.label, Resolution.RES_480P.label, 30, expected, isDraft = false, playheadMs = 500)
      } } finally { writer.close() }
      val reader = database()
      try {
        val row = requireNotNull(runBlocking { ProjectRepository(reader).getProjectById("project") })
        val pkg = requireNotNull(TimelineSerializer.fromPackageJson(row.timelineJson))
        val reopened = TimelineEngine().apply { loadTimeline(pkg.timeline) }.timeline.value
        assertEquals(expected.visualLayerOrder, reopened.visualLayerOrder)
        assertEquals(order - setOf("s1", "image", "t2"),
          SharedCompositionGraph.evaluate(reopened, pkg.settings.playheadMs).composedFrame.visualIds())
        assertEquals(expected, reopened)
      } finally { reader.close() }
    } finally { context.deleteDatabase(name) }
  }

  @Test fun unrelatedEditDuringDragDoesNotCreateDuplicateReorderHistory() {
    val engine = TimelineEngine().apply { loadTimeline(project()); clearHistory() }
    val before = engine.timeline.value
    engine.beginLayerReorderGesture()
    engine.toggleClipHide("t1")
    assertFalse(engine.endLayerReorderGesture())
    assertEquals(1, engine.actionHistory.value.size)
    assertTrue(engine.undo())
    assertEquals(before, engine.timeline.value)

    engine.clearHistory()
    engine.beginLayerReorderGesture()
    assertTrue(engine.moveLayerToPosition("t2", 0))
    val moved = engine.timeline.value
    engine.toggleClipLock("t1")
    assertFalse(engine.endLayerReorderGesture())
    assertEquals(2, engine.actionHistory.value.size)
    assertTrue(engine.undo())
    assertEquals(moved, engine.timeline.value)
    assertTrue(engine.undo())
    assertEquals(before, engine.timeline.value)
  }

  @Test fun dragOutAndBackDoesNotRecordAnOrderNormalizationOrEraseRedo() {
    val engine = TimelineEngine().apply { loadTimeline(project()); clearHistory() }
    val before = engine.timeline.value
    val position = requireNotNull(engine.layerPositionInBand("t2"))
    engine.beginLayerReorderGesture()
    assertTrue(engine.moveLayerToPosition("t2", 0))
    assertTrue(engine.moveLayerToPosition("t2", position))
    assertFalse(engine.endLayerReorderGesture())
    assertEquals(before, engine.timeline.value)
    assertTrue(engine.actionHistory.value.isEmpty())
  }

}
