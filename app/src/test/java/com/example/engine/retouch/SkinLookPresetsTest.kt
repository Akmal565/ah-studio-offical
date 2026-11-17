package com.example.engine.retouch

import com.ahstudio.face.core.FaceBounds
import com.ahstudio.face.core.FaceLandmarks
import com.ahstudio.face.core.FaceRotation
import com.ahstudio.face.core.FaceTrackId
import com.ahstudio.face.core.FaceTrackState
import com.ahstudio.face.core.TrackedFace
import com.example.engine.retouch.core.RetouchEngineRegistry
import com.example.engine.retouch.mesh.RetouchFallbackMesh
import com.example.engine.retouch.mesh.RetouchFaceMesh
import com.example.engine.retouch.render.RetouchShaders
import com.example.engine.retouch.render.SkinUniforms
import com.example.engine.retouch.skin.SkinLookPresets
import com.example.engine.retouch.skin.SkinRetouchEngine
import com.example.engine.retouch.state.RetouchFaceState
import com.example.engine.retouch.state.RetouchState
import com.example.engine.retouch.state.RetouchStateCodec
import com.example.engine.retouch.video.RetouchFrameProcessor
import com.example.engine.retouch.video.SkinPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Functional locks for all supported real skin looks and their TEN adjustments.
 *
 * The chain under test is the production one:  panel tap / slider
 *   -> RetouchFaceState.skinLook + skinAdjust
 *     -> SkinLookPresets (recipe + overrides)
 *       -> SkinRetouchEngine.buildForFace -> SkinPlan
 *         -> SkinUniforms.floats -> SKIN_FS uniforms
 *           -> RetouchFrameProcessor.buildPlan (the ONE evaluation used by preview AND export).
 *
 * A preset that only highlighted a card, or a slider that wrote state nothing reads, fails here.
 */
class SkinLookPresetsTest {

  // ---- fixtures -------------------------------------------------------------------------

  private fun trackedFace(id: Long = 1L, left: Float = 0.30f) = TrackedFace(
    trackId = FaceTrackId(id), detectorTrackId = id.toInt(), timestampUs = 0L,
    bounds = FaceBounds(left, 0.20f, left + 0.40f, 0.80f),
    rotation = FaceRotation(0f, 0f, 0f),
    landmarks = FaceLandmarks(emptyMap()),
    classification = null, confidence = 0.95f, state = FaceTrackState.DETECTED,
    interOcular = 0.12f,
  )

  private fun mesh(key: String = "face_1", id: Long = 1L, left: Float = 0.30f): RetouchFaceMesh =
    RetouchFallbackMesh.fromTrackedFace(trackedFace(id, left), key)

  private fun faceWith(presetId: String, vararg adjust: Pair<String, Float>) =
    SkinLookPresets.applyPreset(RetouchFaceState(), presetId)
      .let { f -> adjust.fold(f) { acc, (k, v) -> SkinLookPresets.setAdjustment(acc, k, v) } }

  private fun planOf(face: RetouchFaceState): SkinPlan? =
    SkinRetouchEngine.buildForFace(face, RetouchFrameProcessor.NO_BRUSH)

  private fun uniformsOf(face: RetouchFaceState): Map<String, Float> {
    val plan = planOf(face)
    assertNotNull("preset ${face.skinLook} produced NO skin plan - it could never render", plan)
    return SkinUniforms.floats(plan!!, 1f).toMap()
  }

  // ---- 1. requested and backward-compatible presets exist in panel order ----------------------

  @Test
  fun allRequestedSkinLooksExistInPanelOrder() {
    assertEquals(
      listOf(
        "natural", "smooth", "soft", "fair", "warm", "golden", "rosy", "bright", "fresh",
        "clear", "matte", "glow", "porcelain", "beauty", "professional", "radiance", "tone_correction",
      ),
      SkinLookPresets.IDS,
    )
    assertEquals(
      listOf(
        "Natural Skin", "Smooth Skin", "Soft Skin", "Fair Skin", "Warm Skin",
        "Golden Skin", "Rosy Skin", "Bright Skin", "Fresh Skin", "Clear Skin", "Matte Skin",
        "Glow Skin", "Porcelain Skin", "Beauty Skin", "Professional Skin", "Radiance",
        "Skin Tone Correction",
      ),
      SkinLookPresets.ALL.map { it.label },
    )
    for (preset in SkinLookPresets.ALL) {
      assertNotNull("byId(${preset.id}) must resolve", SkinLookPresets.byId(preset.id))
    }
    assertNull("unknown ids never resolve", SkinLookPresets.byId("no_such_skin_look"))
  }

