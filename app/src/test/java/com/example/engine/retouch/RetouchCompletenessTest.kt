package com.example.engine.retouch

import com.ahstudio.face.core.FaceBounds
import com.ahstudio.face.core.FaceLandmarks
import com.ahstudio.face.core.FaceRotation
import com.ahstudio.face.core.FaceTrackId
import com.ahstudio.face.core.FaceTrackState
import com.ahstudio.face.core.TrackedFace
import com.example.engine.effects.BodyPose
import com.example.engine.retouch.body.BodyRetouchEngine
import com.example.engine.retouch.cleanup.ObjectCleanupEngine
import com.example.engine.retouch.core.RetouchCatalog
import com.example.engine.retouch.core.RetouchCategory
import com.example.engine.retouch.core.RetouchConfig
import com.example.engine.retouch.core.RetouchEngineRegistry
import com.example.engine.retouch.core.RetouchPresets
import com.example.engine.retouch.eyes.EyeLipRetouchEngine
import com.example.engine.retouch.hair.HairRetouchEngine
import com.example.engine.retouch.lighting.PortraitLightingEngine
import com.example.engine.retouch.makeup.MakeupEngine
import com.example.engine.retouch.mesh.RetouchFaceMesh
import com.example.engine.retouch.mesh.RetouchFallbackMesh
import com.example.engine.retouch.render.RetouchShaders
import com.example.engine.retouch.skin.SkinRetouchEngine
import com.example.engine.retouch.state.RetouchFaceState
import com.example.engine.retouch.state.RetouchHairState
import com.example.engine.retouch.state.RetouchState
import com.example.engine.retouch.state.RetouchStroke
import com.example.engine.retouch.video.RetouchFrameProcessor
import com.example.engine.retouch.video.RetouchTemporalSmoother
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Completeness audit tests: every visible catalog tool must be CONSUMED by its engine/plan/stage
 * path. These tests lock the fixes for the dead-control audit (makeup/hair/lighting write path,
 * teeth_detail/natural/low_freq/hairline/temporal wiring, brush key alignment, cleanup per-tool
 * semantics and the temporal smoother).
 */
class RetouchCompletenessTest {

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

  private fun faceStateOf(vararg pairs: Pair<String, Pair<RetouchCategory, Float>>): RetouchFaceState {
    var fs = RetouchFaceState()
    for ((toolId, spec) in pairs) {
      val (cat, v) = spec
      fs = when (cat) {
        RetouchCategory.SKIN -> fs.copy(skin = fs.skin + (toolId to v))
        RetouchCategory.FACE -> fs.copy(face = fs.face + (toolId to v))
        RetouchCategory.EYES_LIPS ->
          if (toolId in RetouchCatalog.LIP_TOOLS.map { it.id }) fs.copy(lips = fs.lips + (toolId to v))
          else fs.copy(eyes = fs.eyes + (toolId to v))
        RetouchCategory.BODY -> fs.copy(body = fs.body + (toolId to v))
        else -> fs
      }
    }
    return fs
  }

  // ---- catalog integrity ---------------------------------------------------------

  @Test
  fun catalogToolIdsAreGloballyUnique() {
    val ids = RetouchCatalog.ALL_TOOLS.map { it.id }
    assertEquals(ids.size, ids.toSet().size)
  }

  // ---- skin: every tool maps into the SkinPlan ------------------------------------

  @Test
  fun everySkinToolProducesAPlan() {
    for (tool in RetouchCatalog.SKIN_TOOLS) {
      val plan = SkinRetouchEngine.build(mapOf(tool.id to 0.7f), -1)
      assertNotNull("skin tool ${tool.id} produced no plan", plan)
    }
  }

  @Test
  fun everySkinPresetProducesANonIdentityRenderablePlan() {
    // The exact device-report failure mode ("preset card visible + badge lights up, but the
    // face never changes"): a config whose keys are NOT engine-consumed skin tools collapses
    // to an all-zero SkinPlan - buildForFace returns null for it (isEmptyLookOnly) and the
    // stage honestly passes the frame through. A skin preset config therefore MUST carry at
    // least one key a SKIN_FS uniform actually consumes, or the card is dead.
    for (tool in RetouchCatalog.SKIN_TOOLS) {
      val config = RetouchPresets.configFor(tool.id) ?: error("no config for ${tool.id}")
      val fs = RetouchFaceState(skin = config.values)
      val plan = SkinRetouchEngine.buildForFace(fs, -1)
      assertNotNull(
        "skin preset '${tool.id}' is a dead card: its keys ${config.values.keys} resolve to an " +
          "identity skin plan (no SKIN_FS uniform consumes them) - tapping it would show no change",
        plan,
      )
    }
  }

