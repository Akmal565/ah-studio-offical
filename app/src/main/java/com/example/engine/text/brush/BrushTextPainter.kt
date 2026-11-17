package com.example.engine.text.brush

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.Shader
import android.text.Layout
import com.example.domain.model.TextClip
import com.example.engine.text.EvaluatedTextState
import java.util.Random
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Procedural brush / paint text templates ("AH Studio" style logo reveals).
 *
 * Every style draws three kinds of art in the text canvas space:
 *  1. swash art   — brush strokes, splatter blobs or liquid blobs behind the text,
 *  2. the text    — revealed through (or composited over) the art,
 *  3. accents     — droplets, streaks and gloss highlights.
 *
 * All randomness comes from [BrushMath.seedFor] so the same clip renders the exact
 * same art in the animated thumbnail, the editor preview and the export renderer.
 * The reveal is driven by the clip's own entrance timeline (animDurationMs), so the
 * animation plays once when the clip appears and loops on the template thumbnails.
 *
 * Style keys live on [TextClip.effectStyle] and are also offered as "Look" chips in
 * the text panel, so any text — not just template clips — can wear a brush style.
 */
object BrushTextPainter {

  const val STYLE_SWEEP = "brush-sweep"           // 01 single brush sweep
  const val STYLE_DOUBLE = "brush-double"         // 02 two stacked strokes
  const val STYLE_BUILD = "brush-build"           // 03 three colored strokes build up
  const val STYLE_DIAGONAL = "brush-diagonal"     // 04 diagonal wipe swash
  const val STYLE_CENTER = "brush-center"         // 11 center-out band
  const val STYLE_DRYBRUSH = "drybrush"           // 05 dry-brush streaks
  const val STYLE_FADE = "brush-fade"             // 08 soft fade reveal with glow
  const val STYLE_SPLATTER = "splatter"           // 06 paint splatter burst
  const val STYLE_STROKE_SPLATTER = "stroke-splatter" // 07 sweep + splatter
  const val STYLE_GRUNGE = "grunge"               // 09 eroded grunge swash
  const val STYLE_LAYERED = "layered"             // 10 layered color strokes
  const val STYLE_LIQUID = "liquid"               // 12 glossy liquid blob

  private val ALL_STYLES: Set<String> = hashSetOf(
    STYLE_SWEEP, STYLE_DOUBLE, STYLE_BUILD, STYLE_DIAGONAL, STYLE_CENTER,
    STYLE_DRYBRUSH, STYLE_FADE, STYLE_SPLATTER, STYLE_STROKE_SPLATTER,
    STYLE_GRUNGE, STYLE_LAYERED, STYLE_LIQUID
  )

  fun isBrushStyle(style: String?): Boolean {
    if (style == null) return false
    return style.trim().lowercase() in ALL_STYLES
  }

  /** Extra bounding-box padding factor (x, y) for the interactive transform frame. */
  fun boundsPaddingFactor(style: String?): Pair<Float, Float> =
    if (isBrushStyle(style)) 1.32f to 1.62f else 1f to 1f

