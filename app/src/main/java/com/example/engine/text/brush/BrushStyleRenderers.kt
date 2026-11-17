package com.example.engine.text.brush

import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.text.Layout
import com.example.domain.model.TextClip
import java.util.Random
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * The twelve brush / paint template looks matching the reference sheet:
 * 01 Single Sweep, 02 Double Stroke, 03 Multi Stroke Build, 04 Diagonal Reveal,
 * 05 Rough Dry Brush, 06 Paint Splatter, 07 Stroke + Splatter, 08 Fade Reveal,
 * 09 Grunge Edge, 10 Layered Colors, 11 Center Out, 12 Liquid Flow.
 *
 * Determinism rule: every renderer first consumes the seeded RNG in a FIXED order
 * to build all specs and unit paths, and only then draws conditionally — so any
 * two frames of the same clip consume identical randomness and the art never jumps.
 */
internal object BrushStyleRenderers {

  // ------------------------------------------------------------------------------------------
  // Shared droplet machinery (unit droplets placed per frame, RNG consumed once)
  // ------------------------------------------------------------------------------------------

  private class DropSpec(
    val unit: Path,
    val angleDeg: Float,
    val dist: Float,
    val r: Float,
    val birth: Float
  )

  private fun makeDrops(rng: Random, spread: Float, count: Int, baseR: Float): List<DropSpec> {
    val out = ArrayList<DropSpec>(count)
    for (i in 0 until count) {
      val angle = rng.nextFloat() * 360f
      val dist = (0.45f + rng.nextFloat() * 0.55f) * spread
      val r = baseR * (0.10f + rng.nextFloat() * rng.nextFloat() * 0.5f)
      out.add(DropSpec(unit = BrushTextPainter.dropletPath(rng, 0f, 0f, 1f, angle), angleDeg = angle, dist = dist, r = r, birth = rng.nextFloat() * 0.45f))
    }
    return out
  }

  private fun placed(unit: Path, x: Float, y: Float, scale: Float): Path {
    val m = Matrix()
    m.postScale(scale, scale)
    m.postTranslate(x, y)
    val out = Path(unit)
    out.transform(m)
    return out
  }

  private fun drawDrops(
    canvas: Canvas,
    paint: Paint,
    drops: List<DropSpec>,
    ox: Float,
    oy: Float,
    color: Int,
    opacity: Float,
    distScale: Float,
    alphaFor: (DropSpec, Float) -> Float,
    p: Float
  ) {
    for (d in drops) {
      val a = alphaFor(d, p) * opacity
      if (a <= 0.01f) continue
      val rad = d.angleDeg * BrushMath.PI_F / 180f
      val x = ox + cos(rad) * d.dist * distScale
      val y = oy + sin(rad) * d.dist * distScale
      BrushTextPainter.fillPath(canvas, placed(d.unit, x, y, d.r), paint, color, a)
    }
  }

  private val defaultDropAlpha: (DropSpec, Float) -> Float = { d, p ->
    BrushMath.window(p, d.birth + 0.05f, d.birth + 0.5f)
  }

  // ------------------------------------------------------------------------------------------
  // 01 SINGLE SWEEP — one wet brush stroke sweeps and reveals the text inside it
  // ------------------------------------------------------------------------------------------

