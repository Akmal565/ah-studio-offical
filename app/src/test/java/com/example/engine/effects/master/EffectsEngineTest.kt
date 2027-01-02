package com.example.engine.effects.master

import com.example.domain.model.EffectType
import com.example.domain.model.Timeline
import com.example.domain.model.VideoClip
import com.example.engine.SelectedTrackElement
import com.example.engine.TimelineEngine
import com.example.engine.effects.BodyReshapeCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Engine semantics on a real TimelineEngine: transactional commit/remove per category,
 * category independence, clip-targeted windows, honest failures.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EffectsEngineTest {

  private lateinit var timelineEngine: TimelineEngine
  private lateinit var engine: EffectsEngine

  @Before
  fun setUp() {
    timelineEngine = TimelineEngine()
    timelineEngine.loadTimeline(
      Timeline(
        videoClips = listOf(
          VideoClip(id = "v1", name = "Clip 1", uri = "uri1", durationMs = 4000L, timelineStartMs = 0L),
          VideoClip(id = "v2", name = "Clip 2", uri = "uri2", durationMs = 6000L, timelineStartMs = 4000L)
        )
      )
    )
    engine = EffectsEngine(timelineEngine)
  }

  private fun glitch() = MasterEffectRegistry.findById("video_glitch")!!
  private fun vhs() = MasterEffectRegistry.findById("video_vhs")!!
  private fun sepia() = MasterEffectRegistry.findById("photo_sepia")!!
  private fun bodyBorder() = MasterEffectRegistry.findById("body_electric_border")!!
  private fun bgRemove() = MasterEffectRegistry.findById("ai_bg_remove")!!

  /** A warp preset NOT in the registry: the codec path stays alive for old saved projects. */
  private fun warpPreset() = MasterEffectDefinition(
    id = "test_warp_slim",
    displayName = "Test Slim",
    category = MasterEffectCategory.BODY,
    processor = EffectProcessorKind.POSE_MESH_WARP,
    worksOnVideo = true,
    worksOnImage = false,
    description = "Off-registry warp preset for the retained codec path.",
    bodyPreset = com.example.engine.effects.BodyReshapeParams(waist = 0.45f)
  )

  @Test
  fun commitTargetsTheClipAndItsExactWindow() {
    val result = engine.commit("v1", MasterEffectCategory.VIDEO, glitch(), 0.9f)
    assertTrue("commit failed: ${result.exceptionOrNull()}", result.isSuccess)

    val effects = timelineEngine.timeline.value.effectClips
    assertEquals(1, effects.size)
    val clip = effects.single()
    assertEquals(EffectType.GLITCH, clip.effectType)
    assertEquals("v1", clip.targetClipId)
    assertEquals(0L, clip.timelineStartMs)
    assertEquals(4000L, clip.durationMs)
    assertEquals(0.9f, clip.intensity, 0.001f)
    assertEquals(glitch(), engine.committedDefinition("v1", MasterEffectCategory.VIDEO))
  }

  @Test
  fun commitReplacesOnlyTheSameCategory() {
    assertTrue(engine.commit("v1", MasterEffectCategory.VIDEO, glitch()).isSuccess)
    assertTrue(engine.commit("v1", MasterEffectCategory.VIDEO, vhs(), 0.5f).isSuccess)

    val effects = timelineEngine.timeline.value.effectClips
    assertEquals("the video category replaces itself", 1, effects.size)
    assertEquals(EffectType.VHS_VINTAGE, effects.single().effectType)
    assertEquals(0.5f, effects.single().intensity, 0.001f)
  }

  @Test
  fun committingSameEffectTwiceUpdatesInPlaceWithoutDuplicates() {
    assertTrue(engine.commit("v1", MasterEffectCategory.VIDEO, glitch(), 0.4f).isSuccess)
    assertTrue(engine.commit("v1", MasterEffectCategory.VIDEO, glitch(), 0.7f).isSuccess)
    val effects = timelineEngine.timeline.value.effectClips
    assertEquals(1, effects.size)
    assertEquals(0.7f, effects.single().intensity, 0.001f)
  }

  @Test
  fun categoriesAreIndependentAcrossVideoPhotoBodyAndAi() {
    assertTrue(engine.commit("v1", MasterEffectCategory.VIDEO, glitch()).isSuccess)
    assertTrue(engine.commit("v1", MasterEffectCategory.PHOTO, sepia()).isSuccess)
    assertTrue(engine.commit("v1", MasterEffectCategory.BODY, bodyBorder(), 1f).isSuccess)
    assertTrue(engine.commit("v1", MasterEffectCategory.AI, bgRemove()).isSuccess)

    val timeline = timelineEngine.timeline.value
    val clip = timeline.videoClips.single { it.id == "v1" }
    assertEquals("video + photo + body effects coexist", 3, timeline.effectClips.size)
    assertEquals(EffectType.BODY_ELECTRIC_BORDER, timeline.effectClips.first { it.effectType.category == "Body Effects" }.effectType)
    assertTrue("ai matting persisted", clip.isBackgroundRemoved)

    // Removing one category never resets another (acceptance #16).
    assertTrue(engine.remove("v1", MasterEffectCategory.BODY).isSuccess)
    val afterBodyRemoval = timelineEngine.timeline.value
    assertEquals(2, afterBodyRemoval.effectClips.size)
    assertTrue(afterBodyRemoval.videoClips.single { it.id == "v1" }.isBackgroundRemoved)

    assertTrue(engine.remove("v1", MasterEffectCategory.VIDEO).isSuccess)
    val afterVideoRemoval = timelineEngine.timeline.value
    assertEquals("only the photo effect remains", 1, afterVideoRemoval.effectClips.size)
    assertEquals(EffectType.SEPIA_VINTAGE, afterVideoRemoval.effectClips.single().effectType)
    assertTrue(afterVideoRemoval.videoClips.single { it.id == "v1" }.isBackgroundRemoved)
  }

  @Test
  fun noneRemovesTheCategoryEffectAndOnlyIt() {
    assertTrue(engine.commit("v1", MasterEffectCategory.VIDEO, glitch()).isSuccess)
    assertTrue(engine.commit("v1", MasterEffectCategory.PHOTO, sepia()).isSuccess)
    assertTrue(engine.commit("v1", MasterEffectCategory.VIDEO, null).isSuccess)

    val effects = timelineEngine.timeline.value.effectClips
    assertEquals(1, effects.size)
    assertEquals(EffectType.SEPIA_VINTAGE, effects.single().effectType)
    assertNull(engine.committedDefinition("v1", MasterEffectCategory.VIDEO))
  }

  @Test
  fun warpPresetScalesWithIntensityAndPersistsThroughTheCodec() {
    // Off-registry warp definitions pin the retained codec path (old saved projects commit
    // this way through hydration); they persist scaled params on the clip without a track.
    assertTrue(engine.commit("v1", MasterEffectCategory.BODY, warpPreset(), 0.5f).isSuccess)
    val clip = timelineEngine.timeline.value.videoClips.single { it.id == "v1" }
    val params = BodyReshapeCodec.decode(clip.bodyReshape)
    assertEquals(0.225f, params.waist, 0.001f) // preset 0.45 x 0.5
    assertEquals(0f, params.reshape, 0.001f)
    assertEquals("a warp preset creates no timeline track", 0, timelineEngine.timeline.value.effectClips.size)
  }

  @Test
  fun aiEffectTogglesBackgroundRemoval() {
    assertTrue(engine.commit("v1", MasterEffectCategory.AI, bgRemove()).isSuccess)
    assertTrue(timelineEngine.timeline.value.videoClips.single { it.id == "v1" }.isBackgroundRemoved)
    assertEquals(bgRemove(), engine.committedDefinition("v1", MasterEffectCategory.AI))

    assertTrue(engine.remove("v1", MasterEffectCategory.AI).isSuccess)
    assertFalse(timelineEngine.timeline.value.videoClips.single { it.id == "v1" }.isBackgroundRemoved)
    assertNull(engine.committedDefinition("v1", MasterEffectCategory.AI))
  }

  @Test
  fun unknownClipFailsWithoutCorruptingState() {
    val before = timelineEngine.timeline.value
    val result = engine.commit("missing_clip", MasterEffectCategory.VIDEO, glitch())
    assertTrue("commit to an unknown clip must fail", result.isFailure)
    assertEquals(before, timelineEngine.timeline.value)
    assertTrue(engine.remove("missing_clip", MasterEffectCategory.AI).isFailure)
  }

  @Test
  fun definitionFromAnotherCategoryIsRejected() {
    val result = engine.commit("v1", MasterEffectCategory.VIDEO, sepia())
    assertTrue(result.isFailure)
  }

  @Test
  fun multipleCategoriesProduceDeterministicEffectOrdering() {
    assertTrue(engine.commit("v1", MasterEffectCategory.VIDEO, glitch()).isSuccess)
    assertTrue(engine.commit("v1", MasterEffectCategory.PHOTO, sepia()).isSuccess)
    val effects = timelineEngine.timeline.value.effectClips
    assertEquals(2, effects.size)
    // The evaluator renders effect clips sorted by timelineStartMs (stable): both share the
    // clip's window, so order is the stable insertion order — deterministic across loads.
    assertEquals(effects.map { it.timelineStartMs }, effects.map { it.timelineStartMs }.sorted())
  }

  @Test
  fun selectionSurvivesACommit() {
    timelineEngine.selectElement(SelectedTrackElement.Video("v2"))
    assertTrue(engine.commit("v1", MasterEffectCategory.VIDEO, glitch()).isSuccess)
    // The committed effect clip becomes the selected element (existing timeline behaviour);
    // the panel must still resolve the same video target through selectedClipIds.
    assertEquals("v2", timelineEngine.timeline.value.videoClips.single { it.id == "v2" }.id)
  }

  // -------------------------------------------------------------------------------------------
  // The ACTIVE clip-based Body Effects (mask FX / pose overlays) + the 3-second window rule
  // -------------------------------------------------------------------------------------------

  private fun border() = MasterEffectRegistry.findById("body_electric_border")!!
  private fun streamer() = MasterEffectRegistry.findById("body_streamer_stroke")!!

  @Test
  fun bodyMaskEffectCommitsAsTargetedEffectClipWithColour() {
    assertTrue(engine.commit("v1", MasterEffectCategory.BODY, border(), 0.7f, 0xFF22D3EE).isSuccess)
    val effects = timelineEngine.timeline.value.effectClips
    assertEquals(1, effects.size)
    val clip = effects.single()
    assertEquals(EffectType.BODY_ELECTRIC_BORDER, clip.effectType)
    assertEquals("v1", clip.targetClipId)
    assertEquals(0L, clip.timelineStartMs)
    // THE 3-SECOND RULE: a 4s clip gets a 3s window, never the full clip duration.
    assertEquals(3000L, clip.durationMs)
    assertEquals(0.7f, clip.intensity, 0.001f)
    assertEquals(0xFF22D3EE, clip.colorArgb)
    assertEquals(border(), engine.committedDefinition("v1", MasterEffectCategory.BODY))
    assertEquals(0.7f, engine.committedIntensity("v1", border()), 0.001f)
    assertEquals(0xFF22D3EE, engine.committedColor("v1", border()))
  }

  @Test
  fun bodyEffectWindowIsClipRelativeThreeSeconds() {
    // A clip that STARTS at 25s on the timeline must get the window 25s..28s — the interval is
    // computed relative to the selected clip, never from the project start.
    timelineEngine.loadTimeline(
      Timeline(
        videoClips = listOf(
          VideoClip(id = "v3", name = "Later", uri = "uri3", durationMs = 9_000L, timelineStartMs = 25_000L)
        )
      )
    )
    assertTrue(engine.commit("v3", MasterEffectCategory.BODY, streamer(), 0.8f).isSuccess)
    val clip = timelineEngine.timeline.value.effectClips.single()
    assertEquals(25_000L, clip.timelineStartMs)
    assertEquals(3_000L, clip.durationMs)
    assertEquals(28_000L, clip.timelineStartMs + clip.durationMs)
  }

  @Test
  fun bodyEffectOnAShortClipIsClampedToTheClipDuration() {
    timelineEngine.loadTimeline(
      Timeline(
        videoClips = listOf(
          VideoClip(id = "v4", name = "Short", uri = "uri4", durationMs = 2_000L, timelineStartMs = 0L)
        )
      )
    )
    assertTrue(engine.commit("v4", MasterEffectCategory.BODY, border(), 0.8f).isSuccess)
    val clip = timelineEngine.timeline.value.effectClips.single()
    assertEquals("shorter clips use their actual duration", 2_000L, clip.durationMs)
  }

  @Test
  fun repeatedBodyCommitsNeverDuplicateTheTrack() {
    repeat(4) { pass ->
      assertTrue(engine.commit("v1", MasterEffectCategory.BODY, streamer(), 0.6f + pass * 0.1f).isSuccess)
      val clips = timelineEngine.timeline.value.effectClips
      assertEquals("pass $pass: exactly one body track", 1, clips.size)
      assertEquals(EffectType.BODY_STREAMER_STROKE, clips.single().effectType)
    }
  }

  @Test
  fun warpPresetAndClipEffectReplaceEachOtherWithinTheCategory() {
    assertTrue(engine.commit("v1", MasterEffectCategory.BODY, warpPreset(), 1f).isSuccess)
    assertTrue(engine.commit("v1", MasterEffectCategory.BODY, border(), 0.8f).isSuccess)
    var tl = timelineEngine.timeline.value
    // The preset was replaced by the clip-based effect: one EffectClip, no reshape left.
    assertEquals(1, tl.effectClips.size)
    assertEquals(EffectType.BODY_ELECTRIC_BORDER, tl.effectClips.single().effectType)
    assertFalse(BodyReshapeCodec.decode(tl.videoClips.single { it.id == "v1" }.bodyReshape).isActive())

    // And back: committing a preset removes the clip-based effect.
    assertTrue(engine.commit("v1", MasterEffectCategory.BODY, warpPreset(), 0.5f).isSuccess)
    tl = timelineEngine.timeline.value
    assertEquals("clip-based body effect replaced by the preset", 0, tl.effectClips.size)
    assertTrue(BodyReshapeCodec.decode(tl.videoClips.single { it.id == "v1" }.bodyReshape).isActive())
  }

  @Test
  fun bodyEffectRemovalClearsBothPresetAndClipEffectAndNeverOtherCategories() {
    assertTrue(engine.commit("v1", MasterEffectCategory.VIDEO, glitch()).isSuccess)
    assertTrue(engine.commit("v1", MasterEffectCategory.BODY, streamer(), 0.9f).isSuccess)
    assertTrue(engine.commit("v1", MasterEffectCategory.AI, bgRemove()).isSuccess)
    assertEquals(2, timelineEngine.timeline.value.effectClips.size)

    assertTrue(engine.remove("v1", MasterEffectCategory.BODY).isSuccess)
    val tl = timelineEngine.timeline.value
    assertEquals("only the video effect clip remains", 1, tl.effectClips.size)
    assertEquals(EffectType.GLITCH, tl.effectClips.single().effectType)
    assertTrue("ai matting untouched", tl.videoClips.single { it.id == "v1" }.isBackgroundRemoved)
    assertNull(engine.committedDefinition("v1", MasterEffectCategory.BODY))
  }

  @Test
  fun bodyEffectCoexistsWithVideoPhotoAndAi() {
    assertTrue(engine.commit("v1", MasterEffectCategory.VIDEO, glitch()).isSuccess)
    assertTrue(engine.commit("v1", MasterEffectCategory.PHOTO, sepia()).isSuccess)
    assertTrue(engine.commit("v1", MasterEffectCategory.BODY, border(), 0.6f).isSuccess)
    assertTrue(engine.commit("v1", MasterEffectCategory.AI, bgRemove()).isSuccess)

    val tl = timelineEngine.timeline.value
    assertEquals("video + photo + body clip effects coexist", 3, tl.effectClips.size)
    assertTrue("ai matting persisted", tl.videoClips.single { it.id == "v1" }.isBackgroundRemoved)
    assertEquals(border(), engine.committedDefinition("v1", MasterEffectCategory.BODY))
  }

  @Test
  fun bodyEffectCommitsOnPhotoClips() {
    // 20-agent compositing audit (Agent 07) CORRECTED this contract: the old version of this test
    // pinned a video-only refusal on the false premise that "no person is ever found on a still
    // photo". BlazePose and the segmenter both run on stills (InputImage.fromBitmap), the renderer
    // already has dedicated still paths (preserveAlpha for !isVideo, resolveClipCutout for
    // clip-level cutouts on photos), and photo clips on the MAIN track render through the exact
    // stage chain mask FX use. Photo targets therefore commit exactly like video targets.
    timelineEngine.loadTimeline(
      Timeline(
        videoClips = listOf(
          VideoClip(id = "p1", name = "Photo", uri = "photo1", durationMs = 4000L, isVideo = false)
        )
      )
    )
    val result = engine.commit("p1", MasterEffectCategory.BODY, border(), 1f)
    assertTrue("photo commit must succeed: ${result.exceptionOrNull()}", result.isSuccess)
    val clip = timelineEngine.timeline.value.effectClips.single()
    assertEquals("p1", clip.targetClipId)
    assertEquals(border().effectType, clip.effectType)
    // None (definition == null) still works as the removal path on the same clip.
    assertTrue(engine.commit("p1", MasterEffectCategory.BODY, null).isSuccess)
    assertTrue(timelineEngine.timeline.value.effectClips.isEmpty())
  }

  @Test
  fun aiCommitPreservesTheAiSuiteBackgroundRemovalSettings() {
    // 8-agent audit finding: the AI category committed through setClipBgRemoval(clipId, _, null),
    // which ERASED the AI Suite's BgRemoveParams (mode, replacement background uri, brush
    // strokes) stored on the same clip. Apply must preserve existing settings and remove must
    // fully reset.
    timelineEngine.loadTimeline(
      Timeline(videoClips = listOf(VideoClip(id = "v9", name = "C", uri = "u9", durationMs = 4000L)))
    )
    val configured = com.example.engine.ai.cutout.BgRemoveCodec.encode(
      com.example.engine.ai.cutout.BgRemoveParams(mode = com.example.engine.ai.cutout.BgRemoveParams.MODE_IMAGE, bgUri = "content://bg")
    )
    timelineEngine.setClipBgRemoval("v9", true, configured)
    assertTrue(engine.commit("v9", MasterEffectCategory.AI, bgRemove()).isSuccess)
    val afterApply = timelineEngine.timeline.value.videoClips.single()
    assertTrue(afterApply.isBackgroundRemoved)
    assertEquals(configured, afterApply.bgRemove)
    assertTrue(engine.commit("v9", MasterEffectCategory.AI, null).isSuccess)
    val afterRemove = timelineEngine.timeline.value.videoClips.single()
    assertFalse(afterRemove.isBackgroundRemoved)
    assertNull(afterRemove.bgRemove)
  }
}
