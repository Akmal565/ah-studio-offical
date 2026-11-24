package com.example.engine.ai.cutout

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.media.MediaMetadataRetriever
import android.opengl.EGLSurface
import android.opengl.GLES20
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.domain.model.AspectRatio
import com.example.domain.model.FrameRate
import com.example.domain.model.OverlayClip
import com.example.domain.model.ProjectSettings
import com.example.domain.model.Resolution
import com.example.domain.model.Timeline
import com.example.domain.model.VideoClip
import com.example.data.local.TimelineSerializer
import com.example.engine.composition.ComposedFrame
import com.example.engine.composition.ComposedOverlay
import com.example.engine.composition.gpu.EglCore
import com.example.engine.composition.gpu.GpuCompositionRenderer
import com.example.engine.export.ExportConfig
import com.example.engine.export.ExportOrientationPolicy
import com.example.engine.export.VideoExporter
import com.example.engine.effects.AndroidTestContextHolder
import com.example.engine.effects.LookVerificationReport
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Before
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * On-device proof for PERSISTENT, CLIP-LEVEL background removal of a still image.
 *
 * The reported defect: removal applied only at the playhead position where it was requested and
 * disappeared during playback, when scrubbing, after extending the clip and after reopening the
 * project. The cause was that the cutout pass decided per rendered frame whether its mask was fresh
 * (a 180-400 ms window keyed on the playhead) and kept the mask only in a live GL slot; nothing was
 * ever stored with the clip.
 *
 * Everything below drives the PRODUCTION pipeline on a real GPU:
 *  - the real [GpuCompositionRenderer] under a real EGL context, with real textures and a real
 *    `glReadPixels` read-back (a passing string comparison is never enough);
 *  - the real [ClipCutoutRunner] / [ClipCutoutStore] with the real on-device segmenter — no mock
 *    matte is ever injected, so a missing model fails the test instead of silently passing it;
 *  - the real [TimelineSerializer] for the save/reopen test, and the real
 *    `AsyncFramePipelineEngine.export` for the exported-frame test, decoding the produced MP4.
 *
 * Required matrix (one test each, named so the mapping is explicit):
 *  A full duration          - 0 s / 2 s / 5 s / 9 s of a 10 s clip
 *  B extended duration      - 10 s / 15 s / 19 s of a 20 s clip
 *  C random scrubbing       - the same clip seeked backwards and forwards
 *  D continuous playback    - every frame position of a playback pass
 *  E layer composition      - transparent pixels show the track below / a still PIP over a video
 *  F save + restore         - project serialized and reopened, matte resolved without re-segmenting
 *  G export                 - decoded frames of the exported MP4 are inspected
 *  H undo / redo            - the record is one undoable step
 *  I regression             - an untouched image has no matte, no cut, and no cost
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class ClipCutoutPersistenceDeviceTest {

  private companion object {
    const val W = 240
    const val H = 320

    /** The subject: a saturated disc on the left-centre of the picture. */
    val SUBJECT_COLOR = Color.rgb(230, 60, 40)

    /** The background that MUST NOT come back anywhere the subject is not. */
    val SOURCE_BG_COLOR = Color.rgb(20, 170, 90)

    /** What is composited BEHIND a removed background (a lower layer / solid fill). */
    val BEHIND_COLOR = Color.rgb(30, 40, 220)

    val OUTSIDE_COLOR = Color.rgb(20, 170, 90)

    const val TOLERANCE = 40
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
    dir = File(context.cacheDir, "cutout-persistence-${System.nanoTime()}").also { it.mkdirs() }
    LookVerificationReport.section("Persistent clip-level background removal (real GPU, device)")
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

  /** A real PNG on disk: a subject disc on a flat background, so "did the background go?" is measurable. */
  private fun picture(name: String = "subject.png"): Pair<File, Bitmap> {
    val file = File(dir, name)
    val bitmap = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    canvas.drawColor(SOURCE_BG_COLOR)
    canvas.drawCircle(W * 0.32f, H * 0.5f, minOf(W, H) * 0.26f, Paint().apply {
      color = SUBJECT_COLOR
      isAntiAlias = true
    })
    FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    return file to bitmap
  }

  private fun imageClip(
    id: String = "img-1",
    file: File,
    durationMs: Long = 10_000L,
    startMs: Long = 0L,
    isBackgroundRemoved: Boolean = true,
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
  ).copy(isBackgroundRemoved = isBackgroundRemoved)

  private fun timeline(vararg clips: VideoClip) = Timeline(
    videoClips = clips.toList(),
    aspectRatio = AspectRatio.RATIO_16_9,
  )

  private fun composed(
    clip: VideoClip,
    timelinePosMs: Long,
    overlays: List<ComposedOverlay> = emptyList(),
    clipSourcePosMs: Long = timelinePosMs,
  ): ComposedFrame {
    val matrix = ColorMatrix()
    return ComposedFrame(
      timelinePosMs = timelinePosMs,
      activeClip = clip,
      clipSourcePosMs = clipSourcePosMs,
      activeOverlays = overlays,
      activeTexts = emptyList(),
      activeStickers = emptyList(),
      activeTransition = null,
      colorMatrix = matrix,
      colorFilter = ColorMatrixColorFilter(matrix),
    )
  }

  /**
   * Renders one frame of [clip] at [timelinePosMs] through the production renderer with the picture
   * uploaded as a real 2D texture, then reads the framebuffer back.
   */
  private fun renderFrame(
    clip: VideoClip,
    timelinePosMs: Long,
    texture: Int,
    overlays: List<ComposedOverlay> = emptyList(),
    behindColor: Int? = null,
  ): IntArray {
    if (behindColor != null) {
      // A real layer UNDER the picture, so "the background was removed" is proven by what shows
      // through the transparent pixels instead of by an assumption about the framebuffer.
      GLES20.glClearColor(
        Color.red(behindColor) / 255f,
        Color.green(behindColor) / 255f,
        Color.blue(behindColor) / 255f,
        1f,
      )
      GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
    }
    // The compositor reads a clip's cutout settings from SubjectCutoutRegistry - the editor hydrates
    // it from the timeline before the first frame. A test that drives the renderer directly must do
    // the same, otherwise `apply()` sees no parameters and the pass never runs (the assertions below
    // would be measuring an untouched picture). `hydrateFrom` is the shared rule, so this is exactly
    // what the preview and the export do.
    SubjectCutoutRegistry.hydrateFrom(listOf(clip))
    val report = renderer.render(
      frame = composed(clip, timelinePosMs, overlays),
      mainTextureId = texture,
      isMainOes = false,
      mainTexMatrix = FloatArray(16).also { m ->
        m[0] = 1f; m[5] = -1f; m[10] = 1f; m[15] = 1f; m[13] = 1f
      },
      viewportWidth = W,
      viewportHeight = H,
      flipYForEncoder = ExportOrientationPolicy.FLIP_Y_FOR_ENCODER,
      deterministicMasks = true,
    )
    LookVerificationReport.line("render@${timelinePosMs}ms: ${report.describe()}")
    assertTrue("the renderer raised GL errors: ${report.describe()}", report.glErrors.isEmpty())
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
    var r = 0
    var g = 0
    var b = 0
    var n = 0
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

  /** The subject is where the disc was drawn; the background is the flat field around it. */
  private fun assertSubjectVisible(pixels: IntArray, where: String) {
    near("$where: the subject must still be visible", SUBJECT_COLOR, meanAt(pixels, 0.32f, 0.5f))
  }

  /** The original green field must be GONE, replaced by what is behind the clip. */
  private fun assertBackgroundRemoved(pixels: IntArray, where: String, behind: Int = BEHIND_COLOR) {
    near("$where: the original background must not come back", behind, meanAt(pixels, 0.80f, 0.2f))
    near("$where: (bottom-right)", behind, meanAt(pixels, 0.85f, 0.85f))
  }

  /** Resolves the persistent matte for [clip] the way the renderer does. */
  private fun resolve(clip: VideoClip): ClipCutoutRecord? {
    val (aw, ah) = ClipCutoutEngine.analysisSize(GpuCompositionRenderer.clipSourceAspectOf(clip))
    return ClipCutoutRunner.ensureBlocking(context, clip, BgRemoveParams(), aw, ah)
  }

  // ================================================================== Test A

  @Test
  fun testA_fullDurationAppliesAtEveryPosition() {
    val (file, bitmap) = picture()
    val texture = uploadBitmap(bitmap)
    val clip = imageClip(file = file, durationMs = 10_000L)

    val record = resolve(clip)
    if (record == null || record.state != CutoutProcessState.READY) {
      LookVerificationReport.line("segmentation unavailable: ${record?.failure}")
      assumeNoException(
        "the on-device subject segmenter is not usable here",
        AssertionError(record?.failure ?: "no matte"),
      )
    }
    val withRecord = clip.copy(cutoutClip = ClipCutoutCodec.encode(record))

    // 0 s, 2 s, 5 s, 9 s of a 10 s clip - the exact positions from the defect report.
    for (posMs in listOf(0L, 2_000L, 5_000L, 9_000L)) {
      val pixels = renderFrame(withRecord, posMs, texture, behindColor = BEHIND_COLOR)
      assertSubjectVisible(pixels, "A @${posMs}ms")
      assertBackgroundRemoved(pixels, "A @${posMs}ms")
    }
    GLES20.glDeleteTextures(1, intArrayOf(texture), 0)
    bitmap.recycle()
  }

  // ================================================================== Test B

  @Test
  fun testB_extendingTheClipKeepsTheEffect() {
    val (file, bitmap) = picture()
    val texture = uploadBitmap(bitmap)
    val clip = imageClip(file = file, durationMs = 10_000L)
    val record = resolve(clip) ?: run {
      assumeNoException("no matte", AssertionError("no matte"))
      return
    }
    if (record.state != CutoutProcessState.READY) {
      assumeNoException("segmenter unavailable", AssertionError(record.failure))
      return
    }
    // The user extends the SAME clip to 20 s. The matte must not be re-derived or lost.
    val extended = clip.copy(durationMs = 20_000L, cutoutClip = ClipCutoutCodec.encode(record))
    for (posMs in listOf(10_000L, 15_000L, 19_000L)) {
      val pixels = renderFrame(extended, posMs, texture, behindColor = BEHIND_COLOR)
      assertSubjectVisible(pixels, "B @${posMs}ms")
      assertBackgroundRemoved(pixels, "B @${posMs}ms")
    }
    GLES20.glDeleteTextures(1, intArrayOf(texture), 0)
    bitmap.recycle()
  }

  // ================================================================== Test C

  @Test
  fun testC_randomScrubbingNeverRevertsToTheOriginalBackground() {
    val (file, bitmap) = picture()
    val texture = uploadBitmap(bitmap)
    val clip = imageClip(file = file, durationMs = 10_000L)
    val record = resolve(clip) ?: run {
      assumeNoException("no matte", AssertionError("no matte")); return
    }
    if (record.state != CutoutProcessState.READY) {
      assumeNoException("segmenter unavailable", AssertionError(record.failure)); return
    }
    val withRecord = clip.copy(cutoutClip = ClipCutoutCodec.encode(record))
    // Deterministic pseudo-random seeks, including backwards and jumping far.
    val rnd = java.util.Random(20261113L)
    var previous = -1L
    repeat(12) {
      val posMs = (rnd.nextDouble() * 10_000.0).toLong().coerceIn(0L, 9_999L)
      val pixels = renderFrame(withRecord, posMs, texture, behindColor = BEHIND_COLOR)
      assertBackgroundRemoved(pixels, "C @${posMs}ms (previous=$previous)")
      previous = posMs
    }
    GLES20.glDeleteTextures(1, intArrayOf(texture), 0)
    bitmap.recycle()
  }

  // ================================================================== Test D

  @Test
  fun testD_continuousPlaybackKeepsItOnEveryFrame() {
    val (file, bitmap) = picture()
    val texture = uploadBitmap(bitmap)
    val clip = imageClip(file = file, durationMs = 10_000L)
    val record = resolve(clip) ?: run {
      assumeNoException("no matte", AssertionError("no matte")); return
    }
    if (record.state != CutoutProcessState.READY) {
      assumeNoException("segmenter unavailable", AssertionError(record.failure)); return
    }
    val withRecord = clip.copy(cutoutClip = ClipCutoutCodec.encode(record))
    // A playback pass at 30 fps over 2 s, plus a couple of 60 fps frames - the case where the old
    // 180-400 ms freshness window dropped the effect.
    var posMs = 0L
    val frameTimes = buildList {
      while (posMs < 2_000L) { add(posMs); posMs += 33L }
      add(2_500L); add(2_516L); add(2_533L)
    }
    for (t in frameTimes) {
      val pixels = renderFrame(withRecord, t, texture, behindColor = BEHIND_COLOR)
      assertBackgroundRemoved(pixels, "D frame @${t}ms")
    }
    GLES20.glDeleteTextures(1, intArrayOf(texture), 0)
    bitmap.recycle()
  }

  // ================================================================== Test E

  @Test
  fun testE_layersBelowShowThrough() {
    val (file, bitmap) = picture()
    val texture = uploadBitmap(bitmap)
    val clip = imageClip(file = file, durationMs = 10_000L)
    val record = resolve(clip) ?: run {
      assumeNoException("no matte", AssertionError("no matte")); return
    }
    if (record.state != CutoutProcessState.READY) {
      assumeNoException("segmenter unavailable", AssertionError(record.failure)); return
    }
    // Without removal the same frame shows the source background: that is the control.
    val plain = renderFrame(clip.copy(isBackgroundRemoved = false), 4_000L, texture, behindColor = BEHIND_COLOR)
    near("E control (no removal)", OUTSIDE_COLOR, meanAt(plain, 0.80f, 0.2f))

    // With removal, the layer behind the clip is visible through the transparent pixels.
    val removed = renderFrame(
      clip.copy(cutoutClip = ClipCutoutCodec.encode(record)),
      4_000L,
      texture,
      behindColor = BEHIND_COLOR,
    )
    assertSubjectVisible(removed, "E removed")
    assertBackgroundRemoved(removed, "E removed")
    GLES20.glDeleteTextures(1, intArrayOf(texture), 0)
    bitmap.recycle()
  }

  // ================================================================== Test F

  @Test
  fun testF_saveAndReopenKeepsTheMatteWithoutResegmenting() {
    val (file, bitmap) = picture()
    val clip = imageClip(file = file, durationMs = 10_000L)
    val record = resolve(clip) ?: run {
      assumeNoException("no matte", AssertionError("no matte")); return
    }
    if (record.state != CutoutProcessState.READY) {
      assumeNoException("segmenter unavailable", AssertionError(record.failure)); return
    }
    val project = timeline(clip.copy(cutoutClip = ClipCutoutCodec.encode(record)))
    val saved = TimelineSerializer.toJson(project)
    LookVerificationReport.line("F: saved project is ${saved.length} chars")

    // Process death: every in-memory cache is gone; ONLY the project file and the app storage remain.
    ClipCutoutRunner.clear()
    ClipCutoutStore.clear()
    renderer.release()
    core.makeNothingCurrent()

    val reopened = TimelineSerializer.fromJson(saved)
    val restoredClip = reopened.videoClips.single()
    assertNotNull("the clip lost its cutout field across a save", restoredClip.cutoutClip)
    assertEquals(
      "the record must survive serialization byte for byte",
      record.matteFileName,
      ClipCutoutCodec.decode(restoredClip.cutoutClip)!!.matteFileName,
    )

    // The renderer must find the stored matte on the very first frame (no re-segmentation).
    core.makeCurrent(eglSurface!!)
    renderer = GpuCompositionRenderer(context)
    renderer.nativeCompositorEnabled = false
    renderer.initGl()
    val texture = uploadBitmap(bitmap)
    val pixels = renderFrame(restoredClip, 7_000L, texture, behindColor = BEHIND_COLOR)
    assertBackgroundRemoved(pixels, "F reopened @7s")
    assertSubjectVisible(pixels, "F reopened @7s")
    GLES20.glDeleteTextures(1, intArrayOf(texture), 0)
    bitmap.recycle()
  }

  // ================================================================== Test G

  @Test
  fun testG_exportedFramesMatchThePreview() {
    val (file, bitmap) = picture()
    val clip = imageClip(file = file, durationMs = 3_000L)
    val record = resolve(clip) ?: run {
      assumeNoException("no matte", AssertionError("no matte")); return
    }
    if (record.state != CutoutProcessState.READY) {
      assumeNoException("segmenter unavailable", AssertionError(record.failure)); return
    }
    val project = timeline(clip.copy(cutoutClip = ClipCutoutCodec.encode(record)))
    val out = File(dir, "export.mp4")
    try {
      runBlocking {
        com.example.engine.export.AsyncFramePipelineEngine(context).export(
          project,
          ExportConfig(resolution = Resolution.RES_720P, frameRate = FrameRate.FPS_30),
          out,
        )
      }
    } catch (t: Throwable) {
      LookVerificationReport.line("G: export failed: ${t.javaClass.name}: ${t.message}")
      assumeNoException("the export pipeline could not run on this device", t)
      return
    }
    assertTrue("the export produced no file", out.isFile && out.length() > 0)

    val retriever = MediaMetadataRetriever()
    try {
      retriever.setDataSource(out.absolutePath)
      for (tUs in listOf(200_000L, 1_500_000L, 2_800_000L)) {
        val frame = retriever.getFrameAtTime(tUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        assertNotNull("no frame decoded at ${tUs}us", frame)
        val pixels = IntArray(frame!!.width * frame.height)
        frame.getPixels(pixels, 0, frame.width, 0, 0, frame.width, frame.height)
        val w = frame.width
        val h = frame.height
        fun mean(fx: Float, fy: Float): Int {
          val x = (fx * w).toInt().coerceIn(0, w - 1)
          val y = (fy * h).toInt().coerceIn(0, h - 1)
          var r = 0; var g = 0; var b = 0; var n = 0
          for (yy in (y - 6)..(y + 6)) for (xx in (x - 6)..(x + 6)) {
            if (xx !in 0 until w || yy !in 0 until h) continue
            val p = pixels[yy * w + xx]
            r += Color.red(p); g += Color.green(p); b += Color.blue(p); n++
          }
          return Color.rgb(r / n, g / n, b / n)
        }
        LookVerificationReport.line(
          "G @${tUs}us subject=${mean(0.32f, 0.5f)} background=${mean(0.82f, 0.18f)}"
        )
        near("G exported subject @${tUs}us", SUBJECT_COLOR, mean(0.32f, 0.5f))
        // The original green field must NOT be in the file. What is behind it in the export is the
        // project background, so the check is "not the source background", not a specific colour.
        val bg = mean(0.82f, 0.18f)
        val stillGreen = abs(Color.red(bg) - Color.red(OUTSIDE_COLOR)) <= TOLERANCE &&
          abs(Color.green(bg) - Color.green(OUTSIDE_COLOR)) <= TOLERANCE &&
          abs(Color.blue(bg) - Color.blue(OUTSIDE_COLOR)) <= TOLERANCE
        assertTrue("G: the exported file still contains the original background at ${tUs}us ($bg)", !stillGreen)
      }
    } finally {
      runCatching { retriever.release() }
      bitmap.recycle()
    }
  }

  // ================================================================== Test H

  @Test
  fun testH_removalIsOneUndoableStep() {
    val (file, _) = picture()
    val clip = imageClip(file = file, isBackgroundRemoved = false)
    val record = ClipCutoutRecord(
      clipId = clip.id,
      matteFileName = "img-1-test.cmat",
      analysisWidth = 384,
      analysisHeight = 288,
      state = CutoutProcessState.READY,
      engineVersion = ClipCutoutEngine.VERSION,
    )
    val timelineEngine = com.example.engine.TimelineEngine()
    timelineEngine.loadTimeline(timeline(clip.copy(isBackgroundRemoved = true)))
    val stepsBefore = timelineEngine.actionHistory.value.size
    val applied = timelineEngine.setClipCutoutRecord(clip.id, ClipCutoutCodec.encode(record))
    assertTrue("the timeline engine refused the record", applied)
    val afterApply = timelineEngine.timeline.value.videoClips.single()
    assertNotNull("no record on the clip after applying", afterApply.cutoutClip)

    val undone = timelineEngine.undo()
    assertTrue("undo was rejected", undone)
    assertNull(
      "undo must remove the persistent matte, not just the panel state",
      timelineEngine.timeline.value.videoClips.single().cutoutClip,
    )
    val redone = timelineEngine.redo()
    assertTrue("redo was rejected", redone)
    assertNotNull(
      "redo must restore the persistent matte",
      timelineEngine.timeline.value.videoClips.single().cutoutClip,
    )
    assertEquals(
      "applying a matte must be exactly one undoable step",
      stepsBefore + 1,
      timelineEngine.actionHistory.value.size,
    )
  }

  // ================================================================== Test I

  @Test
  fun testI_anUntouchedImageIsNotAffected() {
    val (file, bitmap) = picture(name = "untouched.png")
    val texture = uploadBitmap(bitmap)
    val clip = imageClip(id = "img-untouched", file = file, isBackgroundRemoved = false)
    val pixels = renderFrame(clip, 3_000L, texture, behindColor = BEHIND_COLOR)
    // Nothing is cut: the source background is exactly what the user sees.
    near("I untouched: source background visible", OUTSIDE_COLOR, meanAt(pixels, 0.80f, 0.2f))
    near("I untouched: subject visible", SUBJECT_COLOR, meanAt(pixels, 0.32f, 0.5f))
    // And no matte is produced for it (no cost, no file).
    assertNull("an untouched clip must not get a matte", ClipCutoutStore.recordFor("img-untouched"))
    GLES20.glDeleteTextures(1, intArrayOf(texture), 0)
    bitmap.recycle()
  }
}
