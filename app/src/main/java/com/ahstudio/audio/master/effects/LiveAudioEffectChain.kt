package com.ahstudio.audio.master.effects

/** Audio-thread adapter for the shared DSP. Never touches the decoder or the transport clock. */
internal class LiveAudioEffectChain(
  private val sampleRate: Int,
  private val channels: Int,
  initial: AudioEffectParameters
) {
  private var activeParameters = initial
  private var active = build(initial)
  private var outgoing: AudioEffectChain? = null
  private var warmFrames = 0
  private val fadeFrames = (sampleRate / 100).coerceAtLeast(1)
  private var fadePosition = fadeFrames
  private var scratch = FloatArray(0)

  val isBypass: Boolean get() = active == null && fadePosition == fadeFrames

  fun update(parameters: AudioEffectParameters) {
    if (parameters == activeParameters) return
    // Gain is not a graph change. Preserve the compressor, EQ and delay/reverb state mid-drag.
    if (active != null && activeParameters.copy(outputGainDb = parameters.outputGainDb) == parameters) {
      active?.setOutputGainDb(parameters.outputGainDb)
      activeParameters = parameters
      return
    }
    // Latest requested topology will be picked up once this short transition completes. Do not
    // build or retain an unbounded number of graphs when the user taps presets in rapid succession.
    if (fadePosition < fadeFrames) return
    outgoing = active
    active = build(parameters)
    activeParameters = parameters
    warmFrames = active?.latencyFrames ?: 0
    fadePosition = 0
  }

  fun process(samples: FloatArray, frames: Int) {
    if (fadePosition == fadeFrames) {
      active?.process(samples, frames)
      return
    }
    val n = minOf(frames, warmFrames + fadeFrames - fadePosition)
    val count = n * channels
    if (scratch.size < count) scratch = FloatArray(count)
    samples.copyInto(scratch, endIndex = count)
    outgoing?.process(scratch, n)
    active?.process(samples, frames)
    for (f in 0 until n) {
      val mix = if (warmFrames > 0) {
        warmFrames--
        0f
      } else {
        ++fadePosition / fadeFrames.toFloat()
      }
      val i = f * channels
      for (ch in 0 until channels) samples[i + ch] += (scratch[i + ch] - samples[i + ch]) * (1f - mix)
    }
    if (fadePosition == fadeFrames) outgoing = null
  }

  fun reset(parameters: AudioEffectParameters) {
    if (parameters != activeParameters) {
      active = build(parameters)
      activeParameters = parameters
    } else {
      active?.reset()
    }
    warmFrames = 0
    fadePosition = fadeFrames
    outgoing = null
  }

  private fun build(parameters: AudioEffectParameters): AudioEffectChain? =
    if (parameters == AudioEffectParameters.NEUTRAL) null
    else AudioEffectChain(parameters).also { it.prepare(sampleRate, channels) }
}
