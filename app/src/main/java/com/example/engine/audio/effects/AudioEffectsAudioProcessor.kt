package com.example.engine.audio.effects

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.util.UnstableApi
import com.ahstudio.audio.master.effects.AudioEffectChain
import com.ahstudio.audio.master.effects.AudioEffectParameters
import com.example.domain.model.AudioEffectsSettings
import com.example.engine.audio.VoiceEnhanceStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicReference

/**
 * AUDIO EFFECTS — real-time preview processing inside the Media3 preview player.
 * ==============================================================================
 *
 * This is a genuine `AudioProcessor` in the preview `ExoPlayer`'s audio sink (installed by
 * [AudioEffectsRenderersFactory]): the audio that reaches the speaker is the audio the export will
 * render, because it runs the exact same [AudioEffectChain].
 *
 * Why this and not a second player: the preview already owns one Media3 pipeline (see
 * `PlaybackManager`). Adding a processor means one decoding path, one sync clock, and no risk of a
 * parallel "effects player" drifting out of A/V sync.
 *
 * Switching a preset is a live parameter swap: the new [AudioEffectParameters] is stored in an
 * [AtomicReference] and picked up at the next block boundary; the chain is rebuilt (which is a pure
 * table/allocation setup, no player restart, no seek, no audio gap). The processor reports
 * [flush] only when the sample rate / channel count really changes.
 *
 * Threading: `queueInput`/`getOutput` run on the playback thread. The UI writes the parameter
 * reference from the main thread; the swap is atomic, and a chain is never mutated after it has been
 * published.
 */
@OptIn(UnstableApi::class)
class AudioEffectsAudioProcessor : BaseAudioProcessor() {

  private val pending = AtomicReference<AudioEffectParameters?>(null)

  /**
   * ENHANCE VOICE (legacy `AudioEffectsSettings` chain): the loudness-boost settings of the clip
   * this sink renders. Video/overlay clips never bake to a WAV, so their boost has to ride in
   * the sink; the Audio Effects tool chain below runs FIRST, the boost LAST (after it, the
   * limiter sees the final signal). A push is wrapped in [LegacyPush] so "clear the boost"
   * (null settings) is distinguishable from "nothing pending" (null reference).
   */
  private class LegacyPush(val settings: AudioEffectsSettings?)
  private val pendingLegacy = AtomicReference<LegacyPush?>(null)
  @Volatile private var legacyStream: VoiceEnhanceStream? = null

  private var chain: AudioEffectChain? = null
  private var activeParameters: AudioEffectParameters = AudioEffectParameters.NEUTRAL
  private var sampleRate = 0
  private var channelCount = 0
  private var floatOutput = true

  // Reusable scratch buffers: the DSP works on interleaved floats regardless of the PCM encoding.
  private var floatScratch = FloatArray(0)

  /** Called from any thread (normally the editor's main thread) when the active preset changes. */
  fun setParameters(parameters: AudioEffectParameters?) {
    pending.set(parameters)
  }

  /**
   * Pushes the legacy loudness-boost settings of the clip this sink renders. Null clears the
   * boost (bypass). Cheap + atomic: picked up at the next block boundary.
   */
  fun setLegacySettings(settings: AudioEffectsSettings?) {
    pendingLegacy.set(LegacyPush(settings))
  }

  /** The parameters the audio sink is currently running (diagnostics / tests). */
  val currentParameters: AudioEffectParameters
    get() = chain?.parameters ?: activeParameters

  /**
   * Always "active": the processor must be admitted into the sink even while no preset is applied,
   * because Media3 calls `configure()` once per stream and would otherwise treat the processor as a
   * no-op and drop it from the chain — which would make the first preset tap require a player
   * rebuild instead of a live parameter swap. When no preset is applied, [queueInput] is a
   * pass-through copy (identical PCM, ~0 cost).
   */
  override fun isActive(): Boolean = true

