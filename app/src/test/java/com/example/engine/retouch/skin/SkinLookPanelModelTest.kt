package com.example.engine.retouch.skin

import com.example.engine.retouch.state.RetouchFaceState
import com.example.engine.retouch.state.RetouchState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Locks the PANEL MODEL of the Skin Presets row (`SkinLookPanel`).
 *
 * Why this suite exists: the preset row and its ten sliders used to compute their own slider
 * position, readout, signed/unsigned split and card swatch inside the Compose file. Nothing
 * could execute that, so a wrong constant (e.g. the old `value * 50f + 50f` applied to an
 * unsigned key, or a swatch formula that ignored `skinTone`) shipped silently. The panel model
 * is the single source the composable renders, so it is locked here against
 * [SkinLookPresets] - never against a copy of the numbers.
 */
class SkinLookPanelModelTest {

  // ---- fixtures -----------------------------------------------------------------------------

  private fun faceWith(presetId: String?, vararg adjust: Pair<String, Float>): RetouchFaceState {
    var face = RetouchFaceState()
    if (presetId != null) face = SkinLookPresets.applyPreset(face, presetId)
    for ((k, v) in adjust) face = SkinLookPresets.setAdjustment(face, k, v)
    return face
  }

  // ---- 1. slider rows -----------------------------------------------------------------------

  @Test
  fun sliderRowsCoverEveryAdjustmentKeyExactlyOnceInPanelOrder() {
    val rows = SkinLookPanel.sliderRows(faceWith("golden"))
    assertEquals(
      "the panel must emit exactly one row per declared adjustment, in declared order",
      SkinLookPresets.ADJUSTMENT_KEYS, rows.map { it.key },
    )
    assertEquals(
      SkinLookPresets.ADJUSTMENT_KEYS.size, rows.map { it.key }.toSet().size,
    )
    for (row in rows) {
      assertEquals("label of ${row.key}", SkinLookPresets.ADJUSTMENT_LABELS[row.key], row.label)
      assertEquals(
        "signed flag of ${row.key} must come from the one declaration",
        row.key in SkinLookPresets.SIGNED_ADJUSTMENTS, row.signed,
      )
    }
  }

  @Test
  fun noPresetShowsNoAdjustmentValues() {
    // adjustmentValue() reports 0 for every key without a preset, and the panel hides the block.
    val rows = SkinLookPanel.sliderRows(RetouchFaceState())
    assertTrue("no preset -> no adjustment block", !SkinLookPanel.hasActivePreset(RetouchFaceState()))
    assertTrue(rows.all { it.value == 0f })
  }

  @Test
  fun sliderPositionsMatchTheSignedAndMagnitudeRanges() {
    val rows = SkinLookPanel.sliderRows(
      faceWith(
        "natural",
        SkinLookPresets.ADJ_INTENSITY to 1f,      // magnitude 1  -> 100
        SkinLookPresets.ADJ_EXPOSURE to -1f,      // signed   -1  -> 0
        SkinLookPresets.ADJ_CONTRAST to 0f,       // signed    0  -> 50 (neutral)
        SkinLookPresets.ADJ_WARMTH to 1f,         // signed   +1  -> 100
      ),
    ).associateBy { it.key }

    assertEquals(100f, rows.getValue(SkinLookPresets.ADJ_INTENSITY).slider, 1e-4f)
    assertEquals(0f, rows.getValue(SkinLookPresets.ADJ_EXPOSURE).slider, 1e-4f)
    assertEquals(50f, rows.getValue(SkinLookPresets.ADJ_CONTRAST).slider, 1e-4f)
    assertEquals(100f, rows.getValue(SkinLookPresets.ADJ_WARMTH).slider, 1e-4f)
    // ... and every slider is inside the travel the panel draws.
    for (row in rows.values) {
      assertTrue("${row.key} slider out of range: ${row.slider}", row.slider in 0f..SkinLookPanel.SLIDER_MAX)
    }
  }

