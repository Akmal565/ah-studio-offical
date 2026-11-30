package com.example.engine.gestures

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

/**
 * The gesture maths behind the ONE preview-element touch detector
 * (`InteractiveTransformOverlay.detectElementTouchGestures`): local -> screen delta mapping,
 * normalized pose conversion, focal-point scaling, angle unwrapping and snapping.
 *
 * These are the exact formulas the device uses for every overlay / sticker / text gesture, so a
 * regression here fails on the JVM instead of showing up as "the object drifts away from the
 * finger" on a phone.
 */
class TransformGestureMathTest {

  private val out = FloatArray(2)

  @Test
  fun identityMappingLeavesDeltaUnchanged() {
    TransformGestureMath.mapLocalDeltaToScreen(3f, 4f, 1f, 1f, 1f, 0f, out)
    assertEquals(3f, out[0], 1e-4f)
    assertEquals(4f, out[1], 1e-4f)
  }

  @Test
  fun rotation90MapsLocalXToScreenY() {
    // Y-down, clockwise-positive convention (same as Compose rotationZ): after a 90° rotation
    // the element's local +X axis points at screen +Y.
    val rad = Math.toRadians(90.0)
    TransformGestureMath.mapLocalDeltaToScreen(1f, 0f, 1f, 1f, cos(rad).toFloat(), sin(rad).toFloat(), out)
    assertEquals(0f, out[0], 1e-4f)
    assertEquals(1f, out[1], 1e-4f)
  }

  @Test
  fun layerScaleAmplifiesDeltaSigned() {
    // A 2x layer compresses local coordinates, so the local delta must be amplified back to
    // screen space — this is exactly the old bug: the mapping skipped the scale factor and the
    // object moved at finger-speed / element-scale.
    TransformGestureMath.mapLocalDeltaToScreen(1f, 0f, 2f, 2f, 1f, 0f, out)
    assertEquals(2f, out[0], 1e-4f)

    // The flip rides on the sign of the layer scale.
    TransformGestureMath.mapLocalDeltaToScreen(1f, 0f, -2f, 2f, 1f, 0f, out)
    assertEquals(-2f, out[0], 1e-4f)
    assertEquals(0f, out[1], 1e-4f)
  }

  @Test
  fun screenDeltaToNormalizedSpansFullParentAtTwo() {
    TransformGestureMath.screenDeltaToNormalized(250f, -125f, 500f, 500f, out)
    assertEquals(1f, out[0], 1e-4f)
    assertEquals(-0.5f, out[1], 1e-4f)
  }

  @Test
  fun screenPointToNormalizedCentersAtZero() {
    TransformGestureMath.screenPointToNormalized(500f, 250f, 1000f, 500f, out)
    assertEquals(0f, out[0], 1e-4f)
    assertEquals(0f, out[1], 1e-4f)
    TransformGestureMath.screenPointToNormalized(1000f, 0f, 1000f, 500f, out)
    assertEquals(1f, out[0], 1e-4f)
    assertEquals(-1f, out[1], 1e-4f)
  }

  @Test
  fun localCenterPointMapsToElementCenter() {
    // The layer pivots on the element center, so its local center must land exactly on the
    // element's parent position for any rotation/scale.
    TransformGestureMath.mapLocalPointToScreen(
      localX = 50f, localY = 25f, centerX = 200f, centerY = 100f,
      localHalfWidth = 50f, localHalfHeight = 25f,
      scaleX = 2f, scaleY = 3f, cosDeg = 0.70710678f, sinDeg = 0.70710678f, out = out
    )
    assertEquals(200f, out[0], 1e-3f)
    assertEquals(100f, out[1], 1e-3f)
  }

  @Test
  fun localEdgePointRotatesAroundElementCenter() {
    // Right-edge center of the local box, rotated 90°: lands below the center (Y-down CW).
    val rad = Math.toRadians(90.0)
    TransformGestureMath.mapLocalPointToScreen(
      localX = 100f, localY = 25f, centerX = 200f, centerY = 100f,
      localHalfWidth = 50f, localHalfHeight = 25f,
      scaleX = 1f, scaleY = 1f, cosDeg = cos(rad).toFloat(), sinDeg = sin(rad).toFloat(), out = out
    )
    assertEquals(200f, out[0], 1e-3f)
    assertEquals(150f, out[1], 1e-3f)
  }

