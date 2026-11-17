package com.example.engine.retouch.core

import com.example.engine.retouch.skin.SkinLookPresets
import com.example.engine.retouch.state.RetouchFaceState
import com.example.engine.retouch.state.RetouchState

/**
 * THE one answer to "is this card applied?" for every retouch gallery.
 *
 * WHY THIS EXISTS: the panel used to answer the question in three unrelated places, with three
 * different notions of "applied":
 *  - the tool gallery had a private `toolIsApplied` helper inside the Compose file, reading
 *    `state.faceState(faceKey).skin[...]` through a fifth hand-written copy of the tool-store
 *    dispatch;
 *  - the new Skin Presets row asked [SkinLookPresets.isActive], which reads the `skinLook` field;
 *  - the relighting row asked [RetouchPresets.isLightLookActive].
 *
 * Those three questions are genuinely about DIFFERENT state (a catalog tool writes the skin map,
 * a skin look writes `skinLook`, a light look writes `lighting.intensities`), so collapsing them
 * into one store lookup would be wrong. What was wrong was that the DECISION - which store a
 * given id belongs to, and what "equal to the preset" means inside it - lived in the composable,
 * where no test could reach it. This object owns that decision in pure Kotlin; the composables
 * only render the boolean.
 *
 * CRITICAL AMBIGUITY this object makes explicit: the id `"smooth"` exists in BOTH namespaces -
 * `RetouchCatalog` has the SKIN tool "AI Skin Smooth" (`smooth`, writes the skin map) and
 * [SkinLookPresets] has the look "Smooth Skin" (`smooth`, writes `skinLook`). An id alone can
 * therefore never answer the question, which is exactly why [galleryCardApplied] and
 * [skinLookCardApplied] are separate entry points instead of one `isApplied(state, id)`.
 */
object RetouchBadges {

  /**
   * Badge for one card of the tool gallery ([RetouchCatalog]).
   *
   *  - SKIN: the card is checked when the skin map IS that preset's full configuration
   *    ([RetouchPresets.isSkinLookActive]) - ONE card at a time, and the check clears as soon as
   *    a slider drifts the values away from the recipe. A per-key intensity badge would light
   *    several cards from one tap, because preset configurations share value keys.
   *  - RELIGHTING look presets: mutually exclusive too, so the same rule applies through
   *    [RetouchPresets.isLightLookActive]. Direct tone tools (exposure, contrast, ...) keep the
   *    honest intensity badge, as does every other category - makeup layers, warp ops and
   *    lighting grades really do coexist.
   */
  fun galleryCardApplied(
    state: RetouchState,
    faceKey: String,
    tool: RetouchToolSpec,
    selectedLightLookId: String? = null,
  ): Boolean = when {
    tool.category == RetouchCategory.SKIN ->
      RetouchPresets.isSkinLookActive(state, faceKey, tool.id)
    tool.category == RetouchCategory.RELIGHTING && tool.id in RetouchPresets.LIGHT_LOOK_TOOLS ->
      RetouchPresets.isLightLookActive(state, faceKey, tool.id) || selectedLightLookId == tool.id
    else -> isEdited(tool, RetouchToolStores.intensityOf(state, faceKey, tool))
  }

  /**
   * Badge for one card of the Skin Presets row ([SkinLookPresets]). Reads the `skinLook` field,
   * never the skin map, so a look card and a gallery card can never check each other's work.
   */
  fun skinLookCardApplied(face: RetouchFaceState, presetId: String): Boolean =
    SkinLookPresets.isActive(face, presetId)

  /** True when [tool]'s stored value is non-neutral (the honest per-tool badge). */
  fun isEdited(tool: RetouchToolSpec, engineValue: Float): Boolean =
    RetouchSliderMapping.isEdited(tool, engineValue)
}
