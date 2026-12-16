package com.example.engine.audio

import com.example.domain.model.AudioEffectsSettings
import com.example.domain.model.VoiceEffect
import kotlin.math.*

/**
 * Enterprise Audio Processor: Real-Time Noise Reduction, Multi-Band EQ, Pitch Shift,
 * Voice Effects (Robot, Chipmunk, Deep Voice, Echo, Telephone), Volume Normalization, and Automation.
 */
object AdvancedAudioProcessor {

  /**
   * Processes a 44.1kHz / 48kHz float PCM buffer (-1.0f .. 1.0f) returning a transformed float buffer.
   */
  fun processFloatBuffer(
    pcm: FloatArray,
    sampleRate: Int = 44100,
    channels: Int = 2,
    effects: AudioEffectsSettings
  ): FloatArray {
    if (pcm.isEmpty()) return pcm
    val shortArray = ShortArray(pcm.size) { i ->
      (pcm[i].coerceIn(-1.0f, 1.0f) * 32767.0f).toInt().toShort()
    }
    val processedShorts = processPcmBuffer(shortArray, sampleRate, channels, effects)
    val result = FloatArray(processedShorts.size) { i ->
      processedShorts[i] / 32768.0f
    }
    return result
  }

  /**
   * Processes a 44.1kHz 16-bit stereo PCM buffer in-place or returning a transformed buffer.
   *
   * Optional [onStageProgress] reports `(completedStages, totalStages)` between whole-buffer DSP
   * passes and [isCancelled] is checked before every stage: the export mix runs this over a clip's
   * entire trim window, and a several-second multi-stage pass was invisible to the panel and to
   * cancellation until it finished. Both default to no-op so existing callers are unaffected.
   */
  fun processPcmBuffer(
    pcm: ShortArray,
    sampleRate: Int = 44100,
    channels: Int = 2,
    effects: AudioEffectsSettings,
    onStageProgress: (completedStages: Int, totalStages: Int) -> Unit = { _, _ -> },
    isCancelled: () -> Boolean = { false }
  ): ShortArray {
    if (pcm.isEmpty()) return pcm
    val totalStages = listOf(
      effects.noiseReductionDb > 0.0f,
      effects.lowGainDb != 0.0f || effects.midGainDb != 0.0f || effects.highGainDb != 0.0f,
      effects.voiceEffect != VoiceEffect.NONE || effects.pitchShiftSemitones != 0.0f,
      effects.normalizeVolume,
      effects.enhanceGainDb > 0.0f
    ).count { it }
    var output = pcm
    var completedStages = 0
    fun stageDone() {
      completedStages++
      onStageProgress(completedStages, totalStages.coerceAtLeast(1))
    }

    // 1. Noise Reduction / Suppression (Spectral Gate)
    if (effects.noiseReductionDb > 0.0f) {
      checkNotCancelled(isCancelled)
      output = applyNoiseGate(output, effects.noiseReductionDb, sampleRate)
      stageDone()
    }

    // 2. Multi-Band Equalizer (Bass, Mid, Treble)
    if (effects.lowGainDb != 0.0f || effects.midGainDb != 0.0f || effects.highGainDb != 0.0f) {
      checkNotCancelled(isCancelled)
      output = applyEqualizer(output, sampleRate, channels, effects.lowGainDb, effects.midGainDb, effects.highGainDb)
      stageDone()
    }

    // 3. Voice Effects & Pitch Shift
    if (effects.voiceEffect != VoiceEffect.NONE || effects.pitchShiftSemitones != 0.0f) {
      checkNotCancelled(isCancelled)
      output = applyVoiceEffect(output, sampleRate, channels, effects.voiceEffect, effects.pitchShiftSemitones)
      stageDone()
    }

    // 4. Volume Normalization
    if (effects.normalizeVolume) {
      checkNotCancelled(isCancelled)
      output = normalizePcm(output)
      stageDone()
    }

    // 5. ENHANCE VOICE loudness boost: guaranteed, limited volume increase. Runs LAST so the
    //    limiter sees the final signal and can never be pushed back into clipping by a later stage.
    if (effects.enhanceGainDb > 0.0f) {
      checkNotCancelled(isCancelled)
      output = applyEnhanceBoost(output, effects.enhanceGainDb)
      stageDone()
    }

    return output
  }

