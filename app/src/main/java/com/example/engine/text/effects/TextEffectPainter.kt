package com.example.engine.text.effects

import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.text.Layout
import com.example.domain.model.TextClip
import com.example.engine.text.EvaluatedTextState
import java.util.Random
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Procedural renderer for the 30 Text Effects presets ([TextEffectCatalog]).
 *
 * The painter OWNS the whole glyph render (like [com.example.engine.text.brush.BrushTextPainter]
 * does for brush styles): TextLayerRenderer hands over its canvas, clip, evaluated state and
 * StaticLayout right after the background/blur stages, and this object draws every pass the
 * preset needs - fills, gradients, contours, glows, drips, embers, bolts, splashes, scanlines.
 *
 * Guarantees:
 *  - Deterministic: all randomness comes from [seedFor] (effect id + text), so the editor
 *    preview, the gallery thumbnails and the exported frame render identical art.
 *  - Cheap when static: mask-composited styles cache their layer bitmap in
 *    [TextEffectMaterials.layerCache] keyed by effect + text + geometry, so a playing clip
 *    blits a cached layer instead of recomposing each frame.
 *  - Honours the clip's evaluated opacity, position, rotation and scale (the canvas transform
 *    is applied by the caller before this painter runs).
 */
object TextEffectPainter {

  // Preset ids (mirrored from TextEffectCatalog for fast switch dispatch).
  private const val FIRE_OUTLINE = "txe_fire_outline"
  private const val BURNING_FIRE = "txe_burning_fire"
  private const val ELECTRIC_BLUE_NEON = "txe_electric_blue_neon"
  private const val VIVID_GREEN_NEON = "txe_vivid_green_neon"
  private const val YELLOW_GOLD_NEON = "txe_yellow_gold_neon"
  private const val MULTICOLOR_NEON = "txe_multicolor_neon"
  private const val BLOOD_DRIP = "txe_blood_drip"
  private const val HORROR_SLASH = "txe_horror_slash"
  private const val BLACK_BRUSH = "txe_black_brush"
  private const val PAINT_DRIP = "txe_paint_drip"
  private const val RAINBOW_SPLATTER = "txe_rainbow_splatter"
  private const val SILVER_CHROME = "txe_silver_chrome"
  private const val GLOSSY_ORANGE = "txe_glossy_orange"
  private const val PAPER_CUTOUT = "txe_paper_cutout"
  private const val TORN_CARDBOARD = "txe_torn_cardboard"
  private const val GRUNGE_WHITE = "txe_grunge_white"
  private const val COMIC_RED = "txe_comic_red"
  private const val WHITE_OUTLINE = "txe_white_outline"
  private const val GOLD_METALLIC = "txe_gold_metallic"
  private const val PURPLE_GLOW = "txe_purple_glow"
  private const val CYAN_GLOW = "txe_cyan_glow"
  private const val ICE = "txe_ice"
  private const val SMOKE = "txe_smoke"
  private const val LAVA = "txe_lava"
  private const val ELECTRIC = "txe_electric"
  private const val RGB_GLITCH = "txe_rgb_glitch"
  private const val VHS = "txe_vhs"
  private const val PINK_NEON = "txe_pink_neon"
  private const val TEXTURED_METAL = "txe_textured_metal"

  fun seedFor(effectId: String, text: String): Long {
    var h = 1125899906842597L
    for (c in effectId) h = 31L * h + c.code
    h = 31L * h + '|'.code
    for (c in text) h = 31L * h + c.code
    return h
  }

