package com.ahstudio.audio.master.effects

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * AUDIO EFFECTS — the one processing chain of the tool.
 * =====================================================
 *
 * [AudioEffectParameters] (a preset) becomes concrete, stateful stages once, here, and the identical
 * object graph is used by the live preview, the offline bake and the export. The order is fixed and
 * documented; every stage is a no-op when its parameter is neutral, so an inactive preset costs a
 * branch per block.
 *
 *  spectral  : adaptive noise reduction + formant shift + whisper — ONE STFT pass per channel
 *  pitch     : granular (delay-line) pitch shifter with optional vibrato
 *  tonal     : high-pass → parametric EQ bands → low-pass (real biquads)
 *  dynamics  : gate → compressor
 *  colour    : tanh saturation → bit-depth reduction → ring modulation
 *  space     : chorus → echo → reverb
 *  movement  : tremolo → stereo width
 *  noise bed : AM hiss (Vintage Radio)
 *  output    : static gain → lookahead limiter at the preset's ceiling
 *
 * Streaming and block-size independent: `process()` accepts any frame count. The two time-based
 * stages (spectral, pitch) add a constant latency — see [latencyFrames]; [AudioEffectChainRunner]
 * compensates it so a clip's duration and its first sample never move.
 */
class AudioEffectChain(val parameters: AudioEffectParameters) {

  private var configured = false
  private var sampleRate = 48000
  private var channels = 2
  private var processChannels = 2

  private val spectral: SpectralStage
  private val pitch: WsolaPitchShifter
  private val vibrato: VibratoStage?
  private val eqSections = ArrayList<BiquadSection>()
  private val gate: GateStage?
  private val compressor: CompressorStage?
  private val drive: Float
  private val bitDepth: Int
  private val ring: RingModStage?
  private val chorus: ChorusStage?
  private val echo: EchoStage?
  private val reverb: ReverbStage?
  private val tremolo: TremoloStage?
  private val width: Float
  private val hiss: HissStage?
  private var outputGain: Float
  private var targetOutputGain: Float
  private var outputGainStep = 0f
  private var outputGainFrames = 0
  private val limiter: LimiterStage
  private val sanitized: AudioEffectParameters

  /** Constant look-ahead of the chain, in frames at the configured sample rate. */
  var latencyFrames: Int = 0
    private set

  init {
    val p = AudioEffectParameters.sanitize(parameters)
    sanitized = p
    spectral = SpectralStage(p)
    pitch = WsolaPitchShifter()
    vibrato = if (p.vibratoHz > 0.01f && p.vibratoDepthCents > 0.1f) VibratoStage(p.vibratoHz, p.vibratoDepthCents) else null
    if (p.highPassHz > 0f) eqSections.add(BiquadSection(BiquadKind.HIGH_PASS, p.highPassHz, 0f, 0.7071f))
    p.eqBands.forEach { band ->
      val kind = when (band.type) {
        EqBandType.PEAKING -> BiquadKind.PEAKING
        EqBandType.LOW_SHELF -> BiquadKind.LOW_SHELF
        EqBandType.HIGH_SHELF -> BiquadKind.HIGH_SHELF
        EqBandType.LOW_PASS -> BiquadKind.LOW_PASS
        EqBandType.HIGH_PASS -> BiquadKind.HIGH_PASS
        EqBandType.NOTCH -> BiquadKind.NOTCH
      }
      eqSections.add(BiquadSection(kind, band.frequencyHz, band.gainDb, band.q))
    }
    if (p.lowPassHz > 0f) eqSections.add(BiquadSection(BiquadKind.LOW_PASS, p.lowPassHz, 0f, 0.7071f))
    gate = p.gate?.let { GateStage(it) }
    compressor = p.compressor?.let { CompressorStage(it) }
    drive = p.drive
    bitDepth = p.bitDepth
    ring = if (p.ringModDepth > 0.001f && p.ringModHz > 0.5f) RingModStage(p.ringModHz, p.ringModDepth) else null
    chorus = p.chorus?.let { ChorusStage(it) }
    echo = p.echo?.let { EchoStage(it) }
    reverb = p.reverb?.let { ReverbStage(it) }
    tremolo = if (p.tremoloDepth > 0.001f && p.tremoloHz > 0.01f) TremoloStage(p.tremoloHz, p.tremoloDepth) else null
    width = p.stereoWidth
    hiss = if (p.hissDb < -0.5f) HissStage(p.hissDb) else null
    outputGain = dbToLinear(p.outputGainDb)
    targetOutputGain = outputGain
    limiter = LimiterStage(p.limiterCeilingDb)
  }

  /** True when no stage can modify the signal (the neutral configuration). */
  val isBypass: Boolean get() = sanitized == AudioEffectParameters.NEUTRAL

  /** Prepares the chain for a concrete stream format; idempotent for the same format. */
  fun prepare(sampleRate: Int, channelCount: Int) {
    val sr = sampleRate.coerceIn(8000, 192000)
    val ch = channelCount.coerceIn(1, 8)
    if (configured && sr == this.sampleRate && ch == this.channels) return
    this.sampleRate = sr
    this.channels = ch
    this.processChannels = min(ch, 2)
    spectral.prepare(sr, ch, processChannels)
    pitch.configure(sanitized.pitchSemitones, ch, sr)
    vibrato?.prepare(sr, processChannels)
    eqSections.forEach { it.design(sr) }
    gate?.prepare(sr)
    compressor?.prepare(sr)
    ring?.prepare(sr)
    chorus?.prepare(sr, processChannels)
    echo?.prepare(sr, processChannels)
    reverb?.prepare(sr, processChannels)
    tremolo?.prepare(sr)
    hiss?.prepare(sr)
    limiter.prepare(sr, processChannels)
    // The runner compensates exactly this number, so it must account for EVERY stage that delays
    // its output: the spectral STFT (analysis-window latency), the pitch shifter (one OLA grain)
    // and the limiter's look-ahead delay line. Under-declaring here shifts the rendered clip
    // against the timeline (measured 4-70 ms before this was fixed).
    latencyFrames = spectral.latencyFrames + pitch.latencyFrames + limiter.latencyFrames
    configured = true
    rebuildPassthroughDelay()
  }

