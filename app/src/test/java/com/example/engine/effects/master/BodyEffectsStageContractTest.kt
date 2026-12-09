package com.example.engine.effects.master

import com.example.engine.effects.BodyPose
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the rendering CONTRACTS between the registry and the GPU/canvas stages that cannot be
 * checked inside those stages at run time.
 *
 * The most important one: [BodyMaskFxStage] passes `params.mode.ordinal` straight into the
 * shader as `uMode` and the fragment program dispatches with `if (uMode == n)` branches whose
 * ORDER is the documented mode table. Reordering or inserting a [BodyMaskMode] constant
 * silently renders a DIFFERENT effect under every preset name (no compile error, no log). The
 * only guard is this test: the ordinal table is the shader's ABI.
 */
class BodyEffectsStageContractTest {

  @Test
  fun maskModeOrdinalsMatchTheShaderUModeTable() {
    // The order MUST match the FS mode table in BodyMaskFxStage:
    //  0 SILHOUETTE, 1 NEON_OUTLINE, 2 GLOW, 3 PIXELATE, 4 BLUR, 5 SPOTLIGHT,
    //  6 GHOST_DOUBLE, 7 HAND_DRAWN, 8 ELECTRIC_BORDER, 9 ELECTRIC_BURN, 10 FLASH_GLASSING
    val expected = listOf(
      BodyMaskMode.SILHOUETTE,
      BodyMaskMode.NEON_OUTLINE,
      BodyMaskMode.GLOW,
      BodyMaskMode.PIXELATE,
      BodyMaskMode.BLUR,
      BodyMaskMode.SPOTLIGHT,
      BodyMaskMode.GHOST_DOUBLE,
      BodyMaskMode.HAND_DRAWN,
      BodyMaskMode.ELECTRIC_BORDER,
      BodyMaskMode.ELECTRIC_BURN,
      BodyMaskMode.FLASH_GLASSING,
    )
    expected.forEachIndexed { index, mode ->
      assertEquals(
        "BodyMaskMode.${mode.name} must stay at uMode $index — BodyMaskFxStage dispatches the shader branch by ordinal",
        index, mode.ordinal
      )
    }
    assertEquals("The shader documents exactly 11 modes; a new mode needs a new branch + a new row here", expected.size, BodyMaskMode.entries.size)
  }

  @Test
  fun everyRegisteredMaskPresetMapsToExactlyOneShaderMode() {
    val registered = MasterEffectRegistry.bodyEffects.mapNotNull { it.maskMode }
    assertTrue("Every active mask preset must resolve a shader mode", registered.size >= 5)
    // A shader mode consumed by two presets renders the same visual under different names.
    assertEquals(registered.size, registered.distinct().size)
    MasterEffectRegistry.bodyEffects.filter { it.maskMode != null }.forEach { def ->
      val mode = MasterEffectRegistry.maskModeForType(def.effectType!!)
      assertEquals("maskModeForType(${def.effectType}) must round-trip to ${def.maskMode}", def.maskMode, mode)
    }
  }

  @Test
  fun everyRegisteredPosePresetMapsToExactlyOneCanvasDrawing() {
    val registered = MasterEffectRegistry.bodyEffects.mapNotNull { it.poseOverlay }
    assertTrue("Every active pose preset must resolve a canvas drawing", registered.size >= 5)
    assertEquals(registered.size, registered.distinct().size)
    MasterEffectRegistry.bodyEffects.filter { it.poseOverlay != null }.forEach { def ->
      val kind = MasterEffectRegistry.poseOverlayForType(def.effectType!!)
      assertEquals("poseOverlayForType(${def.effectType}) must round-trip to ${def.poseOverlay}", def.poseOverlay, kind)
    }
  }

  /**
   * The trail anchor feeds trails/particles/streamers. A cropped body (close-up) must still
   * produce a trail: wrists -> nose -> torso centre, never null when any of those exists.
   */
  @Test
  fun trailAnchorPrefersWristsThenNoseThenTorsoCentre() {
    val v = { x: Float, y: Float -> com.ahstudio.face.core.Vec2(x, y) }
    fun emptyPose() = BodyPose(
      leftShoulder = null, rightShoulder = null,
      leftHip = null, rightHip = null,
      leftKnee = null, rightKnee = null,
      leftAnkle = null, rightAnkle = null,
    )
    val full = emptyPose().copy(
      leftShoulder = v(0.3f, 0.3f), rightShoulder = v(0.7f, 0.3f),
      leftHip = v(0.35f, 0.7f), rightHip = v(0.65f, 0.7f),
      leftWrist = v(0.1f, 0.5f), rightWrist = v(0.9f, 0.5f),
      nose = v(0.5f, 0.1f),
    )
    val wrists = BodyPoseOverlaySpec.trailAnchor(full)!!
    assertEquals(0.5f, wrists.x, 1e-4f)
    assertEquals(0.5f, wrists.y, 1e-4f)

    val noseOnly = full.copy(leftWrist = null, rightWrist = null)
    assertEquals(v(0.5f, 0.1f), BodyPoseOverlaySpec.trailAnchor(noseOnly))

    val torsoOnly = full.copy(leftWrist = null, rightWrist = null, nose = null)
    val torso = BodyPoseOverlaySpec.trailAnchor(torsoOnly)!!
    assertEquals(0.5f, torso.x, 1e-4f)
    assertEquals(0.3f, torso.y, 1e-4f)

    assertNull(BodyPoseOverlaySpec.trailAnchor(emptyPose()))
  }
}
