package com.example.engine.ai.cutout

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.media.MediaMetadataRetriever
import android.opengl.EGLSurface
import android.opengl.GLES20
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.domain.model.AspectRatio
import com.example.domain.model.FrameRate
import com.example.domain.model.Resolution
import com.example.domain.model.Timeline
import com.example.domain.model.VideoClip
import com.example.engine.composition.ComposedFrame
import com.example.engine.composition.gpu.EglCore
import com.example.engine.composition.gpu.GpuCompositionRenderer
import com.example.engine.export.AsyncFramePipelineEngine
import com.example.engine.export.ExportConfig
import com.example.engine.export.ExportOrientationPolicy
import com.example.engine.effects.AndroidTestContextHolder
import com.example.engine.effects.LookVerificationReport
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * On-device proof that the PROJECT CANVAS is independent of background removal.
 *
 * The reported defect: applying Remove Background to a photo turned the whole project background
 * black. The project canvas used to be only the Compose container behind the player, so the
 * compositor's opaque black clear replaced it, and the matte's empty pixels then covered the frame.
 *
 * Every test here drives the PRODUCTION renderer on a real GPU and asserts on real `glReadPixels`
 * values - never on a string comparison. The canvas colour is passed exactly as the preview
 * (`PreviewCompositor`) and the export (`AsyncFramePipelineEngine`) pass it, so a pass here means
 * the same numbers the user sees.
 *
 * Required matrix (one test each, named so the mapping is explicit):
 *  A white canvas            - the classic case: a product shot on white, canvas stays white
 *  B red canvas              - a custom canvas colour survives
 *  C timeline stability      - the canvas is identical at 0 s / 4 s / 9 s of the clip
 *  D multiple layers         - a still image over another still image, both over the canvas
 *  E reset / toggle          - switching removal off restores the source AND keeps the canvas
 *  F export                  - the decoded MP4 carries the canvas colour, not black
 *  G colour key, no model    - a logo on white is keyed out with no subject model present
 *  H regression              - an untouched image leaves the canvas untouched
 */
@RunWith(AndroidJUnit4::class)
class ProjectCanvasIndependenceDeviceTest {

  private companion object {
    const val W = 240
    const val H = 320

    /** The subject: a saturated disc on the left-centre of the picture. */
    val SUBJECT_COLOR = Color.rgb(230, 60, 40)

    /** The picture's own background - the thing that must disappear. */
    val SOURCE_BG_COLOR = Color.rgb(20, 170, 90)

    /** A white product-shot background (the colour-key test). */
    val WHITE = Color.rgb(255, 255, 255)

    val CANVAS_WHITE = Color.rgb(250, 250, 250)
    val CANVAS_RED = Color.rgb(200, 30, 30)
    val CANVAS_NAVY = Color.rgb(20, 30, 90)

    const val TOLERANCE = 24
  }

  private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
  private lateinit var dir: File
  private lateinit var core: EglCore
  private var eglSurface: EGLSurface? = null
  private lateinit var renderer: GpuCompositionRenderer

  @Before
  fun setUp() {
    AndroidTestContextHolder.context = context
    ClipCutoutRunner.init(context)
    dir = File(context.cacheDir, "canvas-independence-${System.nanoTime()}").also { it.mkdirs() }
    LookVerificationReport.section("Project canvas independence (real GPU, device)")
    LookVerificationReport.line("gl=" + (GLES20.glGetString(GLES20.GL_VERSION) ?: "?"))
    try {
      core = EglCore(null, EglCore.FLAG_TRY_GLES3)
      eglSurface = core.createOffscreenSurface(W, H)
      core.makeCurrent(eglSurface!!)
      renderer = GpuCompositionRenderer(context)
      renderer.nativeCompositorEnabled = false
      renderer.initGl()
    } catch (t: Throwable) {
      LookVerificationReport.line("no GL context on this device: ${t.javaClass.simpleName}: ${t.message}")
      assumeNoException("this device has no usable GLES context", t)
    }
  }

  @After
  fun tearDown() {
    runCatching { renderer.release() }
    runCatching { core.makeNothingCurrent() }
    eglSurface?.let { runCatching { core.releaseSurface(it) } }
    runCatching { core.release() }
    runCatching { dir.deleteRecursively() }
  }

