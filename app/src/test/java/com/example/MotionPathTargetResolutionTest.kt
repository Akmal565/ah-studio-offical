package com.example

import com.example.domain.model.ClipKeyframe
import com.example.domain.model.KeyframeInterpolation
import com.example.domain.model.StickerClip
import com.example.domain.model.TextClip
import com.example.domain.model.Timeline
import com.example.domain.model.VideoClip
import com.example.engine.KeyframeInterpolator
import com.example.engine.MotionPathDrawing
import com.example.engine.SelectedTrackElement
import com.example.engine.TimelineEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Regression tests for the "manually drawn motion path does not animate the item" fix.
 *
 * The Advanced Animation panel can resolve a target even when the engine selection is None
 * (fallback target). The old flow silently discarded the drawn stroke because the confirm
 * path required an engine selection, and a motion-tracking bind silently overrode drawn
 * path keyframes. These tests pin:
 *  1. per-clip keyframe accessors (no selection needed) for EVERY animatable type;
 *  2. drawn-path keyframes actually MOVE video overlays, text and stickers through the shared
 *     preview/export evaluator;
 *  3. target promotion: selecting the resolved fallback target makes the selection-based APIs
 *     agree with the panel;
 *  4. drawing a path on a motion-tracked clip detaches the bind so the path plays.
 */
class MotionPathTargetResolutionTest {

  private lateinit var engine: TimelineEngine

  @Before
  fun setUp() {
    engine = TimelineEngine()
    engine.loadTimeline(
      Timeline(
        videoClips = listOf(
          VideoClip(id = "main", name = "main", timelineStartMs = 0L, durationMs = 6000L)
        ),
        overlayClips = listOf(
          // PIP overlay = a VideoClip living on the overlay track.
          VideoClip(id = "ovl1", name = "pip", timelineStartMs = 0L, durationMs = 6000L),
        ),
        textClips = listOf(
          TextClip(id = "txt1", text = "Hello", timelineStartMs = 0L, durationMs = 6000L)
        ),
        stickerClips = listOf(
          StickerClip(id = "stk1", emojiOrAsset = "grinning", timelineStartMs = 0L, durationMs = 6000L),
          StickerClip(id = "shape1", elementCategory = "shape", timelineStartMs = 0L, durationMs = 6000L),
        )
      )
    )
  }

  private fun pathKeyframes(spanMs: Long = 3000L): List<ClipKeyframe> {
    val stroke = listOf(
      -0.6f to -0.4f, -0.3f to 0.0f, 0.0f to 0.3f, 0.3f to 0.0f, 0.6f to -0.4f
    )
    return MotionPathDrawing.strokeToKeyframes(stroke, spanMs)
  }

  // ---------------------------------------------------------------------------------
  // 1. getClipKeyframes works for every animatable type WITHOUT a selection
  // ---------------------------------------------------------------------------------

  @Test
  fun clipKeyframesAreReadableByIdWithoutSelectionForEveryType() {
    val kfs = pathKeyframes()
    assertTrue(kfs.size >= 2)
    // No selection at all:
    assertEquals(SelectedTrackElement.None, engine.selectedElement.value)
    for (id in listOf("main", "ovl1", "txt1", "stk1", "shape1")) {
      assertTrue(engine.updateClipKeyframes(id, kfs))
      assertEquals("keyframes must round-trip for $id", kfs.size, engine.getClipKeyframes(id).size)
    }
  }

  // ---------------------------------------------------------------------------------
  // 2. drawn-path keyframes MOVE every element type (preview/export evaluator)
  // ---------------------------------------------------------------------------------

