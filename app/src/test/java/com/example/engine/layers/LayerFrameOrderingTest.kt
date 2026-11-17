package com.example.engine.layers

import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import com.example.domain.model.*
import com.example.engine.composition.*
import com.example.engine.preview.PreviewFramePlan
import com.example.engine.timeline.TimelineFrameState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Tests the real evaluated-frame value/assembly contract. Does NOT simulate the evaluator or GPU. */
class LayerFrameOrderingTest {
  private fun timeline() = Timeline(
    videoClips = listOf(VideoClip(id = "video", name = "Video", uri = "video.mp4")),
    overlayClips = listOf(VideoClip(id = "image", name = "Photo", uri = "image.png", isVideo = false)),
    textClips = listOf(TextClip(id = "t1", text = "One"), TextClip(id = "t2", text = "Two")),
    stickerClips = listOf(StickerClip(id = "s1"), StickerClip(id = "s2")),
    shapeClips = listOf(ShapeClip(id = "shape"))
  )

  private fun frame(t: Timeline): ComposedFrame = ComposedFrame(
    timelinePosMs = 50, activeClip = t.videoClips.first(), clipSourcePosMs = 50,
    activeOverlays = t.overlayClips.map { ComposedOverlay(it, 50, 0f, 0f, 1f, 0f, 1f, "Normal") },
    activeTexts = t.textClips.map { ComposedText(it, 0f, 0f, 1f, 0f, 1f) },
    activeStickers = t.stickerClips.map { ComposedSticker(it, 0f, 0f, 1f, 0f, 1f) },
    activeShapes = t.shapeClips,
    activeTransition = null, colorMatrix = ColorMatrix(), colorFilter = ColorMatrixColorFilter(ColorMatrix()),
    visualLayerOrder = LayerOrdering.visualIds(t)
  )

  /**
   * Render-relevant content of an evaluated frame. Whole-frame data equality cannot be used in
   * JVM unit tests: with `returnDefaultValues` the android.graphics ColorMatrix /
   * ColorMatrixColorFilter stub methods answer with their defaults, so `equals()` returns false
   * even for the very same instance (the identical toString dumps in the failure report prove
   * the frames are equal - only the stub equals lies). Every project-owned field compares fine.
   */
  private fun ComposedFrame.contentSignature() = listOf(
    timelinePosMs,
    clipSourcePosMs,
    activeClip?.id,
    activeOverlays,
    activeTexts,
    activeStickers,
    activeShapes,
    activeTransition?.type,
    visualLayerOrder,
    visualIds(),
  )

  @Test fun ranksMatchTheAuthoritativeOrderForEveryVisualTypeAndEveryMove() {
    val before = timeline()
    val original = LayerOrdering.visualIds(before)
    for ((index, id) in original.withIndex()) {
      for (target in listOf(0, index - 1, index + 1, original.lastIndex)) {
        val moved = LayerOrdering.move(before, id, target)
        val evaluated = frame(moved)
        val expected = LayerOrdering.visualIds(moved)
        assertEquals(expected, evaluated.visualIds())
        assertEquals(expected, expected.shuffled(kotlin.random.Random(42)).sortedBy { evaluated.visualZ(it) })
        assertEquals(expected.reversed(), LayerOrdering.buildLayers(moved).map { it.id })
      }
    }
  }

  @Test fun previewPlanningNeverStripsTextStickersOrShapes() {
    val before = frame(LayerOrdering.move(timeline(), "image", Int.MAX_VALUE))
    val planned = PreviewFramePlan.of(before).frame
    assertTrue(before === planned)
    assertEquals(before.visualIds(), planned.visualIds())
    assertEquals(2, planned.activeTexts.size)
    assertEquals(2, planned.activeStickers.size)
    assertEquals(1, planned.activeShapes.size)
  }

  @Test fun previewAndExportAssemblyPreserveTheExactSameVisualOrder() {
    val moved = frame(LayerOrdering.move(timeline(), "t1", 0))
    val preview = CompositionRenderGraph.assemble(moved, emptyMap(), { 0 }, drawTextAndStickers = true)
    val export = CompositionRenderGraph.assemble(moved, emptyMap(), { 0 }, drawTextAndStickers = true)
    assertEquals(moved.visualIds(), preview.frame.visualIds())
    assertEquals(preview.frame.contentSignature(), export.frame.contentSignature())
    assertEquals(moved.activeTexts, preview.frame.activeTexts)
    assertEquals(moved.activeStickers, preview.frame.activeStickers)
    assertEquals(moved.activeShapes, preview.frame.activeShapes)
  }

  @Test fun frameCopiesRebuildRanksWhenLayersAreNotActive() {
    val evaluated = frame(timeline().copy(visualLayerOrder = listOf("shape", "t2", "image", "s1", "video", "t1", "s2")))
    val inactive = setOf("image", "t1", "s2")
    val copy = evaluated.copy(activeOverlays = emptyList(),
      activeTexts = evaluated.activeTexts.filter { it.clip.id !in inactive },
      activeStickers = evaluated.activeStickers.filter { it.clip.id !in inactive })
    assertEquals(evaluated.visualIds().filter { it !in inactive }, copy.visualIds())
    assertEquals(listOf("shape", "t2", "s1", "video"), copy.visualIds())
    assertTrue(copy.visualZ("shape") < copy.visualZ("video"))
  }

  @Test fun evaluatorFrameConversionDoesNotDropOrderOrShapes() {
    val evaluated = frame(LayerOrdering.move(timeline(), "shape", 0))
    val state = TimelineFrameState(
      timestampMs = evaluated.timelinePosMs, activeVideoClip = evaluated.activeClip,
      clipSourcePosMs = evaluated.clipSourcePosMs, activeOverlays = evaluated.activeOverlays,
      activeTexts = evaluated.activeTexts, activeStickers = evaluated.activeStickers,
      activeEffects = emptyList(), activeAudios = emptyList(), activeTransition = null,
      activeClipTransform = null, colorMatrix = evaluated.colorMatrix, colorFilter = evaluated.colorFilter,
      visualLayerOrder = evaluated.visualLayerOrder, activeShapes = evaluated.activeShapes
    )
    val converted = state.toComposedFrame()
    assertEquals(evaluated.visualIds(), converted.visualIds())
    assertEquals(evaluated.contentSignature(), converted.contentSignature())
  }

  @Test fun staleDuplicateAndInactiveIdsNeverCreateDrawableLayers() {
    val evaluated = frame(timeline()).copy(visualLayerOrder = listOf("missing", "shape", "shape", "t2"))
    assertEquals(listOf("shape", "t2"), evaluated.visualIds().take(2))
    assertEquals(7, evaluated.visualIds().size)
    assertEquals(7, evaluated.visualIds().distinct().size)
    assertTrue("missing" !in evaluated.visualIds())
  }
}