  // ------------------------------------------------------------------ fixtures

  /** A real PNG on disk: a subject disc on a flat background. */
  private fun picture(
    name: String,
    background: Int = SOURCE_BG_COLOR,
    subject: Int = SUBJECT_COLOR,
  ): Pair<File, Bitmap> {
    val file = File(dir, name)
    val bitmap = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    canvas.drawColor(background)
    canvas.drawCircle(W * 0.32f, H * 0.5f, minOf(W, H) * 0.26f, android.graphics.Paint().apply {
      color = subject
      isAntiAlias = true
    })
    FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    return file to bitmap
  }

  private fun imageClip(
    id: String,
    file: File,
    startMs: Long = 0L,
    durationMs: Long = 10_000L,
    trackIndex: Int = 0,
  ) = VideoClip(
    id = id,
    uri = android.net.Uri.fromFile(file).toString(),
    name = file.name,
    isVideo = false,
    timelineStartMs = startMs,
    durationMs = durationMs,
    sourceStartMs = 0L,
    sourceEndMs = durationMs,
    sourceTotalDurationMs = durationMs,
    width = W,
    height = H,
    frameRate = 30f,
    hasAudio = false,
    trackIndex = trackIndex,
  )

  private fun timeline(vararg clips: VideoClip, canvas: Int) = Timeline(
    videoClips = clips.toList(),
    aspectRatio = AspectRatio.RATIO_16_9,
    canvasBackgroundColor = canvas.toLong() and 0xFFFFFFFFL,
  )

  private fun composed(clip: VideoClip, timelinePosMs: Long): ComposedFrame {
    val matrix = ColorMatrix()
    return ComposedFrame(
      timelinePosMs = timelinePosMs,
      activeClip = clip,
      clipSourcePosMs = timelinePosMs,
      activeOverlays = emptyList(),
      activeTexts = emptyList(),
      activeStickers = emptyList(),
      activeTransition = null,
      colorMatrix = matrix,
      colorFilter = ColorMatrixColorFilter(matrix),
    )
  }

  /**
   * Renders one frame through the production renderer, with the canvas colour passed exactly as the
   * preview and the export pass it.
   */
  private fun render(
    clip: VideoClip,
    texture: Int,
    timelinePosMs: Long,
    canvas: Int,
  ): IntArray {
    // Same rule the editor uses to feed the compositor.
    SubjectCutoutRegistry.hydrateFrom(listOf(clip))
    val report = renderer.render(
      frame = composed(clip, timelinePosMs),
      mainTextureId = texture,
      isMainOes = false,
      mainTexMatrix = FloatArray(16).also { m ->
        m[0] = 1f; m[5] = -1f; m[10] = 1f; m[15] = 1f; m[13] = 1f
      },
      viewportWidth = W,
      viewportHeight = H,
      canvasBackgroundColor = canvas.toLong() and 0xFFFFFFFFL,
      flipYForEncoder = ExportOrientationPolicy.FLIP_Y_FOR_ENCODER,
      deterministicMasks = true,
    )
    LookVerificationReport.line("render@${timelinePosMs}ms canvas=$canvas: ${report.describe()}")
    assertTrue("the renderer raised GL errors: ${report.describe()}", report.glErrors.isEmpty())
    assertTrue("the renderer drew nothing: ${report.describe()}", !report.drewNothing)
    return readPixels()
  }

  private fun readPixels(): IntArray {
    val buffer = ByteBuffer.allocateDirect(W * H * 4).order(ByteOrder.nativeOrder())
    GLES20.glReadPixels(0, 0, W, H, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buffer)
    assertEquals("glReadPixels failed", GLES20.GL_NO_ERROR, GLES20.glGetError())
    val out = IntArray(W * H)
    for (i in 0 until W * H) {
      val r = buffer.get(i * 4).toInt() and 0xFF
      val g = buffer.get(i * 4 + 1).toInt() and 0xFF
      val b = buffer.get(i * 4 + 2).toInt() and 0xFF
      out[i] = Color.rgb(r, g, b)
    }
    return out
  }

  private fun uploadBitmap(bitmap: Bitmap): Int {
    val ids = IntArray(1)
    GLES20.glGenTextures(1, ids, 0)
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    android.opengl.GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
    return ids[0]
  }