  @Test
  fun naturalEnhanceIsWiredIntoTheSkinPlan() {
    val plan = SkinRetouchEngine.build(mapOf("natural" to 0.8f), -1)!!
    assertEquals(0.8f, plan.natural, 1e-4f)
    // The shader must actually consume uNatural (declaration + use inside main()).
    assertTrue(RetouchShaders.SKIN_FS.contains("uNatural"))
  }

  @Test
  fun lightPassGatesOnTheSemanticFoundationMaskNeverAnEllipseDisc() {
    // Device evidence: the light pass drew an elliptical disc (uFace radii + a 0.55 floor) and
    // brightened hair/ears/background inside it - a visible circle pasted over the face. The
    // gate must be the SEMANTIC foundation mask only.
    val fs = RetouchShaders.LIGHT_FS
    assertFalse("LIGHT_FS must not declare the vec4 uFace ellipse disc", Regex("\\bvec4\\s+uFace\\b").containsMatchIn(fs))
    assertFalse("LIGHT_FS must not keep the ellipse radius uniform uRadius", fs.contains("uRadius"))
    assertFalse("LIGHT_FS must not keep the ellipse faceMask()", fs.contains("faceMask"))
    assertTrue(
      "LIGHT_FS must gate on the semantic foundation channel (tex2.A)",
      fs.contains("uMaskTex2") && fs.contains("foundation"),
    )
    assertTrue("LIGHT_FS must keep the face center for background balance", fs.contains("uFaceCenter"))
    assertTrue("LIGHT_FS must support the mask feather", fs.contains("uFeather"))
    // GLSL ES sanity (the python verifier does not scan this file).
    val stripped = fs
      .replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
      .replace(Regex("//[^\n]*"), "")
    assertTrue("LIGHT_FS braces must balance", stripped.count { it == '{' } == stripped.count { it == '}' })
    // Two writes are the house style here: the early-out (no face / no background balance)
    // plus the final composite. Both must exist.
    assertEquals(2, Regex("gl_FragColor\\s*=").findAll(stripped).count())
    assertTrue("LIGHT_FS needs main()", "void main" in stripped)
  // Skin pass: the baked full-face semantic mask carries the smooth boundary, and the shader
  // maps it through a feather-widened band (edgeLow/edgeHigh are clamped and feather-scaled, so
  // there is no hard boundary even at feather 0). The skin-tools session moved the skin pass from
  // the old in-shader 0.35..0.65 band to this baked-mask band; coefficients may be tuned, the
  // SHAPE may not: a smoothstep through feather-scaled edges, never a hard threshold.
  assertTrue(
    "SKIN_FS must smoothstep the baked full-face mask through a feather-scaled band",
    RetouchShaders.SKIN_FS.contains("smoothstep(edgeLow, edgeHigh, skinRaw)"),
  )
  assertTrue(
    "SKIN_FS band's lower edge must widen with feather (edgeLow)",
    RetouchShaders.SKIN_FS.contains(Regex("0\\.14\\s*-\\s*uFeather\\s*\\*")),
  )
  assertTrue(
    "SKIN_FS band's upper edge must widen with feather (edgeHigh)",
    RetouchShaders.SKIN_FS.contains(Regex("0\\.76\\s*\\+\\s*uFeather\\s*\\*")),
  )
  assertFalse(
    "The old hard skin band must be gone",
    RetouchShaders.SKIN_FS.contains("0.5 + uFeather * 0.5 + 0.25"),
  )
  }

