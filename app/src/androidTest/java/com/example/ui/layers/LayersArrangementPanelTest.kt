package com.example.ui.layers

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.domain.model.TextClip
import com.example.domain.model.Timeline
import com.example.engine.TimelineEngine
import com.example.engine.layers.LayerOrdering
import com.example.ui.components.layers.LayersPanel
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Runs the real panel against the real engine, including the existing drag/visibility/lock UI. */
@RunWith(AndroidJUnit4::class)
class LayersArrangementPanelTest {
  @get:Rule val rule = createComposeRule()
  private val engine = TimelineEngine()

  private fun mount(timeline: Timeline) {
    engine.loadTimeline(timeline)
    rule.setContent {
      val current by engine.timeline.collectAsState()
      val selectedElement by engine.selectedElement.collectAsState()
      val selected = selectedElement.clipIdOrNull
      LayersPanel(
        layers = LayerOrdering.buildLayers(current), selectedLayerId = selected,
        canMoveLayer = engine::isLayerReorderable,
        selectedLayerReorderable = selected?.let { engine.isLayerReorderable(it) } == true,
        onSelectLayer = { id ->
          com.example.engine.layers.LayerSelection.elementFor(current, id)?.let(engine::selectElement)
        },
        onToggleVisibility = engine::toggleClipHide, onToggleLock = engine::toggleClipLock,
        onMoveLayer = { id, row -> engine.moveLayerToPosition(id, LayerOrdering.visualIds(current).lastIndex - row) },
        onBringToFront = { engine.bringLayerToFront(it) },
        onBringForward = { engine.bringLayerForward(it) },
        onSendBackward = { engine.sendLayerBackward(it) },
        onSendToBack = { engine.sendLayerToBack(it) },
        onDragStart = { engine.beginLayerReorderGesture() },
        onDragEnd = { engine.endLayerReorderGesture() }, onClose = {}
      )
    }
  }

  private fun project() = Timeline(textClips = listOf(
    TextClip(id = "one", text = "One", trackIndex = 0),
    TextClip(id = "two", text = "Two", trackIndex = 1),
    TextClip(id = "three", text = "Three", trackIndex = 2)
  ))

  @Test fun selectAndUseAllFourFooterButtonsWithBoundaryDisabling() {
    mount(project())
    rule.onNodeWithTag("layer_bring_to_front").assertIsDisplayed().assertIsNotEnabled()
    rule.onNodeWithTag("layer_row_two").performClick().assertIsSelected()
    rule.onNodeWithTag("layer_bring_to_front").assertIsEnabled().performClick()
    rule.onNodeWithTag("layer_bring_to_front").assertIsNotEnabled()
    rule.onNodeWithTag("layer_bring_forward").assertIsNotEnabled()
    rule.onNodeWithTag("layer_send_backward").performClick()
    rule.runOnIdle { assertEquals(1, engine.layerPositionInBand("two")) }
    rule.onNodeWithTag("layer_bring_forward").performClick()
    rule.runOnIdle { assertEquals(2, engine.layerPositionInBand("two")) }
    rule.onNodeWithTag("layer_send_to_back").performClick()
    rule.onNodeWithTag("layer_send_to_back").assertIsNotEnabled()
    rule.onNodeWithTag("layer_send_backward").assertIsNotEnabled()
    rule.runOnIdle { assertEquals(0, engine.layerPositionInBand("two")) }
  }

  @Test fun lockedSelectionDisablesArrangementAndVisibilityStillWorks() {
    mount(project())
    rule.onNodeWithTag("layer_row_two").performClick().assertIsSelected()
    rule.onNodeWithTag("layer_lock_two").performClick()
    for (tag in listOf("layer_bring_to_front", "layer_bring_forward", "layer_send_backward", "layer_send_to_back")) {
      rule.onNodeWithTag(tag).assertIsNotEnabled()
    }
    rule.onNodeWithTag("layer_visibility_two").performClick()
    rule.runOnIdle { assertEquals(true, engine.timeline.value.textClips.first { it.id == "two" }.isHidden) }
    rule.onNodeWithTag("layer_lock_two").performClick()
    rule.onNodeWithTag("layer_bring_to_front").assertIsEnabled()
  }

  @Test fun dragUsesDensityCorrectRowsAndOneUndoEntryThenToolbarFollows() {
    mount(project())
    val before = engine.timeline.value
    val count = engine.actionHistory.value.size
    val rowPx = with(rule.density) { 58.dp.toPx() }
    rule.onNodeWithTag("layer_drag_handle_two").performTouchInput {
      swipe(start = center, end = center + Offset(0f, -rowPx), durationMillis = 600)
    }
    rule.runOnIdle {
      assertEquals("two", LayerOrdering.buildLayers(engine.timeline.value).first().id)
      assertEquals(count + 1, engine.actionHistory.value.size)
    }
    rule.onNodeWithTag("layer_bring_to_front").assertIsNotEnabled()
    rule.runOnIdle { engine.undo(); assertEquals(before, engine.timeline.value) }
    rule.onNodeWithTag("layer_bring_to_front").assertIsEnabled()
  }

  @Test fun emptyPanelKeepsFourDisabledControlsVisible() {
    mount(Timeline())
    for (tag in listOf("layer_bring_to_front", "layer_bring_forward", "layer_send_backward", "layer_send_to_back")) {
      rule.onNodeWithTag(tag).assertIsDisplayed().assertIsNotEnabled()
    }
  }

  @Test fun shapeRowSelectsTheEngineAndKeepsSelectionAcrossUndoRedo() {
    mount(project().copy(shapeClips = listOf(com.example.domain.model.ShapeClip(id = "shape"))))
    rule.onNodeWithTag("layer_row_shape").performClick().assertIsSelected()
    rule.runOnIdle {
      assertEquals(com.example.engine.SelectedTrackElement.Shape("shape"), engine.selectedElement.value)
    }
    rule.onNodeWithTag("layer_bring_to_front").performClick()
    rule.runOnIdle { engine.undo() }
    rule.onNodeWithTag("layer_row_shape").assertIsSelected()
    rule.runOnIdle { engine.redo() }
    rule.onNodeWithTag("layer_row_shape").assertIsSelected()
  }

}
