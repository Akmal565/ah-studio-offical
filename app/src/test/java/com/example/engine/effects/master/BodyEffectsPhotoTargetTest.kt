package com.example.engine.effects.master

import com.example.domain.model.Timeline
import com.example.domain.model.VideoClip
import com.example.engine.TimelineEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * PHOTO / OVERLAY TARGET REGRESSION (20-agent compositing audit, Agent 07):
 *
 * Body Effects used to be video-only because of three redundant guards built on the false
 * premise that "the model never finds a person on a still photo" —
 * EffectsEngine.commit rejected every !isVideo target, the ViewModel draft preview refused
 * photos, and the panel silently retargeted a selected photo to an unrelated video clip.
 * Mask FX render on photos through the same SubjectCutoutStage path, and pose landmarks are
 * detected on stills (InputImage.fromBitmap), so the guards only blocked a working pipeline.
 *
 * Contract pinned here:
 *  - mask FX presets commit on PHOTO clips (main track) and on IMAGE overlays;
 *  - pose overlay presets commit on PHOTO clips on the MAIN track;
 *  - pose overlay presets on OVERLAY tracks stay refused HONESTLY (the pose-canvas stage
 *    consumes frame.activeClip only — a renderer limitation, not a target-selection rule).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BodyEffectsPhotoTargetTest {

  private lateinit var timelineEngine: TimelineEngine
  private lateinit var engine: EffectsEngine

  private val maskFx get() = MasterEffectRegistry.bodyEffects.filter { it.processor == EffectProcessorKind.BODY_SEGMENTATION_FX }
  private val poseFx get() = MasterEffectRegistry.bodyEffects.filter { it.processor == EffectProcessorKind.POSE_CANVAS_OVERLAY }

  @Before
  fun setUp() {
    timelineEngine = TimelineEngine()
    timelineEngine.loadTimeline(
      Timeline(
        videoClips = listOf(
          VideoClip(
            id = "photo1", name = "Portrait", uri = "content://media/photo1",
            durationMs = 4000L, timelineStartMs = 0L, isVideo = false
          )
        ),
        overlayClips = listOf(
          VideoClip(
            id = "ovimg", name = "OverlayPhoto", uri = "content://media/ovimg",
            durationMs = 4000L, timelineStartMs = 0L, isVideo = false, trackIndex = 1
          )
        )
      )
    )
    engine = EffectsEngine(timelineEngine)
  }

  @Test
  fun maskFxPresetsCommitOnPhotoClips() {
    for (definition in maskFx) {
      val result = engine.commit("photo1", MasterEffectCategory.BODY, definition, intensity = 0.8f)
      assertTrue("${definition.id} must commit on a photo: ${result.exceptionOrNull()}", result.isSuccess)
      val clip = timelineEngine.timeline.value.effectClips.single()
      assertEquals("${definition.id}: targeted at the photo", "photo1", clip.targetClipId)
      assertEquals("${definition.id}", definition.effectType, clip.effectType)
      assertTrue(engine.remove("photo1", MasterEffectCategory.BODY).isSuccess)
    }
  }

  @Test
  fun posePresetsCommitOnPhotoClipsOnTheMainTrack() {
    for (definition in poseFx) {
      val result = engine.commit("photo1", MasterEffectCategory.BODY, definition, intensity = 0.8f)
      assertTrue("${definition.id} must commit on a main-track photo: ${result.exceptionOrNull()}", result.isSuccess)
      val clip = timelineEngine.timeline.value.effectClips.single()
      assertEquals("${definition.id}: targeted at the photo", "photo1", clip.targetClipId)
      assertTrue(engine.remove("photo1", MasterEffectCategory.BODY).isSuccess)
    }
  }

  @Test
  fun maskFxCommitsOnImageOverlays() {
    val definition = maskFx.first()
    val result = engine.commit("ovimg", MasterEffectCategory.BODY, definition, intensity = 0.8f)
    assertTrue("mask FX must commit on an image overlay: ${result.exceptionOrNull()}", result.isSuccess)
    assertEquals("ovimg", timelineEngine.timeline.value.effectClips.single().targetClipId)
  }

  @Test
  fun posePresetCommitsOnImageOverlays() {
    // The layer-aware renderer (upstream bfac1c3) draws pose targets per overlay with the
    // overlay's own placement, and a still image overlay carries detectable landmarks, so the
    // old pose-on-overlay refusal no longer applies: the commit must SUCCEED and target the
    // overlay, never the main clip.
    val definition = poseFx.first()
    val result = engine.commit("ovimg", MasterEffectCategory.BODY, definition, intensity = 0.8f)
    assertTrue("pose preset must commit on an image overlay: ${result.exceptionOrNull()}", result.isSuccess)
    assertEquals("ovimg", timelineEngine.timeline.value.effectClips.single().targetClipId)
  }
}
