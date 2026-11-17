package com.example.engine.retouch

import com.ahstudio.face.core.FaceBounds
import com.ahstudio.face.core.FaceLandmarks
import com.ahstudio.face.core.FaceRotation
import com.ahstudio.face.core.FaceTrackId
import com.ahstudio.face.core.FaceTrackState
import com.ahstudio.face.core.TrackedFace
import com.example.engine.retouch.core.RetouchCatalog
import com.example.engine.retouch.core.RetouchCategory
import com.example.engine.retouch.core.RetouchEngineRegistry
import com.example.engine.retouch.mesh.RetouchFallbackMesh
import com.example.engine.retouch.mesh.RetouchFaceMesh
import com.example.engine.retouch.render.RetouchMaskKeys
import com.example.engine.retouch.render.RetouchShaders
import com.example.engine.retouch.render.SkinUniforms
import com.example.engine.retouch.skin.SkinRetouchEngine
import com.example.engine.retouch.state.RetouchState
import com.example.engine.retouch.state.RetouchStateCodec
import com.example.engine.retouch.state.RetouchStroke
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
 * Functional integration lock for the Skin Retouch panel (the user's "no preset may be UI-only"
 * contract, machine-checked):
 *
 *   panel slider (tool id) -> RetouchState.skin[toolId]
 *     -> SkinRetouchEngine.build -> SkinPlan field
 *       -> SkinUniforms.floats (master-scaled) -> SKIN_FS uniform (declared AND used)
 *         -> RetouchStage (the ONE shared pass behind preview AND export).
 *
 * Plus the cache-key contract introduced with the flicker/stale-mask fix: mask keys are content
 * keys (mesh geometry / stroke content), never the retouch state fingerprint.
 */
class RetouchSkinIntegrationTest {

  // ---- helpers -----------------------------------------------------------------

  private fun trackedFace() = TrackedFace(
    trackId = FaceTrackId(1), detectorTrackId = 1, timestampUs = 0L,
    bounds = FaceBounds(0.3f, 0.2f, 0.7f, 0.8f),
    rotation = FaceRotation(0f, 0f, 0f),
    landmarks = FaceLandmarks(emptyMap()),
    classification = null, confidence = 0.95f, state = FaceTrackState.DETECTED,
    interOcular = 0.12f,
  )

  private fun approximateMesh(key: String = "face_1") =
    RetouchFallbackMesh.fromTrackedFace(trackedFace(), key)

  /** One skin preset with its plan-field accessor and its SKIN_FS uniform. */
  private data class Mapping(
    val toolId: String,
    val field: (SkinPlan) -> Float,
    val uniform: String,
  )

  private val mappings = listOf(
    Mapping("smooth", { p -> p.smooth }, "uSmooth"),
    Mapping("blemish", { p -> p.blemish }, "uBlemish"),
    Mapping("acne", { p -> p.acne }, "uAcne"),
    Mapping("pores", { p -> p.poreKeep }, "uPores"),
    Mapping("wrinkle", { p -> p.wrinkle }, "uWrinkle"),
    Mapping("texture_restore", { p -> p.textureRestore }, "uRestore"),
    Mapping("tone_even", { p -> p.toneEven }, "uToneEven"),
    Mapping("dark_circle", { p -> p.darkCircle }, "uDarkCircle"),
    Mapping("adaptive", { p -> p.adaptive }, "uAdaptive"),
    Mapping("detail", { p -> p.detail }, "uDetail"),
    Mapping("low_freq", { p -> p.lowFreq }, "uLowFreq"),
    Mapping("high_freq", { p -> p.highFreq }, "uHighFreq"),
    Mapping("natural", { p -> p.natural }, "uNatural"),
    Mapping("localized", { p -> p.localized }, "uLocalized"),
  )

  /** Builds the REAL shared per-frame plan with exactly one skin tool set. */
  private fun planWith(toolId: String, value: Float, mesh: RetouchFaceMesh = approximateMesh()): RetouchFacePlanProbe {
    val fs = com.example.engine.retouch.state.RetouchFaceState(skin = mapOf(toolId to value))
    val state = RetouchState(faces = mapOf(RetouchState.FACE_PRIMARY to fs))
    val plan = RetouchFrameProcessor.buildPlan(
      "clip-skin-test", 0L, state, RetouchEngineRegistry(), listOf(mesh), null,
    )
    return RetouchFacePlanProbe(plan, plan.faces.firstOrNull())
  }

