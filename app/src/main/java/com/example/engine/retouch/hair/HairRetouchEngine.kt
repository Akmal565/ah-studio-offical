package com.example.engine.retouch.hair

import com.example.engine.retouch.video.HairPlan

/**
 * Hair Retouch engine.
 *
 * Hair segmentation is performed WITHOUT a trained model (none is bundled - see
 * RetouchModelManager): the hair region comes from user brush strokes refined by a
 * chroma-distance keying shader seeded with the sampled hair color inside the strokes. That is
 * a real, standard color-keying technique; every tool below operates inside that refined mask
 * with luminance-preserved recoloring (never a flat overlay).
 */
object HairRetouchEngine {

  fun build(params: Map<String, Float>, colorArgb: Long?, rootColorArgb: Long?, brushMaskIndex: Int): HairPlan? {
    val needsMask = params.keys.any { it != "hairline" }
    val anyActive = params.values.any { it != 0f }
    if (!anyActive) return null
    if (needsMask && brushMaskIndex < 0 && colorArgb == null) {
      // No painted mask and no seed color: hair tools cannot run honestly.
      return null
    }
    fun v(id: String): Float = params[id] ?: 0f
    val (r, g, b) = colorArgb?.let {
      Triple(((it shr 16) and 0xFF) / 255f, ((it shr 8) and 0xFF) / 255f, (it and 0xFF) / 255f)
    } ?: Triple(0f, 0f, 0f)
    val (rr, rg, rb) = rootColorArgb?.let {
      Triple(((it shr 16) and 0xFF) / 255f, ((it shr 8) and 0xFF) / 255f, (it and 0xFF) / 255f)
    } ?: Triple(r, g, b)
    return HairPlan(
      targetR = r, targetG = g, targetB = b,
      colorAmount = v("hair_color"),
      smooth = v("hair_smooth"),
      flyaway = v("flyaway"),
      shine = v("shine"),
      greyCoverage = v("grey_coverage"),
      rootColorR = rr, rootColorG = rg, rootColorB = rb,
      rootColor = v("root_color"),
      highlight = v("highlight"),
      density = v("density"),
      frizz = v("frizz"),
      detail = v("detail_recovery"),
      volume = v("volume"),
      brushMaskIndex = brushMaskIndex,
    )
  }
}
