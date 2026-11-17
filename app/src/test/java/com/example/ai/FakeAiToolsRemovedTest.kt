package com.example.ai

import com.example.ui.components.audio.TTSVoicesCatalog
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FakeAiToolsRemovedTest {

  @Test
  fun ttsCatalogDoesNotAdvertiseFakeNeuralVoices() {
    val ids = TTSVoicesCatalog.VOICES.map { it.id }
    assertTrue(ids.isNotEmpty())
    assertFalse(ids.any { it.startsWith("ai_") })
    TTSVoicesCatalog.VOICES.forEach { voice ->
      val haystack = (voice.id + " " + voice.name + " " + voice.subtitle).lowercase()
      assertFalse("TTS voice must not claim a neural/Gemini engine: $haystack", haystack.contains("gemini"))
      assertFalse("TTS voice must not claim a neural engine: $haystack", haystack.contains("neural"))
    }
  }

  @Test
  fun aiToolsServiceDoesNotExposeMockHighlightOrAutoEditApis() {
    val names = AIToolsService::class.members.map { it.name }.toSet()
    assertFalse(names.contains("autoEditMontage"))
    assertFalse(names.contains("analyzeHighlights"))
    assertFalse(names.contains("removeBackground"))
    assertFalse(names.contains("generateAlphaMask"))
    assertFalse(names.contains("highlightDetection"))
    assertTrue(names.contains("generateAutoCaptions"))
    assertTrue(names.contains("translateCaptions"))
    assertTrue(names.contains("synthesizeSpeech"))
    assertTrue(names.contains("reduceAudioNoise"))
  }

  @Test
  fun fakeSoundFxSynthCatalogStaysRemoved() {
    // The 60-clip synthesized SFX catalog (sine-wave files sold as "Mighty Lion
    // Safari Roar" etc.) was removed. If SoundFxCatalog, its clip model, the
    // SOUND_FX panel enum or the AudioEngine synth reappear, this guard fails.
    val audioEngineMembers = com.example.engine.audio.AudioEngine::class.members.map { it.name }.toSet()
    assertFalse(audioEngineMembers.contains("getOrCreateSoundWavFile"))
    assertFalse(audioEngineMembers.contains("playPreviewSfx"))
    fun classExists(name: String): Boolean = try {
      Class.forName(name); true
    } catch (_: ClassNotFoundException) { false }
    assertFalse("SoundFxCatalog must stay removed", classExists("com.example.ui.components.audio.SoundFxCatalog"))
    assertFalse("SoundFxClip model must stay removed", classExists("com.example.ui.components.audio.SoundFxClip"))
    val audioSubPanel = com.example.ui.components.audio.AudioSubPanel.entries.map { it.name }
    assertFalse("SOUND_FX panel enum must stay removed", audioSubPanel.contains("SOUND_FX"))
  }

  @Test
  fun builtInTemplatesShipNoFakeSoundtracks() {
    com.example.data.presets.TemplatesCatalog.templates.forEach { template ->
      val timeline = template.createDefaultTimeline()
      assertFalse(
        "Built-in template '${template.title}' must not ship a fabricated soundtrack (blank-uri audio clip)",
        timeline.audioClips.any { it.uri.isBlank() }
      )
    }
  }

  @Test
  fun userSettingsHaveNoFakeSignedOutIdentity() {
    val defaults = com.example.domain.UserSettings()
    assertFalse("Signed-out users must not be shown a fabricated email", defaults.userEmail.isNotBlank())
    assertFalse("Signed-out users must not be shown a fabricated name", defaults.userName.isNotBlank())
  }

  @Test
  fun engineHasNoFakeReliabilityHealthReport() {
    val found = try {
      Class.forName("com.example.engine.reliability.EngineReliabilityManager")
      true
    } catch (_: ClassNotFoundException) {
      false
    }
    assertFalse("EngineReliabilityManager (hardcoded 10/10 fake health report) must stay removed", found)
  }

  @Test
  fun settingsManagerHasNoFakeProSubscriptionOrCacheApi() {
    val names = com.example.domain.StudioPreferencesManager::class.members.map { it.name }.toSet()
    assertFalse("toggleProSubscription (no billing backend) must stay removed", names.contains("toggleProSubscription"))
    assertFalse("clearAppCache (hardcoded 48.5 MB return) must stay removed", names.contains("clearAppCache"))
  }
}
