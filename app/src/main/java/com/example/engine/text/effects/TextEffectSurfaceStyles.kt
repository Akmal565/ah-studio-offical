package com.example.engine.text.effects

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import com.example.engine.text.effects.TextEffectMaterials.bottomProfile
import com.example.engine.text.effects.TextEffectMaterials.insidePoints
import com.example.engine.text.effects.TextEffectMaterials.pickAnchors
import com.example.engine.text.effects.TextEffectMaterials.topProfile
import java.util.Random

/**
 * Mask-composited Text Effects: styles that need the glyph silhouette as an alpha mask to
 * build a material layer (burning fire, lava, ice, smoke, grunge, blood/paint drips, paper,
 * cardboard, textured metal, horror distress).
 *
 * Each effect composes a [TextEffectMaterials.CachedLayer] once per (effect, text, geometry)
 * and blits it with the clip's evaluated opacity; accents that must not be masked (drips,
 * icicles, slash marks, bevel strokes) are drawn afterwards straight onto the video canvas
 * from the [Fx.postRnd] stream, so every frame - preview, thumbnail or export - is identical.
 */
internal object TextEffectSurfaceStyles {

  private const val FIRE_OUTLINE = "txe_fire_outline"
  private const val BURNING_FIRE = "txe_burning_fire"
  private const val BLOOD_DRIP = "txe_blood_drip"
  private const val HORROR_SLASH = "txe_horror_slash"
  private const val PAINT_DRIP = "txe_paint_drip"
  private const val PAPER_CUTOUT = "txe_paper_cutout"
  private const val TORN_CARDBOARD = "txe_torn_cardboard"
  private const val GRUNGE_WHITE = "txe_grunge_white"
  private const val ICE = "txe_ice"
  private const val SMOKE = "txe_smoke"
  private const val LAVA = "txe_lava"
  private const val TEXTURED_METAL = "txe_textured_metal"

  fun drawMasked(fx: TextEffectPainter.Fx) {
    val layer = when (fx.key) {
      BURNING_FIRE -> burningFire(fx)
      LAVA -> lava(fx)
      SMOKE -> smoke(fx)
      ICE -> ice(fx)
      GRUNGE_WHITE -> grunge(fx)
      BLOOD_DRIP -> bloodDrip(fx)
      HORROR_SLASH -> horrorBase(fx)
      PAPER_CUTOUT -> paperCutout(fx)
      TORN_CARDBOARD -> cardboard(fx)
      TEXTURED_METAL -> texturedMetal(fx)
      PAINT_DRIP -> return paintDripDirect(fx) // per-char colours: no whole-text mask
      else -> return
    }
    val blit = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    blit.alpha = (fx.op * 255f).toInt().coerceIn(0, 255)
    fx.canvas.drawBitmap(layer.bmp, fx.textDrawX - layer.padLeft, fx.textDrawY - layer.padTop, blit)
    when (fx.key) {
      HORROR_SLASH -> horrorSlashes(fx)
      TORN_CARDBOARD -> tornEdges(fx)
      TEXTURED_METAL -> metalBevel(fx)
      ICE -> iceOutline(fx)
    }
  }

  // ----------------------------------------------------------------------------------------
  // Composition plumbing
  // ----------------------------------------------------------------------------------------

  private fun cached(fx: TextEffectPainter.Fx, tag: String, build: () -> TextEffectMaterials.CachedLayer): TextEffectMaterials.CachedLayer {
    // Cache key must include every property that affects the rendered glyph mask:
    // text + layout size + timestamp + tag (existing), PLUS font family / custom font
    // path / weight / italic / letter spacing / line spacing / alignment (added).
    // Without the font fields, changing the font on a clip with one of the
    // txe_burning_fire / txe_lava / txe_smoke / txe_ice / txe_grunge_white /
    // txe_blood_drip / txe_horror_slash / txe_paper_cutout / txe_torn_cardboard /
    // txe_textured_metal effects would reuse the OLD font's glyph mask, producing a
    // mismatch between the visible glyphs and the effect silhouette overlay.
    val c = fx.clip
    val key = "L:${fx.key}|${c.text}|${fx.layout.width}x${fx.layout.height}|${fx.st.toInt()}|$tag" +
      "|f=${c.fontFamily}:${c.customFontPath ?: ""}:w${c.fontWeight}:i${if (c.isItalic) 1 else 0}" +
      ":ls${c.letterSpacing}:lh${c.lineSpacing}:al${c.alignment}"
    TextEffectMaterials.layerCache.get(key)?.let { return it }
    val layer = build()
    TextEffectMaterials.layerCache.put(key, layer)
    return layer
  }

  /** Glyph mask padded by [pad] on every side; layout coords start at (pad, pad). */
  private fun maskOf(fx: TextEffectPainter.Fx, pad: Float, blurPx: Float = 0f): Bitmap =
    TextEffectMaterials.buildMask(fx.layout, fx.paint, fx.layout.width.toFloat(), fx.layout.height.toFloat(), pad, blurPx)

