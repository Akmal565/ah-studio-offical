package com.example.engine.retouch

import com.ahstudio.face.core.FaceBounds
import com.ahstudio.face.core.FaceLandmarkType
import com.ahstudio.face.core.FaceLandmarks
import com.ahstudio.face.core.FaceRotation
import com.ahstudio.face.core.FaceTrackId
import com.ahstudio.face.core.FaceTrackState
import com.ahstudio.face.core.TrackedFace
import com.ahstudio.face.core.Vec2
import com.example.engine.retouch.cleanup.ObjectCleanupEngine
import com.example.engine.retouch.core.RetouchCatalog
import com.example.engine.retouch.core.RetouchCategory
import com.example.engine.retouch.core.RetouchConfig
import com.example.engine.retouch.core.RetouchEngineRegistry
import com.example.engine.retouch.core.RetouchManager
import com.example.engine.retouch.mesh.RetouchFaceMesh
import com.example.engine.retouch.mesh.RetouchFallbackMesh
import com.example.engine.retouch.state.RetouchCleanupState
import com.example.engine.retouch.state.RetouchFaceState
import com.example.engine.retouch.state.RetouchHairState
import com.example.engine.retouch.state.RetouchMakeupState
import com.example.engine.retouch.state.RetouchState
import com.example.engine.retouch.state.RetouchStateCodec
import com.example.engine.retouch.state.RetouchStroke
import com.example.engine.retouch.video.RetouchFrameProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RetouchEngineTest {

  // ---- codec -----------------------------------------------------------------

  @Test
  fun identityStateEncodesToNull() {
    assertNull(RetouchStateCodec.encode(RetouchState.DEFAULT))
  }

  @Test
  fun stateRoundTripsThroughJson() {
    val state = RetouchState(
      masterIntensity = 1.2f,
      faces = mapOf(
        "face_1" to RetouchFaceState(
          skin = mapOf("smooth" to 0.6f, "blemish" to 0.4f),
          face = mapOf("slim" to 0.3f),
          eyes = mapOf("brighten" to 0.5f),
          lips = mapOf("plump" to 0.2f),
          colors = mapOf("color" to 0xFFB03050),
          strokes = mapOf("hair" to listOf(RetouchStroke(points = listOf(0.1f, 0.2f, 0.3f, 0.4f)))),
          makeup = RetouchMakeupState(
            styles = mapOf("foundation" to "matte"),
            colors = mapOf("blush" to 0xFFE56B7E),
            intensities = mapOf("blush" to 0.5f),
          ),
        )
      ),
      cleanup = RetouchCleanupState(
        intensities = mapOf("inpainting" to 1f),
        strokes = listOf(RetouchStroke(points = listOf(0f, 0f, 0.5f, 0.5f), epoch = 3)),
        epoch = 7,
      ),
      advanced = mapOf("mask_feather" to 0.4f),
    )
    val json = RetouchStateCodec.encode(state)
    assertNotNull(json)
    val decoded = RetouchStateCodec.decode(json)
    assertEquals(1.2f, decoded.masterIntensity, 1e-6f)
    val face = decoded.faceState("face_1")
    assertEquals(0.6f, face.skin["smooth"]!!, 1e-6f)
    assertEquals(0.3f, face.face["slim"]!!, 1e-6f)
    assertEquals(0.5f, face.eyes["brighten"]!!, 1e-6f)
    assertEquals(0xB0, (face.colors["color"]!! shr 16) and 0xFF)
    assertEquals(1, face.strokes["hair"]!!.size)
    assertEquals("matte", face.makeup.styleOf("foundation"))
    assertEquals(0xFFE56B7E.toLong(), face.makeup.colorOf("blush"))
    assertEquals(7L, decoded.cleanup.epoch)
    assertEquals(0.4f, decoded.advanced["mask_feather"]!!, 1e-6f)
  }

  @Test
  fun legacyGarbageJsonDecodesToDefault() {
    assertEquals(RetouchState.DEFAULT, RetouchStateCodec.decode(null))
    assertEquals(RetouchState.DEFAULT, RetouchStateCodec.decode(""))
    assertEquals(RetouchState.DEFAULT, RetouchStateCodec.decode("not json at all {{{"))
    assertEquals(RetouchState.DEFAULT, RetouchStateCodec.decode("{\"unknownField\": 1}"))
  }

  @Test
  fun fingerprintChangesWithContentAndStaysStableForSameContent() {
    val a = RetouchState(faces = mapOf("primary" to RetouchFaceState(skin = mapOf("smooth" to 0.5f))))
    val b = a.copy(faces = mapOf("primary" to RetouchFaceState(skin = mapOf("smooth" to 0.7f))))
    val a2 = RetouchState(faces = mapOf("primary" to RetouchFaceState(skin = mapOf("smooth" to 0.5f))))
    assertEquals(RetouchStateCodec.fingerprint(a), RetouchStateCodec.fingerprint(a2))
    assertTrue(RetouchStateCodec.fingerprint(a) != RetouchStateCodec.fingerprint(b))
  }

  @Test
  fun faceTrackingRequirementReflectsCategories() {
    val faceOnly = RetouchState(faces = mapOf("primary" to RetouchFaceState(face = mapOf("slim" to 0.5f))))
    val cleanupOnly = RetouchState(cleanup = RetouchCleanupState(intensities = mapOf("inpainting" to 1f)))
    assertTrue(RetouchStateCodec.requiresFaceTracking(RetouchStateCodec.encode(faceOnly)))
    assertFalse(RetouchStateCodec.requiresFaceTracking(RetouchStateCodec.encode(cleanupOnly)))
  }

  // ---- catalog ----------------------------------------------------------------

  @Test
  fun everyCatalogToolIsUniqueAndWellFormed() {
    val ids = RetouchCatalog.ALL_TOOLS.map { it.id }
    assertEquals(ids.size, ids.toSet().size)
    RetouchCatalog.ALL_TOOLS.forEach { tool ->
      assertTrue(tool.min <= tool.max)
      assertTrue(tool.defaultValue >= tool.min && tool.defaultValue <= tool.max)
      assertTrue(tool.description.isNotBlank())
      assertEquals(tool.category, RetouchCatalog.toolOf(tool.id)!!.category)
    }
  }

  @Test
  fun everySpecCategoryHasTools() {
    RetouchCategory.entries.forEach { cat ->
      assertTrue("no tools for $cat", RetouchCatalog.toolsOf(cat).isNotEmpty())
    }
  }

  @Test
  fun eyeAndLipToolsPartitionIntoTheirMaps() {
    val lipIds = RetouchCatalog.LIP_TOOLS.map { it.id }.toSet()
    val eyeIds = RetouchCatalog.EYE_TOOLS.map { it.id }.toSet()
    val teethIds = RetouchCatalog.TEETH_TOOLS.map { it.id }.toSet()
    assertTrue(lipIds.intersect(eyeIds).isEmpty())
    assertTrue(teethIds.intersect(eyeIds).isEmpty())
    assertTrue(teethIds.intersect(lipIds).isEmpty())
    // The Eyes & Lips category gallery = eye + teeth + lip tools (lips included).
    assertEquals(
      RetouchCatalog.EYE_TOOLS.size + RetouchCatalog.TEETH_TOOLS.size + RetouchCatalog.LIP_TOOLS.size,
      RetouchCatalog.toolsOf(RetouchCategory.EYES_LIPS).size
    )
  }

  // ---- registry ----------------------------------------------------------------

  @Test
  fun topologicalOrderPlacesCleanupFirstAndLightingLast() {
    val registry = RetouchEngineRegistry()
    registry.register(com.example.engine.retouch.CleanupRetouchProcessor())
    registry.register(com.example.engine.retouch.SkinRetouchProcessor())
    registry.register(com.example.engine.retouch.FaceSculptProcessor())
    registry.register(com.example.engine.retouch.EyeLipRetouchProcessor())
    registry.register(com.example.engine.retouch.MakeupRetouchProcessor())
    registry.register(com.example.engine.retouch.HairRetouchProcessor())
    registry.register(com.example.engine.retouch.BodyRetouchProcessor())
    registry.register(com.example.engine.retouch.LightingRetouchProcessor())
    val order = registry.topologicalOrder()
    assertEquals(8, order.size)
    assertEquals(RetouchCategory.CLEANUP, order.first())
    assertEquals(RetouchCategory.RELIGHTING, order.last())
  }

  @Test
  fun managerRegistersAllNineCategoriesWithValidGraph() {
    val manager = RetouchManager.get()
    assertEquals(9, manager.registry.all().size)
    val order = manager.registry.topologicalOrder()
    assertEquals(9, order.size)
  }

  // ---- plan building (the shared evaluation) -------------------------------------

  private fun trackedFace() = TrackedFace(
    trackId = FaceTrackId(1), detectorTrackId = 1, timestampUs = 0L,
    bounds = FaceBounds(0.3f, 0.2f, 0.7f, 0.8f),
    rotation = FaceRotation(0f, 0f, 0f),
    landmarks = FaceLandmarks(emptyMap()),
    classification = null, confidence = 0.95f, state = FaceTrackState.DETECTED,
    interOcular = 0.12f,
  )

  private fun approximateMesh() = RetouchFallbackMesh.fromTrackedFace(trackedFace(), "face_1")

  @Test
  fun identityStateProducesEmptyPlan() {
    val plan = RetouchFrameProcessor.buildPlan(
      "clip", 0L, RetouchState(), RetouchEngineRegistry(), listOf(approximateMesh()), null
    )
    assertTrue(plan.isEmpty)
  }

  @Test
  fun skinAndSculptParamsProduceActiveFacePlans() {
    val state = RetouchState(
      faces = mapOf(
        "face_1" to RetouchFaceState(
          skin = mapOf("smooth" to 0.6f),
          face = mapOf("slim" to 0.4f, "jawline" to 0.3f, "chin" to -0.5f),
        )
      )
    )
    val plan = RetouchFrameProcessor.buildPlan(
      "clip", 0L, state, RetouchEngineRegistry(), listOf(approximateMesh()), null
    )
    assertEquals(1, plan.faces.size)
    val face = plan.faces.single()
    assertTrue(face.warpOps.isNotEmpty())
    assertTrue(face.warpOps.size <= RetouchConfig.MAX_WARP_OPS)
    assertNotNull(face.skin)
    assertEquals(0.6f, face.skin!!.smooth, 1e-6f)
    // Signed chin (-0.5 = shorten) produces an upward push (content moves -y).
    assertTrue(face.warpOps.any { it.dir.y < 0f })
  }

  @Test
  fun primaryFaceBindingAppliesToLargestFaceOnly() {
    val big = RetouchFallbackMesh.fromTrackedFace(trackedFace(), "face_1")
    val smallFace = trackedFace().copy(
      bounds = FaceBounds(0.8f, 0.1f, 0.9f, 0.3f), interOcular = 0.05f
    )
    val small = RetouchFallbackMesh.fromTrackedFace(smallFace, "face_2")
    val state = RetouchState(faces = mapOf("primary" to RetouchFaceState(skin = mapOf("smooth" to 0.8f))))
    val plan = RetouchFrameProcessor.buildPlan("clip", 0L, state, RetouchEngineRegistry(), listOf(small, big), null)
    // "primary" binds to the largest detected face only.
    assertEquals(1, plan.faces.size)
    assertEquals("face_1", plan.faces.single().faceKey)
  }

  @Test
  fun namedFaceBindingNeverSwitchesBetweenPeople() {
    // TWO detected faces + state bound to a key neither matches -> NOTHING renders. The alias
    // must never glue one person's settings onto another person (multi-face scenes stay strict).
    val f1 = RetouchFallbackMesh.fromTrackedFace(trackedFace(), "face_1")
    val smallFace = trackedFace().copy(
      bounds = FaceBounds(0.8f, 0.1f, 0.9f, 0.3f), interOcular = 0.05f
    )
    val f2 = RetouchFallbackMesh.fromTrackedFace(smallFace, "face_2")
    val state = RetouchState(
      faces = mapOf("face_9" to RetouchFaceState(skin = mapOf("smooth" to 0.9f)))
    )
    val plan = RetouchFrameProcessor.buildPlan("clip", 0L, state, RetouchEngineRegistry(), listOf(f1, f2), null)
    assertTrue(plan.isEmpty)
  }

  @Test
  fun singleFaceKeyChurnAliasesToTheOnlyDetectedFace() {
    // SINGLE detected face + state written under a STALE slot key (tracker TTL expiry / fast
    // motion / fallback index churn issue new keys). The face can be nobody else - the preset
    // must keep rendering instead of silently disappearing (the "presets sometimes apply,
    // sometimes not" device report). The plan binds the state to the detected mesh.
    val f1 = RetouchFallbackMesh.fromTrackedFace(trackedFace(), "face_1")
    val state = RetouchState(
      faces = mapOf("face_2" to RetouchFaceState(skin = mapOf("smooth" to 0.9f)))
    )
    val plan = RetouchFrameProcessor.buildPlan("clip", 0L, state, RetouchEngineRegistry(), listOf(f1), null)
    assertEquals(1, plan.faces.size)
    assertEquals("face_1", plan.faces.single().faceKey)
    assertEquals(0.9f, plan.faces.single().skin!!.smooth, 1e-6f)
  }

  @Test
  fun singleFaceAliasPicksTheMostEditedEntry() {
    // Several stale entries + one face: the MOST-EDITED entry wins (deterministic).
    val f1 = RetouchFallbackMesh.fromTrackedFace(trackedFace(), "face_1")
    val state = RetouchState(
      faces = mapOf(
        "face_2" to RetouchFaceState(lighting = com.example.engine.retouch.state.RetouchLightingState(intensities = mapOf("studio" to 0.7f))),
        "face_3" to RetouchFaceState(skin = mapOf("smooth" to 0.6f, "blemish" to 0.5f)),
      )
    )
    val plan = RetouchFrameProcessor.buildPlan("clip", 0L, state, RetouchEngineRegistry(), listOf(f1), null)
    assertEquals(1, plan.faces.size)
    assertEquals(0.6f, plan.faces.single().skin!!.smooth, 1e-6f)
  }

  @Test
  fun cleanupPlanCarriesEpochForCacheInvalidation() {
    val state = RetouchState(
      cleanup = RetouchCleanupState(
        strokes = listOf(RetouchStroke(points = listOf(0.1f, 0.1f, 0.2f, 0.2f))),
        epoch = 5,
        intensities = mapOf("inpainting" to 1f),
      )
    )
    val plan = RetouchFrameProcessor.buildPlan("clip", 0L, state, RetouchEngineRegistry(), emptyList(), null)
    assertNotNull(plan.cleanup)
    assertEquals(5L, plan.cleanup!!.strokesEpoch)
  }

  @Test
  fun makeupPlanMapsStylesToRealFinishParams() {
    val state = RetouchState(
      faces = mapOf(
        "primary" to RetouchFaceState(
          makeup = RetouchMakeupState(
            styles = mapOf("foundation" to "matte", "lipstick" to "glossy"),
            intensities = mapOf("foundation" to 0.8f, "lipstick" to 0.6f),
            colors = mapOf("lipstick" to 0xFFB03050),
          ),
        )
      )
    )
    val plan = RetouchFrameProcessor.buildPlan("clip", 0L, state, RetouchEngineRegistry(), listOf(approximateMesh()), null)
    val makeup = plan.faces.single().makeup
    assertNotNull(makeup)
    val foundation = makeup!!.layers.first { it.maskChannel == 7 } // foundation support channel
    assertEquals(0.55f, foundation.matteHF, 1e-4f)
    val lipstick = makeup.layers.first { it.maskChannel == 2 } // lip channel
    assertEquals(2, lipstick.finish)
  }

  @Test
  fun hairToolsWithoutMaskOrSeedAreHonestNoOps() {
    val state = RetouchState(
      faces = mapOf("primary" to RetouchFaceState(hair = RetouchHairState(intensities = mapOf("hair_color" to 0.8f))))
    )
    val plan = RetouchFrameProcessor.buildPlan("clip", 0L, state, RetouchEngineRegistry(), listOf(approximateMesh()), null)
    assertTrue(plan.faces.isEmpty()) // no strokes + no seed color -> nothing renders
    val withSeed = state.copy(
      faces = mapOf(
        "primary" to state.faceState("primary")
          .copy(hair = state.faceState("primary").hair.copy(colorArgb = 0xFF3E2A1E))
      )
    )
    val plan2 = RetouchFrameProcessor.buildPlan("clip", 0L, withSeed, RetouchEngineRegistry(), listOf(approximateMesh()), null)
    assertNotNull(plan2.faces.single().hair)
  }

  @Test
  fun brushStrokeFingerprintBindsMaskToStrokes() {
    val strokesA = listOf(RetouchStroke(points = listOf(0.1f, 0.1f, 0.2f, 0.2f)))
    val strokesB = listOf(RetouchStroke(points = listOf(0.1f, 0.1f, 0.9f, 0.9f)))
    val fpA = ObjectCleanupEngine.maskFingerprint("c", strokesA, 1, emptyList())
    val fpA2 = ObjectCleanupEngine.maskFingerprint("c", strokesA, 1, emptyList())
    val fpB = ObjectCleanupEngine.maskFingerprint("c", strokesB, 1, emptyList())
    assertEquals(fpA, fpA2)
    assertTrue(fpA != fpB)
  }

  @Test
  fun cleanupBuildMaskRespectsFaceBinding() {
    val mesh = approximateMesh()
    val stroke = RetouchStroke(points = listOf(0.15f, 0.15f), radius = 0.1f)
    val mw = 64; val mh = 64
    val unbound = ByteArray(mw * mh)
    ObjectCleanupEngine.buildMask(listOf(stroke), emptyList(), unbound, mw, mh, false, null)
    val bound = ByteArray(mw * mh)
    ObjectCleanupEngine.buildMask(listOf(stroke), emptyList(), bound, mw, mh, true, mesh)
    fun peak(mask: ByteArray): Int {
      var best = 0; var bestI = 0
      mask.forEachIndexed { i, v -> if ((v.toInt() and 0xFF) > best) { best = v.toInt() and 0xFF; bestI = i } }
      return bestI
    }
    assertTrue(peak(unbound) != peak(bound))
  }

  @Test
  fun fallbackMeshCarriesRealDetectionGeometry() {
    val mesh = approximateMesh()
    assertTrue(mesh.isApproximate)
    assertTrue(mesh.vertexCount > 0)
    assertTrue(mesh.triangles.isNotEmpty())
    assertNotNull(mesh.regionCentroid(RetouchFaceMesh.REGION_EYE))
    assertNotNull(mesh.teethRegion())
    assertTrue(mesh.irisDiscs().size == 2)
  }

  @Test
  fun maskBakerProducesAllChannels() {
    val mesh = approximateMesh()
    val bake = com.example.engine.retouch.core.RetouchMaskBaker.bake(mesh, 64, 42L)
    fun anyOn(tex: ByteArray, offset: Int): Boolean {
      var i = offset
      while (i < tex.size) { if ((tex[i].toInt() and 0xFF) > 40) return true; i += 4 }
      return false
    }
    // Skin, eyes, lips, under-eye, teeth, brow channels must all contain the face features.
    assertTrue(anyOn(bake.tex1, 0)) // R skin
    assertTrue(anyOn(bake.tex1, 1)) // G eyes
    assertTrue(anyOn(bake.tex1, 2)) // B lips
    assertTrue(anyOn(bake.tex2, 0)) // R teeth
    assertTrue(anyOn(bake.tex2, 4)) // G brow
  }

  @Test
  fun maskBakeFeathersTheFaceBoundaryIntoAGradient() {
    // The device-reported bug: a visible boundary ring around the retouched face. The baked
    // skin mask must be a feathered GRADIENT across the face boundary, never binary.
    val bake = com.example.engine.retouch.core.RetouchMaskBaker.bake(approximateMesh(), 128, 7L)
    var mid = 0
    var maxSkin = 0
    var i = 0
    while (i < bake.tex1.size) {
      val v = bake.tex1[i].toInt() and 0xFF
      if (v > maxSkin) maxSkin = v
      if (v in 30..225) mid++
      i += 4
    }
    assertTrue("skin mask should reach full opacity (max=$maxSkin)", maxSkin >= 240)
    assertTrue("skin mask edge must be a feathered gradient, not binary (mid pixels=$mid)", mid > 40)
  }

  @Test
  fun fallbackOvalHugsLandmarksInsteadOfTheInflatedBox() {
    // Detection box far larger than the face (hair/ear margin is typical of ML Kit boxes);
    // the landmarks mark where the face actually is. The old box-inscribed ellipse painted a
    // circular blob over the whole head.
    val landmarks = FaceLandmarks(
      mapOf(
        FaceLandmarkType.LEFT_EYE to Vec2(0.42f, 0.45f),
        FaceLandmarkType.RIGHT_EYE to Vec2(0.58f, 0.45f),
        FaceLandmarkType.NOSE_BASE to Vec2(0.5f, 0.56f),
        FaceLandmarkType.LEFT_CHEEK to Vec2(0.38f, 0.58f),
        FaceLandmarkType.RIGHT_CHEEK to Vec2(0.62f, 0.58f),
        FaceLandmarkType.MOUTH_LEFT to Vec2(0.45f, 0.68f),
        FaceLandmarkType.MOUTH_RIGHT to Vec2(0.55f, 0.68f),
        FaceLandmarkType.MOUTH_BOTTOM to Vec2(0.5f, 0.70f),
      ),
    )
    val face = TrackedFace(
      trackId = FaceTrackId(2), detectorTrackId = 2, timestampUs = 0L,
      bounds = FaceBounds(0.25f, 0.15f, 0.75f, 0.85f),
      rotation = FaceRotation(0f, 0f, 0f),
      landmarks = landmarks,
      classification = null, confidence = 0.95f, state = FaceTrackState.DETECTED,
      interOcular = 0.16f,
    )
    val mesh = RetouchFallbackMesh.fromTrackedFace(face, "face_1")
    var minX = 1f; var maxX = 0f; var sumX = 0f; var n = 0
    for (i in 0 until mesh.vertexCount) {
      if (mesh.regionOf(i) != RetouchFaceMesh.REGION_FACE_BOUNDARY) continue
      minX = minOf(minX, mesh.vx(i)); maxX = maxOf(maxX, mesh.vx(i)); sumX += mesh.vx(i); n++
    }
    assertTrue(n > 0)
    val extent = maxX - minX
    // The oval hugs the landmarks (cheek distance 0.24 -> ~0.27 wide), NOT the 0.5-wide box.
    assertTrue("oval extent $extent must sit well inside the 0.5-wide detection box", extent < 0.44f)
    assertTrue("oval extent $extent must still cover the detected face", extent > 0.22f)
    assertEquals(0.5f, sumX / n, 0.02f)
  }

  @Test
  fun maskFeatherDefaultsToSoftCapCutStyleWithoutUserSetting() {
    val state = RetouchState(
      faces = mapOf(RetouchState.FACE_PRIMARY to RetouchFaceState(skin = mapOf("smooth" to 0.6f))),
    )
    val plan = RetouchFrameProcessor.buildPlan(
      "clip", 0L, state, RetouchEngineRegistry(), listOf(approximateMesh()), null
    )
    assertEquals(RetouchConfig.DEFAULT_MASK_FEATHER, plan.maskFeather, 1e-6f)
    val explicit = state.copy(advanced = mapOf("mask_feather" to 0.3f))
    val plan2 = RetouchFrameProcessor.buildPlan(
      "clip", 0L, explicit, RetouchEngineRegistry(), listOf(approximateMesh()), null
    )
    assertEquals(0.3f, plan2.maskFeather, 1e-6f)
  }

  @Test
  fun manualLightScalarsKeepTheFaceAlive() {
    // Fix (retouch audit B1, HIGH): the Relighting workspace's manual "Light Softness" /
    // "Light Range" sliders write ONLY the lighting scalars (softness / elevation / azimuth /
    // temperature / shadow / highlight). RetouchLightingState.isIdentity() used to compare just
    // intensities + positional lights, so a face carrying ONLY manual scalars reported identity,
    // withFaceState dropped it, encode() returned null and the slider snapped back on any clip
    // without a lighting tool or positional light. Every scalar must now keep the face alive.
    val base = RetouchState()
    val faceKey = RetouchState.FACE_PRIMARY
    val emptyFace = base.faceState(faceKey)

    val softness = emptyFace.copy(lighting = emptyFace.lighting.copy(softness = 0.9f))
    val elevation = emptyFace.copy(lighting = emptyFace.lighting.copy(elevation = 65f))
    val azimuth = emptyFace.copy(lighting = emptyFace.lighting.copy(azimuth = 210f))
    val temperature = emptyFace.copy(lighting = emptyFace.lighting.copy(temperature = -0.4f))
    val shadow = emptyFace.copy(lighting = emptyFace.lighting.copy(shadow = 0.8f))
    val highlight = emptyFace.copy(lighting = emptyFace.lighting.copy(highlight = 0.8f))

    for (face in listOf(softness, elevation, azimuth, temperature, shadow, highlight)) {
      val state = base.withFaceState(faceKey, face)
      assertFalse(
        "a face carrying only the manual light scalar " +
          "softness=${face.lighting.softness} elevation=${face.lighting.elevation} " +
          "azimuth=${face.lighting.azimuth} temperature=${face.lighting.temperature} " +
          "shadow=${face.lighting.shadow} highlight=${face.lighting.highlight} " +
          "must keep the whole state non-identity (else the edit is dropped and the slider snaps back)",
        state.isIdentity(),
      )
      // And the edit must survive a project round trip (encode must not return null).
      assertNotNull(RetouchStateCodec.encode(state))
    }

    // A face at the exact defaults must still count as identity (no zombie faces).
    assertTrue(base.isIdentity())
  }
}
