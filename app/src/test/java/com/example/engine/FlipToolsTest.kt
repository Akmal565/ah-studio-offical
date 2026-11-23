package com.example.engine

import com.example.domain.model.Timeline
import com.example.domain.model.VideoClip
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Flip Tools engine contract: the dedicated Flip panel's ops (flip H/V toggle, rotate right/left/
 * 180, reset transform) all ride the existing per-clip transform fields (flipHorizontal /
 * flipVertical / rotationDegrees) with the existing undo wiring, so the GPU preview
 * (GpuCompositionRenderer) and the export path (VideoCompositionEngine / ExportOrientationPolicy)
 * render exactly the state these tests pin. No new transform math — these tests freeze the
 * behaviour the panel depends on.
 */
class FlipToolsTest {

  private fun video(id: String, start: Long, dur: Long) = VideoClip(
    id = id, uri = "file:///$id.mp4", name = id, timelineStartMs = start, durationMs = dur,
    sourceStartMs = 0L, sourceEndMs = dur
  )

  private fun engine(tl: Timeline) = TimelineEngine().also { it.loadTimeline(tl) }

  /** Number of undo steps available (destructive — drains the stack; use only for depth assertions). */
  private fun TimelineEngine.undoDepth(): Int {
    var n = 0
    while (canUndo.value && n < 200) { check(undo()); n++ }
    return n
  }

  // ---- Flip toggles --------------------------------------------------------------------------

  @Test fun flipHorizontalTogglesOnAndOff() {
    val e = engine(Timeline(videoClips = listOf(video("a", 0, 5_000))))
    e.selectElement(SelectedTrackElement.Video("a"))

    e.flipSelectedClip(horizontal = true)
    assertTrue(e.timeline.value.videoClips.single().flipHorizontal)
    assertFalse(e.timeline.value.videoClips.single().flipVertical)

    e.flipSelectedClip(horizontal = true)
    assertFalse(e.timeline.value.videoClips.single().flipHorizontal)

    // The other axis is independent.
    e.flipSelectedClip(horizontal = false)
    assertTrue(e.timeline.value.videoClips.single().flipVertical)
    assertFalse(e.timeline.value.videoClips.single().flipHorizontal)
  }

  @Test fun flipsUndoAndRedoExactly() {
    val e = engine(Timeline(videoClips = listOf(video("a", 0, 5_000))))
    e.selectElement(SelectedTrackElement.Video("a"))
    e.flipSelectedClip(horizontal = true)
    assertTrue(e.timeline.value.videoClips.single().flipHorizontal)
    assertTrue(e.undo())
    assertFalse(e.timeline.value.videoClips.single().flipHorizontal)
    assertTrue(e.redo())
    assertTrue(e.timeline.value.videoClips.single().flipHorizontal)
  }

  @Test fun flipAppliesToOverlayClip() {
    val overlay = video("o", 0, 5_000)
    val e = engine(Timeline(overlayClips = listOf(overlay)))
    e.selectElement(SelectedTrackElement.Overlay("o"))

    e.flipSelectedClip(horizontal = true)
    e.rotateSelectedClip()
    val clip = e.timeline.value.overlayClips.single()
    assertTrue(clip.flipHorizontal)
    assertEquals(90, clip.rotationDegrees)

    // The main track is untouched.
    assertTrue(e.timeline.value.videoClips.isEmpty())
  }

  // ---- Rotation ------------------------------------------------------------------------------

  @Test fun rotateRightWalksClockwiseAndStaysNormalized() {
    val e = engine(Timeline(videoClips = listOf(video("a", 0, 5_000))))
    e.selectElement(SelectedTrackElement.Video("a"))

    e.rotateSelectedClip()
    assertEquals(90, e.timeline.value.videoClips.single().rotationDegrees)
    e.rotateSelectedClip()
    assertEquals(180, e.timeline.value.videoClips.single().rotationDegrees)
    e.rotateSelectedClip()
    assertEquals(270, e.timeline.value.videoClips.single().rotationDegrees)
    e.rotateSelectedClip()
    assertEquals(0, e.timeline.value.videoClips.single().rotationDegrees)
  }

  @Test fun rotateLeftIsCounterClockwiseAndNormalized() {
    val e = engine(Timeline(videoClips = listOf(video("a", 0, 5_000))))
    e.selectElement(SelectedTrackElement.Video("a"))

    e.rotateSelectedClipLeft()
    assertEquals(270, e.timeline.value.videoClips.single().rotationDegrees)
    e.rotateSelectedClipLeft()
    assertEquals(180, e.timeline.value.videoClips.single().rotationDegrees)
    e.rotateSelectedClipLeft()
    assertEquals(90, e.timeline.value.videoClips.single().rotationDegrees)
    e.rotateSelectedClipLeft()
    assertEquals(0, e.timeline.value.videoClips.single().rotationDegrees)
  }

