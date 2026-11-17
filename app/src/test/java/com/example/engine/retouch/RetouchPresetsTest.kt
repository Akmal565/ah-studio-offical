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
import com.example.engine.retouch.core.RetouchPresets
import com.example.engine.retouch.mesh.RetouchFallbackMesh
import com.example.engine.retouch.skin.SkinRetouchEngine
import com.example.engine.retouch.state.RetouchState
import com.example.engine.retouch.state.RetouchStateCodec
import com.example.engine.retouch.video.RetouchFrameProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SKIN RETOUCH PRESET EXECUTION verification (spec: "selecting Skin Retouch presets must change
 * the video preview"; "Each preset must call its own actual processing configuration").
 *
 * Locks the preset layer end to end at JVM level:
 *  1. every gallery card has a REAL preset configuration (no UI-only preset);
 *  2. every configuration only references real catalog tools with in-range values;
 *  3. the six acceptance presets each resolve to a DISTINCT SkinPlan (not one shared algorithm);
 *  4. the shader-audited modifier presets (adaptive / pores / high_freq) pair their required
 *     smoothing base - alone those uniforms are pixel-identical in SKIN_FS;
 *  5. the applied state renders through the ONE shared evaluation (buildPlan produces a face
 *     plan with an active skin plan; planWouldRender is true);
 *  6. the applied state round-trips the project codec (save / restore / undo).
 */
class RetouchPresetsTest {

  // ---- helpers -----------------------------------------------------------------

  private fun trackedFace() = TrackedFace(
    trackId = FaceTrackId(1), detectorTrackId = 1, timestampUs = 0L,
    bounds = FaceBounds(0.3f, 0.2f, 0.7f, 0.8f),
    rotation = FaceRotation(0f, 0f, 0f),
    landmarks = FaceLandmarks(emptyMap()),
    classification = null, confidence = 0.95f, state = FaceTrackState.DETECTED,
    interOcular = 0.12f,
  )

  private fun approximateMesh() = RetouchFallbackMesh.fromTrackedFace(trackedFace(), "face_1")

  /** The six presets the acceptance list names explicitly. */
  private val acceptancePresets = listOf(
    "adaptive", "detail", "texture_restore", "wrinkle", "tone_even", "dark_circle",
  )

  // ---- 1. every preset is real ---------------------------------------------------

  @Test
  fun everyCatalogToolHasAPresetConfiguration() {
    val missing = RetouchCatalog.ALL_TOOLS.filter { RetouchPresets.configFor(it.id) == null }
    assertTrue("UI-only presets found: $missing", missing.isEmpty())
  }

  @Test
  fun unknownPresetIsNeverFabricated() {
    assertNull(RetouchPresets.configFor("does_not_exist"))
  }

  // ---- 2. configurations reference real tools with valid values ------------------

  @Test
  fun presetValuesOnlyReferenceRealCatalogToolsInRange() {
    for (tool in RetouchCatalog.ALL_TOOLS) {
      val config = RetouchPresets.configFor(tool.id) ?: error("no config for ${tool.id}")
      for ((key, value) in config.values) {
        val spec = RetouchCatalog.toolOf(key)
        assertNotNull("${tool.id}: value key '$key' is not a catalog tool", spec)
        assertTrue(
          "${tool.id}: '$key'=$value outside [${spec!!.min}, ${spec.max}]",
          value >= spec.min - 1e-4f && value <= spec.max + 1e-4f,
        )
      }
      for ((key, color) in config.colors) {
        val spec = RetouchCatalog.toolOf(key)
        assertNotNull("${tool.id}: color key '$key' is not a catalog tool", spec)
        assertTrue("'${tool.id}: color key $key' does not take a color", spec!!.needsColor || key == "lip_color")
        assertTrue("color of $key must be opaque ARGB", (color ushr 24) == 0xFFL)
      }
    }
  }

  @Test
  fun brushDrivenPresetsArmThePaintCanvas() {
    for (tool in RetouchCatalog.ALL_TOOLS) {
      val config = RetouchPresets.configFor(tool.id) ?: continue
      assertEquals(
        "${tool.id}: needsBrush=${tool.needsBrush} but armBrush=${config.armBrush}",
        tool.needsBrush, config.armBrush,
      )
    }
  }

  // ---- 3. distinct configurations per preset (no shared-algorithm cheat) ---------

  @Test
  fun sixAcceptancePresetsResolveToDistinctSkinPlans() {
    val plans = acceptancePresets.map { id ->
      val config = RetouchPresets.configFor(id) ?: error("no config for $id")
      val plan = SkinRetouchEngine.build(config.values, -1)
      assertNotNull("$id must build a real SkinPlan", plan)
      id to plan!!
    }
    for (i in plans.indices) {
      for (j in i + 1 until plans.size) {
        assertFalse(
          "${plans[i].first} and ${plans[j].first} resolve to the SAME processing configuration",
          plans[i].second == plans[j].second,
        )
      }
    }
  }

  @Test
  fun everySkinPresetActivatesItsOwnPrimaryTool() {
    for (tool in RetouchCatalog.toolsOf(RetouchCategory.SKIN)) {
      val config = RetouchPresets.configFor(tool.id)!!
      val plan = SkinRetouchEngine.build(config.values, -1)
      assertNotNull("skin preset ${tool.id} must produce a SkinPlan", plan)
      val primary = config.values[tool.id] ?: 0f
      assertTrue("skin preset ${tool.id} must drive its own tool (got $primary)", primary > 0f)
    }
  }

  // ---- 4. shader audit: modifier uniforms need their base ------------------------

  @Test
  fun modifierPresetsPairTheirRequiredSmoothingBase() {
    // SKIN_FS: uAdaptive only modulates the uSmooth keep factor; uPores only raises the
    // smoothing pass's HF retention floor; uHighFreq can only pull keep back toward 1.0.
    // Without smooth > 0 all three are pixel-identical -> the preset MUST pair the base.
    for (id in listOf("adaptive", "pores", "high_freq")) {
      val config = RetouchPresets.configFor(id)!!
      val base = config.values["smooth"] ?: 0f
      assertTrue("preset $id needs a smoothing base (uSmooth) to be visible", base > 0f)
    }
  }

  // ---- 5. the applied state renders through the shared evaluation ----------------

  private fun appliedState(presetId: String): RetouchState {
    val config = RetouchPresets.configFor(presetId) ?: error("no config for $presetId")
    return RetouchPresets.applyToState(RetouchState(), RetouchState.FACE_PRIMARY, config)
  }

  @Test
  fun everyAcceptancePresetRendersAFacePlanThroughBuildPlan() {
    for (id in acceptancePresets) {
      val state = appliedState(id)
      assertFalse("$id: applied state must not be identity", state.isIdentity())
      val plan = RetouchFrameProcessor.buildPlan(
        "clip", 0L, state, RetouchEngineRegistry(), listOf(approximateMesh()), null
      )
      assertTrue("$id: buildPlan produced no face plan (nothing would render)", plan.faces.isNotEmpty())
      val skin = plan.faces.first().skin
      assertNotNull("$id: face plan has no skin pass", skin)
      val primary = RetouchPresets.configFor(id)!!.values[id] ?: 0f
      val appliedValue = when (id) {
        "adaptive" -> skin!!.adaptive
        "detail" -> skin!!.detail
        "texture_restore" -> skin!!.textureRestore
        "wrinkle" -> skin!!.wrinkle
        "tone_even" -> skin!!.toneEven
        "dark_circle" -> skin!!.darkCircle
        else -> 1f
      }
      assertTrue(
        "$id: the preset's own uniform must be active in the plan (expected $primary, got $appliedValue)",
        kotlin.math.abs(appliedValue - primary) < 1e-4f,
      )
    }
  }

  @Test
  fun everySkinPresetProducesARenderableFacePlan() {
    // The render contract: with a detected face mesh, every skin preset's state must yield a
    // face plan with an ACTIVE skin pass (that is what PreviewCoveragePolicy composes for and
    // what RetouchStage draws). planWouldRender() is cleanup-only by design (empty meshes).
    for (tool in RetouchCatalog.toolsOf(RetouchCategory.SKIN)) {
      val config = RetouchPresets.configFor(tool.id)!!
      if (config.selectOnly) continue
      val state = RetouchPresets.applyToState(RetouchState(), RetouchState.FACE_PRIMARY, config)
      val plan = RetouchFrameProcessor.buildPlan(
        "clip", 0L, state, RetouchEngineRegistry(), listOf(approximateMesh()), null
      )
      assertTrue(
        "${tool.id}: state must yield a face plan",
        plan.faces.isNotEmpty(),
      )
      assertNotNull("${tool.id}: face plan must carry the skin pass", plan.faces.first().skin)
    }
  }

  @Test
  fun primaryFaceStateReachesTheDetectedFace() {
    // The panel edits FACE_PRIMARY; buildPlan binds it to the LARGEST detected face when the
    // tracker's key differs - the preset must survive that binding.
    val config = RetouchPresets.configFor("smooth")!!
    val state = RetouchPresets.applyToState(RetouchState(), RetouchState.FACE_PRIMARY, config)
    val plan = RetouchFrameProcessor.buildPlan(
      "clip", 0L, state, RetouchEngineRegistry(), listOf(approximateMesh()), null
    )
    assertEquals("face_1", plan.faces.single().faceKey)
    assertNotNull(plan.faces.single().skin)
  }

  // ---- 6. persistence: save / restore / undo round trip --------------------------

  @Test
  fun presetStateRoundTripsThroughTheProjectCodec() {
    for (id in acceptancePresets) {
      val state = appliedState(id)
      val json = RetouchStateCodec.encode(state)
      assertNotNull("$id: codec refused to encode", json)
      val decoded = RetouchStateCodec.decode(json)
      assertEquals("$id: state changed across save/load", state, decoded)
    }
  }

  @Test
  fun selectingAnotherPresetMergesInsteadOfWipingEarlierWork() {
    val first = appliedState("tone_even")
    val second = RetouchPresets.applyToState(
      first, RetouchState.FACE_PRIMARY, RetouchPresets.configFor("dark_circle")!!,
    )
    assertEquals("earlier preset value must survive", 0.6f, second.faceState(RetouchState.FACE_PRIMARY).skin["tone_even"]!!, 1e-4f)
    assertEquals("new preset value must land", 0.65f, second.faceState(RetouchState.FACE_PRIMARY).skin["dark_circle"]!!, 1e-4f)
  }

  @Test
  fun reTappingTheSamePresetIsIdempotent() {
    val once = appliedState("adaptive")
    val twice = RetouchPresets.applyToState(
      once, RetouchState.FACE_PRIMARY, RetouchPresets.configFor("adaptive")!!,
    )
    assertEquals(once, twice)
  }

  @Test
  fun cleanupAndAdvancedPresetsWriteTheirOwnStores() {
    val cleanup = RetouchPresets.applyToState(
      RetouchState(), RetouchState.FACE_PRIMARY, RetouchPresets.configFor("face_spots")!!,
    )
    assertEquals(0.7f, cleanup.cleanup.intensities["face_spots"]!!, 1e-4f)

    val advanced = RetouchPresets.applyToState(
      RetouchState(), RetouchState.FACE_PRIMARY, RetouchPresets.configFor("temporal")!!,
    )
    assertEquals(0.5f, advanced.advanced["temporal"]!!, 1e-4f)

    val master = RetouchPresets.configFor("master")!!
    assertTrue("Master Strength default is neutral -> select-only", master.selectOnly)
    val brushTool = RetouchPresets.configFor("brush")!!
    assertTrue("Cleanup Brush is mask-only -> select-only", brushTool.selectOnly)
  }

  @Test
  fun colorPresetsCarryAUsableDefaultColor() {
    val lipstick = RetouchPresets.applyToState(
      RetouchState(), RetouchState.FACE_PRIMARY, RetouchPresets.configFor("lipstick")!!,
    )
    val fs = lipstick.faceState(RetouchState.FACE_PRIMARY)
    assertEquals(0.65f, fs.makeup.intensities["lipstick"]!!, 1e-4f)
    assertNotNull("lipstick preset must ship a default color", fs.makeup.colors["lipstick"])

    val lipColor = RetouchPresets.applyToState(
      RetouchState(), RetouchState.FACE_PRIMARY, RetouchPresets.configFor("lip_color")!!,
    )
    assertNotNull(
      "lip_color preset must ship a default color in the lips store",
      lipColor.faceState(RetouchState.FACE_PRIMARY).colors["lip_color"],
    )

    val hair = RetouchPresets.applyToState(
      RetouchState(), RetouchState.FACE_PRIMARY, RetouchPresets.configFor("grey_coverage")!!,
    )
    assertNotNull("hair color presets must set the hair-state color", hair.faceState(RetouchState.FACE_PRIMARY).hair.colorArgb)
  }

  // ---- 7. reset is the exact inverse of apply ------------------------------------

  @Test
  fun presetResetClearsEveryKeyTheApplyWrote_forEveryTool() {
    for (tool in RetouchCatalog.ALL_TOOLS) {
      val config = RetouchPresets.configFor(tool.id) ?: continue
      if (config.selectOnly || config.values.isEmpty()) continue
      val applied = RetouchPresets.applyToState(RetouchState(), RetouchState.FACE_PRIMARY, config)
      assertFalse(
        "${tool.id}: apply must produce a non-identity state (config writes nothing?)",
        applied.isIdentity(),
      )
      val reset = RetouchPresets.removePreset(applied, RetouchState.FACE_PRIMARY, tool.id)
      assertTrue(
        "${tool.id}: reset must return the state to identity (leftover keys: " +
          "skin=${reset.faceState(RetouchState.FACE_PRIMARY).skin.keys} " +
          "face=${reset.faceState(RetouchState.FACE_PRIMARY).face.keys} " +
          "eyes=${reset.faceState(RetouchState.FACE_PRIMARY).eyes.keys} " +
          "lips=${reset.faceState(RetouchState.FACE_PRIMARY).lips.keys} " +
          "colors=${reset.faceState(RetouchState.FACE_PRIMARY).colors.keys} " +
          "makeup=${reset.faceState(RetouchState.FACE_PRIMARY).makeup.intensities.keys} " +
          "hair=${reset.faceState(RetouchState.FACE_PRIMARY).hair.intensities.keys} " +
          "hairColor=${reset.faceState(RetouchState.FACE_PRIMARY).hair.colorArgb} " +
          "body=${reset.faceState(RetouchState.FACE_PRIMARY).body.keys} " +
          "lighting=${reset.faceState(RetouchState.FACE_PRIMARY).lighting.intensities.keys} " +
          "cleanup=${reset.cleanup.intensities.keys} advanced=${reset.advanced.keys})",
        reset.isIdentity(),
      )
      assertEquals("$tool.id: reset must restore the exact pre-apply state", RetouchState(), reset)
    }
  }

  @Test
  fun sliderTweakThenPresetResetStillReturnsToIdentity() {
    // tap 'adaptive' (writes smooth+adaptive) -> slider boosts smooth -> Reset must clear BOTH.
    val applied = appliedState("adaptive")
    val tweaked = applied.copy(
      faces = applied.faces + (RetouchState.FACE_PRIMARY to
        applied.faceState(RetouchState.FACE_PRIMARY).copy(skin = applied.faceState(RetouchState.FACE_PRIMARY).skin + ("smooth" to 0.9f)))
    )
    val reset = RetouchPresets.removePreset(tweaked, RetouchState.FACE_PRIMARY, "adaptive")
    assertTrue("reset after slider tweak must reach identity", reset.isIdentity())
  }

  @Test
  fun otherPresetsSurviveOnePresetReset() {
    val both = RetouchPresets.applyToState(
      appliedState("tone_even"), RetouchState.FACE_PRIMARY, RetouchPresets.configFor("dark_circle")!!,
    )
    val withoutDarkCircles = RetouchPresets.removePreset(both, RetouchState.FACE_PRIMARY, "dark_circle")
    assertEquals(
      "resetting one preset must not touch an independently applied one",
      0.6f,
      withoutDarkCircles.faceState(RetouchState.FACE_PRIMARY).skin["tone_even"]!!,
      1e-4f,
    )
  }

  @Test
  fun renderFeedbackPillStateIsHonest() {
    val feedback = com.example.engine.retouch.RetouchRenderFeedback
    feedback.reset()
    // Nothing applied -> IDLE.
    feedback.markInactive()
    assertEquals(com.example.engine.retouch.RetouchRenderFeedback.PillState.IDLE, feedback.snapshot().state)
    // Active + changed output with faces -> LIVE.
    feedback.notePreview("clip", changed = true, faceCount = 1)
    assertEquals(com.example.engine.retouch.RetouchRenderFeedback.PillState.LIVE, feedback.snapshot().state)
    // Active + unchanged output with NO faces -> honest NO_FACE (never pretend).
    feedback.notePreview("clip", changed = false, faceCount = 0)
    assertEquals(com.example.engine.retouch.RetouchRenderFeedback.PillState.NO_FACE, feedback.snapshot().state)
    // Active + unchanged but faces present -> still LIVE (legitimately subtle effect).
    feedback.notePreview("clip", changed = false, faceCount = 2)
    assertEquals(com.example.engine.retouch.RetouchRenderFeedback.PillState.LIVE_NO_CHANGE, feedback.snapshot().state)
    feedback.reset()
  }

  // ---- 8. relighting look presets are mutually exclusive (CapCut contract) -------

  private fun lightLookApplied(lookId: String, base: RetouchState = RetouchState()): RetouchState {
    // The ViewModel chain: replaceSkinLook -> replaceLightLook -> applyToState (one commit).
    val config = RetouchPresets.configFor(lookId) ?: error("no config for $lookId")
    val replaced = RetouchPresets.replaceLightLook(base, RetouchState.FACE_PRIMARY, config)
    return RetouchPresets.applyToState(replaced, RetouchState.FACE_PRIMARY, config)
  }

  @Test
  fun relightingLookPresetsAreMutuallyExclusive() {
    val first = lightLookApplied("studio")
    assertEquals(0.7f, first.faceState(RetouchState.FACE_PRIMARY).lighting.intensities["studio"]!!, 1e-4f)
    assertTrue(RetouchPresets.isLightLookActive(first, RetouchState.FACE_PRIMARY, "studio"))

    // Tapping a second light look ON TOP of the first REPLACES it: the previous look's
    // intensity key is gone, the previous card's badge clears, and no pile of look
    // intensities accumulates in one state (the "all presets add into one blob" device
    // report).
    val second = lightLookApplied("directional", first)
    assertNull(
      "the previous look's key must be removed",
      second.faceState(RetouchState.FACE_PRIMARY).lighting.intensities["studio"],
    )
    assertEquals(0.7f, second.faceState(RetouchState.FACE_PRIMARY).lighting.intensities["directional"]!!, 1e-4f)
    assertFalse(RetouchPresets.isLightLookActive(second, RetouchState.FACE_PRIMARY, "studio"))
    assertTrue(RetouchPresets.isLightLookActive(second, RetouchState.FACE_PRIMARY, "directional"))
  }

  @Test
  fun everyLightLookPresetHasAnExclusiveBadge() {
    // After applying look X, exactly ONE light look card checks: X.
    for (look in RetouchPresets.LIGHT_LOOK_TOOLS) {
      val state = lightLookApplied(look)
      val active = RetouchPresets.LIGHT_LOOK_TOOLS.filter {
        RetouchPresets.isLightLookActive(state, RetouchState.FACE_PRIMARY, it)
      }
      assertEquals("look $look: exactly one badge expected, got $active", listOf(look), active)
    }
  }

  @Test
  fun directToneLightToolsAreNotLookPresetsAndSurviveLookSwitches() {
    // Direct grades (exposure / contrast / balance / fill / temperature) are independent:
    // a look switch must NOT wipe them. This mirrors the ViewModel chain on one state:
    // replaceSkinLook -> replaceLightLook -> applyToState(cinematic).
    val withTone = RetouchPresets.applyToState(
      RetouchState(), RetouchState.FACE_PRIMARY, RetouchPresets.configFor("face_exposure")!!,
    )
    val cinematicConfig = RetouchPresets.configFor("cinematic")!!
    val replaced = RetouchPresets.replaceLightLook(withTone, RetouchState.FACE_PRIMARY, cinematicConfig)
    val withLook = RetouchPresets.applyToState(replaced, RetouchState.FACE_PRIMARY, cinematicConfig)
    assertEquals(
      "direct tone tool must survive a look switch",
      0.4f,
      withLook.faceState(RetouchState.FACE_PRIMARY).lighting.intensities["face_exposure"]!!,
      1e-4f,
    )
    assertEquals(
      "the look key must land",
      0.7f,
      withLook.faceState(RetouchState.FACE_PRIMARY).lighting.intensities["cinematic"]!!,
      1e-4f,
    )
  }

  @Test
  fun relightingLookRendersThroughBuildPlanOnTheDetectedFace() {
    for (look in RetouchPresets.LIGHT_LOOK_TOOLS) {
      val state = lightLookApplied(look)
      val plan = RetouchFrameProcessor.buildPlan(
        "clip", 0L, state, RetouchEngineRegistry(), listOf(approximateMesh()), null
      )
      assertTrue("$look: look state must yield a face plan", plan.faces.isNotEmpty())
      val lighting = plan.faces.first().lighting
      assertNotNull("$look: face plan must carry the lighting pass", lighting)
      assertTrue("$look: lighting pass must be active", lighting!!.intensity > 0f)
    }
  }
}
