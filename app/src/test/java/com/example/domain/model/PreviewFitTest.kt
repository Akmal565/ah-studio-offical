package com.example.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Geometry of the editor preview canvas and of the first clip inside it.
 *
 * ## The bug these tests pin
 *
 * `VideoPreviewSurface` used to size the preview canvas with
 *
 * ```kotlin
 * Modifier.fillMaxHeight(0.98f).aspectRatio(aspectRatio.ratio, matchHeightConstraintsFirst = true)
 * ```
 *
 * `Modifier.aspectRatio()` matches ONE constraint and derives the other axis from the ratio. Height
 * first means "width = height x 1.78", which in a portrait editor is roughly twice the screen width:
 * the box overflowed, the parent `Box` centred it, and the overflowing sides were clipped. The first
 * clip was therefore never scaled down - the user simply saw a narrow centre slice of a 16:9 frame,
 * which reads as "the video is too small / zoomed out" and is off-centre.
 *
 * [PreviewFit.containSize] is the rule that replaces it, and these tests drive it with the real
 * editor areas (a 393 dp wide portrait phone, a tablet, a landscape phone) for every project aspect
 * ratio, plus the clip-level FIT maths both renderer paths share.
 *
 * Real numbers the old chain produced inside a 393x465 dp area (Compose `findSize()` transcribed):
 * 16:9 -> 827x465, 1:1 -> 465x465, 21:9 -> 1085x465, 9:16 -> 262x465, 4:5 -> 372x465.
 * Pure Kotlin, so `toolchain/verify/run_logic_tests.sh` runs it too.
 */
class PreviewFitTest {

  private val portraitArea = 393f to 465f
  private val tabletArea = 800f to 900f
  private val landscapeArea = 851f to 600f

  private val allAspects = listOf(
    AspectRatio.RATIO_9_16, AspectRatio.RATIO_16_9, AspectRatio.RATIO_1_1,
    AspectRatio.RATIO_4_5, AspectRatio.RATIO_4_3, AspectRatio.RATIO_3_4,
    AspectRatio.RATIO_21_9
  )

  // ---------------------------------------------------------------- contain size

  @Test
  fun sixteenByNineCanvasInAPortraitEditorFitsTheWidth() {
    val (w, h) = PreviewFit.containSize(portraitArea.first, portraitArea.second, AspectRatio.RATIO_16_9.ratio)
    // The largest 16:9 box that fits 393x465 is width-bound.
    assertEquals(393f, w, 0.01f)
    assertEquals(393f / (16f / 9f), h, 0.01f)
  }

  @Test
  fun theOldOverflowingLayoutIsRejectedAndTheNewOneIsAccepted() {
    val area = portraitArea
    val ratio = AspectRatio.RATIO_16_9.ratio
    // What `fillMaxHeight(0.98f).aspectRatio(ratio, matchHeightConstraintsFirst = true)` produced.
    assertFalse(
      "a canvas wider than the preview area must not count as a correct fit",
      PreviewFit.containsProjectCanvas(827f, 465f, area.first, area.second, ratio)
    )
    val (w, h) = PreviewFit.containSize(area.first, area.second, ratio)
    assertTrue(
      "the contain size must be the whole frame inside the area",
      PreviewFit.containsProjectCanvas(w, h, area.first, area.second, ratio)
    )
  }

  @Test
  fun everyProjectAspectRatioContainsInEveryEditorAreaWithoutOverflow() {
    for (area in listOf(portraitArea, tabletArea, landscapeArea)) {
      for (aspect in allAspects) {
        val ratio = aspect.ratio
        val (w, h) = PreviewFit.containSize(area.first, area.second, ratio)
        assertTrue(
          "${aspect.label} in ${area.first}x${area.second} must not overflow horizontally",
          w <= area.first + 1.5f
        )
        assertTrue(
          "${aspect.label} in ${area.first}x${area.second} must not overflow vertically",
          h <= area.second + 1.5f
        )
        assertTrue(
          "${aspect.label} in ${area.first}x${area.second} must keep the project aspect",
          PreviewFit.containsProjectCanvas(w, h, area.first, area.second, ratio)
        )
        // The canvas must be as large as the area allows: it fills one axis completely, so it can
        // never look "zoomed out" with unused black margin on BOTH axes.
        val (coverX, coverY) = PreviewFit.coverage(w, h, area.first, area.second)
        assertTrue(
          "${aspect.label} in ${area.first}x${area.second} must touch an area edge (coverage $coverX x $coverY)",
          coverX >= 0.999f || coverY >= 0.999f
        )
      }
    }
  }