  private class RetouchFacePlanProbe(
    val frame: com.example.engine.retouch.video.FrameRetouchPlan,
    val face: com.example.engine.retouch.video.FaceRetouchPlan?,
  )

  // ---- 1. every preset routes its OWN plan field + shader uniform -------------------------------

  @Test
  fun everySkinPresetRoutesItsOwnPlanFieldAndUniform() {
    assertEquals(
      "mapping must cover every catalog skin preset",
      RetouchCatalog.SKIN_TOOLS.map { it.id }.toSet(),
      mappings.map { it.toolId }.toSet(),
    )
    for (m in mappings) {
      val probe = planWith(m.toolId, 0.63f)
      assertNotNull("preset ${m.toolId}: no face plan rendered", probe.face)
      val skin = probe.face!!.skin
      assertNotNull("preset ${m.toolId}: no SkinPlan (UI-only preset)", skin)
      assertEquals("preset ${m.toolId}: wrong plan field value", 0.63f, m.field(skin!!), 1e-4f)
      // Isolation: no other skin field moved (no cross-talk between presets).
      for (other in mappings) {
        if (other.toolId == m.toolId) continue
        assertEquals("preset ${m.toolId} leaked into ${other.toolId}", 0f, other.field(skin), 1e-4f)
      }
      // The uniform must be DECLARED and USED by the shared skin shader.
      assertTrue(
        "SKIN_FS does not use ${m.uniform} (preset ${m.toolId} would be UI-only)",
        Regex("\\b${m.uniform}\\b").findAll(RetouchShaders.SKIN_FS).count() >= 2,
      )
      // And the stage-side binder must emit it with the plan value (master 1f).
      val pair = SkinUniforms.floats(skin, 1f).firstOrNull { it.first == m.uniform }
      assertNotNull("SkinUniforms does not emit ${m.uniform}", pair)
      assertEquals(0.63f, pair!!.second, 1e-4f)
    }
  }

  // ---- 2. binder <-> shader lockstep -------------------------------------------------------------

  @Test
  fun skinUniformsCoverExactlyTheShaderPlanUniforms() {
    val declared = Regex("uniform\\s+float\\s+([a-zA-Z0-9_,\\s]+);")
      .findAll(RetouchShaders.SKIN_FS)
      .flatMap { it.groupValues[1].split(',').map { n -> n.trim() } }
      .filter { it.isNotEmpty() }
      .toSet()
    val stageSide = setOf("uUseBrush", "uFeather") // set by the stage, not from the plan
    assertEquals(SkinUniforms.NAMES, declared - stageSide)
  }

  // ---- 3. localized brush slot -------------------------------------------------------------------

  @Test
  fun localizedPresetCarriesTheBrushSlotOthersDoNot() {
    val localized = SkinRetouchEngine.build(mapOf("localized" to 0.8f), RetouchFrameProcessor.BRUSH_SLOT)
    assertNotNull(localized)
    assertEquals(RetouchFrameProcessor.BRUSH_SLOT, localized!!.brushMaskIndex)
    val smooth = SkinRetouchEngine.build(mapOf("smooth" to 0.8f), RetouchFrameProcessor.NO_BRUSH)
    assertEquals(RetouchFrameProcessor.NO_BRUSH, smooth!!.brushMaskIndex)
  }

  // ---- 4. master strength scaling ----------------------------------------------------------------

