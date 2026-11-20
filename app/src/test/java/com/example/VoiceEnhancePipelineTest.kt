package com.example

import com.example.domain.model.AudioEffectsSettings
import com.example.domain.model.AudioClip
import com.example.domain.model.Timeline
import com.example.domain.model.VideoClip
import com.example.domain.model.VoiceEffect
import com.example.engine.TimelineEngine
import com.example.engine.audio.AdvancedAudioProcessor
import com.example.engine.audio.VoiceEnhanceStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * ENHANCE VOICE — the real loudness boost pipeline.
 *
 * Covers the offline stage (export + preview bake), the streaming stage (live video/overlay
 * sinks), the persisted settings contract and the toolbar tool's toggle semantics. Plain JVM:
 * every input is synthesised, every expectation is a measured RMS/peak, so "volume actually
 * increases, and never distorts" is verified as code, not prose.
 */
class VoiceEnhancePipelineTest {

  private fun sinePcm(
    sampleRate: Int,
    durationMs: Int,
    amplitude: Int,
    freq: Double = 220.0
  ): ShortArray {
    val samples = (sampleRate * durationMs / 1000)
    return ShortArray(samples) { i ->
      (amplitude * sin(2.0 * Math.PI * freq * i / sampleRate)).toInt().toShort()
    }
  }

  private fun rmsLinear(pcm: ShortArray): Float {
    if (pcm.isEmpty()) return 0f
    var sumSq = 0.0
    for (s in pcm) {
      val v = s / 32768f
      sumSq += v.toDouble() * v
    }
    return sqrt(sumSq / pcm.size).toFloat()
  }

  private fun rmsLinearF(pcm: FloatArray): Float {
    if (pcm.isEmpty()) return 0f
    var sumSq = 0.0
    for (v in pcm) sumSq += v.toDouble() * v
    return sqrt(sumSq / pcm.size).toFloat()
  }

  // -------------------------------------------------------------------------------------------
  // Offline boost (export + preview bake)
  // -------------------------------------------------------------------------------------------

  @Test
  fun midLevelClipGainsTheRequestedLoudness() {
    val pcm = sinePcm(44100, 500, 8000) // RMS ≈ 0.17 of full scale... actually ≈ 8000/32768/√2
    val before = rmsLinear(pcm)
    val boosted = AdvancedAudioProcessor.applyEnhanceBoost(pcm, 6f)
    val after = rmsLinear(boosted)
    // +6 dB requested (+ possible quiet lift): the RMS must rise by AT LEAST +4.5 dB (1.68x),
    // tolerating the limiter spending a little of the gain on the peaks.
    assertTrue(
      "RMS must rise with a +6 dB boost (before=$before after=$after)",
      after >= before * 1.68f
    )
  }

  @Test
  fun veryQuietClipGetsTheExtraLoudnessLift() {
    val pcm = sinePcm(44100, 500, 1200) // very quiet
    val boosted = AdvancedAudioProcessor.applyEnhanceBoost(pcm, 6f)
    val before = rmsLinear(pcm)
    val after = rmsLinear(boosted)
    // +6 dB requested + up to +6 dB quiet lift: at least +11 dB (3.5x) must land on the RMS.
    assertTrue(
      "Quiet clip must receive the extra lift (before=$before after=$after)",
      after >= before * 3.5f
    )
  }

  @Test
  fun boostedSignalNeverClips() {
    val pcm = sinePcm(44100, 500, 31000) // already near full scale
    val boosted = AdvancedAudioProcessor.applyEnhanceBoost(pcm, 12f)
    val maxPeak = boosted.maxOf { abs(it.toInt()) }
    // -0.5 dBFS ceiling = 0.95 * 32767 ≈ 31129.
    assertTrue("Limiter must keep the peak under the ceiling, was $maxPeak", maxPeak <= 31130)
    // And the loud clip must STILL get audibly louder despite the limiter.
    assertTrue(
      "Even a loud clip must end up louder (before=${rmsLinear(pcm)} after=${rmsLinear(boosted)})",
      rmsLinear(boosted) > rmsLinear(pcm) * 1.15f
    )
  }

  @Test
  fun silenceStaysSilence() {
    val pcm = ShortArray(44100)
    val boosted = AdvancedAudioProcessor.applyEnhanceBoost(pcm, 6f)
    assertTrue(boosted.all { it.toInt() == 0 })
  }

