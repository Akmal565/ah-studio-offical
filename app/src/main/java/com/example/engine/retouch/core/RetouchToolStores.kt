package com.example.engine.retouch.core

import com.example.engine.retouch.state.RetouchFaceState
import com.example.engine.retouch.state.RetouchState

/**
 * THE one place a catalog tool's intensity is read from / written into the retouch state.
 *
 * Before this existed the same `when (tool.category)` dispatch was spelled out THREE times:
 *  - `RetouchPresets.applyToState` (what a preset tap writes),
 *  - `StudioViewModel.setRetouchTool` (what the slider writes),
 *  - `RetouchPresets.removePreset` + `StudioViewModel.resetRetouchTool` (what a reset removes),
 * plus a fifth copy in a test helper. Every copy had to re-decide the same special cases
 * (lip tools live in the `lips` map, `lip_color`'s ARGB lives in `colors`, hair colours live in
 * `hair.colorArgb`, cleanup and advanced values live on the CLIP state, not the face). One
 * missed case is a dead control: the preset writes a key nothing renders, or the reset leaves a
 * value the badge still counts.
 *
 * Pure Kotlin (no Android imports) so the semantics are executable in JVM tests
 * (`RetouchToolStoresTest`): write -> read -> remove round trips for every shipped tool.
 */
object RetouchToolStores {

  /** ARGB store ids used by the UI (`RetouchPanelFormat` / the ViewModel's colour setter). */
  const val STORE_LIPS = "lips"
  const val STORE_MAKEUP = "makeup"
  const val STORE_HAIR = "hair"

  /** State store a colour tool's swatch writes into. */
  fun colorStoreOf(tool: RetouchToolSpec): String = when {
    tool.id == "lip_color" -> STORE_LIPS
    tool.category == RetouchCategory.HAIR -> STORE_HAIR
    else -> STORE_MAKEUP
  }

  /** True when [tool] is one of the lip tools (they live in the `lips` map, not `eyes`). */
  fun isLipTool(tool: RetouchToolSpec): Boolean = tool.id in LIP_IDS

  private val LIP_IDS: Set<String> = RetouchCatalog.LIP_TOOLS.mapTo(HashSet()) { it.id }

  /**
   * The tool's current intensity in [state] for [faceKey], read through the same rules as
   * [write]. Master Strength's neutral is 1.0 (its stored default), so callers that display a
   * "smart" value subtract nothing here - see [RetouchSliderMapping] for the slider domain.
   */
  fun intensityOf(state: RetouchState, faceKey: String, tool: RetouchToolSpec): Float = when (tool.category) {
    RetouchCategory.SKIN -> state.faceState(faceKey).skin[tool.id] ?: 0f
    RetouchCategory.FACE -> state.faceState(faceKey).face[tool.id] ?: 0f
    RetouchCategory.EYES_LIPS -> state.faceState(faceKey).eyes[tool.id]
      ?: state.faceState(faceKey).lips[tool.id] ?: 0f
    RetouchCategory.MAKEUP -> state.faceState(faceKey).makeup.intensityOf(tool.id)
    RetouchCategory.HAIR -> state.faceState(faceKey).hair.intensities[tool.id] ?: 0f
    RetouchCategory.BODY -> state.faceState(faceKey).body[tool.id] ?: 0f
    RetouchCategory.RELIGHTING -> state.faceState(faceKey).lighting.intensities[tool.id] ?: 0f
    RetouchCategory.CLEANUP -> state.cleanup.intensityOf(tool.id)
    RetouchCategory.ADVANCED -> if (tool.id == RetouchSliderMapping.MASTER_ID) state.masterIntensity
      else state.advanced[tool.id] ?: 0f
  }

