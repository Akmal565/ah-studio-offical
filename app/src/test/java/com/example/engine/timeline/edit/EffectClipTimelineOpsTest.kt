package com.example.engine.timeline.edit

import com.example.domain.model.EffectClip
import com.example.domain.model.EffectType
import com.example.domain.model.Timeline
import com.example.domain.model.TrackSettings
import com.example.domain.model.TrackType
import com.example.domain.model.VideoClip
import com.example.engine.SelectedTrackElement
import com.example.engine.TimelineEngine
import com.example.engine.effects.master.EffectsEngine
import com.example.engine.effects.master.MasterEffectRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Timeline-state integrity for the universal Effects Engine (8-agent audit): deleting a host clip
 * must delete the EffectClips TARGETED at it (no ghost effects in saved projects), duplicating a
 * media clip must CARRY its committed effects, and a re-commit (intensity/colour change) must be
 * undoable. All of these previously desynced for image and overlay clips.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EffectClipTimelineOpsTest {

  private val mainVideo = VideoClip(id = "v1", name = "Main", uri = "u1", durationMs = 4000L, timelineStartMs = 0L)
  private val overlayImage = VideoClip(
    id = "ov1", name = "Overlay image", uri = "file://overlay.png",
    durationMs = 4000L, timelineStartMs = 1000L, isVideo = false
  )
  private val overlayVideo = VideoClip(
    id = "ov2", name = "Overlay video", uri = "file://overlay.mp4",
    durationMs = 3000L, timelineStartMs = 6000L, isVideo = true
  )
  private val adjustmentLayer = EffectClip(id = "fx_adj", effectType = EffectType.GLOW, targetClipId = null)
  private val effectForMain = EffectClip(
    id = "fx_v1", effectType = EffectType.GLITCH, targetClipId = "v1",
    timelineStartMs = 0L, durationMs = 4000L
  )
  private val effectForOverlay = EffectClip(
    id = "fx_ov1", effectType = EffectType.SEPIA_VINTAGE, targetClipId = "ov1",
    timelineStartMs = 1000L, durationMs = 4000L, effectCategory = "Photo Effects"
  )

  private lateinit var timelineEngine: TimelineEngine

  @Before
  fun setUp() {
    timelineEngine = TimelineEngine()
    timelineEngine.loadTimeline(
      Timeline(
        videoClips = listOf(mainVideo),
        overlayClips = listOf(overlayImage, overlayVideo),
        effectClips = listOf(adjustmentLayer, effectForMain, effectForOverlay)
      )
    )
  }

  @Test
  fun normalDeleteRemovesTheEffectClipsTargetingTheDeletedClip() {
    val next = TimelineClipEdits.normalDelete(
      timelineEngine.timeline.value,
      setOf("ov1")
    )!!

    assertEquals("the deleted clip's targeted effect is gone", 2, next.effectClips.size)
    assertEquals(setOf("fx_adj", "fx_v1"), next.effectClips.map { it.id }.toSet())
    assertEquals("the host clip is gone", 1, next.overlayClips.size)
  }

  @Test
  fun lockedEffectTrackKeepsItsClipsUntouched() {
    val locked = Timeline(
      videoClips = listOf(mainVideo),
      overlayClips = listOf(overlayImage, overlayVideo),
      effectClips = listOf(adjustmentLayer, effectForMain, effectForOverlay),
      trackSettings = mapOf(TrackType.EFFECT to TrackSettings(TrackType.EFFECT, isLocked = true))
    )
    val next = TimelineClipEdits.normalDelete(locked, setOf("ov1"))!!
    assertEquals("a locked effect track is not edited by a media delete", 3, next.effectClips.size)
  }

  @Test
  fun rippleDeleteRemovesTheEffectClipsTargetingTheDeletedClip() {
    val next = TimelineClipEdits.rippleDelete(
      timelineEngine.timeline.value,
      setOf("ov1")
    )!!

    assertTrue(
      "orphaned effect must not survive a ripple delete",
      next.effectClips.none { it.id == "fx_ov1" }
    )
    assertTrue("unrelated effects survive", next.effectClips.any { it.id == "fx_v1" })
  }

  @Test
  fun duplicateOverlayCarriesItsCommittedEffectClips() {
    assertTrue(timelineEngine.duplicateClips(setOf("ov1")))

    val timeline = timelineEngine.timeline.value
    val duplicate = timeline.overlayClips.first { it.id != "ov1" && it.id != "ov2" }
    assertEquals("the duplicate starts right after the original", 5000L, duplicate.timelineStartMs)
    assertEquals("the duplicate keeps the media kind", false, duplicate.isVideo)

    val carried = timeline.effectClips.filter { it.targetClipId == duplicate.id }
    assertEquals("the committed overlay effect is carried exactly once", 1, carried.size)
    val copy = carried.single()
    assertTrue("the carried effect is a NEW clip row", copy.id != effectForOverlay.id)
    assertEquals("the carried window follows the duplicate's start", 5000L, copy.timelineStartMs)
    assertEquals(4000L, copy.durationMs)
    assertEquals("the original effect still targets the original clip", "ov1", effectForOverlay.targetClipId)
    assertTrue("the original effect row is untouched", timeline.effectClips.any { it.id == "fx_ov1" && it.targetClipId == "ov1" })
  }

  @Test
  fun duplicateSelectedOverlayCarriesItsCommittedEffectClips() {
    timelineEngine.selectElement(SelectedTrackElement.Overlay("ov1"))
    assertTrue(timelineEngine.duplicateSelected())

    val timeline = timelineEngine.timeline.value
    val duplicate = timeline.overlayClips.first { it.id != "ov1" && it.id != "ov2" }
    val carried = timeline.effectClips.filter { it.targetClipId == duplicate.id }
    assertEquals("the single-clip duplicate carries its effect too", 1, carried.size)
    assertEquals(5000L, carried.single().timelineStartMs)
  }

  @Test
  fun duplicatingADestroyedSelectionDoesNotStealOtherClipsEffects() {
    // A clip WITHOUT committed effects must not pick up unrelated effect rows when duplicated.
    timelineEngine.selectElement(SelectedTrackElement.Overlay("ov2"))
    assertTrue(timelineEngine.duplicateSelected())
    val duplicate = timelineEngine.timeline.value.overlayClips.single { it.id != "ov1" && it.id != "ov2" }
    assertEquals("no effects were carried to an effect-less clip", 0, timelineEngine.timeline.value.effectClips.count { it.targetClipId == duplicate.id })
  }

  @Test
  fun effectRecommitIsUndoable() {
    val engine = EffectsEngine(timelineEngine)
    val glitch = MasterEffectRegistry.findById("video_glitch")!!
    assertTrue(engine.commit("v1", com.example.engine.effects.master.MasterEffectCategory.VIDEO, glitch, 0.4f).isSuccess)
    val committed = { timelineEngine.timeline.value.effectClips.first { it.targetClipId == "v1" } }
    assertEquals(0.4f, committed().intensity, 0.001f)

    assertTrue(engine.commit("v1", com.example.engine.effects.master.MasterEffectCategory.VIDEO, glitch, 0.8f).isSuccess)
    assertEquals(0.8f, committed().intensity, 0.001f)

    assertTrue("the intensity re-commit recorded an undo step", timelineEngine.undo())
    assertEquals(0.4f, committed().intensity, 0.001f)
  }
}