  @Test
  fun lowFrequencyToolIsConsumedByTheSkinShader() {
    val plan = SkinRetouchEngine.build(mapOf("low_freq" to 0.9f), -1)!!
    assertEquals(0.9f, plan.lowFreq, 1e-4f)
    // The shader must USE uLowFreq: the conditional gate + at least two more references.
    assertTrue("uLowFreq gate missing in SKIN_FS", RetouchShaders.SKIN_FS.contains("uLowFreq > 0.001"))
    val occurrences = Regex("\\buLowFreq\\b").findAll(RetouchShaders.SKIN_FS).count()
    assertTrue("uLowFreq declared but never used in SKIN_FS (found $occurrences)", occurrences >= 3)
    assertFalse(RetouchShaders.SKIN_FS.contains("lfStrength"))
  }

  // ---- face sculpt: deterministic tools produce warp ops ---------------------------

  @Test
  fun faceSculptToolsProduceWarpOps() {
    val mesh = approximateMesh()
    val deterministic = RetouchCatalog.FACE_TOOLS.filter { it.id != "face_symmetry" && it.id != "contour" }
    for (tool in deterministic) {
      val ops = com.example.engine.retouch.face.FaceSculptEngine.build(mesh, mapOf(tool.id to 0.6f), 0f)
      assertTrue("face tool ${tool.id} produced no warp ops", ops.isNotEmpty())
    }
    // Symmetry on a symmetric fallback mesh legitimately corrects nothing; just assert it runs
    // and respects the op budget.
    val sym = com.example.engine.retouch.face.FaceSculptEngine.build(mesh, mapOf("face_symmetry" to 0.6f), 0f)
    assertTrue(sym.size <= RetouchConfig.MAX_WARP_OPS)
  }

  @Test
  fun faceContourRendersThroughTheMakeupContourChannel() {
    val state = RetouchState(
      faces = mapOf("face_1" to RetouchFaceState(face = mapOf("contour" to 0.6f))),
    )
    val plan = RetouchFrameProcessor.buildPlan(
      "clip", 0L, state, RetouchEngineRegistry(), listOf(approximateMesh()), null
    )
    val face = plan.faces.single()
    assertNotNull("face contour must produce a makeup-layer plan", face.makeup)
    val layer = face.makeup!!.layers.single()
    assertEquals(
      com.example.engine.retouch.core.RetouchMaskBaker.MaskBake.CH_CONTOUR,
      layer.maskChannel,
    )
    assertTrue(layer.blendMode == com.example.engine.retouch.makeup.MakeupEngine.BLEND_MULTIPLY)
  }

  // ---- eyes & lips: teeth_detail key alignment --------------------------------------

  @Test
  fun everyEyeAndLipToolProducesABeautyPlan() {
    val mesh = approximateMesh()
    for (tool in RetouchCatalog.EYE_TOOLS) {
      val (plan, _) = EyeLipRetouchEngine.build(mesh, mapOf(tool.id to 0.5f), emptyMap(), null)
      assertNotNull("eye tool ${tool.id} produced no plan", plan)
    }
    for (tool in RetouchCatalog.TEETH_TOOLS) {
      val (plan, _) = EyeLipRetouchEngine.build(mesh, mapOf(tool.id to 0.5f), emptyMap(), null)
      assertNotNull("teeth tool ${tool.id} produced no plan", plan)
    }
    for (tool in RetouchCatalog.LIP_TOOLS) {
      val (plan, ops) = EyeLipRetouchEngine.build(mesh, emptyMap(), mapOf(tool.id to 0.5f), null)
      assertNotNull("lip tool ${tool.id} produced no plan", plan)
      assertNotNull(ops)
    }
  }

  @Test
  fun teethDetailCatalogIdIsConsumedByTheEngine() {
    val mesh = approximateMesh()
    val (plan, _) = EyeLipRetouchEngine.build(mesh, mapOf("teeth_detail" to 0.6f), emptyMap(), null)!!
    assertEquals("catalog id teeth_detail must feed BeautyPlan.teethDetail", 0.6f, plan!!.teethDetail, 1e-4f)
  }

  // ---- makeup: layers + the painted custom channel ---------------------------------

