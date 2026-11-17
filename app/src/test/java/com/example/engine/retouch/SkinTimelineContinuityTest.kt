package com.example.engine.retouch

import com.ahstudio.face.core.FaceBounds
import com.ahstudio.face.core.FaceLandmarks
import com.ahstudio.face.core.FaceRotation
import com.ahstudio.face.core.FaceTrackId
import com.ahstudio.face.core.FaceTrackState
import com.ahstudio.face.core.TrackedFace
import com.ahstudio.face.core.Vec2
import com.example.domain.model.Timeline
import com.example.domain.model.VideoClip
import com.example.engine.TimelineEngine
import com.example.engine.retouch.core.RetouchEngineRegistry
import com.example.engine.retouch.mesh.ClipMeshLookup
import com.example.engine.retouch.mesh.FaceIdentityTracker
import com.example.engine.retouch.mesh.RetouchFallbackMesh
import com.example.engine.retouch.mesh.RetouchFaceMesh
import com.example.engine.retouch.skin.SkinLookPresets
import com.example.engine.retouch.state.RetouchFaceState
import com.example.engine.retouch.state.RetouchState
import com.example.engine.retouch.state.RetouchStateCodec
import com.example.engine.retouch.video.RetouchFrameProcessor
import com.example.engine.timeline.TimelineSplitEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Locks the Skin Retouch timeline continuity fixes:
 *  1. Preview timestamp quantization collapses frame jitter onto stable cache slots.
 *  2. Nearest-cached mesh lookup bridges warmed timeline points (350ms stride) across EVERY
 *     point of a clip instead of dropping to empty after 250ms (the "only 1 point on the
 *     timeline shows skin retouch" bug).
 *  3. Genuine no-face scene cuts still resolve honestly to empty within the empty hold window.
 *  4. Out-of-order / backward seeks keep face identity slots intact.
 *  5. Multi-clip `setRetouchOnAllClips` and `TimelineSplitEngine.splitClipInTimeline` propagate
 *     skin retouch across every clip and split segment on the timeline (with undo/redo).
 */
@RunWith(RobolectricTestRunner::class)
class SkinTimelineContinuityTest {

  private fun trackedFace(id: Long = 1L, timeUs: Long = 0L) = TrackedFace(
    trackId = FaceTrackId(id), detectorTrackId = id.toInt(), timestampUs = timeUs,
    bounds = FaceBounds(0.30f, 0.20f, 0.70f, 0.80f),
    rotation = FaceRotation(0f, 0f, 0f),
    landmarks = FaceLandmarks(emptyMap()),
    classification = null, confidence = 0.95f, state = FaceTrackState.DETECTED,
    interOcular = 0.12f,
  )

  private fun meshAt(timeUs: Long, key: String = "face_1"): RetouchFaceMesh =
    RetouchFallbackMesh.fromTrackedFace(trackedFace(1L, timeUs), key)

  @Test
  fun previewQuantizationCollapsesPlaybackJitterOntoCachedBucket() {
    val q = ClipMeshLookup.quantizePreviewTimeUs(2_015_000L)
    assertEquals(2_000_000L, q)
    assertEquals(q, ClipMeshLookup.quantizePreviewTimeUs(2_039_999L))
    assertEquals(0L, ClipMeshLookup.quantizePreviewTimeUs(-10_000L))
  }

  @Test
  fun warmedTimelineCoversEveryPointOfClipWithoutDroppingPast250ms() {
    // Simulate a 6-second clip warmed by ClipMeshLookup.buildWarmScheduleUs.
    val schedule = ClipMeshLookup.buildWarmScheduleUs(0L, 6_000_000L)
    assertTrue("schedule should cover start and end", schedule.first() == 0L && schedule.last() == 6_000_000L)
    assertTrue("schedule should have dense samples across the clip", schedule.size >= 10)

    val cache = LinkedHashMap<Long, List<RetouchFaceMesh>>()
    for (t in schedule) {
      cache[t] = listOf(meshAt(t))
    }

    val state = RetouchState(
      faces = mapOf(
        RetouchState.FACE_PRIMARY to SkinLookPresets.applyPreset(RetouchFaceState(), "natural")
          .copy(skin = mapOf("smooth" to 0.6f))
      )
    )
    val registry = RetouchEngineRegistry()

    // Query EVERY 50ms from 0ms to 6000ms (including points >250ms away from any single tap):
    // every frame must resolve a real face mesh and build an active SkinPlan.
    for (ms in 0L..6_000L step 50L) {
      val us = ms * 1000L
      val picked = ClipMeshLookup.pickCachedPreview(cache, us)
      assertNotNull("frame at ${ms}ms must find a cached face mesh", picked)
      assertTrue("frame at ${ms}ms must have non-empty mesh", picked!!.second.isNotEmpty())
      val plan = RetouchFrameProcessor.buildPlan("clip", ms, state, registry, picked.second, null)
      assertEquals("frame at ${ms}ms dropped face plan", 1, plan.faces.size)
      assertNotNull("frame at ${ms}ms dropped skin pass", plan.faces.single().skin)
    }
  }

  @Test
  fun genuineNoFaceSceneCutHonorsEmptyResultWithinHoldWindow() {
    val cache = LinkedHashMap<Long, List<RetouchFaceMesh>>()
    cache[1_000_000L] = listOf(meshAt(1_000_000L))
    cache[2_000_000L] = emptyList() // detector ran at 2.0s and found NO face

    // Right next to 2.0s (within empty hold and strictly closer than 1.0s): honest empty.
    val cut = ClipMeshLookup.pickCachedPreview(cache, 2_050_000L)
    assertNotNull(cut)
    assertTrue("scene cut to faceless frame must stay empty", cut!!.second.isEmpty())

    // Near 1.0s: face stays active.
    val onFace = ClipMeshLookup.pickCachedPreview(cache, 1_100_000L)
    assertNotNull(onFace)
    assertEquals(1, onFace!!.second.size)
  }

  @Test
  fun longClipWarmScheduleStaysBoundedInSampleCount() {
    // A 10-minute clip must stay capped at PREVIEW_WARM_MAX_SAMPLES.
    val schedule = ClipMeshLookup.buildWarmScheduleUs(0L, 600_000_000L)
    assertTrue(schedule.size <= ClipMeshLookup.PREVIEW_WARM_MAX_SAMPLES)
    assertEquals(0L, schedule.first())
    assertEquals(600_000_000L, schedule.last())
  }

  @Test
  fun faceIdentityTrackerSurvivesBackwardScrubsSymmetrically() {
    val tracker = FaceIdentityTracker()
    val forward = tracker.assign("clip", listOf(Vec2(0.5f, 0.4f)), 15_000_000L)
    assertEquals(listOf("face_1"), forward)
    // Scrubbing back to 2s stays inside 10s? No, 13s jump -> expires old slot cleanly without crash.
    // Scrubbing back 4s (within 10s TTL) keeps the SAME face_1 slot.
    val backWithinTtl = tracker.assign("clip", listOf(Vec2(0.51f, 0.41f)), 11_000_000L)
    assertEquals(listOf("face_1"), backWithinTtl)
  }

  @Test
  fun setRetouchOnAllClipsAndSplitPreserveSkinRetouchAcrossWholeTimeline() {
    val skinState = RetouchState(
      faces = mapOf(
        RetouchState.FACE_PRIMARY to SkinLookPresets.applyPreset(RetouchFaceState(), "glow")
          .copy(skin = mapOf("smooth" to 0.55f))
      )
    )
    val json = RetouchStateCodec.encode(skinState)!!

    val engine = TimelineEngine()
    engine.loadTimeline(
      Timeline(
        videoClips = listOf(
          VideoClip(id = "c1", name = "part1", timelineStartMs = 0L, durationMs = 4_000L, sourceStartMs = 0L, sourceEndMs = 4_000L),
          VideoClip(id = "c2", name = "part2", timelineStartMs = 4_000L, durationMs = 4_000L, sourceStartMs = 0L, sourceEndMs = 4_000L),
        )
      )
    )

    // Apply to all clips in one undoable step.
    assertTrue(engine.setRetouchOnAllClips(json))
    assertEquals(listOf(json, json), engine.timeline.value.videoClips.map { it.retouchJson })

    // Split clip c1 in half: BOTH halves retain the skin retouch JSON.
    val split = TimelineSplitEngine.splitClipInTimeline(engine.timeline.value, "c1", 2_000L) { _, _ -> false }
    assertNotNull(split)
    assertEquals(3, split!!.timeline.videoClips.size)
    assertTrue(split.timeline.videoClips.all { it.retouchJson == json })

    // Undo restores all clips cleanly to null.
    assertTrue(engine.undo())
    assertTrue(engine.timeline.value.videoClips.all { it.retouchJson == null })
    assertFalse(com.example.engine.preview.PreviewCoveragePolicy.requiresComposition(engine.timeline.value))
    // Redo re-applies across all clips.
    assertTrue(engine.redo())
    assertTrue(engine.timeline.value.videoClips.all { it.retouchJson == json })
    assertTrue(com.example.engine.preview.PreviewCoveragePolicy.requiresComposition(engine.timeline.value))
  }
}
