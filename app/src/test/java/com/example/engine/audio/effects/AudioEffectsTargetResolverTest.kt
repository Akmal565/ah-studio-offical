package com.example.engine.audio.effects

import com.example.domain.model.AudioClip
import com.example.domain.model.VideoClip
import com.example.engine.SelectedTrackElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** AUDIO EFFECTS — which clip the tool may process (pure, no Android needed). */
class AudioEffectsTargetResolverTest {

  private fun audioClips() = listOf(
    AudioClip(id = "a1", uri = "file:///a1.wav", title = "One"),
    AudioClip(id = "a2", uri = "file:///a2.wav", title = "Two")
  )

  private fun videoClips() = listOf(
    VideoClip(id = "v1", uri = "file:///v1.mp4", name = "Main video"),
    // A still image (isVideo = false) and a clip recorded without audio carry NO audio to edit.
    VideoClip(id = "v2", uri = "file:///v2.jpg", name = "Photo", isVideo = false),
    VideoClip(id = "v3", uri = "file:///v3.mp4", name = "Muted source", hasAudio = false)
  )

  private fun overlayClips() = listOf(
    VideoClip(id = "o1", uri = "file:///o1.mp4", name = "Overlay", isVideo = true)
  )

  @Test
  fun selectingAnAudioClipTargetsExactlyThatClip() {
    val target = AudioEffectsTargetResolver.resolve(
      SelectedTrackElement.Audio("a2"), audioClips(), videoClips(), overlayClips()
    )
    assertEquals("a2", target?.id)
    assertEquals(true, target?.isAudioTrackClip)
    assertEquals(AudioEffectsTargetKind.AUDIO_TRACK, target?.kind)
  }

  @Test
  fun selectingAVideoClipTargetsItsAudio() {
    val target = AudioEffectsTargetResolver.resolve(
      SelectedTrackElement.Video("v1"), audioClips(), videoClips(), overlayClips()
    )
    assertEquals("v1", target?.id)
    assertEquals("Main video", target?.name)
    assertEquals(false, target?.isAudioTrackClip)
    assertEquals(AudioEffectsTargetKind.VIDEO, target?.kind)
  }

  @Test
  fun selectingAnOverlayClipTargetsItsAudio() {
    val target = AudioEffectsTargetResolver.resolve(
      SelectedTrackElement.Overlay("o1"), audioClips(), videoClips(), overlayClips()
    )
    assertEquals("o1", target?.id)
    assertEquals(false, target?.isAudioTrackClip)
    assertEquals(AudioEffectsTargetKind.OVERLAY, target?.kind)
  }

  @Test
  fun clipsWithoutAudioTargetNothing() {
    // A photo (isVideo = false) and a video with hasAudio = false have no audio to process.
    assertNull(
      AudioEffectsTargetResolver.resolve(
        SelectedTrackElement.Video("v2"), audioClips(), videoClips(), overlayClips()
      )
    )
    assertNull(
      AudioEffectsTargetResolver.resolve(
        SelectedTrackElement.Video("v3"), audioClips(), videoClips(), overlayClips()
      )
    )
  }

  @Test
  fun aStaleSelectionTargetsNothing() {
    assertNull(
      AudioEffectsTargetResolver.resolve(
        SelectedTrackElement.Audio("deleted"), audioClips(), videoClips(), overlayClips()
      )
    )
  }

  @Test
  fun nonAudioSelectionsNeverTargetAnything() {
    assertNull(
      AudioEffectsTargetResolver.resolve(
        SelectedTrackElement.Text("v1"), audioClips(), videoClips(), overlayClips()
      )
    )
    assertNull(
      AudioEffectsTargetResolver.resolve(
        SelectedTrackElement.Sticker("v1"), audioClips(), videoClips(), overlayClips()
      )
    )
    assertNull(
      AudioEffectsTargetResolver.resolve(
        SelectedTrackElement.Effect("v1"), audioClips(), videoClips(), overlayClips()
      )
    )
    assertNull(
      AudioEffectsTargetResolver.resolve(
        SelectedTrackElement.Shape("v1"), audioClips(), videoClips(), overlayClips()
      )
    )
  }

  @Test
  fun noSelectionNeverFallsBackToTheFirstClip() {
    assertNull(AudioEffectsTargetResolver.resolve(null, audioClips(), videoClips(), overlayClips()))
    assertNull(
      AudioEffectsTargetResolver.resolve(
        SelectedTrackElement.None, audioClips(), videoClips(), overlayClips()
      )
    )
    assertNull(
      AudioEffectsTargetResolver.resolve(
        SelectedTrackElement.None, emptyList(), emptyList(), emptyList()
      )
    )
  }

  @Test
  fun engineMapsVideoClipStateExactlyLikeAudioClipState() {
    val preset = com.ahstudio.audio.master.effects.AudioEffectCatalog.find("cv_robot_voice")!!
    val state = AudioEffectsEngine.stateFor(preset)
    val video = VideoClip(id = "v1", uri = "file:///v1.mp4", name = "Main", audioEffectTool = state)
    val audio = AudioClip(id = "a1", uri = "file:///a1.wav", title = "Clip", audioEffectTool = state)
    assertEquals(AudioEffectsEngine.parametersFor(audio), AudioEffectsEngine.parametersForVideoClip(video))
    assertTrue(AudioEffectsEngine.isActiveForVideoClip(video))
    // A disabled or untouched video clip is a true bypass.
    assertFalse(AudioEffectsEngine.isActiveForVideoClip(video.copy(audioEffectTool = state.copy(isEnabled = false))))
    assertFalse(AudioEffectsEngine.isActiveForVideoClip(video.copy(audioEffectTool = null)))
  }
}