  @Test
  fun focalScalingKeepsTheFocalPointFixed() {
    // The point under the fingers never moves — that is the whole point of focal scaling.
    val focal = 0.4f
    assertEquals(focal, TransformGestureMath.focalScaledPosition(focal, focal, 2.7f), 1e-5f)
    assertEquals(focal, TransformGestureMath.focalScaledPosition(focal, focal, 0.1f), 1e-5f)
  }

  @Test
  fun focalScalingStretchesAwayFromTheFocal() {
    // pos = 0, focal = 0.5, factor 2 -> the pose moves twice as far from the focal as before.
    assertEquals(-0.5f, TransformGestureMath.focalScaledPosition(0.5f, 0f, 2f), 1e-5f)
    // And the inverse gesture (factor 0.5) reverses it exactly.
    assertEquals(0f, TransformGestureMath.focalScaledPosition(0.5f, -0.5f, 0.5f), 1e-5f)
  }

  @Test
  fun canvasCenterScaleIsTheZeroFocalCase() {
    // focal = 0 (canvas center) degenerates to the plain scale — documented contract.
    assertEquals(1.2f, TransformGestureMath.focalScaledPosition(0f, 0.6f, 2f), 1e-5f)
  }

  @Test
  fun angleDeltaUnwrapsAcrossTheBranchCut() {
    // atan2 flips from +170° to -170° while the fingers keep rotating the same way: the raw
    // subtraction reads -340°, the unwrap must return the real +20°.
    assertEquals(20f, TransformGestureMath.angleDeltaDegrees(-170f, 170f), 1e-4f)
    assertEquals(-20f, TransformGestureMath.angleDeltaDegrees(170f, -170f), 1e-4f)
    assertEquals(90f, TransformGestureMath.angleDeltaDegrees(90f, 0f), 1e-4f)
    assertEquals(180f, TransformGestureMath.angleDeltaDegrees(180f, 0f), 1e-4f)
    assertEquals(-179f, TransformGestureMath.angleDeltaDegrees(180f, -1f), 1e-4f)
  }

  @Test
  fun snapDisabledReturnsAngleUnchanged() {
    assertEquals(44f, TransformGestureMath.snapDegrees(44f, 0f), 1e-4f)
    assertEquals(44f, TransformGestureMath.snapDegrees(44f, -15f), 1e-4f)
  }

  @Test
  fun snapPullsToTheNearestGridMultiple() {
    assertEquals(45f, TransformGestureMath.snapDegrees(44f, 15f), 1e-4f)
    assertEquals(0f, TransformGestureMath.snapDegrees(7.4f, 15f), 1e-4f)
    assertEquals(-45f, TransformGestureMath.snapDegrees(-44f, 15f), 1e-4f)
    assertEquals(90f, TransformGestureMath.snapDegrees(89f, 45f), 1e-4f)
  }

  @Test
  fun scaleClamps() {
    assertEquals(0.15f, TransformGestureMath.clampScale(0.01f, 0.15f, 8f), 1e-6f)
    assertEquals(8f, TransformGestureMath.clampScale(12f, 0.15f, 8f), 1e-6f)
    assertEquals(1.4f, TransformGestureMath.clampScale(1.4f, 0.15f, 8f), 1e-6f)
  }

  @Test
  fun pointerSpreadMatchesPythagorasAndGuardsNaN() {
    assertEquals(5f, TransformGestureMath.pointerSpread(0f, 0f, 3f, 4f), 1e-5f)
    assertEquals(0f, TransformGestureMath.pointerSpread(0f, 0f, Float.NaN, 4f), 1e-5f)
  }

  @Test
  fun gestureThresholdsAreSane() {
    // The baseline must exceed a couple of pixels of jitter, and the flush deadbands must be
    // small enough that a normal pinch emits every frame or two at 60 FPS.
    assertTrue(TransformGestureMath.PINCH_BASELINE_MIN_PX in 5f..40f)
    assertTrue(TransformGestureMath.SCALE_FLUSH_THRESHOLD in 0.0005f..0.02f)
    assertTrue(TransformGestureMath.ROTATION_FLUSH_THRESHOLD_DEG in 0.2f..5f)
  }
}