  fun sweep(
    canvas: Canvas, box: BrushTextPainter.Box, pal: BrushTextPainter.Palette,
    paint: Paint, p: Float, opacity: Float, seed: Int, layout: Layout, clip: TextClip
  ) {
    val rng = Random(seed.toLong())
    val spec = BrushTextPainter.randomStroke(rng, -9f, 1f)
    val streakSpec = BrushTextPainter.randomStroke(rng, -9f, 1.6f)
    val drops = makeDrops(rng, box.swashLen * 0.18f, 3, box.swashThick * 0.22f)
    val dropBaseX = box.cx + cos(-9f * BrushMath.PI_F / 180f) * box.swashLen * 0.5f
    val dropBaseY = box.cy + sin(-9f * BrushMath.PI_F / 180f) * box.swashLen * 0.5f

    val grow = BrushMath.window(p, 0f, 0.78f)
    val main = BrushTextPainter.strokePath(spec, box.cx, box.cy, box.swashLen, box.swashThick, grow)
    BrushTextPainter.fillPath(canvas, main, paint, pal.a, opacity)

    // Wet darker streak along the lower half, kept inside the swash.
    val streak = BrushTextPainter.strokePath(
      streakSpec, box.cx + box.w * 0.02f, box.cy + box.h * 0.18f,
      box.swashLen * 0.9f, box.swashThick * 0.42f, grow
    )
    if (!streak.isEmpty && !main.isEmpty) {
      canvas.save()
      canvas.clipPath(main)
      BrushTextPainter.fillPath(canvas, streak, paint, BrushTextPainter.shade(pal.a, 0.68f, 1f), opacity * 0.4f)
      canvas.restore()
    }

    drawDrops(canvas, paint, drops, dropBaseX, dropBaseY, pal.accent, opacity, 1f, defaultDropAlpha, p)
    BrushTextPainter.drawClipText(canvas, layout, clip, box.left, box.top, opacity, main, strokeScale = box.sf)
  }

  // ------------------------------------------------------------------------------------------
  // 02 DOUBLE STROKE — purple back stroke, white front stroke, text over the union
  // ------------------------------------------------------------------------------------------

  fun doubleStroke(
    canvas: Canvas, box: BrushTextPainter.Box, pal: BrushTextPainter.Palette,
    paint: Paint, p: Float, opacity: Float, seed: Int, layout: Layout, clip: TextClip
  ) {
    val rng = Random(seed.toLong())
    val backSpec = BrushTextPainter.randomStroke(rng, -11f, 1f)
    val frontSpec = BrushTextPainter.randomStroke(rng, -7f, 1f)

    val backGrow = BrushMath.window(p, 0f, 0.58f)
    val frontGrow = BrushMath.window(p, 0.36f, 1f)
    val back = BrushTextPainter.strokePath(
      backSpec, box.cx - box.w * 0.05f, box.cy - box.h * 0.18f,
      box.swashLen * 0.94f, box.swashThick * 0.8f, backGrow
    )
    val front = BrushTextPainter.strokePath(
      frontSpec, box.cx + box.w * 0.06f, box.cy + box.h * 0.16f,
      box.swashLen * 0.88f, box.swashThick * 0.72f, frontGrow
    )
    BrushTextPainter.fillPath(canvas, back, paint, pal.a, opacity)
    BrushTextPainter.fillPath(canvas, front, paint, pal.b, opacity)

    val reveal = BrushTextPainter.unionOf(back, front)
    BrushTextPainter.drawClipText(canvas, layout, clip, box.left, box.top, opacity, reveal, strokeScale = box.sf)
  }

  // ------------------------------------------------------------------------------------------
  // 03 MULTI STROKE BUILD — cyan / yellow / red strokes sweep in, text builds with them
  // ------------------------------------------------------------------------------------------

