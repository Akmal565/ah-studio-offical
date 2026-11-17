package com.example.engine.effects.thumbnails

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the device-capability adaptation of the animated thumbnail loop (spec: preview work
 * scales with the device's RAM/GPU budget):
 *
 *  - a full-capability device loops the 3-second effect window at 8 fps (24 frames);
 *  - a low-RAM device (isLowRamDevice, or a memory class in the LOW bucket the app already uses
 *    for human deformation) loops the SAME 3-second window at 4 fps (12 frames) — half the GL
 *    draws, encodes and disk bytes, identical span;
 *  - the sampled times always divide the 3s span exactly, so the loop stays deterministic and
 *    in sync with the effect's own animation clock (preview == export maths).
 */
class EffectThumbnailPipelineCapabilityTest {

  @Test
  fun `full capability devices loop at 8 fps`() {
    assertEquals(EffectThumbnailPipeline.ANIMATED_FPS, EffectThumbnailPipeline.animatedFpsFor(256, false))
    assertEquals(EffectThumbnailPipeline.ANIMATED_FPS, EffectThumbnailPipeline.animatedFpsFor(512, false))
    // A huge memory class does not matter if the device flags itself low-RAM.
    assertEquals(4, EffectThumbnailPipeline.animatedFpsFor(512, true))
  }

  @Test
  fun `low-RAM devices loop the same span at 4 fps`() {
    assertEquals(4, EffectThumbnailPipeline.animatedFpsFor(128, false))
    assertEquals(4, EffectThumbnailPipeline.animatedFpsFor(96, false))
    assertEquals(4, EffectThumbnailPipeline.animatedFpsFor(64, true))
    // Above the LOW bucket the memory class alone keeps full fps.
    assertEquals(EffectThumbnailPipeline.ANIMATED_FPS, EffectThumbnailPipeline.animatedFpsFor(192, false))
  }

  @Test
  fun `frame count is 3 seconds of the fps and divides the span exactly`() {
    for (fps in listOf(4, 8)) {
      val count = EffectThumbnailPipeline.animatedFrameCountFor(fps)
      assertEquals(3 * fps, count)
      val remainder = EffectThumbnailPipeline.ANIMATED_SPAN_MS % count
      assertEquals("span must divide evenly at $fps fps", 0L, remainder)
    }
  }

  @Test
  fun `sampled times stay inside the 3-second effect window at both capabilities`() {
    for (fps in listOf(4, 8)) {
      val count = EffectThumbnailPipeline.animatedFrameCountFor(fps)
      val step = EffectThumbnailPipeline.ANIMATED_SPAN_MS / count
      val times = (0 until count).map { it * step }
      assertTrue(times.first() == 0L)
      assertTrue("last sample must stay < the span at $fps fps", times.last() < EffectThumbnailPipeline.ANIMATED_SPAN_MS)
      // The loop duration (count * step) must equal the effect window the card animates over.
      assertEquals(EffectThumbnailPipeline.ANIMATED_SPAN_MS, times.size * step)
      assertEquals("card step must match the fps at $fps fps", 1000L / fps, step)
    }
  }

  @Test
  fun `low-RAM halves the render work without changing the span`() {
    val full = EffectThumbnailPipeline.animatedFrameCountFor(EffectThumbnailPipeline.ANIMATED_FPS)
    val low = EffectThumbnailPipeline.animatedFrameCountFor(4)
    assertEquals(full / 2, low)
    assertEquals(EffectThumbnailPipeline.ANIMATED_SPAN_MS, low * (EffectThumbnailPipeline.ANIMATED_SPAN_MS / low))
  }
}