  @Test
  fun everyMakeupToolProducesALayer() {
    // brow_shape is geometric (warp ops), not a compositing layer - covered separately below.
    val layerTools = RetouchCatalog.MAKEUP_TOOLS.filter { it.id != "eyebrow_shape" }
    for (tool in layerTools) {
      val plan = MakeupEngine.build(emptyMap(), emptyMap(), mapOf(tool.id to 0.5f), -1)
      assertNotNull("makeup tool ${tool.id} produced no plan", plan)
      assertTrue(plan!!.layers.isNotEmpty())
    }
  }

  @Test
  fun browShapeToolBecomesWarpOpsThroughTheProcessor() {
    val state = RetouchState(
      faces = mapOf(
        "face_1" to RetouchFaceState(
          makeup = com.example.engine.retouch.state.RetouchMakeupState(intensities = mapOf("eyebrow_shape" to 0.6f)),
        )
      )
    )
    val plan = RetouchFrameProcessor.buildPlan(
      "clip", 0L, state, RetouchEngineRegistry(), listOf(approximateMesh()), null
    )
    val face = plan.faces.single()
    assertTrue("eyebrow_shape must produce warp ops at the detected brows", face.warpOps.isNotEmpty())
    assertTrue(face.warpOps.all { it.dir.y < 0f }) // grooming lifts
  }

  @Test
  fun makeupCustomLayerUsesTheBrushChannel() {
    val plan = MakeupEngine.build(emptyMap(), mapOf("makeup_custom" to 0xFF884499), mapOf("makeup_custom" to 0.5f), 0)!!
    val layer = plan.layers.single()
    // Channel >= 11 maps to the painted brush texture in the shader's channelMask.
    assertTrue("makeup_custom must target the brush channel (>=11), got ${layer.maskChannel}", layer.maskChannel >= 11)
  }

  // ---- hair: tools + strokes key + hairline op --------------------------------------

  @Test
  fun hairMaskToolsRequireColorOrBrush() {
    // No color, no brush: mask tools honestly refuse to run.
    assertNull(HairRetouchEngine.build(mapOf("hair_color" to 0.6f), null, null, -1))
    // With a color they build.
    assertNotNull(HairRetouchEngine.build(mapOf("hair_color" to 0.6f), 0xFF3E2A1E, null, 0))
    // hairline needs no mask.
    assertNotNull(HairRetouchEngine.build(mapOf("hairline" to -0.4f), null, null, -1))
  }

  @Test
  fun hairlineToolBecomesAWarpOpThroughTheProcessor() {
    val state = RetouchState(
      faces = mapOf("face_1" to RetouchFaceState(hair = RetouchHairState(intensities = mapOf("hairline" to 0.5f)))),
    )
    val plan = RetouchFrameProcessor.buildPlan(
      "clip", 0L, state, RetouchEngineRegistry(), listOf(approximateMesh()), null
    )
    val face = plan.faces.single()
    assertTrue("hairline intensity must produce a warp op", face.warpOps.isNotEmpty())
    // Positive hairline raises: content moves up (-y in frame space).
    assertTrue(face.warpOps.any { it.dir.y < 0f })
  }

  @Test
  fun hairStrokesUnderTheBrushToolIdActivateTheHairPlan() {
    val state = RetouchState(
      faces = mapOf(
        "face_1" to RetouchFaceState(
          hair = RetouchHairState(intensities = mapOf("hair_color" to 0.6f), colorArgb = 0xFF3E2A1E),
          strokes = mapOf("hair_color" to listOf(RetouchStroke(points = listOf(0.2f, 0.1f, 0.3f, 0.12f)))),
        )
      )
    )
    val plan = RetouchFrameProcessor.buildPlan(
      "clip", 0L, state, RetouchEngineRegistry(), listOf(approximateMesh()), null
    )
    val face = plan.faces.single()
    assertNotNull("hair plan missing with strokes under 'hair_color'", face.hair)
  }

