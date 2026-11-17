package com.example.engine.layers

import com.example.domain.model.AudioClip
import com.example.domain.model.StickerClip
import com.example.domain.model.TextClip
import com.example.domain.model.Timeline
import com.example.domain.model.TrackType
import com.example.domain.model.VideoClip
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Real row projection, legacy migration, names/state and existing timeline selection mappings.
 * Cross-type operations and history are covered by [LayerArrangementTest]. */
class LayerOrderingTest {

  private fun project(
    videos: List<VideoClip> = emptyList(),
    overlays: List<VideoClip> = emptyList(),
    texts: List<TextClip> = emptyList(),
    stickers: List<StickerClip> = emptyList(),
    audio: List<AudioClip> = emptyList(),
  ) = Timeline(
    videoClips = videos,
    overlayClips = overlays,
    textClips = texts,
    stickerClips = stickers,
    audioClips = audio,
  )

  // ---------------------------------------------------------------- empty project

  @Test
  fun `empty project has no layers and no fake rows`() {
    val layers = LayerOrdering.buildLayers(Timeline())
    assertTrue("panel must be empty for an empty project", layers.isEmpty())
    assertTrue(LayerOrdering.isEmpty(Timeline()))
  }

  // ---------------------------------------------------------------- render order

  @Test
  fun `panel order matches render order from viewer backwards`() {
    val layers = LayerOrdering.buildLayers(
      project(
        videos = listOf(VideoClip(id = "v1", uri = "m.mp4", name = "Main")),
        overlays = listOf(VideoClip(id = "o1", uri = "o.mp4", name = "Overlay", trackIndex = 1)),
        texts = listOf(TextClip(id = "t1", text = "Title")),
        stickers = listOf(StickerClip(id = "s1")),
        audio = listOf(AudioClip(id = "a1", uri = "/m/bg.mp3", title = "bg")),
      )
    )
    val ids = layers.map { it.id }
    assertEquals(listOf("t1", "s1", "o1", "v1", "a1"), ids)
    // Text is drawn last by the compositor, so it must be the top row; audio never draws.
    assertEquals(TrackType.TEXT, layers.first().trackType)
    assertEquals(TrackType.AUDIO, layers.last().trackType)
  }

  @Test
  fun `higher lane renders closer to the viewer`() {
    val layers = LayerOrdering.buildLayers(
      project(
        texts = listOf(
          TextClip(id = "low", text = "Low", trackIndex = 0),
          TextClip(id = "high", text = "High", trackIndex = 3),
        )
      )
    )
    val high = layers.indexOfFirst { it.id == "high" }
    val low = layers.indexOfFirst { it.id == "low" }
    assertTrue("higher lane must be higher in the list", high < low)
  }

  // ---------------------------------------------------------------- real names / state

  @Test
  fun `rows show real names not placeholders`() {
    val layers = LayerOrdering.buildLayers(
      project(
        overlays = listOf(VideoClip(id = "o1", uri = "o.mp4", name = "Product Shot", trackIndex = 1)),
        texts = listOf(TextClip(id = "t1", text = "Fresh & Organic Sattu")),
        audio = listOf(AudioClip(id = "a1", uri = "/music/track.mp3", title = "x")),
      )
    )
    assertEquals("Fresh & Organic Sattu", layers.first { it.id == "t1" }.name)
    assertEquals("Product Shot", layers.first { it.id == "o1" }.name)
    assertEquals("track.mp3", layers.first { it.id == "a1" }.name)
  }

  @Test
  fun `visibility and lock mirror the clip`() {
    val layers = LayerOrdering.buildLayers(
      project(
        texts = listOf(
          TextClip(id = "shown", text = "A", isHidden = false, isLocked = false),
          TextClip(id = "hidden", text = "B", isHidden = true, isLocked = true),
        )
      )
    )
    val shown = layers.first { it.id == "shown" }
    val hidden = layers.first { it.id == "hidden" }
    assertTrue(shown.visible)
    assertFalse(shown.locked)
    assertFalse("hidden clip must report visible=false", hidden.visible)
    assertTrue("locked clip must report locked=true", hidden.locked)
  }

  // ---------------------------------------------------------------- selection

  @Test
  fun `selecting a row maps to the same element the timeline selects`() {
    val timeline = project(
      videos = listOf(VideoClip(id = "v1", uri = "m.mp4", name = "Main")),
      overlays = listOf(VideoClip(id = "o1", uri = "o.mp4", name = "Overlay", trackIndex = 1)),
      texts = listOf(TextClip(id = "t1", text = "Title")),
      stickers = listOf(StickerClip(id = "s1")),
      audio = listOf(AudioClip(id = "a1", uri = "/m/bg.mp3", title = "bg")),
    )
    assertEquals(
      com.example.engine.SelectedTrackElement.Video("v1"),
      LayerSelection.elementFor(timeline, "v1")
    )
    assertEquals(
      com.example.engine.SelectedTrackElement.Overlay("o1"),
      LayerSelection.elementFor(timeline, "o1")
    )
    assertEquals(
      com.example.engine.SelectedTrackElement.Text("t1"),
      LayerSelection.elementFor(timeline, "t1")
    )
    assertEquals(
      com.example.engine.SelectedTrackElement.Sticker("s1"),
      LayerSelection.elementFor(timeline, "s1")
    )
    assertEquals(
      com.example.engine.SelectedTrackElement.Audio("a1"),
      LayerSelection.elementFor(timeline, "a1")
    )
    // An id that is not in the project must not invent a selection.
    assertEquals(null, LayerSelection.elementFor(timeline, "does-not-exist"))
  }

  // ---------------------------------------------------------------- band helpers

  @Test
  fun `lanesInBand only returns rows of that band`() {
    val layers = LayerOrdering.buildLayers(
      project(
        overlays = listOf(
          VideoClip(id = "o1", uri = "a.mp4", name = "A", trackIndex = 1),
          VideoClip(id = "o2", uri = "b.mp4", name = "B", trackIndex = 2),
        ),
        texts = listOf(TextClip(id = "t1", text = "T")),
      )
    )
    val overlays = LayerOrdering.lanesInBand(layers, TrackType.OVERLAY)
    assertEquals(2, overlays.size)
    assertTrue(overlays.all { it.trackType == TrackType.OVERLAY })
  }
}
