package com.example.engine.composition

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import com.example.domain.model.CropCanvasMode
import com.example.domain.model.CropSettings
import com.example.domain.model.VideoClip
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode

// Every assertion here reads pixels back out of a Bitmap that renderFrame drew into, so the test
// must run with Robolectric's NATIVE graphics. In the default LEGACY mode Canvas.drawColor /
// drawBitmap / clipPath are shadow no-ops, the output bitmap stays transparent and both tests
// fail with "expected:<-65536> but was:<0>" even though the renderer is correct - which is exactly
// how this suite looked from the moment it landed (main could not compile, so it never ran).
// Same annotation the other pixel-asserting canvas suites in this repo already carry.
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OverlayCropCanvasRenderTest {

  @Test
  fun croppedMainStillDoesNotRevealUnselectedPixelsInFitLetterbox() {
    val renderer = VideoCompositionEngine(RuntimeEnvironment.getApplication())
    val source = Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888)
    for (y in 0 until source.height) {
      for (x in 0 until source.width) {
        source.setPixel(x, y, if (x < source.width / 2) Color.RED else Color.GREEN)
      }
    }
    val clip = VideoClip(
      id = "main-photo",
      name = "Main photo",
      uri = "file:///main-photo.png",
      isVideo = false,
      durationMs = 1_000L,
      sourceEndMs = 1_000L,
      width = source.width,
      height = source.height,
      crop = CropSettings(left = 0f, right = 0.5f, canvasMode = CropCanvasMode.FIT)
    )
    val frame = ComposedFrame(
      timelinePosMs = 0L,
      activeClip = clip,
      clipSourcePosMs = 0L,
      activeOverlays = emptyList(),
      activeTexts = emptyList(),
      activeStickers = emptyList(),
      activeTransition = null,
      colorMatrix = ColorMatrix(),
      colorFilter = ColorMatrixColorFilter(ColorMatrix())
    )
    val output = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888)
    try {
      renderer.renderFrame(Canvas(output), frame, source, emptyMap(), output.width, output.height)
      assertEquals("selected main crop became black", Color.RED, output.getPixel(160, 120))
      assertEquals("unselected source pixels filled the FIT letterbox", Color.BLACK, output.getPixel(260, 120))
    } finally {
      output.recycle()
      source.recycle()
    }
  }

  @Test
  fun croppedStillOverlayShowsSelectedSourcePixelsAndHidesPixelsOutsideItsFrame() {
    val renderer = VideoCompositionEngine(RuntimeEnvironment.getApplication())
    val source = Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888)
    for (y in 0 until source.height) {
      for (x in 0 until source.width) {
        source.setPixel(x, y, if (x < source.width / 2) Color.RED else Color.GREEN)
      }
    }

    try {
      for (mode in listOf(CropCanvasMode.FIT, CropCanvasMode.FILL)) {
        val clip = VideoClip(
          id = "photo-$mode",
          name = "Photo",
          uri = "file:///photo.png",
          isVideo = false,
          durationMs = 1_000L,
          sourceEndMs = 1_000L,
          width = source.width,
          height = source.height,
          cropScale = 1f,
          crop = CropSettings(left = 0f, right = 0.5f, canvasMode = mode)
        )
        val overlay = ComposedOverlay(
          clip = clip,
          sourcePosMs = 0L,
          posX = 0f,
          posY = 0f,
          scaleX = 0.5f,
          scaleY = 0.5f,
          rotation = 0f,
          opacity = 1f,
          blendMode = "normal"
        )
        val frame = ComposedFrame(
          timelinePosMs = 0L,
          activeClip = null,
          clipSourcePosMs = 0L,
          activeOverlays = listOf(overlay),
          activeTexts = emptyList(),
          activeStickers = emptyList(),
          activeTransition = null,
          colorMatrix = ColorMatrix(),
          colorFilter = ColorMatrixColorFilter(ColorMatrix())
        )
        val output = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888)
        try {
          renderer.renderFrame(
            canvas = Canvas(output),
            frame = frame,
            mainBitmap = null,
            overlayBitmaps = mapOf(clip.id to source),
            canvasWidth = output.width,
            canvasHeight = output.height
          )

          assertEquals("selected crop area lost the source texture in $mode", Color.RED, output.getPixel(160, 120))
          val outsideSelectionInsideFrame = output.getPixel(195, 120)
          if (mode == CropCanvasMode.FIT) {
            assertEquals("unselected pixels filled the FIT letterbox", Color.BLACK, outsideSelectionInsideFrame)
          } else {
            assertEquals("FILL crop did not cover the output frame", Color.RED, outsideSelectionInsideFrame)
          }
          assertEquals("out-of-crop source pixels leaked beyond the overlay in $mode", Color.BLACK, output.getPixel(210, 120))
          assertEquals("selected FILL pixels escaped the original overlay frame in $mode", Color.BLACK, output.getPixel(160, 170))
        } finally {
          output.recycle()
        }
      }
    } finally {
      source.recycle()
    }
  }
}
