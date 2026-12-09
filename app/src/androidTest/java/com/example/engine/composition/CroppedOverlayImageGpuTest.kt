package com.example.engine.composition

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.opengl.GLES20
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.domain.model.CropCanvasMode
import com.example.domain.model.CropSettings
import com.example.domain.model.VideoClip
import com.example.engine.composition.gpu.EglCore
import com.example.engine.composition.gpu.GpuCompositionRenderer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Real GLES pixel regression for still-image overlays through the production compositor. */
@RunWith(AndroidJUnit4::class)
class CroppedOverlayImageGpuTest {
  private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
  private val width = 320
  private val height = 240

  @Test
  fun cropKeepsSourceTextureInsideWindowAndHidesEverythingOutsideTheOverlayFrame() {
    val egl = EglCore(flags = EglCore.FLAG_TRY_GLES3)
    val surface = egl.createOffscreenSurface(width, height)
    egl.makeCurrent(surface)
    val renderer = GpuCompositionRenderer(context)
    val source = Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888)
    for (y in 0 until source.height) {
      for (x in 0 until source.width) {
        source.setPixel(x, y, if (x < source.width / 2) Color.RED else Color.GREEN)
      }
    }

    try {
      renderer.initGl()
      renderer.nativeCompositorEnabled = true
      for (mode in listOf(CropCanvasMode.FIT, CropCanvasMode.FILL)) {
        val id = "crop-image-$mode"
        val clip = VideoClip(
          id = id,
          name = "Crop regression photo",
          uri = "file:///crop-regression.png",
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
        val texture = renderer.uploadImageTexture(id, source)
        val report = renderer.render(
          frame = frame,
          mainTextureId = 0,
          isMainOes = false,
          overlayTextures = mapOf(id to texture),
          overlayIsOes = mapOf(id to false),
          viewportWidth = width,
          viewportHeight = height,
          canvasBackgroundColor = 0xFF0000FFL
        )
        assertFalse("compositor produced no frame for $mode", report.drewNothing)
        assertFalse("cropped overlay must use the clip-aware Kotlin compositor", report.usedNativeCompositor)

        val pixels = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder())
        GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
        val glError = GLES20.glGetError()
        assertTrue("glReadPixels failed: 0x${Integer.toHexString(glError)}", glError == GLES20.GL_NO_ERROR)

        // The crop selects the red left half. The texture must not be black in that window.
        val inside = pixelAt(pixels, width / 2, height / 2)
        assertTrue("selected source pixels became black in $mode: $inside", inside.red > 200 && inside.green < 80 && inside.blue < 80)

        // In FIT mode, x=195 lies inside the original PIP but outside the selected half-window;
        // it must reveal the blue canvas rather than the unselected green source pixels. FILL
        // expands the selected half to cover the target, so this same point remains red.
        val insideFrameOutsideSelection = pixelAt(pixels, 195, height / 2)
        if (mode == CropCanvasMode.FIT) {
          assertTrue(
            "unselected image pixels filled the FIT letterbox in $mode: $insideFrameOutsideSelection",
            insideFrameOutsideSelection.blue > 200 && insideFrameOutsideSelection.red < 80 && insideFrameOutsideSelection.green < 80
          )
        } else {
          assertTrue(
            "FILL crop did not cover the output frame in $mode: $insideFrameOutsideSelection",
            insideFrameOutsideSelection.red > 200 && insideFrameOutsideSelection.green < 80 && insideFrameOutsideSelection.blue < 80
          )
        }

        // In FILL, the narrow crop becomes taller than the original PIP. At y=170 the selected
        // red source still exists, but the crop-free PIP frame must hide it and reveal the canvas.
        val outsideFrameOverSelectedSource = pixelAt(pixels, width / 2, 170)
        assertTrue(
          "selected source pixels escaped the original overlay frame in $mode: $outsideFrameOverSelectedSource",
          outsideFrameOverSelectedSource.blue > 200 && outsideFrameOverSelectedSource.red < 80 && outsideFrameOverSelectedSource.green < 80
        )

        // x=210 is beyond the original PIP too; no transformed image pixels should spill there.
        val outside = pixelAt(pixels, 210, height / 2)
        assertTrue("out-of-frame image pixels leaked in $mode: $outside", outside.blue > 200 && outside.red < 80 && outside.green < 80)
      }
    } finally {
      source.recycle()
      renderer.release()
      egl.releaseSurface(surface)
      egl.release()
    }
  }

  private data class Rgb(val red: Int, val green: Int, val blue: Int)

  private fun pixelAt(bytes: ByteBuffer, x: Int, yFromTop: Int): Rgb {
    val yFromBottom = height - 1 - yFromTop
    val offset = (yFromBottom * width + x) * 4
    return Rgb(
      bytes.get(offset).toInt() and 0xFF,
      bytes.get(offset + 1).toInt() and 0xFF,
      bytes.get(offset + 2).toInt() and 0xFF
    )
  }
}