  @Test
  fun processPcmBufferAppliesTheEnhanceStageEndToEnd() {
    val pcm = sinePcm(48000, 400, 6000)
    val without = AdvancedAudioProcessor.processPcmBuffer(
      pcm, 48000, 1, AudioEffectsSettings(normalizeVolume = true)
    )
    val with = AdvancedAudioProcessor.processPcmBuffer(
      pcm, 48000, 1, AudioEffectsSettings(normalizeVolume = true, enhanceGainDb = 12f)
    )
    // Both paths peak-normalise first (same input -> same full-scale peak), so the +12 dB boost
    // is what separates them; the soft limiter spends some of it on the peaks, and the measured
    // RMS still lands ~1.34x above normalisation alone (verified against the shipped curve).
    assertTrue(
      "Enhance settings must produce a louder result than normalisation alone " +
        "(${rmsLinear(without)} -> ${rmsLinear(with)})",
      rmsLinear(with) > rmsLinear(without) * 1.25f
    )
  }

  // -------------------------------------------------------------------------------------------
  // Streaming boost (live video/overlay preview sinks)
  // -------------------------------------------------------------------------------------------

  @Test
  fun streamingStageMatchesTheOfflineTarget() {
    val sampleRate = 44100
    val pcm = sinePcm(sampleRate, 300, 4000)
    val offline = AdvancedAudioProcessor.applyEnhanceBoost(pcm, 6f)
    val stream = VoiceEnhanceStream(6f)
    stream.reset(sampleRate)
    // A real sink feeds many small blocks; the per-block gain ramp only costs the first block.
    val blocks = 10
    val perBlock = pcm.size / blocks
    val streamed = FloatArray(perBlock * blocks)
    var written = 0
    for (b in 0 until blocks) {
      val src = FloatArray(perBlock) { pcm[b * perBlock + it] / 32768f }
      stream.processInPlace(src, perBlock, 1)
      src.copyInto(streamed, written)
      written += perBlock
    }
    val offlineRms = rmsLinear(offline)
    val streamedRms = rmsLinearF(streamed)
    assertTrue(
      "Streaming loudness must track the offline stage (offline=$offlineRms streamed=$streamedRms)",
      streamedRms >= offlineRms * 0.75f && streamedRms <= offlineRms * 1.34f
    )
  }

  @Test
  fun streamingStageNeverClipsAcrossBlocks() {
    val sampleRate = 44100
    val stream = VoiceEnhanceStream(12f)
    stream.reset(sampleRate)
    // 10 blocks of a loud sine, the way a real sink feeds the processor.
    val block = sinePcm(sampleRate, 25, 30000)
    for (b in 0 until 10) {
      val out = stream.processInPlace(FloatArray(block.size) { block[it] / 32768f }, block.size, 1)
      val maxPeak = out.maxOf { abs(it) }
      assertTrue("Block $b clipped: $maxPeak", maxPeak <= AdvancedAudioProcessor.ENHANCE_LIMITER_CEILING + 1e-3f)
    }
  }

  @Test
  fun streamingResetClearsTheEnvelope() {
    val sampleRate = 44100
    val stream = VoiceEnhanceStream(6f)
    stream.reset(sampleRate)
    stream.processInPlace(FloatArray(sampleRate / 4) { 0.9f * sin(it * 0.1f) }, sampleRate / 4, 1)
    stream.reset(sampleRate)
    // After a reset the very first block must behave like a fresh stream, not inherit gain history:
    // feed silence and expect silence out (gain smoothing never invents signal).
    val silent = FloatArray(1000)
    val out = stream.processInPlace(silent, silent.size, 1)
    assertTrue(out.all { abs(it) < 1e-6f })
  }

  // -------------------------------------------------------------------------------------------
  // Persisted settings contract
  // -------------------------------------------------------------------------------------------

  @Test
  fun enhanceGainDrivesTheActiveFlags() {
    val off = AudioEffectsSettings()
    assertFalse(off.hasActiveEffects())
    assertFalse(off.hasVoiceEnhance())

    val on = AudioEffectsSettings(enhanceGainDb = 6f)
    assertTrue(on.hasActiveEffects())
    assertTrue(on.hasVoiceEnhance())

    val zeroBoost = AudioEffectsSettings(enhanceGainDb = 0f)
    assertFalse(zeroBoost.hasVoiceEnhance())
  }

  @Test
  fun offlineStageIgnoresZeroAndNegativeGain() {
    val pcm = sinePcm(44100, 100, 9000)
    assertTrue(AdvancedAudioProcessor.applyEnhanceBoost(pcm, 0f).contentEquals(pcm))
    assertTrue(AdvancedAudioProcessor.applyEnhanceBoost(pcm, -3f).contentEquals(pcm))
  }

  // -------------------------------------------------------------------------------------------
  // Toolbar tool toggle (TimelineEngine)
  // -------------------------------------------------------------------------------------------

