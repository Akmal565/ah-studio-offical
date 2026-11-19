package com.example.engine.retouch.skin

import com.example.engine.retouch.state.RetouchFaceState
import com.example.engine.retouch.state.RetouchState
import com.example.engine.retouch.state.RetouchStateCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for the Retouch Skin Presets live-preview pipeline.
 *
 * Background (audit doc `docs/RETOUCH_SKIN_PRESETS_PREVIEW_AUDIT_2026-11-19.md`, B1):
 * On the first skin-preset tap of a session, the compositor rendered BEFORE the async
 * mesh warming completed, so `RetouchDetection.meshesAt(blocking=false)` returned
 * `emptyList()`, `RetouchFrameProcessor.buildPlan` produced an empty plan, and
 * `RetouchStage.renderInternal` returned `srcTex` unchanged — the user saw the original
 * frame and concluded "the preset does nothing".
 *
 * The fix wraps `commitRetouch` with a synchronous background-thread mesh warm that
 * re-refreshes the preview once the mesh is cached. These tests pin the contract that
 * the data layer must satisfy for that fix to actually produce a visible change:
 *
 *  1. `RetouchStateCodec.encode(state)` MUST return non-null for a state carrying only
 *     `skinLook` (so `setClipRetouch` writes a real JSON, the StateFlow emits, the
 *     timeline's `retouchJson` differs from the previous value, and the compositor's
 *     `PreviewCoveragePolicy.retouchActive` returns true → compositor activates).
 *  2. `RetouchStateCodec.fingerprint(state)` MUST differ when `skinLook` changes
 *     (so the per-frame caches keyed on the fingerprint invalidate and the new plan
 *     actually re-rasterizes instead of being served from a stale cache).
 *  3. `RetouchFaceState.isIdentity()` MUST return false for a face carrying only
 *     `skinLook` (so `RetouchState.withFaceState` keeps the face in the map instead of
 *     dropping it as "no edit").
 *  4. `RetouchState.isIdentity()` MUST return false for a state with one such face
 *     (so `encode` produces a JSON and `setClipRetouch` writes a real value).
 *  5. `SkinRetouchEngine.buildForFace` MUST return a non-null plan for a face with the
 *     Natural preset at its default intensity (so the plan is non-empty when the mesh
 *     is cached, and the skin shader actually runs).
 *
 * Without any one of these, the second refreshCurrentFrame in commitRetouch would
 * still show the original frame even with a warm mesh, so the user's "preset does
 * nothing" report would persist.
 */
class RetouchSkinPreviewPipelineTest {

  @Test
  fun encodeProducesNonNullJsonForSkinLookOnlyState() {
    val face = RetouchFaceState(skinLook = "natural")
    val state = RetouchState(faces = mapOf(RetouchState.FACE_PRIMARY to face))
    assertFalse("state.isIdentity must be false for skin-look-only state", state.isIdentity())
    val json = RetouchStateCodec.encode(state)
    assertNotNull("encode must produce JSON for non-identity state", json)
    assertTrue("JSON must mention the preset id", json!!.contains("natural"))
  }

  @Test
  fun encodeReturnsNullForFullyIdentityState() {
    val state = RetouchState()
    assertTrue("default state must be identity", state.isIdentity())
    assertNull("encode must return null for identity state", RetouchStateCodec.encode(state))
  }

  @Test
  fun fingerprintDiffersWhenSkinLookChanges() {
    val faceA = RetouchFaceState(skinLook = "natural")
    val faceB = RetouchFaceState(skinLook = "smooth")
    val stateA = RetouchState(faces = mapOf(RetouchState.FACE_PRIMARY to faceA))
    val stateB = RetouchState(faces = mapOf(RetouchState.FACE_PRIMARY to faceB))
    assertNotEquals(
      "Fingerprint must differ when skinLook changes (so per-frame caches invalidate)",
      RetouchStateCodec.fingerprint(stateA),
      RetouchStateCodec.fingerprint(stateB),
    )
  }