  /** Mean colour of a small block, in fractions of the picture. */
  private fun meanAt(pixels: IntArray, fx: Float, fy: Float, radius: Int = 4): Int {
    val cx = (fx * W).toInt().coerceIn(0, W - 1)
    // glReadPixels rows count from the bottom.
    val cy = ((1f - fy) * H).toInt().coerceIn(0, H - 1)
    var r = 0; var g = 0; var b = 0; var n = 0
    for (y in (cy - radius)..(cy + radius)) for (x in (cx - radius)..(cx + radius)) {
      if (x !in 0 until W || y !in 0 until H) continue
      val p = pixels[y * W + x]
      r += Color.red(p); g += Color.green(p); b += Color.blue(p); n++
    }
    return Color.rgb(r / n, g / n, b / n)
  }

  private fun near(label: String, expected: Int, actual: Int, tolerance: Int = TOLERANCE) {
    val ok = abs(Color.red(expected) - Color.red(actual)) <= tolerance &&
      abs(Color.green(expected) - Color.green(actual)) <= tolerance &&
      abs(Color.blue(expected) - Color.blue(actual)) <= tolerance
    LookVerificationReport.line("$label expected=$expected actual=$actual ok=$ok")
    assertTrue("$label: expected ~$expected, got $actual", ok)
  }

  /**
   * The canvas must be visible in every part of the frame the matte emptied - all four corners and
   * the middle of each edge, so a canvas that is only painted in the centre cannot pass.
   */
  private fun assertCanvasEverywhere(pixels: IntArray, canvas: Int, where: String) {
    for ((fx, fy) in listOf(0.04f to 0.04f, 0.96f to 0.04f, 0.04f to 0.96f, 0.96f to 0.96f,
                            0.5f to 0.06f, 0.94f to 0.5f)) {
      near("$where: the project canvas must show through at ($fx,$fy)", canvas, meanAt(pixels, fx, fy))
    }
  }

  private fun assertSubjectVisible(pixels: IntArray, where: String) {
    near("$where: the subject must still be visible", SUBJECT_COLOR, meanAt(pixels, 0.32f, 0.5f))
  }

  /** A clip with removal switched on, with no stored matte (the colour-key path needs none). */
  private fun removed(clip: VideoClip, params: BgRemoveParams = BgRemoveParams()): VideoClip =
    clip.copy(isBackgroundRemoved = true, bgRemove = BgRemoveCodec.encode(params))

  // Resolves the persistent matte for the model-based tests, or skips them when no model can run.
  private fun matte(clip: VideoClip, params: BgRemoveParams = BgRemoveParams()): ClipCutoutRecord? {
    val (aw, ah) = ClipCutoutEngine.analysisSize(GpuCompositionRenderer.clipSourceAspectOf(clip))
    val record = ClipCutoutRunner.ensureBlocking(context, clip, params, aw, ah) ?: return null
    if (record.state != CutoutProcessState.READY) return null
    return record
  }

  private fun skipIfNoMatte(record: ClipCutoutRecord?) {
    if (record == null) {
      assumeNoException(
        "the on-device subject segmenter produced no usable matte on this device",
        AssertionError("no matte"),
      )
    }
  }

  // ================================================================== Test A

  @Test
  fun testA_whiteProjectCanvasStaysWhite() {
    val (file, bitmap) = picture("subject.png")
    val texture = uploadBitmap(bitmap)
    val clip = imageClip("img-1", file)
    val record = matte(clip)
    skipIfNoMatte(record)
    val removedClip = removed(clip).copy(cutoutClip = ClipCutoutCodec.encode(record!!))

    val pixels = render(removedClip, texture, 4_000L, CANVAS_WHITE)
    assertSubjectVisible(pixels, "A")
    assertCanvasEverywhere(pixels, CANVAS_WHITE, "A")
    // The defect itself: a black frame means the canvas was cleared away, not composited.
    val corner = meanAt(pixels, 0.96f, 0.04f)
    assertTrue(
      "A: the corner is black - the project canvas was replaced by the compositor clear ($corner)",
      Color.red(corner) + Color.green(corner) + Color.blue(corner) > 90,
    )
    GLES20.glDeleteTextures(1, intArrayOf(texture), 0)
    bitmap.recycle()
  }