  /** Fills the mask silhouette with [fill] (drawn on a full-size scratch canvas) onto [c]. */
  private fun maskedFill(c: Canvas, mask: Bitmap, fill: (Canvas) -> Unit) {
    val fillLayer = TextEffectMaterials.maskFill(mask) { fillCanvas -> fill(fillCanvas) }
    c.drawBitmap(fillLayer, 0f, 0f, null)
    fillLayer.recycle()
  }

  private fun layerOf(mask: Bitmap, pad: Float): TextEffectMaterials.CachedLayer =
    TextEffectMaterials.CachedLayer(mask, pad, pad, pad, pad)

  private fun dot(c: Canvas, x: Float, y: Float, r: Float, core: Int, halo: Int, alpha: Int) {
    val shader = android.graphics.RadialGradient(
      x, y, r.coerceAtLeast(0.5f),
      intArrayOf(applyAlpha(core, alpha), applyAlpha(halo, (alpha * 0.6f).toInt()), applyAlpha(halo and 0x00FFFFFF, 0)),
      floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP
    )
    val p = Paint(Paint.ANTI_ALIAS_FLAG)
    p.shader = shader
    c.drawCircle(x, y, r.coerceAtLeast(0.5f), p)
  }

  private fun applyAlpha(color: Int, alpha: Int): Int =
    (alpha.coerceIn(0, 255) shl 24) or (color and 0x00FFFFFF)

  // ----------------------------------------------------------------------------------------
  // Burning Fire
  // ----------------------------------------------------------------------------------------

