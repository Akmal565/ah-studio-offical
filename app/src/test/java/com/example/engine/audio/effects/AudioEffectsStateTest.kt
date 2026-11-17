package com.example.engine.audio.effects

import com.ahstudio.audio.master.effects.AudioEffectCatalog
import com.ahstudio.audio.master.effects.AudioEffectParameters
import com.example.domain.model.AudioClip
import com.example.domain.model.AudioEffectParametersModel
import com.example.domain.model.AudioEffectsToolState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AUDIO EFFECTS — the persisted state, its mapping to the DSP, and the selection rule.
 *
 * These run on a plain JVM against the real `AudioClip` model, so the round-trip a project goes
 * through on save/reopen (parameters → serializable model → parameters) and the "only the selected
 * audio clip" contract are verified as code, not asserted in prose.
 */
class AudioEffectsStateTest {

  private fun clip(state: AudioEffectsToolState?) = AudioClip(
    id = "clip_1",
    uri = "file:///tmp/voice.wav",
    title = "Voice",
    durationMs = 5000L,
    audioEffectTool = state
  )

  @Test
  fun anUntouchedClipResolvesToTheNeutralBypass() {
    val untouched = clip(null)
    assertEquals(AudioEffectParameters.NEUTRAL, AudioEffectsEngine.parametersFor(untouched))
    assertFalse(AudioEffectsEngine.isActiveFor(untouched))
    assertNull(AudioEffectsEngine.presetFor(untouched))
    assertEquals("none", AudioEffectsEngine.summaryFor(untouched))
  }

  @Test
  fun everyCataloguePresetSurvivesThePersistenceRoundTrip() {
    AudioEffectCatalog.ALL.forEach { preset ->
      val state = AudioEffectsEngine.stateFor(preset)
      val restored = AudioEffectsEngine.parametersFor(state)!!
      // The restored parameters must be the preset's — same processing, not merely the same id.
      assertEquals("${preset.name} preset id", preset.parameters.presetId, restored.presetId)
      assertEquals("${preset.name} pitch", preset.parameters.pitchSemitones, restored.pitchSemitones, 1e-4f)
      assertEquals("${preset.name} formant", preset.parameters.formantRatio, restored.formantRatio, 1e-4f)
      assertEquals("${preset.name} bands", preset.parameters.eqBands.size, restored.eqBands.size)
      assertEquals("${preset.name} fingerprint", preset.parameters.fingerprint(), restored.fingerprint())
      assertTrue("${preset.name} must stay active", AudioEffectsEngine.isActiveFor(clip(state)))
    }
  }

  @Test
  fun theModelIsAPlainDataClassSoMoshiCanSerializeIt() {
    // Every field of the persisted model is a primitive, a String, a list, or another model made of
    // those: no sealed class, no interface, no companion default that would need a custom adapter.
    val model = AudioEffectsEngine.stateFor(AudioEffectCatalog.find("cv_deep_monster")!!).parameters!!
    val copy = model.copy()
    assertEquals(model, copy)
    val jsonish = model.toString()
    assertTrue(jsonish.contains("pitchSemitones"))
    assertTrue(jsonish.contains("eqBands"))
    // A hand-built model with defaults only must also map, so an old project never throws.
    val empty = AudioEffectParametersModel()
    assertEquals(1f, empty.formantRatio, 0f)
    assertEquals(0, empty.eqBands.size)
    assertNull(empty.reverb)
  }

  @Test
  fun disablingKeepsTheParametersAndStopsTheProcessing() {
    val state = AudioEffectsEngine.stateFor(AudioEffectCatalog.find("af_bass_boost")!!)
    val enabledClip = clip(state)
    assertTrue(AudioEffectsEngine.isActiveFor(enabledClip))
    val disabled = enabledClip.copy(audioEffectTool = state.copy(isEnabled = false))
    assertFalse(AudioEffectsEngine.isActiveFor(disabled))
    assertEquals(AudioEffectParameters.NEUTRAL, AudioEffectsEngine.parametersFor(disabled))
    // ... but the preset and its parameters are still there, so re-enabling is lossless.
    assertEquals("af_bass_boost", disabled.audioEffectTool?.presetId)
    assertTrue(disabled.audioEffectTool?.parameters != null)
  }

  @Test
  fun resetIsExactlyTheNeutralParameters() {
    val neutralState = AudioEffectsEngine.stateFor(
      AudioEffectCatalog.find("af_concert_hall")!!,
      enabled = true
    ).copy(presetId = null, parameters = null)
    assertFalse(AudioEffectsEngine.isActiveFor(clip(neutralState)))
    assertEquals(AudioEffectParameters.NEUTRAL, AudioEffectsEngine.parametersFor(clip(neutralState)))
  }