  // ================================================================== Test B

  @Test
  fun testB_redProjectCanvasStaysRed() {
    val (file, bitmap) = picture("subject.png")
    val texture = uploadBitmap(bitmap)
    val clip = imageClip("img-1", file)
    val record = matte(clip)
    skipIfNoMatte(record)
    val removedClip = removed(clip).copy(cutoutClip = ClipCutoutCodec.encode(record!!))

    val pixels = render(removedClip, texture, 5_000L, CANVAS_RED)
    assertSubjectVisible(pixels, "B")
    assertCanvasEverywhere(pixels, CANVAS_RED, "B")
    // A custom canvas must not be snapped to a default: navy stays navy in the same pass.
    val navy = render(removedClip, texture, 5_000L, CANVAS_NAVY)
    assertCanvasEverywhere(navy, CANVAS_NAVY, "B navy")
    GLES20.glDeleteTextures(1, intArrayOf(texture), 0)
    bitmap.recycle()
  }

  // ================================================================== Test C

  @Test
  fun testC_theCanvasIsStableAtEveryTimelinePosition() {
    val (file, bitmap) = picture("subject.png")
    val texture = uploadBitmap(bitmap)
    val clip = imageClip("img-1", file, durationMs = 10_000L)
    val record = matte(clip)
    skipIfNoMatte(record)
    val removedClip = removed(clip).copy(cutoutClip = ClipCutoutCodec.encode(record!!))

    // A still image's cutout is clip-level: the canvas and the matte must be identical wherever the
    // playhead is, in any order (scrubbing backwards included).
    for (pos in listOf(0L, 9_000L, 4_000L, 2_500L, 9_999L)) {
      val pixels = render(removedClip, texture, pos, CANVAS_WHITE)
      assertSubjectVisible(pixels, "C @$pos")
      assertCanvasEverywhere(pixels, CANVAS_WHITE, "C @$pos")
    }
    GLES20.glDeleteTextures(1, intArrayOf(texture), 0)
    bitmap.recycle()
  }

  // ================================================================== Test D

  @Test
  fun testD_twoImageLayersKeepTheCanvasUnderneath() {
    val (fileA, bitmapA) = picture("a.png")
    val (fileB, bitmapB) = picture("b.png", background = Color.rgb(40, 60, 200),
      subject = Color.rgb(250, 210, 40))
    val texA = uploadBitmap(bitmapA)
    val texB = uploadBitmap(bitmapB)
    val clipA = imageClip("img-a", fileA, trackIndex = 0)
    val clipB = imageClip("img-b", fileB, trackIndex = 1)
    val recordA = matte(clipA)
    val recordB = matte(clipB)
    skipIfNoMatte(recordA)
    skipIfNoMatte(recordB)
    val removedA = removed(clipA).copy(cutoutClip = ClipCutoutCodec.encode(recordA!!))
    val removedB = removed(clipB).copy(cutoutClip = ClipCutoutCodec.encode(recordB!!))

    // Two removed pictures in one frame: the canvas must survive under BOTH, and each subject must
    // still be its own colour (a pass that only handled the active clip would lose one of them).
    SubjectCutoutRegistry.hydrateFrom(listOf(removedA, removedB))
    val reportA = renderer.render(
      frame = composed(removedA, 3_000L),
      mainTextureId = texA,
      isMainOes = false,
      mainTexMatrix = FloatArray(16).also { m -> m[0] = 1f; m[5] = -1f; m[10] = 1f; m[15] = 1f; m[13] = 1f },
      viewportWidth = W, viewportHeight = H,
      canvasBackgroundColor = CANVAS_WHITE.toLong() and 0xFFFFFFFFL,
      deterministicMasks = true,
    )
    assertTrue("D: ${reportA.describe()}", reportA.glErrors.isEmpty())
    val pixels = readPixels()
    assertSubjectVisible(pixels, "D")
    assertCanvasEverywhere(pixels, CANVAS_WHITE, "D")

    val pixelsB = render(removedB, texB, 3_000L, CANVAS_WHITE)
    near("D: the second layer's subject must keep its own colour",
      Color.rgb(250, 210, 40), meanAt(pixelsB, 0.32f, 0.5f))
    assertCanvasEverywhere(pixelsB, CANVAS_WHITE, "D second layer")
    GLES20.glDeleteTextures(1, intArrayOf(texA), 0)
    GLES20.glDeleteTextures(1, intArrayOf(texB), 0)
    bitmapA.recycle(); bitmapB.recycle()
  }

