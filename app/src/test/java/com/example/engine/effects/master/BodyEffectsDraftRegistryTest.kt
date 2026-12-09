package com.example.engine.effects.master

import com.example.engine.effects.BodyReshapeParams
import com.example.engine.effects.BodyWarpRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class BodyEffectsDraftRegistryTest {
  @After fun cleanup() {
    BodyEffectsDraftRegistry.clear()
    BodyWarpRegistry.clear()
  }

  @Test fun noneSuppressesOnlyItsClipAndNeverExport() {
    val definition = MasterEffectRegistry.findById("body_glowing_double")!!
    BodyEffectsDraftRegistry.set(BodyEffectsDraft("clip", definition, 0.8f))
    assertNotNull(BodyEffectsDraftRegistry.draftFor("clip", false))
    BodyEffectsDraftRegistry.suppress("clip")
    assertTrue(BodyEffectsDraftRegistry.isActive)
    assertTrue(BodyEffectsDraftRegistry.suppressesFor("clip", false))
    assertTrue(BodyEffectsDraftRegistry.replacesFor("clip", false))
    assertFalse(BodyEffectsDraftRegistry.suppressesFor("other", false))
    assertFalse(BodyEffectsDraftRegistry.suppressesFor("clip", true))
    assertFalse(BodyEffectsDraftRegistry.replacesFor("clip", true))
    assertNull(BodyEffectsDraftRegistry.draftFor("clip", false))
    BodyEffectsDraftRegistry.clear()
    assertFalse(BodyEffectsDraftRegistry.isActive)
  }

  @Test fun eyesUseDetectedEyeLandmarksInsteadOfFullBodyCoverage() {
    val eye = com.ahstudio.face.core.Vec2(0.4f, 0.3f)
    val closeUp = com.example.engine.effects.BodyPose(
      leftShoulder = null, rightShoulder = null, leftHip = null, rightHip = null,
      leftKnee = null, rightKnee = null, leftAnkle = null, rightAnkle = null,
      confidence = 0f, leftEye = eye,
    )
    assertEquals(0f, BodyPoseOverlaySpec.confidenceGate(BodyPoseOverlayKind.FLAME_EYES, closeUp)!!, 0f)
    assertEquals(0f, BodyPoseOverlaySpec.confidenceGate(BodyPoseOverlayKind.LIGHTNING_EYES, closeUp)!!, 0f)
    assertNull(BodyPoseOverlaySpec.confidenceGate(BodyPoseOverlayKind.FLAME_EYES, closeUp.copy(leftEye = null)))
    assertNull(BodyPoseOverlaySpec.confidenceGate(BodyPoseOverlayKind.STRUCK, closeUp))
  }

  @Test fun reshapeDraftDoesNotOverrideCommittedExportState() {
    val committed = BodyReshapeParams(waist = 0.4f)
    val draft = BodyReshapeParams(waist = 0.8f)
    BodyWarpRegistry.update(mapOf("clip" to committed))
    BodyWarpRegistry.updateDraft("clip", draft)
    assertEquals(draft, BodyWarpRegistry.paramsFor("clip"))
    assertEquals(committed, BodyWarpRegistry.paramsFor("clip", includeDraft = false))
    val zero = BodyReshapeParams()
    BodyWarpRegistry.updateDraft("clip", zero)
    assertEquals(zero, BodyWarpRegistry.paramsFor("clip"))
  }
}
