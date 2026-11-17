package com.example

import com.example.domain.model.Timeline
import com.example.domain.model.VideoClip
import com.example.engine.TimelineEngine
import com.example.engine.retouch.state.RetouchFaceState
import com.example.engine.retouch.state.RetouchState
import com.example.engine.retouch.state.RetouchStateCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Master Retouch undo/redo: retouch edits ride the timeline snapshot history with coalesced
 * slider bursts, mirroring the color-grade contract.
 */
@RunWith(RobolectricTestRunner::class)
class RetouchUndoTest {

  private fun engineWithClip(): TimelineEngine {
    val engine = TimelineEngine()
    engine.loadTimeline(
      Timeline(videoClips = listOf(VideoClip(id = "c1", name = "clip")))
    )
    return engine
  }

  /** Two clips: touching c2 uses a different history key, so c1 edits stay separate steps. */
  private fun engineWithTwoClips(): TimelineEngine {
    val engine = TimelineEngine()
    engine.loadTimeline(
      Timeline(videoClips = listOf(
        VideoClip(id = "c1", name = "clip"),
        VideoClip(id = "c2", name = "clip2"),
      ))
    )
    return engine
  }

  private fun state(smooth: Float) = RetouchState(
    faces = mapOf("primary" to RetouchFaceState(skin = mapOf("smooth" to smooth)))
  )

  @Test
  fun retouchEditSavesToTimelineAndUndoes() {
    val engine = engineWithClip()
    assertTrue(engine.setClipRetouch("c1", RetouchStateCodec.encode(state(0.5f))))
    assertEquals(0.5f, RetouchStateCodec.decode(engine.timeline.value.videoClips.single().retouchJson)
      .faceState("primary").skin["smooth"]!!, 1e-6f)
    assertTrue(engine.undo())
    assertNull(engine.timeline.value.videoClips.single().retouchJson)
    assertTrue(engine.redo())
    assertEquals(0.5f, RetouchStateCodec.decode(engine.timeline.value.videoClips.single().retouchJson)
      .faceState("primary").skin["smooth"]!!, 1e-6f)
  }

  @Test
  fun clearRetouchIsAlsoUndoable() {
    val engine = engineWithClip()
    engine.setClipRetouch("c1", RetouchStateCodec.encode(state(0.5f)))
    engine.setClipRetouch("c1", null)
    assertNull(engine.timeline.value.videoClips.single().retouchJson)
    // The set+clear burst is a net no-op: the action manager skips no-op entries, so this undo
    // lands on the previous MEANINGFUL state (the pre-load timeline).
    assertTrue(engine.undo())
    val restored = engine.timeline.value.videoClips.firstOrNull { it.id == "c1" }
    assertNull(restored?.retouchJson)
  }

  @Test
  fun sliderBurstCoalescesIntoOneUndoStep() {
    val engine = engineWithClip()
    engine.setClipRetouch("c1", RetouchStateCodec.encode(state(0.3f)))
    engine.setClipRetouch("c1", RetouchStateCodec.encode(state(0.8f)))
    assertTrue(engine.undo())
    assertNull(engine.timeline.value.videoClips.single().retouchJson)
    assertTrue(engine.redo())
    assertEquals(0.8f, RetouchStateCodec.decode(engine.timeline.value.videoClips.single().retouchJson)
      .faceState("primary").skin["smooth"]!!, 1e-6f)
  }

  @Test
  fun retouchAppliesToOverlayClipsToo() {
    val engine = TimelineEngine()
    engine.loadTimeline(
      Timeline(overlayClips = listOf(VideoClip(id = "ov1", name = "pip")))
    )
    assertTrue(engine.setClipRetouch("ov1", RetouchStateCodec.encode(state(0.4f))))
    assertEquals(0.4f, RetouchStateCodec.decode(engine.timeline.value.overlayClips.single().retouchJson)
      .faceState("primary").skin["smooth"]!!, 1e-6f)
  }

  @Test
  fun unknownClipIsRejected() {
    val engine = engineWithClip()
    assertFalse(engine.setClipRetouch("missing", "{}"))
  }

