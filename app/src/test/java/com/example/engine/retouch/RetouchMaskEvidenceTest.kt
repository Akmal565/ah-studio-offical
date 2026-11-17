package com.example.engine.retouch

import com.ahstudio.face.core.FaceBounds
import com.ahstudio.face.core.FaceLandmarks
import com.ahstudio.face.core.FaceRotation
import com.ahstudio.face.core.FaceTrackId
import com.ahstudio.face.core.FaceTrackState
import com.ahstudio.face.core.TrackedFace
import com.example.engine.retouch.core.RetouchConfig
import com.example.engine.retouch.core.RetouchMaskBaker
import com.example.engine.retouch.core.RetouchPresets
import com.example.engine.retouch.mesh.RetouchFallbackMesh
import com.example.engine.retouch.state.RetouchFaceState
import com.example.engine.retouch.state.RetouchState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Skin-segmentation mask EVIDENCE tests: the baked mask must have real, LOCALIZED coverage and
 * real feature exclusions. These lock the fillEllipseBand fix - the under-eye and teeth band
 * radii used to be clamped in NORMALIZED space (`coerceAtLeast(1f)` before the edge scale), so
 * every band smaller than 2.0 (all of them) became texture-wide and the Dark Circles / teeth
 * masks covered the WHOLE FRAME (65536/65536 px measured before the fix).
 */
class RetouchMaskEvidenceTest {

  private fun trackedFace() = TrackedFace(
    trackId = FaceTrackId(1), detectorTrackId = 1, timestampUs = 0L,
    bounds = FaceBounds(0.3f, 0.2f, 0.7f, 0.8f),
    rotation = FaceRotation(0f, 0f, 0f),
    landmarks = FaceLandmarks(emptyMap()),
    classification = null, confidence = 0.95f, state = FaceTrackState.DETECTED,
    interOcular = 0.12f,
  )

  private fun approximateMesh() = RetouchFallbackMesh.fromTrackedFace(trackedFace(), "face_1")

  private class Counts(val skin: Int, val eye: Int, val lip: Int, val brow: Int, val underEye: Int, val leaked: Int)

  private fun bakeAndCount(): Counts {
    val edge = RetouchConfig.MASK_TEXTURE_EDGE
    val bake = RetouchMaskBaker.bake(approximateMesh(), edge, 7L)
    var skin = 0; var eye = 0; var lip = 0; var underEye = 0; var leaked = 0
    var o = 0
    for (i in 0 until edge * edge) {
      val r = bake.tex1[o].toInt() and 0xFF
      val g = bake.tex1[o + 1].toInt() and 0xFF
      val b = bake.tex1[o + 2].toInt() and 0xFF
      val a = bake.tex1[o + 3].toInt() and 0xFF
      if (r > 128) skin++
      if (g > 128) eye++
      if (b > 128) lip++
      if (a > 128) underEye++
      if (g > 200 && r > 200) leaked++ // protected feature pixel must not be skin
      o += 4
    }
    var brow = 0
    var o2 = 1 // tex2 G channel
    for (i in 0 until edge * edge) {
      if ((bake.tex2[o2].toInt() and 0xFF) > 128) brow++
      o2 += 4
    }
    return Counts(skin, eye, lip, brow, underEye, leaked)
  }

  @Test
  fun skinMaskHasRealLocalizedCoverage() {
    val edge = RetouchConfig.MASK_TEXTURE_EDGE
    val c = bakeAndCount()
    // Evidence line (captured in CI test XML) - the real segmentation numbers.
    println("SKIN_MASK_EVIDENCE edge=$edge skinPx=${c.skin} eyePx=${c.eye} lipPx=${c.lip} " +
      "browPx=${c.brow} underEyePx=${c.underEye} leaked=${c.leaked}")
    assertTrue("skin mask is EMPTY (${c.skin} px) - no skin preset could ever render",
      c.skin > edge * edge * 0.05f)
    assertTrue("skin mask is full-frame (${c.skin} px) - the exclusions collapsed",
      c.skin < edge * edge * 0.60f)
    assertTrue("eye mask empty (${c.eye} px)", c.eye > 50)
    assertTrue("lip mask empty (${c.lip} px)", c.lip > 50)
    assertTrue("brow mask empty (${c.brow} px)", c.brow > 50)
    assertEquals("feature pixels leaked into the skin mask (${c.leaked} px) - eyes/lips/brows " +
      "would be smoothed", 0, c.leaked)
  }

