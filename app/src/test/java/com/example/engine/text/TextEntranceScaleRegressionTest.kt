package com.example.engine.text

import com.example.domain.model.TextClip
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for the 16-agent audit text fixes:
 *  - empty text + any reveal/wipe-family entrance no longer throws StringIndexOutOfBoundsException
 *    (TextLayerRenderer previously did `"".substring(0, maxOf(1, 0))`),
 *  - entrance presets that never assign animScale (fade, slide, typewriter, reveal, wipe, ...)
 *    no longer render pinch-scaled text at scale^2 during the entrance.
 */
class TextEntranceScaleRegressionTest {

  private fun clip(text: String, scale: Float = 1f, anim: String, inDuration: Long = 1000L) =
    TextClip(
      id = "t1",
      text = text,
      timelineStartMs = 0L,
      durationMs = 8000L,
      scale = scale,
      animationIn = anim,
      animDurationMs = inDuration
    )

  @Test
  fun emptyTextRevealEntranceDoesNotThrow() {
    val c = clip("", anim = "mask reveal in")
    // relTime inside the entrance window: previously threw StringIndexOutOfBoundsException.
    val state = TextLayerRenderer.evaluateAnimation(c, 200L)
    assertTrue(state.visibleText.isEmpty())
  }

  @Test
  fun emptyTextWipeAndRevealAndDissolvingGlitchDoNotThrow() {
    for (anim in listOf("wipe in", "reveal in", "glow wipe", "dissolving glitch", "typewriter in", "beam cursor")) {
      val c = clip("", anim = anim)
      val state = TextLayerRenderer.evaluateAnimation(c, 150L)
      assertTrue("anim=$anim must render empty text without crashing", state.visibleText.isEmpty())
    }
  }

  @Test
  fun nonEmptyRevealStillRevealsCharacters() {
    val c = clip("HELLO", anim = "wipe in")
    val state = TextLayerRenderer.evaluateAnimation(c, 100L)
    assertTrue(state.visibleText.isNotEmpty())
    assertTrue(state.visibleText.length <= "HELLO".length)
    val done = TextLayerRenderer.evaluateAnimation(c, 5000L)
    assertEquals("HELLO", done.visibleText)
  }

  @Test
  fun fadeEntranceDoesNotSquareThePinchScale() {
    val c = clip("Title", scale = 2f, anim = "fade in")
    val midEntrance = TextLayerRenderer.evaluateAnimation(c, 300L)
    // The old code inherited clip.scale as the relative multiplier => 2 * 2 = 4. The entrance
    // must compose ON TOP of clip.scale exactly once.
    assertEquals(2f, midEntrance.scale, 0.0001f)
    // After the entrance finishes the scale must stay at the user's value.
    val settled = TextLayerRenderer.evaluateAnimation(c, 5000L)
    assertEquals(2f, settled.scale, 0.0001f)
  }

  @Test
  fun slideEntranceDoesNotSquareThePinchScale() {
    val c = clip("Title", scale = 1.5f, anim = "slide up")
    val midEntrance = TextLayerRenderer.evaluateAnimation(c, 300L)
    assertEquals(1.5f, midEntrance.scale, 0.0001f)
  }

  @Test
  fun zoomEntranceStillScalesAsMultiplierOnTopOfClipScale() {
    val c = clip("Title", scale = 2f, anim = "zoom in")
    val atStart = TextLayerRenderer.evaluateAnimation(c, 50L)
    // relTime 50ms of a 1000ms window => progress 0.05 => easeOut 0.0975 => zoom multiplier
    // 0.6 + 0.4 * 0.0975 = 0.639. The multiplier must compose ON TOP of clip.scale exactly once:
    // 2f * 0.639 = 1.278 (the old code rendered 4f * 0.639 = 2.556).
    assertEquals(0.639f, atStart.scale / 2f, 0.01f)
    // And it must obviously not be the squared value either.
    assertTrue("zoom entrance must not square clip.scale", atStart.scale < 2.2f)
    // After the entrance finishes the scale must stay at the user's value.
    val settled = TextLayerRenderer.evaluateAnimation(c, 5000L)
    assertEquals(2f, settled.scale, 0.0001f)
  }

  @Test
  fun noEntranceKeepsClipScaleExactly() {
    val c = clip("Title", scale = 3f, anim = "None")
    val state = TextLayerRenderer.evaluateAnimation(c, 1000L)
    assertEquals(3f, state.scale, 0.0001f)
    assertEquals("Title", state.visibleText)
  }
}
