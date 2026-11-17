package com.example.engine.retouch

import android.opengl.GLES20
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ahstudio.face.core.FaceBounds
import com.ahstudio.face.core.FaceRotation
import com.ahstudio.face.core.FaceTrackId
import com.ahstudio.face.core.FaceTrackState
import com.ahstudio.face.core.TrackedFace
import com.ahstudio.face.deformation.FaceWarpMapper
import com.example.engine.composition.gpu.RetouchStage
import com.example.engine.effects.AndroidTestContextHolder
import com.example.engine.effects.LookGpuHarness
import com.example.engine.effects.LookVerificationReport
import com.example.engine.retouch.core.RetouchCatalog
import com.example.engine.retouch.core.RetouchPresets
import com.example.engine.retouch.detection.RetouchDetection
import com.example.engine.retouch.mesh.RetouchFaceMesh
import com.example.engine.retouch.mesh.RetouchFaceSource
import com.example.engine.retouch.mesh.RetouchFallbackMesh
import com.example.engine.retouch.state.RetouchState
import com.example.domain.model.VideoClip
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * DEVICE-SCALE regression test for the 2026-11-11 root cause.
 *
 * The old skin shader blurred at fixed 1-3 FRAME texels. The existing pixel-diff suite renders
 * at 160px, where a face is ~70px wide and 3 texels are ~4.3% of the face - visible, so the
 * gate passed. On a real 1080p+ preview/export a face is 300-400px wide and the same 3 texels
 * are ~0.9% of the face: numerically present, visually DEAD (the user's "tapping a preset does
 * nothing"). This suite renders at 720px (face = 317px wide, phone-scale proportion) through
 * the PRODUCTION RetouchStage on the real GLES driver and asserts the presets stay clearly
 * visible there. A fixed-texel regression drops the deltas ~4-8x and fails immediately.
 */
@RunWith(AndroidJUnit4::class)
class SkinRetouchDeviceScaleInstrumentedTest {

  companion object {
    // 720px square: face box 0.28..0.72 -> 317px wide, the same face-to-frame proportion as a
    // 1080p phone preview. SwiftShader cost is one frame per preset - acceptable.
    private const val SIZE = 720
    private const val CLIP_ID = "gpu-skin-device-scale-clip"

    private const val FACE_L = 0.28f
    private const val FACE_T = 0.22f
    private const val FACE_R = 0.72f
    private const val FACE_B = 0.78f
    private const val EYE_Y_FRAC = 0.40f

    private val FACE_W = (FACE_R - FACE_L) * SIZE
    private val FACE_H = (FACE_B - FACE_T) * SIZE
    private val FX0 = FACE_L * SIZE; private val FX1 = FACE_R * SIZE
    private val FY0 = FACE_T * SIZE; private val FY1 = FACE_B * SIZE
    private val FACE_CX = (FX0 + FX1) / 2f
    private val EYE_Y = FY0 + FACE_H * EYE_Y_FRAC
    private val EYE_LX = FACE_CX - FACE_W * 0.22f
    private val EYE_RX = FACE_CX + FACE_W * 0.22f
  }

  private var harness: LookGpuHarness? = null
  private lateinit var stage: RetouchStage
  private lateinit var clip: VideoClip
  private lateinit var placement: FaceWarpMapper.Placement
  private lateinit var faceMesh: RetouchFaceMesh
  private var srcTex: Int = 0
  private var savedMeshSource: RetouchFaceSource? = null
  private var savedBoxSource: com.ahstudio.face.deformation.FaceWarpFaceSource? = null
  private lateinit var sourceRgba: ByteArray

  private class StaticMeshSource(private val meshes: List<RetouchFaceMesh>) : RetouchFaceSource {
    override fun meshAt(clipId: String, sourceTimeUs: Long, blocking: Boolean): List<RetouchFaceMesh> = meshes
    override fun warmAll(clipId: String, timesUs: List<Long>, deadlineMs: Long): Int = meshes.size
  }

  @Before
  fun setUp() {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    AndroidTestContextHolder.context = instrumentation.targetContext
    LookVerificationReport.section("Skin Retouch DEVICE-SCALE pixel diff (real RetouchStage, 720px face=317px)")
    LookVerificationReport.line("device=${android.os.Build.MODEL} sdk=${android.os.Build.VERSION.SDK_INT}")
    try {
      harness = LookGpuHarness(size = SIZE)
    } catch (t: Throwable) {
      LookVerificationReport.line("EGL/GLES unavailable: ${t.javaClass.simpleName}: ${t.message}")
      assumeNoException(t)
    }
    harness!!.makeCurrent()

    RetouchEngineHost.resetForTest()
    savedMeshSource = RetouchDetection.meshSource
    savedBoxSource = RetouchDetection.boxSource
    faceMesh = RetouchFallbackMesh.fromTrackedFace(
      TrackedFace(
        trackId = FaceTrackId(11), detectorTrackId = null, timestampUs = 0L,
        bounds = FaceBounds(FACE_L, FACE_T, FACE_R, FACE_B),
        rotation = FaceRotation(0f, 0f, 0f), landmarks = null, classification = null,
        confidence = 0.99f, state = FaceTrackState.DETECTED, interOcular = 0.12f,
      ),
      "face_1",
    )
    RetouchDetection.meshSource = StaticMeshSource(listOf(faceMesh))
    RetouchDetection.boxSource = null
    RetouchRenderFeedback.reset()

    sourceRgba = skinFrame()
    srcTex = uploadRgba(sourceRgba)
    stage = RetouchStage()
    clip = VideoClip(
      id = CLIP_ID, name = "gpu_skin_device_scale.mp4",
      width = SIZE, height = SIZE, durationMs = 1_000L, sourceEndMs = 1_000L,
    )
    placement = FaceWarpMapper.Placement(SIZE, SIZE, 0, 0f, 1f, 1f, 0f, 0f)
  }

  @After
  fun tearDown() {
    if (harness == null) return
    runCatching { stage.release() }
    RetouchDetection.meshSource = savedMeshSource
    RetouchDetection.boxSource = savedBoxSource
    RetouchEngineHost.resetForTest()
    RetouchRenderFeedback.reset()
    runCatching { harness!!.close() }
    harness = null
  }

  /**
   * Device-scale skin fixture: HF pore noise, LF gradient, medium-scale tone blotch, red
   * blemish blobs, an acne blob, forehead wrinkle lines and dark under-eye crescents placed
   * INSIDE the production under-eye bands (0.06..0.22 faceH below the iris). Background is a
   * cool blue-grey the skin mask must never touch.
   */
  private fun skinFrame(): ByteArray {
    var seed = 0x5EED4321L
    fun rnd(): Float {
      seed = seed * 6364136223846793005L + 1442695040888963407L
      return ((seed shr 33) and 0xFFFFL).toFloat() / 65535f - 0.5f
    }
    fun blob(x: Float, y: Float, cx: Float, cy: Float, r: Float): Float {
      val dx = (x - cx) / r; val dy = (y - cy) / r
      return maxOf(0f, 1f - (dx * dx + dy * dy))
    }
    val foreheadY = FY0 + FACE_H * 0.16f
    val px = ByteArray(SIZE * SIZE * 4)
    var i = 0
    for (y in 0 until SIZE) for (x in 0 until SIZE) {
      val fx = x + 0.5f; val fy = y + 0.5f
      val inFace = fx >= FX0 && fx <= FX1 && fy >= FY0 && fy <= FY1
      val noise = rnd() * 44f
      val r: Float; val g: Float; val b: Float
      if (inFace) {
        val grad = ((fx - FACE_CX) / FACE_W) * 12f
        val blemish = 46f * blob(fx, fy, FX0 + FACE_W * 0.30f, FY0 + FACE_H * 0.55f, FACE_H * 0.0102f) +
          38f * blob(fx, fy, FACE_CX + FACE_W * 0.08f, FY0 + FACE_H * 0.68f, FACE_H * 0.0084f)
        val acne = 40f * blob(fx, fy, FX0 + FACE_W * 0.68f, FY0 + FACE_H * 0.50f, FACE_H * 0.0074f)
        val toneBlotch = 18f * blob(fx, fy, FX0 + FACE_W * 0.62f, FY0 + FACE_H * 0.30f, FACE_H * 0.041f)
        val wrinkle = if (abs(fy - (foreheadY + FACE_H * 0.0056f)) < 0.9f ||
          abs(fy - (foreheadY + FACE_H * 0.0167f)) < 0.9f) 34f else 0f
        val bagL = 34f * blob(fx, fy, EYE_LX, EYE_Y + FACE_H * 0.13f, FACE_H * 0.020f)
        val bagR = 34f * blob(fx, fy, EYE_RX, EYE_Y + FACE_H * 0.13f, FACE_H * 0.020f)
        r = 224f + noise + grad - blemish * 0.9f - acne * 0.1f - toneBlotch - wrinkle - bagL - bagR
        g = 180f + noise * 1.1f + grad * 0.4f - blemish * 0.55f - acne * 0.75f - toneBlotch * 0.33f - (bagL + bagR) * 0.6f
        b = 152f + noise + grad * 0.2f - blemish * 0.45f - acne * 0.8f - toneBlotch * 0.22f - (bagL + bagR) * 0.45f
      } else {
        val bg = rnd() * 12f
        r = 72f + bg; g = 92f + bg; b = 120f + bg
      }
      px[i++] = r.coerceIn(0f, 255f).toInt().toByte()
      px[i++] = g.coerceIn(0f, 255f).toInt().toByte()
      px[i++] = b.coerceIn(0f, 255f).toInt().toByte()
      px[i++] = 0xFF.toByte()
    }
    return px
  }

  // ---------------------------------------------------------------------------- GL plumbing

  private fun uploadRgba(pixels: ByteArray): Int {
    val ids = IntArray(1); GLES20.glGenTextures(1, ids, 0)
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    val buf = ByteBuffer.allocateDirect(pixels.size).order(ByteOrder.nativeOrder())
    buf.put(pixels); buf.position(0)
    GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, SIZE, SIZE, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
    return ids[0]
  }

  private fun readTexture(tex: Int): ByteArray {
    val fb = IntArray(1); GLES20.glGenFramebuffers(1, fb, 0)
    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fb[0])
    GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, tex, 0)
    val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
    check(status == GLES20.GL_FRAMEBUFFER_COMPLETE) { "readback FBO incomplete: 0x${Integer.toHexString(status)}" }
    GLES20.glViewport(0, 0, SIZE, SIZE)
    val buf = ByteBuffer.allocateDirect(SIZE * SIZE * 4).order(ByteOrder.nativeOrder())
    GLES20.glReadPixels(0, 0, SIZE, SIZE, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    GLES20.glDeleteFramebuffers(1, fb, 0)
    buf.position(0)
    val out = ByteArray(SIZE * SIZE * 4)
    val row = ByteArray(SIZE * 4)
    for (y in 0 until SIZE) {
      buf.position((SIZE - 1 - y) * SIZE * 4)
      buf.get(row)
      System.arraycopy(row, 0, out, y * SIZE * 4, row.size)
    }
    buf.position(0)
    return out
  }

  private fun gpuBaseline(): ByteArray = readTexture(srcTex)

  private fun renderWith(state: RetouchState): Pair<Int, ByteArray> {
    RetouchEngineHost.applyToEngine(CLIP_ID, state)
    val outTex = stage.apply(
      clip = clip, timelinePosMs = 0L, srcTex = srcTex, width = SIZE, height = SIZE,
      blocking = false, transform = null, placementOverride = placement,
    )
    assertTrue("stage must return a valid texture", outTex > 0)
    return outTex to readTexture(outTex)
  }

  private fun presetState(toolId: String): RetouchState =
    RetouchPresets.applyToState(RetouchState(), RetouchState.FACE_PRIMARY, RetouchPresets.configFor(toolId)!!)

  // ------------------------------------------------------------------------------- metrics

  private fun meanAbsDelta(a: ByteArray, b: ByteArray, pixels: IntArray): Float {
    var sum = 0.0
    for (p in pixels) {
      val o = p * 4
      sum += maxOf(
        abs((a[o].toInt() and 0xFF) - (b[o].toInt() and 0xFF)),
        abs((a[o + 1].toInt() and 0xFF) - (b[o + 1].toInt() and 0xFF)),
        abs((a[o + 2].toInt() and 0xFF) - (b[o + 2].toInt() and 0xFF)),
      )
    }
    return (sum / pixels.size).toFloat()
  }

  private fun changedFraction(a: ByteArray, b: ByteArray, pixels: IntArray, threshold: Int): Float {
    var changed = 0
    for (p in pixels) {
      val o = p * 4
      val d = maxOf(
        abs((a[o].toInt() and 0xFF) - (b[o].toInt() and 0xFF)),
        abs((a[o + 1].toInt() and 0xFF) - (b[o + 1].toInt() and 0xFF)),
        abs((a[o + 2].toInt() and 0xFF) - (b[o + 2].toInt() and 0xFF)),
      )
      if (d >= threshold) changed++
    }
    return changed.toFloat() / pixels.size
  }

  private fun facePixels(): IntArray {
    val out = ArrayList<Int>(SIZE * SIZE / 4)
    val x0 = (FACE_L * SIZE + 3).toInt(); val x1 = (FACE_R * SIZE - 3).toInt()
    val y0 = (FACE_T * SIZE + 3).toInt(); val y1 = (FACE_B * SIZE - 3).toInt()
    for (y in y0 until y1) for (x in x0 until x1) out.add(y * SIZE + x)
    return out.toIntArray()
  }

  private fun cornerPixels(): IntArray {
    val out = ArrayList<Int>(4 * 12 * 12)
    val m = 12
    for (y in 0 until m) for (x in 0 until m) {
      out.add(y * SIZE + x); out.add(y * SIZE + (SIZE - 1 - x))
      out.add((SIZE - 1 - y) * SIZE + x); out.add((SIZE - 1 - y) * SIZE + (SIZE - 1 - x))
    }
    return out.toIntArray()
  }

  private fun underEyeStrip(): IntArray {
    val out = ArrayList<Int>()
    for (ex in floatArrayOf(EYE_LX, EYE_RX))
      for (y in (EYE_Y + FACE_H * 0.075f).toInt()..(EYE_Y + FACE_H * 0.185f).toInt())
        for (x in (ex - FACE_W * 0.05f).toInt()..(ex + FACE_W * 0.05f).toInt())
          if (x in 0 until SIZE && y in 0 until SIZE) out.add(y * SIZE + x)
    return out.toIntArray()
  }

  // ---------------------------------------------------------------------------------- tests

  /**
   * THE device-scale proof: the presets a user taps on a phone must move REAL face pixels at
   * phone-scale geometry on the REAL GLES driver, and the background must stay original.
   * Floors are ~3-4x below the calibrated JVM measurements to absorb SwiftShader numerics.
   */
  @Test
  fun skinPresetsStayVisibleAtDeviceScaleFaceResolution() {
    val face = facePixels(); val corners = cornerPixels()
    val baseline = gpuBaseline()

    // smooth: the flagship "does tapping do anything" preset.
    var rendered = renderWith(presetState("smooth"))
    var outPx = rendered.second
    var inMean = meanAbsDelta(baseline, outPx, face)
    var inChanged = changedFraction(baseline, outPx, face, 4)
    var cornerMean = meanAbsDelta(baseline, outPx, corners)
    LookVerificationReport.line(
      "device-scale smooth: changed>=4lsb ${"%.1f".format(inChanged * 100f)}%, mean=${"%.2f".format(inMean)}/255, corners=${"%.3f".format(cornerMean)}")
    assertTrue("smooth must visibly change the face at device scale (changed=$inChanged)", inChanged >= 0.15f)
    assertTrue("smooth face change must be measurable (mean=$inMean)", inMean >= 1.5f)
    assertTrue("background must stay original (corners=$cornerMean)", cornerMean <= 1.0f)

    // tone_even: the chroma correction must survive device-scale radii.
    outPx = renderWith(presetState("tone_even")).second
    inMean = meanAbsDelta(baseline, outPx, face)
    inChanged = changedFraction(baseline, outPx, face, 4)
    LookVerificationReport.line("device-scale tone_even: changed=${"%.1f".format(inChanged * 100f)}%, mean=${"%.2f".format(inMean)}")
    assertTrue("tone_even must be visible at device scale (mean=$inMean)", inMean >= 1.5f)
    assertTrue("tone_even must change much of the face (changed=$inChanged)", inChanged >= 0.20f)

    // detail: the strongest face-wide preset - must stay strong.
    outPx = renderWith(presetState("detail")).second
    inMean = meanAbsDelta(baseline, outPx, face)
    LookVerificationReport.line("device-scale detail: mean=${"%.2f".format(inMean)}")
    assertTrue("detail must be visible at device scale (mean=$inMean)", inMean >= 2.0f)

    // dark_circle: band-localized - the strip IS the proof.
    val strip = underEyeStrip()
    outPx = renderWith(presetState("dark_circle")).second
    val stripMean = meanAbsDelta(baseline, outPx, strip)
    val stripChanged = changedFraction(baseline, outPx, strip, 3)
    cornerMean = meanAbsDelta(baseline, outPx, corners)
    LookVerificationReport.line(
      "device-scale dark_circle strip: changed>=3lsb ${"%.1f".format(stripChanged * 100f)}%, mean=${"%.2f".format(stripMean)}")
    assertTrue("dark_circle must lift the under-eye bands at device scale (stripMean=$stripMean)", stripMean >= 0.8f)
    assertTrue("dark_circle strip change must be measurable (changed=$stripChanged)", stripChanged >= 0.10f)
    assertTrue("background must stay original (corners=$cornerMean)", cornerMean <= 1.0f)

    // blemish + wrinkle + acne: localized corrections must still fire on their structures.
    for (tool in listOf("blemish", "wrinkle", "acne")) {
      outPx = renderWith(presetState(tool)).second
      val m = meanAbsDelta(baseline, outPx, face)
      val c = changedFraction(baseline, outPx, face, 4)
      LookVerificationReport.line("device-scale $tool: changed=${"%.1f".format(c * 100f)}%, mean=${"%.2f".format(m)}")
      assertTrue("$tool must reach its target structures at device scale (changed=$c)", c >= 0.02f)
    }

    val snap = RetouchRenderFeedback.snapshot()
    assertTrue("the last pass must report a CHANGED output", snap.changed)
    assertEquals("the last pass must report the detected face", 1, snap.faceCount)
    LookVerificationReport.line("PASS: skin presets remain clearly visible at device-scale face resolution")
  }

  /** The LF reference texture must be a real blur, not garbage: an identity blur would leave the v3 shader's outColor == src (zero visible change). */
  @Test
  fun skinPassProducesFaceRelativeChangeNotFrameRelativeResidue() {
    // The old shader's signature failure: at device scale the total change collapsed to
    // ~0.5/255. If this regression returns, the smooth preset here measures < 1/255 while the
    // 160px suite still passes - exactly the split that hid the bug from CI.
    val face = facePixels()
    val baseline = gpuBaseline()
    val (_, outPx) = renderWith(presetState("smooth"))
    val d = meanAbsDelta(baseline, outPx, face)
    LookVerificationReport.line("resolution-independence guard: smooth mean at ${SIZE}px = ${"%.2f".format(d)}/255")
    assertTrue(
      "RESOLUTION-DEPENDENCE REGRESSION: smooth mean=$d at ${SIZE}px - the blur radii stopped scaling with the face",
      d >= 1.0f,
    )
  }
}