  /** Cancellation between whole-buffer stages: a cancelled export must not keep burning CPU in DSP. */
  private fun checkNotCancelled(isCancelled: () -> Boolean) {
    if (isCancelled()) {
      throw java.util.concurrent.CancellationException("Audio effect processing cancelled")
    }
  }

  /**
   * AU-14: the legacy gate used to hard-switch per sample (env < threshold ? attenuate : pass),
   * which chatters around the threshold and modulates Enhance Voice's boost with gating noise.
   * It now mirrors the fixed NoiseGateProcessor (AU-01 pattern: the hold counter persists across
   * the whole buffer this function processes in one call) plus GateStage's close-hysteresis:
   * an open latch with hold, a 3 dB hysteresis below the open threshold, and attack/release-
   * smoothed gain instead of a 0.5 ms hard switch. Whole-buffer state is local but lives for the
   * entire pass, which is the offline equivalent of the streaming processor's fields.
   */
  private fun applyNoiseGate(pcm: ShortArray, reductionDb: Float, sampleRate: Int): ShortArray {
    val result = ShortArray(pcm.size)
    // Accurate background noise floor threshold around -46 dBFS
    val openThresholdAmp = (32767.0 * 10.0.pow(-46.0 / 20.0)).toFloat() // ~164 amplitude
    val closeThresholdAmp = openThresholdAmp * 0.7071f // ~3 dB hysteresis below the open threshold
    val attenuation = 10.0.pow((-reductionDb.coerceIn(0f, 36f) / 20.0).toDouble()).toFloat()
    val alpha = 0.96f // smoothing factor for noise floor envelope

    val sr = sampleRate.coerceAtLeast(8000)
    val attackCoef = (1.0 - exp(-1000.0 / (2.0 * sr))).toFloat() // ~2 ms gate attack
    val releaseCoef = (1.0 - exp(-1000.0 / (80.0 * sr))).toFloat() // ~80 ms gate release
    val holdFrames = (50.0 * sr / 1000.0).toInt() // 50 ms hold, like NoiseGateProcessor.holdMs

    var env = 0.0f
    var open = false
    var holdCounter = 0
    var gain = attenuation // start at the closed target: no fade-in at the clip's first sample
    for (i in pcm.indices) {
      val absSample = abs(pcm[i].toFloat())
      env = alpha * env + (1f - alpha) * absSample
      if (env >= openThresholdAmp) {
        open = true
        holdCounter = 0
      } else if (holdCounter < holdFrames) {
        holdCounter++
      } else if (env < closeThresholdAmp) {
        open = false
      }
      val target = if (open) 1f else attenuation
      gain += if (target > gain) attackCoef * (target - gain) else releaseCoef * (target - gain)
      result[i] = (pcm[i] * gain).toInt().coerceIn(-32768, 32767).toShort()
    }
    return result
  }

  private fun applyEqualizer(
    pcm: ShortArray,
    sampleRate: Int,
    channels: Int,
    lowDb: Float,
    midDb: Float,
    highDb: Float
  ): ShortArray {
    val result = ShortArray(pcm.size)
    val lowGain = 10.0.pow((lowDb / 20.0).toDouble()).toFloat()
    val midGain = 10.0.pow((midDb / 20.0).toDouble()).toFloat()
    val highGain = 10.0.pow((highDb / 20.0).toDouble()).toFloat()

    // 3-band RC filter state for left & right channels
    var lowL = 0f; var lowR = 0f
    var highL = 0f; var highR = 0f

    val safeRate = sampleRate.coerceAtLeast(8000).toFloat()
    val dt = 1.0f / safeRate
    val rcLow = 1.0f / (2.0f * Math.PI.toFloat() * 250.0f)
    val alphaLow = (dt / (rcLow + dt)).coerceIn(0.001f, 0.999f)
    val rcHigh = 1.0f / (2.0f * Math.PI.toFloat() * 4000.0f)
    val alphaHigh = (dt / (rcHigh + dt)).coerceIn(0.001f, 0.999f)

    for (i in pcm.indices step channels) {
      val sampleL = pcm[i].toFloat()
      val sampleR = if (channels > 1 && i + 1 < pcm.size) pcm[i + 1].toFloat() else sampleL

      // Low pass filter
      lowL += alphaLow * (sampleL - lowL)
      lowR += alphaLow * (sampleR - lowR)

      // High pass filter
      highL += alphaHigh * (sampleL - highL)
      highR += alphaHigh * (sampleR - highR)

      val bandLowL = lowL
      val bandHighL = sampleL - highL
      val bandMidL = sampleL - bandLowL - bandHighL

      val bandLowR = lowR
      val bandHighR = sampleR - highR
      val bandMidR = sampleR - bandLowR - bandHighR

      val outL = (bandLowL * lowGain + bandMidL * midGain + bandHighL * highGain)
      val outR = (bandLowR * lowGain + bandMidR * midGain + bandHighR * highGain)

      val clampedL = if (outL.isNaN() || outL.isInfinite()) 0 else outL.toInt().coerceIn(-32768, 32767)
      val clampedR = if (outR.isNaN() || outR.isInfinite()) 0 else outR.toInt().coerceIn(-32768, 32767)
      result[i] = clampedL.toShort()
      if (channels > 1 && i + 1 < pcm.size) {
        result[i + 1] = clampedR.toShort()
      }
      // Channels beyond stereo (5.1 sources) pass through unchanged: the EQ only shapes L/R, and
      // the zero-filled result used to mute channels 2..5 outright whenever any EQ/voice effect ran.
      if (channels > 2) {
        for (c in 2 until channels) {
          val idx = i + c
          if (idx < pcm.size) result[idx] = pcm[idx]
        }
      }
    }
    return result
  }