  fun multiStroke(
    canvas: Canvas, box: BrushTextPainter.Box, pal: BrushTextPainter.Palette,
    paint: Paint, p: Float, opacity: Float, seed: Int, layout: Layout, clip: TextClip
  ) {
    val rng = Random(seed.toLong())
    val specs = arrayOf(
      BrushTextPainter.randomStroke(rng, -8f, 1f),
      BrushTextPainter.randomStroke(rng, -12f, 1f),
      BrushTextPainter.randomStroke(rng, -6f, 1f)
    )
    val colors = intArrayOf(pal.a, pal.b, pal.accent)
    val ys = floatArrayOf(-0.46f, 0.02f, 0.5f)
    val xs = floatArrayOf(-0.03f, 0.02f, 0.05f)
    val lens = floatArrayOf(0.9f, 1f, 0.85f)
    val ths = floatArrayOf(0.62f, 0.68f, 0.6f)
    val starts = floatArrayOf(0f, 0.22f, 0.45f)
    val ends = floatArrayOf(0.4f, 0.62f, 0.88f)

    val paths = ArrayList<Path>(3)
    for (i in 0 until 3) {
      val grow = BrushMath.window(p, starts[i], ends[i])
      val path = BrushTextPainter.strokePath(
        specs[i], box.cx + xs[i] * box.w, box.cy + ys[i] * box.h,
        box.swashLen * lens[i], box.swashThick * ths[i], grow
      )
      paths.add(path)
      BrushTextPainter.fillPath(canvas, path, paint, colors[i], opacity)
    }
    val reveal = BrushTextPainter.unionAll(paths)
    BrushTextPainter.drawClipText(canvas, layout, clip, box.left, box.top, opacity, reveal, strokeScale = box.sf)
  }

  // ------------------------------------------------------------------------------------------
  // 04 DIAGONAL REVEAL — one long diagonal swash wipes across the text
  // ------------------------------------------------------------------------------------------

  fun diagonal(
    canvas: Canvas, box: BrushTextPainter.Box, pal: BrushTextPainter.Palette,
    paint: Paint, p: Float, opacity: Float, seed: Int, layout: Layout, clip: TextClip
  ) {
    val rng = Random(seed.toLong())
    val spec = BrushTextPainter.randomStroke(rng, -26f, 1.2f)
    val streakSpec = BrushTextPainter.randomStroke(rng, -26f, 1.8f)
    val drops = makeDrops(rng, box.swashThick * 0.9f, 4, box.swashThick * 0.2f)

    val grow = BrushMath.window(p, 0f, 0.75f)
    val len = (box.w + box.h) * 1.02f
    val thick = box.h * 1.15f + 8f * box.sf
    val main = BrushTextPainter.strokePath(spec, box.cx, box.cy, len, thick, grow)
    BrushTextPainter.fillPath(canvas, main, paint, pal.a, opacity)

    val streak = BrushTextPainter.strokePath(
      streakSpec, box.cx - len * 0.08f, box.cy - thick * 0.16f,
      len * 0.92f, thick * 0.3f, grow
    )
    if (!streak.isEmpty && !main.isEmpty) {
      canvas.save()
      canvas.clipPath(main)
      BrushTextPainter.fillPath(canvas, streak, paint, BrushTextPainter.shade(pal.a, 0.7f, 1f), opacity * 0.38f)
      canvas.restore()
    }

    val headRad = -26f * BrushMath.PI_F / 180f
    drawDrops(
      canvas, paint, drops,
      box.cx + cos(headRad) * len * 0.5f, box.cy + sin(headRad) * len * 0.5f,
      pal.accent, opacity, 1f, defaultDropAlpha, p
    )
    BrushTextPainter.drawClipText(canvas, layout, clip, box.left, box.top, opacity, main, strokeScale = box.sf)
  }

  // ------------------------------------------------------------------------------------------
  // 11 CENTER OUT — the swash grows from the middle towards both ends
  // ------------------------------------------------------------------------------------------

  fun centerOut(
    canvas: Canvas, box: BrushTextPainter.Box, pal: BrushTextPainter.Palette,
    paint: Paint, p: Float, opacity: Float, seed: Int, layout: Layout, clip: TextClip
  ) {
    val rng = Random(seed.toLong())
    val rightSpec = BrushTextPainter.randomStroke(rng, -9f, 1.1f)
    val leftSpec = BrushTextPainter.randomStroke(rng, 189f, 1.1f)

    val grow = BrushMath.window(p, 0f, 0.85f)
    val halfLen = box.w * 0.62f + box.pad
    val thick = box.swashThick * 0.95f
    val right = BrushTextPainter.strokePath(rightSpec, box.cx + halfLen / 2f, box.cy, halfLen, thick, grow)
    val left = BrushTextPainter.strokePath(leftSpec, box.cx - halfLen / 2f, box.cy, halfLen, thick, grow)
    BrushTextPainter.fillPath(canvas, left, paint, pal.a, opacity)
    BrushTextPainter.fillPath(canvas, right, paint, pal.a, opacity)

    val reveal = BrushTextPainter.unionOf(left, right)
    BrushTextPainter.drawClipText(canvas, layout, clip, box.left, box.top, opacity, reveal, strokeScale = box.sf)
  }

