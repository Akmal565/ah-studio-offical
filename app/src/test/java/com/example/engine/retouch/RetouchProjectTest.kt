package com.example.engine.retouch

import com.example.data.local.TimelineSerializer
import com.example.domain.model.Timeline
import com.example.domain.model.VideoClip
import com.example.engine.retouch.state.RetouchFaceState
import com.example.engine.retouch.state.RetouchState
import com.example.engine.retouch.state.RetouchStateCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Master Retouch persistence: the retouch state rides VideoClip.retouchJson through the project
 * serializer exactly like colorGradeJson / faceReshape, so save/load/split/duplicate all work
 * without extra code. Legacy projects (no field) must decode unchanged.
 */
@RunWith(RobolectricTestRunner::class)
class RetouchProjectTest {

  @Test
  fun retouchSurvivesProjectSaveAndLoad() {
    val state = RetouchState(
      faces = mapOf(
        "face_1" to RetouchFaceState(
          skin = mapOf("smooth" to 0.7f, "dark_circle" to 0.3f),
          face = mapOf("slim" to 0.25f),
        )
      )
    )
    val clip = VideoClip(id = "retouch_clip", name = "c", retouchJson = RetouchStateCodec.encode(state))
    val json = TimelineSerializer.toJson(Timeline(videoClips = listOf(clip)))
    val loaded = TimelineSerializer.fromJsonOrNull(json)
    assertNotNull(loaded)
    val restored = RetouchStateCodec.decode(loaded!!.videoClips.single().retouchJson)
    assertEquals(0.7f, restored.faceState("face_1").skin["smooth"]!!, 1e-6f)
    assertEquals(0.25f, restored.faceState("face_1").face["slim"]!!, 1e-6f)
  }

  @Test
  fun untouchedClipKeepsNullRetouchAfterRoundTrip() {
    val clip = VideoClip(id = "clean", name = "c")
    val json = TimelineSerializer.toJson(Timeline(videoClips = listOf(clip)))
    val loaded = TimelineSerializer.fromJsonOrNull(json)
    assertNull(loaded!!.videoClips.single().retouchJson)
  }

  @Test
  fun legacyTimelineWithoutRetouchFieldStillLoads() {
    val legacy = """{"version":1,"videoClips":[{"id":"old","name":"legacy","timelineStartMs":0,
      "durationMs":1000,"sourceStartMs":0,"sourceEndMs":1000}]}"""
    val loaded = TimelineSerializer.fromJsonOrNull(legacy)
    assertNotNull(loaded)
    assertNull(loaded!!.videoClips.single().retouchJson)
    assertEquals(RetouchState.DEFAULT, RetouchStateCodec.decode(loaded.videoClips.single().retouchJson))
  }

  @Test
  fun coveragePolicyRequiresCompositorForRetouchedProject() {
    val state = RetouchState(faces = mapOf("primary" to RetouchFaceState(skin = mapOf("smooth" to 0.6f))))
    val timeline = Timeline(
      videoClips = listOf(VideoClip(id = "c", name = "c", retouchJson = RetouchStateCodec.encode(state)))
    )
    assertTrue(com.example.engine.preview.PreviewCoveragePolicy.requiresComposition(timeline))
    val clean = Timeline(videoClips = listOf(VideoClip(id = "c", name = "c")))
    assertFalse(com.example.engine.preview.PreviewCoveragePolicy.requiresComposition(clean))
  }

}
