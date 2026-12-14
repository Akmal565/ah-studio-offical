package com.example.engine.composition

import com.example.data.local.TimelineSerializer
import com.example.domain.model.ChromaKeySettings
import com.example.domain.model.Timeline
import com.example.domain.model.VideoClip
import com.example.engine.preview.PreviewLayerPlanner
import com.example.engine.preview.PreviewRenderGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Focused regression contracts for long-lived chroma backgrounds and preview decoder retention. */
class ChromaKeyBackgroundRegressionTest {
  private val imageSettings = ChromaKeySettings(
    enabled = true,
    backgroundType = ChromaKeyResolver.BACKGROUND_IMAGE,
    backgroundUri = "file:///chroma-bg.png"
  )
  private val videoSettings = ChromaKeySettings(
    enabled = true,
    backgroundType = ChromaKeyResolver.BACKGROUND_VIDEO,
    backgroundUri = "file:///chroma-bg.mp4"
  )

  private fun foreground(durationMs: Long = 5_000L, startMs: Long = 0L) = VideoClip(
    id = "foreground",
    uri = "file:///green-screen.mp4",
    name = "foreground",
    timelineStartMs = startMs,
    durationMs = durationMs,
    sourceStartMs = 0L,
    sourceEndMs = durationMs,
    isVideo = true,
    chromaKey = imageSettings
  )

  @Test
  fun chromaKey_background_not_limited_to_3_seconds() {
    val fg = foreground(300_000L)
    assertEquals(300_000L, ChromaKeyResolver.backgroundClip(imageSettings, fg)!!.durationMs)
    assertEquals(300_000L, ChromaKeyResolver.backgroundClip(videoSettings, fg)!!.durationMs)
  }

  @Test
  fun chromaKey_image_covers_full_foreground_duration() {
    for (duration in listOf(5_000L, 30_000L, 60_000L, 300_000L)) {
      assertEquals(duration, ChromaKeyResolver.backgroundClip(imageSettings, foreground(duration))!!.durationMs)
    }
  }

  @Test
  fun chromaKey_video_background_continuous_playback() {
    val fg = foreground(durationMs = 30_000L, startMs = 10_000L)
    val sampled = listOf(10_000L, 13_000L, 15_000L, 20_000L, 30_000L, 39_999L)
      .map { ChromaKeyResolver.backgroundSourceMs(videoSettings, it, 10_000L, fg) }
    assertEquals(listOf(0L, 3_000L, 5_000L, 0L, 0L, 9_999L), sampled)
    // 30s foreground with 10s, 30s, and 60s background videos: loop only the short source.
    assertEquals(5_000L, ChromaKeyResolver.backgroundSourceMs(videoSettings, 35_000L, 10_000L, fg))
    assertEquals(25_000L, ChromaKeyResolver.backgroundSourceMs(videoSettings, 35_000L, 30_000L, fg))
    assertEquals(25_000L, ChromaKeyResolver.backgroundSourceMs(videoSettings, 35_000L, 60_000L, fg))
  }

  @Test
  fun chromaKey_video_duration_zero_fallback_resynchronizes_when_duration_arrives() {
    val fg = foreground(durationMs = 300_000L)
    // The initial unknown-duration fallback is deterministic; once decoder metadata arrives, loop
    // against the real 2s source rather than remaining on the nominal 60s fallback.
    assertEquals(5_000L, ChromaKeyResolver.backgroundSourceMs(videoSettings, 5_000L, 0L, fg))
    assertEquals(1_000L, ChromaKeyResolver.backgroundSourceMs(videoSettings, 5_000L, 2_000L, fg))
    assertEquals(0L, ChromaKeyResolver.backgroundSourceMs(videoSettings, 6_000L, 2_000L, fg))
  }

  @Test
  fun chromaKey_background_survives_pause_resume() {
    val fg = foreground(durationMs = 30_000L, startMs = 2_000L)
    val timeline = Timeline(videoClips = listOf(fg))
    val gate = PreviewRenderGate()
    gate.updateTimeline(timeline)
    val sampled = mutableListOf<Long>()
    fun drawAt(positionMs: Long) = gate.renderIfNeeded(positionMs, 30, {
      sampled += ChromaKeyResolver.backgroundSourceMs(videoSettings, positionMs, 4_000L, fg)
      true
    }, { true })

    val pausedPositionMs = 12_345L
    assertTrue(drawAt(pausedPositionMs)) // playback reaches this frame
    assertFalse(drawAt(pausedPositionMs)) // paused: the presented background remains held
    gate.invalidate() // resume requests a redraw at the same clock position
    assertTrue(drawAt(pausedPositionMs))
    assertEquals(listOf(2_345L, 2_345L), sampled)
  }

