package com.example.engine.retouch.makeup

import com.example.engine.retouch.core.RetouchConfig
import com.example.engine.retouch.core.RetouchMaskBaker
import com.example.engine.retouch.video.MakeupLayer
import com.example.engine.retouch.video.MakeupPlan

/**
 * Makeup Studio engine: composites semantic feature layers (foundation, blush, lipstick,
 * eyeliner, eyeshadow, brow, contour, highlight, glow) over the face-parsing masks derived from
 * the 468-point mesh. Each layer = (mask channel, color, opacity, blend mode, finish, gradient);
 * the shader applies edge-aware alpha compositing with chroma transfer for skin-tone matching.
 *
 * Styles map to REAL parameter bundles (not names): finish changes the specular/alpha response,
 * gradient changes the mask falloff, blend modes change the compositing math.
 */
object MakeupEngine {

  private fun argbToRgb(argb: Long): Triple<Float, Float, Float> = Triple(
    ((argb shr 16) and 0xFF) / 255f,
    ((argb shr 8) and 0xFF) / 255f,
    (argb and 0xFF) / 255f,
  )

  fun build(
    styles: Map<String, String>,
    colors: Map<String, Long>,
    intensities: Map<String, Float>,
    customMaskIndex: Int,
  ): MakeupPlan? {
    if (intensities.values.all { it == 0f }) return null
    val layers = ArrayList<MakeupLayer>(RetouchConfig.MAX_MAKEUP_LAYERS)

    fun layer(toolId: String, channel: Int, blend: Int, gradient: Int, defaultFinish: Int = 0): MakeupLayer? {
      val intensity = intensities[toolId] ?: 0f
      if (intensity <= 0.001f) return null
      val argb = colors[toolId]
      val (r, g, b) = if (argb != null) argbToRgb(argb) else Triple(0f, 0f, 0f)
      val style = styles[toolId]
      val finish = when (toolId to style) {
        "lipstick" to "glossy", "eyeshadow" to "glitter" -> 2
        "lipstick" to "matte", "foundation" to "matte" -> 0
        "lipstick" to "natural", "foundation" to "natural" -> 1
        else -> defaultFinish
      }
      val matte = when (toolId to style) {
        "foundation" to "matte" -> 0.55f
        "foundation" to "full_coverage" -> 0.4f
        else -> 0f
      }
      val transfer = if (toolId == "foundation" && style == "tone_match") 0.6f else 0f
      val opacity = when {
        toolId == "foundation" && style == "full_coverage" -> intensity
        toolId == "foundation" && style == "soft" -> intensity * 0.65f
        toolId == "lip_tint" -> intensity * 0.45f
        else -> intensity
      }
      return MakeupLayer(
        maskChannel = channel, r = r, g = g, b = b, opacity = opacity,
        blendMode = blend, finish = finish, gradient = gradient, matteHF = matte,
        chromaTransfer = transfer,
      )
    }

    // Natural Makeup is a genuine three-region recipe: translucent foundation over the skin
    // support, a low-opacity cheek gradient, and a lip stain. The independent natural_makeup
    // intensity scales all three layers, so its slider controls the effect it actually renders.
    val natural = (intensities["natural_makeup"] ?: 0f).coerceIn(0f, 1f)
    if (natural > 0.001f) {
      val foundation = colors["foundation"]?.let(::argbToRgb) ?: Triple(0.89f, 0.72f, 0.61f)
      val blush = colors["blush"]?.let(::argbToRgb) ?: Triple(0.88f, 0.56f, 0.61f)
      val lip = colors["lip_tint"]?.let(::argbToRgb) ?: Triple(0.85f, 0.42f, 0.48f)
      layers += MakeupLayer(
        maskChannel = RetouchMaskBaker.MaskBake.CH_FOUNDATION,
        r = foundation.first, g = foundation.second, b = foundation.third,
        opacity = natural * 0.22f, blendMode = BLEND_NORMAL, finish = 1,
        gradient = GRADIENT_FLAT, matteHF = 0.12f, chromaTransfer = 0.18f,
      )
      layers += MakeupLayer(
        maskChannel = CH_CHEEK_SUPPORT,
        r = blush.first, g = blush.second, b = blush.third,
        opacity = natural * 0.16f, blendMode = BLEND_NORMAL, finish = 1,
        gradient = GRADIENT_RADIAL_CHEEK, matteHF = 0f, chromaTransfer = 0f,
      )
      layers += MakeupLayer(
        maskChannel = RetouchMaskBaker.MaskBake.CH_LIP,
        r = lip.first, g = lip.second, b = lip.third,
        opacity = natural * 0.18f, blendMode = BLEND_SOFTLIGHT, finish = 1,
        gradient = GRADIENT_LIP_BAND, matteHF = 0f, chromaTransfer = 0f,
      )
    }

    // Foundation over the whole face; natural/soft are translucent, matte flattens shine.
    layer("foundation", RetouchMaskBaker.MaskBake.CH_FOUNDATION, BLEND_NORMAL, GRADIENT_FLAT)?.let { layers += it }
    // Blush: radial cheek gradient.
    layer("blush", CH_CHEEK_SUPPORT, BLEND_NORMAL, GRADIENT_RADIAL_CHEEK)?.let { layers += it }
    // Lipstick / tint: lip band gradient with the chosen finish.
    layer("lipstick", RetouchMaskBaker.MaskBake.CH_LIP, BLEND_NORMAL, GRADIENT_LIP_BAND)?.let { layers += it }
    layer("lip_tint", RetouchMaskBaker.MaskBake.CH_LIP, BLEND_SOFTLIGHT, GRADIENT_LIP_BAND)?.let { layers += it }
    // Eyeliner: dark line along the upper lid (eye band gradient).
    layer("eyeliner", CH_LID_BAND, BLEND_MULTIPLY, GRADIENT_LID_BAND)?.let { layers += it }
    // Eyeshadow: lid band above the eye.
    layer("eyeshadow", CH_LID_BAND, BLEND_NORMAL, GRADIENT_LID_BAND)?.let { layers += it }
    // Brow color.
    layer("eyebrow_color", RetouchMaskBaker.MaskBake.CH_BROW, BLEND_MULTIPLY, GRADIENT_FLAT)?.let { layers += it }
    // Contouring: shading along the mesh face contour ring.
    layer("contouring", RetouchMaskBaker.MaskBake.CH_CONTOUR, BLEND_MULTIPLY, GRADIENT_FLAT)?.let { layers += it }
    // Highlight: T-zone + cheekbone discs (gradient picks the discs).
    layer("highlighting", CH_CHEEK_SUPPORT, BLEND_SCREEN, GRADIENT_RADIAL_CHEEK)?.let { layers += it }
    // Face glow: whole-face luminous screen.
    layer("face_glow", RetouchMaskBaker.MaskBake.CH_FOUNDATION, BLEND_SCREEN, GRADIENT_FLAT)?.let { layers += it }
    // Nose contour: nose-side strips (lip-band gradient reuse: vertical strips around nose bounds).
    layer("nose_contour", CH_NOSE_BAND, BLEND_MULTIPLY, GRADIENT_FLAT)?.let { layers += it }
    // Cheek contour: under-cheekbone arcs.
    layer("cheek_contour", CH_CHEEK_SUPPORT, BLEND_MULTIPLY, GRADIENT_RADIAL_CHEEK)?.let { layers += it }
    // Custom painted layer. Channel >= 11 maps to the painted brush texture in the shader's
    // channelMask (8..10 are the support texture channels: cheek discs / lid bands / nose strips).
    layer("makeup_custom", 11, BLEND_NORMAL, GRADIENT_FLAT)?.let { layers += it }

    if (layers.isEmpty()) return null
    return MakeupPlan(layers.take(RetouchConfig.MAX_MAKEUP_LAYERS), customMaskIndex)
  }

  /** Extra channels the makeup shader needs beyond the baked mesh masks (packed into tex3). */
  const val CH_CHEEK_SUPPORT = 8
  const val CH_LID_BAND = 9
  const val CH_NOSE_BAND = 10

  const val BLEND_NORMAL = 0
  const val BLEND_MULTIPLY = 1
  const val BLEND_OVERLAY = 2
  const val BLEND_SOFTLIGHT = 3
  const val BLEND_SCREEN = 4
  const val BLEND_COLOR = 5

  const val GRADIENT_FLAT = 0
  const val GRADIENT_RADIAL_CHEEK = 1
  const val GRADIENT_TOP = 2
  const val GRADIENT_LIP_BAND = 3
  const val GRADIENT_LID_BAND = 4
  const val GRADIENT_T_ZONE = 5
}