  /** Processes [frames] interleaved frames in place. */
  fun process(pcm: FloatArray, frames: Int) {
    if (frames <= 0) return
    if (!configured) prepare(sampleRate, channels)
    spectral.process(pcm, frames, channels, processChannels)
    pitch.process(pcm, frames, channels, processChannels)
    vibrato?.process(pcm, frames, channels, processChannels)
    for (section in eqSections) section.process(pcm, frames, channels, processChannels)
    gate?.process(pcm, frames, channels, processChannels)
    compressor?.process(pcm, frames, channels, processChannels)
    if (drive > 1.0001f) {
      for (i in 0 until frames * channels) pcm[i] = saturate(pcm[i], drive)
    }
    // AU-10: sanitize() accepts bit depths 4..16, but the quantisation used to run only for
    // 4..15, so a "16-bit" value passed every check and then silently did nothing. 16 is the
    // FULL 16-bit range: its quantisation grid (levels = 32768) is no finer than the source's
    // own 16-bit storage, so it is an explicit, documented no-crush case — the range checks now
    // agree and no value is accepted by one and dropped by the other.
    if (bitDepth in 4..16 && bitDepth < 16) {
      val levels = (1 shl (bitDepth - 1)).toFloat()
      val inv = 1f / levels
      for (i in 0 until frames * channels) {
        val v = pcm[i]
        pcm[i] = if (v > 1f) 1f else if (v < -1f) -1f else (v * levels).toInt() * inv
      }
    }
    ring?.process(pcm, frames, channels, processChannels)
    chorus?.process(pcm, frames, channels, processChannels)
    echo?.process(pcm, frames, channels, processChannels)
    reverb?.process(pcm, frames, channels, processChannels)
    tremolo?.process(pcm, frames, channels, processChannels)
    if (abs(width - 1f) > 0.001f && processChannels >= 2) applyWidth(pcm, frames)
    hiss?.process(pcm, frames, channels, processChannels)
    if (outputGainFrames > 0) {
      for (f in 0 until frames) {
        if (outputGainFrames > 0) {
          outputGain += outputGainStep
          if (--outputGainFrames == 0) outputGain = targetOutputGain
        }
        val i = f * channels
        for (ch in 0 until channels) pcm[i + ch] *= outputGain
      }
    } else if (abs(outputGain - 1f) > 0.0005f) {
      for (i in 0 until frames * channels) pcm[i] *= outputGain
    }
    limiter.process(pcm, frames, channels, processChannels)
    delayPassthroughChannels(pcm, frames, channels)
  }

  /**
   * The stages delay only the front pair; the unprocessed surround channels must be delayed by the
   * same [latencyFrames], or the runner's uniform latency compensation would SHIFT the passthrough
   * channels against the timeline (and against the processed front pair) instead of leaving them
   * bit-exact. A pure FIFO copy keeps their samples unmodified.
   */
  private var passthroughDelay: Array<FloatArray> = arrayOf()
  private var passthroughPos = 0
  private var passthroughBuiltFor: Pair<Int, Int>? = null

  private fun rebuildPassthroughDelay() {
    val rear = channels - processChannels
    val key = channels to latencyFrames
    if (rear <= 0 || latencyFrames <= 0) {
      passthroughDelay = arrayOf()
      passthroughBuiltFor = null
      return
    }
    if (passthroughBuiltFor == key) return
    passthroughDelay = Array(rear) { FloatArray(latencyFrames) }
    passthroughPos = 0
    passthroughBuiltFor = key
  }

  private fun delayPassthroughChannels(pcm: FloatArray, frames: Int, channels: Int) {
    if (passthroughDelay.isEmpty()) return
    val rings = passthroughDelay
    var pos = passthroughPos
    val ringLen = rings[0].size
    for (f in 0 until frames) {
      for (r in rings.indices) {
        val idx = f * channels + processChannels + r
        val line = rings[r]
        val delayed = line[pos]
        line[pos] = pcm[idx]
        pcm[idx] = delayed
      }
      pos++
      if (pos >= ringLen) pos = 0
    }
    passthroughPos = pos
  }

  /** Audio-thread only. Update the live trim without resetting filter or delay state. */
  internal fun setOutputGainDb(gainDb: Float) {
    targetOutputGain = dbToLinear(gainDb.coerceIn(-24f, 24f))
    outputGainFrames = (sampleRate / 100).coerceAtLeast(1) // 10 ms in sample time
    outputGainStep = (targetOutputGain - outputGain) / outputGainFrames
  }

  fun reset() {
    outputGain = targetOutputGain
    outputGainFrames = 0
    spectral.reset()
    pitch.reset()
    vibrato?.reset()
    eqSections.forEach { it.resetState(channels) }
    gate?.reset()
    compressor?.reset()
    ring?.reset()
    chorus?.reset()
    echo?.reset()
    reverb?.reset()
    tremolo?.reset()
    hiss?.reset()
    limiter.reset()
    passthroughDelay.forEach { java.util.Arrays.fill(it, 0f) }
    passthroughPos = 0
  }

  private fun applyWidth(pcm: FloatArray, frames: Int) {
    for (f in 0 until frames) {
      val i = f * channels
      val l = pcm[i]
      val r = pcm[i + 1]
      val m = (l + r) * 0.5f
      val s = (l - r) * 0.5f * width
      pcm[i] = m + s
      pcm[i + 1] = m - s
    }
  }
}

