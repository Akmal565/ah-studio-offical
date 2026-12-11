package com.example.engine.crop

import com.example.domain.model.CropCanvasMode
import com.example.domain.model.CropGeometry
import com.example.domain.model.CropPreset
import com.example.domain.model.CropSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CropRenderTransformTest {

  @Test
  fun fullFrameDoesNotAddAPlacementTransform() {
    assertNull(
      CropRenderTransformResolver.resolve(
        crop = CropSettings(),
        baseHalfWidthPx = 800f,
        baseHalfHeightPx = 450f,
        targetHalfWidthPx = 300f,
        targetHalfHeightPx = 500f
      )
    )
  }

  @Test
  fun centeredHalfFrameCropScalesItsSelectedWindowToTheCanvas() {
    val transform = CropRenderTransformResolver.resolve(
      crop = CropSettings(left = 0.25f, top = 0.25f, right = 0.25f, bottom = 0.25f),
      baseHalfWidthPx = 800f,
      baseHalfHeightPx = 450f,
      targetHalfWidthPx = 800f,
      targetHalfHeightPx = 450f
    )!!

    assertEquals(2f, transform.zoom, 1e-4f)
    assertEquals(0f, transform.translationX, 1e-4f)
    assertEquals(0f, transform.translationY, 1e-4f)
  }

  @Test
  fun offCenterCropMovesThePictureOppositeTheSelectedWindow() {
    val transform = CropRenderTransformResolver.resolve(
      crop = CropSettings(left = 0.2f),
      baseHalfWidthPx = 500f,
      baseHalfHeightPx = 300f,
      currentHalfWidthPx = 500f,
      currentHalfHeightPx = 300f,
      targetHalfWidthPx = 400f,
      targetHalfHeightPx = 300f
    )!!

    assertTrue("A window inset on the left must move the picture left", transform.translationX < 0f)
    assertEquals(-100f, transform.translationX, 1e-3f)
    assertEquals(0f, transform.translationY, 1e-3f)
  }

  @Test
  fun offCenterCropTranslationTracksCropRotationAndMirror() {
    val rotated = CropRenderTransformResolver.resolve(
      crop = CropSettings(left = 0.2f, rotationDegrees = 45f),
      baseHalfWidthPx = 500f,
      baseHalfHeightPx = 300f,
      currentHalfWidthPx = 500f,
      currentHalfHeightPx = 300f,
      targetHalfWidthPx = 500f,
      targetHalfHeightPx = 300f
    )!!
    val expected = -100f * kotlin.math.sqrt(0.5f)
    assertEquals(expected, rotated.translationX, 1e-3f)
    assertEquals(expected, rotated.translationY, 1e-3f)

    val mirrored = CropRenderTransformResolver.resolve(
      crop = CropSettings(left = 0.2f, flipHorizontal = true),
      baseHalfWidthPx = 500f,
      baseHalfHeightPx = 300f,
      currentHalfWidthPx = 500f,
      currentHalfHeightPx = 300f,
      targetHalfWidthPx = 500f,
      targetHalfHeightPx = 300f
    )!!
    assertEquals("mirror must keep the selected source centre at the target centre", 100f, mirrored.translationX, 1e-3f)
    assertEquals(0f, mirrored.translationY, 1e-3f)
  }

  @Test
  fun fitAndFillChooseOppositeCoverRulesForDifferentAspectRatios() {
    val crop = CropSettings(left = 0.25f, right = 0.25f, top = 0.25f, bottom = 0.25f)
    val fit = CropRenderTransformResolver.resolve(
      crop.copy(canvasMode = CropCanvasMode.FIT), 800f, 450f,
      targetHalfWidthPx = 225f, targetHalfHeightPx = 400f
    )!!
    val fill = CropRenderTransformResolver.resolve(
      crop.copy(canvasMode = CropCanvasMode.FILL), 800f, 450f,
      targetHalfWidthPx = 225f, targetHalfHeightPx = 400f
    )!!

    assertEquals(0.5625f, fit.zoom, 1e-4f)
    assertEquals(1.7777778f, fill.zoom, 1e-4f)
    assertTrue(fill.zoom > fit.zoom)
  }

  @Test
  fun pinchKeepsTheSourcePointUnderItsFocalPoint() {
    val crop = CropEditGeometry.pinch(
      crop = CropSettings(),
      zoom = 2f,
      panXWindowFraction = 0f,
      panYWindowFraction = 0f,
      focusXInWindow = 0.3f,
      focusYInWindow = 0.7f,
      frameWidth = 1920f,
      frameHeight = 1080f
    )

    assertEquals(0.5f, crop.widthFraction, 1e-4f)
    assertEquals(0.5f, crop.heightFraction, 1e-4f)
    assertEquals(0.3f, crop.left + crop.widthFraction * 0.3f, 1e-4f)
    assertEquals(0.7f, crop.top + crop.heightFraction * 0.7f, 1e-4f)
    assertTrue(CropEditGeometry.hasUsableWindow(crop))
  }

  @Test
  fun movingAWindowClampsAtSourceEdgesAndRetainsItsSize() {
    val starting = CropSettings(left = 0.2f, top = 0.1f, right = 0.2f, bottom = 0.1f)
    val moved = CropEditGeometry.drag(
      crop = starting,
      handle = CropHandle.MOVE,
      deltaX = 1f,
      deltaY = -1f,
      frameWidth = 1920f,
      frameHeight = 1080f
    )

    assertEquals(0.6f, moved.widthFraction, 1e-4f)
    assertEquals(0.8f, moved.heightFraction, 1e-4f)
    assertEquals(0.4f, moved.left, 1e-4f)
    assertEquals(0f, moved.top, 1e-4f)
  }

  @Test
  fun applyingPresetPreservesCropOnlyFlipsAndCanvasMode() {
    val original = CropSettings(
      left = 0.1f,
      top = 0.2f,
      flipHorizontal = true,
      flipVertical = true,
      canvasMode = CropCanvasMode.FILL
    )
    val next = CropGeometry.applyPreset(
      original,
      frameWidth = 1920f,
      frameHeight = 1080f,
      preset = CropPreset.RATIO_1_1,
      deviceScreenAspect = null
    )

    assertTrue(next.flipHorizontal)
    assertTrue(next.flipVertical)
    assertEquals(CropCanvasMode.FILL, next.canvasMode)
    assertFalse(next.isFullFrame)
  }
}
