package com.example.engine.retouch.lighting

import com.example.engine.retouch.state.RelightKeyframe
import com.example.engine.retouch.state.RelightSource
import com.example.engine.retouch.state.RetouchFaceState
import com.example.engine.retouch.state.RetouchLightingState
import com.example.engine.retouch.state.RetouchState
import com.example.engine.retouch.state.RetouchStateCodec
import com.example.engine.retouch.video.RetouchFrameProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Positional relight engine verification (spec: "Fix Existing Light Size Limitation",
 * "Adjustable Light Radius & Spread", "Multiple Independent Light Sources", "Face Tracking and
 * Manual Position", "Keyframe Animation", "Undo/Redo and Project Persistence").
 *
 * The geometry, keyframe and persistence math is pure Kotlin, so the exact numbers the GPU
 * shader mirrors are locked here at JVM level. The shader-side mask independence is enforced
 * by toolchain/verify/verify_effect_shaders.py (LIGHT_FS binder contract).
 */
class RelightLightsEngineTest {

  // ---- keyframes ------------------------------------------------------------------------------

  @Test
  fun keyframesInterpolateLinearlyAndHoldAtTheBoundaries() {
    val frames = listOf(RelightKeyframe(0L, 0.2f), RelightKeyframe(1000L, 0.6f), RelightKeyframe(2000L, 1.0f))
    assertEquals(0.2f, RelightLights.evaluateKeyframes(frames, 0L, 9f), 1e-5f)
    assertEquals(0.4f, RelightLights.evaluateKeyframes(frames, 500L, 9f), 1e-5f)
    assertEquals(0.6f, RelightLights.evaluateKeyframes(frames, 1000L, 9f), 1e-5f)
    assertEquals(0.8f, RelightLights.evaluateKeyframes(frames, 1500L, 9f), 1e-5f)
    assertEquals(1.0f, RelightLights.evaluateKeyframes(frames, 5000L, 9f), 1e-5f)
    // Empty set falls back to the static value.
    assertEquals(0.7f, RelightLights.evaluateKeyframes(emptyList(), 100L, 0.7f), 1e-5f)
  }

  @Test
  fun keyframedIntensityDrivesThePlan() {
    val light = RelightSource(
      id = "l1",
      keyframes = mapOf(RelightSource.KEY_INTENSITY to listOf(RelightKeyframe(0L, 0.1f), RelightKeyframe(1000L, 1.1f))),
    )
    val atStart = RelightLights.build(light, 0L)!!
    val atEnd = RelightLights.build(light, 1000L)!!
    assertEquals(0.1f, atStart.intensity, 1e-4f)
    assertEquals(1.1f, atEnd.intensity, 1e-4f)
  }

  // ---- clamps ---------------------------------------------------------------------------------

  @Test
  fun corruptValuesAreClampedIntoTheDocumentedRanges() {
    val light = RelightSource(
      id = "l1",
      radius = 9f, spreadX = -2f, spreadY = 40f, intensity = 12f, feather = 3f, falloff = -1f,
    )
    val p = RelightLights.params(light, 0L)
    assertTrue(p.radius <= RelightLights.RADIUS_MAX)
    assertTrue(p.spreadX >= RelightLights.SPREAD_MIN)
    assertTrue(p.spreadY <= RelightLights.SPREAD_MAX)
    assertTrue(p.intensity in 0f..RelightLights.INTENSITY_MAX)
    assertTrue(p.feather in 0.02f..1f)
    assertTrue(p.falloff in 0f..1f)
  }

  // ---- positioning: face tracking vs manual ---------------------------------------------------

  @Test
  fun faceAnchoredOffsetScalesWithTheFaceAndManualPositionIgnoresTheFace() {
    val face = RelightSource(id = "f", mode = RelightSource.MODE_FACE, offsetX = 1.0f, offsetY = 0.5f)
    val manual = RelightSource(id = "m", mode = RelightSource.MODE_MANUAL, x = 0.25f, y = 0.75f)
    val pf = RelightLights.params(face, 0L)
    val pm = RelightLights.params(manual, 0L)
    // Small face (0.2 uv wide) vs large face (0.6 uv wide): the offset grows with the face.
    // Offset (1.0, 0.5) face-width units from center (0.5, 0.5).
    val (smallX, smallY) = RelightLights.resolvePosition(pf, 0.5f, 0.5f, 0.2f, 0.2f)
    val (largeX, largeY) = RelightLights.resolvePosition(pf, 0.5f, 0.5f, 0.6f, 0.6f)
    assertEquals(0.7f, smallX, 1e-4f) // 0.5 + 1.0*0.2
    assertEquals(0.6f, smallY, 1e-4f) // 0.5 + 0.5*0.2
    assertEquals(1.1f, largeX, 1e-4f) // 0.5 + 1.0*0.6
    assertEquals(0.8f, largeY, 1e-4f) // 0.5 + 0.5*0.6
    // Manual mode: the stored coordinates come back untouched, whatever the face does.
    val (mx, my) = RelightLights.resolvePosition(pm, 0.1f, 0.9f, 0.6f, 0.6f)
    assertEquals(0.25f, mx, 1e-6f)
    assertEquals(0.75f, my, 1e-6f)
  }

  @Test
  fun faceModePositionKeyframesAnimateTheOffset() {
    val light = RelightSource(
      id = "f",
      mode = RelightSource.MODE_FACE,
      offsetX = 0f,
      offsetY = 0f,
      keyframes = mapOf(
        RelightSource.KEY_POS_X to listOf(RelightKeyframe(0L, -1f), RelightKeyframe(1000L, 1f)),
        RelightSource.KEY_POS_Y to listOf(RelightKeyframe(0L, 0f), RelightKeyframe(1000L, 2f)),
      ),
    )
    val p0 = RelightLights.params(light, 0L)
    val p1 = RelightLights.params(light, 1000L)
    assertEquals(-1f, p0.offsetX, 1e-4f)
    assertEquals(1f, p1.offsetX, 1e-4f)
    assertEquals(0f, p0.offsetY, 1e-4f)
    assertEquals(2f, p1.offsetY, 1e-4f)
    val (x0, _) = RelightLights.resolvePosition(p0, 0.5f, 0.5f, 0.3f, 0.3f)
    val (x1, _) = RelightLights.resolvePosition(p1, 0.5f, 0.5f, 0.3f, 0.3f)
    assertEquals(0.2f, x0, 1e-4f)
    assertEquals(0.8f, x1, 1e-4f)
  }

  // ---- geometry -------------------------------------------------------------------------------

  @Test
  fun ellipseRatioMatchesTheShaderRotationConvention() {
    // 2:1 ellipse, no rotation: a point one horizontal half-extent out sits on the rim (1.0).
    val onRimX = RelightLights.ellipseRatio(0.4f, 0f, 0.4f, 0.2f, 0f)
    assertEquals(1f, onRimX, 1e-4f)
    val onRimY = RelightLights.ellipseRatio(0f, 0.2f, 0.4f, 0.2f, 0f)
    assertEquals(1f, onRimY, 1e-4f)
    // Rotating the ellipse 90 degrees swaps the axes: the point (0, 0.2) that sat ON the rim
    // unrotated is now halfway along the long (0.4) axis -> ratio 0.5, and the world-X point
    // (0.2, 0) now sits ON the rim. The engine must mirror the shader's exact rotation math.
    val rotated = RelightLights.ellipseRatio(0f, 0.2f, 0.4f, 0.2f, 90f)
    assertEquals(0.5f, rotated, 1e-3f)
    val swapped = RelightLights.ellipseRatio(0.2f, 0f, 0.4f, 0.2f, 90f)
    assertEquals(1f, swapped, 1e-3f)
  }

  @Test
  fun halfExtentsAreAspectCorrectedAgainstTheShorterSide() {
    val pl = RelightLights.build(light(radius = 0.5f, spreadX = 1f, spreadY = 2f))!!
    val (hx, hy) = RelightLayoutCache.halfExtents(pl, 1920, 1080)
    // Shorter side = 1080: radius 0.5 -> 540px -> 540/1920 = 0.28125 u-uv; vertical doubled.
    assertEquals(0.28125f, hx, 1e-4f)
    assertEquals(1f, hy, 1e-4f)
  }

  // ---- build / buildAll -----------------------------------------------------------------------

  private fun light(
    id: String = "l1",
    enabled: Boolean = true,
    intensity: Float = 0.7f,
    radius: Float = 0.32f,
    spreadX: Float = 1f,
    spreadY: Float = 1f,
    mode: String = RelightSource.MODE_FACE,
  ) = RelightSource(
    id = id,
    enabled = enabled,
    intensity = intensity,
    radius = radius,
    spreadX = spreadX,
    spreadY = spreadY,
    mode = mode,
  )

  @Test
  fun disabledAndZeroIntensityLightsContributeNothing() {
    assertNull(RelightLights.build(light(enabled = false), 0L))
    assertNull(RelightLights.build(light(intensity = 0f), 0L))
    assertNull(RelightLights.build(light(id = ""), 0L)) // invalid: blank id
  }

  @Test
  fun temperatureTintsTheLightColor() {
    val neutral = RelightLights.build(light(intensity = 1f), 0L)!!
    val warm = RelightLights.build(light(intensity = 1f).copy(temperature = 0.5f), 0L)!!
    assertTrue(warm.colorR > neutral.colorR)
    assertTrue(warm.colorB < neutral.colorB)
    val cool = RelightLights.build(light(intensity = 1f).copy(temperature = -0.5f), 0L)!!
    assertTrue(cool.colorB > neutral.colorB)
    assertTrue(cool.colorR < neutral.colorR)
  }

  @Test
  fun buildAllCapsAtTheShaderArraySizeAndSkipsInactive() {
    val many = (1..10).map { light(id = "l$it") }
    val built = RelightLights.buildAll(many, 0L)
    assertEquals(RelightLights.MAX_LIGHTS, built.size)
    assertEquals(6, built.size)
  }

  @Test
  fun independentLightsResolveIndependently() {
    val a = light(id = "a").copy(radius = 0.1f, offsetX = -1f)
    val b = light(id = "b").copy(radius = 0.5f, offsetX = 1f)
    val built = RelightLights.buildAll(listOf(a, b), 0L)
    assertEquals(2, built.size)
    assertNotEquals(built[0].offsetX, built[1].offsetX)
    assertNotEquals(built[0].radius, built[1].radius)
  }

  // ---- frame plan integration -----------------------------------------------------------------

  @Test
  fun lightingPlanIsProducedForLightsOnlyClips() {
    // No tool sliders touched - the lights alone must still produce a plan (the old contract
    // returned null when every slider was 0, which would have silenced the lights).
    val state = RetouchState(
      faces = mapOf("primary" to RetouchFaceState(lighting = RetouchLightingState(lights = listOf(light())))),
    )
    val plan = RetouchFrameProcessor.buildPlan("c", 0L, state, registry(), listOf(approximateMesh()), null, 0L)
    assertEquals(1, plan.faces.size)
    assertNotNull(plan.faces[0].lighting)
    assertEquals(1, plan.faces[0].lighting!!.lights.size)
  }

  @Test
  fun lightingPlanIsNullWithoutLightsOrTools() {
    val state = RetouchState()
    val plan = RetouchFrameProcessor.buildPlan("c", 0L, state, registry(), listOf(approximateMesh()), null, 0L)
    assertTrue(plan.faces.isEmpty() || plan.faces.all { it.lighting == null })
    assertNull(plan.manualLighting)
  }

  @Test
  fun manualPositionalLightBuildsManualLightingPlanEvenWhenNoFaceExists() {
    val manual = light(id = "bg", mode = RelightSource.MODE_MANUAL)
    val state = RetouchState(
      faces = mapOf("primary" to RetouchFaceState(lighting = RetouchLightingState(lights = listOf(manual)))),
    )
    val plan = RetouchFrameProcessor.buildPlan("c", 0L, state, registry(), emptyList(), null, 0L)
    assertFalse("manual light must keep plan non-empty with 0 detected faces", plan.isEmpty)
    assertNotNull(plan.manualLighting)
    assertEquals(1, plan.manualLighting!!.lights.size)
    assertEquals("bg", plan.manualLighting!!.lights[0].id)
  }

  @Test
  fun faceTrackedLightEmitsFallbackLightingWithoutFaces() {
    // Relighting is a clip-level choice: with NO detected face the light must still render on
    // every frame (resolved by the stage against the fallback face anchor) - only the
    // face-masked directional grade goes silent. The old contract (plan empty, lights dropped)
    // made relighting presets flicker on/off across the clip; it was removed intentionally.
    val faceBound = light(id = "f1", mode = RelightSource.MODE_FACE)
    val state = RetouchState(
      faces = mapOf("primary" to RetouchFaceState(lighting = RetouchLightingState(lights = listOf(faceBound)))),
    )
    val plan = RetouchFrameProcessor.buildPlan("c", 0L, state, registry(), emptyList(), null, 0L)
    assertNotNull("face-anchored light must ride the fallback path with 0 detected faces", plan.manualLighting)
    assertEquals(1, plan.manualLighting!!.lights.size)
    assertEquals("f1", plan.manualLighting!!.lights[0].id)
    assertTrue(plan.manualLighting!!.lights[0].bindFace)
    assertFalse(plan.isEmpty)
  }

  @Test
  fun faceAnchoredLightIsNotDuplicatedIntoManualLightingWhenFaceIsDetected() {
    // When a face plan successfully emits the light, the fallback path must NOT emit it again.
    val faceBound = light(id = "f1", mode = RelightSource.MODE_FACE)
    val state = RetouchState(
      faces = mapOf("primary" to RetouchFaceState(lighting = RetouchLightingState(lights = listOf(faceBound)))),
    )
    val plan = RetouchFrameProcessor.buildPlan("c", 0L, state, registry(), listOf(approximateMesh()), null, 0L)
    assertEquals(1, plan.faces.size)
    assertEquals(1, plan.faces[0].lighting!!.lights.size)
    assertNull("light already owned by a face plan must not also be in the fallback plan", plan.manualLighting)
  }

  @Test
  fun mixedModeLightsBothRenderWithoutFaces() {
    val faceBound = light(id = "f1", mode = RelightSource.MODE_FACE)
    val manual = light(id = "m1", mode = RelightSource.MODE_MANUAL)
    val state = RetouchState(
      faces = mapOf("primary" to RetouchFaceState(lighting = RetouchLightingState(lights = listOf(faceBound, manual)))),
    )
    val plan = RetouchFrameProcessor.buildPlan("c", 0L, state, registry(), emptyList(), null, 0L)
    assertNotNull(plan.manualLighting)
    assertEquals(listOf("f1", "m1"), plan.manualLighting!!.lights.map { it.id })
    assertFalse(plan.isEmpty)
  }

  @Test
  fun relightingSurvivesBodyPoseOpsWithoutFaceMesh() {
    val state = RetouchState(faces = mapOf("primary" to RetouchFaceState(
      body = mapOf("arm_slim" to 0.8f),
      lighting = RetouchLightingState(lights = listOf(light(id = "f1", mode = RelightSource.MODE_FACE))),
    )))
    val pose = com.example.engine.effects.BodyPose(
      leftShoulder = com.ahstudio.face.core.Vec2(0.3f, 0.4f), rightShoulder = null,
      leftHip = null, rightHip = null, leftKnee = null, rightKnee = null,
      leftAnkle = null, rightAnkle = null,
      leftElbow = com.ahstudio.face.core.Vec2(0.2f, 0.6f),
    )
    val plan = RetouchFrameProcessor.buildPlan("c", 1000L, state, registry(), emptyList(), pose, 1000L)
    assertNotNull(plan.manualLighting)
    assertEquals("f1", plan.manualLighting!!.lights.single().id)
    assertTrue(plan.notes.any { it.contains("body reshape skipped") })
  }

  @Test
  fun faceFallbackAnchorDefaultsAndHold() {
    RelightLayoutCache.clear()
    val fb = RelightLayoutCache.faceFallbackFor("clipA")
    assertEquals(RelightLayoutCache.FALLBACK_FACE_CENTER_X, fb.faceCenterX, 1e-6f)
    assertEquals(RelightLayoutCache.FALLBACK_FACE_CENTER_Y, fb.faceCenterY, 1e-6f)
    assertEquals(RelightLayoutCache.FALLBACK_FACE_WIDTH_UV, fb.faceWidthUv, 1e-6f)
    assertEquals(RelightLayoutCache.FALLBACK_FACE_HEIGHT_UV, fb.faceHeightUv, 1e-6f)
    // A clip-matched layout (where the face was last seen) becomes the held fallback.
    RelightLayoutCache.publish(
      RelightLayoutCache.Layout(
        lights = emptyList(),
        faceCenterX = 0.3f, faceCenterY = 0.7f, faceWidthUv = 0.22f, faceHeightUv = 0.31f,
        frameWidth = 1920, frameHeight = 1080, clipId = "clipA",
      )
    )
    val held = RelightLayoutCache.faceFallbackFor("clipA")
    assertEquals(0.3f, held.faceCenterX, 1e-6f)
    assertEquals(0.7f, held.faceCenterY, 1e-6f)
    assertEquals(0.22f, held.faceWidthUv, 1e-6f)
    // A DIFFERENT clip does not inherit clipA's anchor.
    val other = RelightLayoutCache.faceFallbackFor("clipB")
    assertEquals(RelightLayoutCache.FALLBACK_FACE_CENTER_X, other.faceCenterX, 1e-6f)
    RelightLayoutCache.clear()
  }

  @Test
  fun layoutCacheTracksGenerationAndClearsPerClip() {
    RelightLayoutCache.clear()
    val g0 = RelightLayoutCache.generation()
    RelightLayoutCache.publish(
      RelightLayoutCache.Layout(
        lights = listOf(
          RelightLayoutCache.Resolved(
            id = "l1", x = 0.5f, y = 0.5f, halfX = 0.2f, halfY = 0.2f,
            rotationDeg = 0f, intensity = 0.8f, enabled = true, bindFace = false, colorArgb = -1,
          )
        ),
        // Face geometry + frame aspect the Layout now carries alongside the lights; the light is
        // not face-bound, so the values only have to be internally consistent for the cache test.
        faceCenterX = 0.5f,
        faceCenterY = 0.45f,
        faceWidthUv = 0.30f,
        faceHeightUv = 0.40f,
        frameWidth = 1920,
        frameHeight = 1080,
        clipId = "clipA",
      )
    )
    val g1 = RelightLayoutCache.generation()
    assertTrue(g1 > g0)
    assertEquals("clipA", RelightLayoutCache.current()?.clipId)

    // Clearing another clip leaves clipA intact.
    RelightLayoutCache.clearForClip("clipB")
    assertNotNull(RelightLayoutCache.current())
    assertEquals(g1, RelightLayoutCache.generation())

    // Clearing clipA clears current() and advances generation.
    RelightLayoutCache.clearForClip("clipA")
    assertNull(RelightLayoutCache.current())
    assertTrue(RelightLayoutCache.generation() > g1)
  }

  // ---- persistence ----------------------------------------------------------------------------

  @Test
  fun lightsSurviveProjectSaveAndReopen() {
    val light = RelightSource(
      id = "key1",
      name = "Key light",
      mode = RelightSource.MODE_MANUAL,
      x = 0.3f, y = 0.6f,
      radius = 0.44f, spreadX = 1.7f, spreadY = 0.8f, rotation = -22.5f,
      feather = 0.6f, falloff = 0.35f, intensity = 1.2f, temperature = 0.2f,
      colorArgb = 0xFFE9D5B8,
      keyframes = mapOf(
        RelightSource.KEY_RADIUS to listOf(RelightKeyframe(0L, 0.1f), RelightKeyframe(2000L, 0.8f)),
        RelightSource.KEY_INTENSITY to listOf(RelightKeyframe(0L, 1.4f), RelightKeyframe(2000L, 0.2f)),
      ),
    )
    val state = RetouchState(
      faces = mapOf("primary" to RetouchFaceState(lighting = RetouchLightingState(lights = listOf(light)))),
    )
    val json = RetouchStateCodec.encode(state)
    assertNotNull(json)
    val restored = RetouchStateCodec.decode(json)
    val back = restored.faceState("primary").lighting.lights.single()
    assertEquals("key1", back.id)
    assertEquals("Key light", back.name)
    assertEquals(RelightSource.MODE_MANUAL, back.mode)
    assertEquals(0.3f, back.x, 1e-5f)
    assertEquals(0.6f, back.y, 1e-5f)
    assertEquals(0.44f, back.radius, 1e-5f)
    assertEquals(1.7f, back.spreadX, 1e-5f)
    assertEquals(0.8f, back.spreadY, 1e-5f)
    assertEquals(-22.5f, back.rotation, 1e-3f)
    assertEquals(0.6f, back.feather, 1e-5f)
    assertEquals(0.35f, back.falloff, 1e-5f)
    assertEquals(1.2f, back.intensity, 1e-5f)
    assertEquals(0.2f, back.temperature, 1e-5f)
    assertEquals(0xFFE9D5B8, back.colorArgb)
    assertEquals(2, back.keyframes.size)
    assertEquals(0.8f, RelightLights.evaluateKeyframes(back.keyframes[RelightSource.KEY_RADIUS]!!, 2000L, 0f), 1e-5f)
  }

  @Test
  fun legacyJsonWithoutLightsDecodesUnchanged() {
    // A project saved before the relight upgrade must decode and stay identity-clean.
    val legacy = """{"version":1,"faces":{"primary":{"skin":{"smooth":0.5}}}}"""
    val state = RetouchStateCodec.decode(legacy)
    assertEquals(0.5f, state.faceState("primary").skin["smooth"]!!, 1e-6f)
    assertTrue(state.faceState("primary").lighting.lights.isEmpty())
    assertFalse(state.isIdentity())
  }

  @Test
  fun aDisabledLightStillPersistsForReopen() {
    val state = RetouchState(
      faces = mapOf(
        "primary" to RetouchFaceState(
          lighting = RetouchLightingState(lights = listOf(light(intensity = 0.9f).copy(enabled = false))),
        ),
      ),
    )
    val restored = RetouchStateCodec.decode(RetouchStateCodec.encode(state))
    val back = restored.faceState("primary").lighting.lights.single()
    assertFalse(back.enabled)
    assertEquals(0.9f, back.intensity, 1e-5f)
  }

  @Test
  fun fingerprintChangesWhenALightChanges() {
    fun stateWith(radius: Float) = RetouchState(
      faces = mapOf(
        "primary" to RetouchFaceState(
          lighting = RetouchLightingState(lights = listOf(light(radius = radius))),
        ),
      ),
    )
    assertNotEquals(
      RetouchStateCodec.fingerprint(stateWith(0.2f)),
      RetouchStateCodec.fingerprint(stateWith(0.6f)),
    )
  }

  @Test
  fun aLightAtDefaultButPositiveIntensityIsNotIdentity() {
    // A freshly added default light RENDERS (intensity 0.7): it must never be dropped from
    // the project JSON as if it were a no-op.
    val state = RetouchState(
      faces = mapOf("primary" to RetouchFaceState(lighting = RetouchLightingState(lights = listOf(light())))),
    )
    assertNotNull(RetouchStateCodec.encode(state))
  }

  // ---- helpers --------------------------------------------------------------------------------

  private fun registry() = com.example.engine.retouch.core.RetouchEngineRegistry()

  private fun trackedFace() = com.ahstudio.face.core.TrackedFace(
    trackId = com.ahstudio.face.core.FaceTrackId(1), detectorTrackId = 1, timestampUs = 0L,
    bounds = com.ahstudio.face.core.FaceBounds(0.3f, 0.2f, 0.7f, 0.8f),
    rotation = com.ahstudio.face.core.FaceRotation(0f, 0f, 0f),
    landmarks = com.ahstudio.face.core.FaceLandmarks(emptyMap()),
    classification = null, confidence = 0.95f, state = com.ahstudio.face.core.FaceTrackState.DETECTED,
    interOcular = 0.12f,
  )

  private fun approximateMesh() =
    com.example.engine.retouch.mesh.RetouchFallbackMesh.fromTrackedFace(trackedFace(), "face_1")
}