  private fun applyVoiceEffect(
    pcm: ShortArray,
    sampleRate: Int,
    channels: Int,
    effect: VoiceEffect,
    customPitchShift: Float
  ): ShortArray {
    val effected = when (effect) {
      VoiceEffect.DEEP_VOICE -> pitchShiftResample(pcm, sampleRate, channels, pitchRatio = 0.72f)
      VoiceEffect.CHIPMUNK -> pitchShiftResample(pcm, sampleRate, channels, pitchRatio = 1.45f)
      VoiceEffect.ROBOT -> {
        val res = ShortArray(pcm.size)
        val carrierFreq = 440.0
        for (i in pcm.indices step channels) {
          val t = (i / channels).toDouble() / sampleRate
          val carrier = sin(2.0 * PI * carrierFreq * t).toFloat()
          res[i] = (pcm[i] * carrier).toInt().coerceIn(-32768, 32767).toShort()
          if (channels > 1 && i + 1 < pcm.size) {
            res[i + 1] = (pcm[i + 1] * carrier).toInt().coerceIn(-32768, 32767).toShort()
          }
          // Channels beyond stereo pass through instead of going silent.
          if (channels > 2) {
            for (c in 2 until channels) {
              val idx = i + c
              if (idx < pcm.size) res[idx] = pcm[idx]
            }
          }
        }
        res
      }
      VoiceEffect.ECHO_REVERB -> {
        val delaySamples = (sampleRate * 0.12).toInt() * channels // 120ms delay
        val res = ShortArray(pcm.size)
        val decay = 0.42f
        for (i in pcm.indices) {
          val delayed = if (i >= delaySamples) res[i - delaySamples] else 0
          val mix = pcm[i] + (delayed * decay).toInt()
          res[i] = mix.coerceIn(-32768, 32767).toShort()
        }
        res
      }
      VoiceEffect.TELEPHONE -> {
        applyEqualizer(pcm, sampleRate, channels, lowDb = -18f, midDb = 6f, highDb = -18f)
      }
      VoiceEffect.RADIO -> {
        applyEqualizer(pcm, sampleRate, channels, lowDb = -22f, midDb = 8f, highDb = -22f)
      }
      VoiceEffect.MEGAPHONE -> {
        val filtered = applyEqualizer(pcm, sampleRate, channels, lowDb = -16f, midDb = 10f, highDb = -12f)
        for (i in filtered.indices) {
          filtered[i] = (filtered[i] * 1.5f).toInt().coerceIn(-32000, 32000).toShort()
        }
        filtered
      }
      VoiceEffect.ANONYMOUS -> pitchShiftResample(pcm, sampleRate, channels, pitchRatio = 0.82f)
      VoiceEffect.ALIEN -> {
        val shifted = pitchShiftResample(pcm, sampleRate, channels, pitchRatio = 1.25f)
        for (i in shifted.indices) {
          val tremolo = (1.0 + 0.3 * kotlin.math.sin(i * 0.05)).toFloat()
          shifted[i] = (shifted[i] * tremolo).toInt().coerceIn(-32768, 32767).toShort()
        }
        shifted
      }
      VoiceEffect.GIANT -> pitchShiftResample(pcm, sampleRate, channels, pitchRatio = 0.62f)
      VoiceEffect.ELF -> pitchShiftResample(pcm, sampleRate, channels, pitchRatio = 1.62f)
      VoiceEffect.CARTOON -> pitchShiftResample(pcm, sampleRate, channels, pitchRatio = 1.35f)
      VoiceEffect.AUTOTUNE, VoiceEffect.SPEECH_TO_SONG -> {
        val bright = applyEqualizer(pcm, sampleRate, channels, lowDb = -4f, midDb = 3f, highDb = 6f)
        pitchShiftResample(bright, sampleRate, channels, pitchRatio = 1.08f)
      }
      VoiceEffect.CHIPTUNE -> {
        val res = ShortArray(pcm.size)
        for (i in pcm.indices) {
          // 8-bit reduction bitcrush
          res[i] = ((pcm[i].toInt() shr 8) shl 8).toShort()
        }
        res
      }
      VoiceEffect.VOCODER -> {
        val res = ShortArray(pcm.size)
        val carrierFreq = 220.0
        for (i in pcm.indices step channels) {
          val t = (i / channels).toDouble() / sampleRate
          val carrier = kotlin.math.sin(2.0 * Math.PI * carrierFreq * t).toFloat()
          res[i] = (pcm[i] * carrier * 1.2f).toInt().coerceIn(-32768, 32767).toShort()
          if (channels > 1 && i + 1 < pcm.size) {
            res[i + 1] = (pcm[i + 1] * carrier * 1.2f).toInt().coerceIn(-32768, 32767).toShort()
          }
          // Channels beyond stereo pass through instead of going silent.
          if (channels > 2) {
            for (c in 2 until channels) {
              val idx = i + c
              if (idx < pcm.size) res[idx] = pcm[idx]
            }
          }
        }
        res
      }
      VoiceEffect.DISCO -> {
        val delaySamples = (sampleRate * 0.15).toInt() * channels
        val res = ShortArray(pcm.size)
        val decay = 0.5f
        for (i in pcm.indices) {
          val delayed = if (i >= delaySamples) res[i - delaySamples] else 0
          val mix = pcm[i] + (delayed * decay).toInt()
          res[i] = mix.coerceIn(-32768, 32767).toShort()
        }
        pitchShiftResample(res, sampleRate, channels, pitchRatio = 1.12f)
      }
      VoiceEffect.NONE -> {
        if (customPitchShift != 0.0f) {
          val ratio = 2.0.pow((customPitchShift / 12.0).toDouble()).toFloat()
          pitchShiftResample(pcm, sampleRate, channels, ratio)
        } else pcm
      }
    }
    // Catalog items store both a named effect and extra semitones. The named branch
    // used to swallow pitchShiftSemitones, so Voice Changer cards never applied it.
    return if (effect != VoiceEffect.NONE && customPitchShift != 0.0f) {
      val ratio = 2.0.pow((customPitchShift / 12.0).toDouble()).toFloat()
      pitchShiftResample(effected, sampleRate, channels, ratio)
    } else {
      effected
    }
  }