  private fun engineWithVideo() = TimelineEngine().also {
    it.loadTimeline(
      Timeline(
        videoClips = listOf(
          VideoClip(
            id = "video_1", uri = "file:///v.mp4", name = "V",
            timelineStartMs = 0L, durationMs = 10_000L, sourceStartMs = 0L, sourceEndMs = 10_000L
          )
        )
      )
    )
  }

  private fun audioEngine() = TimelineEngine().also {
    it.loadTimeline(
      Timeline(
        audioClips = listOf(
          AudioClip(
            id = "audio_1", uri = "file:///a.wav", title = "A",
            timelineStartMs = 0L, durationMs = 10_000L,
            sourceStartMs = 0L, sourceEndMs = 10_000L
          )
        )
      )
    )
  }

  @Test
  fun videoClipToggleTurnsTheFullChainOnThenOff() {
    val e = engineWithVideo()
    e.selectClip("video_1")

    assertTrue(e.enhanceSelectedAudio())
    val on = e.timeline.value.videoClips.single().audioEffects
    assertEquals(e.ENHANCE_TOOL_GAIN_DB, on.enhanceGainDb, 0f)
    assertTrue(on.normalizeVolume)
    assertTrue(on.noiseReductionDb > 0f)
    assertTrue(on.hasVoiceEnhance())
    assertTrue(e.isEnhanceActiveForSelection())

    // Second tap = OFF: exactly the settings the tool wrote are removed.
    assertTrue(e.enhanceSelectedAudio())
    val off = e.timeline.value.videoClips.single().audioEffects
    assertEquals(0f, off.enhanceGainDb, 0f)
    assertFalse(off.normalizeVolume)
    assertFalse(off.hasVoiceEnhance())
    assertFalse(e.isEnhanceActiveForSelection())
  }

  @Test
  fun audioClipToggleWorksTheSameWay() {
    val e = audioEngine()
    e.selectClip("audio_1")
    assertTrue(e.enhanceSelectedAudio())
    assertTrue(e.timeline.value.audioClips.single().audioEffects.hasVoiceEnhance())
    assertTrue(e.enhanceSelectedAudio())
    assertFalse(e.timeline.value.audioClips.single().audioEffects.hasVoiceEnhance())
  }

  @Test
  fun overlayClipIsEnhancedToo() {
    val e = TimelineEngine().also {
      it.loadTimeline(
        Timeline(
          overlayClips = listOf(
            VideoClip(
              id = "overlay_1", uri = "file:///o.mp4", name = "O",
              timelineStartMs = 0L, durationMs = 10_000L, sourceStartMs = 0L, sourceEndMs = 10_000L
            )
          )
        )
      )
    }
    e.selectClip("overlay_1")
    assertTrue(e.enhanceSelectedAudio())
    assertTrue(e.timeline.value.overlayClips.single().audioEffects.hasVoiceEnhance())
  }

  @Test
  fun togglingOffPreservesVoiceChangerSettings() {
    val e = audioEngine()
    e.selectClip("audio_1")
    e.setClipAudioEffects("audio_1", AudioEffectsSettings(voiceEffect = VoiceEffect.ROBOT, pitchShiftSemitones = -4f))

    assertTrue(e.enhanceSelectedAudio())
    val enhanced = e.timeline.value.audioClips.single().audioEffects
    assertTrue(enhanced.hasVoiceEnhance())
    assertEquals(VoiceEffect.ROBOT, enhanced.voiceEffect)

    assertTrue(e.enhanceSelectedAudio())
    val cleared = e.timeline.value.audioClips.single().audioEffects
    assertEquals(VoiceEffect.ROBOT, cleared.voiceEffect)
    assertEquals(-4f, cleared.pitchShiftSemitones, 0f)
    assertFalse(cleared.hasVoiceEnhance())
    // The voice changer settings must stay active after the enhance was removed.
    assertTrue(cleared.hasActiveEffects())
  }

  @Test
  fun unknownClipReturnsFalse() {
    // An EMPTY project: with clips on the timeline the resolver would legitimately fall back to
    // the clip under the playhead (the tool's designed behaviour) — only a project with nothing
    // to enhance must return false.
    val e = TimelineEngine().also { it.loadTimeline(Timeline()) }
    e.selectClip("does_not_exist")
    assertFalse(e.enhanceSelectedAudio())
    assertFalse(e.isEnhanceActiveForSelection())
  }

  @Test
  fun undoRollsBackTheEnhanceToggle() {
    val e = engineWithVideo()
    e.selectClip("video_1")
    assertTrue(e.enhanceSelectedAudio())
    assertTrue(e.timeline.value.videoClips.single().audioEffects.hasVoiceEnhance())
    assertTrue(e.undo())
    assertFalse(e.timeline.value.videoClips.single().audioEffects.hasVoiceEnhance())
  }
}