  @Test fun rotate180PreservesFlips() {
    val e = engine(Timeline(videoClips = listOf(video("a", 0, 5_000))))
    e.selectElement(SelectedTrackElement.Video("a"))
    e.flipSelectedClip(horizontal = true)
    e.flipSelectedClip(horizontal = false)

    e.rotateSelectedClip180()
    val clip = e.timeline.value.videoClips.single()
    assertEquals(180, clip.rotationDegrees)
    assertTrue(clip.flipHorizontal)
    assertTrue(clip.flipVertical)
  }

  @Test fun preexistingRotationIsNormalizedAfterOperations() {
    // A clip that already carries 270° keeps walking the normalized 0..359 domain.
    val e = engine(Timeline(videoClips = listOf(video("a", 0, 5_000).copy(rotationDegrees = 270))))
    e.selectElement(SelectedTrackElement.Video("a"))
    e.rotateSelectedClip()          // 270 + 90 -> 0
    assertEquals(0, e.timeline.value.videoClips.single().rotationDegrees)
    e.rotateSelectedClipLeft()      // 0 + 270 -> 270
    assertEquals(270, e.timeline.value.videoClips.single().rotationDegrees)
    e.rotateSelectedClip180()       // 270 + 180 -> 90
    assertEquals(90, e.timeline.value.videoClips.single().rotationDegrees)
  }

  // ---- Combined sequences (spec §14 example) --------------------------------------------------

  @Test fun flipThenRotateThenFlipThenUndoUndoRedoIsMathematicallyCorrect() {
    val e = engine(Timeline(videoClips = listOf(video("a", 0, 5_000))))
    e.selectElement(SelectedTrackElement.Video("a"))

    e.flipSelectedClip(horizontal = true)   // flipH = true
    e.rotateSelectedClip()                  // rot = 90
    e.flipSelectedClip(horizontal = false)  // flipV = true
    var c = e.timeline.value.videoClips.single()
    assertTrue(c.flipHorizontal); assertEquals(90, c.rotationDegrees); assertTrue(c.flipVertical)

    assertTrue(e.undo())                    // undo flipV
    c = e.timeline.value.videoClips.single()
    assertTrue(c.flipHorizontal); assertEquals(90, c.rotationDegrees); assertFalse(c.flipVertical)

    assertTrue(e.undo())                    // undo rotate
    c = e.timeline.value.videoClips.single()
    assertTrue(c.flipHorizontal); assertEquals(0, c.rotationDegrees); assertFalse(c.flipVertical)

    assertTrue(e.redo())                    // redo rotate
    c = e.timeline.value.videoClips.single()
    assertTrue(c.flipHorizontal); assertEquals(90, c.rotationDegrees); assertFalse(c.flipVertical)
  }

  // ---- Reset Transform -----------------------------------------------------------------------

  @Test fun resetClearsOnlyTransformFields() {
    val original = video("a", 0, 5_000).copy(
      rotationDegrees = 270, flipHorizontal = true, flipVertical = true,
      cropScale = 1.4f, cropOffsetX = 0.2f, cropOffsetY = -0.1f, opacity = 0.6f
    )
    val e = engine(Timeline(videoClips = listOf(original)))
    e.selectElement(SelectedTrackElement.Video("a"))

    assertTrue(e.resetSelectedClipTransform())
    val clip = e.timeline.value.videoClips.single()
    assertEquals(0, clip.rotationDegrees)
    assertFalse(clip.flipHorizontal)
    assertFalse(clip.flipVertical)
    // Everything else survives untouched.
    assertEquals(1.4f, clip.cropScale, 0f)
    assertEquals(0.2f, clip.cropOffsetX, 0f)
    assertEquals(-0.1f, clip.cropOffsetY, 0f)
    assertEquals(0.6f, clip.opacity, 0f)
    assertEquals(original.timelineStartMs, clip.timelineStartMs)
    assertEquals(original.durationMs, clip.durationMs)
  }

  @Test fun resetOnIdentityRecordsNoHistoryEntry() {
    // loadTimeline records exactly ONE baseline undo entry; compare depths differentially so the
    // assertion is about what reset ADDED (nothing), not about absolute stack internals.
    val a = engine(Timeline(videoClips = listOf(video("a", 0, 5_000))))
    a.selectElement(SelectedTrackElement.Video("a"))
    assertTrue(a.resetSelectedClipTransform())  // already identity: no-op
    assertEquals(1, a.undoDepth())

    val b = engine(Timeline(videoClips = listOf(video("a", 0, 5_000))))
    b.selectElement(SelectedTrackElement.Video("a"))
    // No reset call at all — the same depth. So the no-op reset added no history entry.
    assertEquals(1, b.undoDepth())

    // Differential proof the counter is meaningful: a REAL transform adds exactly one step.
    val c = engine(Timeline(videoClips = listOf(video("a", 0, 5_000))))
    c.selectElement(SelectedTrackElement.Video("a"))
    c.flipSelectedClip(horizontal = true)
    assertEquals(2, c.undoDepth())
  }