  // ---- 2. every preset is a DIFFERENT real effect ------------------------------------------------

  @Test
  fun everyPresetProducesADistinctRenderedConfiguration() {
    val signatures = HashMap<String, List<Float>>()
    for (preset in SkinLookPresets.ALL) {
      val plan = planOf(faceWith(preset.id))
      assertNotNull("preset ${preset.id} produced no plan", plan)
      val signature = listOf(
        plan!!.smooth, plan.blemish, plan.toneEven, plan.detail, plan.lookAmount,
        plan.toneBrightness, plan.toneExposure, plan.toneContrast, plan.toneSaturation,
        plan.toneWarmth, plan.toneTemperature, plan.toneTint, plan.toneSkinTone,
      )
      signatures[preset.id] = signature
    }
    val ids = signatures.keys.toList()
    for (i in ids.indices) {
      for (j in ids.indices) {
        if (i >= j) continue
        assertNotEquals(
          "presets ${ids[i]} and ${ids[j]} render the SAME configuration - one of them is fake",
          signatures[ids[i]], signatures[ids[j]],
        )
      }
    }
    // Every preset must actually change something: a non-zero texture or tone term.
    for ((id, sig) in signatures) {
      assertTrue("preset $id has an all-zero plan", sig.any { it != 0f })
    }
  }

  // ---- 3. intensity 0 = original, intensity 1 = configured effect --------------------------------

  @Test
  fun intensityZeroProducesNoSkinPassSoThePixelsAreOriginal() {
    for (preset in SkinLookPresets.ALL) {
      val face = faceWith(preset.id, SkinLookPresets.ADJ_INTENSITY to 0f)
      assertNull(
        "preset ${preset.id} at intensity 0 still built a skin plan - the pass would touch pixels",
        planOf(face),
      )
      // ... and the clip-level plan has no face pass either, i.e. an exact pass-through.
      val state = RetouchState(faces = mapOf(RetouchState.FACE_PRIMARY to face))
      val plan = RetouchFrameProcessor.buildPlan(
        "clip", 0L, state, RetouchEngineRegistry(), listOf(mesh()), null,
      )
      assertTrue("intensity 0 must render nothing, got ${plan.faces.size} face plan(s)", plan.faces.isEmpty())
      assertEquals("lookAmount at intensity 0", 0f,
        SkinLookPresets.resolve(preset, mapOf(SkinLookPresets.ADJ_INTENSITY to 0f)).intensity, 1e-6f)
    }
  }

  @Test
  fun intensityFullMatchesTheConfiguredRecipe() {
    for (preset in SkinLookPresets.ALL) {
      val face = faceWith(preset.id, SkinLookPresets.ADJ_INTENSITY to 1f)
      val plan = planOf(face)!!
      assertEquals("${preset.id} smoothness", preset.smoothness, plan.smooth, 1e-4f)
      assertEquals("${preset.id} blemish", preset.blemish, plan.blemish, 1e-4f)
      assertEquals("${preset.id} toneEven", preset.toneEven, plan.toneEven, 1e-4f)
      assertEquals("${preset.id} lookAmount", 1f, plan.lookAmount, 1e-4f)
      assertEquals("${preset.id} brightness", preset.brightness, plan.toneBrightness, 1e-4f)
      assertEquals("${preset.id} exposure", preset.exposure, plan.toneExposure, 1e-4f)
      assertEquals("${preset.id} contrast", preset.contrast, plan.toneContrast, 1e-4f)
      assertEquals("${preset.id} saturation", preset.saturation, plan.toneSaturation, 1e-4f)
      assertEquals("${preset.id} warmth", preset.warmth, plan.toneWarmth, 1e-4f)
      assertEquals("${preset.id} tint", preset.tint, plan.toneTint, 1e-4f)
      assertEquals("${preset.id} skin tone", preset.skinTone, plan.toneSkinTone, 1e-4f)
    }
  }