  /** Per-call render context shared by every effect function. */
  internal class Fx(
    val canvas: Canvas,
    val clip: TextClip,
    val state: EvaluatedTextState,
    val layout: Layout,
    val paint: Paint,
    val textDrawX: Float,
    val textDrawY: Float,
    val textW: Float,
    val textH: Float,
    val sf: Float,
    val op: Float,
    val key: String
  ) {
    /** Reference glyph height (px) for stroke widths and effect spacing. */
    val st: Float = paint.textSize.coerceAtLeast(4f)

    /** Deterministic randomness for THIS effect + text. */
    val rnd: Random = Random(seedFor(key, clip.text))

    /**
     * Second independent stream for art drawn on the main canvas AFTER a cached layer is
     * blitted. The cached build path only runs on a cache miss (consuming [rnd]), so any
     * post-pass art must draw from a stream that is never consumed by the build step -
     * otherwise accents would jump between the first and later frames.
     */
    val postRnd: Random = Random(seedFor(key, clip.text) + 0x9E3779B9L)

    val bbox = RectF(textDrawX, textDrawY, textDrawX + textW, textDrawY + textH)

    private val hasRtl: Boolean = clip.text.any {
      it in '\u0600'..'\u06FF' || it in '\u0750'..'\u077F' || it in '\uFB50'..'\uFDFF' || it in '\uFE70'..'\uFEFF'
    }

    fun a(color: Int, alphaScale: Float = 1f): Int {
      val base = (color ushr 24) / 255f
      val out = (base * op * alphaScale * 255f).toInt().coerceIn(0, 255)
      return (out shl 24) or (color and 0xFFFFFF)
    }

    /** Draws the layout through [p] at the text origin (+ optional pixel offset). */
    fun drawLayout(p: Paint, dx: Float = 0f, dy: Float = 0f) {
      canvas.save()
      canvas.translate(textDrawX + dx, textDrawY + dy)
      layout.draw(canvas)
      canvas.restore()
    }

    /** Stroke pass of the whole layout with [configure] applied to the shared paint. */
    fun strokePass(dx: Float = 0f, dy: Float = 0f, configure: (Paint) -> Unit) {
      val savedStyle = paint.style
      val savedW = paint.strokeWidth
      val savedColor = paint.color
      val savedAlpha = paint.alpha
      val savedShader = paint.shader
      paint.style = Paint.Style.STROKE
      paint.shader = null
      configure(paint)
      drawLayout(paint, dx, dy)
      paint.style = savedStyle
      paint.strokeWidth = savedW
      paint.color = savedColor
      paint.alpha = savedAlpha
      paint.shader = savedShader
      paint.clearShadowLayer()
    }

    /** Fill pass of the whole layout with [configure] applied to the shared paint. */
    fun fillPass(dx: Float = 0f, dy: Float = 0f, configure: (Paint) -> Unit) {
      val savedStyle = paint.style
      val savedColor = paint.color
      val savedAlpha = paint.alpha
      val savedShader = paint.shader
      paint.style = Paint.Style.FILL
      configure(paint)
      drawLayout(paint, dx, dy)
      paint.style = savedStyle
      paint.color = savedColor
      paint.alpha = savedAlpha
      paint.shader = savedShader
      paint.clearShadowLayer()
    }

    /**
     * Combined glyph outline path in CANVAS coordinates (layout coords translated to the
     * text origin). Used by the fire contour and ember placement.
     */
    fun glyphPath(): Path {
      val path = Path()
      val lineCount = layout.lineCount
      for (line in 0 until lineCount) {
        val start = layout.getLineStart(line)
        val end = layout.getLineEnd(line)
        if (end <= start) continue
        val x: Float = layout.getLineLeft(line)
        val y: Float = layout.getLineBaseline(line).toFloat()
        val lineText: String = layout.text.substring(start, end)
        paint.getTextPath(lineText, 0, lineText.length, x, y, path)
      }
      val m = Matrix()
      m.setTranslate(textDrawX, textDrawY)
      path.transform(m)
      return path
    }

    /**
     * Iterates visible characters with their drawing x/baseline in layout coordinates.
     * RTL scripts fall back to a single whole-line call so ligature shaping stays intact.
     */
    inline fun forEachChar(wholeLineFallback: Boolean = false, action: (text: String, x: Float, baseline: Float, index: Int) -> Unit) {
      var index = 0
      for (line in 0 until layout.lineCount) {
        val start = layout.getLineStart(line)
        val end = layout.getLineEnd(line)
        if (end <= start) continue
        val lineText: String = layout.text.substring(start, end)
        val x0: Float = layout.getLineLeft(line)
        val y: Float = layout.getLineBaseline(line).toFloat()
        if (hasRtl || wholeLineFallback) {
          action(lineText, x0, y, index++)
        } else {
          var x = x0
          for (c in lineText) {
            action(c.toString(), x, y, index++)
            x += paint.measureText(c.toString())
          }
        }
      }
    }

    fun radialDot(x: Float, y: Float, radius: Float, coreColor: Int, haloColor: Int, alphaScale: Float = 1f) {
      val shader = RadialGradient(x, y, radius.coerceAtLeast(0.5f), intArrayOf(a(coreColor, alphaScale), a(haloColor, alphaScale * 0.6f), a(haloColor and 0x00FFFFFF, 0f)), floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP)
      val dot = Paint(Paint.ANTI_ALIAS_FLAG)
      dot.shader = shader
      canvas.drawCircle(x, y, radius.coerceAtLeast(0.5f), dot)
    }
  }

  // ----------------------------------------------------------------------------------------
  // Entry
  // ----------------------------------------------------------------------------------------

