package com.example.data.local

import com.example.domain.model.CropCanvasMode
import com.example.domain.model.CropSettings
import com.example.domain.model.Timeline
import com.example.domain.model.VideoClip
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class CropTimelineSerializationTest {

  @Test
  fun committedCropRoundTripsThroughTheExistingTimelineSerializer() {
    val crop = CropSettings(
      left = 0.12f,
      top = 0.06f,
      right = 0.18f,
      bottom = 0.14f,
      rotationDegrees = 13.5f,
      presetId = "16_9",
      flipHorizontal = true,
      flipVertical = false,
      canvasMode = CropCanvasMode.FILL
    )
    val original = Timeline(
      videoClips = listOf(VideoClip(id = "clip", name = "Photo", isVideo = false, crop = crop))
    )

    val restored = TimelineSerializer.fromJsonOrNull(TimelineSerializer.toJson(original))
    assertNotNull(restored)
    assertEquals(crop, restored!!.videoClips.single().crop)
  }
}