  @Test
  fun aTallAreaIsHeightBoundAndAWideAreaIsWidthBound() {
    // Square project in a wide area: height is the limiting axis.
    val (wideW, wideH) = PreviewFit.containSize(1000f, 400f, 1f)
    assertEquals(400f, wideW, 0.01f)
    assertEquals(400f, wideH, 0.01f)

    // Square project in a tall area: width is the limiting axis.
    val (tallW, tallH) = PreviewFit.containSize(400f, 1000f, 1f)
    assertEquals(400f, tallW, 0.01f)
    assertEquals(400f, tallH, 0.01f)
  }

  @Test
  fun aZeroAreaReportsZeroSoTheCallerKeepsItsLayout() {
    assertEquals(0f to 0f, PreviewFit.containSize(0f, 465f, 16f / 9f))
    assertEquals(0f to 0f, PreviewFit.containSize(393f, 0f, 16f / 9f))
    assertEquals(0f to 0f, PreviewFit.containSize(-5f, -5f, 16f / 9f))
    assertFalse(PreviewFit.containsProjectCanvas(0f, 0f, 393f, 465f, 16f / 9f))
  }

  @Test
  fun aNonsenseAspectRatioFallsBackToTheAreaInsteadOfCrashing() {
    val (w, h) = PreviewFit.containSize(393f, 465f, 0f)
    assertEquals(393f, w, 0.01f)
    assertEquals(393f, h, 0.01f)
    val (nanW, nanH) = PreviewFit.containSize(393f, 465f, Float.NaN)
    assertEquals(393f, nanW, 0.01f)
    assertEquals(393f, nanH, 0.01f)
  }

  // ---------------------------------------------------------------- clip FIT maths

  @Test
  fun aFullHdLandscapeClipExactlyFillsItsOwnSixteenByNineCanvas() {
    // The "normal" case: a 16:9 source in a 16:9 project canvas needs NO scaling at all. This is
    // the size the first clip must appear at; if the preview shrinks a 16:9 clip inside a 16:9
    // project, the canvas is being laid out wrong (that was the bug) because the fit maths is 1f.
    val (canvasW, canvasH) = PreviewFit.containSize(
      portraitArea.first, portraitArea.second, AspectRatio.RATIO_16_9.ratio
    )
    val scale = PreviewFit.fitScale(1920f, 1080f, canvasW, canvasH)
    // The fitted picture exactly fills the canvas on both axes: the clip appears at the natural
    // size of its own composition - no hidden zoom-out factor, no letterbox on a matching project.
    assertEquals(canvasW, 1920f * scale, 1e-3f)
    assertEquals(canvasH, 1080f * scale, 1e-3f)

    // The scale is only ever "natural" relative to the canvas; what must hold absolutely is that the
    // fitted picture never exceeds the canvas and always touches it on at least one axis.
    for ((w, h) in listOf(1920f to 1080f, 1280f to 720f, 3840f to 2160f)) {
      val s2 = PreviewFit.fitScale(w, h, canvasW, canvasH)
      assertTrue(w * s2 <= canvasW + 1e-3f)
      assertTrue(h * s2 <= canvasH + 1e-3f)
      assertTrue(
        Math.abs(w * s2 - canvasW) <= 1e-2f || Math.abs(h * s2 - canvasH) <= 1e-2f
      )
    }
  }

  @Test
  fun a720pAndA4kClipGetTheSameFitAsFullHdInASixteenByNineCanvas() {
    // 1280x720, 1920x1080 and 3840x2160 are the same 16:9 composition; the fitted size must not
    // depend on the source resolution (no per-video hardcoded scale). Compare the fitted BOX, which
    // is what the user sees, not the raw scale factor (that legitimately shrinks for a 4K source).
    val (canvasW, canvasH) = PreviewFit.containSize(393f, 465f, AspectRatio.RATIO_16_9.ratio)
    fun fitted(w: Float, h: Float) = PreviewFit.containSize(canvasW, canvasH, w / h)
    val hd = fitted(1920f, 1080f)
    val sd = fitted(1280f, 720f)
    val uhd = fitted(3840f, 2160f)
    assertEquals(hd.first, sd.first, 1e-3f)
    assertEquals(hd.second, sd.second, 1e-3f)
    assertEquals(hd.first, uhd.first, 1e-3f)
    assertEquals(hd.second, uhd.second, 1e-3f)
    // And that common box is the whole canvas, because the aspects match.
    assertEquals(canvasW, hd.first, 1e-2f)
    assertEquals(canvasH, hd.second, 1e-2f)
  }

