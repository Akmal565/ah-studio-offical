package com.ahstudio.face.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the ONE control law behind every AR adjustment slider:
 * engine float <-> thumb fraction <-> quantised step <-> readout string <-> reset state.
 */
class ArAdjustmentMathTest {

  @Test
  fun everySpecHasValidRangeStepAndDefault() {
    val all = ArAdjustmentSpecs.FILTER_ORDER + ArAdjustmentSpecs.RESHAPE_ORDER
    assertEquals(11, all.size)
    assertEquals(all.size, all.map { it.id }.toSet().size)
    for (spec in all) {
      assertTrue("${spec.id} max > min", spec.max > spec.min)
      assertTrue("${spec.id} default in range", spec.defaultValue in spec.min..spec.max)
      assertTrue("${spec.id} steps > 0", spec.steps > 0)
    }
  }

  @Test
  fun existingRangesArePreservedExactly() {
    assertEquals(0.5f, ArAdjustmentSpecs.SCALE.min, 0f)
    assertEquals(2.0f, ArAdjustmentSpecs.SCALE.max, 0f)
    assertEquals(-0.5f, ArAdjustmentSpecs.OFFSET_Y.min, 0f)
    assertEquals(0.5f, ArAdjustmentSpecs.OFFSET_Y.max, 0f)
    assertEquals(0.1f, ArAdjustmentSpecs.OPACITY.min, 0f)
    assertEquals(1.0f, ArAdjustmentSpecs.OPACITY.max, 0f)
    for (spec in ArAdjustmentSpecs.RESHAPE_ORDER) {
      assertEquals(0f, spec.min, 0f)
      assertEquals(1f, spec.max, 0f)
      assertEquals(0f, spec.defaultValue, 0f)
    }
  }

  @Test
  fun quantizeClampsToRangeAndSnapsToDisplayStep() {
    val scale = ArAdjustmentSpecs.SCALE
    assertEquals(0.5f, ArAdjustmentMath.quantize(scale, -3f), 1e-5f)
    assertEquals(2.0f, ArAdjustmentMath.quantize(scale, 9f), 1e-5f)
    assertEquals(1.25f, ArAdjustmentMath.quantize(scale, 1.2549f), 1e-5f)
    assertEquals(1.26f, ArAdjustmentMath.quantize(scale, 1.2561f), 1e-5f)
    assertEquals(1.0f, ArAdjustmentMath.quantize(scale, Float.NaN), 1e-5f)
  }

  @Test
  fun quantizeNeverProducesNegativeZero() {
    val offset = ArAdjustmentSpecs.OFFSET_X
    val q = ArAdjustmentMath.quantize(offset, -0.0001f)
    assertEquals(0f, q, 0f)
    // Raw bits must be +0.0f, not -0.0f (prevents "-0%" and codec "-0.0").
    assertEquals(0, q.toRawBits())
    assertEquals("0%", ArAdjustmentMath.format(offset, -0.004f))
    assertEquals("0°", ArAdjustmentMath.format(ArAdjustmentSpecs.ROTATION, -0.4f))
  }

  @Test
  fun fractionAndFromFractionRoundTripAcrossEveryStep() {
    for (spec in ArAdjustmentSpecs.FILTER_ORDER + ArAdjustmentSpecs.RESHAPE_ORDER) {
      for (i in 0..spec.steps + 1) {
        val expected = ArAdjustmentMath.quantize(spec, spec.min + i * spec.step)
        val frac = ArAdjustmentMath.fraction(spec, expected)
        val back = ArAdjustmentMath.fromFraction(spec, frac)
        assertEquals("${spec.id} step $i", expected, back, 1e-4f)
      }
    }
  }

  @Test
  fun bipolarSlidersAreCentredAtNeutralAndUnsignedStartAtLeft() {
    for (spec in listOf(ArAdjustmentSpecs.OFFSET_X, ArAdjustmentSpecs.OFFSET_Y, ArAdjustmentSpecs.ROTATION)) {
      assertTrue(spec.bipolar)
      assertEquals(0.5f, ArAdjustmentMath.originFraction(spec), 1e-5f)
      assertEquals(0f, ArAdjustmentMath.fromFraction(spec, 0.5f), 1e-5f)
    }
    for (spec in listOf(ArAdjustmentSpecs.SCALE, ArAdjustmentSpecs.OPACITY) + ArAdjustmentSpecs.RESHAPE_ORDER) {
      assertFalse(spec.bipolar)
      assertEquals(0f, ArAdjustmentMath.originFraction(spec), 0f)
    }
  }