  override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
    sampleRate = inputAudioFormat.sampleRate
    channelCount = inputAudioFormat.channelCount
    floatOutput = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
    val bytesPerFrame = channelCount * if (floatOutput) 4 else 2
    if (bytesPerFrame <= 0) throw UnhandledAudioFormatException(inputAudioFormat)
    rebuildChain(activeParameters)
    // A fresh stream format restarts the boost envelope; the pending settings decide whether it runs.
    legacyStream = null
    return inputAudioFormat
  }

  override fun queueInput(inputBuffer: ByteBuffer) {
    val remaining = inputBuffer.remaining()
    if (remaining == 0) return
    // Pick up a parameter swap at the block boundary: whole frames only.
    val bytesPerFrame = channelCount * if (floatOutput) 4 else 2
    if (bytesPerFrame <= 0) return
    val frames = remaining / bytesPerFrame
    if (frames <= 0) {
      inputBuffer.position(inputBuffer.position() + remaining)
      return
    }
    val requested = pending.getAndSet(null)
    if (requested != null && requested != chain?.parameters) {
      rebuildChain(requested)
    }
    val legacyRequested = pendingLegacy.getAndSet(null)
    if (legacyRequested != null) {
      legacyStream = if (legacyRequested.settings?.hasVoiceEnhance() == true) {
        VoiceEnhanceStream(legacyRequested.settings.enhanceGainDb).also { it.reset(sampleRate) }
      } else null
    }
    val active = chain
    if (active == null || active.isBypass) {
      // Bypass: hand the input straight through, exactly like the stock sink. `put` already
      // advances the input to its limit, so it must NOT be advanced again here.
      if (legacyStream != null && frames > 0) {
        processLegacyBoost(inputBuffer, frames)
        return
      }
      val out = replaceOutputBuffer(remaining)
      out.put(inputBuffer)
      out.flip()
      return
    }
    val needed = frames * channelCount
    if (floatScratch.size < needed) floatScratch = FloatArray(needed)
    readToFloat(inputBuffer, frames)
    active.process(floatScratch, frames)
    if (legacyStream != null) {
      legacyStream!!.processInPlace(floatScratch, frames, channelCount)
    }
    writeFromFloat(frames, remaining)
  }

  /**
   * Runs the loudness boost directly on the raw input buffer (short or float PCM) when no Audio
   * Effects chain is active, so the bypass path stays bit-exact except for the boost itself.
   */
  private fun processLegacyBoost(inputBuffer: ByteBuffer, frames: Int) {
    val stream = legacyStream ?: return
    val expected = frames * channelCount
    if (floatOutput) {
      val src = inputBuffer.asFloatBuffer()
      val block = FloatArray(expected)
      src.get(block, 0, expected)
      inputBuffer.position(inputBuffer.position() + expected * 4)
      stream.processInPlace(block, frames, channelCount)
      val out = replaceOutputBuffer(expected * 4)
      val dst = out.asFloatBuffer()
      dst.put(block, 0, expected)
      out.position(out.position() + expected * 4)
      out.flip()
    } else {
      val src = inputBuffer.asShortBuffer()
      val block = FloatArray(expected)
      for (i in 0 until expected) block[i] = src.get(i) / 32768f
      inputBuffer.position(inputBuffer.position() + expected * 2)
      stream.processInPlace(block, frames, channelCount)
      val out = replaceOutputBuffer(expected * 2)
      for (i in 0 until expected) {
        val v = (block[i].coerceIn(-1f, 1f) * 32767f).toInt()
        out.putShort(v.toShort())
      }
      out.flip()
    }
  }

  override fun onQueueEndOfStream() {
    // Nothing buffered inside the chain can be "flushed to the speakers" as a block; the DSP's own
    // look-ahead stages are fed by the pre-roll of the next queueInput (or simply fade out, which is
    // what every other sink-level processor does at end of stream).
  }

  override fun onFlush() {
    // A seek / format change restarts the stream: the old DSP tail must not leak into the new
    // position (that would be audible as a reverb/echo burst right after a seek).
    chain?.reset()
    // The boost envelope is per-stream too: a seek must not inherit the gain of the old position.
    legacyStream?.reset(sampleRate)
  }

  override fun onReset() {
    chain = null
    activeParameters = AudioEffectParameters.NEUTRAL
    pending.set(null)
    pendingLegacy.set(null)
    legacyStream = null
    floatScratch = FloatArray(0)
  }

  private fun rebuildChain(parameters: AudioEffectParameters) {
    activeParameters = parameters
    chain = if (parameters == AudioEffectParameters.NEUTRAL) {
      null
    } else {
      AudioEffectChain(parameters).also { it.prepare(sampleRate, channelCount) }
    }
  }

  /**
   * Copies [frames] frames out of [input] as floats. `asFloatBuffer`/`asShortBuffer` return views
   * with their OWN position (starting at the parent's), so the parent is advanced explicitly —
   * exactly once — by the bytes consumed.
   */
  private fun readToFloat(input: ByteBuffer, frames: Int) {
    val expected = frames * channelCount
    if (floatOutput) {
      val src = input.asFloatBuffer()
      src.get(floatScratch, 0, expected)
    } else {
      val src = input.asShortBuffer()
      for (i in 0 until expected) floatScratch[i] = src.get(i) / 32768f
    }
    input.position(input.position() + expected * if (floatOutput) 4 else 2)
  }

  private fun writeFromFloat(frames: Int, byteCount: Int) {
    val expected = frames * channelCount
    val out = replaceOutputBuffer(byteCount)
    if (floatOutput) {
      val dst = out.asFloatBuffer()
      dst.put(floatScratch, 0, expected)
      out.position(out.position() + expected * 4)
    } else {
      for (i in 0 until expected) {
        val v = (floatScratch[i].coerceIn(-1f, 1f) * 32767f).toInt()
        out.putShort(v.toShort())
      }
    }
    out.flip()
  }
}
