package com.example.engine.composition.gpu

import com.ahstudio.face.core.*
import com.ahstudio.face.deformation.FaceWarpMapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/** The pending preview and the GL export both place filters through [arFaceGeometry]. */
class ArFaceGeometryTest {

  private fun face(roll: Float = 0f) = TrackedFace(
    trackId = FaceTrackId(1L), detectorTrackId = 1, timestampUs = 0,
    bounds = FaceBounds(0.1f, 0.3f, 0.3f, 0.5f),
    rotation = FaceRotation(0f, 0f, roll), landmarks = null, classification = null,
    confidence = 1f, state = FaceTrackState.DETECTED, interOcular = 0.1f,
  )

  private fun place(flipH: Boolean = false, rot: Int = 0) = FaceWarpMapper.Placement.forClip(
    viewportWidth = 1000, viewportHeight = 1000, rawWidth = 1000, rawHeight = 1000,
    naturalRotation = 0, userRotation = rot,
    flipHorizontal = flipH, flipVertical = false,
    cropScale = 1f, cropOffsetX = 0f, cropOffsetY = 0f,
  )

  @Test fun identityPlacementMatchesPlainMaths() {
    val g = arFaceGeometry(face(), 1f, 0f, place(), 1000f, 1000f)
    assertNotNull(g)
    assertEquals(200f, g!!.centerX, 1f)
    assertEquals(400f, g.centerY, 1f)
    assertEquals(100f, g.halfW, 1f)
    assertEquals(100f, g.halfH, 1f)
  }

  @Test fun mirroredClipMovesFaceToTheOtherSide() {
    val g = arFaceGeometry(face(), 1f, 0f, place(flipH = true), 1000f, 1000f)!!
    assertEquals(800f, g.centerX, 1f)
    assertEquals(400f, g.centerY, 1f)
  }

  @Test fun userRotation90KeepsFaceSize() {
    val g = arFaceGeometry(face(), 1f, 0f, place(rot = 90), 1000f, 1000f)!!
    assertEquals(100f, g.halfW, 1f)
    assertEquals(100f, g.halfH, 1f)
  }

  @Test fun neutralOffsetXAndRotationMatchLegacyGeometryExactly() {
    val legacy = arFaceGeometry(face(roll = 17f), 1.3f, -0.1f, place(flipH = true), 1000f, 1000f)!!
    val withDefaults = arFaceGeometry(
      face(roll = 17f), 1.3f, -0.1f, place(flipH = true), 1000f, 1000f,
      offsetX = 0f, rotationDeg = 0f,
    )!!
    assertEquals(legacy.centerX, withDefaults.centerX, 0.0001f)
    assertEquals(legacy.centerY, withDefaults.centerY, 0.0001f)
    assertEquals(legacy.halfW, withDefaults.halfW, 0.0001f)
    assertEquals(legacy.halfH, withDefaults.halfH, 0.0001f)
    assertEquals(legacy.rotationDegCcw, withDefaults.rotationDegCcw, 0.0001f)
  }

  @Test fun offsetXShiftsPivotByFrameWidthFractionAndMirrorsOnFlip() {
    val unflipped = arFaceGeometry(face(), 1f, 0.1f, place(), 1000f, 1000f, offsetX = 0.2f)!!
    assertEquals(400f, unflipped.centerX, 1f) // 200 + 0.2 * 1000
    assertEquals(500f, unflipped.centerY, 1f) // 400 + 0.1 * 1000 (offsetY untouched)

    val flipped = arFaceGeometry(face(), 1f, 0.1f, place(flipH = true), 1000f, 1000f, offsetX = 0.2f)!!
    assertEquals(600f, flipped.centerX, 1f)   // 800 - 0.2 * 1000
    assertEquals(500f, flipped.centerY, 1f)
  }

  @Test fun positiveRotationTurnsClockwiseWithoutChangingSizeOrCentre() {
    val base = arFaceGeometry(face(), 1f, 0f, place(), 1000f, 1000f)!!
    val rotated = arFaceGeometry(face(), 1f, 0f, place(), 1000f, 1000f, rotationDeg = 90f)!!
    assertEquals(base.centerX, rotated.centerX, 0.5f)
    assertEquals(base.centerY, rotated.centerY, 0.5f)
    assertEquals(base.halfW, rotated.halfW, 0.5f)
    assertEquals(base.halfH, rotated.halfH, 0.5f)
    // +90 clockwise => -90 counter-clockwise (Compose preview rotates by -rotationDegCcw = +90 CW).
    assertEquals(-90f, rotated.rotationDegCcw, 0.5f)

    // Mirrored clip flips clockwise direction on screen, matching ArFaceRenderer.draw.
    val mirrored = arFaceGeometry(face(), 1f, 0f, place(flipH = true), 1000f, 1000f, rotationDeg = 90f)!!
    assertEquals(+90f, mirrored.rotationDegCcw, 0.5f)
  }

  @Test fun userRotationComposesWithFaceRoll() {
    val rolled = arFaceGeometry(face(roll = 30f), 1f, 0f, place(), 1000f, 1000f)!!
    val combined = arFaceGeometry(face(roll = 30f), 1f, 0f, place(), 1000f, 1000f, rotationDeg = 45f)!!
    assertEquals(rolled.rotationDegCcw - 45f, combined.rotationDegCcw, 0.5f)
  }
}
