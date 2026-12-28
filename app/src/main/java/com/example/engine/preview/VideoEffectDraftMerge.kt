package com.example.engine.preview

import com.example.domain.model.EffectClip
import com.example.engine.composition.ComposedEffect
import com.example.engine.composition.ComposedFrame
import com.example.engine.effects.master.MasterEffectCategory
import com.example.engine.effects.master.MasterEffectRegistry
import com.example.engine.effects.master.VideoEffectsDraft

/**
 * Merges the Effects panel's UNCOMMITTED Video/Photo effect draft into an evaluated frame as a
 * synthetic [EffectClip], so the REAL effect pipeline (post-process shaders, procedural
 * overlays, motion transforms) renders the tap-preview - the exact code path a committed effect
 * rides. Pure and injectable so the merge rule is unit-testable without a GL context; the
 * preview compositor supplies the real [com.example.engine.effects.master.VideoEffectsDraftRegistry]
 * lookups and the export pipeline never calls this at all (drafts never reach export).
 *
 * UNIVERSAL TARGETS (8-agent audit): the draft resolves against EVERY visible media layer - the
 * active main clip AND each visible overlay. The Effects panel legitimately targets a selected
 * overlay, but the merge used to look the draft up with the MAIN clip's id only, so an overlay
 * draft (video or image) never merged, the tap-preview silently showed nothing, and None never
 * restored the committed effect.
 *
 * Scope of the replacement per candidate:
 *  - MAIN clip: historic behaviour, unchanged - a main draft replaces every same-category effect
 *    currently in the frame.
 *  - Overlay clip: replaces only the same-category effects TARGETED at that overlay, so None /
 *    a different preset on an overlay can never hide the main picture's own effect.
 */
object VideoEffectDraftMerge {

  fun merge(
    frame: ComposedFrame,
    /** The panel's draft for a clip id, or null. Mirrors VideoEffectsDraftRegistry.draftFor. */
    draftFor: (String) -> VideoEffectsDraft?,
    /** The category currently suppressed (None tap-preview) for a clip id, or null. */
    suppressedFor: (String) -> MasterEffectCategory?
  ): ComposedFrame {
    val candidates = buildList {
      frame.activeClip?.let { add(it) }
      frame.activeOverlays.forEach { add(it.clip) }
    }
    if (candidates.isEmpty()) return frame
    var effects = frame.activeEffects
    var changed = false
    for (clip in candidates) {
      val isMainClip = clip.id == frame.activeClip?.id
      // None TAP-PREVIEW suppression (Video/Photo): while the panel's None card is active, the
      // COMMITTED same-category effect stops rendering in the preview so the user sees the
      // ORIGINAL media immediately - not "nothing happened" until the checkmark commits.
      val suppressed = suppressedFor(clip.id)
      if (suppressed != null) {
        val kept = effects.filterNot {
          MasterEffectRegistry.categoryForType(it.effectType) == suppressed &&
            (isMainClip || it.clip.targetClipId == clip.id)
        }
        if (kept.size != effects.size) {
          effects = kept
          changed = true
        }
        continue
      }
      val draft = draftFor(clip.id) ?: continue
      val effectType = draft.definition.effectType ?: continue
      // The clip id suffix keeps the synthetic id unique when two different layers draft the
      // same preset (the id also feeds cache keys, e.g. the procedural texture cache).
      val synthetic = EffectClip(
        id = "draft_${draft.definition.id}_${clip.id}",
        effectType = effectType,
        timelineStartMs = clip.timelineStartMs,
        durationMs = clip.durationMs.coerceAtLeast(1L),
        intensity = draft.intensity.coerceIn(0f, 1f),
        customName = draft.definition.displayName,
        effectCategory = draft.definition.category.name,
        targetClipId = clip.id,
        colorArgb = draft.colorArgb
      )
      val relTime = (frame.timelinePosMs - clip.timelineStartMs).coerceAtLeast(0L)
      val draftEffect = ComposedEffect(
        clip = synthetic,
        effectType = effectType,
        intensity = draft.intensity.coerceIn(0f, 1f),
        timeInEffectMs = relTime,
        progress = (relTime.toFloat() / clip.durationMs.coerceAtLeast(1L)).coerceIn(0f, 1f)
      )
      // The draft REPLACES the same-category committed effect while previewing (the panel tapped
      // a different preset than the committed one), exactly like the body draft does for masks.
      val kept = effects.filterNot {
        it.clip.id != synthetic.id &&
          MasterEffectRegistry.categoryForType(it.effectType) == draft.definition.category &&
          (isMainClip || it.clip.targetClipId == clip.id)
      }
      effects = kept + draftEffect
      changed = true
    }
    return if (changed) frame.copy(activeEffects = effects) else frame
  }
}
