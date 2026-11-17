package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.test.core.app.ApplicationProvider
import com.example.domain.model.TextClip
import com.example.engine.text.TextLayerRenderer
import com.example.engine.text.brush.BrushMath
import com.example.engine.text.brush.BrushTextPainter
import com.example.engine.text.registry.TextTemplateCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BrushTextTemplatesTest {

  private val context: Context = ApplicationProvider.getApplicationContext()

  private val styles = listOf(
    "brush-sweep", "brush-double", "brush-build", "brush-diagonal", "brush-center",
    "drybrush", "brush-fade", "splatter", "stroke-splatter", "grunge", "layered", "liquid"
  )

  private fun brushClip(style: String, id: String = "brush-test-$style"): TextClip = TextClip(
    id = id,
    text = "AH\nStudio",
    fontFamily = "sans-serif-black",
    fontWeight = 900,
    isItalic = true,
    fontSizeSp = 44f,
    textColor = 0xFFFFFFFF,
    gradientColorStart = 0xFF1D6FF2,
    gradientColorEnd = 0xFF0B3E9E,
    glowColor = 0xFF6FB4FF,
    effectStyle = style,
    animDurationMs = 1200L
  )

  // ----------------------------------------------------------------------------------------
  // Pure math
  // ----------------------------------------------------------------------------------------

  @Test
  fun windowProgressIsMonotonicAndClamped() {
    for (start in listOf(0f, 0.2f, 0.5f)) {
      var last = -1f
      var t = 0f
      while (t <= 1.0001f) {
        val v = BrushMath.window(t, start, 0.9f)
        assertTrue("window must be monotonic (t=$t)", v >= last - 1e-5f)
        assertTrue(v >= 0f && v <= 1f)
        last = v
        t += 0.05f
      }
      assertEquals(0f, BrushMath.window(start - 0.1f, start, 0.9f), 1e-5f)
      assertEquals(1f, BrushMath.window(1.5f, start, 0.9f), 1e-5f)
    }
  }

  @Test
  fun overshootStartsAtZeroEndsAtOne() {
    assertEquals(0f, BrushMath.overshoot(0f), 1e-4f)
    assertEquals(1f, BrushMath.overshoot(1f), 1e-4f)
    assertTrue("overshoot should exceed 1 mid-way", BrushMath.overshoot(0.66f) > 1.02f)
  }

  @Test
  fun seedIsStableAndDependsOnClipIdentity() {
    assertEquals(BrushMath.seedFor("clip-1", "AH\nStudio"), BrushMath.seedFor("clip-1", "AH\nStudio"))
    assertTrue(BrushMath.seedFor("clip-1", "AH") != BrushMath.seedFor("clip-2", "AH"))
  }

  @Test
  fun everyBrushStyleKeyIsRecognized() {
    for (style in styles) {
      assertTrue("style $style must be recognized", BrushTextPainter.isBrushStyle(style))
      assertTrue(BrushTextPainter.isBrushStyle(style.uppercase()))
    }
    assertTrue(!BrushTextPainter.isBrushStyle("neon"))
    assertTrue(!BrushTextPainter.isBrushStyle(null))
    val (px, py) = BrushTextPainter.boundsPaddingFactor("brush-sweep")
    assertTrue(px > 1f && py > 1f)
    val (nx, ny) = BrushTextPainter.boundsPaddingFactor("glitch")
    assertEquals(1f, nx, 1e-5f)
    assertEquals(1f, ny, 1e-5f)
  }

  // ----------------------------------------------------------------------------------------
  // Rendering (Robolectric native graphics)
  // ----------------------------------------------------------------------------------------

  private fun renderBitmap(clip: TextClip, timeMs: Long, w: Int = 320, h: Int = 180): Bitmap {
    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    TextLayerRenderer.draw(canvas, clip, timeMs, w, h, context)
    return bmp
  }

  private fun opaqueSampleCount(bmp: Bitmap): Int {
    var n = 0
    var y = 0
    while (y < bmp.height) {
      var x = 0
      while (x < bmp.width) {
        if (bmp.getPixel(x, y) ushr 24 > 8) n++
        x += 3
      }
      y += 3
    }
    return n
  }

  @Test
  fun allTwelveStylesRenderAndRevealOverTime() {
    for (style in styles) {
      val clip = brushClip(style)
      // t=2ms ≈ reveal start (overshoot styles like splatter paint ~nothing here).
      val earlyBmp = renderBitmap(clip, 2L)
      val early = opaqueSampleCount(earlyBmp)
      earlyBmp.recycle()
      // Mid-animation: every style must already be painting something.
      val midBmp = renderBitmap(clip, 600L)
      val mid = opaqueSampleCount(midBmp)
      midBmp.recycle()
      // Settled: full artwork. Coverage only grows (clip reveals widen, blobs at
      // overshoot shrink back to 1.0, text fades up), so settled >= earliest frame.
      val lateBmp = renderBitmap(clip, 2400L)
      val late = opaqueSampleCount(lateBmp)
      lateBmp.recycle()
      assertTrue("style $style must paint mid-animation", mid > 0)
      assertTrue("style $style settled frame must paint", late > 0)
      assertTrue("style $style settles with at least its earliest paint ($early -> $late)", late >= early)
    }
  }

  @Test
  fun sameClipRendersIdenticalArtAcrossFrames() {
    for (style in listOf("brush-sweep", "splatter", "liquid")) {
      val clip = brushClip(style)
      val a = renderBitmap(clip, 800L)
      val b = renderBitmap(clip, 800L)
      assertEquals("style $style must be deterministic", opaqueSampleCount(a), opaqueSampleCount(b))
      loop@ for (y in 0 until a.height step 7) {
        for (x in 0 until a.width step 7) {
          assertEquals("style $style pixel mismatch at $x,$y", a.getPixel(x, y), b.getPixel(x, y))
          if (x > 120) break@loop
        }
      }
      a.recycle()
      b.recycle()
    }
  }

  @Test
  fun brushStyleDoesNotCrashAtExtremeSizesAndTimes() {
    for (style in styles) {
      val clip = brushClip(style)
      val tiny = renderBitmap(clip, 0L, w = 64, h = 36)
      assertTrue(tiny.width == 64)
      tiny.recycle()
      val big = renderBitmap(clip, 999999L, w = 640, h = 360)
      big.recycle()
      // Multi-line + long single line text.
      val longClip = brushClip(style).copy(text = "AH STUDIO\nSECOND LINE\nthird")
      val longBmp = renderBitmap(longClip, 600L)
      longBmp.recycle()
    }
  }

  @Test
  fun brushStyleTextRemainsEditableAndSettlesFully() {
    val clip = brushClip("brush-sweep").copy(text = "Custom Title")
    val settled = renderBitmap(clip, 9999L)
    val count = opaqueSampleCount(settled)
    settled.recycle()
    assertTrue("settled custom text must render", count > 0)
    // Thumbnail preview path must also render (looped clock, fill-sized font).
    val bmp2 = Bitmap.createBitmap(320, 180, Bitmap.Config.ARGB_8888)
    val canvas2 = Canvas(bmp2)
    TextLayerRenderer.drawTemplatePreview(canvas2, clip, 3000L, 320, 180, context)
    assertTrue(opaqueSampleCount(bmp2) > 0)
    bmp2.recycle()
  }

  // ----------------------------------------------------------------------------------------
  // Packaged template asset
  // ----------------------------------------------------------------------------------------

  @Test
  fun brushPaintAssetShipsTwelveUniqueTemplates() {
    val json = context.assets.open("text/templates/brush-paint.json").bufferedReader().use { it.readText() }
    val templates = TextTemplateCatalog.parseArray(json)
    assertEquals(12, templates.size)
    val ids = templates.map { it.id }
    assertEquals(ids.size, ids.toSet().size)
    for (t in templates) {
      assertTrue("template ${t.id} must carry a brush effectStyle", BrushTextPainter.isBrushStyle(t.templateClip.effectStyle))
      assertTrue("template ${t.id} must carry sample text", t.templateClip.text.isNotBlank())
      assertTrue("template ${t.id} must animate its reveal", t.templateClip.animDurationMs >= 1000L)
      assertTrue("template ${t.id} must not be 3D", !t.templateClip.is3D)
    }
    assertEquals(
      "category groups the pack in the picker",
      12,
      templates.count { it.category == "Brush" }
    )
  }

  @Test
  fun applyStyleCarriesBrushLookOntoUserClip() {
    val json = context.assets.open("text/templates/brush-paint.json").bufferedReader().use { it.readText() }
    val template = TextTemplateCatalog.parseArray(json).first { it.id == "brush.09-grunge-edge" }
    val userClip = TextClip(id = "user-clip", text = "My Intro")
    val styled = TextTemplateCatalog.applyStyle(userClip, template.templateClip, keepText = true)
    assertEquals("My Intro", styled.text)
    assertEquals("grunge", styled.effectStyle)
    assertEquals("Grunge In", styled.animationIn)
    assertEquals(0xFFD92323L, styled.gradientColorStart)
  }
}
