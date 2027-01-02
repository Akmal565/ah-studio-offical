package com.example.engine.effects.master

import com.example.domain.model.EffectClip
import com.example.domain.model.EffectType
import com.example.domain.model.ShapeClip
import com.example.domain.model.StickerClip
import com.example.domain.model.Timeline
import com.example.domain.model.VideoClip
import com.example.engine.SelectedTrackElement
import com.example.engine.TimelineEngine
import com.example.engine.timeline.TimelineEvaluator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Target identity and visibility contracts for BODY effects on non-media visual layers. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EffectLayerTargetingTest {

  private val main = VideoClip(
    id = "main", name = "main", uri = "main", timelineStartMs = 0L, durationMs = 8_000L
  )
  private val sticker = StickerClip(
    id = "sticker", timelineStartMs = 1_000L, durationMs = 4_000L
  )
  private val shape = ShapeClip(
    id = "shape", timelineStartMs = 2_000L, durationMs = 3_000L
  )

  @Test
  fun resolvesRasterLayersWithoutTreatingThemAsMedia() {
    val timeline = Timeline(
      videoClips = listOf(main), stickerClips = listOf(sticker), shapeClips = listOf(shape)
    )
    val stickerTarget = EffectLayerTarget.fromTimeline(timeline, sticker.id)
    val shapeTarget = EffectLayerTarget.fromTimeline(timeline, shape.id)

    assertEquals(EffectLayerKind.STICKER, stickerTarget?.kind)
    assertEquals(EffectLayerKind.SHAPE, shapeTarget?.kind)
    assertTrue(stickerTarget?.supportsBodyClipEffect == true)
    assertTrue(shapeTarget?.supportsBodyClipEffect == true)
    assertFalse(stickerTarget?.isMedia == true)
    assertFalse(shapeTarget?.isMedia == true)
    assertEquals(1_000L, stickerTarget!!.timelineStartMs)
    assertEquals(3_000L, shapeTarget!!.durationMs)
  }

  @Test
  fun bodyCommitPersistsAgainstTheSelectedRasterLayer() {
    val timelineEngine = TimelineEngine()
    timelineEngine.loadTimeline(
      Timeline(
        videoClips = listOf(main), stickerClips = listOf(sticker), shapeClips = listOf(shape)
      )
    )
    val engine = EffectsEngine(timelineEngine)
    val definition = MasterEffectRegistry.findById("body_glowing_double")!!

    assertTrue(engine.commit(sticker.id, MasterEffectCategory.BODY, definition).isSuccess)
    assertTrue(engine.commit(shape.id, MasterEffectCategory.BODY, definition).isSuccess)

    val effects = timelineEngine.timeline.value.effectClips
    assertEquals(2, effects.size)
    assertEquals(setOf(sticker.id, shape.id), effects.map { it.targetClipId }.toSet())
    assertTrue(effects.none { it.targetClipId == main.id })
    assertEquals(
      mapOf(sticker.id to sticker.durationMs, shape.id to shape.durationMs),
      effects.associate { it.targetClipId to it.durationMs }
    )
  }

  @Test
  fun rasterBodyEffectUsesItsOwnHalfOpenWindowAndRequiresVisibleTarget() {
    val effect = EffectClip(
      id = "shape-body", effectType = EffectType.BODY_GLOWING_DOUBLE,
      targetClipId = shape.id, timelineStartMs = 2_500L, durationMs = 1_000L
    )
    val timeline = Timeline(shapeClips = listOf(shape), effectClips = listOf(effect))
    val evaluator = TimelineEvaluator()

    assertEquals(0, evaluator.evaluate(timeline, 2_499L).activeEffects.size)
    assertEquals(1, evaluator.evaluate(timeline, 2_500L).activeEffects.size)
    assertEquals(1, evaluator.evaluate(timeline, 3_499L).activeEffects.size)
    assertEquals(0, evaluator.evaluate(timeline, 3_500L).activeEffects.size)
    assertEquals(0, evaluator.evaluate(timeline, 5_000L).activeEffects.size)
  }

  @Test
  fun stickerBodyEffectDoesNotLeakToMainClip() {
    val effect = EffectClip(
      id = "sticker-body", effectType = EffectType.BODY_FLAME_EYES,
      targetClipId = sticker.id, timelineStartMs = 1_000L, durationMs = 3_000L
    )
    val timeline = Timeline(
      videoClips = listOf(main), stickerClips = listOf(sticker), effectClips = listOf(effect)
    )
    val frame = TimelineEvaluator().evaluate(timeline, 2_000L)

    assertEquals(listOf(effect.id), frame.activeEffects.map { it.clip.id })
    assertEquals(sticker.id, frame.activeEffects.single().clip.targetClipId)
  }

  @Test
  fun directTimelineEffectUsesExplicitStickerSelection() {
    val timelineEngine = TimelineEngine()
    timelineEngine.loadTimeline(Timeline(videoClips = listOf(main), stickerClips = listOf(sticker)))
    timelineEngine.selectElement(SelectedTrackElement.Sticker(sticker.id))

    val created = timelineEngine.applyEffectToCurrentClip(EffectType.BODY_GLOWING_DOUBLE)

    assertEquals(sticker.id, created.targetClipId)
    assertEquals(sticker.timelineStartMs, created.timelineStartMs)
    assertEquals(sticker.durationMs, created.durationMs)
  }

  @Test
  fun poseSupportIsNarrowerThanAlphaMaskSupport() {
    val timeline = Timeline(
      videoClips = listOf(main),
      stickerClips = listOf(sticker, sticker.copy(id = "character", elementCategory = "characters")),
      shapeClips = listOf(shape),
    )
    val pose = MasterEffectRegistry.findById("body_flame_eyes")!!
    val mask = MasterEffectRegistry.findById("body_glowing_double")!!

    assertTrue(EffectLayerTarget.fromTimeline(timeline, shape.id)!!.supportsBodyEffect(mask))
    assertFalse(EffectLayerTarget.fromTimeline(timeline, shape.id)!!.supportsBodyEffect(pose))
    assertFalse(EffectLayerTarget.fromTimeline(timeline, sticker.id)!!.supportsBodyEffect(pose))
    assertTrue(EffectLayerTarget.fromTimeline(timeline, "character")!!.supportsBodyEffect(pose))
    assertTrue(EffectLayerTarget.fromTimeline(timeline, main.id)!!.supportsBodyEffect(pose))
  }

  @Test
  fun photoSupportsBodyEffects() {
    // CORRECTED by the 20-agent compositing audit (Agent 07): a photo VideoClip renders through
    // the same mask stage chain as video, and its cutout is clip-level (analysed once per clip),
    // so photo targets support the clip-based mask presets. The old version of this test pinned
    // the blanket photo refusal that made Body Effects video-only.
    val photo = main.copy(id = "photo", isVideo = false)
    val target = EffectLayerTarget.fromTimeline(Timeline(videoClips = listOf(photo)), photo.id)!!
    val mask = MasterEffectRegistry.findById("body_glowing_double")!!
    val pose = MasterEffectRegistry.bodyEffects.first { it.processor == EffectProcessorKind.POSE_CANVAS_OVERLAY }

    assertTrue(target.supportsBodyEffect(mask))
    assertTrue(target.supportsBodyClipEffect)
    assertTrue("pose presets commit on photos too (stills carry detectable landmarks)", target.supportsBodyEffect(pose))
    // Warp presets still need per-frame video landmarks.
    val warp = MasterEffectRegistry.bodyEffects.firstOrNull { it.bodyPreset != null }
    if (warp != null) assertFalse(target.supportsBodyEffect(warp))
  }
}
