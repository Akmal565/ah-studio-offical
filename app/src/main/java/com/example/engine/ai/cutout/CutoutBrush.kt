package com.example.engine.ai.cutout

/**
 * One painted correction stroke for the background-removal matte.
 *
 * [points] are full-frame NORMALISED coordinates (`x0, y0, x1, y1, ...`, both in 0..1, origin at the
 * frame's top-left as the user sees it), exactly like the retouch panel's strokes: the preview and
 * the export render the composition into the same frame-shaped viewport, so a normalised point lands
 * on the same pixel in both, at any resolution.
 *
 * [radius] is the brush radius in frame-width fractions (0.005 .. 0.5).
 *
 * [erase] = true paints "this is background" (forces the matte to 0), false paints "this is
 * subject" (forces the matte to 1). Erase wins where the two overlap, which is deterministic and
 * documented instead of being an order-dependent surprise.
 *
 * Strokes are vectors (a few floats per point), never a bitmap: the project file stays small and the
 * brush is resolution independent.
 */
data class CutoutBrushStroke(
  val points: List<Float> = emptyList(),
  val radius: Float = 0.04f,
  val erase: Boolean = false,
) {
  fun isValid(): Boolean = points.size >= 2 && points.size % 2 == 0
  fun pointCount(): Int = points.size / 2

  companion object {
    /** Caps that keep a project file small and the GPU rasterisation bounded. */
    const val MAX_STROKES = 120
    const val MAX_POINTS = 512
    const val DEFAULT_RADIUS = 0.04f
    const val MIN_RADIUS = 0.005f
    const val MAX_RADIUS = 0.5f

    /**
     * Drops invalid strokes, clamps every coordinate/radius and truncates the over-long ones.
     * Non-finite values (a corrupted project string, a cancelled pointer event) become 0 / the
     * default radius instead of poisoning the texture - `coerceIn` alone passes NaN through.
     */
    fun sanitize(strokes: List<CutoutBrushStroke>): List<CutoutBrushStroke> =
      strokes.asSequence()
        .filter { it.isValid() }
        .take(MAX_STROKES)
        .map { s ->
          CutoutBrushStroke(
            points = s.points.take(MAX_POINTS * 2).map { if (it.isFinite()) it.coerceIn(0f, 1f) else 0f },
            radius = if (s.radius.isFinite()) s.radius.coerceIn(MIN_RADIUS, MAX_RADIUS)
            else DEFAULT_RADIUS,
            erase = s.erase,
          )
        }
        .toList()
  }
}

/**
 * Compact text form of a stroke list, stored inside [BgRemoveParams] so the brush saves, loads,
 * undoes, redoes and exports with the rest of the look.
 *
 * Format: `b1~r0.04:0.1,0.2;0.3,0.4~e0.02:...` - strokes separated by `~`, points by `;`, x/y by
 * `,`. `~` is deliberate: the brush string is nested inside [BgRemoveParams]'s `v2|...` string, which
 * splits on `|`, so the sub-format must never contain that character. Numbers never contain `~`, so
 * the format needs no escaping.
 *
 * Pure Kotlin (no Android APIs) so the JVM harness and the Python verifier can execute it.
 */
object CutoutBrushCodec {

  private const val PREFIX = "b1~"

  /** Stroke separator. Never `|`: this string is nested inside the `v2|...` params string. */
  private const val SEP = "~"

  fun encode(strokes: List<CutoutBrushStroke>): String? {
    val clean = CutoutBrushStroke.sanitize(strokes)
    if (clean.isEmpty()) return null
    val body = clean.joinToString(SEP) { s ->
      val mode = if (s.erase) 'e' else 'r'
      val pts = s.points.chunked(2).joinToString(";") { p -> "${p[0].fmt()},${p[1].fmt()}" }
      "$mode${s.radius.fmt()}:$pts"
    }
    return PREFIX + body
  }

  fun decode(encoded: String?): List<CutoutBrushStroke> {
    if (encoded.isNullOrBlank()) return emptyList()
    val body = encoded.removePrefix(PREFIX)
    val out = ArrayList<CutoutBrushStroke>()
    for (chunk in body.split(SEP)) {
      if (chunk.isBlank()) continue
      val head = chunk.substringBefore(':', "")
      val tail = chunk.substringAfter(':', "")
      if (head.isEmpty() || tail.isEmpty()) continue
      val erase = head[0] == 'e'
      val radius = head.drop(1).toFloatOrNull() ?: continue
      val points = ArrayList<Float>()
      for (pair in tail.split(";")) {
        val parts = pair.split(',')
        if (parts.size != 2) continue
        val x = parts[0].toFloatOrNull() ?: continue
        val y = parts[1].toFloatOrNull() ?: continue
        if (!x.isFinite() || !y.isFinite()) continue
        points.add(x)
        points.add(y)
      }
      val stroke = CutoutBrushStroke(points = points, radius = radius, erase = erase)
      if (stroke.isValid()) out.add(stroke)
      if (out.size >= CutoutBrushStroke.MAX_STROKES) break
    }
    return CutoutBrushStroke.sanitize(out)
  }

  /** Rasterisation cache key: the strokes plus the brush softness/opacity the texture was built with. */
  fun signature(strokes: List<CutoutBrushStroke>, hardness: Float, opacity: Float): String =
    "${encode(strokes) ?: "none"}#${hardness.fmt()}#${opacity.fmt()}"

  /** `Float.toString` round-trips exactly; NaN never reaches a project file. */
  private fun Float.fmt(): String = if (isFinite()) toString() else "0.0"
}

/**
 * The live brush tool selection. It is UI state (which stroke a tap produces), not part of the
 * render contract: the strokes themselves - their radius and mode - are what the compositor draws.
 */
data class CutoutBrushTool(
  val mode: Int = MODE_OFF,
  /** Radius in frame-width fractions, applied to the next stroke. */
  val radius: Float = 0.04f,
) {
  val isArmed: Boolean get() = mode != MODE_OFF

  companion object {
    const val MODE_OFF = 0
    const val MODE_RESTORE = 1
    const val MODE_ERASE = 2

    fun restore(radius: Float = 0.04f) = CutoutBrushTool(MODE_RESTORE, radius)
    fun erase(radius: Float = 0.04f) = CutoutBrushTool(MODE_ERASE, radius)
  }
}
