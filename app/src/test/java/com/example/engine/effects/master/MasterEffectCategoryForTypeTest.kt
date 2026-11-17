package com.example.engine.effects.master

import com.example.domain.model.EffectType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Pins [MasterEffectRegistry.categoryForType] — the lookup the preview compositor's tap-preview
 * merge uses to decide which COMMITTED effects an uncommitted draft replaces while previewing
 * ("tap a different preset than the committed one"). A mis-mapped category would make the draft
 * wipe (or keep) the wrong category's effect during preview, or leak the draft into another
 * category's rendering. The active catalogue is 29 Video + 18 Photo + 10 Body + 1 AI presets.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MasterEffectCategoryForTypeTest {

  @Test
  fun `every registered preset maps back to its own category`() {
    // The AI preset carries no EffectType (it is a cutout mode, not an EffectClip effect) — the
    // lookup only classifies EffectClip-driven presets.
    for (def in MasterEffectRegistry.videoEffects) {
      assertEquals("video preset ${def.id}", MasterEffectCategory.VIDEO, MasterEffectRegistry.categoryForType(def.effectType!!))
    }
    for (def in MasterEffectRegistry.photoEffects) {
      assertEquals("photo preset ${def.id}", MasterEffectCategory.PHOTO, MasterEffectRegistry.categoryForType(def.effectType!!))
    }
    for (def in MasterEffectRegistry.bodyEffects) {
      assertEquals("body preset ${def.id}", MasterEffectCategory.BODY, MasterEffectRegistry.categoryForType(def.effectType!!))
    }
    assertNull("the AI preset has no EffectType to classify", MasterEffectRegistry.aiEffects.single().effectType)
  }

  @Test
  fun `catalogue size is the full active preset set`() {
    assertEquals(30, MasterEffectRegistry.videoEffects.size)
    assertEquals(18, MasterEffectRegistry.photoEffects.size)
    assertEquals(10, MasterEffectRegistry.bodyEffects.size)
    assertEquals(1, MasterEffectRegistry.aiEffects.size)
  }

  @Test
  fun `no effect type is registered in two categories`() {
    val all = MasterEffectRegistry.videoEffects.mapNotNull { it.effectType } +
      MasterEffectRegistry.photoEffects.mapNotNull { it.effectType } +
      MasterEffectRegistry.bodyEffects.mapNotNull { it.effectType } +
      MasterEffectRegistry.aiEffects.mapNotNull { it.effectType }
    assertEquals(all.size, all.distinct().size)
  }

  @Test
  fun `removed legacy body types are NOT mapped (the sweep keeps them out of the active catalog)`() {
    for (legacy in MasterEffectRegistry.legacyBodyEffectTypes) {
      assertNull("legacy type ${legacy.name} must stay unregistered", MasterEffectRegistry.categoryForType(legacy))
    }
  }

  @Test
  fun `a body draft replaces committed body effects and nothing else (the merge filter's contract)`() {
    // The compositor merge keeps active effects whose category differs from the draft's.
    val bodyDraftCategory = MasterEffectCategory.BODY
    val committed = listOf(
      MasterEffectRegistry.videoEffects.first(),  // GLITCH
      MasterEffectRegistry.photoEffects.first(),  // POLAROID_VINTAGE
      MasterEffectRegistry.bodyEffects.first(),   // a body preset
    )
    val kept = committed.filterNot {
      MasterEffectRegistry.categoryForType(it.effectType!!) == bodyDraftCategory
    }
    assertEquals(2, kept.size)
    assertTrue(kept.any { it.effectType == EffectType.GLITCH })
    assertTrue(kept.any { it.effectType == EffectType.POLAROID_VINTAGE })
  }
}
