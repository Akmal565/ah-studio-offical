package com.example.engine.audio.effects

import com.ahstudio.audio.master.effects.AudioEffectCatalog
import com.example.domain.model.AudioClip
import com.example.domain.model.Timeline
import com.example.domain.model.timelineToSourceMs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioEffectsWorkflowLogicTest {
  private val audio = AudioClip(id = "audio", uri = "file:///audio.wav", title = "Audio", timelineStartMs = 5000,
    durationMs = 6000, sourceStartMs = 12000, sourceEndMs = 21000, speed = 1.5f)

  @Test fun auditionUsesThePlayheadTrimAndSpeedWithoutCrossingTheClipEnd() {
    assertEquals(AudioEffectAuditionWindow(7000, 15000, 18000, 1.5f), window(7000))
    assertEquals(AudioEffectAuditionWindow(10500, 20250, 21000, 1.5f), window(10500))
    assertEquals(AudioEffectAuditionWindow(5000, 12000, 15000, 1.5f), window(2000))
    assertNull(AudioEffectAuditionWindow.at(7000, audio.timelineStartMs, audio.durationMs) { 123L })
  }

  @Test fun effectEditAndUndoAreNotASeekButStructuralChangesAre() {
    val initial = Timeline(audioClips = listOf(audio))
    val edited = initial.copy(audioClips = listOf(audio.copy(audioEffectTool = AudioEffectsEngine.stateFor(AudioEffectCatalog.ALL.first()))))
    assertTrue(AudioEffectsEngine.isEffectOnlyEdit(initial, edited))
    assertTrue(AudioEffectsEngine.isEffectOnlyEdit(edited, initial))
    assertTrue(!AudioEffectsEngine.isEffectOnlyEdit(initial, initial))
    assertTrue(!AudioEffectsEngine.isEffectOnlyEdit(edited, initial.copy(audioClips = listOf(audio.copy(durationMs = 2000L)))))
  }

  private fun window(position: Long) = AudioEffectAuditionWindow.at(position, audio.timelineStartMs, audio.durationMs) {
    audio.timelineToSourceMs(it)
  }
}