  @Test
  fun everyMaskHairToolProducesItsOwnPlanField() {
    // The full hair sweep: each tool id must land in ITS OWN HairPlan field - a tool that
    // writes state no engine reads (the historical 'volume' gap) fails here.
    val cases = mapOf(
      "hair_color" to { p: com.example.engine.retouch.video.HairPlan -> p.colorAmount },
      "hair_smooth" to { p: com.example.engine.retouch.video.HairPlan -> p.smooth },
      "flyaway" to { p: com.example.engine.retouch.video.HairPlan -> p.flyaway },
      "volume" to { p: com.example.engine.retouch.video.HairPlan -> p.volume },
      "shine" to { p: com.example.engine.retouch.video.HairPlan -> p.shine },
      "grey_coverage" to { p: com.example.engine.retouch.video.HairPlan -> p.greyCoverage },
      "root_color" to { p: com.example.engine.retouch.video.HairPlan -> p.rootColor },
      "highlight" to { p: com.example.engine.retouch.video.HairPlan -> p.highlight },
      "density" to { p: com.example.engine.retouch.video.HairPlan -> p.density },
      "frizz" to { p: com.example.engine.retouch.video.HairPlan -> p.frizz },
      "detail_recovery" to { p: com.example.engine.retouch.video.HairPlan -> p.detail },
    )
    for ((id, field) in cases) {
      val plan = HairRetouchEngine.build(mapOf(id to 0.5f), 0xFF3E2A1E, null, 0)
      assertNotNull("hair tool $id produced no plan", plan)
      assertTrue("hair tool $id wrote no plan field (dead consumer)", field(plan!!) > 0f)
    }
  }

  @Test
  fun volumeReachesTheHairPlanThroughBuildPlan() {
    // End-to-end: panel slider -> state -> buildPlan -> HairPlan.volume (the uniform the
    // stage binds as uVolume; HAIR_FS shapes strand fullness with it).
    val state = RetouchState(
      faces = mapOf(
        "face_1" to RetouchFaceState(
          hair = RetouchHairState(
            intensities = mapOf("volume" to 0.5f), colorArgb = 0xFF3E2A1E,
          ),
          strokes = mapOf("hair_color" to listOf(RetouchStroke(points = listOf(0.2f, 0.1f, 0.3f, 0.12f)))),
        )
      )
    )
    val plan = RetouchFrameProcessor.buildPlan(
      "clip", 0L, state, RetouchEngineRegistry(), listOf(approximateMesh()), null
    )
    assertEquals(0.5f, plan.faces.single().hair?.volume ?: -1f, 1e-4f)
  }

  @Test
  fun volumeWithoutMaskOrSeedIsAnHonestNoOp() {
    // Same honesty contract as the other mask hair tools: no painted strokes and no seed
    // color -> no plan (nothing is applied outside the hair mask).
    assertNull(HairRetouchEngine.build(mapOf("volume" to 0.5f), null, null, -1))
  }

  // ---- body: channels, pose ops and custom strokes ---------------------------------

  @Test
  fun bodyChannelToolsFeedTheWarpChannels() {
    for (id in listOf("body_slim", "waist", "leg_length", "body_proportion")) {
      val plan = BodyRetouchEngine.build(mapOf(id to 0.5f), null)
      assertNotNull("body channel $id missing", plan.warpChannels)
    }
  }

  @Test
  fun bodyPoseToolsNeedAPose() {
    // Honest skip without a pose.
    val noPose = BodyRetouchEngine.build(mapOf("arm_slim" to 0.6f, "posture" to 0.4f), null)
    assertTrue(noPose.extraOps.isEmpty())
    // With a real pose they produce ops.
    val pose = BodyPose(
      leftShoulder = com.ahstudio.face.core.Vec2(0.4f, 0.3f),
      rightShoulder = com.ahstudio.face.core.Vec2(0.6f, 0.3f),
      leftHip = com.ahstudio.face.core.Vec2(0.42f, 0.6f),
      rightHip = com.ahstudio.face.core.Vec2(0.58f, 0.6f),
      leftKnee = com.ahstudio.face.core.Vec2(0.42f, 0.8f),
      rightKnee = com.ahstudio.face.core.Vec2(0.58f, 0.8f),
      leftAnkle = null, rightAnkle = null,
      confidence = 0.9f,
      leftElbow = com.ahstudio.face.core.Vec2(0.34f, 0.45f),
      rightElbow = com.ahstudio.face.core.Vec2(0.66f, 0.45f),
    )
    val withPose = BodyRetouchEngine.build(mapOf("arm_slim" to 0.6f, "posture" to 0.4f), pose)
    assertTrue(withPose.extraOps.isNotEmpty())
  }

