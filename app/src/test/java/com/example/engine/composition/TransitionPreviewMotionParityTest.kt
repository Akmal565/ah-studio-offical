package com.example.engine.composition

import com.example.domain.model.TransitionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sin

/**
 * DP-18: pins the contract between the single-texture Canvas/GPU-fallback motion
 * ([TransitionPreviewMotion]) and the real GPU transition shaders in
 * com.ahstudio.transition BuiltinTransitions.
 *
 * The fallback is deliberately an APPROXIMATION where the GPU shader can do per-band UV
 * work the Canvas pose cannot (Glitch block displacement, Glitch Wipe tear). For those this
 * test pins the envelope so preview-vs-GPU divergence stays bounded and intentional.
 * For SPIN the fallback is formula-identical to SPIN_FRAG, so it is asserted numerically
 * against the exact GLSL expressions:
 *   zoomK  = 1.0 + 0.6 * sin(p * pi)
 *   angA/B = (e - {0,1}) * pi            with e = p*p*(3 - 2*p)   ->  degrees = e * 180
 *   mix    = smoothstep(0.3, 0.7, p)
 */
class TransitionPreviewMotionParityTest {

  private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
    val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
  }

  @Test
  fun `spin pose matches SPIN_FRAG formulas`() {
    // SPIN_FRAG: zoomK = 1 + 0.6*sin(p*pi); rotation e*180 deg; blend smoothstep(0.3, 0.7, p)
    for (i in 0..20) {
      val p = i / 20f
      val e = p * p * (3f - 2f * p)
      val incoming = TransitionPreviewMotion.resolve(TransitionType.SPIN, p, incoming = true)
      val outgoing = TransitionPreviewMotion.resolve(TransitionType.SPIN, p, incoming = false)

      assertEquals(1f + 0.6f * sin(p * Math.PI.toFloat()), incoming.scale, 1e-4f)
      assertEquals(1f + 0.6f * sin(p * Math.PI.toFloat()), outgoing.scale, 1e-4f)

      // incoming rotation = e*180 - 180 == (e-1)*180 == angB in degrees; outgoing = e*180 == angA
      assertEquals(e * 180f, outgoing.rotationDeg, 1e-3f)
      assertEquals((e - 1f) * 180f, incoming.rotationDeg, 1e-3f)

      assertEquals(smoothstep(0.3f, 0.7f, p), incoming.opacity, 1e-4f)
      assertEquals(1f - smoothstep(0.3f, 0.7f, p), outgoing.opacity, 1e-4f)
    }
  }

  @Test
  fun `glitch fallback jitter stays inside the GPU envelope`() {
    // GLITCH_FRAG displaces per band by at most 0.05 of the frame ((0.8-0.6)*0.25 = 0.05 peak
    // at amt=1); the whole-frame fallback translateX must stay within a comparable magnitude.
    for (i in 0..100) {
      val p = i / 100f
      val incoming = TransitionPreviewMotion.resolve(TransitionType.GLITCH, p, incoming = true)
      val outgoing = TransitionPreviewMotion.resolve(TransitionType.GLITCH, p, incoming = false)
      assertTrue(abs(incoming.translateX) <= 0.5f * 0.08f + 1e-6f)
      assertTrue(abs(outgoing.translateX) <= 0.5f * 0.08f + 1e-6f)
      assertTrue(abs(incoming.translateY) <= 0.5f * 0.04f + 1e-6f)
      assertTrue(abs(outgoing.translateY) <= 0.5f * 0.04f + 1e-6f)
      // GLITCH_WIPE pose: single-axis jitter only
      val wipeIn = TransitionPreviewMotion.resolve(TransitionType.GLITCH_WIPE, p, incoming = true)
      val wipeOut = TransitionPreviewMotion.resolve(TransitionType.GLITCH_WIPE, p, incoming = false)
      assertTrue(abs(wipeIn.translateX) <= 0.5f * 0.04f + 1e-6f)
      assertTrue(abs(wipeOut.translateX) <= 0.5f * 0.04f + 1e-6f)
    }
  }

  @Test
  fun `wipe clip windows are monotonic and within 0 to 1`() {
    for (i in 0..100) {
      val p = i / 100f
      val incoming = TransitionPreviewMotion.resolve(TransitionType.WIPE, p, incoming = true)
      val outgoing = TransitionPreviewMotion.resolve(TransitionType.WIPE, p, incoming = false)
      assertTrue(incoming.clipStart!! <= incoming.clipEnd!!)
      assertTrue(outgoing.clipStart!! <= outgoing.clipEnd!!)
      assertTrue(incoming.clipStart!! >= 0f && incoming.clipEnd!! <= 1f)
      assertTrue(outgoing.clipStart!! >= 0f && outgoing.clipEnd!! <= 1f)
      // the wipe edge advances in progress order
      assertEquals(p.coerceIn(0.001f, 0.999f), incoming.clipEnd!!, 1e-5f)
      assertEquals(p.coerceIn(0.001f, 0.999f), outgoing.clipStart!!, 1e-5f)
    }
  }

  @Test
  fun `dissolve crosses at the midpoint like CROSS_DISSOLVE_FRAG`() {
    // CROSS_DISSOLVE_FRAG blends a->b with mix(smoothstep) around p=0.5; the fallback opacity
    // must cross exactly there so neither side lingers fully opaque.
    val half = TransitionPreviewMotion.resolve(TransitionType.DISSOLVE, 0.5f, incoming = true)
    assertEquals(0.5f, half.opacity, 1e-4f)
    val start = TransitionPreviewMotion.resolve(TransitionType.DISSOLVE, 0f, incoming = true)
    val end = TransitionPreviewMotion.resolve(TransitionType.DISSOLVE, 1f, incoming = true)
    assertEquals(0f, start.opacity, 1e-4f)
    assertEquals(1f, end.opacity, 1e-4f)
  }
}
