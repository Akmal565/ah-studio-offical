package com.example.engine.audio.effects

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.util.UnstableApi
import com.ahstudio.audio.master.effects.AudioEffectParameters
import com.ahstudio.audio.master.effects.LiveAudioEffectChain
import com.example.domain.model.AudioEffectsSettings
import com.example.domain.model.AudioEffectsToolState
import com.example.engine.audio.VoiceEnhanceStream
import java.nio.ByteBuffer

/** Media3's PCM sink runs the shared clip DSP off the UI thread, before playback speed. */
@OptIn(UnstableApi::class)
class AudioEffectsAudioProcessor : BaseAudioProcessor() {
  // These are desired state for the lifetime of the player, not one-shot events. A renderer reset
  // or a seek may happen after the UI has published a preset but before any PCM arrives.
  @Volatile private var requested = AudioEffectParameters.NEUTRAL
  @Volatile private var requestedBoostDb = 0f
  private var appliedBoostDb = 0f
  private var legacyStream: VoiceEnhanceStream? = null
  private var live: LiveAudioEffectChain? = null
  private var floatScratch = FloatArray(0)

  // Set by the player owner (main thread). Avoid remapping the same model every playhead tick.
  private var lastState: AudioEffectsToolState? = null
  fun setClipState(state: AudioEffectsToolState?) {
    if (lastState == state) return
    lastState = state
    setParameters(AudioEffectsEngine.parametersFor(state) ?: AudioEffectParameters.NEUTRAL)
  }

  internal fun setParameters(parameters: AudioEffectParameters) { requested = parameters }

  /** Audio-track sources already contain their baked legacy processing. Video sources do not. */
  fun setLegacySettings(settings: AudioEffectsSettings?) {
    requestedBoostDb = settings?.takeIf { it.hasVoiceEnhance() }?.enhanceGainDb ?: 0f
  }

  override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
    if (inputAudioFormat.sampleRate !in 8000..192000 || inputAudioFormat.channelCount !in 1..8 ||
      (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT && inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT)
    ) throw UnhandledAudioFormatException(inputAudioFormat)
    // Returning the input format (not NOT_SET) keeps the processor in the sink even when dry.
    return inputAudioFormat
  }

  override fun queueInput(inputBuffer: ByteBuffer) {
    if (!inputBuffer.hasRemaining()) return
    val channels = inputAudioFormat.channelCount
    val bytesPerFrame = inputAudioFormat.bytesPerFrame
    val remaining = inputBuffer.remaining()
    // A truncated (odd-byte) final PCM buffer from an OEM decoder must degrade to "process the
    // whole frames, drop the sub-frame tail" instead of tripping a check() inside the audio sink
    // (an ExoPlaybackException kills playback on every player this processor is attached to).
    val wholeBytes = remaining - (remaining % bytesPerFrame)
    if (wholeBytes <= 0) {
      inputBuffer.position(inputBuffer.limit())
      return
    }
    val effects = live ?: run {
      // queueInput before the first onFlush (format NOT_SET): build the chain from the delivered
      // format instead of crashing the sink.
      LiveAudioEffectChain(inputAudioFormat.sampleRate, channels, requested).also {
        live = it; liveRate = inputAudioFormat.sampleRate; liveChannels = channels
      }
    }
    effects.update(requested)
    val boostDb = requestedBoostDb
    if (boostDb != appliedBoostDb) applyBoost(boostDb)
    val out = replaceOutputBuffer(wholeBytes)
    if (effects.isBypass && legacyStream == null) {
      // Copy only the whole frames; the tail is dropped by bounding the copy below.
      val limit = inputBuffer.position() + wholeBytes
      while (inputBuffer.position() < limit) out.put(inputBuffer.get())
      out.flip()
      return
    }

    val frames = wholeBytes / bytesPerFrame
    val samples = frames * channels
    if (floatScratch.size < samples) floatScratch = FloatArray(samples)
    val floatPcm = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
    if (floatPcm) {
      for (i in 0 until samples) floatScratch[i] = inputBuffer.getFloat()
    } else {
      for (i in 0 until samples) floatScratch[i] = inputBuffer.getShort() / 32768f
    }
    // Same ordering as export: legacy enhance first, then the selected preset.
    legacyStream?.processInPlace(floatScratch, frames, channels)
    effects.process(floatScratch, frames)
    if (floatPcm) {
      for (i in 0 until samples) out.putFloat(floatScratch[i])
    } else {
      for (i in 0 until samples) out.putShort((floatScratch[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort())
    }
    out.flip()
  }

  override fun onFlush() {
    if (inputAudioFormat == AudioFormat.NOT_SET) return
    val rate = inputAudioFormat.sampleRate
    val channels = inputAudioFormat.channelCount
    if (live == null || rate != liveRate || channels != liveChannels) {
      live = LiveAudioEffectChain(rate, channels, requested)
      liveRate = rate
      liveChannels = channels
    } else {
      live?.reset(requested)
    }
    applyBoost(requestedBoostDb)
  }

  private var liveRate = 0
  private var liveChannels = 0

  private fun applyBoost(gainDb: Float) {
    appliedBoostDb = gainDb
    legacyStream = if (gainDb > 0f) VoiceEnhanceStream(gainDb).also { it.reset(inputAudioFormat.sampleRate) } else null
  }

  override fun onReset() {
    live = null
    legacyStream = null
    floatScratch = FloatArray(0)
  }
}