  @Test
  fun intensityScalesTextureAndCrossFadesTheToneGrade() {
    val preset = SkinLookPresets.byId("natural")!!
    val half = planOf(faceWith("natural", SkinLookPresets.ADJ_INTENSITY to 0.5f))!!
    assertEquals("texture halves with intensity", preset.smoothness * 0.5f, half.smooth, 1e-4f)
    assertEquals("the grade cross-fade halves", 0.5f, half.lookAmount, 1e-4f)
    // Tone parameters stay ABSOLUTE: uLookAmount is what makes the response monotonic.
    assertEquals(preset.warmth, half.toneWarmth, 1e-4f)
    // Monotonic brightness order across the whole intensity sweep.
    var previousSmooth = -1f
    var previousGrade = -1f
    for (step in 0..10) {
      val amount = step / 10f
      val plan = SkinRetouchEngine.buildForFace(
        faceWith("natural", SkinLookPresets.ADJ_INTENSITY to amount),
        RetouchFrameProcessor.NO_BRUSH,
      )
      val smooth = plan?.smooth ?: 0f
      val grade = plan?.lookAmount ?: 0f
      assertTrue("texture response must not decrease (step=$amount)", smooth >= previousSmooth - 1e-5f)
      assertTrue("grade cross-fade must not decrease (step=$amount)", grade >= previousGrade - 1e-5f)
      previousSmooth = smooth
      previousGrade = grade
    }
  }

  // ---- 4. every adjustment moves the real render ------------------------------------------------

  @Test
  fun everyAdjustmentChangesTheRenderedUniformsOfTheSelectedPreset() {
    for (preset in SkinLookPresets.ALL) {
      val base = uniformsOf(faceWith(preset.id))
      for (key in SkinLookPresets.ADJUSTMENT_KEYS) {
        val signed = key in SkinLookPresets.SIGNED_ADJUSTMENTS
        val moved = if (signed) -0.85f else 0.95f // away from every configured default
        val changed = uniformsOf(faceWith(preset.id, key to moved))
        assertNotEquals(
          "${preset.id}: adjustment $key did not change ANY skin uniform - the slider is dead",
          base, changed,
        )
      }
    }
  }

  @Test
  fun adjustmentsAreClampedToTheirRanges() {
    val face = faceWith("golden")
    val over = SkinLookPresets.setAdjustment(face, SkinLookPresets.ADJ_EXPOSURE, 5f)
    assertEquals(1f, over.skinAdjust[SkinLookPresets.ADJ_EXPOSURE]!!, 1e-6f)
    val under = SkinLookPresets.setAdjustment(face, SkinLookPresets.ADJ_INTENSITY, -2f)
    assertEquals(0f, under.skinAdjust[SkinLookPresets.ADJ_INTENSITY]!!, 1e-6f)
    val bad = SkinLookPresets.setAdjustment(face, "not_a_control", 0.5f)
    assertEquals("unknown adjustment keys must not be stored", face, bad)
  }

  @Test
  fun adjustingWithoutAPresetChangesNothing() {
    val empty = RetouchFaceState()
    val after = SkinLookPresets.setAdjustment(empty, SkinLookPresets.ADJ_BRIGHTNESS, 0.5f)
    assertEquals("a slider must never write state that renders nothing", empty, after)
  }

  // ---- 5. single active preset, symmetric reset -----------------------------------------------

  @Test
  fun tappingASecondPresetReplacesTheFirstOne() {
    val first = faceWith("golden", SkinLookPresets.ADJ_WARMTH to 1f)
    assertEquals("golden", first.skinLook)
    val second = SkinLookPresets.applyPreset(first, "fair")
    assertEquals("fair", second.skinLook)
    assertTrue("the previous preset's overrides must not leak into the new one", second.skinAdjust.isEmpty())
    assertTrue("only the new preset badges", SkinLookPresets.isActive(second, "fair"))
    assertFalse(SkinLookPresets.isActive(second, "golden"))
    assertEquals("clear removes the look", null, SkinLookPresets.clearPreset(second).skinLook)
  }

  @Test
  fun intensityZeroUnbadgesButKeepsTheSelection() {
    val face = faceWith("rosy", SkinLookPresets.ADJ_INTENSITY to 0f)
    assertEquals("the selection is kept so the slider can be raised again", "rosy", face.skinLook)
    assertFalse("an intensity-0 preset is not 'applied'", SkinLookPresets.isActive(face, "rosy"))
  }

  // ---- 6. persistence / undo / export prewarm ------------------------------------------------

  @Test
  fun thePresetAndItsAdjustmentsSurviveAProjectRoundTrip() {
    val face = faceWith("golden", SkinLookPresets.ADJ_BRIGHTNESS to 0.42f, SkinLookPresets.ADJ_TINT to -0.3f)
    val state = RetouchState(faces = mapOf(RetouchState.FACE_PRIMARY to face))
    val json = RetouchStateCodec.encode(state)
    assertNotNull("a preset-only state must be persisted", json)
    val decoded = RetouchStateCodec.decode(json)
    assertEquals(face, decoded.faceState(RetouchState.FACE_PRIMARY))
    // ... and it renders the identical plan after the round trip.
    assertEquals(planOf(face), planOf(decoded.faceState(RetouchState.FACE_PRIMARY)))
    // The fingerprint must move when the preset changes, or cached plans/masks go stale.
    val other = state.withFaceState(
      RetouchState.FACE_PRIMARY,
      SkinLookPresets.applyPreset(face, "fresh"),
    )
    assertNotEquals(
      "state fingerprint ignores the skin look",
      RetouchStateCodec.fingerprint(state), RetouchStateCodec.fingerprint(other),
    )
    // Export prewarm: a preset-only clip still needs warmed face tracking.
    assertTrue(
      "a skin-look-only clip must still warm face tracking for export",
      RetouchStateCodec.requiresFaceTracking(json),
    )
  }