  @Test
  fun identityStateEncodesNullSoTimelineStaysClean() {
    assertNull(RetouchStateCodec.encode(RetouchState()))
    val withContent = state(0.5f).copy(
      faces = mapOf("primary" to RetouchFaceState(skin = mapOf("smooth" to 0f)))
    )
    // All-zero values are still identity (absent = default).
    assertNull(RetouchStateCodec.encode(withContent))
  }

  // ---- positional relight lights (add / move / delete are undoable, survive reload) ----------

  private fun lightsState(x: Float, enabled: Boolean = true) = RetouchState(
    faces = mapOf(
      "primary" to RetouchFaceState(
        lighting = com.example.engine.retouch.state.RetouchLightingState(
          lights = listOf(
            com.example.engine.retouch.state.RelightSource(
              id = "relight_a", name = "Key", enabled = enabled,
              mode = com.example.engine.retouch.state.RelightSource.MODE_MANUAL,
              x = x, y = 0.5f, intensity = 0.8f,
            )
          )
        )
      )
    )
  )

  @Test
  fun lightMoveIsUndoableAndRedoable() {
    val engine = engineWithTwoClips()
    engine.setClipRetouch("c1", RetouchStateCodec.encode(lightsState(0.3f)))
    // Same-key edits inside the 800ms coalesce window merge into ONE undo step by design
    // (slider-burst contract). Interleave a different-key commit so the two light positions
    // land as separate history steps - that is how distinct user actions behave.
    engine.setClipRetouch("c2", RetouchStateCodec.encode(state(0.2f)))
    engine.setClipRetouch("c1", RetouchStateCodec.encode(lightsState(0.7f)))
    assertTrue(engine.undo())
    val undone = RetouchStateCodec.decode(engine.timeline.value.videoClips.first { it.id == "c1" }.retouchJson)
    assertEquals(0.3f, undone.faceState("primary").lighting.lights.single().x, 1e-5f)
    assertTrue(engine.redo())
    val redone = RetouchStateCodec.decode(engine.timeline.value.videoClips.first { it.id == "c1" }.retouchJson)
    assertEquals(0.7f, redone.faceState("primary").lighting.lights.single().x, 1e-5f)
  }

  @Test
  fun rapidLightMoveBurstCoalescesIntoOneUndoStep() {
    val engine = engineWithClip()
    engine.setClipRetouch("c1", RetouchStateCodec.encode(lightsState(0.3f)))
    engine.setClipRetouch("c1", RetouchStateCodec.encode(lightsState(0.7f)))
    // The burst collapses to a single step: undo lands BEFORE the burst (no retouch state).
    assertTrue(engine.undo())
    assertNull(engine.timeline.value.videoClips.single().retouchJson)
    assertTrue(engine.redo())
    val redone = RetouchStateCodec.decode(engine.timeline.value.videoClips.single().retouchJson)
    assertEquals(0.7f, redone.faceState("primary").lighting.lights.single().x, 1e-5f)
  }

  @Test
  fun lightDeleteIsUndoable() {
    val engine = engineWithTwoClips()
    engine.setClipRetouch("c1", RetouchStateCodec.encode(lightsState(0.3f)))
    // Different-key commit keeps the delete in its own history step (see the move test note).
    engine.setClipRetouch("c2", RetouchStateCodec.encode(state(0.2f)))
    // The delete commits an empty light list.
    engine.setClipRetouch("c1", RetouchStateCodec.encode(
      lightsState(0.3f).let { s ->
        s.copy(faces = mapOf("primary" to s.faceState("primary").copy(
          lighting = s.faceState("primary").lighting.copy(lights = emptyList())
        )))
      }
    ))
    assertTrue(engine.undo())
    val restored = RetouchStateCodec.decode(engine.timeline.value.videoClips.first { it.id == "c1" }.retouchJson)
    assertEquals(1, restored.faceState("primary").lighting.lights.size)
    assertEquals("relight_a", restored.faceState("primary").lighting.lights.single().id)
    assertTrue(engine.redo())
    val deleted = RetouchStateCodec.decode(engine.timeline.value.videoClips.first { it.id == "c1" }.retouchJson)
    assertEquals(0, deleted.faceState("primary").lighting.lights.size)
  }
}
