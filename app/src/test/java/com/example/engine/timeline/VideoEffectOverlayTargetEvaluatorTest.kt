package com.example.engine.timeline

import com.example.domain.model.EffectClip
import com.example.domain.model.EffectType
import com.example.domain.model.Timeline
import com.example.domain.model.VideoClip
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Regression tests for the 8-agent effects audit's OVERLAY-TARGET finding: a Video/Photo effect
 * committed onto an OVERLAY clip used to match only the MAIN clip in [TimelineEvaluator], so the
 * commit succeeded ("{name} applied") while preview AND export rendered nothing — a silent no-op
 * in the exact feature the effects engine owns. The evaluator now accepts overlay targets with
 * the effect's own half-open window, exactly like the body branch always did.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VideoEffectOverlayTargetEvaluatorTest {
  private val main = VideoClip(id = "main", name = "main", uri = "main", timelineStartMs = 0, durationMs = 8000)
  private val overlay = VideoClip(id = "overlay", name = "overlay", uri = "overlay", timelineStartMs = 1000, durationMs = 5000)
  private val evaluator = TimelineEvaluator()

  @Test fun videoEffectOnOverlayTargetIsEvaluatedWhileTheOverlayIsVisible() {
    val timeline = Timeline(
      videoClips = listOf(main),
      overlayClips = listOf(overlay),
      effectClips = listOf(
        EffectClip(id = "fx", effectType = EffectType.GLITCH,
          targetClipId = "overlay", timelineStartMs = 1000, durationMs = 5000)
      )
    )
    // Before the overlay's window: nothing.
    assertEquals(0, evaluator.evaluate(timeline, 999).activeEffects.size)
    // Inside the overlay's window: the effect rides its own window.
    assertEquals(1, evaluator.evaluate(timeline, 1000).activeEffects.size)
    assertEquals(1, evaluator.evaluate(timeline, 5999).activeEffects.size)
    // At/after the overlay's half-open end: nothing (visibility is end-exclusive).
    assertEquals(0, evaluator.evaluate(timeline, 6000).activeEffects.size)
  }

  @Test fun videoEffectOnTheMainClipKeepsItsEstablishedWholeClipWindow() {
    // The established (and preserved) non-body semantics: a targeted effect is active whenever
    // its TARGET CLIP is visible — EffectsEngine.commitClipEffect always writes the clip's own
    // window into the EffectClip, so production data satisfies both readings. Only the overlay
    // support is new.
    val timeline = Timeline(
      videoClips = listOf(main),
      overlayClips = listOf(overlay),
      effectClips = listOf(
        EffectClip(id = "fx", effectType = EffectType.GLITCH,
          targetClipId = "main", timelineStartMs = 2000, durationMs = 2000)
      )
    )
    assertEquals(1, evaluator.evaluate(timeline, 2000).activeEffects.size)
    assertEquals(1, evaluator.evaluate(timeline, 4000).activeEffects.size)
    assertEquals(0, evaluator.evaluate(timeline, 8500).activeEffects.size)
  }

  @Test fun videoEffectTargetingAMissingClipNeverBecomesActive() {
    val timeline = Timeline(
      videoClips = listOf(main),
      effectClips = listOf(
        EffectClip(id = "fx", effectType = EffectType.GLITCH,
          targetClipId = "gone", timelineStartMs = 0, durationMs = 8000)
      )
    )
    assertEquals(0, evaluator.evaluate(timeline, 2500).activeEffects.size)
  }

  @Test fun photoEffectOnOverlayTargetIsEvaluatedLikeVideoEffects() {
    val timeline = Timeline(
      videoClips = listOf(main),
      overlayClips = listOf(overlay.copy(isVideo = false)),
      effectClips = listOf(
        EffectClip(id = "fx", effectType = EffectType.SEPIA_VINTAGE,
          targetClipId = "overlay", timelineStartMs = 1000, durationMs = 5000)
      )
    )
    assertEquals(1, evaluator.evaluate(timeline, 3000).activeEffects.size)
    assertEquals(0, evaluator.evaluate(timeline, 6000).activeEffects.size)
  }
}