  fun drawBrushStyle(
    canvas: Canvas,
    clip: TextClip,
    state: EvaluatedTextState,
    layout: Layout,
    textDrawX: Float,
    textDrawY: Float,
    textW: Float,
    textH: Float,
    scaleFactor: Float
  ) {
    val key = clip.effectStyle.trim().lowercase()
    if (key !in ALL_STYLES) return
    val opacity = state.opacity.coerceIn(0f, 1f)
    if (opacity <= 0f || textW <= 1f || textH <= 1f) return

    val animDur = clip.animDurationMs.coerceAtLeast(200L)
    val progress = if (state.animatorTimeMs < 0L) {
      1f // not evaluated (static measure) — draw the settled artwork
    } else {
      (state.animatorTimeMs.toFloat() / animDur).coerceIn(0f, 1f)
    }

    val box = Box(textDrawX, textDrawY, textW, textH, scaleFactor)
    val pal = Palette.of(clip)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    val seed = BrushMath.seedFor(clip.id, clip.text)

    when (key) {
      STYLE_SWEEP -> BrushStyleRenderers.sweep(canvas, box, pal, paint, progress, opacity, seed, layout, clip)
      STYLE_DOUBLE -> BrushStyleRenderers.doubleStroke(canvas, box, pal, paint, progress, opacity, seed, layout, clip)
      STYLE_BUILD -> BrushStyleRenderers.multiStroke(canvas, box, pal, paint, progress, opacity, seed, layout, clip)
      STYLE_DIAGONAL -> BrushStyleRenderers.diagonal(canvas, box, pal, paint, progress, opacity, seed, layout, clip)
      STYLE_CENTER -> BrushStyleRenderers.centerOut(canvas, box, pal, paint, progress, opacity, seed, layout, clip)
      STYLE_DRYBRUSH -> BrushStyleRenderers.dryBrush(canvas, box, pal, paint, progress, opacity, seed, layout, clip)
      STYLE_FADE -> BrushStyleRenderers.fadeReveal(canvas, box, pal, paint, progress, opacity, seed, layout, clip)
      STYLE_SPLATTER -> BrushStyleRenderers.splatter(canvas, box, pal, paint, progress, opacity, seed, layout, clip)
      STYLE_STROKE_SPLATTER -> BrushStyleRenderers.strokeSplatter(canvas, box, pal, paint, progress, opacity, seed, layout, clip)
      STYLE_GRUNGE -> BrushStyleRenderers.grunge(canvas, box, pal, paint, progress, opacity, seed, layout, clip)
      STYLE_LAYERED -> BrushStyleRenderers.layered(canvas, box, pal, paint, progress, opacity, seed, layout, clip)
      STYLE_LIQUID -> BrushStyleRenderers.liquid(canvas, box, pal, paint, progress, opacity, seed, layout, clip, state.animatorTimeMs)
    }
  }

  // ------------------------------------------------------------------------------------------
  // Geometry
  // ------------------------------------------------------------------------------------------

  /** Text box in the current canvas space (origin already translated/rotated by the caller). */
  internal class Box(
    val left: Float,
    val top: Float,
    val w: Float,
    val h: Float,
    val sf: Float
  ) {
    val right = left + w
    val bottom = top + h
    val cx = left + w / 2f
    val cy = top + h / 2f
    /** How far the swash reaches beyond the text on each side. */
    val pad = min(w, h) * 0.45f + 12f * sf
    val swashLen = w + pad * 1.7f
    val swashThick = h * 1.5f + 10f * sf
  }

  /** Color channels resolved from the clip: text, swash A, swash B, accent. */
  internal class Palette(val text: Int, val a: Int, val b: Int, val accent: Int) {
    companion object {
      fun of(clip: TextClip): Palette = Palette(
        text = clip.textColor.toInt(),
        a = clip.gradientColorStart.toInt(),
        b = clip.gradientColorEnd.toInt(),
        accent = clip.glowColor.toInt()
      )
    }
  }

  /** Seeded roughness profile of one brush stroke. */
  internal class StrokeSpec(
    val angleDeg: Float,
    val amps: FloatArray,
    val freqs: FloatArray,
    val phases: FloatArray,
    val tailTaper: Float
  )

  internal fun randomStroke(rng: Random, angleDeg: Float, rough: Float): StrokeSpec = StrokeSpec(
    angleDeg = angleDeg + (rng.nextFloat() - 0.5f) * 3f,
    amps = floatArrayOf(
      (0.09f + rng.nextFloat() * 0.10f) * rough,
      (0.05f + rng.nextFloat() * 0.07f) * rough,
      (0.02f + rng.nextFloat() * 0.04f) * rough
    ),
    freqs = floatArrayOf(
      1.6f + rng.nextFloat() * 1.8f,
      3.2f + rng.nextFloat() * 2.6f,
      6.5f + rng.nextFloat() * 3.5f
    ),
    phases = floatArrayOf(rng.nextFloat(), rng.nextFloat(), rng.nextFloat()),
    tailTaper = 0.45f + rng.nextFloat() * 0.3f
  )