  private fun burningFire(fx: TextEffectPainter.Fx): TextEffectMaterials.CachedLayer = cached(fx, "bf") {
    val pad = fx.st * 0.6f
    val mask = maskOf(fx, pad)
    val out = Bitmap.createBitmap(mask.width, mask.height, Bitmap.Config.ARGB_8888)
    val c = Canvas(out)
    // Molten halo bleeding out of the letterforms.
    val glow = TextEffectMaterials.tintedPaint(applyAlpha(0xFFFF5A00.toInt(), 115))
    glow.maskFilter = TextEffectPainter.blurFilter(fx.st * 0.15f)
    c.drawBitmap(mask, 0f, 0f, glow)
    // Blazing fire texture inside the glyphs (noise stretched upward like real flames).
    maskedFill(c, mask) { fc ->
      val tile = TextEffectMaterials.ramp(
        TextEffectMaterials.noiseTile("txe-fire", 0x5F12E, 128, baseCells = 4, octaves = 5, persistence = 0.58f),
        fireRamp()
      )
      val shader = BitmapShader(tile, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
      val m = Matrix()
      m.setScale(1f, 1.4f)
      shader.setLocalMatrix(m)
      val p = Paint(Paint.ANTI_ALIAS_FLAG)
      p.shader = shader
      fc.drawRect(0f, 0f, mask.width.toFloat(), mask.height.toFloat() / 1.4f + tile.height, p)
    }
    // Sparks rising off the tops of the letters.
    val top = topProfile(mask)
    val anchors = pickAnchors(top, 9, (fx.st * 0.8f).toInt(), fx.rnd, (mask.height * 0.25f).toInt())
    for (x in anchors) {
      val y = top[x] - fx.rnd.nextFloat() * fx.st * 0.55f
      dot(c, x.toFloat(), y.coerceAtLeast(2f), fx.st * (0.025f + fx.rnd.nextFloat() * 0.04f), 0xFFFFE28A.toInt(), 0xFFFF6A00.toInt(), 220)
    }
    layerOf(out, pad)
  }

  private fun fireRamp() = listOf(
    0f to applyAlpha(0xFF200300.toInt(), 255), 0.30f to applyAlpha(0xFF7A1600.toInt(), 255),
    0.52f to applyAlpha(0xFFE63E00.toInt(), 255), 0.72f to applyAlpha(0xFFFF9500.toInt(), 255),
    0.88f to applyAlpha(0xFFFFD500.toInt(), 255), 1f to applyAlpha(0xFFFFF8B0.toInt(), 255)
  )

  // ----------------------------------------------------------------------------------------
  // Lava
  // ----------------------------------------------------------------------------------------

  private fun lava(fx: TextEffectPainter.Fx): TextEffectMaterials.CachedLayer = cached(fx, "lv") {
    val pad = fx.st * 0.55f
    val mask = maskOf(fx, pad)
    val out = Bitmap.createBitmap(mask.width, mask.height, Bitmap.Config.ARGB_8888)
    val c = Canvas(out)
    // Incandescent glow around the rock.
    val glow = TextEffectMaterials.tintedPaint(applyAlpha(0xFFFF3D00.toInt(), 70))
    glow.maskFilter = TextEffectPainter.blurFilter(fx.st * 0.12f)
    c.drawBitmap(mask, 0f, 0f, glow)
    // Volcanic rock base with grain.
    maskedFill(c, mask) { fc ->
      val p = Paint(Paint.ANTI_ALIAS_FLAG)
      p.shader = LinearGradient(0f, 0f, 0f, mask.height.toFloat(), 0xFF241F1B.toInt(), 0xFF3A332C.toInt(), Shader.TileMode.CLAMP)
      fc.drawRect(0f, 0f, mask.width.toFloat(), mask.height.toFloat(), p)
      val grain = TextEffectMaterials.noiseTile("txe-grain", 0x600D, 64, baseCells = 24, octaves = 2, persistence = 0.7f)
      val gp = Paint(Paint.ANTI_ALIAS_FLAG)
      gp.alpha = 55
      gp.shader = BitmapShader(grain, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
      fc.drawRect(0f, 0f, mask.width.toFloat(), mask.height.toFloat(), gp)
    }
    // Glowing molten cracks (ridged-noise veins).
    maskedFill(c, mask) { fc ->
      val veins = TextEffectMaterials.ramp(
        TextEffectMaterials.ridgedTile("txe-lava", 8421L, 128, baseCells = 5, octaves = 4),
        listOf(
          0f to 0x00000000, 0.55f to applyAlpha(0xFFB32500.toInt(), 110), 0.72f to applyAlpha(0xFFFF6A00.toInt(), 225),
          0.88f to applyAlpha(0xFFFFC400.toInt(), 255), 1f to applyAlpha(0xFFFFF7C2.toInt(), 255)
        )
      )
      val p = Paint(Paint.ANTI_ALIAS_FLAG)
      p.shader = BitmapShader(veins, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
      fc.drawRect(0f, 0f, mask.width.toFloat(), mask.height.toFloat(), p)
    }
    // Tiny glowing embers inside the rock.
    for ((x, y) in insidePoints(mask, 12, fx.rnd)) {
      dot(c, x, y, fx.st * (0.02f + fx.rnd.nextFloat() * 0.035f), 0xFFFFC400.toInt(), 0xFFFF6A00.toInt(), 210)
    }
    layerOf(out, pad)
  }

  // ----------------------------------------------------------------------------------------
  // Smoke
  // ----------------------------------------------------------------------------------------

  private fun smoke(fx: TextEffectPainter.Fx): TextEffectMaterials.CachedLayer = cached(fx, "sm") {
    val pad = fx.st * 0.55f
    val core = maskOf(fx, pad, blurPx = fx.st * 0.055f)
    val aura = maskOf(fx, pad, blurPx = fx.st * 0.17f)
    val out = Bitmap.createBitmap(core.width, core.height, Bitmap.Config.ARGB_8888)
    val c = Canvas(out)
    // Wispy aura behind the dense core.
    val auraPaint = TextEffectMaterials.tintedPaint(applyAlpha(0xFF9AA3AD.toInt(), 62))
    c.drawBitmap(aura, 0f, 0f, auraPaint)
    // Dense grey-white smoke filling the letter shapes.
    maskedFill(c, core) { fc ->
      val tile = TextEffectMaterials.ramp(
        TextEffectMaterials.noiseTile("txe-smoke", 0x501E, 128, baseCells = 3, octaves = 4, persistence = 0.6f),
        listOf(
          0.18f to applyAlpha(0xFF2E3238.toInt(), 190), 0.45f to applyAlpha(0xFF6E747C.toInt(), 220),
          0.72f to applyAlpha(0xFFB9BFC7.toInt(), 238), 1f to applyAlpha(0xFFE6EAEF.toInt(), 245)
        )
      )
      val p = Paint(Paint.ANTI_ALIAS_FLAG)
      p.shader = BitmapShader(tile, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
      fc.drawRect(0f, 0f, core.width.toFloat(), core.height.toFloat(), p)
      // Soft silver highlight sweeping diagonally through the smoke.
      val hl = Paint(Paint.ANTI_ALIAS_FLAG)
      hl.color = applyAlpha(0xFFF2F5F9.toInt(), 48)
      fc.save()
      fc.rotate(-18f, core.width * 0.5f, core.height * 0.5f)
      fc.drawRect(-core.width * 0.2f, core.height * 0.30f, core.width * 1.2f, core.height * 0.52f, hl)
      fc.restore()
    }
    layerOf(out, pad)
  }

  // ----------------------------------------------------------------------------------------
  // Ice
  // ----------------------------------------------------------------------------------------

  private fun ice(fx: TextEffectPainter.Fx): TextEffectMaterials.CachedLayer = cached(fx, "ic") {
    val pad = fx.st * 0.6f
    val mask = maskOf(fx, pad)
    val out = Bitmap.createBitmap(mask.width, mask.height, Bitmap.Config.ARGB_8888)
    val c = Canvas(out)
    // Frosty halo.
    val frost = TextEffectMaterials.tintedPaint(applyAlpha(0xFFBFE7FF.toInt(), 60))
    frost.maskFilter = TextEffectPainter.blurFilter(fx.st * 0.10f)
    c.drawBitmap(mask, 0f, 0f, frost)
    // Translucent frozen core with crystalline facets and frost speckle.
    maskedFill(c, mask) { fc ->
      val p = Paint(Paint.ANTI_ALIAS_FLAG)
      p.shader = LinearGradient(0f, 0f, 0f, mask.height.toFloat(), applyAlpha(0xFFD9F1FF.toInt(), 205), applyAlpha(0xFF7FB8E0.toInt(), 235), Shader.TileMode.CLAMP)
      fc.drawRect(0f, 0f, mask.width.toFloat(), mask.height.toFloat(), p)
      val iceTex = TextEffectMaterials.ramp(
        TextEffectMaterials.noiseTile("txe-ice", 0x1CE1, 128, baseCells = 4, octaves = 4, persistence = 0.6f),
        listOf(0.3f to applyAlpha(0xFFEAF7FF.toInt(), 0), 0.7f to applyAlpha(0xFFBFE2F7.toInt(), 60), 1f to applyAlpha(0xFFE8F7FF.toInt(), 90))
      )
      val tp = Paint(Paint.ANTI_ALIAS_FLAG)
      tp.shader = BitmapShader(iceTex, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
      fc.drawRect(0f, 0f, mask.width.toFloat(), mask.height.toFloat(), tp)
      // Facet shards.
      val facet = Paint(Paint.ANTI_ALIAS_FLAG)
      for (i in 0 until 14) {
        val (x, y) = insidePoints(mask, 1, fx.rnd).firstOrNull() ?: continue
        facet.color = applyAlpha(0xFFFFFFFF.toInt(), 26 + fx.rnd.nextInt(22))
        val s = fx.st * (0.06f + fx.rnd.nextFloat() * 0.10f)
        val path = android.graphics.Path()
        path.moveTo(x, y)
        path.lineTo(x + s * (fx.rnd.nextFloat() - 0.3f), y + s * fx.rnd.nextFloat())
        path.lineTo(x + s * (fx.rnd.nextFloat() - 0.7f), y + s * (0.4f + fx.rnd.nextFloat() * 0.6f))
        path.close()
        fc.drawPath(path, facet)
      }
      // Frost sparkles.
      for (i in 0 until 8) {
        val (x, y) = insidePoints(mask, 1, fx.rnd).firstOrNull() ?: continue
        dot(fc, x, y, fx.st * (0.015f + fx.rnd.nextFloat() * 0.02f), 0xFFFFFFFF.toInt(), 0xFFBFE7FF.toInt(), 220)
      }
    }
    // Icicles hanging from real glyph bottoms (not masked - they extend below the letters).
    val bottom = bottomProfile(mask)
    val anchors = pickAnchors(bottom, 7, (fx.st * 0.55f).toInt(), fx.rnd, (mask.height * 0.35f).toInt())
    val icicle = Paint(Paint.ANTI_ALIAS_FLAG)
    for (x in anchors) {
      val y0 = bottom[x].toFloat()
      val len = fx.st * (0.10f + fx.rnd.nextFloat() * 0.22f)
      val halfW = fx.st * (0.035f + fx.rnd.nextFloat() * 0.03f)
      icicle.color = applyAlpha(0xFFCFEFFF.toInt(), 225)
      val path = android.graphics.Path()
      path.moveTo(x - halfW, y0 - 1f)
      path.lineTo(x + halfW, y0 - 1f)
      path.lineTo(x + (fx.rnd.nextFloat() - 0.5f) * halfW, y0 + len)
      path.close()
      c.drawPath(path, icicle)
      icicle.color = applyAlpha(0xFFFFFFFF.toInt(), 130)
      icicle.style = Paint.Style.STROKE
      icicle.strokeWidth = 1f
      c.drawPath(path, icicle)
      icicle.style = Paint.Style.FILL
    }
    layerOf(out, pad)
  }

  private fun iceOutline(fx: TextEffectPainter.Fx) {
    fx.strokePass { p ->
      p.strokeWidth = (fx.st * 0.02f).coerceAtLeast(0.8f)
      p.color = fx.a(0xFFE3F6FF.toInt(), 0.45f)
    }
  }

  // ----------------------------------------------------------------------------------------
  // Grunge White
  // ----------------------------------------------------------------------------------------

  private fun grunge(fx: TextEffectPainter.Fx): TextEffectMaterials.CachedLayer = cached(fx, "gr") {
    val pad = fx.st * 0.35f
    val mask = maskOf(fx, pad)
    val out = Bitmap.createBitmap(mask.width, mask.height, Bitmap.Config.ARGB_8888)
    val c = Canvas(out)
    maskedFill(c, mask) { fc ->
      val p = Paint(Paint.ANTI_ALIAS_FLAG)
      p.color = applyAlpha(0xFFF4F4F2.toInt(), 255)
      fc.drawRect(0f, 0f, mask.width.toFloat(), mask.height.toFloat(), p)
      // Chalky tonal patches.
      val patch = Paint(Paint.ANTI_ALIAS_FLAG)
      for (i in 0 until 6) {
        val (x, y) = insidePoints(mask, 1, fx.rnd).firstOrNull() ?: continue
        patch.color = applyAlpha(0xFF8E8E88.toInt(), 22 + fx.rnd.nextInt(18))
        fc.drawCircle(x, y, fx.st * (0.10f + fx.rnd.nextFloat() * 0.16f), patch)
      }
    }
    // Erode: punched speckles, scratches and worn patches (DST_OUT into the layer).
    val eraser = Paint(Paint.ANTI_ALIAS_FLAG)
    eraser.xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT)
    val bottom = bottomProfile(mask)
    repeat(64) {
      val x = fx.rnd.nextInt(mask.width)
      val inMask = bottom[x] >= 0
      val y = if (inMask && fx.rnd.nextBoolean()) (bottom[x] - fx.rnd.nextInt((fx.st * 1.4f).toInt().coerceAtLeast(2))).coerceAtLeast(0)
      else fx.rnd.nextInt(mask.height)
      eraser.alpha = 130 + fx.rnd.nextInt(125)
      c.drawCircle(x.toFloat(), y.toFloat(), 0.5f + fx.rnd.nextFloat() * 1.7f, eraser)
    }
    repeat(5) {
      val x0 = fx.rnd.nextInt(mask.width).toFloat()
      val y0 = fx.rnd.nextInt(mask.height).toFloat()
      eraser.alpha = 90 + fx.rnd.nextInt(90)
      eraser.style = Paint.Style.STROKE
      eraser.strokeWidth = 0.8f + fx.rnd.nextFloat() * 1.4f
      c.drawLine(x0, y0, x0 + (fx.rnd.nextFloat() - 0.5f) * fx.st * 1.6f, y0 + (fx.rnd.nextFloat() - 0.5f) * fx.st * 0.8f, eraser)
      eraser.style = Paint.Style.FILL
    }
    layerOf(out, pad)
  }

  // ----------------------------------------------------------------------------------------
  // Blood Drip
  // ----------------------------------------------------------------------------------------

  private fun bloodDrip(fx: TextEffectPainter.Fx): TextEffectMaterials.CachedLayer = cached(fx, "bd") {
    val pad = fx.st * 0.9f
    val mask = maskOf(fx, pad)
    val out = Bitmap.createBitmap(mask.width, mask.height, Bitmap.Config.ARGB_8888)
    val c = Canvas(out)
    // Eerie dark red aura.
    val glow = TextEffectMaterials.tintedPaint(applyAlpha(0xFF7A0000.toInt(), 55))
    glow.maskFilter = TextEffectPainter.blurFilter(fx.st * 0.10f)
    c.drawBitmap(mask, 0f, 0f, glow)
    // Glossy crimson lettering with a wet highlight sweep.
    maskedFill(c, mask) { fc ->
      val p = Paint(Paint.ANTI_ALIAS_FLAG)
      p.shader = LinearGradient(
        0f, 0f, 0f, mask.height.toFloat(),
        intArrayOf(0xFF5E0000.toInt(), 0xFFA10000.toInt(), 0xFFD0040A.toInt(), 0xFF7A0000.toInt()),
        floatArrayOf(0f, 0.38f, 0.62f, 1f), Shader.TileMode.CLAMP
      )
      fc.drawRect(0f, 0f, mask.width.toFloat(), mask.height.toFloat(), p)
      val gloss = Paint(Paint.ANTI_ALIAS_FLAG)
      gloss.color = applyAlpha(0xFFFFFFFF.toInt(), 55)
      fc.save()
      fc.rotate(-20f, mask.width * 0.5f, mask.height * 0.4f)
      fc.drawRect(-mask.width * 0.2f, mask.height * 0.22f, mask.width * 1.2f, mask.height * 0.38f, gloss)
      fc.restore()
    }
    // Blood drips hanging from the real letter bottoms.
    val bottom = bottomProfile(mask)
    val anchors = pickAnchors(bottom, 8, (fx.st * 0.6f).toInt(), fx.rnd, (mask.height * 0.30f).toInt())
    val drip = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      style = Paint.Style.STROKE
      strokeCap = Paint.Cap.ROUND
    }
    val bulb = Paint(Paint.ANTI_ALIAS_FLAG)
    for (x in anchors) {
      val y0 = bottom[x].toFloat() - 1f
      val len = fx.st * (0.16f + fx.rnd.nextFloat() * 0.40f)
      val w0 = fx.st * (0.08f + fx.rnd.nextFloat() * 0.08f)
      drip.strokeWidth = w0
      drip.color = applyAlpha(0xFF8E0202.toInt(), 250)
      c.drawLine(x.toFloat(), y0, x.toFloat(), y0 + len, drip)
      bulb.color = applyAlpha(0xFFB30303.toInt(), 250)
      c.drawCircle(x.toFloat(), y0 + len + w0 * 0.35f, w0 * 0.8f, bulb)
      // Wet specular streak.
      drip.strokeWidth = w0 * 0.3f
      drip.color = applyAlpha(0xFFFF6B6B.toInt(), 120)
      c.drawLine(x - w0 * 0.25f, y0 + w0 * 0.4f, x - w0 * 0.25f, y0 + len * 0.72f, drip)
    }
    layerOf(out, pad)
  }

  // ----------------------------------------------------------------------------------------
  // Horror Slash
  // ----------------------------------------------------------------------------------------

  private fun horrorBase(fx: TextEffectPainter.Fx): TextEffectMaterials.CachedLayer = cached(fx, "hs") {
    val pad = fx.st * 0.4f
    val mask = maskOf(fx, pad)
    val out = Bitmap.createBitmap(mask.width, mask.height, Bitmap.Config.ARGB_8888)
    val c = Canvas(out)
    maskedFill(c, mask) { fc ->
      val p = Paint(Paint.ANTI_ALIAS_FLAG)
      p.color = applyAlpha(0xFFF2F2EF.toInt(), 255)
      fc.drawRect(0f, 0f, mask.width.toFloat(), mask.height.toFloat(), p)
    }
    // Distressed surface: scratched speckle erosion.
    val eraser = Paint(Paint.ANTI_ALIAS_FLAG)
    eraser.xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT)
    repeat(80) {
      val x = fx.rnd.nextInt(mask.width).toFloat()
      val y = fx.rnd.nextInt(mask.height).toFloat()
      eraser.alpha = 110 + fx.rnd.nextInt(145)
      c.drawCircle(x, y, 0.5f + fx.rnd.nextFloat() * 1.6f, eraser)
    }
    repeat(6) {
      val x0 = fx.rnd.nextInt(mask.width).toFloat()
      val y0 = fx.rnd.nextInt(mask.height).toFloat()
      eraser.alpha = 80 + fx.rnd.nextInt(90)
      eraser.style = Paint.Style.STROKE
      eraser.strokeWidth = 0.7f + fx.rnd.nextFloat() * 1.2f
      c.drawLine(x0, y0, x0 + (fx.rnd.nextFloat() - 0.5f) * fx.st * 1.5f, y0 + (fx.rnd.nextFloat() - 0.5f) * fx.st * 0.9f, eraser)
      eraser.style = Paint.Style.FILL
    }
    layerOf(out, pad)
  }

  /** Diagonal red slash marks + splatter, drawn over the distressed letters. */
  private fun horrorSlashes(fx: TextEffectPainter.Fx) {
    val slash = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      style = Paint.Style.STROKE
      strokeCap = Paint.Cap.BUTT
    }
    repeat(3) { i ->
      val x0 = fx.textDrawX + fx.textW * (0.12f + i * 0.33f) + fx.postRnd.nextFloat() * fx.textW * 0.10f
      val y0 = fx.textDrawY - fx.textH * 0.10f
      val x1 = x0 + fx.textW * 0.16f
      val y1 = fx.textDrawY + fx.textH * 1.12f
      slash.strokeWidth = fx.st * 0.085f
      slash.color = fx.a(0xFFB30000.toInt(), 0.92f)
      fx.canvas.drawLine(x0, y0, x1, y1, slash)
      slash.strokeWidth = fx.st * 0.032f
      slash.color = fx.a(0xFFFF2020.toInt(), 0.85f)
      fx.canvas.drawLine(x0, y0, x1, y1, slash)
      // Splatter beside each slash.
      val splat = Paint(Paint.ANTI_ALIAS_FLAG)
      repeat(4 + fx.postRnd.nextInt(4)) {
        val t = fx.postRnd.nextFloat()
        val sx = x0 + (x1 - x0) * t + (fx.postRnd.nextFloat() - 0.5f) * fx.st * 0.7f
        val sy = y0 + (y1 - y0) * t + (fx.postRnd.nextFloat() - 0.5f) * fx.st * 0.7f
        splat.color = fx.a(0xFF8E0000.toInt(), 0.55f + fx.postRnd.nextFloat() * 0.4f)
        fx.canvas.drawCircle(sx, sy, 0.6f + fx.postRnd.nextFloat() * fx.st * 0.045f, splat)
      }
    }
  }

  // ----------------------------------------------------------------------------------------
  // White Paper Cutout
  // ----------------------------------------------------------------------------------------

  private fun paperCutout(fx: TextEffectPainter.Fx): TextEffectMaterials.CachedLayer = cached(fx, "pc") {
    val pad = fx.st * 0.5f
    val mask = maskOf(fx, pad)
    val out = Bitmap.createBitmap(mask.width, mask.height, Bitmap.Config.ARGB_8888)
    val c = Canvas(out)
    // Soft cast shadow onto the "charcoal" backdrop.
    val shadow = TextEffectMaterials.tintedPaint(applyAlpha(0xFF000000.toInt(), 70))
    shadow.maskFilter = TextEffectPainter.blurFilter(fx.st * 0.05f)
    c.save()
    c.translate(fx.st * 0.045f, fx.st * 0.09f)
    c.drawBitmap(mask, 0f, 0f, shadow)
    c.restore()
    // Stacked paper layers, lightest on top.
    val layers = listOf(fx.st * 0.055f to 0xFFDDDDDF.toInt(), fx.st * 0.028f to 0xFFEFEFF2.toInt(), 0f to 0xFFFFFFFF.toInt())
    for ((offset, tint) in layers) {
      val lp = TextEffectMaterials.tintedPaint(tint)
      c.save()
      c.translate(0f, offset)
      c.drawBitmap(mask, 0f, 0f, lp)
      c.restore()
    }
    // Paper fiber grain pressed into the top layer only.
    val grain = TextEffectMaterials.noiseTile("txe-grain", 0x600D, 64, baseCells = 24, octaves = 2, persistence = 0.7f)
    val gp = Paint(Paint.ANTI_ALIAS_FLAG)
    gp.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP)
    gp.alpha = 22
    gp.shader = BitmapShader(grain, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
    c.drawRect(0f, 0f, out.width.toFloat(), out.height.toFloat(), gp)
    layerOf(out, pad)
  }

  // ----------------------------------------------------------------------------------------
  // Torn Cardboard
  // ----------------------------------------------------------------------------------------

  private fun cardboard(fx: TextEffectPainter.Fx): TextEffectMaterials.CachedLayer = cached(fx, "tc") {
    val pad = fx.st * 0.5f
    val mask = maskOf(fx, pad)
    val out = Bitmap.createBitmap(mask.width, mask.height, Bitmap.Config.ARGB_8888)
    val c = Canvas(out)
    val shadow = TextEffectMaterials.tintedPaint(applyAlpha(0xFF000000.toInt(), 80))
    shadow.maskFilter = TextEffectPainter.blurFilter(fx.st * 0.05f)
    c.save()
    c.translate(fx.st * 0.03f, fx.st * 0.05f)
    c.drawBitmap(mask, 0f, 0f, shadow)
    c.restore()
    // Corrugated brown board.
    maskedFill(c, mask) { fc ->
      val p = Paint(Paint.ANTI_ALIAS_FLAG)
      p.shader = LinearGradient(0f, 0f, 0f, mask.height.toFloat(), 0xFF8A5A33.toInt(), 0xFF4E3018.toInt(), Shader.TileMode.CLAMP)
      fc.drawRect(0f, 0f, mask.width.toFloat(), mask.height.toFloat(), p)
      // Corrugation stripes.
      val stripe = Paint(Paint.ANTI_ALIAS_FLAG)
      var x = 0f
      var i = 0
      while (x < mask.width) {
        stripe.color = if (i % 2 == 0) applyAlpha(0xFFC89B6A.toInt(), 26) else applyAlpha(0xFF241305.toInt(), 30)
        fc.drawRect(x, 0f, x + 2.4f, mask.height.toFloat(), stripe)
        x += fx.st * 0.14f
        i++
      }
      // Cardboard fibers.
      val grain = TextEffectMaterials.noiseTile("txe-grain", 0x600D, 64, baseCells = 24, octaves = 2, persistence = 0.7f)
      val gp = Paint(Paint.ANTI_ALIAS_FLAG)
      gp.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP)
      gp.alpha = 46
      gp.shader = BitmapShader(grain, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
      fc.drawRect(0f, 0f, mask.width.toFloat(), mask.height.toFloat(), gp)
    }
    layerOf(out, pad)
  }

  /** Rough torn-edge double contour drawn after the layer blit. */
  private fun tornEdges(fx: TextEffectPainter.Fx) {
    fx.strokePass { p ->
      p.strokeWidth = fx.st * 0.05f
      p.color = fx.a(0xFF3A2412.toInt(), 0.85f)
      p.strokeJoin = Paint.Join.ROUND
    }
    fx.strokePass(dx = fx.st * 0.022f, dy = fx.st * 0.022f) { p ->
      p.strokeWidth = fx.st * 0.032f
      p.color = fx.a(0xFF6B4A2B.toInt(), 0.6f)
    }
  }

  // ----------------------------------------------------------------------------------------
  // Textured Metal
  // ----------------------------------------------------------------------------------------

  private fun texturedMetal(fx: TextEffectPainter.Fx): TextEffectMaterials.CachedLayer = cached(fx, "tm") {
    val pad = fx.st * 0.45f
    val mask = maskOf(fx, pad)
    val out = Bitmap.createBitmap(mask.width, mask.height, Bitmap.Config.ARGB_8888)
    val c = Canvas(out)
    maskedFill(c, mask) { fc ->
      val p = Paint(Paint.ANTI_ALIAS_FLAG)
      p.shader = LinearGradient(
        0f, 0f, 0f, mask.height.toFloat(),
        intArrayOf(0xFFA8B2BC.toInt(), 0xFF6B7480.toInt(), 0xFF454E58.toInt()),
        floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
      )
      fc.drawRect(0f, 0f, mask.width.toFloat(), mask.height.toFloat(), p)
      // Brushed steel grain.
      val brushed = TextEffectMaterials.brushedTile("txe-brushed", 0xB1EEDL)
      val bp = Paint(Paint.ANTI_ALIAS_FLAG)
      bp.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP)
      bp.alpha = 80
      bp.shader = BitmapShader(brushed, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
      fc.drawRect(0f, 0f, mask.width.toFloat(), mask.height.toFloat(), bp)
      // Scratches catching the light.
      val scratch = Paint(Paint.ANTI_ALIAS_FLAG)
      scratch.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP)
      scratch.style = Paint.Style.STROKE
      repeat(9) {
        val x0 = fx.rnd.nextInt(mask.width).toFloat()
        val y0 = fx.rnd.nextInt(mask.height).toFloat()
        val dx = (fx.rnd.nextFloat() - 0.5f) * fx.st * 1.4f
        val dy = (fx.rnd.nextFloat() - 0.5f) * fx.st * 0.5f
        scratch.strokeWidth = 0.7f + fx.rnd.nextFloat() * 0.9f
        scratch.color = applyAlpha(0xFFE8EEF5.toInt(), 50)
        fc.drawLine(x0, y0, x0 + dx, y0 + dy, scratch)
        scratch.color = applyAlpha(0xFF1A2028.toInt(), 45)
        fc.drawLine(x0 + 0.8f, y0 + 0.8f, x0 + dx + 0.8f, y0 + dy + 0.8f, scratch)
      }
      scratch.style = Paint.Style.FILL
      scratch.xfermode = null
    }
    layerOf(out, pad)
  }