  @Test
  fun bodyCustomStrokesBecomeDirectionalPushOps() {
    val strokes = listOf(
      RetouchStroke(points = listOf(0.4f, 0.5f, 0.5f, 0.5f), radius = 0.04f),
    )
    val plan = BodyRetouchEngine.build(mapOf("custom" to 0.8f), null, customStrokes = strokes, customStrength = 0.8f)
    assertTrue("custom strokes must produce ops without a pose", plan.extraOps.isNotEmpty())
    // Stroke drawn left->right must push +x.
    assertTrue(plan.extraOps.any { it.dir.x > 0f })
    // And through the shared evaluation:
    val state = RetouchState(
      faces = mapOf(
        "face_1" to RetouchFaceState(
          body = mapOf("custom" to 0.8f),
          strokes = mapOf("custom" to strokes),
        )
      )
    )
    val frame = RetouchFrameProcessor.buildPlan(
      "clip", 0L, state, RetouchEngineRegistry(), listOf(approximateMesh()), null
    )
    assertTrue(frame.faces.isNotEmpty() || frame.notes.isNotEmpty())
  }

  // ---- relighting: every tool maps into the plan ------------------------------------

  @Test
  fun everyLightingToolProducesALightingPlan() {
    val light = com.example.engine.retouch.state.RetouchLightingState()
    for (tool in RetouchCatalog.LIGHTING_TOOLS) {
      val plan = PortraitLightingEngine.build(mapOf(tool.id to 0.5f), light)
      assertNotNull("lighting tool ${tool.id} produced no plan", plan)
    }
  }

  // ---- cleanup: per-tool mask semantics ----------------------------------------------

  private fun countMask(mask: ByteArray): Int = mask.count { (it.toInt() and 0xFF) > 8 }

  private fun buildMaskFor(mode: String, face: com.example.engine.retouch.mesh.RetouchFaceMesh?): ByteArray {
    val mask = ByteArray(128 * 128)
    ObjectCleanupEngine.buildMask(
      listOf(RetouchStroke(points = listOf(0.5f, 0.5f, 0.52f, 0.5f), radius = 0.08f, mode = mode)),
      emptyList(), mask, 128, 128, bindFace = false, face = face,
    )
    return mask
  }

  @Test
  fun localRemovalIsPreciseAndObjectEraserGrows() {
    val plain = countMask(buildMaskFor("remove_objects", null))
    val precise = countMask(buildMaskFor("local_removal", null))
    val grown = countMask(buildMaskFor("object_eraser", null))
    assertTrue("local_removal ($precise) must be tighter than default ($plain)", precise < plain)
    assertTrue("object_eraser ($grown) must grow beyond default ($plain)", grown > plain)
  }

  @Test
  fun backgroundToolsAreRestrictedOutsideTheFaceBox() {
    val face = approximateMesh()
    val insideStroke = ByteArray(128 * 128)
    ObjectCleanupEngine.buildMask(
      listOf(RetouchStroke(points = listOf(0.5f, 0.5f, 0.5f, 0.5f), radius = 0.05f, mode = "background_distraction")),
      emptyList(), insideStroke, 128, 128, bindFace = false, face = face,
    )
    assertEquals("background stroke painted inside the face box must be dropped", 0, countMask(insideStroke))
    // Outside the face box the same stroke survives.
    val outsideStroke = ByteArray(128 * 128)
    ObjectCleanupEngine.buildMask(
      listOf(RetouchStroke(points = listOf(0.05f, 0.05f, 0.06f, 0.05f), radius = 0.03f, mode = "background_repair")),
      emptyList(), outsideStroke, 128, 128, bindFace = false, face = face,
    )
    assertTrue(countMask(outsideStroke) > 0)
  }