  /**
   * Builds one brush swash as a closed polygon: tapered dry tail, noisy edges and a
   * rounded brush head at the current [grow] position. The path is centered on
   * (cx, cy) and rotated by the spec angle. Grow 0..1 = fraction painted so far.
   */
  internal fun strokePath(
    spec: StrokeSpec,
    cx: Float,
    cy: Float,
    axisLen: Float,
    thickness: Float,
    grow: Float
  ): Path {
    val path = Path()
    val g = grow.coerceIn(0f, 1f)
    if (g <= 0.02f || axisLen <= 0f || thickness <= 0f) return path
    val steps = 48
    val half = thickness / 2f
    val headR = (thickness / 2.4f) / axisLen
    val top = FloatArray((steps + 1) * 2)
    val bot = FloatArray((steps + 1) * 2)
    for (i in 0..steps) {
      val t = g * i / steps
      val w = halfWidth(spec, t, g, headR, half)
      val lx = (t - 0.5f) * axisLen
      val n = BrushMath.edgeNoise(t, spec.amps, spec.freqs, spec.phases) * thickness
      top[i * 2] = lx
      top[i * 2 + 1] = -w + n * 0.6f
      bot[i * 2] = lx
      bot[i * 2 + 1] = w + n * 0.6f
    }
    path.moveTo(top[0], top[1])
    for (i in 1..steps) path.lineTo(top[i * 2], top[i * 2 + 1])
    for (i in steps downTo 0) path.lineTo(bot[i * 2], bot[i * 2 + 1])
    path.close()
    val m = Matrix()
    m.postRotate(spec.angleDeg)
    m.postTranslate(cx, cy)
    path.transform(m)
    return path
  }

  private fun halfWidth(spec: StrokeSpec, t: Float, headT: Float, headR: Float, half: Float): Float {
    var w = 1f
    w *= BrushMath.smoothstep(0f, 0.09f, t)                            // soft entry
    w *= 1f - spec.tailTaper * BrushMath.smoothstep(0.72f, 1f, t)      // dry tail
    w *= 1f + BrushMath.edgeNoise(t, spec.amps, spec.freqs, spec.phases) * 0.55f
    val fromHead = headT - t
    if (fromHead < headR) {
      val cap = (fromHead / headR).coerceIn(0f, 1f)
      w *= sqrt(cap * (2f - cap))                                      // rounded brush head
    }
    return half * w.coerceIn(0f, 1.6f)
  }

  /** Irregular paint blob. */
  internal fun blobPath(rng: Random, cx: Float, cy: Float, r: Float, irregular: Float): Path {
    val a1 = (0.10f + rng.nextFloat() * 0.14f) * irregular
    val a2 = (0.05f + rng.nextFloat() * 0.10f) * irregular
    val f1 = 2 + rng.nextInt(2)
    val f2 = 4 + rng.nextInt(3)
    val p1 = rng.nextFloat()
    val p2 = rng.nextFloat()
    val squash = 0.7f + rng.nextFloat() * 0.45f
    val rot = rng.nextFloat() * 360f
    val rad = rot * BrushMath.PI_F / 180f
    val rc = cos(rad)
    val rs = sin(rad)
    val steps = 26
    val path = Path()
    var firstX = 0f
    var firstY = 0f
    for (i in 0..steps) {
      val th = i.toFloat() / steps * 2f * BrushMath.PI_F
      val rr = r * (1f + a1 * sin(f1 * th + p1 * 2f * BrushMath.PI_F) + a2 * sin(f2 * th + p2 * 2f * BrushMath.PI_F))
      val ex = rr * cos(th) * squash
      val ey = rr * sin(th)
      val x = cx + ex * rc - ey * rs
      val y = cy + ex * rs + ey * rc
      if (i == 0) {
        firstX = x; firstY = y
        path.moveTo(x, y)
      } else {
        path.lineTo(x, y)
      }
    }
    path.lineTo(firstX, firstY)
    path.close()
    return path
  }