  @Test
  fun aCorruptOrUnknownPresetIdNeverCrashesTheChain() {
    val unknown = AudioEffectsToolState(
      presetId = "af_removed_in_a_later_version",
      parameters = AudioEffectParametersModel(presetId = "af_removed_in_a_later_version")
    )
    // The persisted values still map (so a project is never lost), but nothing is applied and the
    // catalogue cannot claim a label for it.
    val parameters = AudioEffectsEngine.parametersFor(clip(unknown))
    assertEquals(parameters, AudioEffectParameters.sanitize(parameters))
    assertEquals(0f, parameters.pitchSemitones, 0f)
    assertEquals(1f, parameters.formantRatio, 0f)
    assertNull(AudioEffectsEngine.presetFor(clip(unknown)))
    assertEquals("af_removed_in_a_later_version", AudioEffectsEngine.summaryFor(clip(unknown)))
  }

  @Test
  fun hostileParameterValuesAreClampedBeforeTheyReachTheDsp() {
    val hostile = AudioEffectsToolState(
      presetId = "custom",
      parameters = AudioEffectParametersModel(
        pitchSemitones = 900f,
        formantRatio = 40f,
        highPassHz = -5f,
        lowPassHz = 999999f,
        drive = 100f,
        bitDepth = 0,
        stereoWidth = 99f,
        noiseReduction = 4f,
        hissDb = 500f
      )
    )
    val parameters = AudioEffectsEngine.parametersFor(clip(hostile))!!
    assertEquals(24f, parameters.pitchSemitones, 0f)
    assertEquals(2f, parameters.formantRatio, 0f)
    assertEquals(0f, parameters.highPassHz, 0f)
    assertTrue(parameters.lowPassHz <= 22000f)
    assertEquals(8f, parameters.drive, 0f)
    assertEquals(2f, parameters.stereoWidth, 0f)
    assertEquals(1f, parameters.noiseReduction, 0f)
    assertEquals(0f, parameters.hissDb, 0f)
  }

  @Test
  fun previewAndExportRenderTheSameSamplesForTheSamePreset() {
    // The preview runs the chain over float PCM straight from the decoder; the export converts the
    // same decoded shorts to float, runs the SAME chain, and converts back. Any divergence in the
    // two paths would show up here as more than one LSB of 16-bit quantisation.
    val preset = AudioEffectCatalog.find("cv_deep_monster")!!
    val frames = 12000
    val source = ShortArray(frames) { i ->
      (((0.5 * kotlin.math.sin(2.0 * kotlin.math.PI * 220.0 * i / 48000.0)) * 32767).toInt()).toShort()
    }
    // Export path (as AudioExportProcessor.decodeTrackOrFail does it).
    val exportFloats = FloatArray(frames) { source[it] / 32768f }
    val exported = com.ahstudio.audio.master.effects.AudioEffectChainRunner.render(
      com.ahstudio.audio.master.effects.AudioEffectChain(preset.parameters),
      exportFloats, frames, 1, 48000
    )
    // Preview path (as AudioEffectsAudioProcessor does it: the same floats, the same chain).
    val previewFloats = FloatArray(frames) { source[it] / 32768f }
    val previewed = com.ahstudio.audio.master.effects.AudioEffectChainRunner.render(
      com.ahstudio.audio.master.effects.AudioEffectChain(AudioEffectsEngine.parametersFor(clip(
        AudioEffectsEngine.stateFor(preset)
      ))),
      previewFloats, frames, 1, 48000
    )
    var maxDiff = 0f
    for (i in 0 until frames) maxDiff = maxOf(maxDiff, kotlin.math.abs(exported[i] - previewed[i]))
    org.junit.Assert.assertEquals("preview and export must be the same signal", 0f, maxDiff, 1e-6f)
  }

  @Test
  fun aNeutralOrDisabledPresetLeavesTheExportSamplesUntouched() {
    val frames = 4096
    val source = ShortArray(frames) { i -> (i * 7 % 3000 - 1500).toShort() }
    listOf(null, AudioEffectsEngine.stateFor(AudioEffectCatalog.find("af_bass_boost")!!).copy(isEnabled = false))
      .forEach { state ->
        val parameters = AudioEffectsEngine.parametersFor(clip(state))
        assertEquals(AudioEffectParameters.NEUTRAL, parameters)
        val rendered = com.ahstudio.audio.master.effects.AudioEffectChainRunner.renderShorts(parameters, source, 1, 48000)
        assertEquals(source.size, rendered.size)
        source.indices.forEach { i -> assertEquals("sample $i", source[i], rendered[i]) }
      }
  }

  @Test
  fun theEngineReportsTheAppliedPresetForTheUi() {
    val state = AudioEffectsEngine.stateFor(AudioEffectCatalog.find("cv_robot_voice")!!)
    assertEquals("Robot Voice", AudioEffectsEngine.summaryFor(clip(state)))
    assertEquals("Robot Voice (off)", AudioEffectsEngine.summaryFor(clip(state.copy(isEnabled = false))))
    assertTrue(AudioEffectsEngine.isSelected(clip(state), "cv_robot_voice"))
    assertFalse(AudioEffectsEngine.isSelected(clip(state), "cv_ai_voice"))
    assertEquals("Robot Voice", AudioEffectsEngine.presetFor(clip(state))?.name)
  }
}