  @Test
  fun aPortraitSourceInASixteenByNineProjectIsPillarboxedNotCropped() {
    val (canvasW, canvasH) = PreviewFit.containSize(393f, 465f, AspectRatio.RATIO_16_9.ratio)
    val scale = PreviewFit.fitScale(1080f, 1920f, canvasW, canvasH)
    val sourceAspect = 1080f / 1920f
    // The whole picture is inside the canvas: the scale is set by the height and leaves bars left
    // and right (pillarbox), so the drawn picture is narrower than, and as tall as, the canvas.
    assertEquals(canvasH / 1920f, scale, 1e-6f)
    assertTrue(1080f * scale <= canvasW + 1e-3f)
    assertTrue(scale <= 1f)
    assertEquals(sourceAspect, (1080 * scale) / (1920 * scale), 1e-6f)
  }

  @Test
  fun aRotatedLandscapeSourceUsesItsDisplayDimensions() {
    // A landscape-coded frame with 90/270 metadata is displayed portrait (swapped axes) - the case
    // phone cameras produce and the one that decides whether a clip letterboxes in a 9:16 project.
    assertEquals(1080 to 1920, PreviewFit.displaySize(1920, 1080, 90))
    assertEquals(1080 to 1920, PreviewFit.displaySize(1920, 1080, 270))
    assertEquals(1080f / 1920f, PreviewFit.displayAspect(1920, 1080, 90), 1e-6f)
    // No rotation, and 180 (which does not swap): the coded frame is the display frame.
    assertEquals(1920 to 1080, PreviewFit.displaySize(1920, 1080, 0))
    assertEquals(1920 to 1080, PreviewFit.displaySize(1920, 1080, 180))
    assertEquals(16f / 9f, PreviewFit.displayAspect(1920, 1080), 1e-6f)
  }

  @Test
  fun fitAxesPreservesAspectAndOnlyLettersTheLooseAxis() {
    // 16:9 picture in a 16:9 box: no bars at all.
    val (sx, sy) = PreviewFit.fitAxes(1920f, 1080f, 393f, 221.06f)
    assertEquals(1f, sx, 1e-4f)
    assertEquals(1f, sy, 1e-4f)
    // 4:5 picture in a 1:1 box: bars left/right.
    val (px, py) = PreviewFit.fitAxes(1080f, 1350f, 400f, 400f)
    assertEquals(1080f / 1350f, px, 1e-4f)
    assertEquals(1f, py, 1e-4f)
    // 16:9 picture in a 9:16 box: bars top/bottom.
    val (lx, ly) = PreviewFit.fitAxes(1920f, 1080f, 216f, 384f)
    assertEquals(1f, lx, 1e-4f)
    assertEquals((216f / 384f) / (1920f / 1080f), ly, 1e-4f)
  }

  @Test
  fun fitAxesIsIdentityForDegenerateInputs() {
    assertEquals(1f to 1f, PreviewFit.fitAxes(0f, 1080f, 393f, 221f))
    assertEquals(1f to 1f, PreviewFit.fitAxes(1920f, 0f, 393f, 221f))
    assertEquals(1f to 1f, PreviewFit.fitAxes(1920f, 1080f, 0f, 221f))
    assertEquals(1f to 1f, PreviewFit.fitAxes(1920f, 1080f, 393f, 0f))
  }

  @Test
  fun missingSourceDimensionsNeverProduceAnInvalidScale() {
    assertEquals(1f, PreviewFit.fitScale(0f, 0f, 393f, 221f), 0f)
    assertEquals(1f, PreviewFit.fitScale(1920f, 1080f, 0f, 0f), 0f)
  }

  @Test
  fun containCanvasKeepsPortraitSquareAndFourFiveProjectsAtTheirFullSize() {
    // Only the overflowing aspects were broken; the ones that already fit must not shrink.
    val cases = listOf(
      AspectRatio.RATIO_9_16 to (262f to 465f),
      AspectRatio.RATIO_4_5 to (372f to 465f)
    )
    for ((aspect, expected) in cases) {
      val (w, h) = PreviewFit.containSize(portraitArea.first, portraitArea.second, aspect.ratio)
      assertEquals("${aspect.label} width", expected.first, w, 1.0f)
      assertEquals("${aspect.label} height", expected.second, h, 1.0f)
    }
    // A 1:1 project is width-bound on a phone and must be square, filling the width.
    val (squareW, squareH) = PreviewFit.containSize(portraitArea.first, portraitArea.second, 1f)
    assertEquals(393f, squareW, 0.01f)
    assertEquals(squareW, squareH, 0.01f)
  }
}