  @Test
  fun readoutsShowUnitsAndExplicitSigns() {
    assertEquals("125%", ArAdjustmentMath.format(ArAdjustmentSpecs.SCALE, 1.25f))
    assertEquals("100%", ArAdjustmentMath.format(ArAdjustmentSpecs.OPACITY, 1.0f))
    assertEquals("65%", ArAdjustmentMath.format(ArAdjustmentSpecs.RESHAPE_EYES, 0.65f))
    assertEquals("+25%", ArAdjustmentMath.format(ArAdjustmentSpecs.OFFSET_X, 0.25f))
    assertEquals("-50%", ArAdjustmentMath.format(ArAdjustmentSpecs.OFFSET_Y, -0.5f))
    assertEquals("0%", ArAdjustmentMath.format(ArAdjustmentSpecs.OFFSET_Y, 0f))
    assertEquals("+45°", ArAdjustmentMath.format(ArAdjustmentSpecs.ROTATION, 45f))
    assertEquals("-180°", ArAdjustmentMath.format(ArAdjustmentSpecs.ROTATION, -180f))
    assertEquals("0°", ArAdjustmentMath.format(ArAdjustmentSpecs.ROTATION, 0f))
  }

  @Test
  fun perFilterDefaultsDriveEditedStateWithoutChangingRange() {
    // Cyber Visor defaults: scale 1.25, offsetY -0.02 (see ArFilterCatalog).
    val scale = ArAdjustmentSpecs.SCALE.withDefault(1.25f)
    val offsetY = ArAdjustmentSpecs.OFFSET_Y.withDefault(-0.02f)
    assertEquals(0.5f, scale.min, 0f)
    assertEquals(2.0f, scale.max, 0f)
    assertFalse(ArAdjustmentMath.isEdited(scale, 1.25f))
    assertTrue(ArAdjustmentMath.isEdited(scale, 1.0f))
    assertFalse(ArAdjustmentMath.isEdited(offsetY, -0.02f))
    assertTrue(ArAdjustmentMath.isEdited(offsetY, 0.0f))
    assertTrue(ArAdjustmentMath.isEdited(ArAdjustmentSpecs.ROTATION, 1f))
    assertFalse(ArAdjustmentMath.isEdited(ArAdjustmentSpecs.ROTATION, 0f))
  }

  @Test
  fun stepsMatchOneDisplayedUnitPerIncrement() {
    assertEquals(149, ArAdjustmentSpecs.SCALE.steps)       // 150 intervals of 1%
    assertEquals(99, ArAdjustmentSpecs.OFFSET_X.steps)     // 100 intervals of 1%
    assertEquals(359, ArAdjustmentSpecs.ROTATION.steps)    // 360 intervals of 1°
    assertEquals(89, ArAdjustmentSpecs.OPACITY.steps)      // 90 intervals of 1%
    assertEquals(99, ArAdjustmentSpecs.RESHAPE_EYES.steps) // 100 intervals of 1%
  }

  @Test
  fun firstTapIsNeverADoubleTapEvenAtUptimeZeroOrMinValue() {
    val timeout = 300L
    assertFalse(ArAdjustmentMath.isDoubleTap(0L, -1L, timeout))
    assertFalse(ArAdjustmentMath.isDoubleTap(0L, Long.MIN_VALUE, timeout))
    assertFalse(ArAdjustmentMath.isDoubleTap(50L, -1L, timeout))
    // A real previous tap inside the window is a double-tap, including a tap at uptime 0.
    assertTrue(ArAdjustmentMath.isDoubleTap(200L, 0L, timeout))
    assertTrue(ArAdjustmentMath.isDoubleTap(300L, 0L, timeout))
    assertFalse(ArAdjustmentMath.isDoubleTap(301L, 0L, timeout))
    assertFalse(ArAdjustmentMath.isDoubleTap(100L, 200L, timeout))
  }
}