  @Test
  fun smartSelectGrowsAColorConsistentRegion() {
    // Synthetic frame: solid blue with a red disc. A flood seed inside the disc must grow to
    // the whole disc (bounded by color tolerance), far beyond the tiny stroke radius.
    val w = 64; val h = 64
    val px = IntArray(w * h) { 0xFF3060C0.toInt() }
    for (y in 0 until h) for (x in 0 until w) {
      val dx = x - 32; val dy = y - 32
      if (dx * dx + dy * dy < 100) px[y * w + x] = 0xFFC03030.toInt()
    }
    val rgba = ByteArray(w * h * 4)
    for (i in px.indices) {
      rgba[i * 4] = ((px[i] shr 16) and 0xFF).toByte()
      rgba[i * 4 + 1] = ((px[i] shr 8) and 0xFF).toByte()
      rgba[i * 4 + 2] = (px[i] and 0xFF).toByte()
      rgba[i * 4 + 3] = 0xFF.toByte()
    }
    val mask = ByteArray(128 * 128)
    ObjectCleanupEngine.buildMask(
      listOf(RetouchStroke(points = listOf(32f / w, 32f / h, 33f / w, 32f / h), radius = 0.01f, mode = "smart_select")),
      emptyList(), mask, 128, 128, bindFace = false, face = null,
      floodPixels = rgba, frameW = w, frameH = h, floodTolerance = 0.2f,
    )
    // The disc has ~314 px at 64x64 -> ~1256 px at 128x128 (4x area scale); a stroke-only mask
    // would stay under ~60 px.
    assertTrue("flood select must grow the mask beyond the tap radius, got ${countMask(mask)}", countMask(mask) > 400)
    // And it must NOT cover the whole frame (color-consistent growth only).
    assertTrue("flood select must not flood the entire frame", countMask(mask) < 128 * 128 / 2)
  }

  @Test
  fun cleanupStrokesCarryTheirToolIdForTheMaskBuilder() {
    // The panel stores cleanup strokes with mode = tool id; the codec must round-trip it.
    val state = RetouchState(
      cleanup = com.example.engine.retouch.state.RetouchCleanupState(
        strokes = listOf(RetouchStroke(points = listOf(0.1f, 0.1f, 0.2f, 0.2f), mode = "smart_select")),
        epoch = 2,
      ),
    )
    val decoded = com.example.engine.retouch.state.RetouchStateCodec.decode(
      com.example.engine.retouch.state.RetouchStateCodec.encode(state)!!
    )
    assertEquals("smart_select", decoded.cleanup.strokes.single().mode)
  }

  // ---- temporal smoother --------------------------------------------------------------

  private fun meshAt(xOffset: Float, timeUs: Long) = RetouchFaceMesh(
    faceKey = "face_1", meshTrackId = 1,
    vertices = floatArrayOf(
      0.4f + xOffset, 0.4f, 0f,
      0.6f + xOffset, 0.4f, 0f,
      0.5f + xOffset, 0.6f, 0f,
    ),
    regionIds = IntArray(3), triangles = IntArray(0),
    bounds = floatArrayOf(0.4f + xOffset, 0.4f, 0.6f + xOffset, 0.6f),
    confidence = 0.95f, timestampUs = timeUs, isApproximate = false,
  )

  @Test
  fun temporalZeroKeepsRawDetection() {
    val history = HashMap<String, Pair<Long, FloatArray>>()
    val out = RetouchTemporalSmoother.smooth(listOf(meshAt(0.01f, 33_000L)), 0f, 33_000L, history)
    assertEquals(0.41f, out.single().vx(0), 1e-5f)
  }

  @Test
  fun temporalSmoothsJitterAcrossFrames() {
    val history = HashMap<String, Pair<Long, FloatArray>>()
    // Frame 1 seeds, frame 2 jumps +0.02: strong smoothing must move less than the full jump.
    RetouchTemporalSmoother.smooth(listOf(meshAt(0f, 33_000L)), 1f, 33_000L, history)
    val second = RetouchTemporalSmoother.smooth(listOf(meshAt(0.02f, 66_000L)), 1f, 66_000L, history).single()
    assertTrue("EMA must dampen the jump", second.vx(0) < 0.4f + 0.02f)
    assertTrue(second.vx(0) > 0.4f)
    // Convergence: repeated same-offset frames approach the offset.
    var last = second
    for (f in 3..12) {
      last = RetouchTemporalSmoother.smooth(listOf(meshAt(0.02f, f * 33_000L)), 1f, f * 33_000L, history).single()
    }
    assertEquals(0.42f, last.vx(0), 0.002f)
  }