  @Test
  fun drawnPathMovesOverlayTextAndStickerThroughTheSharedEvaluator() {
    val kfs = pathKeyframes(3000L)
    for (id in listOf("ovl1", "txt1", "stk1")) {
      assertTrue(engine.updateClipKeyframes(id, kfs))
    }
    val overlay = engine.timeline.value.overlayClips.find { it.id == "ovl1" }!!
    val text = engine.timeline.value.textClips.find { it.id == "txt1" }!!
    val sticker = engine.timeline.value.stickerClips.find { it.id == "stk1" }!!

    val startOv = KeyframeInterpolator.interpolate(overlay, 0L)
    val midOv = KeyframeInterpolator.interpolate(overlay, 1500L)
    assertTrue(
      "overlay must travel along the drawn path (start=${startOv.posX},${startOv.posY} mid=${midOv.posX},${midOv.posY})",
      kotlin.math.abs(midOv.posX - startOv.posX) > 0.05f || kotlin.math.abs(midOv.posY - startOv.posY) > 0.05f
    )
    // The mid position must sit ON the drawn curve (the stroke passes through (0,0.3) around
    // its arc middle): evaluate the reference path directly.
    val refMid = KeyframeInterpolator.evaluatePathPosition(kfs, 1500L)
    assertEquals(refMid.first, midOv.posX, 1e-3f)
    assertEquals(refMid.second, midOv.posY, 1e-3f)

    val midText = KeyframeInterpolator.interpolate(text, 1500L)
    assertEquals(refMid.first, midText.posX, 1e-3f)
    assertEquals(refMid.second, midText.posY, 1e-3f)

    val midSticker = KeyframeInterpolator.interpolate(sticker, 1500L)
    assertEquals(refMid.first, midSticker.posX, 1e-3f)
    assertEquals(refMid.second, midSticker.posY, 1e-3f)
  }

  // ---------------------------------------------------------------------------------
  // 3. target promotion: panel fallback target becomes the engine selection
  // ---------------------------------------------------------------------------------

  @Test
  fun promotingTheFallbackTargetMakesSelectionBasedApisAgree() {
    assertEquals(SelectedTrackElement.None, engine.selectedElement.value)
    // Exactly what AnimationsToolPanel does when the panel resolves a fallback target:
    val targetId = "stk1"
    engine.selectElement(engine.findTrackElementForClip(targetId))
    val selection = engine.getSelectedClipKeyframes()
    assertTrue("promotion must produce a usable selection", selection != null)
    assertEquals(targetId, selection!!.first)

    assertTrue(engine.updateClipKeyframes(targetId, pathKeyframes()))
    assertEquals(
      "selection-based reads must see the same keyframes the panel wrote",
      engine.getClipKeyframes(targetId).size,
      engine.getSelectedClipKeyframes()!!.second.size
    )
  }

  // ---------------------------------------------------------------------------------
  // 4. a tracking bind overrides keyframes until the path draw detaches it
  // ---------------------------------------------------------------------------------

  @Test
  fun drawingAPathOnATrackedClipDetachesTheBind() {
    val tracked = VideoClip(
      id = "tracked1", name = "tracked overlay", timelineStartMs = 0L, durationMs = 6000L,
      trackBindJson = "{\"type\":\"overlay-track\",\"samples\":[]}"
    )
    engine.loadTimeline(
      Timeline(
        videoClips = listOf(engine.timeline.value.videoClips.first()),
        overlayClips = listOf(tracked),
        textClips = engine.timeline.value.textClips,
        stickerClips = engine.timeline.value.stickerClips,
      )
    )
    assertTrue(engine.isClipTracked("tracked1"))
    assertFalse("untracked clips must report false", engine.isClipTracked("main"))

    assertTrue("detach must report a change", engine.detachClipTracking("tracked1"))
    assertFalse("bind must be gone after detach", engine.isClipTracked("tracked1"))
    // Detaching an untracked clip is a no-op that reports false.
    assertFalse(engine.detachClipTracking("main"))

    // And the path now evaluates (bind no longer shadows it): write path keyframes and check
    // the evaluator follows the path curve.
    val kfs = pathKeyframes()
    assertTrue(engine.updateClipKeyframes("tracked1", kfs))
    val clip = engine.timeline.value.overlayClips.find { it.id == "tracked1" }!!
    val mid = KeyframeInterpolator.interpolate(clip, 1500L)
    val refMid = KeyframeInterpolator.evaluatePathPosition(kfs, 1500L)
    assertEquals(refMid.first, mid.posX, 1e-3f)
    assertEquals(refMid.second, mid.posY, 1e-3f)
  }

  // ---------------------------------------------------------------------------------
  // 5. interpolation tag stays intact on path keyframes (HOLD/SMALE etc. round-trip)
  // ---------------------------------------------------------------------------------

  @Test
  fun pathKeyframesKeepTheirInterpolationThroughTheEngine() {
    val kfs = pathKeyframes().map {
      if (it.timeMs == 0L) it else it.copy(interpolation = KeyframeInterpolation.HOLD)
    }
    assertTrue(engine.updateClipKeyframes("stk1", kfs))
    val stored = engine.getClipKeyframes("stk1")
    assertTrue(stored.all { it.interpolation == KeyframeInterpolation.HOLD || it.timeMs == 0L })
  }
}