  @Test
  fun underEyeBandIsLocalizedNotFullFrame() {
    val edge = RetouchConfig.MASK_TEXTURE_EDGE
    val c = bakeAndCount()
    assertTrue(
      "under-eye band must exist and stay a SMALL LOCALIZED region " +
        "(underEyePx=${c.underEye} skinPx=${c.skin} of ${edge * edge}) - a full-frame band " +
        "(before the fillEllipseBand fix: 65536 px) lifts dark pixels across the whole video",
      c.underEye in 1..(c.skin / 2),
    )
  }

  @Test
  fun teethMaskIsLocalizedNotFullFrame() {
    val edge = RetouchConfig.MASK_TEXTURE_EDGE
    val mesh = approximateMesh()
    val bake = RetouchMaskBaker.bake(mesh, edge, 7L)
    var teeth = 0
    var o = 0 // tex2 R channel
    for (i in 0 until edge * edge) {
      if ((bake.tex2[o].toInt() and 0xFF) > 128) teeth++
      o += 4
    }
    assertTrue(
      "teeth mask must be a small inner-mouth region (teethPx=$teeth of ${edge * edge}) - " +
        "a full-frame mask whitened every pale pixel of the video",
      teeth in 1..(edge * edge / 10),
    )
  }

  // ---- skin preset REPLACE semantics (single active look) ---------------------------

  @Test
  fun applyingPresetBReplacesPresetAStateKeys() {
    val faceKey = RetouchState.FACE_PRIMARY
    val withA = RetouchPresets.applyToState(
      RetouchState(), faceKey, RetouchPresets.configFor("smooth")!!,
    )
    assertTrue(withA.faceState(faceKey).skin.containsKey("smooth"))
    // replaceSkinLook carries the new look's skin values too (the ViewModel then commits the
    // result after applyToState re-applies them) - one transaction, one undo step.
    val withB = RetouchPresets.replaceSkinLook(
      withA, faceKey, RetouchPresets.configFor("tone_even")!!,
    )
    assertTrue("previous skin preset's key must be removed from state (its check badge clears)",
      !withB.faceState(faceKey).skin.containsKey("smooth"))
    assertTrue("new preset's key must be present after replace",
      withB.faceState(faceKey).skin.containsKey("tone_even"))
  }

  @Test
  fun replaceKeepsBrushDrivenSkinWorkAndNewPresetKeys() {
    val faceKey = RetouchState.FACE_PRIMARY
    val current = RetouchFaceState(
      skin = mapOf("smooth" to 0.55f, "localized" to 0.8f), // previous look + brush work
    )
    val state = RetouchState(faces = mapOf(faceKey to current))
    val replaced = RetouchPresets.replaceSkinLook(state, faceKey, RetouchPresets.configFor("acne")!!)
    val skin = replaced.faceState(faceKey).skin
    assertEquals("brush tool value must survive the preset switch", 0.8f, skin["localized"]!!, 1e-4f)
    assertTrue("previous look must be removed", !skin.containsKey("smooth"))
    assertEquals("new look present", 0.65f, skin["acne"]!!, 1e-4f)
  }

  @Test
  fun replaceIsIdempotentForTheSameLook() {
    val faceKey = RetouchState.FACE_PRIMARY
    val config = RetouchPresets.configFor("wrinkle")!!
    val once = RetouchPresets.applyToState(
      RetouchPresets.replaceSkinLook(RetouchState(), faceKey, config), faceKey, config,
    )
    val twice = RetouchPresets.applyToState(
      RetouchPresets.replaceSkinLook(once, faceKey, config), faceKey, config,
    )
    assertEquals(once, twice)
  }