  @Test
  fun sliderToValueIsTheExactInverseOfTheSliderPosition() {
    for (key in SkinLookPresets.ADJUSTMENT_KEYS) {
      val samples = listOf(0f, 0.25f, 0.5f, 0.75f, 1f)
      for (magnitude in samples) {
        val engine = if (key in SkinLookPresets.SIGNED_ADJUSTMENTS) magnitude * 2f - 1f else magnitude
        val row = SkinLookPanel.SliderRow(key, key, key in SkinLookPresets.SIGNED_ADJUSTMENTS, engine)
        assertEquals(
          "$key: slider position -> engine value must return $engine",
          engine, SkinLookPanel.sliderToValue(key, row.slider), 1e-4f,
        )
      }
    }
  }

  @Test
  fun sliderToValueClampsSliderTravelToTheEngineRange() {
    for (key in SkinLookPresets.ADJUSTMENT_KEYS) {
      val lo = SkinLookPanel.sliderToValue(key, -500f)
      val hi = SkinLookPanel.sliderToValue(key, 500f)
      val signed = key in SkinLookPresets.SIGNED_ADJUSTMENTS
      assertEquals("$key low clamp", if (signed) -1f else 0f, lo, 1e-6f)
      assertEquals("$key high clamp", 1f, hi, 1e-6f)
    }
  }

  @Test
  fun readoutFormatIsPercentForMagnitudeAndSignedNumberForSignedKeys() {
    val intensity = SkinLookPanel.SliderRow(SkinLookPresets.ADJ_INTENSITY, "Intensity", false, 0.42f)
    assertEquals("42%", intensity.readout)
    val exposure = SkinLookPanel.SliderRow(SkinLookPresets.ADJ_EXPOSURE, "Exposure", true, -0.35f)
    assertEquals("-35", exposure.readout)
    val neutral = SkinLookPanel.SliderRow(SkinLookPresets.ADJ_TINT, "Tint", true, 0f)
    assertEquals("0", neutral.readout)
  }

  // ---- 2. preset cards ----------------------------------------------------------------------

  @Test
  fun presetCardsCoverTheWholeCatalogInPanelOrder() {
    val cards = SkinLookPanel.presetCards(faceWith("beauty"))
    assertEquals(SkinLookPresets.IDS, cards.map { it.id })
    assertEquals(SkinLookPresets.ALL.map { it.label }, cards.map { it.label })
    for (card in cards) assertNotNull("swatch of ${card.id}", card.swatchRgb)
  }

  @Test
  fun exactlyOneCardIsAppliedAndItIsTheSelectedOne() {
    for (preset in SkinLookPresets.ALL) {
      val cards = SkinLookPanel.presetCards(faceWith(preset.id))
      val applied = cards.filter { it.applied }
      val selected = cards.filter { it.selected }
      assertEquals("preset ${preset.id}: exactly one card may badge", 1, applied.size)
      assertEquals("preset ${preset.id}: exactly one card is selected", 1, selected.size)
      assertEquals(preset.id, applied.single().id)
      assertEquals(preset.id, selected.single().id)
    }
  }

  @Test
  fun intensityZeroKeepsTheSelectionButDropsTheBadge() {
    val cards = SkinLookPanel.presetCards(faceWith("rosy", SkinLookPresets.ADJ_INTENSITY to 0f))
    assertEquals("selection is kept so the slider can be raised again", "rosy", cards.single { it.selected }.id)
    assertTrue("an intensity-0 preset must not badge", cards.none { it.applied })
  }

  @Test
  fun noPresetMeansNoSelectionAndNoBadge() {
    val cards = SkinLookPanel.presetCards(RetouchFaceState())
    assertTrue(cards.none { it.selected })
    assertTrue(cards.none { it.applied })
  }

  // ---- 3. swatch is a real legend of the recipe ----------------------------------------------

  @Test
  fun everySwatchIsADistinctInGamutColour() {
    val swatches = SkinLookPresets.ALL.map { it.id to SkinLookPanel.swatchRgb(it) }
    val seen = HashMap<Int, String>()
    for ((id, rgb) in swatches) {
      assertTrue("$id swatch has an out-of-range channel: ${Integer.toHexString(rgb)}",
        rgb in 0x000000..0xFFFFFF)
      val previous = seen.put(rgb, id)
      assertNull("$id and $previous render the SAME swatch - one card is a placeholder", previous)
    }
  }

