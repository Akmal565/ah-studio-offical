package com.example.engine.layers

import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.opengl.GLES20
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.domain.model.*
import com.example.engine.TimelineEngine
import com.example.engine.composition.CompositionRenderGraph
import com.example.engine.composition.graph.SharedCompositionGraph
import com.example.engine.composition.gpu.EglCore
import com.example.engine.composition.gpu.GpuCompositionRenderer
import com.example.engine.export.AsyncFramePipelineEngine
import com.example.engine.export.ProfessionalExportEngine
import com.example.engine.export.ExportConfig
import com.example.engine.export.TestMp4Factory
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/** Device-only: real preview GPU pixels versus decoded MP4 output, NOT an ordering-list mock. */
@RunWith(AndroidJUnit4::class)
class LayerOrderRenderParityTest {
  private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
  private val width = 320
  private val height = 240
  private val timeMs = 400L

  private fun decode(file: File): Bitmap {
    val retriever = MediaMetadataRetriever()
    try {
      retriever.setDataSource(file.absolutePath)
      return requireNotNull(retriever.getFrameAtTime(timeMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST))
    } finally {
      retriever.release()
    }
  }

  private fun preview(timeline: Timeline, useNative: Boolean = true): Bitmap {
    val egl = EglCore(flags = EglCore.FLAG_TRY_GLES3)
    val surface = egl.createOffscreenSurface(width, height)
    egl.makeCurrent(surface)
    val renderer = GpuCompositionRenderer(context)
    try {
      renderer.initGl()
      renderer.nativeCompositorEnabled = useNative
      val graph = SharedCompositionGraph.evaluate(timeline, timeMs)
      val frame = graph.composedFrame
      assertEquals(LayerOrdering.visualIds(timeline), frame.visualLayerOrder)
      val resolved = mutableMapOf<String, CompositionRenderGraph.ResolvedLayer>()
      for (sample in CompositionRenderGraph.layersOf(frame)) {
        val bitmap = if (sample.clip.isVideo) decode(File(sample.clip.uri))
          else requireNotNull(android.graphics.BitmapFactory.decodeFile(sample.clip.uri))
        try {
          val texture = renderer.uploadImageTexture(sample.clip.id, bitmap)
          resolved[sample.clip.id] = CompositionRenderGraph.ResolvedLayer(texture, false, null, bitmap.width, bitmap.height)
        } finally {
          bitmap.recycle()
        }
      }
      val assembled = CompositionRenderGraph.assemble(frame, resolved, { 0 }, drawTextAndStickers = true)
      val report = CompositionRenderGraph.present(renderer, assembled, width, height,
        VideoAdjustments(), FilterSettings(), ChromaKeySettings(), CompositionRenderGraph.FramePresentation.PREVIEW,
        canvasBackgroundColor = timeline.canvasBackgroundColor)
      assertFalse("preview compositor drew no picture", report.drewNothing)
      val bytes = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder())
      GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, bytes)
      assertEquals(GLES20.GL_NO_ERROR, GLES20.glGetError())
      val colors = IntArray(width * height)
      for (y in 0 until height) for (x in 0 until width) {
        val offset = ((height - 1 - y) * width + x) * 4
        colors[y * width + x] = Color.rgb(bytes.get(offset).toInt() and 255,
          bytes.get(offset + 1).toInt() and 255, bytes.get(offset + 2).toInt() and 255)
      }
      return Bitmap.createBitmap(colors, width, height, Bitmap.Config.ARGB_8888)
    } finally {
      renderer.release()
      egl.releaseSurface(surface)
      egl.release()
    }
  }

  @Test fun videoInFrontKeepsTheLowerShapeVisibleOutsideItsTransformedQuad() {
    val source = File(context.cacheDir, "layer-fit-${System.nanoTime()}.mp4")
    try {
      TestMp4Factory.write(source, videoMs = 1000, audioMs = null, picture = TestMp4Factory.Picture.GREEN_SCREEN)
      val clip = VideoClip(id = "movie", name = "Movie", uri = source.absolutePath, cropScale = 0.5f,
        durationMs = 1000, width = width, height = height)
      val shape = ShapeClip(id = "under", width = width.toFloat(), height = height.toFloat(),
        fillColor = 0xFF0000FF, strokeWidth = 0f)
      val timeline = LayerOrdering.move(Timeline(videoClips = listOf(clip), shapeClips = listOf(shape)), clip.id, 1)
      for (native in listOf(false, true)) {
        val picture = preview(timeline, useNative = native)
        try {
          assertTrue("missing lower layer", Color.blue(picture.getPixel(width / 8, height / 2)) > 200)
          assertTrue("missing movie", Color.green(picture.getPixel(width * 9 / 20, height / 2)) > 180)
        } finally { picture.recycle() }
      }
    } finally { source.delete() }
  }

  @Test fun hidingTheLastLayerExportsTheProjectCanvasNotTheLastPicture() {
    val source = Timeline(shapeClips = listOf(ShapeClip(id = "blue", fillColor = 0xFF0000FF, durationMs = 5_000)))
    val engine = TimelineEngine().apply { loadTimeline(source); toggleClipHide("blue") }
    val output = File(context.cacheDir, "hidden-stack-${System.nanoTime()}.mp4")
    try {
      runBlocking {
        ProfessionalExportEngine(context).export("Canvas", engine.timeline.value,
          ExportConfig(resolution = Resolution.RES_480P), output, requireAudio = false).getOrThrow()
      }
      val picture = decode(output)
      try {
        val pixel = picture.getPixel(picture.width / 2, picture.height / 2)
        assertTrue(Color.red(pixel) < 24 && Color.green(pixel) < 24 && Color.blue(pixel) < 24)
      } finally { picture.recycle() }
    } finally { output.delete() }
  }

  @Test fun mixedVisualStackReordersInPreviewAndEncodedVideo() {
    val dir = File(context.cacheDir, "layer-order-${System.nanoTime()}").apply { mkdirs() }
    try {
      // Static decoded source avoids timestamp-dependent motion when comparing pixels.
      val video = TestMp4Factory.write(File(dir, "source.mp4"), videoMs = 1000, audioMs = null,
        picture = TestMp4Factory.Picture.GREEN_SCREEN)
      val image = File(dir, "image.png")
      val red = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
      red.eraseColor(Color.RED)
      image.outputStream().use { red.compress(Bitmap.CompressFormat.PNG, 100, it) }
      red.recycle()
      val timeline = Timeline(
        aspectRatio = AspectRatio.RATIO_4_3,
        videoClips = listOf(VideoClip(id = "video", name = "Video", uri = video.absolutePath,
          durationMs = 1000, sourceEndMs = 1000, width = width, height = height, hasAudio = false)),
        overlayClips = listOf(VideoClip(id = "image", name = "Image", uri = image.absolutePath,
          isVideo = false, durationMs = 1000, sourceEndMs = 1000, width = width, height = height)),
        textClips = listOf(TextClip(id = "text1", text = "FIRST", durationMs = 1000),
          TextClip(id = "text2", text = "SECOND", durationMs = 1000, posY = -0.4f)),
        stickerClips = listOf(StickerClip(id = "sticker1", durationMs = 1000),
          StickerClip(id = "sticker2", durationMs = 1000, posX = 0.3f)),
        shapeClips = listOf(ShapeClip(id = "shape", durationMs = 1000, width = 320f,
          height = 240f, fillColor = 0xFF0000FF, strokeWidth = 0f))
      )
      val engine = TimelineEngine().apply { loadTimeline(timeline) }
      for (id in listOf("image", "shape", "text1", "sticker1", "video")) {
        val operations = listOf<Pair<String, (String) -> Boolean>>(
          "front" to engine::bringLayerToFront, "backward" to engine::sendLayerBackward,
          "forward" to engine::bringLayerForward, "back" to engine::sendLayerToBack
        )
        for ((operationName, operation) in operations) {
          assertTrue(operation(id))
          val arranged = engine.timeline.value
          val expected = preview(arranged)
          val output = File(dir, "$operationName-$id.mp4")
          runBlocking {
            AsyncFramePipelineEngine(context).export(arranged,
              ExportConfig(resolution = Resolution.RES_480P, frameRate = FrameRate.FPS_30),
              output, sizeOverride = width to height)
          }
          val actual = decode(output)
          try {
            assertEquals(width, actual.width)
            assertEquals(height, actual.height)
            var error = 0L
            var count = 0
            // Sample across the frame. Tolerate H.264 YUV conversion, not different stacking.
            for (y in 4 until height - 4 step 4) for (x in 4 until width - 4 step 4) {
              val a = actual.getPixel(x, y)
              val b = expected.getPixel(x, y)
              error += abs(Color.red(a) - Color.red(b)) + abs(Color.green(a) - Color.green(b)) +
                abs(Color.blue(a) - Color.blue(b))
              count += 3
            }
            assertTrue("$operationName $id: preview/export mean RGB error ${error.toDouble() / count}",
              error.toDouble() / count < 18.0)
            if (id == "shape" && operationName != "backward" && operationName != "back") {
              assertTrue(Color.blue(actual.getPixel(width / 2, height / 2)) > 200)
              assertTrue(Color.red(actual.getPixel(width / 2, height / 2)) < 40)
            }
          } finally {
            expected.recycle()
            actual.recycle()
          }
        }
      }
    } finally {
      dir.deleteRecursively()
    }
  }
}