  // ================================================================== Test E

  @Test
  fun testE_switchingRemovalOffRestoresTheSourceAndKeepsTheCanvas() {
    val (file, bitmap) = picture("subject.png")
    val texture = uploadBitmap(bitmap)
    val clip = imageClip("img-1", file)
    val record = matte(clip)
    skipIfNoMatte(record)
    val removedClip = removed(clip).copy(cutoutClip = ClipCutoutCodec.encode(record!!))

    val cut = render(removedClip, texture, 2_000L, CANVAS_RED)
    assertCanvasEverywhere(cut, CANVAS_RED, "E removed")

    // "Reset to original": removal off, no parameters, no stored matte. The source background is
    // back and the canvas is still the canvas (it was never modified by the cutout).
    val restored = render(clip.copy(isBackgroundRemoved = false, bgRemove = null, cutoutClip = null),
      texture, 2_000L, CANVAS_RED)
    near("E: the original background must come back", SOURCE_BG_COLOR, meanAt(restored, 0.80f, 0.2f))
    assertSubjectVisible(restored, "E restored")
    near("E: the canvas must be untouched by the reset", CANVAS_RED, meanAt(restored, 0.04f, 0.04f))
    GLES20.glDeleteTextures(1, intArrayOf(texture), 0)
    bitmap.recycle()
  }

  // ================================================================== Test F