  @Test
  fun swatchFollowsTheRecipesOwnToneTerms() {
    val base = SkinLookPresets.byId("natural")!!
    fun rgb(r: Int) = Triple((r shr 16) and 0xFF, (r shr 8) and 0xFF, r and 0xFF)

    val warm = rgb(SkinLookPanel.swatchRgb(base.copy(warmth = 1f)))
    val cool = rgb(SkinLookPanel.swatchRgb(base.copy(warmth = -1f)))
    assertTrue("positive warmth must raise red", warm.first > cool.first)
    assertTrue("positive warmth must lower blue", warm.third < cool.third)

    val bright = rgb(SkinLookPanel.swatchRgb(base.copy(brightness = 1f)))
    val dim = rgb(SkinLookPanel.swatchRgb(base.copy(brightness = 0f)))
    assertTrue("brightness must lift all channels", bright.first > dim.first && bright.third > dim.third)

    val magenta = rgb(SkinLookPanel.swatchRgb(base.copy(tint = 1f)))
    val green = rgb(SkinLookPanel.swatchRgb(base.copy(tint = -1f)))
    assertTrue("positive tint must lower green", magenta.second < green.second)

    val tan = rgb(SkinLookPanel.swatchRgb(base.copy(skinTone = 1f)))
    val pale = rgb(SkinLookPanel.swatchRgb(base.copy(skinTone = -1f)))
    assertTrue("tan skin tone must raise red", tan.first > pale.first)
    assertTrue("tan skin tone must lower blue", tan.third < pale.third)
  }

  @Test
  fun swatchIsDeterministic() {
    for (preset in SkinLookPresets.ALL) {
      assertEquals(
        "swatch of ${preset.id} must be a pure function of its recipe",
        SkinLookPanel.swatchRgb(preset), SkinLookPanel.swatchRgb(preset),
      )
    }
  }

  // ---- 4. panel <-> engine agreement ---------------------------------------------------------

  @Test
  fun panelValuesRoundTripThroughTheEngineState() {
    // What the slider writes (sliderToValue) must come back out of the state exactly, for every
    // key and every preset: the panel can never show a value the engine did not store.
    for (preset in SkinLookPresets.ALL) {
      for (key in SkinLookPresets.ADJUSTMENT_KEYS) {
        val target = SkinLookPanel.sliderToValue(key, 23f)
        val face = SkinLookPresets.setAdjustment(faceWith(preset.id), key, target)
        assertEquals(
          "${preset.id}/$key: engine value must read back unchanged",
          target, SkinLookPresets.adjustmentValue(face, key), 2e-3f,
        )
        // ... and the row the panel draws reports the same value.
        val row = SkinLookPanel.sliderRows(face).single { it.key == key }
        assertEquals("${preset.id}/$key row value", target, row.value, 2e-3f)
      }
    }
  }

  @Test
  fun panelIsStatelessAcrossFacesAndClips() {
    // Two faces, two presets: the rows come from the face they are given, never from a cache.
    val a = faceWith("golden")
    val b = faceWith("fair")
    val rowsA = SkinLookPanel.sliderRows(a).associate { it.key to it.value }
    val rowsB = SkinLookPanel.sliderRows(b).associate { it.key to it.value }
    assertEquals(SkinLookPresets.byId("golden")!!.warmth, rowsA.getValue(SkinLookPresets.ADJ_WARMTH), 1e-4f)
    assertEquals(SkinLookPresets.byId("fair")!!.skinTone, rowsB.getValue(SkinLookPresets.ADJ_SKIN_TONE), 1e-4f)
    // Reading one face must not disturb the other.
    assertEquals(SkinLookPresets.byId("golden")!!.warmth, SkinLookPanel.sliderRows(a)
      .single { it.key == SkinLookPresets.ADJ_WARMTH }.value, 1e-4f)
    assertTrue(rowsA != rowsB)
  }

  @Test
  fun hasActivePresetTracksTheFaceState() {
    assertFalse(SkinLookPanel.hasActivePreset(RetouchFaceState()))
    assertTrue(SkinLookPanel.hasActivePreset(faceWith("clear")))
    val cleared = SkinLookPresets.clearPreset(faceWith("clear"))
    assertFalse(SkinLookPanel.hasActivePreset(cleared))
    // A state built through the codec-independent path is the same question.
    val state = RetouchState(faces = mapOf(RetouchState.FACE_PRIMARY to faceWith("glow")))
    assertTrue(SkinLookPanel.hasActivePreset(state.faceState(RetouchState.FACE_PRIMARY)))
  }
}