/**
 * Runs [AudioEffectChain] over a whole interleaved clip with latency compensation.
 *
 * A chain with latency L emits its stream L frames behind the input (`out[t] == H(pcm)[t - L]`,
 * H = the ideal zero-latency processing). To cancel that, the input is fed as-is with [AudioEffectChain.latencyFrames]
 * zero frames PADDED AT THE END, and the first L frames of the chain's output are DISCARDED, so
 * `out[i] == chainOut[L + i] == H(pcm)[i]` — the result is **exactly the input length and sample 0
 * of the output is the processed sample 0 of the input**. (The previous scheme padded the zeros in
 * FRONT and read from frame 0, which double-counted the declared latency and shifted the rendered
 * clip up to ~70 ms against the timeline.) This is what makes a pitch/formant preset
 * duration-preserving and export/preview aligned.
 */
object AudioEffectChainRunner {

  const val BLOCK_FRAMES = 1024

  /**
   * Renders a whole clip: sample-aligned (out[i] is the processed input[i]), exactly the input
   * length, no input content lost — a pitch/formant preset never changes a clip's duration and
   * never shifts its neighbours on the timeline.
   */
  fun render(chain: AudioEffectChain, pcm: FloatArray, frames: Int, channels: Int, sampleRate: Int): FloatArray {
    if (frames <= 0) return FloatArray(0)
    val ch = channels.coerceAtLeast(1)
    chain.prepare(sampleRate, ch)
    if (chain.isBypass) return pcm.copyOf()
    val out = FloatArray(frames * ch)
    renderBlocks(chain, frames, ch, { false }, {}, { index -> pcm[index] }) { index, sample -> out[index] = sample }
    return out
  }

  /**
   * Render PCM16 with only a block of float workspace, not two full-size float clip buffers.
   *
   * @param onProgress `(0..1)` of this bake, reported after every processed block. The export runs
   *   this over a whole clip **before the muxer can start** (the muxer waits for the audio track), so
   *   without it a long clip spends minutes inside a stage that reports nothing at all - the "export
   *   stops at 5 %" symptom when the clip carries an Audio Effects preset.
   */
  fun renderShorts(
    parameters: AudioEffectParameters, pcm: ShortArray, channels: Int, sampleRate: Int,
    onProgress: (Float) -> Unit = {},
    isCancelled: () -> Boolean = { false }
  ): ShortArray {
    val ch = channels.coerceAtLeast(1)
    val frames = pcm.size / ch
    if (frames <= 0) return pcm.copyOf()
    val chain = AudioEffectChain(parameters)
    if (chain.isBypass) return pcm.copyOf()
    chain.prepare(sampleRate, ch)
    val out = ShortArray(pcm.size)
    renderBlocks(chain, frames, ch, isCancelled, onProgress, { index -> pcm[index] / 32768f }) { index, sample ->
      out[index] = (sample.coerceIn(-1f, 1f) * 32767f).toInt().toShort()
    }
    return out
  }

  private inline fun renderBlocks(
    chain: AudioEffectChain,
    frames: Int,
    channels: Int,
    isCancelled: () -> Boolean,
    onProgress: (Float) -> Unit,
    read: (Int) -> Float,
    write: (Int, Float) -> Unit
  ) {
    val latency = chain.latencyFrames
    val block = FloatArray(BLOCK_FRAMES * channels)
    var pos = 0L
    val totalIn = frames.toLong() + latency
    while (pos < totalIn) {
      if (isCancelled()) throw java.util.concurrent.CancellationException("Audio effect rendering cancelled")
      val n = min(BLOCK_FRAMES.toLong(), totalIn - pos).toInt()
      for (f in 0 until n) {
        val source = pos + f
        for (ch in 0 until channels) {
          block[f * channels + ch] = if (source < frames) read(source.toInt() * channels + ch) else 0f
        }
      }
      chain.process(block, n)
      // Drop the initial DSP look-ahead, then pad only enough to recover the final source frames.
      for (f in 0 until n) {
        val dest = pos + f - latency
        if (dest >= 0L && dest < frames.toLong()) {
          for (ch in 0 until channels) write(dest.toInt() * channels + ch, block[f * channels + ch])
        }
      }
      pos += n
      onProgress((pos.toFloat() / totalIn.toFloat()).coerceIn(0f, 1f))
    }
  }
}

// =============================================================================================
// Spectral stage: noise reduction + formant shift + whisper in ONE STFT pass
// =============================================================================================

/**
 * STFT processor doing up to three spectral operations per analysis frame:
 *
 *  - **noise reduction** — a per-bin adaptive noise floor (running minimum with a slow upward
 *    decay) and over-subtraction controlled by [AudioEffectParameters.noiseReduction]. It adapts to
 *    the material, so a preset needs no separate "learn the room tone" step and works on any clip.
 *  - **formant shift** — the spectral envelope (magnitude smoothed across frequency) is measured and
 *    re-applied warped by [AudioEffectParameters.formantRatio]. Harmonic positions do not move, only
 *    the envelope around them — exactly "formant without pitch".
 *  - **whisper** — the phase of each bin is partly randomised while the magnitude is kept.
 *
 * sqrt-Hann analysis × sqrt-Hann synthesis at 75 % overlap sums to 1.5 (the Hann sum), so the
 * output is normalised by that constant and the stage is gain-transparent when it does nothing.
 */
internal class SpectralStage(private val p: AudioEffectParameters) {
  private val needNoise = p.noiseReduction > 0.005f
  private val needFormant = abs(p.formantRatio - 1f) > 0.005f
  private val needWhisper = p.whisperAmount > 0.005f
  private val active = needNoise || needFormant || needWhisper

