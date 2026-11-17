package com.example.engine.retouch.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Locks the ONE slider control law of the retouch panel ([RetouchSliderMapping]).
 *
 * The panel used to own four private functions that each re-implemented part of this rule
 * (`engineToSlider`, `sliderDisplay`, `applySliderValue`, `isToolEdited`). The readout, the thumb
 * position and the value written back were therefore three independent copies: Master Strength
 * (engine 0..2, neutral 1.0) was special-cased in all four, and a signed tool with a positive
 * `min` would map one way on read and the other way on write. This suite runs every shipped
 * catalog tool through the mapping instead of trusting the copies to agree.
 */
class RetouchSliderMappingTest {

  private val allTools = RetouchCatalog.ALL_TOOLS

  @Test
  fun neutralEngineValueSitsAtTheSliderCentreForEveryTool() {
    for (tool in allTools) {
      val neutral = RetouchSliderMapping.neutral(tool)
      val slider = RetouchSliderMapping.engineToSlider(tool, neutral)
      val expected = when {
        // Unsigned tools start at zero, so their neutral is the left end of the travel.
        !RetouchSliderMapping.isSigned(tool) && !RetouchSliderMapping.isMaster(tool) -> 0f
        else -> 50f
      }
      assertEquals("${tool.id}: neutral ${tool.id} must map to slider $expected", expected, slider, 1e-4f)
    }
  }

  @Test
  fun engineAndSliderRangesAgreeForEveryTool() {
    for (tool in allTools) {
      assertEquals("${tool.id}: slider 0 must map to the low end", if (RetouchSliderMapping.isSigned(tool)) -1f else 0f,
        RetouchSliderMapping.sliderToEngine(tool, 0f), 1e-4f)
      val high = RetouchSliderMapping.sliderToEngine(tool, 100f)
      val expectedHigh = if (RetouchSliderMapping.isMaster(tool)) RetouchSliderMapping.MASTER_ENGINE_MAX else 1f
      assertEquals("${tool.id}: slider 100 must map to the top of its engine range", expectedHigh, high, 1e-4f)
    }
  }

  @Test
  fun sliderToEngineIsTheExactInverseOfEngineToSlider() {
    for (tool in allTools) {
      for (step in 0..10) {
        val slider = step * 10f
        val engine = RetouchSliderMapping.sliderToEngine(tool, slider)
        // Round trip through the engine value: master is the only 0..2 domain.
        assertEquals(
          "${tool.id}: slider $slider -> engine -> slider",
          slider, RetouchSliderMapping.engineToSlider(tool, engine), 1e-3f,
        )
      }
    }
  }

  @Test
  fun signedToolsAreCentredAtZero() {
    val exposure = RetouchCatalog.toolOf("face_exposure")!!
    assertTrue(RetouchSliderMapping.isSigned(exposure))
    assertEquals(50f, RetouchSliderMapping.engineToSlider(exposure, 0f), 1e-4f)
    assertEquals(0f, RetouchSliderMapping.sliderToEngine(exposure, 50f), 1e-4f)
    assertEquals(-1f, RetouchSliderMapping.sliderToEngine(exposure, 0f), 1e-4f)
    assertEquals(1f, RetouchSliderMapping.sliderToEngine(exposure, 100f), 1e-4f)
    for (tool in allTools.filter { it.signed || it.min < 0f }) {
      assertTrue("${tool.id} must be signed", RetouchSliderMapping.isSigned(tool))
    }
    for (tool in allTools.filter { !it.signed && it.min >= 0f && it.id != RetouchSliderMapping.MASTER_ID }) {
      assertFalse("${tool.id} must be a magnitude", RetouchSliderMapping.isSigned(tool))
    }
  }