  // ---- 7. per-face, per-frame behavior -------------------------------------------------------

  @Test
  fun eachFaceKeepsItsOwnPresetAndBothRender() {
    val state = RetouchState(
      faces = mapOf(
        "face_1" to faceWith("golden"),
        "face_2" to faceWith("fair"),
      ),
    )
    val meshes = listOf(mesh("face_1", 1L, 0.10f), mesh("face_2", 2L, 0.55f))
    val plan = RetouchFrameProcessor.buildPlan("clip", 0L, state, RetouchEngineRegistry(), meshes, null)
    assertEquals("both faces must render", 2, plan.faces.size)
    val byFace = plan.faces.associateBy { it.faceKey }
    val golden = byFace["face_1"]?.skin
    val fair = byFace["face_2"]?.skin
    assertNotNull(golden); assertNotNull(fair)
    assertEquals(
      SkinLookPresets.byId("golden")!!.warmth, golden!!.toneWarmth, 1e-4f,
    )
    assertEquals(
      SkinLookPresets.byId("fair")!!.skinTone, fair!!.toneSkinTone, 1e-4f,
    )
    assertNotEquals("the two faces must not render the same look", golden.toneWarmth, fair.toneWarmth)
  }

  @Test
  fun thePresetStaysActiveOnEveryFrameOfTheSelectedClip() {
    val state = RetouchState(faces = mapOf(RetouchState.FACE_PRIMARY to faceWith("bright")))
    val geometry = mesh()
    for (t in 0..2000 step 100) {
      val plan = RetouchFrameProcessor.buildPlan(
        "clip", t.toLong(), state, RetouchEngineRegistry(), listOf(geometry), null,
      )
      assertEquals("frame at ${t}ms dropped the skin pass", 1, plan.faces.size)
      assertEquals("frame at ${t}ms lost the preset", "bright", state.faceState(RetouchState.FACE_PRIMARY).skinLook)
      assertNotNull(plan.faces.first().skin)
    }
  }

  // ---- 8. shader contract --------------------------------------------------------------------

  @Test
  fun everyLookUniformIsDeclaredAndUsedByTheSkinShader() {
    val plan = planOf(faceWith("golden"))!!
    val names = SkinUniforms.floats(plan, 1f).map { it.first }.toSet()
    val lookUniforms = listOf(
      "uLookAmount", "uLookBrightness", "uLookExposure", "uLookContrast",
      "uLookSaturation", "uLookWarmth", "uLookTemperature", "uLookTint", "uLookSkinTone",
    )
    for (u in lookUniforms) {
      assertTrue("SkinUniforms does not bind $u", u in names)
      val uses = Regex("\\b$u\\b").findAll(RetouchShaders.SKIN_FS).count()
      assertTrue("SKIN_FS never uses $u (declared-only uniform -> the control is dead)", uses >= 2)
    }
    // The grade must be INSIDE the skin mask: the helper takes the mask weight as its blend.
    assertTrue(
      "the skin-look grade must be blended by the skin mask, not applied frame-wide",
      RetouchShaders.SKIN_FS.contains("skinLookGrade(outColor, skin)"),
    )
    // Identity guard: no grade work at zero intensity.
    assertTrue(
      "the look grade must early-out at zero intensity",
      Regex("if \\(uLookAmount <= 0\\.001").containsMatchIn(RetouchShaders.SKIN_FS),
    )
  }

  @Test
  fun noPresetKeepsTheHistoricalPerToolPlanUntouched() {
    // Regression guard: the per-tool slider path must be byte-identical with the presets added.
    val legacy = SkinRetouchEngine.build(mapOf("smooth" to 0.6f, "dark_circle" to 0.4f), -1)!!
    val viaFace = SkinRetouchEngine.buildForFace(
      RetouchFaceState(skin = mapOf("smooth" to 0.6f, "dark_circle" to 0.4f)), -1,
    )
    assertEquals(legacy, viaFace)
    assertEquals(0f, viaFace!!.lookAmount, 1e-6f)
  }
}