  /**
   * Duration-preserving pitch shift for the legacy voice effects (DEEP_VOICE 0.72, CHIPMUNK 1.45,
   * ANONYMOUS, GIANT, ELF, CARTOON, AUTOTUNE, DISCO and the custom-semitone slider).
   *
   * This used to be a plain resample: the returned buffer had `totalFrames / ratio` frames, so a
   * shifted voice CHANGED its clip's frame count. The export mixer and the preview bake both read
   * a clip's samples 1:1 against its fixed timeline slot, so the shifted tail was silently cut
   * outside the slot (CHIPMUNK) or fell short of it (DEEP_VOICE) and the voice was tempo-shifted.
   * It now mirrors the audio master's [com.ahstudio.audio.master.dsp.transform.PitchShifter.shift]:
   * WSOLA time-stretch by the ratio ([PitchSafeStretch.stretch], pitch-preserving), then resample
   * by the same ratio — the pitch moves, the duration and the buffer length do not.
   */
  private fun pitchShiftResample(
    pcm: ShortArray,
    sampleRate: Int,
    channels: Int,
    pitchRatio: Float
  ): ShortArray {
    if (abs(pitchRatio - 1.0f) < 0.01f || pcm.isEmpty()) return pcm
    // 1. WSOLA stretch: duration x ratio, pitch unchanged.
    val stretched = PitchSafeStretch.stretch(pcm, channels, sampleRate, pitchRatio.toDouble())
    // 2. Resample by the same ratio: duration x 1/ratio — back to the input duration, pitch scaled.
    val resampled = resampleInterleaved(stretched, channels, pitchRatio.toDouble())
    // 3. The mixer contract is frame-exact: absorb the <= 2-frame rounding remainder, exactly like
    //    PitchShifter.shift's copyOf(targetLen).
    return when {
      resampled.size == pcm.size -> resampled
      resampled.size > pcm.size -> resampled.copyOf(pcm.size)
      else -> resampled + ShortArray(pcm.size - resampled.size)
    }
  }