  @Test
  fun masterStrengthIsTheOnlyTwoStopToolAndIsNeutralAtOne() {
    val master = RetouchCatalog.toolOf(RetouchSliderMapping.MASTER_ID)!!
    assertTrue(RetouchSliderMapping.isMaster(master))
    assertEquals(1f, RetouchSliderMapping.neutral(master), 1e-6f)
    assertEquals(50f, RetouchSliderMapping.engineToSlider(master, 1f), 1e-4f)
    assertEquals(1f, RetouchSliderMapping.sliderToEngine(master, 50f), 1e-6f)
    assertEquals(2f, RetouchSliderMapping.sliderToEngine(master, 100f), 1e-6f)
    assertEquals(0f, RetouchSliderMapping.sliderToEngine(master, 0f), 1e-6f)
    assertFalse("master is not a 'signed' tool: its range is 0..2, not -1..1", RetouchSliderMapping.isSigned(master))
    // No other ADVANCED tool gets the 0..2 treatment.
    for (tool in allTools.filter { it.category == RetouchCategory.ADVANCED && it.id != RetouchSliderMapping.MASTER_ID }) {
      assertEquals("${tool.id} must use the normal 0..1 range", 1f, RetouchSliderMapping.sliderToEngine(tool, 100f), 1e-6f)
    }
  }

  @Test
  fun outOfRangeSliderInputIsClampedNotWrapped() {
    for (tool in allTools) {
      assertEquals(
        "${tool.id}: below travel",
        RetouchSliderMapping.sliderToEngine(tool, 0f),
        RetouchSliderMapping.sliderToEngine(tool, -999f), 1e-6f,
      )
      assertEquals(
        "${tool.id}: above travel",
        RetouchSliderMapping.sliderToEngine(tool, 100f),
        RetouchSliderMapping.sliderToEngine(tool, 999f), 1e-6f,
      )
      assertTrue(RetouchSliderMapping.engineToSlider(tool, 99f) in 0f..100f)
      assertTrue(RetouchSliderMapping.engineToSlider(tool, -99f) in 0f..100f)
    }
  }

  @Test
  fun readoutIsTheEngineValueInPercent() {
    val smooth = RetouchCatalog.toolOf("smooth")!!
    assertEquals("0", RetouchSliderMapping.display(smooth, 0f))
    assertEquals("63", RetouchSliderMapping.display(smooth, 0.63f))
    assertEquals("100", RetouchSliderMapping.display(smooth, 1f))
    val signed = allTools.first { it.signed }
    assertEquals("-40", RetouchSliderMapping.display(signed, -0.40f))
  }

  @Test
  fun editedTracksTheNeutralValueOfEachTool() {
    for (tool in allTools) {
      assertFalse("${tool.id} at neutral must not read as edited",
        RetouchSliderMapping.isEdited(tool, RetouchSliderMapping.neutral(tool)))
    }
    val master = RetouchCatalog.toolOf(RetouchSliderMapping.MASTER_ID)!!
    assertFalse("master at 100% is neutral", RetouchSliderMapping.isEdited(master, 1f))
    assertTrue("master at 50% is an edit", RetouchSliderMapping.isEdited(master, 0.5f))
    assertTrue("master at 150% is an edit", RetouchSliderMapping.isEdited(master, 1.5f))
    val smooth = RetouchCatalog.toolOf("smooth")!!
    assertFalse(RetouchSliderMapping.isEdited(smooth, 0f))
    assertTrue(RetouchSliderMapping.isEdited(smooth, 0.2f))
  }

  @Test
  fun sliderWritesLandOnTheValueTheEngineStores() {
    // End-to-end of the law: the same round trip the panel performs on every drag.
    val tool = RetouchCatalog.toolOf("blemish")!!
    val engine = RetouchSliderMapping.sliderToEngine(tool, 63f)
    assertEquals(0.63f, engine, 1e-4f)
    assertEquals(0.63f, tool.clamp(engine), 1e-4f) // the clamp store does not move a legal value
    assertEquals(63f, RetouchSliderMapping.engineToSlider(tool, 0.63f), 1e-4f)
  }
}
