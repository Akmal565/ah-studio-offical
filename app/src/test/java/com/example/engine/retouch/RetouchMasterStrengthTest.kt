package com.example.engine.retouch

import com.ahstudio.face.core.Vec2
import com.ahstudio.face.deformation.WarpOp
import com.ahstudio.face.deformation.WarpType
import com.example.engine.effects.BodyReshapeParams
import com.example.engine.retouch.core.RetouchMasterStrength
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RetouchMasterStrengthTest {
  @Test
  fun masterScalesGeometricFaceWarps() {
    val original = listOf(WarpOp(WarpType.PUSH, Vec2(0.5f, 0.5f), 0.2f, -0.08f))
    assertEquals(-0.04f, RetouchMasterStrength.scale(original, 0.5f).single().strength, 1e-6f)
    assertTrue("zero master disables geometry warps", RetouchMasterStrength.scale(original, 0f).isEmpty())
  }

  @Test
  fun masterScalesEveryBodyReshapeChannel() {
    val half = RetouchMasterStrength.scale(
      BodyReshapeParams(reshape = 0.8f, waist = 0.6f, legs = 0.4f, shoulders = 0.2f, proportions = 1f),
      0.5f,
    )
    assertEquals(0.4f, half.reshape, 1e-6f)
    assertEquals(0.3f, half.waist, 1e-6f)
    assertEquals(0.2f, half.legs, 1e-6f)
    assertEquals(0.1f, half.shoulders, 1e-6f)
    assertEquals(0.5f, half.proportions, 1e-6f)
  }

  @Test
  fun masterScalesCleanupAndToneBlendStrengths() {
    assertEquals(0f, RetouchMasterStrength.scale(0.8f, 0f), 1e-6f)
    assertEquals(0.4f, RetouchMasterStrength.scale(0.8f, 0.5f), 1e-6f)
    assertEquals(1.6f, RetouchMasterStrength.scale(0.8f, 2f), 1e-6f)
  }
}