  fun draw(
    canvas: Canvas,
    clip: TextClip,
    state: EvaluatedTextState,
    layout: Layout,
    paint: Paint,
    textDrawX: Float,
    textDrawY: Float,
    textW: Float,
    textH: Float,
    scaleFactor: Float
  ) {
    val key = clip.effectStyle.trim().lowercase()
    if (textW < 8f || textH < 8f) {
      // Degenerate box: fall back to a plain fill so the clip is still visible.
      paint.style = Paint.Style.FILL
      paint.shader = null
      paint.color = clip.textColor.toInt()
      paint.alpha = (state.opacity * 255).toInt().coerceIn(0, 255)
      canvas.save()
      canvas.translate(textDrawX, textDrawY)
      layout.draw(canvas)
      canvas.restore()
      return
    }
    val fx = Fx(canvas, clip, state, layout, paint, textDrawX, textDrawY, textW, textH, scaleFactor, state.opacity.coerceIn(0f, 1f), key)
    when (key) {
      FIRE_OUTLINE -> fireOutline(fx)
      BURNING_FIRE, LAVA, SMOKE, ICE, GRUNGE_WHITE, BLOOD_DRIP, HORROR_SLASH,
      PAPER_CUTOUT, TORN_CARDBOARD, TEXTURED_METAL ->
        TextEffectSurfaceStyles.drawMasked(fx)
      ELECTRIC_BLUE_NEON -> neon(fx, 0xFF2E86FF.toInt(), 0xFF2E86FF.toInt(), 0xFFE8F4FF.toInt(), 0.075f, coreAlpha = 1f)
      VIVID_GREEN_NEON -> neon(fx, 0xFF39FF14.toInt(), 0xFF2ECC40.toInt(), 0xFFEAFFEA.toInt(), 0.075f, coreAlpha = 1f)
      YELLOW_GOLD_NEON -> neon(fx, 0xFFFFC400.toInt(), 0xFFFFB300.toInt(), 0xFFFFF6C8.toInt(), 0.075f, coreAlpha = 1f)
      MULTICOLOR_NEON -> multicolorNeon(fx)
      PURPLE_GLOW -> neon(fx, 0xFFB14BFF.toInt(), 0xFFC026D3.toInt(), 0xFFF5D0FE.toInt(), 0.08f, coreAlpha = 0.92f)
      CYAN_GLOW -> neon(fx, 0xFF22D3EE.toInt(), 0xFF06B6D4.toInt(), 0xFFECFEFF.toInt(), 0.08f, coreAlpha = 0.95f)
      PINK_NEON -> neon(fx, 0xFFFF2D95.toInt(), 0xFFFF2D95.toInt(), 0xFFFFD6E8.toInt(), 0.05f, coreAlpha = 0.9f)
      SILVER_CHROME -> metal(fx, chromeStops(), 0xFF0B1220.toInt(), 0xFFF8FAFC.toInt())
      GOLD_METALLIC -> metal(fx, goldStops(), 0xFF4A2B05.toInt(), 0xFFFFF3B0.toInt(), warmGlow = true)
      GLOSSY_ORANGE -> metal(fx, glossyOrangeStops(), 0xFF5A2000.toInt(), 0xFFFFE9C4.toInt(), glossBand = true)
      COMIC_RED -> comic(fx)
      WHITE_OUTLINE -> whiteOutline(fx)
      BLACK_BRUSH -> blackBrush(fx)
      RAINBOW_SPLATTER -> rainbowSplatter(fx)
      PAINT_DRIP -> paintDrip(fx)
      RGB_GLITCH -> rgbGlitch(fx)
      VHS -> vhs(fx)
      ELECTRIC -> electric(fx)
      else -> {
        // Unknown txe_ id (future preset or downgrade): render a clean solid fill so the
        // clip never disappears instead of drawing nothing.
        fx.fillPass {
          it.color = clip.textColor.toInt()
          it.alpha = fx.a(0xFF000000.toInt() or (clip.textColor.toInt() and 0xFFFFFF))
        }
      }
    }
  }

  // ----------------------------------------------------------------------------------------
  // Palette helpers
  // ----------------------------------------------------------------------------------------

  private fun chromeStops() = listOf(
    0f to 0xFFFFFFFF.toInt(), 0.20f to 0xFFD7DEE8.toInt(), 0.44f to 0xFF94A7BB.toInt(),
    0.50f to 0xFF33415A.toInt(), 0.56f to 0xFF8FA3B8.toInt(), 0.78f to 0xFFE8EEF5.toInt(),
    1f to 0xFFFDFEFF.toInt()
  )

  private fun goldStops() = listOf(
    0f to 0xFFFFF7C2.toInt(), 0.30f to 0xFFF7C948.toInt(), 0.55f to 0xFFB45309.toInt(),
    0.72f to 0xFF8A5A0B.toInt(), 0.88f to 0xFFFDE68A.toInt(), 1f to 0xFFFFFBEB.toInt()
  )

  private fun glossyOrangeStops() = listOf(
    0f to 0xFFFFDD55.toInt(), 0.38f to 0xFFFF9500.toInt(), 0.72f to 0xFFE8590C.toInt(),
    1f to 0xFFB33B00.toInt()
  )

  private fun fireStops() = listOf(
    0f to 0xFF200300.toInt(), 0.30f to 0xFF7A1600.toInt(), 0.52f to 0xFFE63E00.toInt(),
    0.72f to 0xFFFF9500.toInt(), 0.88f to 0xFFFFD500.toInt(), 1f to 0xFFFFF8B0.toInt()
  )

  // ----------------------------------------------------------------------------------------
  // Neon family
  // ----------------------------------------------------------------------------------------

  private fun neon(fx: Fx, outline: Int, glow: Int, core: Int, strokeF: Float, coreAlpha: Float) {
    // Outer halos: wide soft strokes tinted with the glow colour.
    val halos = listOf(0.42f * fx.st to 0.14f, 0.22f * fx.st to 0.26f, 0.10f * fx.st to 0.5f)
    halos.forEach { (r, a) ->
      fx.strokePass { p ->
        p.strokeWidth = r
        p.color = fx.a(glow, a)
        p.setShadowLayer(r * 0.9f, 0f, 0f, fx.a(glow, a * 0.8f))
      }
    }
    // The tube itself.
    fx.strokePass { p ->
      p.strokeWidth = fx.st * strokeF
      p.color = fx.a(outline)
      p.setShadowLayer(fx.st * 0.10f, 0f, 0f, fx.a(glow, 0.85f))
    }
    // Bright inner core.
    fx.strokePass { p ->
      p.strokeWidth = fx.st * strokeF * 0.38f
      p.color = fx.a(core, coreAlpha)
    }
  }

