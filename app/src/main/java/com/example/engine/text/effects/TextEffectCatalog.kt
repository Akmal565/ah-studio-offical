package com.example.engine.text.effects

/**
 * Registry for the Text Tools -> Add Text -> **Effects** gallery: 30 professional static
 * text-effect presets rendered by [TextEffectPainter] through the regular
 * [com.example.engine.text.TextLayerRenderer] pass (identical code path for the editor
 * preview, the gallery thumbnails and the exported video).
 *
 * A preset id is stored on [com.example.domain.model.TextClip.effectStyle], so selection
 * survives project save/reopen through the standard Moshi timeline serialization and no
 * additional persistence layer is needed. The `None` card simply writes "None", which
 * removes the effect while every other clip property (text, font, size, colour, position,
 * animation, duration) is untouched.
 *
 * All ids are prefixed with `txe_` so they can never collide with the legacy Look chips
 * ("glitch", "neon", "chrome", ...) or the BrushTextPainter styles ("brush-sweep", ...),
 * which keep working unchanged in the Styles panel.
 */
object TextEffectCatalog {

  const val NONE_ID = "None"
  private const val PREFIX = "txe_"

  /** One gallery card: [id] is the TextClip.effectStyle value, [label] is shown under the thumbnail. */
  data class Preset(val id: String, val label: String)

  /** The 30 presets in the exact order mandated by the product spec (index 0 = None). */
  val PRESETS: List<Preset> = listOf(
    Preset(NONE_ID, "None"),
    Preset("${PREFIX}fire_outline", "Fire Outline"),
    Preset("${PREFIX}burning_fire", "Burning Fire"),
    Preset("${PREFIX}electric_blue_neon", "Electric Blue Neon"),
    Preset("${PREFIX}vivid_green_neon", "Vivid Green Neon"),
    Preset("${PREFIX}yellow_gold_neon", "Yellow Gold Neon"),
    Preset("${PREFIX}multicolor_neon", "Multicolor Neon"),
    Preset("${PREFIX}blood_drip", "Blood Drip"),
    Preset("${PREFIX}horror_slash", "Horror Slash"),
    Preset("${PREFIX}black_brush", "Black Brush Stroke"),
    Preset("${PREFIX}paint_drip", "Colorful Paint Drip"),
    Preset("${PREFIX}rainbow_splatter", "Rainbow Brush Splatter"),
    Preset("${PREFIX}silver_chrome", "Silver Chrome"),
    Preset("${PREFIX}glossy_orange", "Glossy Orange"),
    Preset("${PREFIX}paper_cutout", "White Paper Cutout"),
    Preset("${PREFIX}torn_cardboard", "Torn Cardboard"),
    Preset("${PREFIX}grunge_white", "Grunge White"),
    Preset("${PREFIX}comic_red", "Comic Red & White"),
    Preset("${PREFIX}white_outline", "White Outline"),
    Preset("${PREFIX}gold_metallic", "Gold Metallic"),
    Preset("${PREFIX}purple_glow", "Purple Glow"),
    Preset("${PREFIX}cyan_glow", "Cyan Glow"),
    Preset("${PREFIX}ice", "Ice Text"),
    Preset("${PREFIX}smoke", "Smoke Text"),
    Preset("${PREFIX}lava", "Lava Text"),
    Preset("${PREFIX}electric", "Electric Text"),
    Preset("${PREFIX}rgb_glitch", "RGB Glitch"),
    Preset("${PREFIX}vhs", "VHS Retro"),
    Preset("${PREFIX}pink_neon", "Pink Neon Outline"),
    Preset("${PREFIX}textured_metal", "Textured Meta")
  )

  private val BY_ID: Map<String, Preset> = PRESETS.associateBy { it.id }

  /** Ids of the rendered (non-None) presets, lowercased for lookup. */
  private val EFFECT_IDS: Set<String> =
    PRESETS.drop(1).mapTo(hashSetOf()) { it.id.lowercase() }

  fun presetById(id: String): Preset? = BY_ID[id]

  /**
   * True when [style] is one of the rendered gallery presets. `None`, blank values and
   * every legacy key resolve to false, so those clips keep using the standard render path.
   */
  fun isTextEffect(style: String?): Boolean {
    if (style.isNullOrBlank()) return false
    val v = style.trim().lowercase()
    if (v == "none" || v == "static") return false
    return v in EFFECT_IDS
  }

  /** Label for a stored effect id (null when the value is not a gallery preset). */
  fun labelOf(style: String?): String? =
    style?.trim()?.let { BY_ID[it]?.label ?: BY_ID[it.lowercase()]?.label }

  /**
   * Extra bounding-box padding for the interactive transform frame. Effects draw art beyond
   * the glyph box (neon halos, drips, splashes, embers), so the selection frame grows the
   * same way BrushTextPainter.boundsPaddingFactor does for brush styles. Non-effects return
   * exactly (1, 1).
   */
  fun boundsPaddingFactor(style: String?): Pair<Float, Float> {
    if (!isTextEffect(style)) return 1f to 1f
    val s = style!!.lowercase()
    return when {
      s.endsWith("blood_drip") || s.endsWith("paint_drip") -> 1.16f to 1.85f
      s.endsWith("rainbow_splatter") -> 1.55f to 1.6f
      s.endsWith("black_brush") -> 1.35f to 1.5f
      s.endsWith("burning_fire") -> 1.25f to 1.5f
      s.endsWith("fire_outline") -> 1.3f to 1.45f
      s.endsWith("ice") -> 1.2f to 1.6f
      s.endsWith("electric") -> 1.35f to 1.45f
      else -> 1.32f to 1.42f // neon halos, metal glows, smoke, glitch fringes
    }
  }
}
