package com.example.captions

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.domain.model.FrameRate
import com.example.domain.model.Resolution
import com.example.domain.model.TextClip
import com.example.domain.model.Timeline
import com.example.domain.model.VideoClip
import com.example.domain.model.WordTiming
import com.example.engine.captions.CaptionStyleCatalog
import com.example.engine.export.AsyncFramePipelineEngine
import com.example.engine.export.ExportConfig
import com.example.engine.export.TestMp4Factory
import com.example.engine.text.TextLayerRenderer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.abs

/**
 * Real Android MediaCodec MP4 export vs Preview `TextLayerRenderer` frame comparison test:
 * Exports real `.mp4` videos through `AsyncFramePipelineEngine` -> `GpuCompositionRenderer`
 * and compares decoded H.264 output frames against Preview `Bitmap` renders at identical
 * timestamps for Karaoke active-word synchronization and Urdu Nastaliq RTL captions.
 */
@RunWith(AndroidJUnit4::class)
class AutoCaptionsPreviewExportInstrumentedTest {

  private lateinit var tempDir: File
  private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
  private val exportSize = 640 to 360
  private val exportConfig = ExportConfig(resolution = Resolution.RES_480P, frameRate = FrameRate.FPS_30)

  @Before
  fun setUp() {
    tempDir = File(context.cacheDir, "captions-preview-export-${System.nanoTime()}").apply { mkdirs() }
  }

  @After
  fun tearDown() {
    runCatching { tempDir.deleteRecursively() }
  }