  /**
   * Interleaved variant of the audio master's AudioClipResampler.resample: step > 1 shortens,
   * step < 1 lengthens, linear interpolation, never reads past the input.
   */
  private fun resampleInterleaved(pcm: ShortArray, channels: Int, step: Double): ShortArray {
    val inFrames = pcm.size / channels
    if (inFrames < 2 || abs(step - 1.0) < 1e-9) return pcm
    val outFrames = max(1, ceil(inFrames / step).toInt())
    val out = ShortArray(outFrames * channels)
    var pos = 0.0
    for (i in 0 until outFrames) {
      val i0 = pos.toInt().coerceAtMost(inFrames - 1)
      val frac = (pos - i0).toFloat().coerceIn(0f, 1f)
      val i1 = minOf(i0 + 1, inFrames - 1)
      for (c in 0 until channels) {
        val a = pcm[i0 * channels + c]
        val b = pcm[i1 * channels + c]
        out[i * channels + c] = (a + (b - a) * frac).toInt().coerceIn(-32768, 32767).toShort()
      }
      pos += step
    }
    return out
  }

  fun normalizePcm(pcm: ShortArray): ShortArray {
    if (pcm.isEmpty()) return pcm
    var maxPeak = 0
    for (s in pcm) {
      val absVal = abs(s.toInt())
      if (absVal > maxPeak) maxPeak = absVal
    }
    if (maxPeak == 0 || maxPeak >= 31130) return pcm

    val scale = 31130.0f / maxPeak.toFloat()
    val result = ShortArray(pcm.size)
    for (i in pcm.indices) {
      result[i] = (pcm[i] * scale).toInt().coerceIn(-32768, 32767).toShort()
    }
    return result
  }

  // -----------------------------------------------------------------------------------------
  // ENHANCE VOICE — real loudness boost (offline whole-buffer path)
  // -----------------------------------------------------------------------------------------
  //
  // The plain `normalizeVolume` pass is a no-op whenever the clip's peak already reaches full
  // scale, which is exactly the case users complain about (" Enhance Voice karte hi volume
  // badhta hi nahi"). This stage is the tool's actual engine:
  //   1. the requested boost (up to +12 dB) is ALWAYS applied,
  //   2. very quiet clips get up to +6 dB extra loudness lift (RMS target -15 dBFS),
  //   3. a soft-knee limiter keeps the boosted signal under -0.5 dBFS so the increase is
  //      LOUDER, not distorted.
  // The same constants drive the streaming variant ([VoiceEnhanceStream]) used by the live
  // preview sinks, so preview and export stay as close as a block-wise processor allows.

  /** Loudness target for the enhance stage: ~-15 dBFS RMS of speech/music energy. */
  const val ENHANCE_TARGET_RMS = 0.18f

  /** Soft limiter ceiling in linear full-scale (≈ -0.5 dBFS); peaks never exceed it. */
  const val ENHANCE_LIMITER_CEILING = 0.95f

  /** Where the soft-knee compression starts, as a fraction of the ceiling. */
  private const val ENHANCE_KNEE_FRACTION = 0.8f

  /** Extra loudness lift cap for very quiet clips (linear multiplier, = +6 dB). */
  internal const val ENHANCE_QUIET_LIFT_MAX = 2.0f

  /** Offline whole-buffer boost used by export and the preview bake. */
  fun applyEnhanceBoost(pcm: ShortArray, gainDb: Float): ShortArray {
    if (pcm.isEmpty()) return pcm
    val requestedDb = gainDb.coerceIn(0f, 12f)
    if (requestedDb <= 0f) return pcm
    val makeup = 10.0.pow(requestedDb / 20.0).toFloat()

    // RMS loudness component: quiet sources are lifted further toward the target, never down.
    var sumSq = 0.0
    for (s in pcm) {
      val v = s / 32768f
      sumSq += v * v
    }
    val rms = sqrt(sumSq / pcm.size).toFloat()
    val quietLift = if (rms > 1e-4f) {
      (ENHANCE_TARGET_RMS / rms).coerceIn(1.0f, ENHANCE_QUIET_LIFT_MAX)
    } else 1.0f
    val totalGain = makeup * quietLift

    val result = ShortArray(pcm.size)
    for (i in pcm.indices) {
      val boosted = (pcm[i] / 32768f) * totalGain
      val limited = softLimitSample(boosted)
      result[i] = (limited * 32767f).toInt().coerceIn(-32768, 32767).toShort()
    }
    return result
  }