  private var frame = 1024
  private var hop = 256
  private var sampleRate = 48000
  private var channelCount = 0
  private var processChannels = 2
  private var fft: FftTransform? = null
  private var window = FloatArray(0)
  private var states = arrayOf<ChState>()
  private var rng: Int = 0x2E3F19A7.toInt()
  private var formantRatio = 1f
  private var whisper = 0f
  private var nrStrength = 0f
  private var sinceFrame = 0

  /**
   * The stage's constant latency in frames: the first analysis can only run once a whole window of
   * input exists, so the output stream runs exactly `frame - 1` frames behind the input (measured
   * empirically: emitted[f] == processedInput[f - (frame - 1)]). The 0 it used to return made the
   * runner under-compensate and shifted every spectral preset against the timeline.
   */
  val latencyFrames: Int get() = if (active) frame - 1 else 0

  private inner class ChState {
    lateinit var re: FloatArray
    lateinit var im: FloatArray
    lateinit var mag: FloatArray
    lateinit var env: FloatArray
    var noise: FloatArray = FloatArray(0)
    var noiseInit = false
    var inRing: FloatArray = FloatArray(0)
    var acc: FloatArray = FloatArray(0)
    var outRing: FloatArray = FloatArray(0)
    var outCount = 0
    var outRead = 0
    var gain: FloatArray = FloatArray(0)
    var prevGain: FloatArray = FloatArray(0)
    var magSmooth: FloatArray = FloatArray(0)
  }

  fun prepare(sampleRate: Int, channelCount: Int, processChannels: Int) {
    if (!active) return
    this.sampleRate = sampleRate
    this.channelCount = channelCount
    this.processChannels = processChannels
    formantRatio = p.formantRatio.coerceIn(0.5f, 2f)
    whisper = p.whisperAmount.coerceIn(0f, 1f)
    nrStrength = p.noiseReduction.coerceIn(0f, 1f)
    // ~21 ms analysis frame at 75 % overlap: COLA-exact and a low latency for a spectral stage.
    frame = Integer.highestOneBit((sampleRate * 0.021).toInt().coerceIn(512, 2048))
    hop = frame / 4
    fft = FftTransform(frame)
    window = FloatArray(frame) { i -> sqrt(0.5 - 0.5 * cos(2.0 * PI * i / frame)).toFloat() }
    val bins = frame / 2 + 1
    states = Array(processChannels) { ChState() }
    states.forEach { s ->
      s.re = FloatArray(frame)
      s.im = FloatArray(frame)
      s.mag = FloatArray(bins)
      s.env = FloatArray(bins)
      s.noise = FloatArray(bins)
      s.inRing = FloatArray(frame * 2)
      s.acc = FloatArray(frame)
      s.outRing = FloatArray(frame * 4)
      s.outCount = 0
      s.outRead = 0
      s.noiseInit = false
      s.gain = FloatArray(bins)
      s.prevGain = FloatArray(bins) { 1f }
      s.magSmooth = FloatArray(bins)
    }
    // A format change rebuilds every ring from scratch; the stream counters must restart with it
    // or the next process() indexes the NEW rings with the OLD write position (an
    // IndexOutOfBounds when the analysis frame shrinks, e.g. 192000 -> 48000 Hz).
    inWrite = 0
    totalIn = 0L
    sinceFrame = 0
    seeded = false
  }

  fun reset() {
    states.forEach { s ->
      java.util.Arrays.fill(s.inRing, 0f)
      java.util.Arrays.fill(s.acc, 0f)
      java.util.Arrays.fill(s.outRing, 0f)
      java.util.Arrays.fill(s.noise, 0f)
      java.util.Arrays.fill(s.prevGain, 1f)
      java.util.Arrays.fill(s.magSmooth, 0f)
      s.outCount = 0
      s.outRead = 0
      s.noiseInit = false
    }
    rng = 0x2E3F19A7.toInt()
    sinceFrame = 0
    // A reset (seek) restarts the stream: the write position and the total counter must restart
    // with it so the next analyses see exactly what a fresh chain would see.
    inWrite = 0
    totalIn = 0L
    seeded = false
  }

  fun process(pcm: FloatArray, frames: Int, channels: Int, processChannels: Int) {
    if (!active) return
    if (this.channelCount != channels || this.processChannels != processChannels) {
      prepare(sampleRate, channels, processChannels)
    }
    val n = min(processChannels, channels)
    for (f in 0 until frames) {
      for (ch in 0 until n) states[ch].inRing[inWrite] = pcm[f * channels + ch]
      inWrite++
      if (inWrite >= frame * 2) inWrite -= frame * 2
      totalIn++
      sinceFrame++
      if (sinceFrame >= hop && totalIn >= frame) {
        sinceFrame = 0
        // AU-03: the windows that would cover negative time never ran — output OLA positions
        // [0, 3*hop) received only 1-3 of their 4 window contributions, an audible fade-in at
        // the start of every noise-reduction / formant / whisper preset (preview AND export).
        // Seed those three windows once, before the first real one: the input ring is
        // zero-initialised, so input before sample 0 reads as silence — the same zero-prepend
        // SpectralNoiseReducer gets from its 3/4-filled input buffer. The seeds accumulate
        // without emitting, so stream timing and [latencyFrames] are unchanged.
        if (!seeded) {
          seeded = true
          for (ch in 0 until n) analysePreStreamWindow(states[ch], -3)
          for (ch in 0 until n) analysePreStreamWindow(states[ch], -2)
          for (ch in 0 until n) analysePreStreamWindow(states[ch], -1)
        }
        for (ch in 0 until n) analyse(states[ch])
      }
      for (ch in 0 until n) {
        val st = states[ch]
        pcm[f * channels + ch] = if (st.outCount > 0) {
          val v = st.outRing[st.outRead]
          st.outRead++
          if (st.outRead >= st.outRing.size) st.outRead = 0
          st.outCount--
          v
        } else 0f
      }
    }
  }

