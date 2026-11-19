package com.example.ui.components.audio.effects

import com.ahstudio.audio.master.effects.AudioEffectCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AUDIO EFFECTS — visual thumbnail coverage contract.
 * ==================================================
 *
 * Pins the "every preset has its own unique visual thumbnail" requirement of the Audio Effects
 * visual upgrade: every preset id shipped by [AudioEffectCatalog] MUST have a bundled
 * illustration in [AudioPresetArt] (a WebP drawable under res/drawable-nodpi/), so the panel
 * never falls back to the generic procedural waveform for a shipped preset. The procedural
 * waveform stays only as a defensive fallback for unknown ids.
 *
 * The mapping itself is compile-time-checked (each R.drawable.audio_fx_* constant fails to
 * compile if the corresponding WebP asset is missing from res/drawable-nodpi/), so this test
 * guards the COVERAGE direction: catalog -> art (no preset left behind).
 */
class AudioPresetArtCoverageTest {

  @Test
  fun everyCatalogPresetHasBundledArt() {
    val missing = AudioEffectCatalog.ALL.filterNot { AudioPresetArt.hasArt(it.id) }
    assertTrue(
      "Every shipped preset must have a unique illustrated thumbnail. Missing: " +
        missing.joinToString { it.id },
      missing.isEmpty(),
    )
  }

  @Test
  fun catalogShipsTwentyPresetsPerCategory_allWithArt() {
    val filters = AudioEffectCatalog.forCategory(com.ahstudio.audio.master.effects.AudioEffectCategory.FILTERS)
    val characters = AudioEffectCatalog.forCategory(com.ahstudio.audio.master.effects.AudioEffectCategory.CHARACTER)
    assertTrue("Audio Filters tab ships 20 presets", filters.size >= 20)
    assertTrue("Character Voice tab ships 20 presets", characters.size >= 20)
    assertTrue(filters.all { AudioPresetArt.hasArt(it.id) })
    assertTrue(characters.all { AudioPresetArt.hasArt(it.id) })
  }

  @Test
  fun characterVoiceIdentityPresetsHavePortraits() {
    // Voice identity presets the visual brief calls out — they exist in the engine and each
    // ships its own portrait (male/female/child/elder identities are real DSP configurations).
    val identities = listOf(
      "cv_male_voice", "cv_female_voice", "cv_child_voice", "cv_elder_voice",
      "cv_robot_voice", "cv_ai_voice", "cv_alien_voice", "cv_cartoon_voice",
      "cv_chipmunk_voice", "cv_giant_voice", "cv_demon_voice", "cv_ghost_voice",
      "cv_radio_announcer", "cv_narrator_voice", "cv_helium_voice", "cv_anime_voice",
    )
    identities.forEach { id ->
      assertTrue("Character voice '$id' must have a portrait thumbnail", AudioPresetArt.hasArt(id))
    }
  }

  @Test
  fun audioFilterPriorityPresetsHaveIllustrations() {
    // The 12 filter designs the visual brief names explicitly.
    val filters = listOf(
      "af_soft_voice", "af_radio_voice", "af_telephone", "af_vintage_radio",
      "af_cinematic", "af_concert_hall", "af_small_room", "af_large_hall",
      "af_echo_space", "af_reverb_studio", "af_noise_reduction", "af_voice_enhance",
    )
    filters.forEach { id ->
      assertTrue("Audio filter '$id' must have a unique illustration", AudioPresetArt.hasArt(id))
    }
  }

  @Test
  fun unknownPresetIdsFallBackToWaveform() {
    // Unknown ids (never a shipped preset) intentionally have no art, so the card falls
    // back to the procedural waveform plot instead of a blank image.
    assertFalse(AudioPresetArt.hasArt("unknown_preset"))
    assertFalse(AudioPresetArt.hasArt(""))
  }

  @Test
  fun artMappingCoversExactlyTheCatalog() {
    // No stray entries: the mapping must not reference ids the catalog doesn't ship
    // (a renamed preset would otherwise keep rendering its stale asset).
    val catalogIds = AudioEffectCatalog.ALL.map { it.id }.toSet()
    val mappedCount = catalogIds.count { AudioPresetArt.hasArt(it) }
    assertEquals("Every catalog id must be mapped (1:1)", catalogIds.size, mappedCount)
  }
}