  /**
   * Soft-knee limiter for one sample in linear full-scale. Below the knee the sample passes
   * untouched; between knee and ceiling a tanh curve compresses with a slope-continuous handoff;
   * the asymptote is the ceiling itself, so the output NEVER clips. Internal so the streaming
   * variant ([VoiceEnhanceStream]) runs the exact same curve sample-for-sample.
   */
  internal fun softLimitSample(x: Float): Float {
    val ceiling = ENHANCE_LIMITER_CEILING
    val knee = ceiling * ENHANCE_KNEE_FRACTION
    val a = abs(x)
    if (a <= knee) return x
    val compressed = knee + (ceiling - knee) * tanh((a - knee) / (ceiling - knee))
    return if (x < 0f) -compressed else compressed
  }
}

/**
 * ENHANCE VOICE — streaming variant of the offline loudness boost for the LIVE preview sinks.
 *
 * The offline stage measures the whole buffer; a sink processor only ever sees one block, so
 * this class keeps a running RMS envelope (30 ms attack / 250 ms release) and a gain smoother
 * (per-block linear ramp, no zipper noise) that converge on the same target loudness as the
 * offline path. The soft limiter is identical sample-for-sample. State is pure Kotlin, reset
 * on seek/flush, so nothing leaks across clips or seeks.
 */
class VoiceEnhanceStream(private val gainDb: Float) {

  private val requestedDb = gainDb.coerceIn(0f, 12f)
  private var attackAlpha = 0f
  private var releaseAlpha = 0f
  private var rmsEnvelope = 0f
  private var currentGain = 1f
  private var started = false

  /** Rebuilds time constants for a new stream format and clears all state. */
  fun reset(sampleRate: Int) {
    val rate = sampleRate.coerceAtLeast(8000)
    attackAlpha = 1f - exp(-1f / (0.03f * rate))
    releaseAlpha = 1f - exp(-1f / (0.25f * rate))
    rmsEnvelope = 0f
    currentGain = 1f
    started = false
  }

  /** Processes one interleaved block in place; returns the same array for chaining. */
  fun processInPlace(pcm: FloatArray, frames: Int, channels: Int): FloatArray {
    if (frames <= 0 || channels <= 0) return pcm
    val requested = if (requestedDb <= 0f) 1f else 10.0.pow(requestedDb / 20.0).toFloat()
    val samples = frames * channels

    // 1. Envelope update from THIS block (attack when louder, release when quieter).
    var sumSq = 0.0
    for (i in 0 until samples) {
      sumSq += pcm[i].toDouble() * pcm[i].toDouble()
    }
    val blockRms = sqrt(sumSq / samples).toFloat()
    rmsEnvelope = if (!started) {
      started = true
      blockRms
    } else if (blockRms > rmsEnvelope) {
      rmsEnvelope + attackAlpha * (blockRms - rmsEnvelope)
    } else {
      rmsEnvelope + releaseAlpha * (blockRms - rmsEnvelope)
    }

    // 2. Target gain: requested boost, plus quiet-clip lift (same cap as offline).
    val quietLift = if (rmsEnvelope > 1e-4f) {
      (AdvancedAudioProcessor.ENHANCE_TARGET_RMS / rmsEnvelope)
        .coerceIn(1.0f, AdvancedAudioProcessor.ENHANCE_QUIET_LIFT_MAX)
    } else 1.0f
    val targetGain = requested * quietLift

    // 3. Per-sample ramp from the previous block's gain to the new one (no zipper).
    val startGain = currentGain
    for (i in 0 until samples) {
      val t = if (samples > 1) i.toFloat() / (samples - 1).toFloat() else 1f
      val g = startGain + (targetGain - startGain) * t
      pcm[i] = AdvancedAudioProcessor.softLimitSample(pcm[i] * g)
    }
    currentGain = targetGain
    return pcm
  }
}
