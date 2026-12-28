package com.example.engine.composition

import com.example.domain.model.EffectClip
import com.example.domain.model.EffectType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The universal effect-targeting rule (8-agent Effects Engine audit): frame-wide passes draw
 * only untargeted (project-wide) and active-main-clip effects; a layer-targeted effect renders
 * on ITS layer only. Every renderer consumer (GPU compositor, canvas fallback, timeline
 * evaluator) goes through this object, so one test pins the rule for all of them.
 */
class EffectTargetScopingTest {

  private fun effect(id: String, target: String?, type: EffectType = EffectType.GLITCH) =
    ComposedEffect(
      clip = EffectClip(id = id, effectType = type, targetClipId = target),
      effectType = type,
      intensity = 0.8f,
      timeInEffectMs = 0L,
      progress = 0f
    )

  @Test
  fun compositeWideKeepsUntargetedAndMainEffectsOnly() {
    val effects = listOf(
      effect("adj", target = null),
      effect("main_fx", target = "v1"),
      effect("ov_fx", target = "ov1"),
      effect("ov_fx2", target = "ov2")
    )
    val scoped = EffectTargetScoping.compositeWide(effects, activeClipId = "v1")
    assertEquals(listOf("adj", "main_fx"), scoped.map { it.clip.id })
  }

  @Test
  fun compositeWideWithNoActiveMainClipKeepsOnlyAdjustmentLayers() {
    val effects = listOf(
      effect("adj", target = null),
      effect("main_fx", target = "v1")
    )
    val scoped = EffectTargetScoping.compositeWide(effects, activeClipId = null)
    assertEquals(listOf("adj"), scoped.map { it.clip.id })
  }

  @Test
  fun targetedAtReturnsOnlyThatLayerEffects() {
    val effects = listOf(
      effect("adj", target = null),
      effect("main_fx", target = "v1"),
      effect("ov_fx", target = "ov1")
    )
    val scoped = EffectTargetScoping.targetedAt(effects, "ov1")
    assertEquals(listOf("ov_fx"), scoped.map { it.clip.id })
    assertTrue(
      "adjustment layers must never be duplicated onto a layer pass",
      EffectTargetScoping.targetedAt(effects, "ov1").none { it.clip.targetClipId == null }
    )
    assertTrue(
      "main-targeted effects stay in the composite-wide set",
      EffectTargetScoping.targetedAt(effects, "ov1").none { it.clip.targetClipId == "v1" }
    )
  }

  @Test
  fun targetedAtForTheMainClipDoesNotDoubleApplyUntargetedEffects() {
    // The main clip can also be a NAMED target (it is activeClip AND the target): the composite
    // set keeps the effect, and the per-layer set must not add the untargeted ones again.
    val effects = listOf(effect("adj", target = null), effect("main_fx", target = "v1"))
    assertEquals(listOf("adj", "main_fx"), EffectTargetScoping.compositeWide(effects, "v1").map { it.clip.id })
    assertEquals(listOf("main_fx"), EffectTargetScoping.targetedAt(effects, "v1").map { it.clip.id })
  }
}
