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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BodyEffectsTimelineEvaluatorTest {
  private val main = VideoClip(id = "main", name = "main", uri = "main", timelineStartMs = 0, durationMs = 8000)
  private val overlay = VideoClip(id = "overlay", name = "overlay", uri = "overlay", timelineStartMs = 1000, durationMs = 5000)
  private val effect = EffectClip(id = "body", effectType = EffectType.BODY_GLOWING_DOUBLE,
    targetClipId = "main", timelineStartMs = 2000, durationMs = 3000)
  private val evaluator = TimelineEvaluator()

  @Test fun bodyEffectObeysOwnInterval() {
    val timeline = Timeline(videoClips = listOf(main), effectClips = listOf(effect))
    assertEquals(0, evaluator.evaluate(timeline, 1999).activeEffects.size)
    assertEquals(1, evaluator.evaluate(timeline, 2000).activeEffects.size)
    assertEquals(1, evaluator.evaluate(timeline, 4999).activeEffects.size)
    assertEquals(0, evaluator.evaluate(timeline, 5000).activeEffects.size)
  }

  @Test fun overlayTargetIsEvaluatedOnlyWhileVisible() {
    val timeline = Timeline(videoClips = listOf(main), overlayClips = listOf(overlay),
      effectClips = listOf(effect.copy(targetClipId = "overlay", timelineStartMs = 0, durationMs = 8000)))
    assertEquals(0, evaluator.evaluate(timeline, 999).activeEffects.size)
    assertEquals(1, evaluator.evaluate(timeline, 1000).activeEffects.size)
    assertEquals(0, evaluator.evaluate(timeline, 6000).activeEffects.size)
  }

  @Test fun hiddenBodyEffectIsNotEvaluated() {
    val timeline = Timeline(videoClips = listOf(main), effectClips = listOf(effect.copy(isHidden = true)))
    assertEquals(0, evaluator.evaluate(timeline, 2500).activeEffects.size)
  }
}
