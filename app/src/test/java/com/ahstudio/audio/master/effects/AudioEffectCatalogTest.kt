package com.ahstudio.audio.master.effects

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AUDIO EFFECTS — catalogue contract.
 *
 * These are the structural guarantees the tool's UI depends on: exactly 20 presets per category with
 * the required names and order, no duplicate ids, every preset carrying real parameters, and no two
 * presets sharing a parameter fingerprint (a "dummy" preset that duplicates another would show up
 * here long before it reached the panel).
 */
class AudioEffectCatalogTest {

  private val requiredFilters = listOf(
    "Studio Clean", "Vocal Clarity", "Podcast Pro", "Bass Boost", "Deep Bass",
    "Treble Boost", "Warm Tone", "Bright Voice", "Soft Voice", "Radio Voice",
    "Telephone", "Vintage Radio", "Cinematic Audio", "Concert Hall", "Small Room",
    "Large Hall", "Echo Space", "Reverb Studio", "Noise Reduction", "Voice Enhance"
  )

  private val requiredCharacters = listOf(
    "Male Voice", "Female Voice", "Deep Male", "Deep Monster", "Baby Voice",
    "Child Voice", "Teen Voice", "Elder Voice", "Robot Voice", "AI Voice",
    "Alien Voice", "Cartoon Voice", "Chipmunk Voice", "Giant Voice", "Demon Voice",
    "Ghost Voice", "Radio Announcer", "Narrator Voice", "Helium Voice", "Anime Voice"
  )

  @Test
  fun exactlyTwentyFiltersInTheRequiredOrder() {
    assertEquals(requiredFilters, AudioEffectCatalog.FILTERS.map { it.name })
  }

  @Test
  fun exactlyTwentyCharacterVoicesInTheRequiredOrder() {
    assertEquals(requiredCharacters, AudioEffectCatalog.CHARACTERS.map { it.name })
  }

  @Test
  fun categoriesPartitionTheCatalogue() {
    assertEquals(40, AudioEffectCatalog.ALL.size)
    assertTrue(AudioEffectCatalog.FILTERS.all { it.category == AudioEffectCategory.FILTERS })
    assertTrue(AudioEffectCatalog.CHARACTERS.all { it.category == AudioEffectCategory.CHARACTER })
    assertEquals(20, AudioEffectCatalog.forCategory(AudioEffectCategory.FILTERS).size)
    assertEquals(20, AudioEffectCatalog.forCategory(AudioEffectCategory.CHARACTER).size)
  }

  @Test
  fun idsAreUniqueAndResolvable() {
    assertEquals(40, AudioEffectCatalog.ALL.map { it.id }.toSet().size)
    AudioEffectCatalog.ALL.forEach { preset ->
      assertEquals(preset, AudioEffectCatalog.find(preset.id))
    }
    assertEquals(null, AudioEffectCatalog.find("does_not_exist"))
  }

  @Test
  fun everyPresetHasRealNonNeutralParameters() {
    AudioEffectCatalog.ALL.forEach { preset ->
      val p = AudioEffectParameters.sanitize(preset.parameters)
      assertNotEquals("${preset.name} must not be neutral", AudioEffectParameters.NEUTRAL, p)
      assertTrue("${preset.name} must carry its own id", p.presetId.isNotEmpty())
      assertEquals("${preset.name} category", preset.category, p.category)
    }
  }

  @Test
  fun noTwoPresetsShareAParameterFingerprint() {
    val fingerprints = AudioEffectCatalog.ALL.map { it.parameters.fingerprint() }
    assertEquals(40, fingerprints.toSet().size)
  }

  @Test
  fun filterPresetsDoNotChangePitchOrFormants() {
    AudioEffectCatalog.FILTERS.forEach { preset ->
      assertEquals("${preset.name} pitch", 0f, preset.parameters.pitchSemitones, 0.001f)
      assertEquals("${preset.name} formant", 1f, preset.parameters.formantRatio, 0.001f)
      assertEquals("${preset.name} must not be a voice transform", false, preset.isVoiceTransform)
    }
  }

