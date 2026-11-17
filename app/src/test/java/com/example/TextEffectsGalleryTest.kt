package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.test.core.app.ApplicationProvider
import com.example.domain.model.Timeline
import com.example.domain.model.TextClip
import com.example.engine.text.TextLayerRenderer
import com.example.engine.text.TextMotionCatalog
import com.example.engine.text.brush.BrushTextPainter
import com.example.engine.text.effects.TextEffectCatalog
import com.example.engine.text.effects.TextEffectPainter
import com.example.data.local.TimelineSerializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Verification for the Text Tools -> Add Text -> Effects gallery (30 professional presets):
 *
 *  1. the catalog ships the EXACT preset list in the EXACT spec order, None first;
 *  2. every preset renders real, non-blank, pairwise-distinct art through the production
 *     render path ([TextLayerRenderer.draw] - the same entry preview and export use);
 *  3. rendering is deterministic (preview == export frame content);
 *  4. the effect id survives project save/reopen (Moshi timeline serialization);
 *  5. None and legacy style keys never route into the effect painter.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TextEffectsGalleryTest {

  private val context: Context = ApplicationProvider.getApplicationContext()

  // ----------------------------------------------------------------------------------------
  // 1. Catalog contract
  // ----------------------------------------------------------------------------------------

  private val expectedOrder = listOf(
    "None" to "None",
    "txe_fire_outline" to "Fire Outline",
    "txe_burning_fire" to "Burning Fire",
    "txe_electric_blue_neon" to "Electric Blue Neon",
    "txe_vivid_green_neon" to "Vivid Green Neon",
    "txe_yellow_gold_neon" to "Yellow Gold Neon",
    "txe_multicolor_neon" to "Multicolor Neon",
    "txe_blood_drip" to "Blood Drip",
    "txe_horror_slash" to "Horror Slash",
    "txe_black_brush" to "Black Brush Stroke",
    "txe_paint_drip" to "Colorful Paint Drip",
    "txe_rainbow_splatter" to "Rainbow Brush Splatter",
    "txe_silver_chrome" to "Silver Chrome",
    "txe_glossy_orange" to "Glossy Orange",
    "txe_paper_cutout" to "White Paper Cutout",
    "txe_torn_cardboard" to "Torn Cardboard",
    "txe_grunge_white" to "Grunge White",
    "txe_comic_red" to "Comic Red & White",
    "txe_white_outline" to "White Outline",
    "txe_gold_metallic" to "Gold Metallic",
    "txe_purple_glow" to "Purple Glow",
    "txe_cyan_glow" to "Cyan Glow",
    "txe_ice" to "Ice Text",
    "txe_smoke" to "Smoke Text",
    "txe_lava" to "Lava Text",
    "txe_electric" to "Electric Text",
    "txe_rgb_glitch" to "RGB Glitch",
    "txe_vhs" to "VHS Retro",
    "txe_pink_neon" to "Pink Neon Outline",
    "txe_textured_metal" to "Textured Meta"
  )

  @Test
  fun thirtyPresetsShipInExactSpecOrder() {
    assertEquals(30, TextEffectCatalog.PRESETS.size)
    expectedOrder.forEachIndexed { index, (id, label) ->
      val preset = TextEffectCatalog.PRESETS[index]
      assertEquals("preset #$index id", id, preset.id)
      assertEquals("preset #$index label", label, preset.label)
    }
  }

  @Test
  fun noneIsTheFirstCardAndIdsAreUnique() {
    assertEquals("None", TextEffectCatalog.PRESETS.first().id)
    assertEquals(30, TextEffectCatalog.PRESETS.map { it.id }.toSet().size)
    assertEquals(30, TextEffectCatalog.PRESETS.map { it.label }.toSet().size)
  }

  @Test
  fun isTextEffectRoutesExactlyTheGalleryPresets() {
    TextEffectCatalog.PRESETS.drop(1).forEach { preset ->
      assertTrue("${preset.id} must be recognised", TextEffectCatalog.isTextEffect(preset.id))
      assertTrue(TextEffectCatalog.isTextEffect(preset.id.uppercase()))
    }
    // None / blank / legacy Look chips / brush styles must NOT route into the painter.
    listOf(null, "", " ", "None", "none", "static", "glitch", "neon", "chrome", "fire", "rainbow",
      "holographic", "gold", "comic", "brush-sweep", "splatter", "liquid").forEach {
      assertEquals("style $it must not be a gallery effect", false, TextEffectCatalog.isTextEffect(it))
    }
  }

  @Test
  fun boundsPaddingGrowsOnlyForEffectStyles() {
    TextEffectCatalog.PRESETS.drop(1).forEach { preset ->
      val (px, py) = TextEffectCatalog.boundsPaddingFactor(preset.id)
      assertTrue("${preset.id} needs extra bounds", px > 1f && py > 1f)
    }
    listOf("None", "glitch", "brush-sweep", null).forEach {
      assertEquals(1f, TextEffectCatalog.boundsPaddingFactor(it).first, 1e-5f)
      assertEquals(1f, TextEffectCatalog.boundsPaddingFactor(it).second, 1e-5f)
    }
  }

  // ----------------------------------------------------------------------------------------
  // 2. Rendering (Robolectric native graphics, production entry point)
  // ----------------------------------------------------------------------------------------

  private fun effectClip(effectId: String, text: String = "ABC"): TextClip = TextClip(
    id = "fx-$effectId",
    text = text,
    fontWeight = 900,
    alignment = "Center",
    fontSizeSp = 34f,
    effectStyle = effectId,
    textColor = 0xFFFFFFFF,
    animationType = "None",
    animationIn = "None",
    animationOut = "None",
    opacity = 1f,
    scale = 1f
  )

  private fun renderBitmap(clip: TextClip, timeMs: Long = 500L, w: Int = 320, h: Int = 180): Bitmap {
    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    bmp.eraseColor(0xFF05070A.toInt())
    TextLayerRenderer.draw(Canvas(bmp), clip, timeMs, w, h, context)
    return bmp
  }

  private fun opaqueSamples(bmp: Bitmap, brightOnly: Boolean = false): Int {
    var n = 0
    var y = 1
    while (y < bmp.height) {
      var x = 1
      while (x < bmp.width) {
        val px = bmp.getPixel(x, y)
        val a = px ushr 24
        if (a > 8 && (!brightOnly || (px and 0xFF) > 40 || (px shr 8 and 0xFF) > 40 || (px shr 16 and 0xFF) > 40)) n++
        x += 3
      }
      y += 3
    }
    return n
  }

  private fun signature(bmp: Bitmap): Long {
    var hash = 1469598103934665603L
    var y = 2
    while (y < bmp.height) {
      var x = 2
      while (x < bmp.width) {
        hash = (hash xor bmp.getPixel(x, y).toLong()) * 1099511628211L
        x += 6
      }
      y += 6
    }
    return hash
  }

  @Test
  fun everyPresetRendersARealNonBlankThumbnail() {
    TextEffectCatalog.PRESETS.drop(1).forEach { preset ->
      val bmp = renderBitmap(effectClip(preset.id))
      val samples = opaqueSamples(bmp, brightOnly = true)
      bmp.recycle()
      assertTrue(
        "preset ${preset.id} must paint real visible art (got $samples bright samples)",
        samples >= 40
      )
    }
  }

  @Test
  fun everyRenderedPresetIsVisuallyDistinct() {
    val ids = TextEffectCatalog.PRESETS.drop(1).map { it.id }
    val signatures = ids.map { id ->
      val bmp = renderBitmap(effectClip(id))
      val sig = signature(bmp)
      bmp.recycle()
      id to sig
    }
    for (i in signatures.indices) {
      for (j in i + 1 until signatures.size) {
        assertNotEquals(
          "presets ${signatures[i].first} and ${signatures[j].first} rendered identically",
          signatures[i].second, signatures[j].second
        )
      }
    }
  }

  @Test
  fun noneCardKeepsThePlainRenderPath() {
    // effectStyle "None" must resolve through the normal renderer (white ABC), not the painter.
    assertTrue(TextMotionCatalog.isNone("None"))
    assertTrue(!TextEffectCatalog.isTextEffect("None"))
    val bmp = renderBitmap(effectClip("None"))
    assertTrue("plain ABC must still render", opaqueSamples(bmp, brightOnly = true) >= 40)
    bmp.recycle()
  }

  @Test
  fun renderingIsDeterministicAcrossFrames() {
    for (id in listOf("txe_burning_fire", "txe_blood_drip", "txe_fire_outline", "txe_horror_slash", "txe_multicolor_neon")) {
      val a = renderBitmap(effectClip(id))
      val b = renderBitmap(effectClip(id))
      assertEquals("effect $id must be deterministic", signature(a), signature(b))
      a.recycle()
      b.recycle()
    }
  }

  @Test
  fun effectsWorkWithCustomMultilineTextAndExtremeSizes() {
    for (id in listOf("txe_blood_drip", "txe_ice", "txe_textured_metal", "txe_rgb_glitch")) {
      val clip = effectClip(id, text = "AH\nStudio")
      val normal = renderBitmap(clip)
      assertTrue("$id multiline must paint", opaqueSamples(normal, brightOnly = true) >= 40)
      normal.recycle()
      val tiny = renderBitmap(clip.copy(fontSizeSp = 8f), w = 96, h = 54)
      tiny.recycle()
      val big = renderBitmap(clip.copy(fontSizeSp = 160f), w = 640, h = 360)
      big.recycle()
    }
  }

  @Test
  fun seedIsStableAndTextSensitive() {
    assertEquals(
      TextEffectPainter.seedFor("txe_lava", "ABC"),
      TextEffectPainter.seedFor("txe_lava", "ABC")
    )
    assertNotEquals(TextEffectPainter.seedFor("txe_lava", "ABC"), TextEffectPainter.seedFor("txe_lava", "ABD"))
    assertNotEquals(TextEffectPainter.seedFor("txe_lava", "ABC"), TextEffectPainter.seedFor("txe_ice", "ABC"))
  }

  // ----------------------------------------------------------------------------------------
  // 3. Persistence + coexistence with existing tools
  // ----------------------------------------------------------------------------------------

  @Test
  fun effectSurvivesTimelineSerialization() {
    val clip = effectClip("txe_gold_metallic", text = "Save Me")
    val timeline = Timeline(textClips = listOf(clip))
    val json = TimelineSerializer.toJson(timeline)
    val restored = TimelineSerializer.fromJsonOrNull(json)
    assertTrue(restored != null)
    val restoredClip = restored!!.textClips.single()
    assertEquals("txe_gold_metallic", restoredClip.effectStyle)
    assertEquals(clip.text, restoredClip.text)
    assertEquals(clip.textColor, restoredClip.textColor)
    assertEquals(clip.animationIn, restoredClip.animationIn)
  }

  @Test
  fun templatesAndLookChipsStillResolveAlongsideGalleryIds() {
    // The new ids must not shadow the legacy Look chips or the brush styles.
    assertTrue(BrushTextPainter.isBrushStyle("brush-sweep"))
    assertTrue(!BrushTextPainter.isBrushStyle("txe_fire_outline"))
    assertTrue(!TextEffectCatalog.isTextEffect("brush-sweep"))
    assertEquals("Fire Outline", TextEffectCatalog.labelOf("txe_fire_outline"))
    assertEquals(null, TextEffectCatalog.labelOf("glitch"))
  }
}