  private fun metalBevel(fx: TextEffectPainter.Fx) {
    val d = fx.st * 0.04f
    fx.strokePass(dx = d, dy = d) { p ->
      p.strokeWidth = fx.st * 0.075f
      p.color = fx.a(0xFF0B1220.toInt(), 0.8f)
    }
    fx.strokePass(dx = -d * 0.7f, dy = -d * 0.7f) { p ->
      p.strokeWidth = fx.st * 0.05f
      p.color = fx.a(0xFFE8EEF5.toInt(), 0.7f)
    }
  }

  // ----------------------------------------------------------------------------------------
  // Colorful Paint Drip (per-character, no whole-text mask)
  // ----------------------------------------------------------------------------------------

  /**
   * Kept here so every masked/surface style lives in one place: thick cartoon paint letters
   * with per-character colours, extruded 3D backs, gloss blobs and liquid drips.
   */
  private fun paintDripDirect(fx: TextEffectPainter.Fx) {
    val palette = intArrayOf(0xFFFF4F9A.toInt(), 0xFFFF8A00.toInt(), 0xFFFFD300.toInt(), 0xFF3DD68C.toInt(), 0xFF2E9BFF.toInt())
    fx.forEachChar { text, x, baseline, index ->
      val fill = palette[index % palette.size]
      val darker = TextEffectPainter.shade(fill, 0.55f)
      val charPath = android.graphics.Path()
      fx.paint.getTextPath(text, 0, text.length, x, baseline, charPath)
      val m = Matrix()
      m.setTranslate(fx.textDrawX, fx.textDrawY)
      charPath.transform(m)
      val bounds = android.graphics.RectF()
      charPath.computeBounds(bounds, true)
      if (bounds.isEmpty) return@forEachChar
      // Extruded cartoon back.
      fx.canvas.save()
      fx.canvas.translate(fx.st * 0.05f, fx.st * 0.065f)
      val backPaint = Paint(Paint.ANTI_ALIAS_FLAG)
      backPaint.color = fx.a(darker)
      fx.canvas.drawPath(charPath, backPaint)
      fx.canvas.restore()
      // Glossy paint fill.
      val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
      fillPaint.color = fx.a(fill)
      fx.canvas.drawPath(charPath, fillPaint)
      // Specular gloss blob near the top of the glyph.
      fx.canvas.save()
      fx.canvas.clipPath(charPath)
      val gloss = Paint(Paint.ANTI_ALIAS_FLAG)
      gloss.color = fx.a(0xFFFFFFFF.toInt(), 0.7f)
      fx.canvas.drawOval(
        bounds.centerX() - bounds.width() * 0.28f, bounds.top + bounds.height() * 0.08f,
        bounds.centerX() + bounds.width() * 0.10f, bounds.top + bounds.height() * 0.30f, gloss
      )
      fx.canvas.restore()
      // Liquid drips in the character's own colour.
      val drip = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = fx.a(TextEffectPainter.shade(fill, 0.85f))
      }
      val drips = 2 + fx.rnd.nextInt(2)
      for (d in 0 until drips) {
        val dx = bounds.left + bounds.width() * (0.22f + 0.56f * (d + fx.rnd.nextFloat()) / drips)
        val y0 = bounds.bottom - fx.st * 0.04f
        val len = fx.st * (0.12f + fx.rnd.nextFloat() * 0.22f)
        val w0 = fx.st * (0.05f + fx.rnd.nextFloat() * 0.045f)
        drip.strokeWidth = w0
        fx.canvas.drawLine(dx, y0, dx, y0 + len, drip)
        val bulb = Paint(Paint.ANTI_ALIAS_FLAG)
        bulb.color = fx.a(TextEffectPainter.shade(fill, 0.85f))
        fx.canvas.drawCircle(dx, y0 + len + w0 * 0.4f, w0 * 0.85f, bulb)
        val hl = Paint(Paint.ANTI_ALIAS_FLAG)
        hl.color = fx.a(0xFFFFFFFF.toInt(), 0.5f)
        fx.canvas.drawCircle(dx - w0 * 0.25f, y0 + len, w0 * 0.17f, hl)
      }
    }
  }
}