  @Test
  fun fingerprintDiffersWhenSkinAdjustChanges() {
    val faceA = RetouchFaceState(skinLook = "natural", skinAdjust = emptyMap())
    val faceB = RetouchFaceState(skinLook = "natural", skinAdjust = mapOf("intensity" to 0.4f))
    val stateA = RetouchState(faces = mapOf(RetouchState.FACE_PRIMARY to faceA))
    val stateB = RetouchState(faces = mapOf(RetouchState.FACE_PRIMARY to faceB))
    assertNotEquals(
      "Fingerprint must differ when skinAdjust changes (slider drag invalidates caches)",
      RetouchStateCodec.fingerprint(stateA),
      RetouchStateCodec.fingerprint(stateB),
    )
  }

  @Test
  fun fingerprintStableForEqualStates() {
    val face = RetouchFaceState(skinLook = "natural", skinAdjust = mapOf("intensity" to 0.5f))
    val stateA = RetouchState(faces = mapOf(RetouchState.FACE_PRIMARY to face))
    val stateB = stateA.copy()
    assertEquals(
      "Fingerprint must be stable across equal states (no spurious invalidation)",
      RetouchStateCodec.fingerprint(stateA),
      RetouchStateCodec.fingerprint(stateB),
    )
  }

  @Test
  fun faceStateIsIdentityFalseForSkinLookOnly() {
    val face = RetouchFaceState(skinLook = "natural")
    assertFalse(
      "A face carrying only skinLook must NOT be identity, so withFaceState keeps it",
      face.isIdentity(),
    )
  }

  @Test
  fun faceStateIsIdentityTrueForNoSkinLook() {
    val face = RetouchFaceState()
    assertTrue(
      "A face with no skinLook and no other edit IS identity (gets dropped from the map)",
      face.isIdentity(),
    )
  }

  @Test
  fun stateIsIdentityFalseWhenOneFaceHasSkinLook() {
    val state = RetouchState(
      faces = mapOf(RetouchState.FACE_PRIMARY to RetouchFaceState(skinLook = "natural")),
    )
    assertFalse(state.isIdentity())
  }

  @Test
  fun buildForFaceReturnsNonNullPlanForNaturalPreset() {
    val face = RetouchFaceState(skinLook = "natural")
    val plan = SkinRetouchEngine.buildForFace(face, brushMaskIndex = -1)
    assertNotNull(
      "SkinRetouchEngine.buildForFace must return a non-null plan for the Natural preset " +
        "at its default intensity, so the skin shader actually runs on the second refresh",
      plan,
    )
    val p = plan!!
    assertTrue(
      "Plan must carry the preset's intensity as lookAmount (0.65 for Natural)",
      p.lookAmount > 0.5f,
    )
    assertTrue(
      "Plan's rendersSkin must be true so the skin pass executes",
      p.rendersSkin,
    )
    assertFalse(
      "Plan's isEmptyLookOnly must be false (lookAmount > 0 and texture terms > 0)",
      p.isEmptyLookOnly,
    )
  }

  @Test
  fun resolvedForNaturalPresetCarriesExpectedDefaults() {
    val face = RetouchFaceState(skinLook = "natural")
    val resolved = SkinLookPresets.resolvedFor(face)
    assertNotNull(resolved)
    val r = resolved!!
    assertEquals(0.65f, r.intensity, 0.001f)
    // Texture terms are scaled by intensity
    assertEquals(0.30f * 0.65f, r.smoothness, 0.001f)
    // Tone terms are absolute (NOT scaled by intensity); the shader's uLookAmount cross-fades
    assertEquals(0.10f, r.brightness, 0.001f)
    assertEquals(0.06f, r.warmth, 0.001f)
  }

  @Test
  fun applyPresetWritesSkinLookAndClearsAdjust() {
    val face = RetouchFaceState(skinLook = "smooth", skinAdjust = mapOf("intensity" to 0.4f))
    val updated = SkinLookPresets.applyPreset(face, "natural")
    assertEquals("natural", updated.skinLook)
    assertTrue(
      "applyPreset must clear skinAdjust so the new preset starts from its own recipe",
      updated.skinAdjust.isEmpty(),
    )
  }

  @Test
  fun applyPresetShortCircuitsWhenReTappingSamePresetWithNoAdjust() {
    val face = RetouchFaceState(skinLook = "natural", skinAdjust = emptyMap())
    val updated = SkinLookPresets.applyPreset(face, "natural")
    assertEquals(
      "Re-tap of the same preset with no slider edits must produce an equal face " +
        "(so applySkinPreset's `if (updated == fs) return false` short-circuits and avoids " +
        "a redundant commit)",
      face,
      updated,
    )
  }
}
