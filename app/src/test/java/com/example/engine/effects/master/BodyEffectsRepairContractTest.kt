package com.example.engine.effects.master

import com.example.domain.model.EffectType
import com.example.domain.model.Timeline
import com.example.domain.model.VideoClip
import com.example.engine.TimelineEngine
import com.ahstudio.face.core.Vec2
import com.example.engine.effects.BodyPose
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Regression tests for the 2026-12-09 round-2 body-effects audit repairs — the contracts that
 * produced "the preset's track is added but the playback preview shows nothing" and could not
 * be repaired by the user:
 *
 *  1. WINDOW REPAIR: a committed effect whose segment no longer overlaps the host clip's
 *     current bounds rendered NOWHERE while [EffectsEngine.committedDefinition] still reported
 *     the preset as committed (card selected, success toast, disabled commit button). A
 *     same-type re-commit must snap a fully-desynced window back to the clip's bounds, and must
 *     NOT touch a window that still overlaps (a deliberate user placement).
 *  2. REMOVED-TYPE SWEEP: the ancient VFX_BODY_* catalog codes (fake fixed-coordinate shapes)
 *     must classify as removed body types so the stale-segment sweep clears them too.
 *  3. SELECTION EPOCH: every user selection bumps [BodyEffectsDraftRegistry.selectionEpoch] so
 *     the GPU stage's 3-strike latch re-arms when the user RE-TAPS the same preset.
 *  4. CROPPED-FRAMING POSE GATE: a torso/two-shoulder close-up (2/8 core joints = 0.25) must
 *     draw the pose overlays via the shoulder-anchor fallback; a legs-only framing must not.
 *  5. EMPTY-MASK GUARD: the mean-confidence threshold that turns an all-zero segmentation
 *     foreground into an honest "no person on this frame" verdict.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BodyEffectsRepairContractTest {

  private lateinit var timelineEngine: TimelineEngine
  private lateinit var engine: EffectsEngine

  @Before
  fun setUp() {
    timelineEngine = TimelineEngine()
    timelineEngine.loadTimeline(
      Timeline(
        videoClips = listOf(
          VideoClip(id = "v1", name = "Person", uri = "uri1", durationMs = 4000L, timelineStartMs = 0L)
        )
      )
    )
    engine = EffectsEngine(timelineEngine)
  }

  private val maskPreset get() = MasterEffectRegistry.findById("body_glowing_double")!!

  private fun committedEffect(): com.example.domain.model.EffectClip =
    timelineEngine.timeline.value.effectClips.single { it.targetClipId == "v1" }

  @Test
  fun sameTypeRecommitRepairsAWindowThatLeftTheClip() {
    engine.commit("v1", MasterEffectCategory.BODY, maskPreset, 0.8f, null)
    val original = committedEffect()
    assertEquals(0L, original.timelineStartMs)
    assertEquals(3000L, original.durationMs)

    // Simulate the desync the audit proved: the host clip was moved/trimmed so the stored
    // window now sits entirely outside the clip — the effect evaluated nowhere.
    timelineEngine.updateEffectClip(original.copy(timelineStartMs = 60_000L))
    assertEquals(60_000L, committedEffect().timelineStartMs)

    // Re-committing the SAME preset (unchanged intensity/colour) must repair the window.
    val result = engine.commit("v1", MasterEffectCategory.BODY, maskPreset, 0.8f, null)
    assertTrue(result.isSuccess)
    val repaired = committedEffect()
    assertEquals(0L, repaired.timelineStartMs)
    assertEquals(3000L, repaired.durationMs)
    assertEquals(0.8f, repaired.intensity, 0f)
    // Exactly one segment survives (no duplicate created by the repair).
    assertEquals(1, timelineEngine.timeline.value.effectClips.count { it.targetClipId == "v1" })
  }

  @Test
  fun sameTypeRecommitKeepsAWindowThatStillOverlapsTheClip() {
    engine.commit("v1", MasterEffectCategory.BODY, maskPreset, 0.8f, null)
    // A deliberate in-clip placement (the user dragged the segment): still overlapping.
    timelineEngine.updateEffectClip(committedEffect().copy(timelineStartMs = 500L, durationMs = 2000L))

    val result = engine.commit("v1", MasterEffectCategory.BODY, maskPreset, 0.9f, null)
    assertTrue(result.isSuccess)
    val effect = committedEffect()
    assertEquals(500L, effect.timelineStartMs)
    assertEquals(2000L, effect.durationMs)
    // Only the strength changed.
    assertEquals(0.9f, effect.intensity, 0f)
  }

  @Test
  fun removedBodyTypesIncludeTheAncientVfxBodyCatalogCodes() {
    // The enumerated legacy list stays.
    assertTrue(MasterEffectRegistry.isRemovedBodyType(EffectType.BODY_OUTLINE))
    assertTrue(MasterEffectRegistry.isRemovedBodyType(EffectType.BODY_PARTICLE_TRAIL))
    // The VFX_BODY_* fake-coordinate family joins the sweep.
    assertTrue(MasterEffectRegistry.isRemovedBodyType(EffectType.VFX_BODY_1))
    assertTrue(MasterEffectRegistry.isRemovedBodyType(EffectType.VFX_BODY_17))
    assertTrue(MasterEffectRegistry.isRemovedBodyType(EffectType.VFX_BODY_30))
    // Live presets and unrelated categories are NOT removed types.
    assertFalse(MasterEffectRegistry.isRemovedBodyType(maskPreset.effectType!!))
    assertFalse(MasterEffectRegistry.isRemovedBodyType(EffectType.SHAKE))
  }

  @Test
  fun selectionEpochAdvancesOnEveryUserSelection() {
    val before = BodyEffectsDraftRegistry.selectionEpoch
    BodyEffectsDraftRegistry.set(BodyEffectsDraft("clip", maskPreset, 0.8f))
    assertEquals(before + 1, BodyEffectsDraftRegistry.selectionEpoch)
    // Re-tapping the SAME preset still advances: this is what re-arms the GPU stage latch.
    BodyEffectsDraftRegistry.set(BodyEffectsDraft("clip", maskPreset, 0.8f))
    assertEquals(before + 2, BodyEffectsDraftRegistry.selectionEpoch)
  }

  @Test
  fun poseGateFallsBackToShoulderAnchorsOnCroppedFraming() {
    val shoulder = Vec2(0.4f, 0.3f)
    // Torso close-up: BlazePose reported knees/ankles below the likelihood floor, so the
    // 8-joint confidence is 2/8 = 0.25 — this framing used to render NOTHING.
    val torsoCloseUp = BodyPose(
      leftShoulder = shoulder, rightShoulder = Vec2(0.6f, 0.3f),
      leftHip = null, rightHip = null, leftKnee = null, rightKnee = null,
      leftAnkle = null, rightAnkle = null, confidence = 0.25f,
    )
    assertEquals(0.25f, BodyPoseOverlaySpec.confidenceGate(BodyPoseOverlayKind.STRUCK, torsoCloseUp)!!, 0f)
    assertEquals(0.25f, BodyPoseOverlaySpec.confidenceGate(BodyPoseOverlayKind.SKELETON, torsoCloseUp)!!, 0f)

    // A full-body pose keeps the original gate.
    val fullBody = torsoCloseUp.copy(
      leftHip = Vec2(0.45f, 0.5f), rightHip = Vec2(0.55f, 0.5f),
      leftKnee = Vec2(0.45f, 0.7f), rightKnee = Vec2(0.55f, 0.7f),
      leftAnkle = Vec2(0.45f, 0.9f), rightAnkle = Vec2(0.55f, 0.9f),
      confidence = 1f,
    )
    assertEquals(0.35f, BodyPoseOverlaySpec.confidenceGate(BodyPoseOverlayKind.STRUCK, fullBody)!!, 0f)

    // A legs-only shot has no torso anchor set: still honestly draws nothing.
    val legsOnly = BodyPose(
      leftShoulder = null, rightShoulder = null, leftHip = null, rightHip = null,
      leftKnee = Vec2(0.45f, 0.7f), rightKnee = Vec2(0.55f, 0.7f),
      leftAnkle = Vec2(0.45f, 0.9f), rightAnkle = Vec2(0.55f, 0.9f), confidence = 0.5f,
    )
    assertNull(BodyPoseOverlaySpec.confidenceGate(BodyPoseOverlayKind.STRUCK, legsOnly))
  }

  @Test
  fun emptyMaskGuardThresholdIsTheHonestNoPersonVerdict() {
    assertEquals(0.004f, com.example.engine.ai.cutout.SubjectMaskWorker.EMPTY_MASK_MEAN_CONFIDENCE, 0f)
    // A real subject occupying 3% of the frame at 60% confidence stays far above the guard.
    @Suppress("UNUSED_VARIABLE")
    val realSubject = FloatArray(100) { if (it < 3) 0.6f else 0f }
    val bytes = ByteArray(100) { if (it < 3) 153.toByte() else 0 }
    assertTrue(
      com.example.engine.ai.cutout.MaskDecoding.meanConfidence(bytes) >
        com.example.engine.ai.cutout.SubjectMaskWorker.EMPTY_MASK_MEAN_CONFIDENCE
    )
    // An all-zero foreground sits below it.
    val empty = ByteArray(100)
    assertTrue(
      com.example.engine.ai.cutout.MaskDecoding.meanConfidence(empty) <
        com.example.engine.ai.cutout.SubjectMaskWorker.EMPTY_MASK_MEAN_CONFIDENCE
    )
  }
}