  private var inWrite = 0
  private var totalIn = 0L
  /** True once the negative-time seed windows of this stream have been accumulated (AU-03). */
  private var seeded = false
  /** Envelope = wide moving average of the magnitude (a cheap cepstral stand-in). */
  private fun computeEnvelope(st: ChState, bins: Int) {
    val radius = 12
    var acc = 0f
    for (k in 0 until bins) {
      acc += st.mag[k]
      if (k >= 2 * radius + 1) acc -= st.mag[k - 2 * radius - 1]
      val lo = max(0, k - radius)
      val hi = min(bins - 1, k + radius)
      st.env[k] = acc / (hi - lo + 1).coerceAtLeast(1)
    }
  }

  /**
   * Analyses the newest [frame] input samples and appends [hop] finished output samples to [st]'s
   * output ring. The analysis window is the LAST [frame] samples written into the input ring, which
   * is what makes the stage's constant latency exactly [frame] frames.
   */
  private fun analyse(st: ChState) {
    val n = frame
    val transform = fft ?: return
    var start = inWrite - n
    if (start < 0) start += n * 2
    for (i in 0 until n) {
      var idx = start + i
      if (idx >= n * 2) idx -= n * 2
      st.re[i] = st.inRing[idx] * window[i]
      st.im[i] = 0f
    }
    processSpectrum(st, n, transform)
    // sqrt-Hann analysis × sqrt-Hann synthesis = a Hann window; at 75 % overlap Hann sums to 2.
    val norm = 0.5f
    for (i in 0 until n) st.acc[i] += st.re[i] * window[i] * norm
    for (i in 0 until hop) {
      if (st.outCount < st.outRing.size) {
        st.outRing[(st.outRead + st.outCount) % st.outRing.size] = st.acc[i]
        st.outCount++
      }
    }
    System.arraycopy(st.acc, hop, st.acc, 0, n - hop)
    java.util.Arrays.fill(st.acc, n - hop, n, 0f)
  }

  /**
   * AU-03: one of the three windows that cover NEGATIVE time (input before sample 0 is silence).
   * [windowIndex] is the window's start offset in frames relative to time 0 (-3, -2 or -1 hops).
   * The window runs through the exact same spectral pipeline as [analyse], but its synthesis is
   * accumulated straight into the accumulator at its time-aligned position WITHOUT emitting — the
   * stream schedule, the emitted sample count and [latencyFrames] are untouched. It only fills in
   * the window contributions that output positions [0, 3*hop) were missing.
   */
  private fun analysePreStreamWindow(st: ChState, windowIndex: Int) {
    val n = frame
    val transform = fft ?: return
    val start = windowIndex * hop // negative: the window begins this far before time 0
    for (i in 0 until n) {
      val p = start + i
      // p < 0 is pre-stream silence; p < totalIn always holds (the seed runs at the first whole
      // analysis, totalIn >= frame > 3*hop), so the ring needs no wrap-around here.
      st.re[i] = if (p >= 0) st.inRing[p] * window[i] else 0f
      st.im[i] = 0f
    }
    processSpectrum(st, n, transform)
    val norm = 0.5f
    for (i in 0 until n) {
      val p = start + i
      if (p >= 0) st.acc[p] += st.re[i] * window[i] * norm
    }
  }

  /** Forward FFT, the spectral modifications (noise / formant / whisper) and inverse FFT. */
  private fun processSpectrum(st: ChState, n: Int, transform: FftTransform) {
    transform.forward(st.re, st.im)
    val bins = n / 2 + 1
    for (k in 0 until bins) st.mag[k] = sqrt(st.re[k] * st.re[k] + st.im[k] * st.im[k])
    // Temporal magnitude smoothing: a tone that sits BETWEEN analysis bins beats frame by frame,
    // and gains computed from the raw beating magnitude become a time-varying filter that
    // splatters broadband energy. Smoothing first makes the gain field converge to a stable
    // shape — a static shape is just an LTI filter and cannot raise the noise floor.
    if (st.noiseInit) {
      for (k in 0 until bins) st.mag[k] = 0.35f * st.mag[k] + 0.65f * st.magSmooth[k]
    }
    for (k in 0 until bins) st.magSmooth[k] = st.mag[k]
    // Envelope = wide moving average of the magnitude, needed by BOTH the noise reducer (tonality)
    // and the formant shifter (envelope warping).
    if (needNoise || needFormant) computeEnvelope(st, bins)
    if (needNoise) {
      if (!st.noiseInit) {
        for (k in 0 until bins) st.noise[k] = st.mag[k]
        st.noiseInit = true
      } else {
        for (k in 0 until bins) st.noise[k] = min(st.mag[k], st.noise[k] * 1.0006f)
      }
      val overSub = 1f + 2.4f * nrStrength
      val floorGain = dbToLinear(-4f - 20f * nrStrength)
      val preservation = p.voicePreservation.coerceIn(0f, 1f)
      // Per-bin gains first, then smooth them before applying. A tone that sits BETWEEN analysis
      // bins beats frame by frame; raw per-bin gains then oscillate and the time-varying spectrum
      // splatters broadband energy (the "noise floor" could rise above the input). Smoothing the
      // gain field across frequency and across frames keeps the subtraction, not the artifacts.
      for (k in 0 until bins) {
        val noiseAmp = st.noise[k]
        if (noiseAmp < 1e-9f) { st.gain[k] = 1f; continue }
        var g = (1f - overSub * noiseAmp / max(st.mag[k], 1e-9f)).coerceIn(floorGain, 1f)
        if (preservation > 0.001f) {
          val peakiness = st.mag[k] / max(st.env[k], 1e-6f)
          val protection = (((peakiness - 2.2f) / 5f).coerceIn(0f, 1f)) * preservation
          g = g + (1f - g) * protection
        }
        st.gain[k] = g
      }
      for (k in 0 until bins) {
        val lo = if (k > 0) st.gain[k - 1] else st.gain[k]
        val hi = if (k < bins - 1) st.gain[k + 1] else st.gain[k]
        val spectral = (lo + 2f * st.gain[k] + hi) * 0.25f
        val g = spectral * 0.4f + st.prevGain[k] * 0.6f
        st.prevGain[k] = g
        st.re[k] *= g
        st.im[k] *= g
        if (k in 1 until n / 2) { st.re[n - k] *= g; st.im[n - k] *= g }
      }
    }
    if (needFormant) {
      // Shifting the formants UP by `formantRatio` means the new envelope at frequency f equals the
      // old envelope at f / ratio: a formant formerly at F moves to F * ratio.
      val warp = formantRatio
      for (k in 0 until bins) {
        val sourceIndex = (k / warp).toInt()
        if (sourceIndex >= bins) continue
        val own = max(st.env[k], 1e-6f)
        val gain = (st.env[sourceIndex] / own).coerceIn(0.2f, 5f)
        st.re[k] *= gain
        st.im[k] *= gain
        if (k in 1 until n / 2) { st.re[n - k] *= gain; st.im[n - k] *= gain }
      }
    }
    if (needWhisper) {
      val amount = whisper
      val kept = 1f - amount
      for (k in 0 until bins) {
        val re = st.re[k]
        val im = st.im[k]
        val mag = sqrt(re * re + im * im)
        val original = atan2(im, re)
        rng = rng * 1664525 + 1013904223
        val random = ((rng ushr 8).toFloat() / 16777216f) * 2f * PI.toFloat() - PI.toFloat()
        val phase = original * kept + random * amount
        val c = mag * cos(phase)
        val sinPhase = mag * sin(phase)
        st.re[k] = c
        st.im[k] = sinPhase
        if (k in 1 until n / 2) {
          st.re[n - k] = c
          st.im[n - k] = -sinPhase
        }
      }
    }
    transform.inverse(st.re, st.im)
  }
}