  @Test
  fun temporalDoesNotBlendAcrossShotCuts() {
    val history = HashMap<String, Pair<Long, FloatArray>>()
    RetouchTemporalSmoother.smooth(listOf(meshAt(0f, 33_000L)), 1f, 33_000L, history)
    // A gap beyond MAX_GAP_US re-seeds instead of blending.
    val cut = RetouchTemporalSmoother.smooth(listOf(meshAt(0.3f, 33_000L + RetouchTemporalSmoother.MAX_GAP_US + 1)), 1f, 33_000L + RetouchTemporalSmoother.MAX_GAP_US + 1, history).single()
    assertEquals(0.7f, cut.vx(0), 1e-5f)
  }

  @Test
  fun temporalSeekBackwardsReseedsFromTheSelectedFrame() {
    val history = HashMap<String, Pair<Long, FloatArray>>()
    RetouchTemporalSmoother.smooth(listOf(meshAt(0f, 66_000L)), 1f, 66_000L, history)
    val sought = RetouchTemporalSmoother.smooth(listOf(meshAt(-0.1f, 33_000L)), 1f, 33_000L, history).single()
    assertEquals("a backward seek must not blend geometry from its future frame", 0.3f, sought.vx(0), 1e-5f)
  }

  @Test
  fun temporalForwardTimelineSeekReseedsAfterAPlaybackDiscontinuity() {
    val history = HashMap<String, Pair<Long, FloatArray>>()
    RetouchTemporalSmoother.smooth(listOf(meshAt(0f, 33_000L)), 1f, 33_000L, history)
    val sought = RetouchTemporalSmoother.smooth(listOf(meshAt(0.15f, 233_000L)), 1f, 233_000L, history).single()
    assertEquals("forward seek must not blend with an unrelated earlier frame", 0.55f, sought.vx(0), 1e-5f)
  }

  @Test
  fun temporalRepeatedPausedFrameDoesNotProgressivelyMove() {
    val history = HashMap<String, Pair<Long, FloatArray>>()
    RetouchTemporalSmoother.smooth(listOf(meshAt(0f, 33_000L)), 1f, 33_000L, history)
    val repeated = RetouchTemporalSmoother.smooth(listOf(meshAt(0.02f, 33_000L)), 1f, 33_000L, history).single()
    assertEquals("same-timestamp redraw uses raw current detection", 0.42f, repeated.vx(0), 1e-5f)
  }

  @Test
  fun temporalHistoryIsNamespacedPerClip() {
    val history = HashMap<String, Pair<Long, FloatArray>>()
    RetouchTemporalSmoother.smooth(listOf(meshAt(0f, 33_000L)), 1f, 33_000L, history, "clip-a")
    val otherClip = RetouchTemporalSmoother.smooth(listOf(meshAt(0.1f, 66_000L)), 1f, 66_000L, history, "clip-b").single()
    assertEquals("same face key in another clip seeds independently", 0.5f, otherClip.vx(0), 1e-5f)
  }

  @Test
  fun disablingTemporalRefreshesHistoryWithRawGeometry() {
    val history = HashMap<String, Pair<Long, FloatArray>>()
    RetouchTemporalSmoother.smooth(listOf(meshAt(0f, 33_000L)), 1f, 33_000L, history)
    val raw = RetouchTemporalSmoother.smooth(listOf(meshAt(0.1f, 66_000L)), 0f, 66_000L, history).single()
    assertEquals(0.5f, raw.vx(0), 1e-5f)
    val enabledAgain = RetouchTemporalSmoother.smooth(listOf(meshAt(0.2f, 99_000L)), 1f, 99_000L, history).single()
    assertTrue("re-enabled temporal starts from the latest raw frame", enabledAgain.vx(0) > 0.5f)
  }

  // ---- shader wiring sanity -------------------------------------------------------------

  @Test
  fun cleanupCompositeShaderImplementsDetailReconstruction() {
    assertTrue(RetouchShaders.CLEANUP_BLEND_FS.contains("uDetail"))
  }

  @Test
  fun everyCatalogToolHasANonEmptyDescriptionAndRange() {
    for (t in RetouchCatalog.ALL_TOOLS) {
      assertTrue(t.description.isNotBlank())
      assertTrue(t.max > t.min)
      assertTrue(t.isNeutral(t.defaultValue))
    }
  }
}