  @Test fun resetIsUndoable() {
    val e = engine(Timeline(videoClips = listOf(video("a", 0, 5_000).copy(rotationDegrees = 180))))
    e.selectElement(SelectedTrackElement.Video("a"))

    assertTrue(e.resetSelectedClipTransform())
    assertEquals(0, e.timeline.value.videoClips.single().rotationDegrees)
    assertTrue(e.undo())
    assertEquals(180, e.timeline.value.videoClips.single().rotationDegrees)
    assertTrue(e.redo())
    assertEquals(0, e.timeline.value.videoClips.single().rotationDegrees)
  }

  // ---- Targeting -----------------------------------------------------------------------------

  @Test fun audioSelectionIsNotTransformed() {
    val e = engine(Timeline(videoClips = listOf(video("a", 0, 5_000))))
    e.selectElement(SelectedTrackElement.Audio("some_audio"))

    e.flipSelectedClip(horizontal = true)
    e.rotateSelectedClip()
    assertFalse(e.resetSelectedClipTransform())
    val clip = e.timeline.value.videoClips.single()
    assertEquals(0, clip.rotationDegrees)
    assertFalse(clip.flipHorizontal)
    assertFalse(clip.flipVertical)
  }

  @Test fun transformTargetClipFollowsTheSameResolutionAsTheOps() {
    val e = engine(Timeline(videoClips = listOf(video("a", 0, 5_000), video("b", 5_000, 5_000))))
    e.selectElement(SelectedTrackElement.Video("b"))
    assertEquals("b", e.transformTargetClip()?.id)

    e.selectElement(SelectedTrackElement.None)
    // Playhead at 2s is inside clip "a" — the ops would target "a", so must the panel readout.
    e.setPosition(2_000, snap = false)
    assertEquals("a", e.transformTargetClip()?.id)

    // Audio-only selection exposes no visual target.
    e.selectElement(SelectedTrackElement.Audio("x"))
    assertNull(e.transformTargetClip())
  }

  @Test fun transformationsAreIsolatedPerClip() {
    val e = engine(Timeline(videoClips = listOf(video("a", 0, 5_000), video("b", 5_000, 5_000))))
    e.selectElement(SelectedTrackElement.Video("a"))
    e.flipSelectedClip(horizontal = true)
    e.rotateSelectedClip()

    e.selectElement(SelectedTrackElement.Video("b"))
    e.rotateSelectedClip()

    val a = e.timeline.value.videoClips.first { it.id == "a" }
    val b = e.timeline.value.videoClips.first { it.id == "b" }
    assertTrue(a.flipHorizontal); assertEquals(90, a.rotationDegrees)
    assertFalse(b.flipHorizontal); assertEquals(90, b.rotationDegrees)
  }

  @Test fun rapidRepeatedTapsStayConsistent() {
    val e = engine(Timeline(videoClips = listOf(video("a", 0, 5_000))))
    e.selectElement(SelectedTrackElement.Video("a"))
    repeat(8) { e.flipSelectedClip(horizontal = true) }
    assertFalse(e.timeline.value.videoClips.single().flipHorizontal)  // even count = back to off
    repeat(7) { e.rotateSelectedClip() }                               // 7 × 90 = 630 -> 270
    assertEquals(270, e.timeline.value.videoClips.single().rotationDegrees)
  }

  // ---- Project persistence (spec §15) ----------------------------------------------------------

  @Test fun transformsSurviveProjectSerializationRoundTrip() {
    val clip = video("a", 0, 5_000).copy(rotationDegrees = 270, flipHorizontal = true, flipVertical = true)
    val json = com.example.data.local.TimelineSerializer.serializeTimeline(Timeline(videoClips = listOf(clip)))
    val restored = com.example.data.local.TimelineSerializer.fromJson(json)
    val out = restored.videoClips.single()
    assertEquals(270, out.rotationDegrees)
    assertTrue(out.flipHorizontal)
    assertTrue(out.flipVertical)
  }

  @Test fun legacyProjectWithoutTransformFieldsLoadsAtIdentity() {
    // A legacy timeline JSON that predates the transform fields must load with safe defaults
    // (identity) instead of failing — the panel then shows Off/Off/0°.
    val json = "{\"videoClips\":[{\"id\":\"a\",\"name\":\"a\",\"uri\":\"file:///a.mp4\"," +
      "\"timelineStartMs\":0,\"durationMs\":5000,\"sourceStartMs\":0,\"sourceEndMs\":5000}]}"
    val restored = com.example.data.local.TimelineSerializer.fromJson(json)
    val out = restored.videoClips.single()
    assertEquals(0, out.rotationDegrees)
    assertFalse(out.flipHorizontal)
    assertFalse(out.flipVertical)
  }

