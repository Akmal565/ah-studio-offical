package com.example.engine.effects.master

/**
 * Preview-only bridge between the Effects panel and the preview compositor for the Video / Photo
 * GPU effect presets (the same contract [BodyEffectsDraftRegistry] has for Body Effects).
 *
 * Tapping a Video/Photo effect card puts a draft here; [com.example.engine.preview.PreviewCompositor]
 * merges the draft into the evaluated frame as a synthetic [com.example.domain.model.EffectClip] so
 * the REAL effect pipeline (post-process shaders, procedural overlays, motion transforms) renders it
 * on the current video frame - the exact code path a committed effect rides. The timeline is never
 * touched before the checkmark commits through [EffectsEngine].
 *
 * Drafts NEVER reach export: the merge only happens inside the preview compositor (blocking == true
 * consumers, i.e. the export pipeline, ask this registry through [draftFor] and always get null),
 * so an export always renders committed effects only.
 */
data class VideoEffectsDraft(
  val clipId: String,
  val definition: MasterEffectDefinition,
  val intensity: Float,
  /** ARGB tint for colour-capable effects; null = the definition's default colour. */
  val colorArgb: Long? = null,
  /** Per-preset adjustment values (spec order); empty = definition defaults. */
  val params: List<Float> = emptyList(),
)

object VideoEffectsDraftRegistry {
  @Volatile private var draft: VideoEffectsDraft? = null

  @Volatile var onDraftChanged: (() -> Unit)? = null

  fun set(d: VideoEffectsDraft) {
    draft = d
    onDraftChanged?.invoke()
  }

  /** The draft for [clipId], or null. [blocking] = true (export / deterministic paths) never sees a draft. */
  fun draftFor(clipId: String?, blocking: Boolean): VideoEffectsDraft? {
    if (blocking || clipId == null) return null
    val d = draft ?: return null
    return d.takeIf { it.clipId == clipId && !it.definition.isRouteOnly }
  }

  fun clear() {
    if (draft == null) return
    draft = null
    onDraftChanged?.invoke()
  }

  /** True while any draft exists (drives the compositor-activation gate in the playback engine). */
  val isActive: Boolean get() = draft != null

  /** The clip the active draft targets, or null (used by the panel to cancel only its own draft). */
  val activeClipId: String? get() = draft?.clipId
}