  @Test
  fun characterPresetsActuallyTransformTheVoice() {
    AudioEffectCatalog.CHARACTERS.forEach { preset ->
      // A character voice must be a REAL transformation: pitch, formant, or deliberate modulation.
      assertTrue("${preset.name} must be a voice transform", preset.isVoiceTransform)
    }
    // The extreme ones must really move pitch AND formants, not just replay faster.
    listOf("Deep Monster", "Baby Voice", "Chipmunk Voice", "Giant Voice").forEach { name ->
      val p = AudioEffectCatalog.CHARACTERS.first { it.name == name }.parameters
      assertTrue("$name pitch", kotlin.math.abs(p.pitchSemitones) >= 5f)
      assertTrue("$name formant", kotlin.math.abs(p.formantRatio - 1f) >= 0.2f)
    }
  }

  @Test
  fun everyPresetStaysInsideTheSanitizedDomain() {
    AudioEffectCatalog.ALL.forEach { preset ->
      val raw = preset.parameters
      val clean = AudioEffectParameters.sanitize(raw)
      assertEquals("${preset.name} pitch clamp", raw.pitchSemitones, clean.pitchSemitones, 0.0001f)
      assertEquals("${preset.name} formant clamp", raw.formantRatio, clean.formantRatio, 0.0001f)
      assertTrue("${preset.name} limiter ceiling", clean.limiterCeilingDb <= 0f)
      assertTrue("${preset.name} output gain", kotlin.math.abs(clean.outputGainDb) <= 24f)
      clean.eqBands.forEach { band ->
        assertTrue("${preset.name} band frequency", band.frequencyHz in 20f..20000f)
        assertTrue("${preset.name} band q", band.q in 0.1f..10f)
      }
    }
  }

  @Test
  fun neutralIsATrueBypassAndResetTarget() {
    val neutral = AudioEffectParameters.NEUTRAL
    assertEquals("", neutral.presetId)
    assertTrue(neutral.eqBands.isEmpty())
    assertEquals(null, neutral.compressor)
    assertEquals(null, neutral.reverb)
    assertEquals(null, neutral.echo)
    assertEquals(null, neutral.chorus)
    assertEquals(0f, neutral.noiseReduction, 0f)
    assertEquals(1f, neutral.formantRatio, 0f)
    assertEquals(0f, neutral.pitchSemitones, 0f)
    assertEquals(0f, neutral.whisperAmount, 0f)
    assertEquals(1f, neutral.drive, 0f)
    assertEquals(0, neutral.bitDepth)
    assertEquals(false, neutral.isActive)
    assertEquals(neutral.fingerprint(), AudioEffectParameters.sanitize(neutral).fingerprint())
  }

  @Test
  fun theTwelveRequiredCategoriesOfProcessingAreAllPresentInTheCatalogue() {
    val all = AudioEffectCatalog.ALL.map { it.parameters }
    assertTrue("equalization", all.count { it.eqBands.isNotEmpty() } >= 15)
    assertTrue("high/low pass", all.count { it.highPassHz > 0f || it.lowPassHz > 0f } >= 10)
    assertTrue("compression", all.count { it.compressor != null } >= 15)
    assertTrue("gating", all.count { it.gate != null } >= 1)
    assertTrue("reverb", all.count { it.reverb != null } >= 6)
    assertTrue("echo", all.count { it.echo != null } >= 1)
    assertTrue("noise reduction", all.count { it.noiseReduction > 0f } >= 1)
    assertTrue("vocal enhance", all.count { it.eqBands.any { band -> band.gainDb >= 3f } } >= 3)
    assertTrue("pitch shift", all.count { kotlin.math.abs(it.pitchSemitones) > 0.5f } >= 15)
    assertTrue("formant shift", all.count { kotlin.math.abs(it.formantRatio - 1f) > 0.02f } >= 15)
    assertTrue("modulation", all.count { it.tremoloDepth > 0f || it.ringModDepth > 0f || it.vibratoDepthCents > 0f } >= 4)
    assertTrue("distortion / saturation", all.count { it.drive > 1.05f || it.bitDepth > 0 } >= 3)
  }
}
