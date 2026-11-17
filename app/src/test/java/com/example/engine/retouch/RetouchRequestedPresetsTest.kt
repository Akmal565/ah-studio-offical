package com.example.engine.retouch

import com.example.engine.retouch.core.RetouchCatalog
import com.example.engine.retouch.core.RetouchPresets
import com.example.engine.retouch.body.BodyRetouchEngine
import com.example.engine.effects.BodyPose
import com.ahstudio.face.core.Vec2
import com.example.engine.retouch.eyes.EyeLipRetouchEngine
import com.example.engine.retouch.lighting.PortraitLightingEngine
import com.example.engine.retouch.makeup.MakeupEngine
import com.example.engine.retouch.mesh.RetouchFaceMesh
import com.example.engine.retouch.state.RetouchLightingState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RetouchRequestedPresetsTest {
  private val mesh = RetouchFaceMesh(
    faceKey = "face_1", meshTrackId = 1L,
    vertices = floatArrayOf(0.35f, 0.3f, 0f, 0.65f, 0.3f, 0f, 0.5f, 0.7f, 0f),
    regionIds = IntArray(3), triangles = IntArray(0),
    bounds = floatArrayOf(0.35f, 0.3f, 0.65f, 0.7f),
    confidence = 1f, timestampUs = 0L, isApproximate = false,
  )

  @Test
  fun everyRequestedNamedToolHasARealPresetConfiguration() {
    // TOOL presets: named cards of the tool gallery - locked against the catalog + preset table
    // (their single rendering path: RetouchPresets.configFor -> per-tool state -> shared pass).
    val requestedTools = listOf(
      "natural_eye", "natural_makeup", "warm_light", "cool_light", "bright_face", "portrait_light",
    )
    for (id in requestedTools) {
      assertNotNull("$id is missing from the UI catalog", RetouchCatalog.toolOf(id))
      assertNotNull("$id has no actual preset values", RetouchPresets.configFor(id))
    }
    // SKIN LOOKS: a SEPARATE single-source gallery (SkinLookPresets -> SkinPlan -> SKIN_FS).
    // They deliberately do NOT live in RetouchCatalog: registering a look as a catalog preset
    // would create a second rendering path for the same visual (the "no duplicate skin engine"
    // rule), so the look registry - and a real resolved SkinPlan - is the contract they lock.
    val requestedLooks = listOf(
      "natural", "smooth", "soft", "fair", "warm", "golden", "rosy", "bright", "fresh",
      "clear", "matte", "glow", "porcelain", "beauty", "professional", "radiance", "tone_correction",
    )
    for (id in requestedLooks) {
      val look = com.example.engine.retouch.skin.SkinLookPresets.byId(id)
      assertNotNull("$id is missing from the skin-look registry", look)
      val fs = com.example.engine.retouch.skin.SkinLookPresets
        .applyPreset(com.example.engine.retouch.state.RetouchFaceState(), id)
      assertNotNull(
        "$id does not resolve to a renderable skin plan",
        com.example.engine.retouch.skin.SkinRetouchEngine.buildForFace(fs, -1),
      )
    }
  }

  @Test
  fun naturalEyePresetBuildsLocalizedBeautyPlan() {
    val value = RetouchPresets.configFor("natural_eye")!!.values.getValue("natural_eye")
    val (plan, _) = EyeLipRetouchEngine.build(mesh, mapOf("natural_eye" to value), emptyMap(), null)
    assertNotNull(plan)
    assertTrue(plan!!.eyeBrighten > 0f)
    assertTrue(plan.eyeSharpen > 0f)
    assertTrue(plan.irisEnhance > 0f)
    assertTrue(plan.eyeWhiteCorrect > 0f)
  }

  @Test
  fun naturalMakeupProducesThreeSemanticLayersAndIntensityControlsThem() {
    val colors = RetouchPresets.configFor("natural_makeup")!!.colors
    val half = MakeupEngine.build(emptyMap(), colors, mapOf("natural_makeup" to 0.5f), -1)!!
    val full = MakeupEngine.build(emptyMap(), colors, mapOf("natural_makeup" to 1f), -1)!!
    assertEquals(3, half.layers.size)
    assertEquals(listOf(7, MakeupEngine.CH_CHEEK_SUPPORT, 2), half.layers.map { it.maskChannel })
    assertEquals(0.5f, half.layers.first().opacity / full.layers.first().opacity, 1e-6f)
    assertNotEquals(half.layers.first().r, half.layers.last().r)
  }

  @Test
  fun warmCoolAndPortraitLightingPresetsHaveDifferentRealLightPlans() {
    fun plan(id: String) = PortraitLightingEngine.build(
      RetouchPresets.configFor(id)!!.values,
      RetouchLightingState(intensities = RetouchPresets.configFor(id)!!.values),
    )!!
    val warm = plan("warm_light")
    val cool = plan("cool_light")
    val portrait = plan("portrait_light")
    assertTrue(warm.intensity > 0f && cool.intensity > 0f && portrait.intensity > 0f)
    assertTrue("warm look applies positive illumination tint", warm.temperature > 0f)
    assertTrue("cool look applies negative illumination tint", cool.temperature < 0f)
    assertNotEquals(warm.lightDirZ, cool.lightDirZ)
    assertNotEquals(portrait.softness, warm.softness)
  }

  @Test
  fun heightAdjustmentUsesTrackedKneesAndAnklesAndSkipsWithoutPose() {
    val strength = RetouchPresets.configFor("height_adjust")!!.values.getValue("height_adjust")
    val withoutPose = BodyRetouchEngine.build(mapOf("height_adjust" to strength), null)
    assertTrue("height adjustment must not invent screen-space joints", withoutPose.extraOps.isEmpty())

    val pose = BodyPose(
      leftShoulder = Vec2(0.42f, 0.30f), rightShoulder = Vec2(0.58f, 0.30f),
      leftHip = Vec2(0.44f, 0.55f), rightHip = Vec2(0.56f, 0.55f),
      leftKnee = Vec2(0.45f, 0.74f), rightKnee = Vec2(0.55f, 0.74f),
      leftAnkle = Vec2(0.45f, 0.94f), rightAnkle = Vec2(0.55f, 0.94f), confidence = 0.9f,
    )
    val withPose = BodyRetouchEngine.build(mapOf("height_adjust" to strength), pose)
    assertEquals("two tracked legs each receive knee + ankle pulls", 4, withPose.extraOps.size)
    assertTrue(withPose.extraOps.all { it.strength > 0f })
  }

  @Test
  fun brightFacePresetUsesBothLocalExposureAndFill() {
    val values = RetouchPresets.configFor("bright_face")!!.values
    val plan = PortraitLightingEngine.build(values, RetouchLightingState(intensities = values))!!
    assertTrue(plan.faceExposure > 0f)
    assertTrue(plan.fillLight > 0f)
  }
}