  @Test
  fun nonSkinPresetTapDoesNotTouchTheSkinMap() {
    val faceKey = RetouchState.FACE_PRIMARY
    val state = RetouchState(faces = mapOf(faceKey to RetouchFaceState(skin = mapOf("smooth" to 0.55f))))
    val replaced = RetouchPresets.replaceSkinLook(state, faceKey, RetouchPresets.configFor("slim")!!)
    assertEquals(state, replaced)
  }

  // ---- gallery badge semantics: ONE check = the ACTIVE skin look (task §1) ------------

  @Test
  fun onePresetTapBadgesOnlyItsOwnCardNotEverySharedComponent() {
    val faceKey = RetouchState.FACE_PRIMARY
    // "Adaptive Smooth" writes smooth=0.5 + adaptive=0.7. The old per-key intensity badge lit
    // BOTH the "Adaptive Smooth" and the bare "Smooth" card from this one tap - the reported
    // "multiple presets show a check at the same time" screenshot bug.
    val state = RetouchPresets.applyToState(
      RetouchState(), faceKey, RetouchPresets.configFor("adaptive")!!,
    )
    assertTrue("the tapped preset's card must show the applied badge",
      RetouchPresets.isSkinLookActive(state, faceKey, "adaptive"))
    assertFalse("a preset whose keys are only COMPONENTS of the active look must NOT badge",
      RetouchPresets.isSkinLookActive(state, faceKey, "smooth"))
    assertFalse("unrelated skin preset must not badge",
      RetouchPresets.isSkinLookActive(state, faceKey, "pores"))
  }

  @Test
  fun lookBadgeClearsWhenASliderDriftsTheStateAwayFromThePreset() {
    val faceKey = RetouchState.FACE_PRIMARY
    val config = RetouchPresets.configFor("smooth")!!
    val applied = RetouchPresets.applyToState(RetouchState(), faceKey, config)
    assertTrue(RetouchPresets.isSkinLookActive(applied, faceKey, "smooth"))
    val drifted = applied.withFaceState(
      faceKey,
      applied.faceState(faceKey).copy(skin = mapOf("smooth" to 0.2f)),
    )
    assertFalse("badge must follow the actual engine state, not the last tap",
      RetouchPresets.isSkinLookActive(drifted, faceKey, "smooth"))
  }

  @Test
  fun lookBadgeSurvivesBrushDrivenSkinWork() {
    val faceKey = RetouchState.FACE_PRIMARY
    val applied = RetouchPresets.applyToState(
      RetouchState(), faceKey, RetouchPresets.configFor("localized")!!,
    )
    assertTrue("brush-driven look with its strokes absent still badges its own card",
      RetouchPresets.isSkinLookActive(applied, faceKey, "localized"))
    val withExtraKey = applied.withFaceState(
      faceKey,
      applied.faceState(faceKey).copy(skin = applied.faceState(faceKey).skin + ("smooth" to 0.4f)),
    )
    assertFalse("an extra non-brush skin key means the state is no longer the preset look",
      RetouchPresets.isSkinLookActive(withExtraKey, faceKey, "localized"))
  }

  @Test
  fun nonSkinUnknownAndEmptyStatesNeverBadge() {
    val faceKey = RetouchState.FACE_PRIMARY
    val faceState = RetouchPresets.applyToState(
      RetouchState(), faceKey, RetouchPresets.configFor("slim")!!,
    )
    assertFalse(RetouchPresets.isSkinLookActive(faceState, faceKey, "slim"))
    val skinState = RetouchPresets.applyToState(
      RetouchState(), faceKey, RetouchPresets.configFor("smooth")!!,
    )
    assertFalse("unknown ids never badge", RetouchPresets.isSkinLookActive(skinState, faceKey, "no_such_preset"))
    assertFalse("select-only presets never badge", RetouchPresets.isSkinLookActive(skinState, faceKey, "master"))
    assertFalse("empty skin map never badges", RetouchPresets.isSkinLookActive(RetouchState(), faceKey, "smooth"))
  }
}