  private fun multicolorNeon(fx: Fx) {
    val palette = intArrayOf(0xFFFF4FD8.toInt(), 0xFFA855F7.toInt(), 0xFF22D3EE.toInt(), 0xFF3B82F6.toInt())
    // Halos: one tinted pass per palette colour keeps the multicolour glow continuous.
    palette.forEach { c ->
      fx.strokePass { p ->
        p.strokeWidth = 0.16f * fx.st
        p.color = fx.a(c, 0.12f)
        p.setShadowLayer(0.24f * fx.st, 0f, 0f, fx.a(c, 0.35f))
      }
    }
    // Per-character tube outline + core.
    fx.forEachChar { text, x, baseline, index ->
      val c = palette[index % palette.size]
      fx.canvas.save()
      fx.canvas.translate(fx.textDrawX, fx.textDrawY)
      val saved = Paint(fx.paint)
      saved.style = Paint.Style.STROKE
      saved.shader = null
      saved.color = fx.a(c)
      saved.strokeWidth = fx.st * 0.075f
      saved.setShadowLayer(fx.st * 0.09f, 0f, 0f, fx.a(c, 0.85f))
      fx.canvas.drawText(text, x, baseline, saved)
      saved.strokeWidth = fx.st * 0.028f
      saved.color = fx.a(0xFFFFFFFF.toInt(), 0.9f)
      saved.clearShadowLayer()
      fx.canvas.drawText(text, x, baseline, saved)
      fx.canvas.restore()
    }
  }

  // ----------------------------------------------------------------------------------------
  // Metal / gradient family
  // ----------------------------------------------------------------------------------------

  private fun metal(fx: Fx, stops: List<Pair<Float, Int>>, darkBevel: Int, lightBevel: Int, glossBand: Boolean = false, warmGlow: Boolean = false) {
    val d = fx.st * 0.045f
    // Soft drop shadow via a pre-fill.
    fx.fillPass { p ->
      p.shader = null
      p.color = fx.a(0xFF0F172A.toInt(), 0.85f)
      p.setShadowLayer(fx.st * 0.09f, fx.st * 0.03f, fx.st * 0.05f, fx.a(0xFF000000.toInt(), 0.6f))
    }
    // Bevel strokes (dark bottom-right, light top-left).
    fx.strokePass(dx = d, dy = d) { p ->
      p.strokeWidth = fx.st * 0.085f
      p.color = fx.a(darkBevel, 0.85f)
    }
    fx.strokePass(dx = -d * 0.7f, dy = -d * 0.7f) { p ->
      p.strokeWidth = fx.st * 0.06f
      p.color = fx.a(lightBevel, 0.75f)
    }
    // Gradient fill.
    fx.fillPass { p ->
      val shader = LinearGradient(0f, fx.textDrawY, 0f, fx.textDrawY + fx.textH, stops.map { it.second }.toIntArray(), stops.map { it.first }.toFloatArray(), Shader.TileMode.CLAMP)
      p.shader = shader
      if (warmGlow) p.setShadowLayer(fx.st * 0.10f, 0f, 0f, fx.a(0xFFF59E0B.toInt(), 0.55f)) else p.clearShadowLayer()
      p.alpha = fx.a(0xFF000000.toInt()) ushr 24
    }
    // Glossy highlight band across the upper half (glossy orange).
    if (glossBand) {
      fx.canvas.save()
      fx.canvas.clipRect(fx.textDrawX, fx.textDrawY, fx.textDrawX + fx.textW, fx.textDrawY + fx.textH * 0.46f)
      fx.fillPass { p ->
        p.shader = null
        p.color = fx.a(0xFFFFFFFF.toInt(), 0.55f)
      }
      fx.canvas.restore()
    }
  }

  // ----------------------------------------------------------------------------------------
  // Comic / outline
  // ----------------------------------------------------------------------------------------

  private fun comic(fx: Fx) {
    // Dimensional shadow.
    fx.fillPass(dx = fx.st * 0.07f, dy = fx.st * 0.07f) { p ->
      p.shader = null
      p.color = fx.a(0xFF000000.toInt(), 0.75f)
    }
    // Thick black outer stroke.
    fx.strokePass { p ->
      p.strokeWidth = fx.st * 0.16f
      p.strokeJoin = Paint.Join.ROUND
      p.color = fx.a(0xFF000000.toInt())
    }
    // Red inner border.
    fx.strokePass { p ->
      p.strokeWidth = fx.st * 0.085f
      p.color = fx.a(0xFFD90429.toInt())
    }
    // White fill.
    fx.fillPass { p ->
      p.shader = null
      p.color = fx.a(0xFFFFFFFF.toInt())
    }
  }

  private fun whiteOutline(fx: Fx) {
    fx.strokePass { p ->
      p.strokeWidth = (fx.st * 0.055f).coerceAtLeast(1.2f)
      p.color = fx.a(0xFFFFFFFF.toInt(), 0.55f)
    }
    fx.strokePass { p ->
      p.strokeWidth = (fx.st * 0.028f).coerceAtLeast(0.8f)
      p.color = fx.a(0xFFFFFFFF.toInt())
    }
  }

  // ----------------------------------------------------------------------------------------
  // Fire outline (contour flames + embers, hollow interior)
  // ----------------------------------------------------------------------------------------

