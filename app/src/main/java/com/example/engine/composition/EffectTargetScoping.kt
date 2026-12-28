package com.example.engine.composition

import com.example.domain.model.EffectClip

/**
 * The universal effect-targeting rule (8-agent Effects Engine audit).
 *
 * An [EffectClip] renders on the layer(s) its [EffectClip.targetClipId] names. Frame-wide passes
 * draw only the effects aimed at the whole composite:
 *  - [compositeWide] - project-wide adjustment layers (no target) plus the ACTIVE MAIN clip's own
 *    effects. Main-clip effects keep their historic composite-level behaviour (they repaint the
 *    composed frame exactly as they always did), so no existing main-track look changes.
 *  - [targetedAt] - the effects aimed ONLY at one layer (an overlay video, an overlay image, or
 *    the main clip when it is the named target). These must never bleed onto other layers.
 *
 * Every consumer of [ComposedFrame.activeEffects] that scopes effects by target goes through this
 * object, so the preview GPU compositor, the canvas fallback compositor and the timeline
 * evaluator cannot drift apart (preview/export parity by construction).
 *
 * Pure Kotlin (domain models + composition types only) so the JVM test harness can execute it.
 */
object EffectTargetScoping {

  /**
   * Effects aimed at the WHOLE composite: no target (project-wide adjustment layer) or the
   * active main clip's own effects. With a null [activeClipId] (timeline gap) only the
   * untargeted effects remain.
   */
  fun compositeWide(
    activeEffects: List<ComposedEffect>,
    activeClipId: String?
  ): List<ComposedEffect> =
    activeEffects.filter {
      it.clip.targetClipId == null || it.clip.targetClipId == activeClipId
    }

  /** Effects aimed ONLY at the layer of [clipId] - never the frame-wide set, never other layers. */
  fun targetedAt(
    activeEffects: List<ComposedEffect>,
    clipId: String
  ): List<ComposedEffect> =
    activeEffects.filter { it.clip.targetClipId == clipId }
}