  // ------------------------------------------------------------------------------------------
  // 05 ROUGH DRY BRUSH — streaked white swash with punched-out gaps
  // ------------------------------------------------------------------------------------------

  fun dryBrush(
    canvas: Canvas, box: BrushTextPainter.Box, pal: BrushTextPainter.Palette,
    paint: Paint, p: Float, opacity: Float, seed: Int, layout: Layout, clip: TextClip
  ) {
    val rng = Random(seed.toLong())
    val mainSpec = BrushTextPainter.randomStroke(rng, -8f, 1.7f)
    // Gap strokes that erase slivers of the swash (dry-brush skips). biased to the
    // swash edges so a readable band stays behind the text.
    val gapSpecs = Array(6) { BrushTextPainter.randomStroke(rng, -8f, 2.6f) }
    val gapYs = floatArrayOf(-0.32f, -0.20f, -0.09f, 0.10f, 0.22f, 0.34f)
    val gapLens = FloatArray(6) { box.swashLen * (0.55f + rng.nextFloat() * 0.35f) }
    // Semi-transparent leftover strips between the gaps.
    val stripSpecs = Array(4) { BrushTextPainter.randomStroke(rng, -8f, 2.2f) }
    val stripYs = FloatArray(4) { (it - 1.5f) * box.swashThick * 0.3f + 2f }
    val specks = makeDrops(rng, box.swashLen * 0.52f, 8, box.swashThick * 0.12f)

    val grow = BrushMath.window(p, 0f, 0.8f)
    val main = BrushTextPainter.strokePath(mainSpec, box.cx, box.cy, box.swashLen, box.swashThick * 0.92f, grow)
    val fullBounds = RectF()
    main.computeBounds(fullBounds, true)
    fullBounds.inset(-6f * box.sf, -6f * box.sf)

    val eraser = Paint(Paint.ANTI_ALIAS_FLAG)
    eraser.xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_OUT)
    val saveCount = canvas.saveLayer(fullBounds, null)
    BrushTextPainter.fillPath(canvas, main, paint, pal.a, opacity)
    for (i in 0 until 6) {
      val gap = BrushTextPainter.strokePath(gapSpecs[i], box.cx, box.cy + gapYs[i] * box.swashThick, gapLens[i], box.swashThick * (0.05f + i % 3 * 0.025f), (grow * (0.7f + i * 0.06f)).coerceAtMost(1f))
      if (!gap.isEmpty) canvas.drawPath(gap, eraser)
    }
    canvas.restoreToCount(saveCount)

    if (!main.isEmpty) {
      canvas.save()
      canvas.clipPath(main)
      for (i in 0 until 4) {
        val strip = BrushTextPainter.strokePath(stripSpecs[i], box.cx, box.cy + stripYs[i], box.swashLen * 0.94f, box.swashThick * 0.16f, (grow * (0.85f + i * 0.05f)).coerceAtMost(1f))
        BrushTextPainter.fillPath(canvas, strip, paint, BrushTextPainter.shade(pal.a, 0.88f, 1f), opacity * 0.3f)
      }
      canvas.restore()
    }

