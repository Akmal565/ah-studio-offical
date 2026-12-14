package com.example.engine.export

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.domain.model.AspectRatio
import com.example.domain.model.ChromaKeySettings
import com.example.domain.model.FrameRate
import com.example.domain.model.Resolution
import com.example.domain.model.Timeline
import com.example.domain.model.VideoClip
import com.example.engine.composition.ChromaKeyResolver
import com.example.engine.effects.AndroidTestContextHolder
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs

/** Device integration/export regressions that inspect decoded MP4 pixels past the old 3s cutoff. */
@RunWith(AndroidJUnit4::class)
class ChromaBackgroundFullDurationInstrumentedTest {
  private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
  private lateinit var dir: File
  private val sourceDir get() = File(dir, "sources")

  @Before
  fun setUp() {
    AndroidTestContextHolder.context = context
    dir = File(context.cacheDir, "chroma-full-duration-${System.nanoTime()}").also { it.mkdirs() }
    sourceDir.mkdirs()
  }

  @After
  fun tearDown() {
    runCatching { dir.deleteRecursively() }
  }

  private fun source(name: String, durationMs: Long, picture: TestMp4Factory.Picture): File =
    TestMp4Factory.write(File(sourceDir, name), videoMs = durationMs, audioMs = null, picture = picture)

  private fun image(name: String, color: Int): File {
    val file = File(sourceDir, name)
    val bitmap = Bitmap.createBitmap(720, 1280, Bitmap.Config.ARGB_8888)
    Canvas(bitmap).drawColor(color)
    FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    bitmap.recycle()
    return file
  }

  private fun clip(id: String, file: File, durationMs: Long, chroma: ChromaKeySettings? = null) = VideoClip(
    id = id,
    uri = Uri.fromFile(file).toString(),
    name = file.name,
    isVideo = true,
    timelineStartMs = 0L,
    durationMs = durationMs,
    sourceStartMs = 0L,
    sourceEndMs = durationMs,
    sourceTotalDurationMs = durationMs,
    width = TestMp4Factory.W,
    height = TestMp4Factory.H,
    frameRate = TestMp4Factory.FPS.toFloat(),
    hasAudio = false,
    chromaKey = chroma
  )

  private fun export(timeline: Timeline, outputName: String): File {
    val output = File(dir, outputName)
    runBlocking {
      AsyncFramePipelineEngine(context).export(
        timeline,
        ExportConfig(resolution = Resolution.RES_720P, frameRate = FrameRate.FPS_30),
        output
      )
    }
    assertTrue("export output missing: $outputName", output.exists() && output.length() > 0L)
    return output
  }

  private fun assertFrameHasRedBackground(file: File, atMs: Long) {
    val retriever = MediaMetadataRetriever()
    val frame = try {
      retriever.setDataSource(file.absolutePath)
      retriever.getFrameAtTime(atMs * 1_000L, MediaMetadataRetriever.OPTION_CLOSEST)
    } finally {
      retriever.release()
    } ?: throw AssertionError("No exported frame at ${atMs}ms")

    try {
      // TestMp4Factory.GREEN_SCREEN places the green keyed field on the left and the magenta
      // subject on the right. Test well inside each region, away from the key edge and codec bleed.
      val background = meanRgb(frame, 0.05f, 0.42f, 0.25f, 0.75f)
      val subject = meanRgb(frame, 0.58f, 0.95f, 0.25f, 0.75f)
      assertTrue("background vanished/turned black at ${atMs}ms: ${background.contentToString()}",
        background[0] > 0.42f && background[1] < 0.35f && background[2] < 0.35f)
      assertTrue("keyed foreground subject disappeared at ${atMs}ms: ${subject.contentToString()}",
        subject[0] + subject[1] + subject[2] > 0.55f)
    } finally {
      frame.recycle()
    }
  }