  /** Paint droplet: circle + tear tail pointing along [angleDeg]. */
  internal fun dropletPath(rng: Random, cx: Float, cy: Float, r: Float, angleDeg: Float): Path {
    val path = Path()
    path.addCircle(cx, cy, r, Path.Direction.CW)
    val tailLen = r * (1.6f + rng.nextFloat() * 1.6f)
    val tailW = r * 0.55f
    val rad = angleDeg * BrushMath.PI_F / 180f
    val dx = cos(rad)
    val dy = sin(rad)
    val tx = cx + dx * tailLen
    val ty = cy + dy * tailLen
    val px = -dy
    val py = dx
    path.moveTo(cx + px * tailW, cy + py * tailW)
    path.quadTo(
      cx + dx * tailLen * 0.5f + px * tailW * 0.4f,
      cy + dy * tailLen * 0.5f + py * tailW * 0.4f,
      tx, ty
    )
    path.quadTo(
      cx + dx * tailLen * 0.5f - px * tailW * 0.4f,
      cy + dy * tailLen * 0.5f - py * tailW * 0.4f,
      cx - px * tailW, cy - py * tailW
    )
    path.close()
    return path
  }

  /** Glossy liquid blob with a time-driven wobble (alive in preview, frozen when paused). */
  internal fun liquidBlobPath(
    rng: Random,
    cx: Float,
    cy: Float,
    rx: Float,
    ry: Float,
    timeMs: Long,
    wobbleAmp: Float
  ): Path {
    val p1 = rng.nextFloat()
    val p2 = rng.nextFloat()
    val p3 = rng.nextFloat()
    val steps = 40
    val path = Path()
    var firstX = 0f
    var firstY = 0f
    for (i in 0..steps) {
      val th = i.toFloat() / steps * 2f * BrushMath.PI_F
      val w = 1f +
        0.13f * sin(3f * th + p1 * 2f * BrushMath.PI_F) +
        0.07f * sin(5f * th + p2 * 2f * BrushMath.PI_F) +
        wobbleAmp * sin(2f * th + timeMs * 0.0045f + p3 * 2f * BrushMath.PI_F)
      val x = cx + rx * w * cos(th)
      val y = cy + ry * w * sin(th)
      if (i == 0) {
        firstX = x; firstY = y
        path.moveTo(x, y)
      } else {
        path.lineTo(x, y)
      }
    }
    path.lineTo(firstX, firstY)
    path.close()
    return path
  }

  // ------------------------------------------------------------------------------------------
  // Paint helpers
  // ------------------------------------------------------------------------------------------

  internal fun fillPath(canvas: Canvas, path: Path, paint: Paint, color: Int, alpha: Float) {
    if (path.isEmpty) return
    paint.style = Paint.Style.FILL
    paint.shader = null
    paint.color = color
    paint.alpha = (alpha.coerceIn(0f, 1f) * 255f).toInt().coerceIn(0, 255)
    canvas.drawPath(path, paint)
  }

  internal fun withAlpha(color: Int, alpha: Float): Int {
    val a = (alpha.coerceIn(0f, 1f) * 255f).toInt()
    return Color.argb(a, Color.red(color), Color.green(color), Color.blue(color))
  }

  internal fun shade(color: Int, factor: Float, alpha: Float): Int {
    val a = (alpha.coerceIn(0f, 1f) * 255f).toInt()
    val r = (Color.red(color) * factor).toInt().coerceIn(0, 255)
    val g = (Color.green(color) * factor).toInt().coerceIn(0, 255)
    val b = (Color.blue(color) * factor).toInt().coerceIn(0, 255)
    return Color.argb(a, r, g, b)
  }