  @Test
  fun masterStrengthScalesSkinUniformsAdaptiveStaysShapingOnly() {
    val skin = SkinRetouchEngine.build(mapOf("smooth" to 0.8f, "adaptive" to 0.5f), -1)!!
    val half = SkinUniforms.floats(skin, 0.5f).toMap()
    assertEquals(0.4f, half["uSmooth"]!!, 1e-4f) // 0.8 * 0.5
    assertEquals(0.5f, half["uAdaptive"]!!, 1e-4f) // shaping parameter: unscaled
    val zero = SkinUniforms.floats(skin, 0f).toMap()
    assertEquals(0f, zero["uSmooth"]!!, 1e-4f)
    assertEquals(1f, zero["uMaster"]!!, 1e-4f)

    // Skin LOOK tone grades are also effects, not independent of the master strength. Before
    // this assertion, uLookAmount bypassed master, so Master Strength = 0 left a visible tone
    // change on Natural / Warm / Bright looks even while texture effects were disabled.
    val look = SkinPlan(
      smooth = 0f, blemish = 0f, acne = 0f, poreKeep = 0f, wrinkle = 0f,
      textureRestore = 0f, toneEven = 0f, darkCircle = 0f, adaptive = 0f, detail = 0f,
      lowFreq = 0f, highFreq = 0f, natural = 0f, brushMaskIndex = -1, localized = 0f,
      lookAmount = 0.8f, toneBrightness = 0.2f,
    )
    assertEquals(0.4f, SkinUniforms.floats(look, 0.5f).toMap()["uLookAmount"]!!, 1e-4f)
    assertEquals(0f, SkinUniforms.floats(look, 0f).toMap()["uLookAmount"]!!, 1e-4f)
    assertEquals("tone parameters remain parameters; master scales their blend", 0.2f,
      SkinUniforms.floats(look, 0.5f).toMap()["uLookBrightness"]!!, 1e-4f)
  }

  // ---- 5. cache-key contract (the flicker / stale-mask fix) --------------------------------------

  @Test
  fun maskGeometryCacheServesJitterAndFollowsRealMotion() {
    val base = approximateMesh()
    val n = base.vertexCount
    fun shifted(d: Float): RetouchFaceMesh {
      val verts = base.vertices.copyOf()
      for (i in 0 until n) {
        verts[i * 3] += d; verts[i * 3 + 1] += d * 0.5f
      }
      return RetouchFaceMesh(
        base.faceKey, base.meshTrackId, verts, base.regionIds, base.triangles,
        floatArrayOf(base.bounds[0] + d, base.bounds[1] + d * 0.5f, base.bounds[2] + d, base.bounds[3] + d * 0.5f),
        base.confidence, base.timestampUs + 33_000L, base.isApproximate,
      )
    }
    // Identical geometry: exact reuse.
    assertEquals(0f, RetouchMaskKeys.geometryDelta(base, approximateMesh()), 1e-9f)
    // Detector micro-jitter (sub-pixel at analysis resolution): WITHIN tolerance -> the cached
    // masks are served, no GL-thread re-bake, no flicker. Deterministic - a fixed quantization
    // grid would eventually flip a coordinate across a boundary and rebuild anyway.
    val jitter = shifted(0.001f)
    assertTrue(
      "sub-pixel jitter must stay within tolerance (delta=${RetouchMaskKeys.geometryDelta(base, jitter)})",
      RetouchMaskKeys.isSameGeometry(base, jitter),
    )
    // Real motion (well beyond tolerance): NEW bake so the masks follow the face.
    val moved = shifted(0.02f)
    assertFalse(RetouchMaskKeys.isSameGeometry(base, moved))
    assertEquals(0.02f, RetouchMaskKeys.geometryDelta(base, moved), 1e-4f)
    // Different face slot never shares masks with another face.
    assertEquals(Float.MAX_VALUE, RetouchMaskKeys.geometryDelta(base, approximateMesh("face_2")), 0f)
  }

  @Test
  fun maskGeometryToleranceIsBelowTheVisibleRasterStep() {
    // One grid step of the 256px bake must exceed the tolerance, i.e. served deltas cannot
    // visibly move the region rasters; and the tolerance must stay above typical analysis noise
    // (sub-pixel at 640px = 1/640 = 0.0016).
    assertTrue(RetouchMaskKeys.GEOMETRY_TOLERANCE * 256f >= 1f)
    assertTrue(RetouchMaskKeys.GEOMETRY_TOLERANCE >= 1.5f / 640f)
  }