  private fun assertFrameHasVisibleVideoBackground(file: File, atMs: Long): FloatArray {
    val retriever = MediaMetadataRetriever()
    val frame = try {
      retriever.setDataSource(file.absolutePath)
      retriever.getFrameAtTime(atMs * 1_000L, MediaMetadataRetriever.OPTION_CLOSEST)
    } finally {
      retriever.release()
    } ?: throw AssertionError("No exported frame at ${atMs}ms")
    try {
      val background = meanRgb(frame, 0.05f, 0.42f, 0.25f, 0.75f)
      val subject = meanRgb(frame, 0.58f, 0.95f, 0.25f, 0.75f)
      assertTrue("video background is black/missing at ${atMs}ms: ${background.contentToString()}",
        background.sum() > 0.25f)
      assertTrue("keyed subject disappeared at ${atMs}ms: ${subject.contentToString()}",
        subject.sum() > 0.55f)
      return background.copyOf()
    } finally {
      frame.recycle()
    }
  }

  private fun meanRgb(bitmap: Bitmap, x0f: Float, x1f: Float, y0f: Float, y1f: Float): FloatArray {
    val w = bitmap.width
    val h = bitmap.height
    val pixels = IntArray(w * h)
    bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
    val x0 = (w * x0f).toInt().coerceIn(0, w - 1)
    val x1 = (w * x1f).toInt().coerceIn(x0 + 1, w)
    val y0 = (h * y0f).toInt().coerceIn(0, h - 1)
    val y1 = (h * y1f).toInt().coerceIn(y0 + 1, h)
    val sums = FloatArray(3)
    var count = 0
    for (y in y0 until y1) for (x in x0 until x1) {
      val pixel = pixels[y * w + x]
      sums[0] += Color.red(pixel) / 255f
      sums[1] += Color.green(pixel) / 255f
      sums[2] += Color.blue(pixel) / 255f
      count++
    }
    val n = count.coerceAtLeast(1).toFloat()
    return FloatArray(3) { sums[it] / n }
  }

  @Test
  fun chromaKey_image_background_continues_after_three_seconds_through_export() {
    val foreground = source("five-second-green-screen.mp4", 5_000L, TestMp4Factory.Picture.GREEN_SCREEN)
    val redBackground = image("red-background.png", Color.rgb(220, 25, 25))
    val settings = ChromaKeySettings(
      enabled = true,
      backgroundType = ChromaKeyResolver.BACKGROUND_IMAGE,
      backgroundUri = Uri.fromFile(redBackground).toString()
    )
    val out = export(
      Timeline(
        videoClips = listOf(clip("keyed-image", foreground, 5_000L, settings)),
        aspectRatio = AspectRatio.RATIO_9_16
      ),
      "five-second-image-background.mp4"
    )
    // Sample before and well after the historical 3s cutoff, including near the final frame.
    listOf(500L, 3_200L, 4_500L, 4_900L).forEach { assertFrameHasRedBackground(out, it) }
  }

  @Test
  fun chromaKey_short_video_background_loops_or_holds_after_its_end() {
    val foreground = source("five-second-green-screen-video-bg.mp4", 5_000L, TestMp4Factory.Picture.GREEN_SCREEN)
    val shortBackground = source("two-second-moving-bg.mp4", 2_000L, TestMp4Factory.Picture.COLORFUL)
    val settings = ChromaKeySettings(
      enabled = true,
      backgroundType = ChromaKeyResolver.BACKGROUND_VIDEO,
      backgroundUri = Uri.fromFile(shortBackground).toString()
    )
    val out = export(
      Timeline(
        videoClips = listOf(clip("keyed-video", foreground, 5_000L, settings)),
        aspectRatio = AspectRatio.RATIO_9_16
      ),
      "five-second-looped-video-background.mp4"
    )
    // The background is shorter than its foreground; every late sample must still show a decoded
    // picture (looped by source time, or held at the last good frame if a codec reaches EOS).
    val afterThreeSeconds = assertFrameHasVisibleVideoBackground(out, 3_200L)
    val laterLoopFrame = assertFrameHasVisibleVideoBackground(out, 4_000L)
    assertFrameHasVisibleVideoBackground(out, 4_900L)
    val frameDifference = (0..2).fold(0f) { total, channel ->
      total + abs(afterThreeSeconds[channel] - laterLoopFrame[channel])
    }
    assertTrue(
      "video background should continue updating across looped playback, RGB delta=$frameDifference",
      frameDifference > 0.04f
    )
  }
}
