package com.example.engine.effects.master

import com.example.domain.model.EffectType
import com.example.engine.composition.gpu.GpuCompositionRenderer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Verifies that the Master Effect registry contains ONLY effects with real processors:
 *
 *  - every GPU entry must pass the compositor's post-process gate AND map to a real shader
 *    constant (the -1 identity pass-through was the historic "effect invisible" bug class);
 *  - every canvas entry must be in the procedural overlay set that the compositor draws;
 *  - the registry itself must be internally consistent (unique ids, disjoint categories,
 *    honest media flags).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MasterEffectRegistryTest {

  @Test
  fun everyGpuEntryMapsToARealShaderAndPassesThePostProcessGate() {
    val gpuEntries = MasterEffectRegistry.videoEffects + MasterEffectRegistry.filmEffects +
      MasterEffectRegistry.motion3dEffects.filter {
        it.processor == EffectProcessorKind.GPU_SHADER_POST_PROCESS
      } +
      MasterEffectRegistry.photoEffects
      .filter { it.processor == EffectProcessorKind.GPU_SHADER_POST_PROCESS }
    assertTrue("registry must contain gpu entries", gpuEntries.isNotEmpty())
    for (def in gpuEntries) {
      assertNotNull("gpu entry ${def.id} needs an EffectType", def.effectType)
      val type = def.effectType!!
      assertTrue(
        "${def.id} (${type.name}) must pass isPostProcessShaderEffect",
        GpuCompositionRenderer.isPostProcessShaderEffect(type)
      )
      assertTrue(
        "${def.id} (${type.name}) must map to a real GPU shader constant, not the -1 identity pass-through",
        GpuCompositionRenderer.shaderConstantFor(type) != -1
      )
    }
  }

  @Test
  fun everyCanvasEntryIsInTheProceduralOverlaySet() {
    val canvasEntries = MasterEffectRegistry.photoEffects
      .filter { it.processor == EffectProcessorKind.CANVAS_PROCEDURAL_OVERLAY }
    assertTrue("registry must contain canvas entries", canvasEntries.isNotEmpty())
    for (def in canvasEntries) {
      assertNotNull("canvas entry ${def.id} needs an EffectType", def.effectType)
      val type = def.effectType!!
      assertTrue(
        "${def.id} (${type.name}) must be drawn by the procedural overlay stage",
        GpuCompositionRenderer.isProceduralOverlayEffect(type)
      )
    }
  }

  @Test
  fun idsAreUniqueAcrossTheWholeRegistry() {
    val all = MasterEffectRegistry.videoEffects + MasterEffectRegistry.filmEffects +
      MasterEffectRegistry.motion3dEffects + MasterEffectRegistry.bodyEffects +
      MasterEffectRegistry.photoEffects + MasterEffectRegistry.aiEffects
    assertEquals(all.size, all.map { it.id }.toSet().size)
    for (def in all) {
      assertTrue("id must be stable and non-blank: ${def.id}", def.id.isNotBlank())
      assertTrue("display name must be non-blank: ${def.id}", def.displayName.isNotBlank())
      assertTrue("description must be non-blank: ${def.id}", def.description.isNotBlank())
    }
  }

  @Test
  fun noEffectTypeIsRegisteredInTwoCategories() {
    val videoTypes = MasterEffectRegistry.videoEffects.mapNotNull { it.effectType }
    val filmTypes = MasterEffectRegistry.filmEffects.mapNotNull { it.effectType }
    val motionTypes = MasterEffectRegistry.motion3dEffects.mapNotNull { it.effectType }
    val photoTypes = MasterEffectRegistry.photoEffects.mapNotNull { it.effectType }
    assertTrue(videoTypes.toSet().intersect(photoTypes.toSet()).isEmpty())
    assertTrue(videoTypes.toSet().intersect(filmTypes.toSet()).isEmpty())
    assertTrue(filmTypes.toSet().intersect(photoTypes.toSet()).isEmpty())
    assertTrue(videoTypes.toSet().intersect(motionTypes.toSet()).isEmpty())
    assertTrue(filmTypes.toSet().intersect(motionTypes.toSet()).isEmpty())
    assertTrue(photoTypes.toSet().intersect(motionTypes.toSet()).isEmpty())
  }

  @Test
  fun noneIsProvidedByThePanelNotTheRegistry() {
    // The "None" card is always rendered first by the panel; it must never be a registry entry.
    assertNull(MasterEffectRegistry.findById("none"))
    assertFalse(
      MasterEffectRegistry.videoEffects.any { it.displayName.equals("None", ignoreCase = true) }
    )
  }

  @Test
  fun mediaFlagsAreHonest() {
    // Photo-category effects were verified on the image-texture path.
    MasterEffectRegistry.photoEffects.forEach { assertTrue("${it.id} must work on images", it.worksOnImage) }
    // Body effects run through BodyWarpStage / BodyMaskFxStage / BodyPoseCanvasStage — all verified
    // on video clips only.
    MasterEffectRegistry.bodyEffects.filter { !it.isRouteOnly }.forEach {
      assertTrue("${it.id} must be video-only until image warp is verified", it.worksOnVideo)
      assertFalse("${it.id} must not claim image support", it.worksOnImage)
      when (it.processor) {
        EffectProcessorKind.POSE_MESH_WARP ->
          assertNotNull("warp preset ${it.id} needs a body preset", it.bodyPreset)
        EffectProcessorKind.BODY_SEGMENTATION_FX -> {
          assertNotNull("mask effect ${it.id} needs an EffectType", it.effectType)
          assertNotNull("mask effect ${it.id} needs a mask mode", it.maskMode)
          assertNull("mask effect ${it.id} must not carry a reshape preset", it.bodyPreset)
        }
        EffectProcessorKind.POSE_CANVAS_OVERLAY -> {
          assertNotNull("pose overlay ${it.id} needs an EffectType", it.effectType)
          assertNotNull("pose overlay ${it.id} needs an overlay kind", it.poseOverlay)
          assertNull("pose overlay ${it.id} must not carry a reshape preset", it.bodyPreset)
        }
        else -> fail("body effect ${it.id} has an unexpected processor ${it.processor}")
      }
    }
    // The AI matting effect is verified on video and photo clips.
    MasterEffectRegistry.aiEffects.forEach { assertTrue(it.worksOnVideo && it.worksOnImage) }
  }

  @Test
  fun allTenNewBodyEffectsAreRegisteredWithRealProcessors() {
    val expected = listOf(
      "body_glowing_double" to EffectType.BODY_GLOWING_DOUBLE,
      "body_flame_eyes" to EffectType.BODY_FLAME_EYES,
      "body_butterfly_dreams" to EffectType.BODY_BUTTERFLY_DREAMS,
      "body_streamer_stroke" to EffectType.BODY_STREAMER_STROKE,
      "body_struck" to EffectType.BODY_STRUCK,
      "body_lightning_eyes" to EffectType.BODY_LIGHTNING_EYES,
      "body_hand_drawn" to EffectType.BODY_HAND_DRAWN,
      "body_electric_border" to EffectType.BODY_ELECTRIC_BORDER,
      "body_electric_burn" to EffectType.BODY_ELECTRIC_BURN,
      "body_flash_glassing" to EffectType.BODY_FLASH_GLASSING,
    )
    for ((id, type) in expected) {
      val def = MasterEffectRegistry.findById(id)
      assertNotNull("$id must be registered", def)
      assertEquals("$id must live in the BODY category", MasterEffectCategory.BODY, def!!.category)
      assertEquals("$id must carry EffectType $type", type, def.effectType)
      assertTrue(
        "$id must be executed by a dedicated body processor",
        def.processor == EffectProcessorKind.BODY_SEGMENTATION_FX || def.processor == EffectProcessorKind.POSE_CANVAS_OVERLAY
      )
    }
    // Exactly the 10 new presets — nothing from the removed legacy catalog may linger.
    assertEquals(expected.size, MasterEffectRegistry.bodyEffects.size)
  }

  @Test
  fun removedLegacyBodyPresetsAreNoLongerRegistered() {
    for (type in MasterEffectRegistry.legacyBodyEffectTypes) {
      val def = MasterEffectRegistry.bodyEffects.firstOrNull { it.effectType == type }
      assertNull("removed preset type $type must not be registered any more", def)
      assertNull("removed preset type $type must not resolve to a mask mode", MasterEffectRegistry.maskModeForType(type))
      assertNull("removed preset type $type must not resolve to a pose overlay", MasterEffectRegistry.poseOverlayForType(type))
    }
  }

  @Test
  fun newBodyEffectTypesNeverRouteThroughTheGenericEffectStages() {
    // The mask/pose body effects have dedicated stages. They must NOT be claimed by the generic
    // post-process shader gate (that maps to shaders that do not exist for them) and must NOT be
    // drawn by the legacy procedural canvas renderer (fixed-coordinate decorative path).
    val bodyTypes = MasterEffectRegistry.bodyEffects.mapNotNull { it.effectType }
    assertTrue(bodyTypes.isNotEmpty())
    for (type in bodyTypes) {
      assertFalse(
        "$type must not pass the generic post-process shader gate",
        GpuCompositionRenderer.isPostProcessShaderEffect(type)
      )
      assertFalse(
        "$type must not be drawn by the legacy procedural canvas renderer",
        GpuCompositionRenderer.isProceduralOverlayEffect(type)
      )
    }
    // Mask modes and pose kinds must be disjoint processor identities.
    MasterEffectRegistry.bodyEffects.filter { !it.isRouteOnly }.forEach {
      assertTrue(
        "${it.id} must define exactly one of maskMode / poseOverlay / bodyPreset",
        listOfNotNull(it.maskMode, it.poseOverlay, it.bodyPreset).size == 1
      )
    }
  }

  @Test
  fun searchFiltersByRealNameOrStableIdWithinTheActiveCategory() {
    assertEquals(MasterEffectRegistry.videoEffects, MasterEffectRegistry.search(MasterEffectCategory.VIDEO, ""))
    val byName = MasterEffectRegistry.search(MasterEffectCategory.VIDEO, "vhs")
    assertEquals(listOf("video_vhs"), byName.map { it.id })
    val byId = MasterEffectRegistry.search(MasterEffectCategory.VIDEO, "video_golden")
    assertEquals(listOf("video_golden_hour"), byId.map { it.id })
    val caseInsensitive = MasterEffectRegistry.search(MasterEffectCategory.PHOTO, "POLAROID")
    assertEquals(listOf("photo_polaroid"), caseInsensitive.map { it.id })
    assertTrue(MasterEffectRegistry.search(MasterEffectCategory.VIDEO, "quantum-xyz").isEmpty())
    // Search never crosses categories: "polaroid" only lives in PHOTO.
    assertTrue(MasterEffectRegistry.search(MasterEffectCategory.VIDEO, "polaroid").isEmpty())
  }

  @Test
  fun routeOnlyCardsNeverClaimTheirOwnRendering() {
    MasterEffectRegistry.bodyEffects.filter { it.isRouteOnly }.forEach {
      assertNull("route card ${it.id} must not carry an EffectType", it.effectType)
      assertNull("route card ${it.id} must not carry a preset", it.bodyPreset)
      assertNotNull("route card ${it.id} must state where it routes", it.routeLabel)
    }
  }

  @Test
  fun everyCategoryHasAtLeastTheHonestMinimum() {
    // The registry must never be filled with invented entries, but these categories do have
    // verified implementations and must expose them.
    assertTrue(MasterEffectRegistry.videoEffects.size >= 20)
    assertTrue(MasterEffectRegistry.photoEffects.size >= 10)
    assertEquals("the ACTIVE Body Effects set is exactly the 10 new presets", 10, MasterEffectRegistry.bodyEffects.size)
    assertEquals(1, MasterEffectRegistry.aiEffects.size)
    assertEquals("ai_bg_remove", MasterEffectRegistry.aiEffects.single().id)
  }

  @Test
  fun unknownIdsAreHandledWithoutCrashing() {
    assertNull(MasterEffectRegistry.findById("does_not_exist"))
    assertNull(definitionTypeOrNull("does_not_exist"))
  }

  private fun definitionTypeOrNull(id: String): EffectType? = MasterEffectRegistry.findById(id)?.effectType
}