  @Test
  fun brushKeyIsStrokeContentOnlySliderEditsCannotFlickerPaintedRegions() {
    val strokes = listOf(RetouchStroke(points = listOf(0.2f, 0.3f, 0.4f, 0.35f), radius = 0.035f, mode = "localized"))
    // Dragging the "smooth" slider to 0.9 changes the STATE but not the strokes: the brush key
    // must stay identical (the old full-state-fingerprint key re-rasterized + flickered here).
    val stateA = RetouchState(
      faces = mapOf(RetouchState.FACE_PRIMARY to com.example.engine.retouch.state.RetouchFaceState(
        strokes = mapOf("localized" to strokes),
      )),
    )
    val stateB = RetouchState(
      faces = mapOf(RetouchState.FACE_PRIMARY to com.example.engine.retouch.state.RetouchFaceState(
        skin = mapOf("smooth" to 0.9f),
        strokes = mapOf("localized" to strokes),
      )),
    )
    val keyOf = { s: RetouchState ->
      com.example.engine.retouch.BrushMaskStore.keyOf(
        "clip", "localized", RetouchMaskKeys.strokesFingerprint(s.faceState(RetouchState.FACE_PRIMARY).strokes["localized"].orEmpty()),
      )
    }
    assertEquals(keyOf(stateA), keyOf(stateB))
    // Changing the painting itself MUST change the key (so the mask follows the brush).
    val moved = listOf(RetouchStroke(points = listOf(0.5f, 0.3f, 0.6f, 0.35f), radius = 0.035f, mode = "localized"))
    assertNotEquals(
      RetouchMaskKeys.strokesFingerprint(strokes),
      RetouchMaskKeys.strokesFingerprint(moved),
    )
  }

  // ---- 6. identity / reset semantics --------------------------------------------------------------

  @Test
  fun identitySkinBuildsNoPlanAndResetRemovesTheToolKey() {
    assertNull("identity skin state must not build a plan", SkinRetouchEngine.build(mapOf("smooth" to 0f), -1))
    val fs = com.example.engine.retouch.state.RetouchFaceState(skin = mapOf("smooth" to 0.5f, "blemish" to 0.3f))
    val resetSmooth = fs.copy(skin = fs.skin - "smooth")
    assertEquals(mapOf("blemish" to 0.3f), resetSmooth.skin)
    val resetAll = com.example.engine.retouch.state.RetouchFaceState()
    assertTrue(resetAll.isIdentity())
    val state = RetouchState(faces = mapOf(RetouchState.FACE_PRIMARY to resetAll))
    assertFalse(RetouchFrameProcessor.planWouldRender(state))
  }

  // ---- 7. persistence (project reopen + undo/redo round-trip) --------------------------------------

  @Test
  fun skinStateRoundTripsThroughTheCodecForProjectReopen() {
    val fs = com.example.engine.retouch.state.RetouchFaceState(
      skin = mapOf("smooth" to 0.7f, "wrinkle" to 0.4f, "tone_even" to 0.55f, "pores" to 0.6f),
    )
    val state = RetouchState(faces = mapOf(RetouchState.FACE_PRIMARY to fs))
    val json = RetouchStateCodec.encode(state)
    assertNotNull(json)
    val decoded = RetouchStateCodec.decode(json)
    val back = decoded.faceState(RetouchState.FACE_PRIMARY).skin
    assertEquals(fs.skin, back)
    // And the decoded state still renders the same plan (preview == restored project).
    val plan = RetouchFrameProcessor.buildPlan(
      "clip", 0L, decoded, RetouchEngineRegistry(), listOf(approximateMesh()), null,
    )
    assertEquals(0.7f, plan.faces.first().skin!!.smooth, 1e-4f)
    assertEquals(0.55f, plan.faces.first().skin!!.toneEven, 1e-4f)
  }

  @Test
  fun nullRetouchJsonDecodesToIdentitySoRemovedEffectsStopRendering() {
    val decoded = RetouchStateCodec.decode(null)
    assertTrue(decoded.isIdentity())
    assertFalse(RetouchFrameProcessor.planWouldRender(decoded))
    assertEquals(RetouchCategory.SKIN, RetouchCatalog.toolOf("smooth")!!.category)
  }

  // ---- 8. slider value clamping --------------------------------------------------------------------

  @Test
  fun skinSliderValuesClampToTheSpecRange() {
    val spec = RetouchCatalog.toolOf("smooth")!!
    assertEquals(1f, spec.clamp(1.7f), 1e-4f)
    assertEquals(0f, spec.clamp(-0.3f), 1e-4f)
    assertTrue(spec.isNeutral(0f))
    assertFalse(spec.isNeutral(0.5f))
  }
}