// =============================================================================================
// Dynamics
// =============================================================================================

internal class GateStage(private val spec: GateSpec) {
  private var sr = 48000
  private var env = 0f
  private var gain = 0f
  private var hold = 0
  private var coefAtt = 0f
  private var coefRel = 0f
  private var open = false
  private val rangeGain = dbToLinear(spec.rangeDb)
  private val threshold = spec.thresholdDb

  fun prepare(sampleRate: Int) {
    sr = sampleRate
    coefAtt = (1.0 - exp(-1000.0 / (spec.attackMs.coerceAtLeast(0.05f) * sr))).toFloat()
    coefRel = (1.0 - exp(-1000.0 / (spec.releaseMs.coerceAtLeast(0.5f) * sr))).toFloat()
  }

  fun reset() { env = 0f; gain = 0f; hold = 0; open = false }

  fun process(pcm: FloatArray, frames: Int, channels: Int, processChannels: Int) {
    val holdFrames = (spec.holdMs * sr / 1000f).toInt()
    for (f in 0 until frames) {
      var peak = 0f
      for (ch in 0 until processChannels) {
        val a = abs(pcm[f * channels + ch])
        if (a > peak) peak = a
      }
      env += if (peak > env) coefAtt * (peak - env) else coefRel * (peak - env)
      val levelDb = linearToDb(env)
      if (levelDb > threshold) { open = true; hold = holdFrames }
      else if (hold > 0) hold--
      else if (levelDb < threshold - 3f) open = false
      val target = if (open) 1f else rangeGain
      gain += if (target > gain) coefAtt * (target - gain) else coefRel * (target - gain)
      for (ch in 0 until processChannels) pcm[f * channels + ch] *= gain
    }
  }
}

internal class CompressorStage(private val spec: CompressorSpec) {
  private var envDb = -120f
  private var coefAtt = 0f
  private var coefRel = 0f
  private val makeup = dbToLinear(spec.makeupDb)
  private val halfKnee = spec.kneeDb / 2f

  fun prepare(sampleRate: Int) {
    coefAtt = (1.0 - exp(-1000.0 / (spec.attackMs.coerceAtLeast(0.05f) * sampleRate))).toFloat()
    coefRel = (1.0 - exp(-1000.0 / (spec.releaseMs.coerceAtLeast(0.5f) * sampleRate))).toFloat()
  }

  fun reset() { envDb = -120f }

  fun process(pcm: FloatArray, frames: Int, channels: Int, processChannels: Int) {
    val ratio = spec.ratio.coerceAtLeast(1f)
    val threshold = spec.thresholdDb
    for (f in 0 until frames) {
      var peak = 0f
      for (ch in 0 until processChannels) {
        val a = abs(pcm[f * channels + ch])
        if (a > peak) peak = a
      }
      val levelDb = linearToDb(peak)
      envDb += if (levelDb > envDb) coefAtt * (levelDb - envDb) else coefRel * (levelDb - envDb)
      val x = envDb - threshold
      val y = when {
        2f * x < -spec.kneeDb -> x
        abs(x) <= halfKnee -> {
          val t = x + halfKnee
          x + (1f / ratio - 1f) * t * t / (2f * spec.kneeDb.coerceAtLeast(0.001f))
        }
        else -> x / ratio
      }
      val g = dbToLinear(y - x) * makeup
      for (ch in 0 until processChannels) pcm[f * channels + ch] *= g
    }
  }
}

/** Look-ahead brick-wall limiter: instant attack, smooth release, hard ceiling. */
internal class LimiterStage(ceilingDb: Float) {
  private val ceiling = dbToLinear(ceilingDb.coerceIn(-12f, 0f))
  private var lookahead = 1
  private var delay = arrayOf<FloatArray>()
  private var pos = 0
  private var gain = 1f
  private var releaseCoef = 0f
  private var preparedChannels = 0
  private var sampleRate = 48000

