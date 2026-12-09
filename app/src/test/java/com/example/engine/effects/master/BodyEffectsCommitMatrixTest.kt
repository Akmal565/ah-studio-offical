package com.example.engine.effects.master

import com.example.domain.model.EffectType
import com.example.domain.model.Timeline
import com.example.domain.model.VideoClip
import com.example.engine.TimelineEngine
import com.example.engine.effects.BodyReshapeCodec
import com.example.engine.effects.BodyReshapeParams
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
 * THE COMMIT MATRIX: every Body Effects preset in [MasterEffectRegistry.bodyEffects] must produce
 * its intended timeline state, repeatably, without duplicates — the "some presets create a
 * timeline track while others do not" audit.
 *
 * The ACTIVE catalog is the ten 3-second clip-based presets (5 mask FX + 5 pose overlays); each
 * commits as a targeted EffectClip covering the FIRST 3 SECONDS of the host clip (or the whole
 * clip when it is shorter), which shows up as a timeline track and drives preview + export.
 *
 * The REMOVED legacy catalog (5 reshape presets + route card + 10 tracked/segmented presets) is
 * covered by the legacy-sweep tests: stale segments of deleted presets are swept off the clip on
 * the next commit, and the warp codec path still executes for off-registry definitions so old
 * saved projects keep rendering.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BodyEffectsCommitMatrixTest {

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

  private val clipBased get() = MasterEffectRegistry.bodyEffects.filter { it.effectType != null }
  private val warpPresets get() = MasterEffectRegistry.bodyEffects.filter { it.bodyPreset != null }
  private val routeCards get() = MasterEffectRegistry.bodyEffects.filter { it.isRouteOnly }

  @Test
  fun everyBodyPresetIsAccountedForExactlyOnce() {
    val all = MasterEffectRegistry.bodyEffects
    assertEquals("the ACTIVE catalog holds exactly the 10 new presets", 10, all.size)
    assertEquals("every active preset is clip-based (EffectType-carrying)", 10, clipBased.size)
    assertEquals("no warp presets remain in the active catalog", 0, warpPresets.size)
    assertEquals("no route cards remain in the active catalog", 0, routeCards.size)
    assertEquals("ids must be unique", all.size, all.map { it.id }.distinct().size)
    assertTrue(
      "clip-based presets must carry an executable processor",
      clipBased.all { it.processor == EffectProcessorKind.BODY_SEGMENTATION_FX || it.processor == EffectProcessorKind.POSE_CANVAS_OVERLAY }
    )
    assertEquals("5 mask FX presets", 5, clipBased.count { it.processor == EffectProcessorKind.BODY_SEGMENTATION_FX })
    assertEquals("5 pose overlay presets", 5, clipBased.count { it.processor == EffectProcessorKind.POSE_CANVAS_OVERLAY })
    // The REMOVED legacy types must be exactly the known deleted set (stale-segment sweep).
    assertEquals(10, MasterEffectRegistry.legacyBodyEffectTypes.size)
    assertTrue(
      "a removed legacy type must never be re-registered",
      MasterEffectRegistry.legacyBodyEffectTypes.none { legacy -> clipBased.any { it.effectType == legacy } }
    )
  }

  @Test
  fun everyClipBasedPresetCreatesExactlyOneThreeSecondTargetedTrack() {
    for (definition in clipBased) {
      val result = engine.commit("v1", MasterEffectCategory.BODY, definition, intensity = 0.85f, colorArgb = 0xFF112233L)
      assertTrue("${definition.id} commit failed: ${result.exceptionOrNull()}", result.isSuccess)

      val clips = timelineEngine.timeline.value.effectClips
      assertEquals("${definition.id}: exactly one track", 1, clips.size)
      val clip = clips.single()
      assertEquals(definition.id, definition.effectType, clip.effectType)
      assertEquals(definition.id, "v1", clip.targetClipId)
      assertEquals(definition.id, 0L, clip.timelineStartMs)
      // THE 3-SECOND RULE: the 4s clip gets a 3s window, never the full 4s.
      assertEquals(definition.id, 3000L, clip.durationMs)
      assertEquals(definition.id, 0.85f, clip.intensity, 0.0001f)
      assertEquals(definition.id, 0xFF112233L, clip.colorArgb)
      assertTrue(definition.id, clip.customName.isNotBlank())

      // Cleanup for the next iteration (each preset starts from a clean clip).
      assertTrue(engine.remove("v1", MasterEffectCategory.BODY).isSuccess)
      assertEquals("${definition.id}: removal clears the track", 0, timelineEngine.timeline.value.effectClips.size)
    }
  }

  @Test
  fun everyWarpPresetPersistsScaledParamsOnTheClipWithoutATrack() {
    // The active catalog carries no warp presets any more; the codec path is still exercised
    // through the off-registry definition in EffectsEngineTest so old projects keep rendering.
    for (definition in warpPresets) {
      val result = engine.commit("v1", MasterEffectCategory.BODY, definition, intensity = 0.8f)
      assertTrue("${definition.id} commit failed: ${result.exceptionOrNull()}", result.isSuccess)
      assertEquals("${definition.id} must not create an EffectClip", 0, timelineEngine.timeline.value.effectClips.size)
      val encoded = timelineEngine.timeline.value.videoClips.single().bodyReshape
      assertNotNull("${definition.id}: bodyReshape missing", encoded)
      val expected = definition.bodyPreset!!.scaledBy(0.8f)
      val params = BodyReshapeCodec.decode(encoded)
      assertEquals("${definition.id} waist", expected.waist, params.waist, 0.011f)
    }
  }

  @Test
  fun routeCardCommitsNothing() {
    if (routeCards.isEmpty()) return // no route cards in the active catalog — nothing to audit
    val route = routeCards.single()
    assertTrue(route.isRouteOnly)
    assertNull(route.effectType)
    val result = engine.commit("v1", MasterEffectCategory.BODY, route)
    assertTrue(result.isFailure)
    assertEquals(0, timelineEngine.timeline.value.effectClips.size)
  }

  @Test
  fun recommittingSamePresetUpdatesColorWithoutDuplicating() {
    val definition = MasterEffectRegistry.findById("body_electric_border")!!
    assertTrue(engine.commit("v1", MasterEffectCategory.BODY, definition, intensity = 0.8f, colorArgb = 0xFF112233L).isSuccess)
    assertTrue(engine.commit("v1", MasterEffectCategory.BODY, definition, intensity = 0.8f, colorArgb = 0xFF445566L).isSuccess)
    val clips = timelineEngine.timeline.value.effectClips
    assertEquals(1, clips.size)
    assertEquals(0xFF445566L, clips.single().colorArgb)
  }

  @Test
  fun repeatedSelectionNeverDuplicatesTracks() {
    val border = MasterEffectRegistry.findById("body_electric_border")!!
    repeat(5) { pass ->
      val result = engine.commit("v1", MasterEffectCategory.BODY, border, intensity = 0.5f + pass * 0.1f)
      assertTrue(result.isSuccess)
      val clips = timelineEngine.timeline.value.effectClips
      assertEquals("pass $pass: still exactly one track", 1, clips.size)
      assertEquals(border.effectType, clips.single().effectType)
    }
  }

  @Test
  fun switchingPresetsReplacesTheTrackInsteadOfStacking() {
    for (definition in clipBased) {
      val result = engine.commit("v1", MasterEffectCategory.BODY, definition, 0.8f)
      assertTrue("${definition.id}: ${result.exceptionOrNull()}", result.isSuccess)
      assertEquals("switching to ${definition.id} keeps ONE track", 1, timelineEngine.timeline.value.effectClips.size)
      assertEquals(definition.effectType, timelineEngine.timeline.value.effectClips.single().effectType)
    }
  }

  @Test
  fun switchingBetweenWarpAndClipEffectReplacesWithinTheCategory() {
    // The registry no longer registers warp presets, but the engine's codec path must keep
    // working for off-registry definitions (old saved projects). Warp first: no track, params
    // on the clip.
    val warp = offRegistryWarpPreset()
    assertTrue(engine.commit("v1", MasterEffectCategory.BODY, warp, 0.9f).isSuccess)
    assertEquals(0, timelineEngine.timeline.value.effectClips.size)
    assertNotNull(timelineEngine.timeline.value.videoClips.single().bodyReshape)

    // Clip-based effect replaces the preset: the track appears, the reshape clears.
    val border = MasterEffectRegistry.findById("body_electric_border")!!
    assertTrue(engine.commit("v1", MasterEffectCategory.BODY, border, 0.8f).isSuccess)
    assertEquals(1, timelineEngine.timeline.value.effectClips.size)
    assertNull(timelineEngine.timeline.value.videoClips.single().bodyReshape)

    // And back: the preset replaces the clip effect.
    assertTrue(engine.commit("v1", MasterEffectCategory.BODY, warp, 0.9f).isSuccess)
    assertEquals(0, timelineEngine.timeline.value.effectClips.size)
    assertNotNull(timelineEngine.timeline.value.videoClips.single().bodyReshape)
  }

  @Test
  fun committedMaskEffectsEvaluateActiveAtTheirClipWindow() {
    // The full pipeline contract: the EffectClip the engine commits MUST evaluate as active
    // while the playhead is inside the host clip — that is what feeds frame.activeEffects
    // (TimelineEvaluator) and with it bodyMaskParamsFor in the compositor.
    val drawn = MasterEffectRegistry.findById("body_hand_drawn")!!
    assertTrue(engine.commit("v1", MasterEffectCategory.BODY, drawn, 0.85f).isSuccess)
    val timeline = timelineEngine.timeline.value
    val clip = timeline.effectClips.single()
    assertEquals(EffectType.BODY_HAND_DRAWN, clip.effectType)
    // Window covers 0..3000 of the 4s clip: active at 2s, INACTIVE at 3.5s (the 3-second rule).
    assertTrue(clip.timelineStartMs <= 2000L && 2000L < clip.timelineStartMs + clip.durationMs)
    assertFalse(
      "the body effect must NOT stay active after its 3s window",
      3500L >= clip.timelineStartMs && 3500L < clip.timelineStartMs + clip.durationMs
    )
    assertTrue(clip.timelineStartMs + clip.durationMs <= 4000L)
  }

  @Test
  fun removalNeverTouchesOtherCategories() {
    val glitch = MasterEffectRegistry.findById("video_glitch")!!
    assertTrue(engine.commit("v1", MasterEffectCategory.VIDEO, glitch, 0.7f).isSuccess)
    assertTrue(engine.commit("v1", MasterEffectCategory.BODY, MasterEffectRegistry.findById("body_glowing_double")!!, 0.8f).isSuccess)
    assertEquals(2, timelineEngine.timeline.value.effectClips.size)

    assertTrue(engine.remove("v1", MasterEffectCategory.BODY).isSuccess)
    val remaining = timelineEngine.timeline.value.effectClips
    assertEquals(1, remaining.size)
    assertEquals(EffectType.GLITCH, remaining.single().effectType)
  }

  @Test
  fun committingANewBodyPresetSweepsLegacySegmentsOffTheClip() {
    // Old saved projects can carry EffectClips of the REMOVED presets. They are inert (no
    // registered processor), but they must not resurface: the next commit sweeps them.
    val legacy = timelineEngine.addEffectClip(EffectType.BODY_SILHOUETTE)
    timelineEngine.updateEffectClip(
      legacy.copy(timelineStartMs = 0L, durationMs = 4000L, targetClipId = "v1", customName = "Body Silhouette")
    )
    assertEquals(1, timelineEngine.timeline.value.effectClips.size)

    assertTrue(engine.commit("v1", MasterEffectCategory.BODY, MasterEffectRegistry.findById("body_electric_burn")!!, 0.85f).isSuccess)
    val clips = timelineEngine.timeline.value.effectClips
    assertEquals("the stale legacy segment was swept", 1, clips.size)
    assertEquals(EffectType.BODY_ELECTRIC_BURN, clips.single().effectType)
  }

  @Test
  fun bodyEffectWindowIsExactlyThreeSecondsOnLongClipsAndClampedOnShortOnes() {
    // Long clip (10s) starting at 25s on the timeline: window MUST be 25s..28s (clip-relative).
    timelineEngine.loadTimeline(
      Timeline(
        videoClips = listOf(
          VideoClip(id = "long", name = "Long", uri = "u", durationMs = 10_000L, timelineStartMs = 25_000L),
          VideoClip(id = "short", name = "Short", uri = "u2", durationMs = 2_000L, timelineStartMs = 35_000L)
        )
      )
    )
    val preset = MasterEffectRegistry.findById("body_flash_glassing")!!

    assertTrue(engine.commit("long", MasterEffectCategory.BODY, preset, 0.9f).isSuccess)
    timelineEngine.timeline.value.effectClips.single { it.targetClipId == "long" }.let { clip ->
      assertEquals(25_000L, clip.timelineStartMs)
      assertEquals("the body window is exactly 3 seconds, not the clip duration", 3_000L, clip.durationMs)
      assertEquals(28_000L, clip.timelineStartMs + clip.durationMs)
    }

    // Short clip (2s): the effect is clamped to the clip's actual duration.
    assertTrue(engine.commit("short", MasterEffectCategory.BODY, preset, 0.9f).isSuccess)
    timelineEngine.timeline.value.effectClips.single { it.targetClipId == "short" }.let { clip ->
      assertEquals(35_000L, clip.timelineStartMs)
      assertEquals("shorter clips use their actual duration", 2_000L, clip.durationMs)
    }

    // Video effects keep the legacy whole-clip window — the 3-second rule is Body-only.
    assertTrue(engine.commit("long", MasterEffectCategory.VIDEO, MasterEffectRegistry.findById("video_glitch")!!, 0.9f).isSuccess)
    timelineEngine.timeline.value.effectClips.single { it.targetClipId == "long" && it.effectType == EffectType.GLITCH }.let { clip ->
      assertEquals("video effects are not capped", 10_000L, clip.durationMs)
    }
  }

  @Test
  fun everyClipBasedBodyTypeIsRegisteredInTheLegacyEnum() {
    // The timeline lane UI reads EffectType.displayName for the track title; the lane label
    // must be user-visible text and stay inside the Body Effects category.
    for (definition in clipBased) {
      val type = definition.effectType!!
      assertTrue(type.displayName.isNotBlank())
      assertEquals("Body Effects", type.category)
    }
  }

  @Test
  fun falsePathPresetsNeverRenderAsMaskOrPose() {
    for (definition in warpPresets + routeCards) {
      val type = definition.effectType ?: continue
      assertNull("${definition.id} must not resolve to a mask mode", MasterEffectRegistry.maskModeForType(type))
      assertNull("${definition.id} must not resolve to a pose overlay", MasterEffectRegistry.poseOverlayForType(type))
    }
    assertFalse(MasterEffectRegistry.isClipBodyEffectType(EffectType.BLUR))
  }

  /** A warp preset NOT in the registry — exercises the retained codec path for old projects. */
  private fun offRegistryWarpPreset() = MasterEffectDefinition(
    id = "test_warp_slim",
    displayName = "Test Slim",
    category = MasterEffectCategory.BODY,
    processor = EffectProcessorKind.POSE_MESH_WARP,
    worksOnVideo = true,
    worksOnImage = false,
    description = "Off-registry warp preset used by the tests to pin the codec path.",
    bodyPreset = BodyReshapeParams(waist = 0.45f)
  )
}