  // ---- Preview-renderer contracts (regression: flip did nothing on images / overlays) ----------
  //
  // The Flip Tool's committed state lives on the clip. The GPU compositor
  // (GpuCompositionRenderer.overlayDrawMatrix / main-clip matrix) reads those fields, but the
  // non-compositor preview path (Compose graphicsLayer in EditorScreen /
  // InteractiveTransformOverlay) and the canvas fallback (VideoCompositionEngine.drawOverlay)
  // ALSO have to read them, otherwise a flip / rotate on an image or an overlay did nothing
  // visibly until some other effect switched the compositor on. These tests pin the contracts
  // those renderers rely on so a future refactor cannot silently drop the read again.

  @Test fun flipChangeIsNotALookOnlyChangeSoThePreviewIsRebuilt() {
    // PreviewLookPolicy.isLookOnlyChange decides whether the player path is rebuilt (false)
    // or only its look is replaced (true). A flip changes clip geometry, so it must NOT be
    // treated as look-only — otherwise the AsyncImage / TextureView would keep its old
    // matrix and the flip would not appear in the non-compositor preview path.
    val before = Timeline(videoClips = listOf(video("a", 0, 5_000)))
    val after = before.copy(
      videoClips = before.videoClips.map { it.copy(flipHorizontal = true) }
    )
    assertFalse(
      com.example.engine.effects.media3.PreviewLookPolicy.isLookOnlyChange(before, after)
    )
  }

  @Test fun rotationChangeIsNotALookOnlyChangeSoThePreviewIsRebuilt() {
    val before = Timeline(videoClips = listOf(video("a", 0, 5_000)))
    val after = before.copy(
      videoClips = before.videoClips.map { it.copy(rotationDegrees = 90) }
    )
    assertFalse(
      com.example.engine.effects.media3.PreviewLookPolicy.isLookOnlyChange(before, after)
    )
  }

  @Test fun overlayFlipChangeIsNotALookOnlyChange() {
    // Same contract for overlay clips: a flip on an overlay must rebuild the preview, not be
    // silently swallowed as a look-only change.
    val overlay = video("o", 0, 5_000)
    val before = Timeline(overlayClips = listOf(overlay))
    val after = before.copy(
      overlayClips = before.overlayClips.map { it.copy(flipVertical = true) }
    )
    assertFalse(
      com.example.engine.effects.media3.PreviewLookPolicy.isLookOnlyChange(before, after)
    )
  }

  @Test fun composedOverlayRetainsClipFlipAndRotationForRenderers() {
    // The GPU compositor, the Compose preview overlay Box and the canvas fallback all read
    // flipHorizontal / flipVertical / rotationDegrees off ComposedOverlay.clip. The evaluator
    // stores the live clip reference, so the committed transform travels with the composed
    // frame; this test pins that contract so a future evaluator change cannot break the link.
    val overlay = video("o", 0, 5_000).copy(
      flipHorizontal = true, flipVertical = true, rotationDegrees = 90
    )
    val tl = Timeline(overlayClips = listOf(overlay))
    val frame = com.example.engine.timeline.TimelineEvaluator().evaluate(tl, 0L)
    val composed = frame.activeOverlays.single()
    assertEquals("o", composed.clip.id)
    assertTrue(composed.clip.flipHorizontal)
    assertTrue(composed.clip.flipVertical)
    assertEquals(90, composed.clip.rotationDegrees)
  }

  @Test fun imageClipRetainsFlipAndRotationForNonCompositorPreview() {
    // The Compose preview's AsyncImage branch (EditorScreen) reads flipHorizontal /
    // flipVertical / rotationDegrees off the activeClip (an image = VideoClip with
    // isVideo = false). The engine must keep those fields on the clip instance the preview
    // resolves — selecting, flipping and rotating an image must leave all three fields
    // visible on the clip the preview reads.
    val image = video("img", 0, 5_000).copy(isVideo = false)
    val e = engine(Timeline(videoClips = listOf(image)))
    e.selectElement(SelectedTrackElement.Video("img"))

    e.flipSelectedClip(horizontal = true)
    e.flipSelectedClip(horizontal = false)
    e.rotateSelectedClip()

    val out = e.timeline.value.videoClips.single()
    assertFalse(out.isVideo) // still an image
    assertTrue(out.flipHorizontal)
    assertTrue(out.flipVertical)
    assertEquals(90, out.rotationDegrees)
  }
}