  fun prepare(sampleRate: Int, processChannels: Int) {
    this.sampleRate = sampleRate
    preparedChannels = processChannels
    lookahead = max(1, (sampleRate * 0.004).toInt())
    delay = Array(processChannels) { FloatArray(lookahead) }
    releaseCoef = (1.0 - exp(-1000.0 / (80.0 * sampleRate))).toFloat()
    pos = 0
    gain = 1f
  }

  /** Constant look-ahead delay the stage inserts; part of the chain's [AudioEffectChain.latencyFrames]. */
  val latencyFrames: Int get() = lookahead

  fun reset() {
    delay.forEach { java.util.Arrays.fill(it, 0f) }
    pos = 0
    gain = 1f
  }

  fun process(pcm: FloatArray, frames: Int, channels: Int, processChannels: Int) {
    if (preparedChannels != processChannels) prepare(sampleRate, processChannels)
    for (f in 0 until frames) {
      var peak = 0f
      for (ch in 0 until processChannels) {
        val a = abs(pcm[f * channels + ch])
        if (a > peak) peak = a
      }
      val target = if (peak > ceiling) ceiling / peak else 1f
      // Instant attack (the delay line is the look-ahead), smooth release.
      gain = if (target < gain) target else gain + (1f - gain) * releaseCoef
      if (gain > 1f) gain = 1f
      for (ch in 0 until processChannels) {
        val line = delay[ch]
        val delayed = line[pos]
        line[pos] = pcm[f * channels + ch]
        var out = delayed * gain
        if (out > ceiling) out = ceiling
        if (out < -ceiling) out = -ceiling
        pcm[f * channels + ch] = out
      }
      pos++
      if (pos >= lookahead) pos = 0
    }
  }
}

// =============================================================================================
// Space
// =============================================================================================

internal class EchoStage(private val spec: EchoSpec) {
  private var len = 1
  private var lines = arrayOf<FloatArray>()
  private var idx = 0
  private var preparedChannels = 0
  private var sampleRate = 48000
  private val feedback = spec.feedback.coerceIn(0f, 0.92f)
  private val wet = spec.wet.coerceIn(0f, 1f)

  fun prepare(sampleRate: Int, processChannels: Int) {
    this.sampleRate = sampleRate
    preparedChannels = processChannels
    len = max(1, (spec.delayMs * sampleRate / 1000f).toInt())
    lines = Array(processChannels) { FloatArray(len) }
    idx = 0
  }

  fun reset() { lines.forEach { java.util.Arrays.fill(it, 0f) }; idx = 0 }

  fun process(pcm: FloatArray, frames: Int, channels: Int, processChannels: Int) {
    if (preparedChannels != processChannels) prepare(sampleRate, processChannels)
    for (f in 0 until frames) {
      for (ch in 0 until processChannels) {
        val i = f * channels + ch
        val line = lines[ch]
        val delayed = line[idx]
        line[idx] = pcm[i] + delayed * feedback
        pcm[i] = pcm[i] * (1f - wet * 0.5f) + delayed * wet
      }
      idx++
      if (idx >= len) idx = 0
    }
  }
}

internal class ChorusStage(private val spec: ChorusSpec) {
  private var len = 1
  private var lines = arrayOf<FloatArray>()
  private var idx = 0
  private var phase = 0.0
  private var sampleRate = 48000
  private var preparedChannels = 0
  private val wet = spec.wet.coerceIn(0f, 1f)

  fun prepare(sr: Int, processChannels: Int) {
    sampleRate = sr
    preparedChannels = processChannels
    len = max(4, ((spec.delayMs + spec.depthMs * 2f) * sr / 1000f).toInt())
    lines = Array(processChannels) { FloatArray(len) }
    idx = 0
    phase = 0.0
  }

  fun reset() { lines.forEach { java.util.Arrays.fill(it, 0f) }; idx = 0; phase = 0.0 }

  fun process(pcm: FloatArray, frames: Int, channels: Int, processChannels: Int) {
    if (preparedChannels != processChannels) prepare(sampleRate, processChannels)
    val base = spec.delayMs * sampleRate / 1000f
    val depth = spec.depthMs * sampleRate / 1000f
    val step = 2.0 * PI * spec.rateHz / sampleRate
    for (f in 0 until frames) {
      val mod = sin(phase).toFloat()
      val delay = (base + depth * (0.5f + 0.5f * mod)).coerceIn(1f, (len - 2).toFloat())
      for (ch in 0 until processChannels) {
        val i = f * channels + ch
        val line = lines[ch]
        line[idx] = pcm[i]
        var read = idx - delay
        if (read < 0) read += len
        val i0 = read.toInt() % len
        val i1 = (i0 + 1) % len
        val frac = read - read.toInt()
        val delayed = line[i0] + (line[i1] - line[i0]) * frac
        pcm[i] = pcm[i] * (1f - wet) + delayed * wet
      }
      idx++
      if (idx >= len) idx = 0
      phase += step
      if (phase > 2.0 * PI) phase -= 2.0 * PI
    }
  }
}

/**
 * Freeverb-style reverb: 8 damped comb filters in parallel per channel, then 4 all-passes in series.
 * The comb tunings are the classic 44.1 kHz numbers scaled to the actual rate.
 */
internal class ReverbStage(private val spec: ReverbSpec) {
  private val combTunings = intArrayOf(1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617)
  private val allpassTunings = intArrayOf(556, 441, 341, 225)
  private var combs = arrayOf<Array<Comb>>()
  private var allpasses = arrayOf<Array<Allpass>>()
  private var preDelay = FloatArray(1)
  private var preIdx = 0
  private var preparedChannels = 0
  private var sampleRate = 48000
  private val wet = spec.wet.coerceIn(0f, 1f)
  private val dry = (1f - wet).coerceAtLeast(0.1f)

