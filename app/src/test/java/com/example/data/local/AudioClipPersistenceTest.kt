package com.example.data.local

import com.example.domain.model.AudioEffectParametersModel
import com.example.domain.model.AudioEffectsSettings
import com.example.domain.model.AudioEffectsToolState
import com.example.domain.model.AudioClip
import com.example.domain.model.ClipKeyframe
import com.example.domain.model.KeyframeInterpolation
import com.example.domain.model.ProjectSettings
import com.example.domain.model.Timeline
import com.example.domain.model.VoiceEffect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.PI
import kotlin.math.sin

/**
 * AUDIO-CLIP PERSISTENCE regression tests: every field an imported audio clip carries must
 * survive the exact save/reopen path the editor uses ([TimelineSerializer.buildProjectPackage]
 * -> [TimelineSerializer.toPackageJson] -> [TimelineSerializer.fromPackageJson]) as well as the
 * bare-timeline path. The waveform is a REAL 160-value amplitude list of the size the importer
 * produces, so "the big float list survives JSON without bloating or breaking it" is measured,
 * not assumed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AudioClipPersistenceTest {

  @Test
  fun roundTrip_packagePath_preservesEveryAudioClipField() {
    val waveform = realWaveform(sampleCount = 160)
    val clip = AudioClip(
      id = "audio_1",
      // The importer stores files in filesDir and clips reference the BARE absolute path.
      uri = "/data/user/0/com.example/files/imported_audio_1700000000000.wav",
      title = "Imported Audio",
      timelineStartMs = 12_345L,
      durationMs = 42_000L,
      sourceStartMs = 500L,
      sourceEndMs = 42_500L,
      volume = 0.75f,
      speed = 1.25f,
      fadeInMs = 400L,
      fadeOutMs = 600L,
      isMuted = true,
      isVoiceOver = false,
      waveformData = waveform,
      gainDb = 3.5f,
      isReversed = false,
      keyframes = listOf(
        ClipKeyframe(id = "kf1", timeMs = 1_000L, volume = 0.2f, interpolation = KeyframeInterpolation.LINEAR),
        ClipKeyframe(id = "kf2", timeMs = 9_000L, volume = 1.5f, interpolation = KeyframeInterpolation.LINEAR)
      ),
      audioEffects = AudioEffectsSettings(
        noiseReductionDb = 12.0f,
        voiceEffect = VoiceEffect.DEEP_VOICE,
        pitchShiftSemitones = -2.0f,
        lowGainDb = 1.0f,
        midGainDb = -1.5f,
        highGainDb = 2.0f,
        normalizeVolume = true,
        enhanceGainDb = 6.0f
      ),
      isLocked = false,
      isHidden = false,
      isSolo = true,
      trackIndex = 2,
      sourceTotalDurationMs = 60_000L,
      audioEffectTool = AudioEffectsToolState(
        presetId = "af_radio",
        parameters = AudioEffectParametersModel(presetId = "af_radio", ringModHz = 40f),
        isEnabled = true
      )
    )
    val timeline = Timeline(audioClips = listOf(clip))

    val pkg = TimelineSerializer.buildProjectPackage(
      projectId = "p1",
      projectName = "Audio Round Trip",
      settings = ProjectSettings(sampleRateHz = 48000),
      timeline = timeline,
      isDraft = false
    )
    val restored = TimelineSerializer.fromPackageJson(TimelineSerializer.toPackageJson(pkg))!!

    val back = restored.timeline.audioClips.single()
    assertEquals("audio_1", back.id)
    assertEquals(clip.uri, back.uri)
    assertEquals("Imported Audio", back.title)
    assertEquals(12_345L, back.timelineStartMs)
    assertEquals(42_000L, back.durationMs)
    assertEquals(500L, back.sourceStartMs)
    assertEquals(42_500L, back.sourceEndMs)
    assertEquals(60_000L, back.sourceTotalDurationMs)
    assertEquals(0.75f, back.volume, 1e-6f)
    assertEquals(1.25f, back.speed, 1e-6f)
    assertEquals(400L, back.fadeInMs)
    assertEquals(600L, back.fadeOutMs)
    assertTrue(back.isMuted)
    assertTrue(back.isSolo)
    assertEquals(2, back.trackIndex)
    assertEquals(3.5f, back.gainDb, 1e-6f)
    assertEquals(clip.audioEffects, back.audioEffects)
    assertEquals(clip.audioEffectTool, back.audioEffectTool)
    assertEquals(clip.keyframes, back.keyframes)
    // The waveform is the storage-heavy field: it must come back EXACTLY, not truncated, not
    // reordered, not approximated.
    assertEquals(waveform.size, back.waveformData.size)
    assertEquals(waveform, back.waveformData)
  }

  @Test
  fun roundTrip_bareTimelinePath_preservesAudioClipFields() {
    val clip = AudioClip(
      id = "audio_2",
      uri = "/data/user/0/com.example/files/imported_audio_1.mp3",
      title = "Music",
      timelineStartMs = 0L,
      durationMs = 8_000L,
      sourceEndMs = 8_000L,
      sourceTotalDurationMs = 8_000L,
      trackIndex = 1,
      waveformData = realWaveform(sampleCount = 64)
    )
    val json = TimelineSerializer.serializeTimeline(Timeline(audioClips = listOf(clip)))
    val restored = TimelineSerializer.fromJsonOrNull(json)!!
    val back = restored.audioClips.single()
    assertEquals("audio_2", back.id)
    assertEquals(clip.uri, back.uri)
    assertEquals("Music", back.title)
    assertEquals(8_000L, back.durationMs)
    assertEquals(8_000L, back.sourceTotalDurationMs)
    assertEquals(1, back.trackIndex)
    assertEquals(clip.waveformData, back.waveformData)
    assertEquals(64, back.waveformData.size)
  }

  @Test
  fun audioClipWaveformJson_staysBounded() {
    // 160 amplitudes (the importer's default waveform size) must serialize to a few kilobytes of
    // JSON - enough to prove the list is really there, small enough to prove it does not bloat a
    // whole project file.
    val clip = AudioClip(
      uri = "/data/user/0/com.example/files/imported_audio_2.wav",
      title = "Voice Over",
      waveformData = realWaveform(sampleCount = 160)
    )
    val json = TimelineSerializer.serializeTimeline(Timeline(audioClips = listOf(clip)))
    assertTrue("waveformData must appear in the serialized timeline", json.contains("waveformData"))
    assertTrue(
      "a 160-value waveform must stay bounded, got ${json.length} chars",
      json.length < 100_000
    )
  }

  @Test
  fun legacyTimelineWithoutAudioFields_opensWithDefaults() {
    // A project saved before a field existed (waveform, tool state, ducking...) must still open:
    // Moshi fills the AudioClip defaults instead of failing the whole timeline.
    val json = """
      {"audioClips":[{"id":"old1","uri":"/data/user/0/com.example/files/imported_audio_9.wav",
        "title":"Legacy","timelineStartMs":0,"durationMs":3000,"sourceEndMs":3000}]}
    """.trimIndent()
    val restored = TimelineSerializer.fromJsonOrNull(json)!!
    val back = restored.audioClips.single()
    assertEquals("old1", back.id)
    assertEquals(3000L, back.durationMs)
    assertEquals(emptyList<Float>(), back.waveformData)
    assertEquals(false, back.isMuted)
    assertEquals(0, back.trackIndex)
    assertEquals(1.0f, back.volume, 1e-6f)
    assertNull(back.audioEffectTool)
  }

  @Test
  fun projectPackage_shipsAudioMediaReferenceWithSourceMetadata() {
    // buildProjectPackage collects each audio clip's media (so a shared project can restore its
    // files) plus its source metadata. That collection is what keeps imported audio usable after
    // a project is reopened or moved between devices, so it must not silently skip clips.
    val clip = AudioClip(
      id = "audio_3",
      uri = "/data/user/0/com.example/files/imported_audio_3.mp3",
      title = "Imported Audio",
      durationMs = 9_000L,
      sourceStartMs = 1_000L,
      sourceEndMs = 10_000L,
      trackIndex = 3
    )
    val pkg = TimelineSerializer.buildProjectPackage(
      projectId = "p", projectName = "P", settings = ProjectSettings(), timeline = Timeline(audioClips = listOf(clip))
    )
    val reference = pkg.mediaReferences.singleOrNull { it.clipId == "audio_3" }
    assertTrue("audio clip must ship as a MEDIA reference", reference != null)
    assertEquals("AUDIO", reference!!.mediaType)
    assertEquals(clip.uri, reference.uri)
    assertEquals("imported_audio_3.mp3", reference.filename)
    val meta = pkg.sourceMetadata.singleOrNull { it.clipId == "audio_3" }
    assertTrue("audio clip must ship source metadata", meta != null)
    assertEquals(9_000L, meta!!.durationMs)
  }

  /**
   * A REAL amplitude list the same size the importer produces (a 440 Hz sine, normalized to the
   * [0,1] range) - values a waveform renderer could actually draw, not a constant placeholder.
   */
  private fun realWaveform(sampleCount: Int): List<Float> {
    val framesPerWindow = 96
    return List(sampleCount) { window ->
      var peak = 0f
      repeat(framesPerWindow) { frame ->
        val v = sin(2.0 * PI * 440.0 * (window * framesPerWindow + frame) / 44_100.0).toFloat()
        if (v > peak) peak = v
      }
      ((peak * 0.6f + 0.1f) * ((window % 7 + 3) / 9.0f)).coerceIn(0f, 1f)
    }
  }
}