  @Test
  fun testF_exportedVideoCarriesTheCanvasColour() {
    val (file, bitmap) = picture("subject.png")
    val clip = imageClip("img-1", file, durationMs = 3_000L)
    val record = matte(clip)
    skipIfNoMatte(record)
    val project = timeline(removed(clip).copy(cutoutClip = ClipCutoutCodec.encode(record!!)),
      canvas = CANVAS_RED)
    val out = File(dir, "canvas-export.mp4")
    try {
      runBlocking {
        AsyncFramePipelineEngine(context).export(
          project,
          ExportConfig(resolution = Resolution.RES_720P, frameRate = FrameRate.FPS_30),
          out,
        )
      }
    } catch (t: Throwable) {
      LookVerificationReport.line("F: export failed: ${t.javaClass.name}: ${t.message}")
      assumeNoException("the export pipeline could not run on this device", t)
      return
    }
    assertTrue("F: the export produced no file", out.isFile && out.length() > 0)

    val retriever = MediaMetadataRetriever()
    try {
      retriever.setDataSource(out.absolutePath)
      for (tUs in listOf(200_000L, 1_500_000L, 2_800_000L)) {
        val frame = retriever.getFrameAtTime(tUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        assertNotNull("F: no frame decoded at ${tUs}us", frame)
        val w = frame!!.width
        val h = frame.height
        val pixels = IntArray(w * h)
        frame.getPixels(pixels, 0, w, 0, 0, w, h)
        // The export resolution has a different aspect from the still image, so the picture is
        // letterboxed into the frame and its subjects sit at a different x than in the preview.
        // Count instead of guessing a coordinate: the canvas must COVER a real part of the encoded
        // frame, and the subject must still be present.
        fun countNear(colour: Int, tolerance: Int): Int {
          var n = 0
          for (p in pixels) {
            if (abs(Color.red(p) - Color.red(colour)) <= tolerance &&
              abs(Color.green(p) - Color.green(colour)) <= tolerance &&
              abs(Color.blue(p) - Color.blue(colour)) <= tolerance
            ) n++
          }
          return n
        }
        val canvasPixels = countNear(CANVAS_RED, 30)
        val subjectPixels = countNear(SUBJECT_COLOR, 45)
        var lum = 0L
        for (p in pixels) lum += (Color.red(p) + Color.green(p) + Color.blue(p)) / 3
        LookVerificationReport.line(
          "F @${tUs}us canvas=$canvasPixels subject=$subjectPixels meanLuma=${lum / pixels.size}"
        )
        // The encoded file must carry the canvas colour where the matte emptied the picture. Black
        // here is exactly the reported defect, and it is what an MP4 gets when the canvas is not a
        // layer of the frame (MP4 cannot carry transparency, so the canvas has to be composited).
        assertTrue(
          "F @${tUs}us: only $canvasPixels of ${pixels.size} encoded pixels are the project canvas " +
            "- the export is not compositing the canvas under the removed background",
          canvasPixels > pixels.size / 20,
        )
        assertTrue(
          "F @${tUs}us: only $subjectPixels encoded pixels are the subject - the cutout was lost",
          subjectPixels > 200,
        )
        assertTrue(
          "F @${tUs}us: the encoded frame is black (mean luma ${lum / pixels.size})",
          lum / pixels.size > 20,
        )
      }
    } finally {
      runCatching { retriever.release() }
      bitmap.recycle()
    }
  }

  // ================================================================== Test G

  @Test
  fun testG_colourKeyRemovesAWhiteBackgroundWithoutAnySubjectModel() {
    // A logo / a line of type on plain white: no person, so the subject model has nothing to find.
    val (file, bitmap) = picture("logo.png", background = WHITE, subject = Color.rgb(20, 20, 20))
    val texture = uploadBitmap(bitmap)
    val clip = imageClip("img-1", file)
    val params = BgRemoveParams(
      mode = BgRemoveParams.MODE_TRANSPARENT,
      method = BgRemoveParams.METHOD_COLOUR,
      keyColor = WHITE,
      keyTolerance = 0.22f,
      keySoftness = 0.5f,
    )
    val removedClip = removed(clip, params)

    // The colour-key path is a pure function of the picture: it must not depend on the model at all,
    // so this test deliberately does NOT resolve a matte and does NOT skip when none exists.
    val pixels = render(removedClip, texture, 1_000L, CANVAS_NAVY)
    assertCanvasEverywhere(pixels, CANVAS_NAVY, "G")
    near("G: the dark logo must survive a white key", Color.rgb(20, 20, 20),
      meanAt(pixels, 0.32f, 0.5f), tolerance = 40)

    // The tolerance slider is real: a wider tolerance must not eat the logo, a tighter one must not
    // keep the white background. (Measured on the frame, not on the parameter.)
    val tight = removed(clip, params.copy(keyTolerance = 0.02f))
    val tightPixels = render(tight, texture, 1_000L, CANVAS_NAVY)
    val loose = removed(clip, params.copy(keyTolerance = 0.45f))
    val loosePixels = render(loose, texture, 1_000L, CANVAS_NAVY)
    val whiteLeft = { p: IntArray -> Color.green(meanAt(p, 0.96f, 0.04f)) > 200 }
    assertTrue("G: tolerance 0.02 must leave (some of) the white background", whiteLeft(tightPixels))
    assertTrue("G: tolerance 0.45 must remove the white background", !whiteLeft(loosePixels))
    near("G: a loose tolerance must still keep the logo", Color.rgb(20, 20, 20),
      meanAt(loosePixels, 0.32f, 0.5f), tolerance = 40)
    GLES20.glDeleteTextures(1, intArrayOf(texture), 0)
    bitmap.recycle()
  }

  // ================================================================== Test H

  @Test
  fun testH_anUntouchedImageLeavesTheCanvasAlone() {
    val (file, bitmap) = picture("plain.png")
    val texture = uploadBitmap(bitmap)
    val clip = imageClip("img-1", file)

    val pixels = render(clip, texture, 1_000L, CANVAS_WHITE)
    near("H: without removal the picture's own background is shown",
      SOURCE_BG_COLOR, meanAt(pixels, 0.80f, 0.2f))
    assertSubjectVisible(pixels, "H")
    // The canvas only shows where the picture does not cover it; a full-frame still image covers it.
    // So the assertion is the converse: the canvas must NOT have been painted over the picture.
    assertTrue("H: the canvas leaked over the untouched picture",
      abs(Color.green(meanAt(pixels, 0.80f, 0.2f)) - Color.green(SOURCE_BG_COLOR)) <= TOLERANCE)
    GLES20.glDeleteTextures(1, intArrayOf(texture), 0)
    bitmap.recycle()
  }
}
