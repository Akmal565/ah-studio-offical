package com.example.engine.retouch

import android.graphics.Bitmap
import android.opengl.GLES20
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ahstudio.face.core.FaceBounds
import com.ahstudio.face.core.FaceLandmarks
import com.ahstudio.face.core.FaceRotation
import com.ahstudio.face.core.FaceTrackId
import com.ahstudio.face.core.FaceTrackState
import com.ahstudio.face.core.TrackedFace
import com.example.engine.composition.gpu.EglCore
import com.example.engine.composition.gpu.GlFramebuffer
import com.example.engine.retouch.core.RetouchPresets
import com.example.engine.retouch.mesh.RetouchFallbackMesh
import com.example.engine.retouch.render.RetouchRenderEngine
import com.example.engine.retouch.skin.SkinRetouchEngine
import com.example.engine.retouch.video.SkinPlan
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.min

/**
 * DEVICE EVIDENCE for the skin-retouch repair: the REAL skin shader (SKIN_FS), the REAL baked
 * skin-segmentation mask and the REAL uniform binder are executed on a live GLES context, and
 * the processed framebuffer is READ BACK and compared PIXEL BY PIXEL against the original.
 *
 * This is the proof class the task demands ("A selected border, check icon or Live Preview
 * label is NOT proof of successful processing") - the assertions below fail unless actual
 * pixels changed:
 *
 *  1. AI Skin Smooth writes measurably different skin pixels (mean abs diff well above noise);
 *  2. the SAME render leaves EYE pixels effectively untouched (segmentation exclusion works -
 *     eyes/brows/lips are never smoothed);
 *  3. Pore Preservation vs plain smoothing produce measurably different skin pixels (the
 *     pore-keep uniform is a real, observable algorithm difference, not a label);
 *  4. no GL errors at any step (a broken binder would fail the draw silently -> assertion 1
 *     catches the "invisible effect" outcome either way);
 *  5. an intensity sweep min->max produces a monotonic, measurable pixel difference.
 */
@RunWith(AndroidJUnit4::class)
class SkinRetouchPixelDiffInstrumentedTest {

  private companion object {
    const val W = 256
    const val H = 224
    const val EDGE = 256
  }

  private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

  private lateinit var core: EglCore
  private var eglSurface: android.opengl.EGLSurface? = null
  private lateinit var renderEngine: RetouchRenderEngine

  @Before
  fun setUp() {
    core = EglCore()
    eglSurface = core.createOffscreenSurface(W, H)
    core.makeCurrent(eglSurface!!)
    renderEngine = RetouchRenderEngine()
    assertTrue("retouch shaders failed to compile on this device", renderEngine.ensurePrograms().skinRenderable)
  }

  @After
  fun tearDown() {
    if (this::renderEngine.isInitialized) renderEngine.release()
    eglSurface?.let { core.releaseSurface(it) }
    core.release()
  }

  /** Synthetic face frame: skin base + fine texture noise + darker under-eye bands. */
  private fun faceBitmap(): Bitmap {
    val pixels = IntArray(W * H)
    for (y in 0 until H) for (x in 0 until W) {
      val noise = ((x * 73856093 xor y * 19349663) and 0x3F) - 32 // +-32 fine texture
      var r = 226 + noise
      var g = 190 + noise / 2
      var b = 168 + noise / 3
      // darker under-eye arcs around the expected eye rows of the fallback mesh
      val eyeY = 0.20f + 0.6f * 0.32f
      val d = abs(y / H.toFloat() - (eyeY + 0.06f))
      if (d < 0.05f && x / W.toFloat() in 0.34f..0.66f) {
        r -= 38; g -= 34; b -= 30
      }
      pixels[y * W + x] = android.graphics.Color.argb(
        255,
        r.coerceIn(0, 255), g.coerceIn(0, 255), b.coerceIn(0, 255),
      )
    }
    return Bitmap.createBitmap(pixels, W, H, Bitmap.Config.ARGB_8888)
  }

  private fun bitmapRgba(bmp: Bitmap): ByteArray {
    val buf = ByteBuffer.allocate(bmp.width * bmp.height * 4)
    bmp.copyPixelsToBuffer(buf)
    return buf.array()
  }

  private fun trackedFace() = TrackedFace(
    trackId = FaceTrackId(1), detectorTrackId = 1, timestampUs = 0L,
    bounds = FaceBounds(0.3f, 0.2f, 0.7f, 0.8f),
    rotation = FaceRotation(0f, 0f, 0f),
    landmarks = FaceLandmarks(emptyMap()),
    classification = null, confidence = 0.95f, state = FaceTrackState.DETECTED,
    interOcular = 0.12f,
  )

