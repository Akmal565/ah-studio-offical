package com.example.engine.composition

import com.example.domain.model.EffectClip
import com.example.domain.model.EffectType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 16-agent audit (Agent 07 A1/A2): the GPU compositor used to apply shader-backed effects TWICE —
 * the legacy canvas-approximation ColorMatrix / geometry MVP motion AND the real post-process
 * shader. The exclusivity rule is single-sourced in VideoEffectRenderer.hasGpuPostProcessShader;
 * these tests pin it.
 */
class VideoEffectRendererExclusivityTest {

  private fun effect(type: EffectType, intensity: Float = 0.8f) = EffectClip(
    effectType = type,
    timelineStartMs = 0L,
    durationMs = 10_000L,
    intensity = intensity
  )

  @Test
  fun shaderBackedColourEffectsAreExcludedFromTheMatrixOnTheGpuPath() {
    for (type in listOf(
      EffectType.SEPIA_VINTAGE, EffectType.THERMAL_CAMERA, EffectType.POP_ART_POSTER,
      EffectType.POLAROID_VINTAGE, EffectType.OIL_PAINTING, EffectType.GOLDEN_HOUR
    )) {
      val canvas = VideoEffectRenderer.calculateEffectColorMatrix(listOf(effect(type)), 500L, excludeGpuShaderEffects = false)
      assertNotNull("$type must keep its canvas-approximation matrix on non-GPU paths", canvas)
      val gpu = VideoEffectRenderer.calculateEffectColorMatrix(listOf(effect(type)), 500L, excludeGpuShaderEffects = true)
      assertNull("$type has a real GPU post-process shader - the matrix path must drop it", gpu)
      assertTrue(VideoEffectRenderer.hasGpuPostProcessShader(type))
    }
  }

  @Test
  fun canvasOnlyColourEffectsStayOnBothPaths() {
    // CHARCOAL_DRAW has no GPU post-process shader: the matrix is the ONLY implementation.
    val canvas = VideoEffectRenderer.calculateEffectColorMatrix(listOf(effect(EffectType.CHARCOAL_DRAW)), 500L, excludeGpuShaderEffects = false)
    val gpu = VideoEffectRenderer.calculateEffectColorMatrix(listOf(effect(EffectType.CHARCOAL_DRAW)), 500L, excludeGpuShaderEffects = true)
    assertNotNull(canvas)
    assertNotNull("canvas-only effects must survive the GPU exclusion filter", gpu)
    assertFalse(VideoEffectRenderer.hasGpuPostProcessShader(EffectType.CHARCOAL_DRAW))
  }

  @Test
  fun motionEffectsAreExcludedFromTheGeometryPassOnTheGpuPath() {
    val clip = effect(EffectType.SHAKE)
    val canvas = VideoEffectRenderer.calculateMotionTransform(listOf(clip), 700L, excludeGpuShaderEffects = false)
    assertTrue(
      "canvas path must keep the geometry shake",
      canvas.translationX != 0f || canvas.translationY != 0f || canvas.rotation != 0f
    )
    val gpu = VideoEffectRenderer.calculateMotionTransform(listOf(clip), 700L, excludeGpuShaderEffects = true)
    assertEquals(1f, gpu.scaleX, 0.0001f)
    assertEquals(0f, gpu.translationX, 0.0001f)
    assertEquals(0f, gpu.rotation, 0.0001f)
  }

  @Test
  fun spinAndZoomAreShaderBackedOnTheGpuPath() {
    for (type in listOf(EffectType.SPIN, EffectType.ZOOM, EffectType.MIRROR)) {
      assertTrue(VideoEffectRenderer.hasGpuPostProcessShader(type))
      val gpu = VideoEffectRenderer.calculateMotionTransform(listOf(effect(type)), 900L, excludeGpuShaderEffects = true)
      assertEquals("$type must not double-apply via the MVP", 1f, gpu.scaleX, 0.0001f)
      assertEquals(0f, gpu.rotation, 0.0001f)
    }
  }

  @Test
  fun canvasPathKeepsMotionUnchanged() {
    val canvas = VideoEffectRenderer.calculateMotionTransform(listOf(effect(EffectType.ZOOM, 1f)), 900L, excludeGpuShaderEffects = false)
    assertTrue(canvas.scaleX != 1f)
  }
}