    drawDrops(canvas, paint, specks, box.cx, box.cy, pal.a, opacity, 1f, defaultDropAlpha, p)
    BrushTextPainter.drawClipText(canvas, layout, clip, box.left, box.top, opacity, main, strokeScale = box.sf)
  }

  // ------------------------------------------------------------------------------------------
  // 08 FADE REVEAL — golden swash and text fade up with a soft glow
  // ------------------------------------------------------------------------------------------

  fun fadeReveal(
    canvas: Canvas, box: BrushTextPainter.Box, pal: BrushTextPainter.Palette,
    paint: Paint, p: Float, opacity: Float, seed: Int, layout: Layout, clip: TextClip
  ) {
    val rng = Random(seed.toLong())
    val spec = BrushTextPainter.randomStroke(rng, -10f, 1.1f)
    val drops = makeDrops(rng, max(box.w, box.h) * 0.5f, 6, box.swashThick * 0.16f)

    val swashAlpha = BrushMath.window(p, 0f, 0.5f)
    val textAlpha = BrushMath.window(p, 0.12f, 0.7f)
    val sc = 0.94f + 0.06f * BrushMath.easeOutCubic(p)

    canvas.save()
    canvas.translate(box.cx, box.cy)
    canvas.scale(sc, sc)
    canvas.translate(-box.cx, -box.cy)

    val main = BrushTextPainter.strokePath(spec, box.cx, box.cy, box.swashLen, box.swashThick, 1f)
    paint.style = Paint.Style.FILL
    paint.shader = null
    paint.color = pal.a
    paint.alpha = (opacity * swashAlpha * 255f).toInt().coerceIn(0, 255)
    paint.setShadowLayer(16f * box.sf, 0f, 5f * box.sf, BrushTextPainter.withAlpha(pal.b, 0.55f))
    if (!main.isEmpty) canvas.drawPath(main, paint)
    paint.clearShadowLayer()

    drawDrops(canvas, paint, drops, box.cx, box.cy, pal.accent, opacity * swashAlpha, 1f, defaultDropAlpha, p)

    BrushTextPainter.drawClipText(
      canvas, layout, clip, box.left, box.top, opacity * textAlpha,
      clipPath = null,
      glowColor = BrushTextPainter.withAlpha(pal.a, 0.6f),
      glowRadiusPx = 12f * box.sf,
      strokeScale = box.sf
    )
    canvas.restore()
  }

  // ------------------------------------------------------------------------------------------
  // 06 PAINT SPLATTER — blobs pop in staggered, droplets fly out, text lands with a splat
  // ------------------------------------------------------------------------------------------

  fun splatter(
    canvas: Canvas, box: BrushTextPainter.Box, pal: BrushTextPainter.Palette,
    paint: Paint, p: Float, opacity: Float, seed: Int, layout: Layout, clip: TextClip
  ) {
    val rng = Random(seed.toLong())
    val bigR = min(box.w, box.h) * 0.6f + box.h * 0.28f
    // Main blob cluster: unit blobs (r = 1) scaled per frame.
    data class Blob(val unit: Path, val dx: Float, val dy: Float, val r: Float, val birth: Float, val color: Int)
    val blobs = ArrayList<Blob>(6)
    blobs.add(Blob(BrushTextPainter.blobPath(rng, 0f, 0f, 1f, 1.1f), 0f, 0f, bigR, 0f, pal.a))
    for (i in 0 until 4) {
      val ang = rng.nextFloat() * 360f
      val dist = bigR * (0.55f + rng.nextFloat() * 0.5f)
      blobs.add(
        Blob(
          BrushTextPainter.blobPath(rng, 0f, 0f, 1f, 1.2f),
          cos(ang * BrushMath.PI_F / 180f) * dist,
          sin(ang * BrushMath.PI_F / 180f) * dist,
          bigR * (0.28f + rng.nextFloat() * 0.4f),
          0.06f + rng.nextFloat() * 0.3f,
          if (i == 1) pal.accent else pal.a
        )
      )
    }
    val drops = makeDrops(rng, max(box.w, box.h) * 0.55f, 10, bigR * 0.3f)

    for (b in blobs) {
      val scale = BrushMath.overshoot(BrushMath.window(p, b.birth, b.birth + 0.5f))
      if (scale <= 0.02f) continue
      BrushTextPainter.fillPath(canvas, placed(b.unit, box.cx + b.dx, box.cy + b.dy, b.r * scale), paint, b.color, opacity)
    }
    drawDrops(canvas, paint, drops, box.cx, box.cy, pal.accent, opacity, 1f, { d, pp ->
      BrushMath.window(pp, d.birth + 0.2f, d.birth + 0.6f)
    }, p)

    val pop = BrushMath.overshoot(BrushMath.window(p, 0.3f, 0.85f))
    val textAlpha = BrushMath.window(p, 0.3f, 0.6f) * opacity
    if (pop > 0.02f && textAlpha > 0.01f) {
      canvas.save()
      canvas.translate(box.cx, box.cy)
      canvas.scale(pop, pop)
      canvas.translate(-box.cx, -box.cy)
      BrushTextPainter.drawClipText(
        canvas, layout, clip, box.left, box.top, textAlpha, clipPath = null,
        shadowColor = BrushTextPainter.withAlpha(pal.b, 0.5f), shadowRadiusPx = 6f * box.sf,
        strokeScale = box.sf
      )
      canvas.restore()
    }
  }

  // ------------------------------------------------------------------------------------------
  // 07 STROKE + SPLATTER — sweep reveal plus a ring of flying droplets
  // ------------------------------------------------------------------------------------------

  fun strokeSplatter(
    canvas: Canvas, box: BrushTextPainter.Box, pal: BrushTextPainter.Palette,
    paint: Paint, p: Float, opacity: Float, seed: Int, layout: Layout, clip: TextClip
  ) {
    val rng = Random(seed.toLong())
    val spec = BrushTextPainter.randomStroke(rng, -9f, 1.1f)
    val drops = makeDrops(rng, max(box.w, box.h) * 0.55f, 9, box.swashThick * 0.2f)
    val tailDots = makeDrops(rng, box.swashLen * 0.2f, 4, box.swashThick * 0.14f)

    val grow = BrushMath.window(p, 0f, 0.72f)
    val main = BrushTextPainter.strokePath(spec, box.cx, box.cy, box.swashLen, box.swashThick, grow)
    BrushTextPainter.fillPath(canvas, main, paint, pal.a, opacity)

    // Droplets burst outward once the stroke is mostly in.
    drawDrops(canvas, paint, drops, box.cx, box.cy, pal.accent, opacity, 1f, { d, pp ->
      BrushMath.window(pp, max(d.birth + 0.35f, 0.5f), max(d.birth + 0.8f, 0.85f))
    }, p)
    drawDrops(canvas, paint, tailDots, box.cx, box.cy, pal.a, opacity, 1f, defaultDropAlpha, p)

    BrushTextPainter.drawClipText(canvas, layout, clip, box.left, box.top, opacity, main, strokeScale = box.sf)
  }

  // ------------------------------------------------------------------------------------------
  // 09 GRUNGE EDGE — rough red swash with eroded holes and stray specks
  // ------------------------------------------------------------------------------------------

  fun grunge(
    canvas: Canvas, box: BrushTextPainter.Box, pal: BrushTextPainter.Palette,
    paint: Paint, p: Float, opacity: Float, seed: Int, layout: Layout, clip: TextClip
  ) {
    val rng = Random(seed.toLong())
    val mainSpec = BrushTextPainter.randomStroke(rng, -8f, 1.9f)
    // Holes are placed against the FULL swash bounds so they never drift as grow changes.
    val full = BrushTextPainter.strokePath(mainSpec, box.cx, box.cy, box.swashLen, box.swashThick, 1f)
    val fb = RectF()
    full.computeBounds(fb, true)
    val holeUnits = ArrayList<Path>(12)
    val holePos = ArrayList<FloatArray>(12)
    for (i in 0 until 12) {
      holeUnits.add(BrushTextPainter.blobPath(rng, 0f, 0f, 1f, 1.3f))
      holePos.add(
        floatArrayOf(
          fb.left + fb.width() * (0.1f + rng.nextFloat() * 0.8f),
          fb.top + fb.height() * (0.15f + rng.nextFloat() * 0.7f),
          (2.2f + rng.nextFloat() * 5.5f) * box.sf
        )
      )
    }
    val drops = makeDrops(rng, max(box.w, box.h) * 0.5f, 6, box.swashThick * 0.18f)

    val grow = BrushMath.window(p, 0f, 0.7f)
    val main = BrushTextPainter.strokePath(mainSpec, box.cx, box.cy, box.swashLen, box.swashThick, grow)
    val holes = ArrayList<Path>(12)
    for (i in 0 until 12) {
      holes.add(placed(holeUnits[i], holePos[i][0], holePos[i][1], holePos[i][2]))
    }
    BrushTextPainter.drawWithHoles(canvas, main, holes, paint, pal.a, opacity)

    drawDrops(canvas, paint, drops, box.cx, box.cy, pal.accent, opacity, 1f, defaultDropAlpha, p)
    BrushTextPainter.drawClipText(canvas, layout, clip, box.left, box.top, opacity, main, strokeScale = box.sf)
  }

  // ------------------------------------------------------------------------------------------
  // 10 LAYERED COLORS — blue / purple / yellow strokes stack in behind the text
  // ------------------------------------------------------------------------------------------

  fun layered(
    canvas: Canvas, box: BrushTextPainter.Box, pal: BrushTextPainter.Palette,
    paint: Paint, p: Float, opacity: Float, seed: Int, layout: Layout, clip: TextClip
  ) {
    val rng = Random(seed.toLong())
    val specs = arrayOf(
      BrushTextPainter.randomStroke(rng, -10f, 1.1f),
      BrushTextPainter.randomStroke(rng, -13f, 1.1f),
      BrushTextPainter.randomStroke(rng, -8f, 1.1f)
    )
    val colors = intArrayOf(pal.a, pal.b, pal.accent)
    val xs = floatArrayOf(-0.06f, 0.02f, 0.08f)
    val ys = floatArrayOf(-0.42f, -0.02f, 0.38f)
    val lens = floatArrayOf(0.92f, 0.86f, 0.8f)
    val ths = floatArrayOf(0.66f, 0.6f, 0.56f)
    val starts = floatArrayOf(0f, 0.24f, 0.48f)
    val ends = floatArrayOf(0.34f, 0.6f, 0.9f)

    val paths = ArrayList<Path>(3)
    for (i in 0 until 3) {
      val grow = BrushMath.window(p, starts[i], ends[i])
      val path = BrushTextPainter.strokePath(
        specs[i], box.cx + xs[i] * box.w, box.cy + ys[i] * box.h,
        box.swashLen * lens[i], box.swashThick * ths[i], grow
      )
      paths.add(path)
      BrushTextPainter.fillPath(canvas, path, paint, colors[i], opacity)
    }
    val reveal = BrushTextPainter.unionAll(paths)
    BrushTextPainter.drawClipText(canvas, layout, clip, box.left, box.top, opacity, reveal, strokeScale = box.sf)
  }

  // ------------------------------------------------------------------------------------------
  // 12 LIQUID FLOW — glossy wobbling liquid blob behind the text
  // ------------------------------------------------------------------------------------------

  fun liquid(
    canvas: Canvas, box: BrushTextPainter.Box, pal: BrushTextPainter.Palette,
    paint: Paint, p: Float, opacity: Float, seed: Int, layout: Layout, clip: TextClip,
    timeMs: Long
  ) {
    val rng = Random(seed.toLong())
    val rx = box.w * 0.55f + box.h * 0.45f
    val ry = box.h * 0.95f + 6f * box.sf
    val blobUnit = BrushTextPainter.liquidBlobPath(rng, 0f, 0f, 1f, 1f, timeMs, 0.06f)
    val drops = makeDrops(rng, max(box.w, box.h) * 0.55f, 5, ry * 0.22f)
    // Gloss arcs are relative to the blob bounds.
    val glossAngles = floatArrayOf(200f + rng.nextFloat() * 12f, 215f + rng.nextFloat() * 10f)
    val glossSweeps = floatArrayOf(34f + rng.nextFloat() * 10f, 18f + rng.nextFloat() * 8f)

    val blobScale = BrushMath.overshoot(BrushMath.window(p, 0f, 0.6f))
    val textAlpha = BrushMath.window(p, 0.25f, 0.7f) * opacity

    if (blobScale > 0.02f) {
      // Build the blob at full size, then apply the pop-scale factor.
      val fullBlob = BrushTextPainter.scaledAround(
        placedFull(blobUnit, box.cx, box.cy, rx, ry),
        blobScale
      )
      paint.style = Paint.Style.FILL
      paint.shader = BrushTextPainter.gradientShader(
        BrushTextPainter.shade(pal.a, 1.28f, 1f), pal.a, pal.b,
        box.top - box.h * 0.25f, box.bottom + box.h * 0.3f
      )
      paint.alpha = (opacity * 255f).toInt().coerceIn(0, 255)
      if (!fullBlob.isEmpty) canvas.drawPath(fullBlob, paint)
      paint.shader = null

      // Gloss highlights on the upper-left rim.
      val gb = RectF()
      fullBlob.computeBounds(gb, true)
      val gloss = Paint(Paint.ANTI_ALIAS_FLAG)
      gloss.style = Paint.Style.STROKE
      gloss.strokeCap = Paint.Cap.ROUND
      gloss.color = BrushTextPainter.withAlpha(0xFFFFFFFF.toInt(), 0.5f)
      gloss.strokeWidth = ry * 0.07f * blobScale
      gloss.alpha = (opacity * 128).toInt().coerceIn(0, 255)
      val inset = ry * 0.16f
      val glossBox = RectF(gb.left + inset, gb.top + inset, gb.right - inset, gb.bottom - inset)
      canvas.drawArc(glossBox, glossAngles[0], glossSweeps[0], false, gloss)
      gloss.strokeWidth = ry * 0.045f * blobScale
      gloss.alpha = (opacity * 80).toInt().coerceIn(0, 255)
      canvas.drawArc(glossBox, glossAngles[1], glossSweeps[1], false, gloss)

      // Tiny specular dots.
      val dot = Paint(Paint.ANTI_ALIAS_FLAG)
      dot.style = Paint.Style.FILL
      dot.color = BrushTextPainter.withAlpha(0xFFFFFFFF.toInt(), 0.4f)
      dot.alpha = (opacity * 100).toInt().coerceIn(0, 255)
      canvas.drawCircle(glossBox.left + glossBox.width() * 0.22f, glossBox.top + glossBox.height() * 0.3f, ry * 0.05f * blobScale, dot)
      canvas.drawCircle(glossBox.left + glossBox.width() * 0.34f, glossBox.top + glossBox.height() * 0.2f, ry * 0.03f * blobScale, dot)
    }

    drawDrops(canvas, paint, drops, box.cx, box.cy, pal.accent, opacity, 1f, defaultDropAlpha, p)

    if (textAlpha > 0.01f) {
      BrushTextPainter.drawClipText(
        canvas, layout, clip, box.left, box.top, textAlpha, clipPath = null,
        shadowColor = BrushTextPainter.withAlpha(pal.b, 0.55f), shadowRadiusPx = 8f * box.sf,
        strokeScale = box.sf
      )
    }
  }

  /** Scales the unit liquid blob (r = 1) to the given ellipse radii around (cx, cy). */
  private fun placedFull(unit: Path, cx: Float, cy: Float, rx: Float, ry: Float): Path {
    val m = Matrix()
    m.postScale(rx, ry)
    m.postTranslate(cx, cy)
    val out = Path(unit)
    out.transform(m)
    return out
  }
}