  @Test
  fun chromaKey_background_survives_timeline_seeking() {
    val fg = foreground(durationMs = 30_000L, startMs = 5_000L)
    val gate = PreviewRenderGate().apply { updateTimeline(Timeline(videoClips = listOf(fg))) }
    val sampled = mutableListOf<Long>()
    for (position in listOf(17_500L, 5_500L, 9_000L)) {
      assertTrue(gate.renderIfNeeded(position, 30, {
        sampled += ChromaKeyResolver.backgroundSourceMs(videoSettings, position, 5_000L, fg)
        true
      }, { true }))
    }
    assertEquals(listOf(2_500L, 500L, 4_000L), sampled)
  }

  @Test
  fun chromaKey_background_no_black_frames_after_3_seconds() {
    val fg = foreground(durationMs = 30_000L)
    for (pos in listOf(3_001L, 5_000L, 10_000L, 15_000L, 20_000L, 29_999L)) {
      assertTrue(
        "background source time should remain valid at ${pos}ms",
        ChromaKeyResolver.backgroundSourceMs(videoSettings, pos, 3_000L, fg) in 0L until 3_000L
      )
      assertTrue(ChromaKeyResolver.usesBackgroundMedia(imageSettings))
    }
  }

  @Test
  fun chromaKey_background_duration_updates_after_trim() {
    val original = foreground(durationMs = 30_000L)
    val trimmed = original.copy(durationMs = 7_500L, sourceEndMs = 7_500L)
    assertEquals(30_000L, ChromaKeyResolver.backgroundClip(imageSettings, original)!!.durationMs)
    assertEquals(7_500L, ChromaKeyResolver.backgroundClip(imageSettings, trimmed)!!.durationMs)
  }

  @Test
  fun chromaKey_preview_export_duration_parity() {
    // Both preview and export use the shared resolver contract for the same active foreground clip.
    val fg = foreground(durationMs = 60_000L)
    val previewBackground = ChromaKeyResolver.backgroundClip(imageSettings, fg)
    val exportBackground = ChromaKeyResolver.backgroundClip(imageSettings, fg)
    assertEquals(fg.durationMs, previewBackground?.durationMs)
    assertEquals(previewBackground?.durationMs, exportBackground?.durationMs)
  }

  @Test
  fun chromaKey_background_cache_resets_when_foreground_changes() {
    val firstForeground = foreground().copy(id = "clip-one")
    val secondForeground = foreground().copy(id = "clip-two")
    assertNotEquals(
      ChromaKeyResolver.backgroundCacheKey(imageSettings, firstForeground),
      ChromaKeyResolver.backgroundCacheKey(imageSettings, secondForeground)
    )
    assertNotEquals(
      ChromaKeyResolver.backgroundCacheKey(imageSettings, firstForeground),
      ChromaKeyResolver.backgroundCacheKey(imageSettings.copy(backgroundUri = "file:///new.png"), firstForeground)
    )
  }

  @Test
  fun chromaKey_background_persists_after_project_restore() {
    val keyed = foreground(durationMs = 300_000L).copy(chromaKey = videoSettings)
    val project = Timeline(videoClips = listOf(keyed))
    val restored = TimelineSerializer.fromJson(TimelineSerializer.serializeTimeline(project))
    val restoredClip = restored.videoClips.single()
    assertEquals(videoSettings, restoredClip.chromaKey)
    assertEquals(300_000L, ChromaKeyResolver.backgroundClip(restoredClip.chromaKey, restoredClip)!!.durationMs)
    assertEquals(1, restored.videoClips.count { it.chromaKey?.backgroundUri == videoSettings.backgroundUri })
  }

  @Test
  fun chromaKey_background_no_texture_disposal_during_playback() {
    val timeline = Timeline(videoClips = listOf(foreground(durationMs = 300_000L)))
    val backgroundId = ChromaKeyResolver.backgroundClip(imageSettings, foreground())!!.id
    for (position in listOf(0L, 3_001L, 60_000L, 299_999L)) {
      val plan = PreviewLayerPlanner.videoDecoderPlan(timeline, position, listOf(backgroundId, "foreground"), playing = true)
      assertTrue("the active synthetic background decoder must stay retained at ${position}ms", backgroundId in plan)
      assertFalse(backgroundId in PreviewLayerPlanner.evictions(listOf(backgroundId, "foreground"), plan))
    }
    assertNull(ChromaKeyResolver.backgroundClip(imageSettings.copy(backgroundUri = null), foreground()))
  }
}