  /**
   * Draws the text layout through an optional clip path, on top of the swash art.
   * Follows the save/restore pattern used by TextLayerRenderer: StaticLayout keeps a
   * reference to its paint, so style mutations must be applied to `layout.paint`.
   */
  internal fun drawClipText(
    canvas: Canvas,
    layout: Layout,
    clip: TextClip,
    x: Float,
    y: Float,
    opacity: Float,
    clipPath: Path?,
    shader: Shader? = null,
    glowColor: Int = 0,
    glowRadiusPx: Float = 0f,
    shadowColor: Int = 0,
    shadowRadiusPx: Float = 0f,
    strokeScale: Float = 1f
  ) {
    val paint = layout.paint
    val savedShader = paint.shader
    val savedAlpha = paint.alpha
    val savedStyle = paint.style
    val savedStroke = paint.strokeWidth
    val savedColor = paint.color

    // 1. Optional stroke pass (uses the clip's own outline settings, scaled to the
    //    render target the same way TextLayerRenderer's standard stroke pass is).
    val strokePx = clip.strokeWidth * strokeScale
    if (strokePx > 0f) {
      paint.style = Paint.Style.STROKE
      paint.strokeWidth = strokePx
      paint.shader = null
      paint.color = clip.strokeColor.toInt()
      paint.alpha = (opacity.coerceIn(0f, 1f) * 255f).toInt().coerceIn(0, 255)
      canvas.save()
      if (clipPath != null) canvas.clipPath(clipPath)
      canvas.translate(x, y)
      layout.draw(canvas)
      canvas.restore()
    }

    // 2. Fill pass.
    paint.style = Paint.Style.FILL
    paint.shader = shader
    paint.color = savedColor
    paint.alpha = (opacity.coerceIn(0f, 1f) * 255f).toInt().coerceIn(0, 255)
    if (glowRadiusPx > 0f && glowColor != 0) {
      paint.setShadowLayer(glowRadiusPx, 0f, 0f, glowColor)
    } else if (shadowRadiusPx > 0f && shadowColor != 0) {
      paint.setShadowLayer(shadowRadiusPx, 0f, shadowRadiusPx * 0.4f, shadowColor)
    } else {
      paint.clearShadowLayer()
    }
    canvas.save()
    if (clipPath != null) canvas.clipPath(clipPath)
    canvas.translate(x, y)
    layout.draw(canvas)
    canvas.restore()

    paint.clearShadowLayer()
    paint.shader = savedShader
    paint.alpha = savedAlpha
    paint.style = savedStyle
    paint.strokeWidth = savedStroke
    paint.color = savedColor
  }

  /** Scales a path around its own center (for blob pop-in). */
  internal fun scaledAround(path: Path, scale: Float): Path {
    if (scale == 1f || path.isEmpty) return path
    val b = RectF()
    path.computeBounds(b, true)
    val m = Matrix()
    m.postScale(scale, scale, b.centerX(), b.centerY())
    val out = Path(path)
    out.transform(m)
    return out
  }

  internal fun pathBounds(vararg paths: Path): RectF {
    val union = RectF()
    for (p in paths) {
      if (p.isEmpty) continue
      val b = RectF()
      p.computeBounds(b, true)
      union.union(b)
    }
    if (union.isEmpty) union.set(0f, 0f, 1f, 1f)
    return union
  }

  internal fun unionOf(a: Path, b: Path): Path {
    val out = Path()
    if (a.isEmpty && b.isEmpty) return out
    if (a.isEmpty) { out.set(b); return out }
    if (b.isEmpty) { out.set(a); return out }
    out.op(a, b, Path.Op.UNION)
    return out
  }

  internal fun unionAll(paths: List<Path>): Path {
    val out = Path()
    for (p in paths) {
      if (p.isEmpty) continue
      if (out.isEmpty) out.set(p) else out.op(p, Path.Op.UNION)
    }
    return out
  }

  /** Erodes [base] by drawing [holes] with DST_OUT inside an isolated layer. */
  internal fun drawWithHoles(canvas: Canvas, base: Path, holes: List<Path>, paint: Paint, color: Int, alpha: Float) {
    if (base.isEmpty) return
    val bounds = pathBounds(base, *holes.toTypedArray())
    val pad = 8f
    bounds.inset(-pad, -pad)
    val eraser = Paint(Paint.ANTI_ALIAS_FLAG)
    eraser.xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT)
    val saveCount = canvas.saveLayer(bounds, null)
    fillPath(canvas, base, paint, color, alpha)
    for (h in holes) {
      if (h.isEmpty) continue
      eraser.alpha = 255
      canvas.drawPath(h, eraser)
    }
    canvas.restoreToCount(saveCount)
  }

  internal fun gradientShader(top: Int, middle: Int, bottom: Int, topY: Float, bottomY: Float): Shader =
    LinearGradient(
      0f, topY, 0f, bottomY,
      intArrayOf(top, middle, bottom),
      floatArrayOf(0f, 0.45f, 1f),
      Shader.TileMode.CLAMP
    )
}