  /**
   * Writes [value] (already clamped by the caller, e.g. `tool.clamp(value)`) for [tool] into
   * [state]. Returns [state] unchanged for an unknown/neutral write so callers keep their
   * identity semantics (an all-neutral state must stay `isIdentity()`).
   */
  fun write(state: RetouchState, faceKey: String, tool: RetouchToolSpec, value: Float): RetouchState {
    val v = tool.clamp(value)
    val fs = state.faceState(faceKey)
    val updated: RetouchFaceState = when (tool.category) {
      RetouchCategory.SKIN -> fs.copy(skin = fs.skin + (tool.id to v))
      RetouchCategory.FACE -> fs.copy(face = fs.face + (tool.id to v))
      RetouchCategory.EYES_LIPS ->
        if (isLipTool(tool)) fs.copy(lips = fs.lips + (tool.id to v))
        else fs.copy(eyes = fs.eyes + (tool.id to v))
      RetouchCategory.MAKEUP -> fs.copy(makeup = fs.makeup.copy(intensities = fs.makeup.intensities + (tool.id to v)))
      RetouchCategory.HAIR -> fs.copy(hair = fs.hair.copy(intensities = fs.hair.intensities + (tool.id to v)))
      RetouchCategory.BODY -> fs.copy(body = fs.body + (tool.id to v))
      RetouchCategory.RELIGHTING ->
        fs.copy(lighting = fs.lighting.copy(intensities = fs.lighting.intensities + (tool.id to v)))
      // Clip-level stores: never part of a face.
      RetouchCategory.CLEANUP, RetouchCategory.ADVANCED -> return state
    }
    return state.withFaceState(faceKey, updated)
  }

  /**
   * Clip-level half of [write] (cleanup + advanced), applied after the face state.
   * Kept separate so a caller that only owns a face (the preset table) can still write the
   * clip-level values in the same transaction.
   */
  fun writeClipLevel(state: RetouchState, tool: RetouchToolSpec, value: Float): RetouchState = when (tool.category) {
    RetouchCategory.CLEANUP ->
      state.copy(cleanup = state.cleanup.copy(intensities = state.cleanup.intensities + (tool.id to tool.clamp(value))))
    RetouchCategory.ADVANCED ->
      // Master Strength is the ONE tool whose range is 0..2 (its neutral is 1.0). Using
      // tool.clamp() here would cut every value above 100% down to 100%, silently disagreeing
      // with the slider that writes 0..2 through setRetouchMaster.
      if (tool.id == RetouchSliderMapping.MASTER_ID)
        state.copy(masterIntensity = value.coerceIn(0f, RetouchSliderMapping.MASTER_ENGINE_MAX))
      else state.copy(advanced = state.advanced + (tool.id to value.coerceIn(-1f, 1f)))
    else -> state
  }

  /**
   * Removes every trace of [tool] from [state]: its intensity in the store it lives in AND the
   * colour/style it may have written (a reset that leaves the ARGB behind keeps the effect
   * alive on the GPU even though the slider reads 0).
   */
  fun remove(state: RetouchState, faceKey: String, tool: RetouchToolSpec): RetouchState {
    val fs = state.faceState(faceKey)
    val updated: RetouchFaceState = when (tool.category) {
      RetouchCategory.SKIN -> fs.copy(skin = fs.skin - tool.id)
      RetouchCategory.FACE -> fs.copy(face = fs.face - tool.id)
      RetouchCategory.EYES_LIPS ->
        fs.copy(eyes = fs.eyes - tool.id, lips = fs.lips - tool.id, colors = fs.colors - tool.id)
      RetouchCategory.MAKEUP -> fs.copy(
        makeup = fs.makeup.copy(
          intensities = fs.makeup.intensities - tool.id,
          styles = fs.makeup.styles - tool.id,
          colors = fs.makeup.colors - tool.id,
        )
      )
      RetouchCategory.HAIR -> fs.copy(
        hair = fs.hair.copy(
          intensities = fs.hair.intensities - tool.id,
          // A hair COLOUR tool owns the hair ARGB; other hair tools must not clear it.
          colorArgb = if (tool.needsColor) null else fs.hair.colorArgb,
        )
      )
      RetouchCategory.BODY -> fs.copy(body = fs.body - tool.id)
      RetouchCategory.RELIGHTING ->
        fs.copy(lighting = fs.lighting.copy(intensities = fs.lighting.intensities - tool.id))
      RetouchCategory.CLEANUP, RetouchCategory.ADVANCED -> return removeClipLevel(state, tool)
    }
    return state.withFaceState(faceKey, updated)
  }

  /** Clip-level half of [remove] (cleanup intensities, advanced values, master). */
  fun removeClipLevel(state: RetouchState, tool: RetouchToolSpec): RetouchState = when (tool.category) {
    RetouchCategory.CLEANUP ->
      state.copy(cleanup = state.cleanup.copy(intensities = state.cleanup.intensities - tool.id))
    RetouchCategory.ADVANCED ->
      if (tool.id == RetouchSliderMapping.MASTER_ID) state.copy(masterIntensity = 1f)
      else state.copy(advanced = state.advanced - tool.id)
    else -> state
  }
}