  private fun fireOutline(fx: Fx) {
    val path = fx.glyphPath()
    val measure = PathMeasure(path, false)
    val fireShader = LinearGradient(
      0f, fx.textDrawY, 0f, fx.textDrawY + fx.textH,
      intArrayOf(0xFFFFF08A.toInt(), 0xFFFF9500.toInt(), 0xFFE63E00.toInt(), 0xFFB31B00.toInt()),
      floatArrayOf(0f, 0.4f, 0.78f, 1f), Shader.TileMode.CLAMP
    )
    // Hot outer glow.
    fx.canvas.save()
    fx.paint.style = Paint.Style.STROKE
    fx.paint.shader = null
    fx.paint.strokeWidth = fx.st * 0.16f
    fx.paint.color = fx.a(0xFFFF6A00.toInt(), 0.35f)
    fx.paint.setShadowLayer(fx.st * 0.30f, 0f, 0f, fx.a(0xFFFF3D00.toInt(), 0.8f))
    fx.canvas.drawPath(path, fx.paint)
    fx.paint.clearShadowLayer()
    fx.canvas.restore()
    // Flaming contour (vertical fire gradient) + glowing hot edge.
    fx.canvas.save()
    fx.paint.style = Paint.Style.STROKE
    fx.paint.strokeWidth = fx.st * 0.085f
    fx.paint.shader = fireShader
    fx.paint.color = 0xFFFFFFFF.toInt()
    fx.paint.setShadowLayer(fx.st * 0.08f, 0f, fx.st * 0.02f, fx.a(0xFFFF7A00.toInt(), 0.9f))
    fx.canvas.drawPath(path, fx.paint)
    fx.paint.clearShadowLayer()
    // Bright inner contour line.
    fx.paint.shader = null
    fx.paint.strokeWidth = fx.st * 0.028f
    fx.paint.color = fx.a(0xFFFFE08A.toInt(), 0.95f)
    fx.canvas.drawPath(path, fx.paint)
    fx.canvas.restore()
    val total = measure.length
    // Flame licks rising off the upper contour.
    if (total > 4f) {
      val licks = (total / (fx.st * 0.55f)).toInt().coerceIn(6, 22)
      for (i in 0 until licks) {
        val dist = fx.rnd.nextFloat() * total
        val pos = FloatArray(2)
        measure.getPosTan(dist, pos, null)
        if (pos[1] > fx.textDrawY + fx.textH * 0.55f) continue // flames rise from the upper half
        var lx = pos[0]
        var ly = pos[1]
        val lickH = fx.st * (0.10f + fx.rnd.nextFloat() * 0.18f)
        repeat(3) { s ->
          lx += (fx.rnd.nextFloat() - 0.5f) * fx.st * 0.07f
          ly -= lickH / 3f
          val r = fx.st * 0.055f * (1f - s / 4f)
          fx.radialDot(lx, ly, r, if (s == 0) 0xFFFFC400.toInt() else 0xFFFF6A00.toInt(), 0xFFE63E00.toInt(), 0.8f)
        }
      }
    }
    // Tiny embers drifting off the contour.
    if (total > 4f) {
      val count = (total / (fx.st * 0.35f)).toInt().coerceIn(8, 42)
      for (i in 0 until count) {
        val dist = fx.rnd.nextFloat() * total
        val pos = FloatArray(2)
        measure.getPosTan(dist, pos, null)
        val jx = pos[0] + (fx.rnd.nextFloat() - 0.5f) * fx.st * 0.30f
        val jy = pos[1] + (fx.rnd.nextFloat() - 0.5f) * fx.st * 0.30f
        fx.radialDot(jx, jy, fx.st * (0.03f + fx.rnd.nextFloat() * 0.06f), 0xFFFFE28A.toInt(), 0xFFFF6A00.toInt(), 0.9f)
      }
    }
  }

  // ----------------------------------------------------------------------------------------
  // Black brush stroke band
  // ----------------------------------------------------------------------------------------