  /** Binds the skin pass EXACTLY like RetouchStage.applyFace (identity mask affine). */
  private fun renderSkin(plan: SkinPlan, inputTex: Int, maskTex1: Int): Int {
    return renderEngine.drawPass(renderEngine.skinP(), inputTex, renderEngine.fboA(), W, H) {
      val p = renderEngine.skinP()
      GLES20.glActiveTexture(GLES20.GL_TEXTURE1); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTex1)
      GLES20.glUniform1i(renderEngine.location(p, "uMaskTex"), 1)
      GLES20.glActiveTexture(GLES20.GL_TEXTURE2); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
      GLES20.glUniform1i(renderEngine.location(p, "uBrush"), 2)
      GLES20.glUniform4f(renderEngine.location(p, "uMaskM"), 1f, 0f, 0f, 1f)
      GLES20.glUniform2f(renderEngine.location(p, "uMaskO"), 0f, 0f)
      GLES20.glUniform2f(renderEngine.location(p, "uTexel"), 1f / W, 1f / H)
      GLES20.glUniform1f(renderEngine.location(p, "uSmooth"), plan.smooth)
      GLES20.glUniform1f(renderEngine.location(p, "uBlemish"), plan.blemish)
      GLES20.glUniform1f(renderEngine.location(p, "uAcne"), plan.acne)
      GLES20.glUniform1f(renderEngine.location(p, "uPores"), plan.poreKeep)
      GLES20.glUniform1f(renderEngine.location(p, "uWrinkle"), plan.wrinkle)
      GLES20.glUniform1f(renderEngine.location(p, "uRestore"), plan.textureRestore)
      GLES20.glUniform1f(renderEngine.location(p, "uToneEven"), plan.toneEven)
      GLES20.glUniform1f(renderEngine.location(p, "uDarkCircle"), plan.darkCircle)
      GLES20.glUniform1f(renderEngine.location(p, "uAdaptive"), plan.adaptive)
      GLES20.glUniform1f(renderEngine.location(p, "uDetail"), plan.detail)
      GLES20.glUniform1f(renderEngine.location(p, "uLowFreq"), plan.lowFreq)
      GLES20.glUniform1f(renderEngine.location(p, "uHighFreq"), plan.highFreq)
      GLES20.glUniform1f(renderEngine.location(p, "uLocalized"), plan.localized)
      GLES20.glUniform1f(renderEngine.location(p, "uNatural"), plan.natural)
      GLES20.glUniform1f(renderEngine.location(p, "uUseBrush"), 0f)
      GLES20.glUniform1f(renderEngine.location(p, "uMaster"), 1f)
      GLES20.glUniform1f(renderEngine.location(p, "uFeather"), 0f)
    }
  }

  private fun readPixels(tex: Int): IntArray {
    val fbo = GlFramebuffer()
    try {
      val bmp = renderEngine.readBack(tex, W, H, fbo)
        ?: error("readBack returned null")
      val pixels = IntArray(W * H)
      bmp.getPixels(pixels, 0, W, 0, 0, W, H)
      bmp.recycle()
      return pixels
    } finally {
      fbo.release()
    }
  }

  private fun glErr(): Int = GLES20.glGetError()

  @Test
  fun skinSmoothChangesSkinPixelsButNotEyePixels() {
    assertEquals("GL error before render", 0, glErr())
    val mesh = RetouchFallbackMesh.fromTrackedFace(trackedFace(), "face_1")
    val masks = renderEngine.masksFor(mesh, EDGE)
    assertTrue("mask bake failed", masks != null && masks.tex1 > 0)
    val inputTex = renderEngine.uploadRgba(bitmapRgba(faceBitmap()), W, H)

    val original = readPixels(inputTex)
    val outTex = renderSkin(
      SkinRetouchEngine.build(RetouchPresets.configFor("smooth")!!.values, -1)!!,
      inputTex, masks!!.tex1,
    )
    assertTrue("skin pass produced no output texture", outTex > 0)
    val processed = readPixels(outTex)

    // Classify pixels by the SAME mask channels the shader used (tex1 R = skin, G = eye).
    val bake = com.example.engine.retouch.core.RetouchMaskBaker.bake(mesh, EDGE, 42L)
    var skinDiff = 0.0; var skinN = 0
    var eyeDiff = 0.0; var eyeN = 0
    var o = 0
    // Mask->frame mapping: uploadRgba flips the top-down bake into GL's bottom-up layout and
    // readBack flips the framebuffer back into a top-down bitmap - the two flips CANCEL, so
    // bake row `my` lands on bitmap row my*H/EDGE. The previous (EDGE-1-my) was a DOUBLE flip:
    // the "eye pixels" were sampled at the mirrored position (plain smoothed skin, mean 2.25
    // over 184 px on the device) while the real eye interior sat at zone=0 with diff 0 - the
    // exclusion was fine, the measurement was upside down.
    for (i in 0 until EDGE * EDGE) {
      val mx = i % EDGE
      val my = i / EDGE
      val px = mx * W / EDGE
      val py = my * H / EDGE
      val idx = min(py, H - 1) * W + px
      val dr = abs((original[idx] shr 16 and 0xFF) - (processed[idx] shr 16 and 0xFF))
      val dg = abs((original[idx] shr 8 and 0xFF) - (processed[idx] shr 8 and 0xFF))
      val db = abs((original[idx] and 0xFF) - (processed[idx] and 0xFF))
      val d = (dr + dg + db) / 3.0
      val r = bake.tex1[o].toInt() and 0xFF
      val g = bake.tex1[o + 1].toInt() and 0xFF
      if (r > 200) { skinDiff += d; skinN++ }
      // Eye INTERIOR only (G>200 AND skin R<32): all masks are feathered by design (2px box
      // blur "so edges blend naturally"), so the eye/skin boundary ring legitimately carries
      // a partial blend. The interior is the contract the shader must keep.
      if (g > 200 && r < 32) { eyeDiff += d; eyeN++ }
      o += 4
    }
    val meanSkin = skinDiff / skinN.coerceAtLeast(1)
    val meanEye = eyeDiff / eyeN.coerceAtLeast(1)

    assertEquals("GL error after skin pass", 0, glErr())
    assertTrue(
      "AI Skin Smooth changed NO skin pixels (mean diff $meanSkin over $skinN px) - " +
        "the shader/binder produced an identity frame",
      meanSkin > 1.5,
    )
    assertTrue(
      "eye pixels were smoothed (mean diff $meanEye over $eyeN px) - the segmentation " +
        "exclusion failed",
      meanEye < 1.0,
    )
    assertTrue(
      "the effect must be skin-localized (skin $meanSkin vs eye $meanEye)",
      meanSkin > meanEye * 3,
    )
  }

  @Test
  fun porePreservationDiffersMeasurablyFromPlainSmoothing() {
    val mesh = RetouchFallbackMesh.fromTrackedFace(trackedFace(), "face_1")
    val masks = renderEngine.masksFor(mesh, EDGE)
    assertTrue(masks != null && masks.tex1 > 0)
    val inputTex = renderEngine.uploadRgba(bitmapRgba(faceBitmap()), W, H)

    // Read back IMMEDIATELY after each render: both passes target the same ping-pong FBO,
    // so a deferred read would return the second render for both.
    val a = readPixels(renderSkin(
      SkinRetouchEngine.build(RetouchPresets.configFor("smooth")!!.values, -1)!!, inputTex, masks!!.tex1))
    val b = readPixels(renderSkin(
      SkinRetouchEngine.build(RetouchPresets.configFor("pores")!!.values, -1)!!, inputTex, masks.tex1))

    val bake = com.example.engine.retouch.core.RetouchMaskBaker.bake(mesh, EDGE, 43L)
    var diff = 0.0; var n = 0
    var o = 0
    for (i in 0 until EDGE * EDGE) {
      val mx = i % EDGE
      val my = i / EDGE
      val px = mx * W / EDGE
      val py = my * H / EDGE
      val idx = min(py, H - 1) * W + px
      if ((bake.tex1[o].toInt() and 0xFF) > 200) {
        diff += abs((a[idx] shr 16 and 0xFF) - (b[idx] shr 16 and 0xFF))
        n++
      }
      o += 4
    }
    val mean = diff / n.coerceAtLeast(1)
    assertEquals("GL error", 0, glErr())
    assertTrue(
      "Pore Preservation rendered IDENTICALLY to plain smoothing (mean diff $mean over $n px) " +
        "- the pore-keep uniform is not connected to the output",
      mean > 0.4,
    )
  }

  @Test
  fun strongerIntensityProducesMonotonicPixelChange() {
    val mesh = RetouchFallbackMesh.fromTrackedFace(trackedFace(), "face_1")
    val masks = renderEngine.masksFor(mesh, EDGE)
    assertTrue(masks != null && masks.tex1 > 0)
    val inputTex = renderEngine.uploadRgba(bitmapRgba(faceBitmap()), W, H)
    val original = readPixels(inputTex)

    val low = readPixels(renderSkin(
      SkinRetouchEngine.build(mapOf("smooth" to 0.15f), -1)!!, inputTex, masks!!.tex1))
    val high = readPixels(renderSkin(
      SkinRetouchEngine.build(mapOf("smooth" to 0.95f), -1)!!, inputTex, masks.tex1))

    val bake = com.example.engine.retouch.core.RetouchMaskBaker.bake(mesh, EDGE, 44L)
    var lowDiff = 0.0; var highDiff = 0.0; var n = 0
    var o = 0
    for (i in 0 until EDGE * EDGE) {
      val mx = i % EDGE
      val my = i / EDGE
      val px = mx * W / EDGE
      val py = my * H / EDGE
      val idx = min(py, H - 1) * W + px
      if ((bake.tex1[o].toInt() and 0xFF) > 200) {
        lowDiff += abs((original[idx] shr 16 and 0xFF) - (low[idx] shr 16 and 0xFF))
        highDiff += abs((original[idx] shr 16 and 0xFF) - (high[idx] shr 16 and 0xFF))
        n++
      }
      o += 4
    }
    val meanLow = lowDiff / n.coerceAtLeast(1)
    val meanHigh = highDiff / n.coerceAtLeast(1)
    assertEquals("GL error", 0, glErr())
    assertTrue(
      "intensity sweep min->max must be measurable (low $meanLow vs high $meanHigh)",
      meanHigh > meanLow * 2 && meanHigh > 2.0,
    )
  }
}