  private class Comb(size: Int, val feedback: Float, val damp: Float) {
    val buffer = FloatArray(max(2, size))
    var idx = 0
    var store = 0f
    fun process(x: Float): Float {
      val out = buffer[idx]
      store = out * (1f - damp) + store * damp
      buffer[idx] = x + store * feedback
      idx++
      if (idx >= buffer.size) idx = 0
      return out
    }
    fun reset() { java.util.Arrays.fill(buffer, 0f); idx = 0; store = 0f }
  }

  private class Allpass(size: Int) {
    val buffer = FloatArray(max(2, size))
    var idx = 0
    fun process(x: Float): Float {
      val bufOut = buffer[idx]
      val out = -x + bufOut
      buffer[idx] = x + bufOut * 0.5f
      idx++
      if (idx >= buffer.size) idx = 0
      return out
    }
    fun reset() { java.util.Arrays.fill(buffer, 0f); idx = 0 }
  }

  fun prepare(sampleRate: Int, processChannels: Int) {
    this.sampleRate = sampleRate
    this.preparedChannels = processChannels
    val scale = sampleRate / 44100.0
    val fb = spec.roomSize.coerceIn(0f, 1f) * 0.28f + 0.7f
    val damp = (spec.damping.coerceIn(0f, 1f) * 0.4f).coerceAtMost(0.95f)
    val spread = (spec.stereoSpread * 23 * scale).toInt()
    combs = Array(processChannels) { ch ->
      Array(combTunings.size) { i ->
        Comb(((combTunings[i] * scale).toInt() + if (ch == 1) spread else 0).coerceAtLeast(2), fb, damp)
      }
    }
    allpasses = Array(processChannels) { ch ->
      Array(allpassTunings.size) { i ->
        Allpass(((allpassTunings[i] * scale).toInt() + if (ch == 1) spread else 0).coerceAtLeast(2))
      }
    }
    preDelay = FloatArray(max(1, (spec.preDelayMs * sampleRate / 1000f).toInt()))
    preIdx = 0
  }

  fun reset() {
    combs.forEach { it.forEach { c -> c.reset() } }
    allpasses.forEach { it.forEach { a -> a.reset() } }
    java.util.Arrays.fill(preDelay, 0f)
    preIdx = 0
  }

  fun process(pcm: FloatArray, frames: Int, channels: Int, processChannels: Int) {
    if (preparedChannels != processChannels) prepare(sampleRate, processChannels)
    for (f in 0 until frames) {
      var input = 0f
      for (ch in 0 until processChannels) input += pcm[f * channels + ch]
      input /= processChannels
      val delayed = preDelay[preIdx]
      preDelay[preIdx] = input
      preIdx++
      if (preIdx >= preDelay.size) preIdx = 0
      for (ch in 0 until processChannels) {
        var out = 0f
        val combSet = combs[ch]
        for (c in combSet) out += c.process(delayed)
        out *= 0.125f
        for (ap in allpasses[ch]) out = ap.process(out)
        val i = f * channels + ch
        pcm[i] = pcm[i] * dry + out * wet
      }
    }
  }
}

internal class TremoloStage(private val hz: Float, private val depth: Float) {
  private var step = 2.0 * PI * hz / 48000.0
  private var target = depth.coerceIn(0f, 1f)
  private var phase = 0.0

  fun prepare(sampleRate: Int) { step = 2.0 * PI * hz / sampleRate }
  fun reset() { phase = 0.0 }

  fun process(pcm: FloatArray, frames: Int, channels: Int, processChannels: Int) {
    for (f in 0 until frames) {
      val gain = 1f - target * (0.5f + 0.5f * sin(phase).toFloat())
      for (ch in 0 until processChannels) pcm[f * channels + ch] *= gain
      phase += step
      if (phase > 2.0 * PI) phase -= 2.0 * PI
    }
  }
}

internal class RingModStage(private val hz: Float, depth: Float) {
  private var step = 2.0 * PI * hz / 48000.0
  private var phase = 0.0
  private val amount = depth.coerceIn(0f, 1f)

  fun prepare(sampleRate: Int) { step = 2.0 * PI * hz / sampleRate }
  fun reset() { phase = 0.0 }

  fun process(pcm: FloatArray, frames: Int, channels: Int, processChannels: Int) {
    for (f in 0 until frames) {
      val carrier = sin(phase).toFloat()
      val mix = 1f - amount + amount * carrier
      for (ch in 0 until processChannels) pcm[f * channels + ch] *= mix
      phase += step
      if (phase > 2.0 * PI) phase -= 2.0 * PI
    }
  }
}

/** Stationary band-limited noise bed (Vintage Radio). Deterministic: preview and export match. */
internal class HissStage(hissDb: Float) {
  private val level = dbToLinear(hissDb.coerceIn(-96f, 0f))
  private var state = 0x1234567

  // Keep the noise-filter memory across buffers as well as the RNG position. Resetting hp/lp
  // on every call made Vintage Radio depend on the Media3/export block size.
  private var hp = 0f
  private var lp = 0f

  fun prepare(@Suppress("UNUSED_PARAMETER") sampleRate: Int) = reset()

  /** Restores the exact initial RNG state: a reset chain must be indistinguishable from a fresh one. */
  fun reset() {
    state = 0x1234567
    hp = 0f
    lp = 0f
  }

  fun process(pcm: FloatArray, frames: Int, channels: Int, processChannels: Int) {
    for (f in 0 until frames) {
      state = state * 1103515245 + 12345
      val white = ((state shr 8) and 0xFFFF).toFloat() / 32768f - 1f
      hp += 0.25f * (white - hp)
      lp += 0.35f * (hp - lp)
      val band = hp - lp
      for (ch in 0 until processChannels) pcm[f * channels + ch] += band * level
    }
  }
}