  private fun blackBrush(fx: Fx) {
    val cy = fx.textDrawY + fx.textH * 0.55f
    val bandHalf = fx.textH * 0.24f
    val brush = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      style = Paint.Style.STROKE
      strokeCap = Paint.Cap.ROUND
      color = fx.a(0xFF0A0A0C.toInt())
    }
    // Rough horizontal dry-brush band: overlapping jittered strokes. The band is near-black
    // on video but lifted a touch above pure black so it also reads on dark preview frames.
    val strokes = 26
    for (i in 0 until strokes) {
      val y = cy + (fx.rnd.nextFloat() - 0.5f) * 2f * bandHalf
      val span = fx.textW * 1.18f * (0.78f + fx.rnd.nextFloat() * 0.30f)
      val x0 = fx.textDrawX - fx.textW * 0.09f + (fx.rnd.nextFloat() - 0.5f) * fx.textW * 0.05f
      brush.strokeWidth = fx.textH * (0.045f + fx.rnd.nextFloat() * 0.085f)
      brush.color = if (fx.rnd.nextBoolean()) fx.a(0xFF1D1D24.toInt()) else fx.a(0xFF262630.toInt())
      brush.alpha = fx.a(0xFF000000.toInt(), 0.65f + fx.rnd.nextFloat() * 0.35f) ushr 24
      fx.canvas.drawLine(x0, y, x0 + span, y + (fx.rnd.nextFloat() - 0.5f) * fx.textH * 0.02f, brush)
    }
    // Dry-brush edge ticks (short broken strokes at the band ends).
    for (i in 0 until 8) {
      val side = if (i % 2 == 0) fx.textDrawX - fx.textW * 0.02f else fx.textDrawX + fx.textW * 1.02f
      val y = cy + (fx.rnd.nextFloat() - 0.5f) * 2f * bandHalf
      val len = fx.textW * (0.04f + fx.rnd.nextFloat() * 0.08f)
      brush.strokeWidth = fx.textH * (0.03f + fx.rnd.nextFloat() * 0.04f)
      brush.color = fx.a(0xFF22222B.toInt())
      brush.alpha = fx.a(0xFF000000.toInt(), 0.6f) ushr 24
      val dir = if (i % 2 == 0) -1f else 1f
      fx.canvas.drawLine(side, y, side + dir * len, y, brush)
    }
    // Bold letters over the band (user colour when bright enough, white otherwise).
    fx.fillPass { p ->
      p.shader = null
      p.color = fx.a(fx.clip.textColor.toInt().takeIf { luminance(it) > 0.30f } ?: 0xFFFFFFFF.toInt())
    }
  }

  // ----------------------------------------------------------------------------------------
  // Rainbow brush splatter
  // ----------------------------------------------------------------------------------------

  private fun rainbowSplatter(fx: Fx) {
    val palette = intArrayOf(0xFFFF3B30.toInt(), 0xFFFF9500.toInt(), 0xFFFFCC00.toInt(), 0xFF34C759.toInt(), 0xFF00C7BE.toInt(), 0xFF007AFF.toInt(), 0xFFAF52DE.toInt(), 0xFFFF2D55.toInt())
    val blob = Paint(Paint.ANTI_ALIAS_FLAG)
    val count = 13
    for (i in 0 until count) {
      val color = fx.a(palette[i % palette.size], 0.85f)
      blob.color = color
      blob.style = Paint.Style.FILL
      // Position: ring around the text bbox.
      val side = fx.rnd.nextInt(4)
      val t = fx.rnd.nextFloat()
      val (cx, cy) = when (side) {
        0 -> fx.textDrawX + fx.textW * t to fx.textDrawY - fx.textH * (0.10f + fx.rnd.nextFloat() * 0.28f)
        1 -> fx.textDrawX + fx.textW * t to fx.textDrawY + fx.textH * (1.06f + fx.rnd.nextFloat() * 0.24f)
        2 -> fx.textDrawX - fx.textW * (0.06f + fx.rnd.nextFloat() * 0.18f) to fx.textDrawY + fx.textH * t
        else -> fx.textDrawX + fx.textW * (1.06f + fx.rnd.nextFloat() * 0.18f) to fx.textDrawY + fx.textH * t
      }
      val r = fx.textH * (0.06f + fx.rnd.nextFloat() * 0.13f)
      fx.canvas.drawCircle(cx, cy, r, blob)
      // Satellite droplets.
      val sats = 3 + fx.rnd.nextInt(4)
      for (s in 0 until sats) {
        val ang = fx.rnd.nextFloat() * 2f * Math.PI.toFloat()
        val dist = r * (1.15f + fx.rnd.nextFloat() * 1.15f)
        blob.color = fx.a(palette[i % palette.size], 0.7f)
        fx.canvas.drawCircle(cx + cos(ang) * dist, cy + sin(ang) * dist, r * (0.06f + fx.rnd.nextFloat() * 0.14f), blob)
      }
      // Brush swash arc.
      blob.style = Paint.Style.STROKE
      blob.strokeCap = Paint.Cap.ROUND
      blob.strokeWidth = r * 0.32f
      blob.color = fx.a(palette[i % palette.size], 0.6f)
      val arcRect = RectF(cx - r * 1.5f, cy - r * 1.5f, cx + r * 1.5f, cy + r * 1.5f)
      fx.canvas.drawArc(arcRect, fx.rnd.nextFloat() * 360f, 35f + fx.rnd.nextFloat() * 65f, false, blob)
    }
    // Bold rainbow letters.
    fx.fillPass { p ->
      p.setShadowLayer(fx.st * 0.06f, fx.st * 0.02f, fx.st * 0.035f, fx.a(0xFF000000.toInt(), 0.7f))
      p.shader = LinearGradient(
        fx.textDrawX, 0f, fx.textDrawX + fx.textW, 0f,
        intArrayOf(0xFFFF3B30.toInt(), 0xFFFF9500.toInt(), 0xFFFFCC00.toInt(), 0xFF34C759.toInt(), 0xFF00C7BE.toInt(), 0xFF3B82F6.toInt(), 0xFFAF52DE.toInt()),
        null, Shader.TileMode.CLAMP
      )
      p.alpha = fx.a(0xFF000000.toInt()) ushr 24
    }
  }

  // ----------------------------------------------------------------------------------------
  // Colorful paint drip (per-char cartoon paint)
  // ----------------------------------------------------------------------------------------

  private fun paintDrip(fx: Fx) {
    val palette = intArrayOf(0xFFFF4F9A.toInt(), 0xFFFF8A00.toInt(), 0xFFFFD300.toInt(), 0xFF3DD68C.toInt(), 0xFF2E9BFF.toInt())
    fx.forEachChar { text, x, baseline, index ->
      val fill = palette[index % palette.size]
      val darker = shade(fill, 0.55f)
      val charPath = Path()
      fx.paint.getTextPath(text, 0, text.length, x, baseline, charPath)
      val m = Matrix()
      m.setTranslate(fx.textDrawX, fx.textDrawY)
      charPath.transform(m)
      val bounds = RectF()
      charPath.computeBounds(bounds, true)
      if (bounds.isEmpty) return@forEachChar
      val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fx.a(fill) }
      // Cartoon 3D: darker extruded copy behind.
      fx.canvas.save()
      fx.canvas.translate(fx.st * 0.045f, fx.st * 0.06f)
      val backPaint = Paint(fillPaint)
      backPaint.color = fx.a(darker)
      fx.canvas.drawPath(charPath, backPaint)
      fx.canvas.restore()
      fx.canvas.drawPath(charPath, fillPaint)
      // Gloss highlight clipped to the upper part of the glyph.
      fx.canvas.save()
      fx.canvas.clipPath(charPath)
      val gloss = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fx.a(0xFFFFFFFF.toInt(), 0.75f) }
      fx.canvas.drawOval(
        bounds.centerX() - bounds.width() * 0.30f, bounds.top + bounds.height() * 0.06f,
        bounds.centerX() + bounds.width() * 0.10f, bounds.top + bounds.height() * 0.30f, gloss
      )
      fx.canvas.restore()
      // Liquid drips hanging from the glyph bottom.
      val dripPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = fx.a(fill)
      }
      val drips = 2 + fx.rnd.nextInt(2)
      for (d in 0 until drips) {
        val dx = bounds.left + bounds.width() * (0.2f + 0.6f * (d + fx.rnd.nextFloat()) / drips)
        val y0 = bounds.bottom - fx.st * 0.05f
        val len = fx.st * (0.14f + fx.rnd.nextFloat() * 0.24f)
        val w0 = fx.st * (0.05f + fx.rnd.nextFloat() * 0.05f)
        dripPaint.strokeWidth = w0
        fx.canvas.drawLine(dx, y0, dx, y0 + len, dripPaint)
        val bulb = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fx.a(fill) }
        fx.canvas.drawCircle(dx, y0 + len + w0 * 0.4f, w0 * 0.85f, bulb)
        val hl = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fx.a(0xFFFFFFFF.toInt(), 0.55f) }
        fx.canvas.drawCircle(dx - w0 * 0.25f, y0 + len + w0 * 0.1f, w0 * 0.18f, hl)
      }
    }
  }

  // ----------------------------------------------------------------------------------------
  // RGB glitch / VHS retro
  // ----------------------------------------------------------------------------------------

  private fun rgbGlitch(fx: Fx) {
    val off = fx.textH * 0.045f
    fun passes(alphaScale: Float) {
      fx.fillPass(dx = -off, dy = 0f) { p ->
        p.shader = null
        p.color = fx.a(0xFFFF0040.toInt(), 0.75f * alphaScale)
      }
      fx.fillPass(dx = off, dy = 0f) { p ->
        p.shader = null
        p.color = fx.a(0xFF00E5FF.toInt(), 0.75f * alphaScale)
      }
      fx.fillPass(dy = off * 0.55f) { p ->
        p.shader = null
        p.color = fx.a(0xFFFF00FF.toInt(), 0.45f * alphaScale)
      }
      fx.fillPass { p ->
        p.shader = null
        p.color = fx.a(0xFFFFFFFF.toInt(), 0.94f * alphaScale)
      }
    }
    passes(1f)
    // Horizontal digital glitch fragments: displaced band re-draws.
    val bands = 3
    repeat(bands) {
      val bandH = fx.textH * (0.05f + fx.rnd.nextFloat() * 0.10f)
      val y0 = fx.textDrawY + fx.rnd.nextFloat() * (fx.textH - bandH)
      val shift = (if (fx.rnd.nextBoolean()) 1f else -1f) * fx.textW * (0.015f + fx.rnd.nextFloat() * 0.045f)
      fx.canvas.save()
      fx.canvas.clipRect(fx.textDrawX, y0, fx.textDrawX + fx.textW, y0 + bandH)
      fx.canvas.translate(shift, 0f)
      passes(0.9f)
      fx.canvas.restore()
    }
    // Scanlines over the text block.
    val line = Paint(Paint.ANTI_ALIAS_FLAG)
    line.color = fx.a(0xFF000000.toInt(), 0.28f)
    var y = fx.textDrawY + 1f
    while (y < fx.textDrawY + fx.textH) {
      fx.canvas.drawRect(fx.textDrawX, y, fx.textDrawX + fx.textW, y + 1f, line)
      y += 3f
    }
  }

  private fun vhs(fx: Fx) {
    // Chromatic bleed copies under the base.
    fx.fillPass(dx = -fx.textH * 0.022f, dy = 0f) { p ->
      p.shader = null
      p.color = fx.a(0xFFFF3B30.toInt(), 0.5f)
    }
    fx.fillPass(dx = fx.textH * 0.022f, dy = 0f) { p ->
      p.shader = null
      p.color = fx.a(0xFF2E9BFF.toInt(), 0.5f)
    }
    fx.fillPass { p ->
      p.shader = null
      p.color = fx.a(0xFFEFEFF3.toInt(), 0.96f)
    }
    // Analog interference lines.
    val bands = 2 + fx.rnd.nextInt(2)
    val bandPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    repeat(bands) {
      val y = fx.textDrawY + fx.rnd.nextFloat() * fx.textH
      bandPaint.color = fx.a(0xFFFFFFFF.toInt(), 0.4f)
      fx.canvas.drawRect(fx.textDrawX, y, fx.textDrawX + fx.textW, y + 2f, bandPaint)
      bandPaint.color = fx.a(0xFF101418.toInt(), 0.3f)
      fx.canvas.drawRect(fx.textDrawX, y + 2.5f, fx.textDrawX + fx.textW, y + 4f, bandPaint)
    }
    // One horizontal tracking-jitter band (displaced re-draw).
    val bandH = fx.textH * 0.08f
    val y0 = fx.textDrawY + fx.rnd.nextFloat() * (fx.textH - bandH)
    fx.canvas.save()
    fx.canvas.clipRect(fx.textDrawX, y0, fx.textDrawX + fx.textW, y0 + bandH)
    fx.canvas.translate(fx.textW * 0.02f, 0f)
    fx.fillPass { p ->
      p.shader = null
      p.color = fx.a(0xFFEFEFF3.toInt(), 0.9f)
    }
    fx.canvas.restore()
    // Faint film grain.
    val grain = Paint(Paint.ANTI_ALIAS_FLAG)
    repeat(16) {
      val gx = fx.textDrawX + fx.rnd.nextFloat() * fx.textW
      val gy = fx.textDrawY + fx.rnd.nextFloat() * fx.textH
      grain.color = fx.a(if (fx.rnd.nextBoolean()) 0xFFFFFFFF.toInt() else 0xFF0A0A0A.toInt(), 0.14f)
      fx.canvas.drawCircle(gx, gy, 0.6f + fx.rnd.nextFloat() * 0.9f, grain)
    }
  }

  // ----------------------------------------------------------------------------------------
  // Electric text
  // ----------------------------------------------------------------------------------------

  private fun electric(fx: Fx) {
    // Solid base (bright user colour or white) + electric-blue contour.
    fx.fillPass { p ->
      p.shader = null
      p.color = fx.a(fx.clip.textColor.toInt().takeIf { luminance(it) > 0.35f } ?: 0xFFF5FAFF.toInt())
    }
    fx.strokePass { p ->
      p.strokeWidth = fx.st * 0.05f
      p.color = fx.a(0xFF35A7FF.toInt(), 0.9f)
      p.setShadowLayer(fx.st * 0.10f, 0f, 0f, fx.a(0xFF2E9BFF.toInt(), 0.9f))
    }
    // Branching lightning bolts attached to the letters.
    val boltPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      style = Paint.Style.STROKE
      strokeCap = Paint.Cap.ROUND
      strokeJoin = Paint.Join.ROUND
    }
    val bolts = 4 + fx.rnd.nextInt(4)
    repeat(bolts) {
      var x = fx.textDrawX + fx.rnd.nextFloat() * fx.textW
      var y = fx.textDrawY + if (fx.rnd.nextBoolean()) fx.rnd.nextFloat() * fx.textH * 0.25f else fx.textH * (0.75f + fx.rnd.nextFloat() * 0.25f)
      val path = Path()
      path.moveTo(x, y)
      val segs = 5 + fx.rnd.nextInt(4)
      val dirDown = y < fx.textDrawY + fx.textH * 0.5f
      repeat(segs) {
        x += (fx.rnd.nextFloat() - 0.5f) * fx.st * 0.55f
        y += (if (dirDown) 1f else -1f) * fx.st * (0.12f + fx.rnd.nextFloat() * 0.22f)
        path.lineTo(x, y)
      }
      boltPaint.strokeWidth = fx.st * 0.055f
      boltPaint.color = fx.a(0xFF7FD4FF.toInt(), 0.8f)
      boltPaint.setShadowLayer(fx.st * 0.12f, 0f, 0f, fx.a(0xFF2E9BFF.toInt(), 0.9f))
      fx.canvas.drawPath(path, boltPaint)
      boltPaint.clearShadowLayer()
      boltPaint.strokeWidth = fx.st * 0.018f
      boltPaint.color = fx.a(0xFFFFFFFF.toInt(), 0.95f)
      fx.canvas.drawPath(path, boltPaint)
      // Bright endpoint glow.
      fx.radialDot(x, y, fx.st * 0.10f, 0xFFE8F7FF.toInt(), 0xFF35A7FF.toInt(), 0.9f)
    }
  }

  // ----------------------------------------------------------------------------------------
  // Helpers
  // ----------------------------------------------------------------------------------------

  internal fun luminance(color: Int): Float {
    val r = (color shr 16) and 0xFF
    val g = (color shr 8) and 0xFF
    val b = color and 0xFF
    return (0.2126f * r + 0.7152f * g + 0.0722f * b) / 255f
  }

  internal fun shade(color: Int, factor: Float): Int {
    val a = color ushr 24
    val r = (((color shr 16) and 0xFF) * factor).toInt().coerceIn(0, 255)
    val g = (((color shr 8) and 0xFF) * factor).toInt().coerceIn(0, 255)
    val b = ((color and 0xFF) * factor).toInt().coerceIn(0, 255)
    return (a shl 24) or (r shl 16) or (g shl 8) or b
  }

  /** Small blur helper for soft accent art. */
  internal fun blurFilter(radiusPx: Float): BlurMaskFilter? =
    if (radiusPx > 0.4f) BlurMaskFilter(radiusPx, BlurMaskFilter.Blur.NORMAL) else null

  /** |v| distance helper for anchor spacing. */
  internal fun farEnough(existing: List<Float>, x: Float, min: Float): Boolean =
    existing.all { abs(it - x) >= min }
}