  private fun renderPreviewBitmap(clip: TextClip, posMs: Long): Bitmap {
    val bmp = Bitmap.createBitmap(exportSize.first, exportSize.second, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    canvas.drawColor(Color.BLACK)
    TextLayerRenderer.draw(canvas, clip, posMs, exportSize.first, exportSize.second, context)
    return bmp
  }

  private fun decodeExportFrame(mp4File: File, timeUs: Long): Bitmap {
    val retriever = MediaMetadataRetriever()
    try {
      retriever.setDataSource(mp4File.absolutePath)
      val frame = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
      assertTrue("Expected decoded MP4 frame at ${timeUs}us", frame != null)
      return frame!!
    } finally {
      runCatching { retriever.release() }
    }
  }

  private fun countYellowHighlightPixels(bmp: Bitmap, xStartFrac: Float = 0f, xEndFrac: Float = 1f): Int {
    val w = bmp.width
    val h = bmp.height
    val pixels = IntArray(w * h)
    bmp.getPixels(pixels, 0, w, 0, 0, w, h)
    val x0 = (w * xStartFrac).toInt().coerceIn(0, w - 1)
    val x1 = (w * xEndFrac).toInt().coerceIn(x0 + 1, w)
    var count = 0
    for (y in 0 until h) {
      for (x in x0 until x1) {
        val p = pixels[y * w + x]
        val r = Color.red(p)
        val g = Color.green(p)
        val b = Color.blue(p)
        if (r > 180 && g > 150 && b < 110) count++
      }
    }
    return count
  }

  private fun normalizedMae(a: Bitmap, b: Bitmap): Double {
    val w = a.width
    val h = a.height
    val pa = IntArray(w * h)
    val pb = IntArray(w * h)
    a.getPixels(pa, 0, w, 0, 0, w, h)
    b.getPixels(pb, 0, w, 0, 0, w, h)
    var diffSum = 0L
    for (i in pa.indices) {
      diffSum += abs(Color.red(pa[i]) - Color.red(pb[i]))
      diffSum += abs(Color.green(pa[i]) - Color.green(pb[i]))
      diffSum += abs(Color.blue(pa[i]) - Color.blue(pb[i]))
    }
    return diffSum.toDouble() / (pa.size * 3.0 * 255.0)
  }

  @Test
  fun realMp4ExportMatchesPreviewFramesForKaraokeWordSyncAndUrduNastaliqRtl() {
    val durationMs = 1_800L
    val srcMp4 = File(tempDir, "black_bg.mp4")
    TestMp4Factory.write(srcMp4, videoMs = durationMs, audioMs = durationMs, picture = TestMp4Factory.Picture.DARK_NIGHT)

    val baseVideo = VideoClip(
      id = "v_bg",
      uri = Uri.fromFile(srcMp4).toString(),
      name = srcMp4.name,
      timelineStartMs = 0L,
      durationMs = durationMs,
      sourceStartMs = 0L,
      sourceEndMs = durationMs,
      sourceTotalDurationMs = durationMs,
      width = TestMp4Factory.W,
      height = TestMp4Factory.H,
      frameRate = TestMp4Factory.FPS.toFloat(),
      hasAudio = true
    )

    val karaokePreset = checkNotNull(CaptionStyleCatalog.findById("preset_karaoke_fill"))
    val nastaliqPreset = checkNotNull(CaptionStyleCatalog.findById("preset_urdu_nastaliq"))

    val urduKaraokeClip = karaokePreset.applyTo(
      nastaliqPreset.applyTo(
        TextClip(
          id = "cap_ur_karaoke",
          text = "آج کی ویڈیو",
          timelineStartMs = 0L,
          durationMs = durationMs,
          posY = 0.0f,
          highlightColor = 0xFFFFD600L,
          textColor = 0xFFFFFFFFL,
          words = listOf(
            WordTiming("آج", 0L, 600L),
            WordTiming("کی", 600L, 600L),
            WordTiming("ویڈیو", 1_200L, 600L)
          )
        )
      )
    ).copy(fontFamily = "Noto Nastaliq Urdu", subtitleStyle = "Karaoke", highlightColor = 0xFFFFD600L)

    val outMp4 = File(tempDir, "exported_urdu_karaoke.mp4")
    runBlocking {
      AsyncFramePipelineEngine(context).export(
        Timeline(videoClips = listOf(baseVideo), textClips = listOf(urduKaraokeClip)),
        exportConfig,
        outMp4,
        sizeOverride = exportSize
      )
    }
    assertTrue("Exported MP4 must exist and be non-empty", outMp4.isFile && outMp4.length() > 1024L)

    // Compare Preview vs Exported MP4 frames at identical timestamps across all 3 Urdu words!
    // The first sample sits AFTER the Karaoke preset's 500 ms Fade entrance (alpha reaches 1.0
    // at 500 ms) but still INSIDE word 0 (0..600 ms) - inside the entrance the highlight is
    // blended with the dark background and no pure-highlight pixel exists yet, which is the
    // animation working, not the karaoke fill failing.
    val sampleTimestampsMs = listOf(560L, 850L, 1_450L)
    val exportYellowCounts = ArrayList<Int>()
    for (tsMs in sampleTimestampsMs) {
      val previewBmp = renderPreviewBitmap(urduKaraokeClip, tsMs)
      val exportBmp = decodeExportFrame(outMp4, tsMs * 1000L)
      val mae = normalizedMae(previewBmp, exportBmp)
      assertTrue("Preview vs MP4 Export frame MAE at ${tsMs}ms must be < 0.08 (got $mae)", mae < 0.08)
      exportYellowCounts += countYellowHighlightPixels(exportBmp)
    }

    // Karaoke active-word sweep must progressively fill more yellow pixels as words 0 -> 1 -> 2 are spoken,
    // and at word 0 ("آج") RTL Urdu must highlight the RIGHT half before the LEFT half!
    assertTrue(
      "Karaoke highlight pixels must grow monotonically across spoken words: $exportYellowCounts",
      exportYellowCounts[0] > 20 &&
        exportYellowCounts[1] > exportYellowCounts[0] &&
        exportYellowCounts[2] > exportYellowCounts[1]
    )
    val firstWordExportBmp = decodeExportFrame(outMp4, 560_000L)
    val rightHalfYellow = countYellowHighlightPixels(firstWordExportBmp, 0.50f, 0.95f)
    val leftHalfYellow = countYellowHighlightPixels(firstWordExportBmp, 0.05f, 0.50f)
    assertTrue(
      "RTL Urdu Nastaliq first word 'آج' must light up on the RIGHT side first (right=$rightHalfYellow, left=$leftHalfYellow)",
      rightHalfYellow > leftHalfYellow
    )
  }
}
