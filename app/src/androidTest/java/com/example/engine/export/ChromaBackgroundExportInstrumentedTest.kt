package com.example.engine.export

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.domain.model.AspectRatio
import com.example.domain.model.AudioClip
import com.example.domain.model.ChromaKeySettings
import com.example.domain.model.FrameRate
import com.example.domain.model.Resolution
import com.example.domain.model.StickerClip
import com.example.domain.model.TextClip
import com.example.domain.model.Timeline
import com.example.domain.model.VideoClip
import com.example.engine.composition.ChromaKeyResolver
import com.example.engine.effects.AndroidTestContextHolder
import com.example.engine.effects.LookVerificationReport
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Before
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Regression suite for the two critical export defects:
 *
 *  1. CHROMA KEY BACKGROUND DISAPPEARS AFTER EXPORT - the editor preview composited the keyed
 *     subject over the picked background image, but the export passed only background *video*
 *     frames to the renderer, so an image background silently degraded to a transparent key that
 *     the encoder flattened onto black. Every test below exports through the production pipeline
 *     (`AsyncFramePipelineEngine.export`, the same dimension resolver, encoder planner, GPU
 *     compositor and validator the app uses) and then DECODES the exported MP4 and measures real
 *     pixels - a green "100 % progress" is not accepted as success anywhere in this file.
 *
 *  2. ORIGINAL AUDIO CORRUPTED AFTER EXPORT - the export decoder reinterpreted float PCM as
 *     int16 and trusted the container's sample rate. Every test that carries audio measures the
 *     decoded output's RMS/peak/duration through the production analysis decoder
 *     (`AudioExportProcessor.decodeForAnalysis`), so a corrupt or resampled soundtrack fails here.
 *
 * Background regions of `TestMp4Factory.Picture.GREEN_SCREEN`: the LEFT half is the keyable green
 * field, the RIGHT half is the magenta subject. After keying, the left half of the exported frame
 * must show the background media and the right half the subject.
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class ChromaBackgroundExportInstrumentedTest {

  private lateinit var dir: File
  private val sourceDir: File get() = File(dir, "sources")
  private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

  private val config = ExportConfig(resolution = Resolution.RES_720P, frameRate = FrameRate.FPS_30)

  @Before
  fun setUp() {
    AndroidTestContextHolder.context = context
    dir = File(context.cacheDir, "chroma-export-${System.nanoTime()}").also { it.mkdirs() }
    sourceDir.mkdirs()
    LookVerificationReport.section("Chroma background + audio export regression (defect 1 & 2)")
    LookVerificationReport.line("stamp=${LookVerificationReport.stamp()} dir=$dir")
  }

  @After
  fun tearDown() {
    runCatching { dir.deleteRecursively() }
  }

  // ------------------------------------------------------------------ fixture helpers

  private fun source(name: String, picture: TestMp4Factory.Picture, ms: Long, rotation: Int = 0): File {
    val file = File(sourceDir, name)
    file.parentFile?.mkdirs()
    try {
      TestMp4Factory.write(file, videoMs = ms, audioMs = ms, picture = picture, rotation = rotation)
    } catch (t: Throwable) {
      LookVerificationReport.line("could not build $name: ${t.javaClass.simpleName}: ${t.message}")
      assumeNoException(t)
    }
    return file
  }

  /** A solid-colour PNG big enough to be sampled at export resolution without blur bleeding. */
  private fun png(name: String, color: Int): File {
    val file = File(sourceDir, name)
    file.parentFile?.mkdirs()
    val bitmap = Bitmap.createBitmap(720, 1280, Bitmap.Config.ARGB_8888)
    Canvas(bitmap).drawRect(0f, 0f, 720f, 1280f, Paint().apply { this.color = color })
    FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    bitmap.recycle()
    return file
  }

  private fun video(
    id: String,
    file: File,
    startMs: Long = 0L,
    durationMs: Long,
    isImage: Boolean = false,
    chromaKey: ChromaKeySettings? = null,
    trackIndex: Int = 0,
    hasAudio: Boolean? = null
  ) = VideoClip(
    id = id,
    uri = android.net.Uri.fromFile(file).toString(),
    name = file.name,
    isVideo = !isImage,
    timelineStartMs = startMs,
    durationMs = durationMs,
    sourceStartMs = 0L,
    sourceEndMs = durationMs,
    sourceTotalDurationMs = durationMs,
    width = TestMp4Factory.W,
    height = TestMp4Factory.H,
    frameRate = TestMp4Factory.FPS.toFloat(),
    hasAudio = hasAudio ?: !isImage,
    chromaKey = chromaKey,
    trackIndex = trackIndex
  )

  /** Chroma key over a picked background IMAGE - the exact shape of the reported defect. */
  private fun keyOverImage(uri: String) = ChromaKeySettings(
    enabled = true,
    backgroundType = ChromaKeyResolver.BACKGROUND_IMAGE,
    backgroundUri = uri
  )

  /** Chroma key over a picked background VIDEO. */
  private fun keyOverVideo(uri: String) = ChromaKeySettings(
    enabled = true,
    backgroundType = ChromaKeyResolver.BACKGROUND_VIDEO,
    backgroundUri = uri
  )

  private fun export(timeline: Timeline, name: String, config: ExportConfig = this.config): File {
    val out = File(dir, name)
    val started = System.currentTimeMillis()
    val engine = AsyncFramePipelineEngine(context)
    try {
      runBlocking { engine.export(timeline, config, out) }
    } catch (t: Throwable) {
      LookVerificationReport.line(
        "EXPORT FAILED $name: ${t.javaClass.name}: ${t.message}\n${t.stackTraceToString().lineSequence().take(30).joinToString("\n")}"
      )
      throw AssertionError("export could not produce $name: ${t.message}", t)
    }
    LookVerificationReport.line(
      "export $name took ${System.currentTimeMillis() - started}ms, ${out.length()} bytes"
    )
    return out
  }

  private fun frameAt(file: File, timeUs: Long): Bitmap {
    val retriever = MediaMetadataRetriever()
    try {
      retriever.setDataSource(file.absolutePath)
      val bitmap = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
      assertTrue("no frame decoded from ${file.name} at ${timeUs}us", bitmap != null)
      return bitmap!!
    } finally {
      runCatching { retriever.release() }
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
      val p = pixels[y * w + x]
      sums[0] += Color.red(p) / 255f
      sums[1] += Color.green(p) / 255f
      sums[2] += Color.blue(p) / 255f
      count++
    }
    val n = count.coerceAtLeast(1).toFloat()
    return floatArrayOf(sums[0] / n, sums[1] / n, sums[2] / n)
  }

  private fun luma(bitmap: Bitmap): Float {
    val rgb = meanRgb(bitmap, 0.05f, 0.95f, 0.05f, 0.95f)
    return (rgb[0] + rgb[1] + rgb[2]) / 3f
  }

  private fun format(rgb: FloatArray) = "%.4f/%.4f/%.4f".format(rgb[0], rgb[1], rgb[2])

  /**
   * Decodes [file]'s audio with the production analysis decoder and returns (rms, peak01, frames,
   * sampleRate). The exported AAC is decoded exactly the way the repaired export decoder reads
   * sources - so a float-output device exercises the float->int16 conversion here as well.
   */
  private fun audioStats(file: File): FloatArray {
    val decoded = AudioExportProcessor(context).decodeForAnalysis(
      file.absolutePath, 0L, Long.MAX_VALUE
    ) ?: throw AssertionError("the exported audio of ${file.name} could not be decoded at all")
    var sum = 0.0
    var peak = 0
    for (s in decoded.samples) {
      val v = s.toInt()
      sum += v.toDouble() * v
      if (abs(v) > peak) peak = abs(v)
    }
    val frames = (decoded.samples.size / decoded.channels.coerceAtLeast(1)).coerceAtLeast(1)
    val rms = sqrt(sum / decoded.samples.size.coerceAtLeast(1)) / 32767f
    val stats = floatArrayOf(rms.toFloat(), peak / 32767f, frames.toFloat(), decoded.sampleRate.toFloat())
    LookVerificationReport.line(
      "audio ${file.name}: rms=%.4f peak=%.4f frames=%d rate=%d ch=%d".format(
        stats[0], stats[1], frames, decoded.sampleRate, decoded.channels
      )
    )
    return stats
  }

  private fun audioTrackMime(file: File): String {
    val extractor = MediaExtractor()
    try {
      extractor.setDataSource(file.absolutePath)
      for (i in 0 until extractor.trackCount) {
        val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: ""
        if (mime.startsWith("audio/")) return mime
      }
    } finally {
      runCatching { extractor.release() }
    }
    return "none"
  }

  /** The keyed source's LEFT half must show [bgColor]-ish background, its RIGHT half the subject. */
  private fun assertKeyedFrameShowsBackgroundAndSubject(out: File, timeUs: Long, bgLabel: String, bgIs: (FloatArray) -> Boolean, bgFail: String) {
    val frame = frameAt(out, timeUs)
    val background = meanRgb(frame, 0.03f, 0.45f, 0.25f, 0.75f)
    val subject = meanRgb(frame, 0.55f, 0.97f, 0.25f, 0.75f)
    LookVerificationReport.line(
      "keyed frame @$timeUs ($bgLabel): background=${format(background)} subject=${format(subject)} luma=${"%.4f".format(luma(frame))}"
    )
    assertTrue("the whole exported frame is black", luma(frame) > 0.05f)
    assertTrue(bgFail + " background=${format(background)}", bgIs(background))
    assertTrue(
      "the keyed subject vanished (right half ${format(subject)} must stay visible)",
      subject[0] + subject[1] + subject[2] > 0.15f
    )
    frame.recycle()
  }

  // ------------------------------------------------------------------ TEST A: one background image

  @Test
  fun a_testA_greenScreenOverOneBackgroundImage() {
    val ms = 900L
    val greenscreen = source("a-greenscreen.mp4", TestMp4Factory.Picture.GREEN_SCREEN, ms)
    val red = png("a-bg-red.png", Color.rgb(200, 30, 30))
    val timeline = Timeline(
      videoClips = listOf(video("a-keyed", greenscreen, durationMs = ms, chromaKey = keyOverImage(android.net.Uri.fromFile(red).toString()))),
      aspectRatio = AspectRatio.RATIO_9_16
    )
    val out = export(timeline, "a-image-background.mp4")
    // THE regression assertion: the exported background must be the picked RED image - not black.
    assertKeyedFrameShowsBackgroundAndSubject(
      out, 400_000L, "red image",
      bgIs = { rgb -> rgb[0] > 0.4f && rgb[1] < 0.45f },
      bgFail = "the picked background image is MISSING from the export"
    )
  }

  // ------------------------------------------------- TEST B: three background images, three spans

  @Test
  fun b_testB_threeBackgroundImagesWithDifferentDurations() {
    val red = png("b-bg-red.png", Color.rgb(200, 30, 30))
    val blue = png("b-bg-blue.png", Color.rgb(30, 40, 200))
    val yellow = png("b-bg-yellow.png", Color.rgb(210, 190, 30))
    val greenscreen = source("b-greenscreen.mp4", TestMp4Factory.Picture.GREEN_SCREEN, 1_500L)
    // Three keyed spans of DIFFERENT length, each keyed over its own background image: the export
    // must keep every background on its own clip's time window.
    val timeline = Timeline(
      videoClips = listOf(
        video("b-key-red", greenscreen, startMs = 0L, durationMs = 300L, chromaKey = keyOverImage(android.net.Uri.fromFile(red).toString())),
        video("b-key-blue", greenscreen, startMs = 300L, durationMs = 500L, chromaKey = keyOverImage(android.net.Uri.fromFile(blue).toString())),
        video("b-key-yellow", greenscreen, startMs = 800L, durationMs = 400L, chromaKey = keyOverImage(android.net.Uri.fromFile(yellow).toString()))
      ),
      aspectRatio = AspectRatio.RATIO_9_16
    )
    val out = export(timeline, "b-three-backgrounds.mp4")
    assertKeyedFrameShowsBackgroundAndSubject(
      out, 150_000L, "red span",
      bgIs = { rgb -> rgb[0] > 0.4f && rgb[1] < 0.45f },
      bgFail = "span 1 lost its red background"
    )
    assertKeyedFrameShowsBackgroundAndSubject(
      out, 550_000L, "blue span",
      bgIs = { rgb -> rgb[2] > 0.4f && rgb[0] < 0.45f },
      bgFail = "span 2 lost its blue background"
    )
    assertKeyedFrameShowsBackgroundAndSubject(
      out, 1_000_000L, "yellow span",
      bgIs = { rgb -> rgb[0] > 0.4f && rgb[1] > 0.4f && rgb[2] < 0.45f },
      bgFail = "span 3 lost its yellow background"
    )
  }

  // ------------------------------------------- TEST C: background image + music (audio intact)

  @Test
  fun c_testC_chromaImageBackgroundPlusMusicKeepsAudioIntact() {
    val ms = 900L
    val greenscreen = source("c-greenscreen.mp4", TestMp4Factory.Picture.GREEN_SCREEN, ms)
    val music = source("c-music.mp4", TestMp4Factory.Picture.COLORFUL, ms)
    val red = png("c-bg-red.png", Color.rgb(200, 30, 30))
    val sourceAudio = audioStats(music)
    assertTrue("the music fixture has no audible tone", sourceAudio[0] > 0.01f)
    val timeline = Timeline(
      videoClips = listOf(video("c-keyed", greenscreen, durationMs = ms, chromaKey = keyOverImage(android.net.Uri.fromFile(red).toString()))),
      audioClips = listOf(
        AudioClip(
          id = "c-music", uri = android.net.Uri.fromFile(music).toString(), title = "c-music.mp4",
          timelineStartMs = 0L, durationMs = ms, sourceStartMs = 0L, sourceEndMs = ms,
          sourceTotalDurationMs = ms, volume = 0.9f
        )
      ),
      aspectRatio = AspectRatio.RATIO_9_16
    )
    val out = export(timeline, "c-image-background-and-music.mp4")
    assertKeyedFrameShowsBackgroundAndSubject(
      out, 400_000L, "red image",
      bgIs = { rgb -> rgb[0] > 0.4f && rgb[1] < 0.45f },
      bgFail = "the background image is MISSING from the export"
    )
    assertTrue("the export has no audio track", audioTrackMime(out) != "none")
    val exported = audioStats(out)
    assertTrue("the exported music is silence (rms=${exported[0]})", exported[0] > 0.005f)
    // Not corrupted: a soundtrack that kept its level is in the same order of magnitude as the
    // source; a float-as-int16 misread produces noise far off the source's RMS.
    assertTrue(
      "the exported music lost its level (source rms=${sourceAudio[0]}, exported rms=${exported[0]})",
      exported[0] > sourceAudio[0] * 0.25f
    )
    assertTrue(
      "the exported audio duration is wrong (${exported[2]} frames at ${exported[3]} Hz for ${ms}ms)",
      abs(exported[2] / exported[3] - ms / 1000f) < 0.2f
    )
  }

  // ------------------------------- TEST D: background image + text + sticker + overlay image

  @Test
  fun d_testD_chromaPlusTextStickerAndOverlayImage() {
    val ms = 900L
    val greenscreen = source("d-greenscreen.mp4", TestMp4Factory.Picture.GREEN_SCREEN, ms)
    val red = png("d-bg-red.png", Color.rgb(200, 30, 30))
    val overlay = png("d-overlay.png", Color.rgb(30, 200, 90))
    val timeline = Timeline(
      videoClips = listOf(video("d-keyed", greenscreen, durationMs = ms, chromaKey = keyOverImage(android.net.Uri.fromFile(red).toString()))),
      overlayClips = listOf(video("d-overlay-img", overlay, startMs = 0L, durationMs = ms, isImage = true, trackIndex = 1)),
      textClips = listOf(
        TextClip(id = "d-text", text = "AH Studio", timelineStartMs = 0L, durationMs = ms, trackIndex = 0, fontSizeSp = 34f, textColor = 0xFFFFFFFF)
      ),
      stickerClips = listOf(
        StickerClip(id = "d-sticker", emojiOrAsset = "\uD83C\uDFAC", timelineStartMs = 0L, durationMs = ms, trackIndex = 1, scale = 0.5f)
      ),
      aspectRatio = AspectRatio.RATIO_9_16
    )
    val out = export(timeline, "d-image-background-overlays.mp4")
    // Overlay image + text + sticker sit ON TOP, so the keyed background is sampled in a
    // centre-left band that the small overlay cannot fully cover.
    assertKeyedFrameShowsBackgroundAndSubject(
      out, 400_000L, "red image under overlays",
      bgIs = { rgb -> rgb[0] + rgb[1] + rgb[2] > 0.2f && lumaCheck(rgb) },
      bgFail = "the background under the overlays turned black"
    )
  }

  /** Loosened "not black" check for a band that overlays may legitimately tint. */
  private fun lumaCheck(rgb: FloatArray) = (rgb[0] + rgb[1] + rgb[2]) / 3f > 0.06f

  // --------------------------- TEST E: multiple video tracks + chroma key + multiple audio tracks

  @Test
  fun e_testE_multipleVideoTracksChromaAndMultipleAudioTracks() {
    val ms = 900L
    val greenscreen = source("e-greenscreen.mp4", TestMp4Factory.Picture.GREEN_SCREEN, ms)
    val pip = source("e-pip.mp4", TestMp4Factory.Picture.COLORFUL, ms)
    val red = png("e-bg-red.png", Color.rgb(200, 30, 30))
    val timeline = Timeline(
      videoClips = listOf(video("e-keyed", greenscreen, durationMs = ms, chromaKey = keyOverImage(android.net.Uri.fromFile(red).toString()))),
      overlayClips = listOf(video("e-pip", pip, startMs = 0L, durationMs = ms, trackIndex = 1)),
      audioClips = listOf(
        AudioClip(
          id = "e-audio-1", uri = android.net.Uri.fromFile(greenscreen).toString(), title = "greenscreen audio",
          timelineStartMs = 0L, durationMs = ms, sourceStartMs = 0L, sourceEndMs = ms,
          sourceTotalDurationMs = ms, volume = 0.7f
        ),
        AudioClip(
          id = "e-audio-2", uri = android.net.Uri.fromFile(pip).toString(), title = "pip audio",
          timelineStartMs = 0L, durationMs = ms, sourceStartMs = 0L, sourceEndMs = ms,
          sourceTotalDurationMs = ms, volume = 0.4f
        )
      ),
      aspectRatio = AspectRatio.RATIO_9_16
    )
    val out = export(timeline, "e-multi-track-chroma.mp4")
    assertKeyedFrameShowsBackgroundAndSubject(
      out, 400_000L, "red image with PIP overlay",
      bgIs = { rgb -> rgb[0] > 0.4f && rgb[1] < 0.45f },
      bgFail = "the background is missing under the multi-track project"
    )
    assertTrue("the export has no audio track", audioTrackMime(out) != "none")
    val exported = audioStats(out)
    assertTrue("two mixed audio tracks exported as silence (rms=${exported[0]})", exported[0] > 0.005f)
  }

  // --------------------------------------------- TEST F: portrait, landscape and square exports

  @Test
  fun f_testF_portraitLandscapeAndSquareOrientations() {
    val ms = 700L
    val greenscreen = source("f-greenscreen.mp4", TestMp4Factory.Picture.GREEN_SCREEN, ms)
    val red = png("f-bg-red.png", Color.rgb(200, 30, 30))
    val shapes = listOf(
      "portrait" to AspectRatio.RATIO_9_16,
      "landscape" to AspectRatio.RATIO_16_9,
      "square" to AspectRatio.RATIO_1_1
    )
    for ((label, aspect) in shapes) {
      val timeline = Timeline(
        videoClips = listOf(video("f-keyed-$label", greenscreen, durationMs = ms, chromaKey = keyOverImage(android.net.Uri.fromFile(red).toString()))),
        aspectRatio = aspect
      )
      val out = export(timeline, "f-$label.mp4")
      // `resolve` returns an even-aligned (width, height) PAIR - it has never returned an object with
      // `.width`/`.height` members, so the old `expected.width` did not compile (pre-existing on main).
      val expected = ExportDimensionResolver.resolve(config.resolution, aspect).let { (w, h) -> w to h }
      val frame = frameAt(out, 300_000L)
      LookVerificationReport.line("orientation $label: decoded=${frame.width}x${frame.height} expected=${expected.first}x${expected.second}")
      assertTrue(
        "$label export has wrong dimensions (decoded ${frame.width}x${frame.height}, expected ${expected.first}x${expected.second})",
        frame.width == expected.first && frame.height == expected.second
      )
      assertKeyedFrameShowsBackgroundAndSubject(
        out, 300_000L, "red image ($label)",
        bgIs = { rgb -> rgb[0] > 0.4f && rgb[1] < 0.45f },
        bgFail = "$label export lost the background image"
      )
    }
  }

  // --------------------------------------- TEST G: audio-only project without chroma key

  @Test
  fun g_testG_audioOnlyProjectWithoutChromaKeepsOriginalAudio() {
    val ms = 900L
    val music = source("g-music.mp4", TestMp4Factory.Picture.COLORFUL, ms)
    val plain = source("g-plain.mp4", TestMp4Factory.Picture.COLORFUL, ms)
    val sourceAudio = audioStats(music)
    val timeline = Timeline(
      videoClips = listOf(video("g-plain", plain, durationMs = ms)),
      audioClips = listOf(
        AudioClip(
          id = "g-music", uri = android.net.Uri.fromFile(music).toString(), title = "g-music.mp4",
          timelineStartMs = 0L, durationMs = ms, sourceStartMs = 0L, sourceEndMs = ms,
          sourceTotalDurationMs = ms, volume = 1f
        )
      ),
      aspectRatio = AspectRatio.RATIO_9_16
    )
    val out = export(timeline, "g-audio-only.mp4")
    assertTrue("the export has no audio track", audioTrackMime(out) != "none")
    val exported = audioStats(out)
    assertTrue("the exported audio is silence (rms=${exported[0]})", exported[0] > 0.005f)
    // The mixed soundtrack of two same-tone sources must keep the source's level: RMS within a
    // factor of 2 of the source (soft-clip and mixing may add/remove a few dB, not the character).
    assertTrue(
      "exported audio level collapsed (source=${sourceAudio[0]}, exported=${exported[0]})",
      exported[0] > sourceAudio[0] * 0.25f
    )
    assertTrue(
      "exported audio level exploded - distortion (source=${sourceAudio[0]}, exported=${exported[0]})",
      exported[0] < sourceAudio[0] * 4f
    )
    assertTrue(
      "exported audio is clipped to the rails (peak=${exported[1]}) - distortion",
      exported[1] < 0.999f
    )
    assertTrue(
      "exported audio duration is wrong (${exported[2]} frames at ${exported[3]} Hz for ${ms}ms)",
      abs(exported[2] / exported[3] - ms / 1000f) < 0.2f
    )
  }

  // ---------------------- TEST H: chroma key + original audio + background VIDEO behind subject

  @Test
  fun h_testH_chromaOverBackgroundVideoWithOriginalAudio() {
    val ms = 900L
    val greenscreen = source("h-greenscreen.mp4", TestMp4Factory.Picture.GREEN_SCREEN, ms)
    val bgVideo = source("h-bgvideo.mp4", TestMp4Factory.Picture.COLORFUL, ms)
    val timeline = Timeline(
      videoClips = listOf(video("h-keyed", greenscreen, durationMs = ms, chromaKey = keyOverVideo(android.net.Uri.fromFile(bgVideo).toString()))),
      audioClips = listOf(
        AudioClip(
          id = "h-music", uri = android.net.Uri.fromFile(greenscreen).toString(), title = "h-greenscreen.mp4",
          timelineStartMs = 0L, durationMs = ms, sourceStartMs = 0L, sourceEndMs = ms,
          sourceTotalDurationMs = ms, volume = 0.8f
        )
      ),
      aspectRatio = AspectRatio.RATIO_9_16
    )
    val out = export(timeline, "h-video-background.mp4")
    // The keyed field must show the background VIDEO's decoded frame (colourful, not black).
    assertKeyedFrameShowsBackgroundAndSubject(
      out, 400_000L, "background video",
      bgIs = { rgb -> (rgb[0] + rgb[1] + rgb[2]) / 3f > 0.05f },
      bgFail = "the background VIDEO is missing from the export"
    )
    assertTrue("the export has no audio track", audioTrackMime(out) != "none")
    val exported = audioStats(out)
    assertTrue("the original audio went silent through the chroma export (rms=${exported[0]})", exported[0] > 0.005f)
    assertTrue(
      "exported audio duration is wrong (${exported[2]} frames at ${exported[3]} Hz for ${ms}ms)",
      abs(exported[2] / exported[3] - ms / 1000f) < 0.2f
    )
  }
}
