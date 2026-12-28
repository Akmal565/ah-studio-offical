package com.example.data.local

import com.example.domain.model.EffectClip
import com.example.domain.model.EffectType
import com.example.domain.model.Timeline
import com.example.domain.model.VideoClip
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Effect stacks on IMAGE clips (main track and overlay track) must survive project save/reopen
 * exactly like video-clip effects: the target clip id, the window, the category and the colour
 * all round-trip through the project serializer (8-agent audit persistence row).
 */
class EffectClipTargetingPersistenceTest {

  @Test
  fun imageAndOverlayEffectClipsRoundTripThroughTheProjectSerializer() {
    val timeline = Timeline(
      videoClips = listOf(
        VideoClip(id = "img_main", name = "Main photo", uri = "file://main.jpg", durationMs = 5000L, timelineStartMs = 0L, isVideo = false)
      ),
      overlayClips = listOf(
        VideoClip(id = "img_ov", name = "PNG overlay", uri = "file://overlay.png", durationMs = 3000L, timelineStartMs = 2000L, isVideo = false)
      ),
      effectClips = listOf(
        EffectClip(
          id = "fx_main", effectType = EffectType.GLITCH, targetClipId = "img_main",
          timelineStartMs = 0L, durationMs = 5000L, effectCategory = "Video Effects", intensity = 0.7f
        ),
        EffectClip(
          id = "fx_ov", effectType = EffectType.SEPIA_VINTAGE, targetClipId = "img_ov",
          timelineStartMs = 2000L, durationMs = 3000L, effectCategory = "Photo Effects",
          intensity = 0.8f, colorArgb = 0xFF112233
        )
      )
    )

    val json = TimelineSerializer.toJson(timeline)
    val restored = TimelineSerializer.fromJsonOrNull(json)
    assertNotNull("the project must serialize and re-open", restored)

    assertTrue("the overlay image clip keeps its media kind", restored!!.overlayClips.single().let { !it.isVideo })
    assertTrue("the main image clip keeps its media kind", restored.videoClips.single().let { !it.isVideo })

    val fxMain = restored.effectClips.single { it.id == "fx_main" }
    assertEquals("targetClipId round-trips for main-image effects", "img_main", fxMain.targetClipId)
    assertEquals(5000L, fxMain.durationMs)
    assertEquals(0.7f, fxMain.intensity, 0.001f)

    val fxOv = restored.effectClips.single { it.id == "fx_ov" }
    assertEquals("targetClipId round-trips for overlay-image effects", "img_ov", fxOv.targetClipId)
    assertEquals("the effect's own window round-trips", 2000L, fxOv.timelineStartMs)
    assertEquals("the drafted colour round-trips", 0xFF112233, fxOv.colorArgb)
    assertEquals("Photo Effects", fxOv.effectCategory)
  }
}
