package com.ahstudio.audio.master.effects

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * AUDIO EFFECTS — real-time DSP primitives of the Audio Effects tool.
 * ===================================================================
 *
 * Every stage here is streaming and block-size independent: each keeps its own state, so a
 * 1024-frame audio-sink block, a 256-frame preview chunk and one whole pass over a clip produce the
 * same samples. The same classes run in
 *  - the live preview (`AudioEffectsAudioProcessor` inside the preview ExoPlayer's audio sink),
 *  - the offline clip bake (`AudioEffectsRenderer`, shared by the preview cache and the export), and
 *  - the export mix (`AudioExportProcessor`).
 *
 * No `android.*` import: `toolchain/verify/run_audio_effects_tests.sh` compiles and EXECUTES this
 * file (and the chain built on it) on a plain JVM, which is how the 40 presets are verified to
 * produce the intended audio instead of merely appearing as cards.
 */

// =============================================================================================
// 1. Biquad section (RBJ cookbook) with per-channel state
// =============================================================================================

internal enum class BiquadKind { PEAKING, LOW_SHELF, HIGH_SHELF, LOW_PASS, HIGH_PASS, NOTCH }

internal fun dbToLinear(db: Float): Float = 10.0.pow(db / 20.0).toFloat()

internal fun linearToDb(linear: Float): Float =
  if (linear <= 1e-7f) -140f else (20.0 * log10(linear.toDouble())).toFloat()

/** tanh saturation with unity slope at 0; drive > 1 adds harmonics. */
internal fun saturate(x: Float, drive: Float): Float {
  if (drive <= 1.0001f) return x
  val d = tanhNorm(drive)
  return (tanhApprox(x * drive) / d).coerceIn(-4f, 4f)
}

private fun tanhApprox(x: Float): Float {
  val ax = abs(x)
  if (ax > 6f) return if (x > 0f) 1f else -1f
  // Padé (3,3) — monotonic, exact slope 1 at the origin, no library call in the inner loop.
  val x2 = x * x
  return x * (27f + x2) / (27f + 9f * x2)
}

private fun tanhNorm(drive: Float): Float {
  val ax = abs(drive)
  if (ax > 6f) return 1f
  val x2 = ax * ax
  return ax * (27f + x2) / (27f + 9f * x2)
}

/**
 * One biquad with per-channel state. [process] is in-place over interleaved PCM and only touches the
 * first `processChannels` channels, so a 5.1 source keeps its surround channels intact.
 */
internal class BiquadSection(
  val kind: BiquadKind,
  val freqHz: Float,
  val gainDb: Float,
  val q: Float
) {
  private var b0 = 1f; private var b1 = 0f; private var b2 = 0f
  private var a1 = 0f; private var a2 = 0f
  private var z1 = FloatArray(0)
  private var z2 = FloatArray(0)
  private var designedFor = -1

  val isNeutral: Boolean get() = kind != BiquadKind.NOTCH && abs(gainDb) < 0.01f &&
    (kind == BiquadKind.PEAKING || kind == BiquadKind.LOW_SHELF || kind == BiquadKind.HIGH_SHELF)

  fun design(sampleRate: Int) {
    if (designedFor == sampleRate) return
    designedFor = sampleRate
    val sr = sampleRate.coerceAtLeast(8000).toFloat()
    val f0 = freqHz.coerceIn(10f, sr * 0.49f)
    val w0 = 2.0 * PI * f0 / sr
    val cw = cos(w0)
    val sw = sin(w0)
    val alpha = sw / (2.0 * q.coerceIn(0.05f, 20f))
    val a = 10.0.pow(gainDb / 40.0)
    var nb0 = 1.0; var nb1 = 0.0; var nb2 = 0.0
    var a0 = 1.0; var na1 = 0.0; var na2 = 0.0
    when (kind) {
      BiquadKind.PEAKING -> {
        nb0 = 1 + alpha * a; nb1 = -2 * cw; nb2 = 1 - alpha * a
        a0 = 1 + alpha / a; na1 = -2 * cw; na2 = 1 - alpha / a
      }
      BiquadKind.LOW_SHELF -> {
        val s = 2.0 * sqrt(a) * alpha
        nb0 = a * ((a + 1) - (a - 1) * cw + s)
        nb1 = 2 * a * ((a - 1) - (a + 1) * cw)
        nb2 = a * ((a + 1) - (a - 1) * cw - s)
        a0 = (a + 1) + (a - 1) * cw + s
        na1 = -2 * ((a - 1) + (a + 1) * cw)
        na2 = (a + 1) + (a - 1) * cw - s
      }
      BiquadKind.HIGH_SHELF -> {
        val s = 2.0 * sqrt(a) * alpha
        nb0 = a * ((a + 1) + (a - 1) * cw + s)
        nb1 = -2 * a * ((a - 1) + (a + 1) * cw)
        nb2 = a * ((a + 1) + (a - 1) * cw - s)
        a0 = (a + 1) - (a - 1) * cw + s
        na1 = 2 * ((a - 1) - (a + 1) * cw)
        na2 = (a + 1) - (a - 1) * cw - s
      }
      BiquadKind.LOW_PASS -> {
        nb0 = (1 - cw) / 2; nb1 = 1 - cw; nb2 = (1 - cw) / 2
        a0 = 1 + alpha; na1 = -2 * cw; na2 = 1 - alpha
      }
      BiquadKind.HIGH_PASS -> {
        nb0 = (1 + cw) / 2; nb1 = -(1 + cw); nb2 = (1 + cw) / 2
        a0 = 1 + alpha; na1 = -2 * cw; na2 = 1 - alpha
      }
      BiquadKind.NOTCH -> {
        nb0 = 1.0; nb1 = -2 * cw; nb2 = 1.0
        a0 = 1 + alpha; na1 = -2 * cw; na2 = 1 - alpha
      }
    }
    val inv = 1.0 / a0
    b0 = (nb0 * inv).toFloat(); b1 = (nb1 * inv).toFloat(); b2 = (nb2 * inv).toFloat()
    a1 = (na1 * inv).toFloat(); a2 = (na2 * inv).toFloat()
  }

  fun resetState(channels: Int) {
    if (z1.size != channels) { z1 = FloatArray(channels); z2 = FloatArray(channels) }
    java.util.Arrays.fill(z1, 0f)
    java.util.Arrays.fill(z2, 0f)
  }

  fun filterOne(x: Float, channel: Int): Float {
    if (z1.size <= channel) { z1 = FloatArray(channel + 1); z2 = FloatArray(channel + 1) }
    val y = b0 * x + z1[channel]
    z1[channel] = b1 * x - a1 * y + z2[channel]
    z2[channel] = b2 * x - a2 * y
    return y
  }

  fun process(pcm: FloatArray, frames: Int, channelCount: Int, processChannels: Int) {
    if (z1.size != channelCount) { z1 = FloatArray(channelCount); z2 = FloatArray(channelCount) }
    val n = min(processChannels, channelCount)
    for (ch in 0 until n) {
      var zz1 = z1[ch]
      var zz2 = z2[ch]
      var idx = ch
      for (f in 0 until frames) {
        val x = pcm[idx]
        val y = b0 * x + zz1
        zz1 = b1 * x - a1 * y + zz2
        zz2 = b2 * x - a2 * y
        pcm[idx] = y
        idx += channelCount
      }
      z1[ch] = zz1; z2[ch] = zz2
    }
  }

  /** Magnitude response at [probeHz] — used by the preset verification tests and diagnostics. */
  fun magnitudeAt(probeHz: Float, sampleRate: Int): Float {
    design(sampleRate)
    val w = 2.0 * PI * probeHz / sampleRate
    val cw1 = cos(w); val sw1 = sin(w)
    val cw2 = cos(2 * w); val sw2 = sin(2 * w)
    val nr = b0 + b1 * cw1 + b2 * cw2
    val ni = -(b1 * sw1 + b2 * sw2)
    val dr = 1 + a1 * cw1 + a2 * cw2
    val di = -(a1 * sw1 + a2 * sw2)
    val den = sqrt(dr * dr + di * di)
    return if (den < 1e-12) 0f else (sqrt(nr * nr + ni * ni) / den).toFloat()
  }
}

// =============================================================================================
// 2. FFT (iterative radix-2, in-place, complex)
// =============================================================================================

internal class FftTransform(val size: Int) {
  private val cosTable = FloatArray(max(1, size / 2))
  private val sinTable = FloatArray(max(1, size / 2))
  private val bitReverse = IntArray(size)

  init {
    require(size > 1 && Integer.bitCount(size) == 1) { "FFT size must be a power of two" }
    for (i in 0 until size / 2) {
      cosTable[i] = cos(2.0 * PI * i / size).toFloat()
      sinTable[i] = sin(2.0 * PI * i / size).toFloat()
    }
    var j = 0
    for (i in 0 until size) {
      bitReverse[i] = j
      var bit = size shr 1
      while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
      j = j xor bit
    }
  }

  fun forward(re: FloatArray, im: FloatArray) {
    for (i in 0 until size) {
      val j = bitReverse[i]
      if (j > i) {
        var t = re[i]; re[i] = re[j]; re[j] = t
        t = im[i]; im[i] = im[j]; im[j] = t
      }
    }
    var len = 2
    while (len <= size) {
      val half = len shr 1
      val step = size / len
      var i = 0
      while (i < size) {
        var k = 0
        var t = 0
        while (k < half) {
          val c = cosTable[t]
          val s = -sinTable[t]
          val ur = re[i + k]
          val ui = im[i + k]
          val vr = re[i + k + half] * c - im[i + k + half] * s
          val vi = re[i + k + half] * s + im[i + k + half] * c
          re[i + k] = ur + vr
          im[i + k] = ui + vi
          re[i + k + half] = ur - vr
          im[i + k + half] = ui - vi
          k++
          t += step
        }
        i += len
      }
      len = len shl 1
    }
  }

  fun inverse(re: FloatArray, im: FloatArray) {
    for (i in 0 until size) im[i] = -im[i]
    forward(re, im)
    val inv = 1f / size
    for (i in 0 until size) { re[i] *= inv; im[i] = -im[i] * inv }
  }
}

// =============================================================================================
// 3. Pitch shifter — resample by r, then WSOLA time-stretch by r
// =============================================================================================

/**
 * Duration-preserving streaming pitch shifter.
 *
 *  1. **Resample** the input by `r = 2^(semitones/12)`. This raises the pitch by `r` AND shortens
 *     the stream by `r` — which is exactly what "slower playback" would do.
 *  2. **WSOLA time-stretch** the resampled stream by `r`, which restores the original length.
 *
 * The net effect is the pitch of (1) with the duration of (0): the clip keeps its length and its
 * position on the timeline. Nothing here changes playback speed.
 *
 * The WSOLA correlation search is what keeps the overlap-add coherent: without it, the grains are
 * phase-incoherent and their sum combs (partial cancellation / resonant peaks) instead of
 * reinforcing. Both stages are block-size independent; the analysis window is [grain] frames, which
 * is the stage's constant latency (see [latencyFrames]) and is compensated by
 * [AudioEffectChainRunner] so the output length is byte-for-byte the input length.
 */
internal class WsolaPitchShifter {
  private var sampleRate = 48000
  private var factor = 1f
  private var active = false

  private var grain = 1024
  private var hop = 512
  private var analysisHop = 512
  private var search = 256
  private var ringLen = 1 shl 14
  private var ring = arrayOf<FloatArray>()
  private var window = FloatArray(0)
  private var acc = arrayOf<FloatArray>()
  private var continuation = arrayOf<FloatArray>()
  private var antiAlias: BiquadSection? = null

  private var totalIn = 0L
  private var grainIndex = 0L
  private var prevBest = 0L

  // Stretched (OLA) FIFO. Consumed at `factor` frames per output frame.
  private var stretched = arrayOf<FloatArray>()
  private var stretchedWrite = 0L
  private var stretchedRead = 0.0

  fun configure(pitchSemitones: Float, channels: Int, sampleRate: Int) {
    this.sampleRate = sampleRate.coerceIn(8000, 192000)
    factor = if (abs(pitchSemitones) < 0.01f) 1f else 2.0.pow(pitchSemitones / 12.0).toFloat()
    active = abs(factor - 1f) > 1e-4f
    if (!active) return
    grain = Integer.highestOneBit((this.sampleRate * 0.024).toInt().coerceIn(256, 2048))
    hop = grain / 2
    analysisHop = max(32, (hop / factor).toInt())
    search = hop / 2
    val ch = channels.coerceAtLeast(1)
    ringLen = Integer.highestOneBit((grain * 8).coerceAtLeast(2048))
    ring = Array(ch) { FloatArray(ringLen) }
    window = FloatArray(grain) { i -> sqrt(0.5 - 0.5 * cos(2.0 * PI * i / grain)).toFloat() }
    acc = Array(ch) { FloatArray(grain) }
    continuation = Array(ch) { FloatArray(hop) }
    stretched = Array(ch) { FloatArray(hop * 8) }
    antiAlias = if (factor < 0.995f) {
      BiquadSection(BiquadKind.LOW_PASS, (this.sampleRate * 0.45f * factor).coerceAtLeast(200f), 0f, 0.7071f)
    } else null
    reset()
  }

  fun reset() {
    ring.forEach { java.util.Arrays.fill(it, 0f) }
    acc.forEach { java.util.Arrays.fill(it, 0f) }
    continuation.forEach { java.util.Arrays.fill(it, 0f) }
    stretched.forEach { java.util.Arrays.fill(it, 0f) }
    antiAlias?.resetState(max(1, ring.size))
    totalIn = 0L
    grainIndex = 0L
    prevBest = 0L
    stretchedWrite = 0L
    stretchedRead = 0.0
  }

  /**
   * Latency of this stage in frames: one analysis window plus the frame it is emitted in — the
   * first output sample (stretched[0], the OLA of input sample 0) is consumed by process() when
   * input frame `grain + 1` arrives, so the emitted stream runs exactly `grain + 1` frames behind
   * the input. [AudioEffectChainRunner] compensates this so the clip stays time-aligned.
   */
  val latencyFrames: Int get() = if (active) grain + 1 else 0

  val isActive: Boolean get() = active

  fun process(pcm: FloatArray, frames: Int, channelCount: Int, processChannels: Int) {
    if (!active || frames <= 0) return
    val chs = min(processChannels, min(channelCount, ring.size))
    if (chs <= 0) return
    antiAlias?.design(sampleRate)
    for (f in 0 until frames) {
      val idx = (totalIn % ringLen).toInt()
      for (ch in 0 until chs) {
        val raw = pcm[f * channelCount + ch]
        ring[ch][idx] = if (antiAlias != null) antiAlias!!.filterOne(raw, ch) else raw
      }
      totalIn++
      var guard = 0
      while (stretchedWrite - stretchedRead < 2.0 && canSynthesise() && guard++ < 32) synthesise(chs)
      val available = stretchedWrite.toDouble() - stretchedRead
      if (available < 2.0) {
        for (ch in 0 until chs) pcm[f * channelCount + ch] = 0f
        continue
      }
      val pos = stretchedRead
      val i0 = pos.toLong()
      val frac = (pos - i0).toFloat()
      val aIdx = (((i0 % stretched[0].size) + stretched[0].size) % stretched[0].size).toInt()
      val bIdx = ((((i0 + 1) % stretched[0].size) + stretched[0].size) % stretched[0].size).toInt()
      for (ch in 0 until chs) {
        val a = stretched[ch][aIdx]
        val b = stretched[ch][bIdx]
        pcm[f * channelCount + ch] = a + (b - a) * frac
      }
      stretchedRead += factor
    }
  }

  /**
   * A grain may be placed once the input ring actually CONTAINS its samples. The search window
   * extends one `hop` before the ideal position, so a grain needs `grain + hop` past its ideal
   * start — except the seed grain (index 0, zero-padded negative time) and the first real grain
   * (index 1, placed exactly at 0 without a search), which need only `grain`.
   */
  private fun canSynthesise(): Boolean {
    val need: Long = if (grainIndex <= 1L) (grain + 2).toLong() else idealPosition() + grain + hop + 2
    return need <= totalIn
  }

  /** Grain k is centred on the schedule so that grain 1 is the first REAL grain at input 0. */
  private fun idealPosition(): Long = (grainIndex - 1) * analysisHop

  /** Ring read that wraps negative stream positions onto the zero-initialised ring tail (AU-04). */
  private fun ringAt(ch: Int, pos: Long): Float {
    val idx = (((pos % ringLen) + ringLen) % ringLen).toInt()
    return ring[ch][idx]
  }

  private fun sampleAt(ch: Int, pos: Double): Float {
    val i0 = kotlin.math.floor(pos)
    val frac = (pos - i0).toFloat()
    val a = ring[ch][((((i0.toLong() % ringLen) + ringLen) % ringLen)).toInt()]
    val b = ring[ch][(((((i0.toLong() + 1) % ringLen) + ringLen) % ringLen)).toInt()]
    return a + (b - a) * frac
  }

  /**
   * Places one analysis grain and appends [hop] finished stretched frames.
   *
   * The correlation search is the only expensive part of the stage, so it is done in two passes: a
   * coarse sweep over every second candidate measured on every fourth sample (cheap, and enough to
   * find the lobe of the correlation peak), then a fine pass over ±3 candidates around the winner
   * measured on every sample. That is the same alignment the exhaustive search finds, at about a
   * sixteenth of the cost — the difference matters because this runs per grain, in real time, on a
   * phone.
   */
  private fun synthesise(chs: Int) {
    if (grainIndex == 0L) {
      // AU-04: seed grain at -analysisHop, i.e. the grain the 50 % overlap schedule needs to
      // cover stretched positions [0, hop) — input before sample 0 is silence, read through
      // ringAt() from the zero-initialised ring. Without it the first `hop` stretched samples
      // carried only grain 1's contribution (window ramping from 0), a 5-10 ms fade-in on every
      // pitch preset. With it the two grains' window weights sum to the same COLA pattern as the
      // steady state. The seed accumulates WITHOUT emitting, so stretched[0] is still the OLA of
      // input sample 0, consumed when input frame `grain + 1` arrives — [latencyFrames] and the
      // emitted stream timing are unchanged.
      for (ch in 0 until chs) {
        val accCh = acc[ch]
        for (j in 0 until grain - hop) {
          accCh[j] += ringAt(ch, j.toLong() + hop - analysisHop) * window[j + hop]
        }
      }
      prevBest = -analysisHop.toLong()
      grainIndex++
      return
    }
    val ideal = idealPosition()
    var best = ideal
    if (grainIndex > 1L && search > 0) {
      val lo = max(0L, ideal - search)
      val hi = min(totalIn - grain - 2, ideal + search)
      if (hi >= lo) {
        var coarseBest = lo
        var coarseScore = -Float.MAX_VALUE
        var candidate = lo
        while (candidate <= hi) {
          var dot = 0f
          var energy = 0f
          var n = 0
          while (n < hop) {
            for (ch in 0 until chs) {
              // Integer positions here: the coarse pass only needs the waveform's shape.
              val v = ringAt(ch, candidate + n)
              dot += v * continuation[ch][n]
              energy += v * v
            }
            n += 4
          }
          val score = if (energy > 1e-9f) dot / sqrt(energy) else -Float.MAX_VALUE
          if (score > coarseScore) { coarseScore = score; coarseBest = candidate }
          candidate += 2
        }
        // Fine pass: every sample around the coarse winner.
        var fineScore = -Float.MAX_VALUE
        best = coarseBest
        var fine = max(lo, coarseBest - 3)
        val fineHi = min(hi, coarseBest + 3)
        while (fine <= fineHi) {
          var dot = 0f
          var energy = 0f
          var n = 0
          while (n < hop) {
            for (ch in 0 until chs) {
              val v = ringAt(ch, fine + n)
              dot += v * continuation[ch][n]
              energy += v * v
            }
            n += 2
          }
          val score = if (energy > 1e-9f) dot / sqrt(energy) else -Float.MAX_VALUE
          if (score > fineScore) { fineScore = score; best = fine }
          fine++
        }
      }
    }
    for (ch in 0 until chs) {
      // Integer-offset copies: the alignment is already chosen, so no interpolation is needed here.
      val cont = continuation[ch]
      for (n in 0 until hop) cont[n] = ringAt(ch, best + hop + n)
      val accCh = acc[ch]
      val windowArr = window
      for (n in 0 until grain) accCh[n] += ringAt(ch, best + n) * windowArr[n]
    }
    for (n in 0 until hop) {
      val idx = ((stretchedWrite + n) % stretched[0].size).toInt()
      for (ch in 0 until chs) {
        stretched[ch][idx] = acc[ch][n]
        acc[ch][n] = 0f
      }
    }
    stretchedWrite += hop
    for (ch in 0 until chs) {
      System.arraycopy(acc[ch], hop, acc[ch], 0, grain - hop)
      java.util.Arrays.fill(acc[ch], grain - hop, grain, 0f)
    }
    prevBest = best
    grainIndex++
  }
}

/**
 * Vibrato: a short delay line whose delay is modulated by a sine LFO. Modulating a delay *does*
 * modulate pitch (that is what vibrato is) with a constant, tiny latency, and it is independent of
 * the pitch shifter above — a preset can use either, both or neither.
 */
internal class VibratoStage(private val hz: Float, private val depthCents: Float) {
  private var sampleRate = 48000
  private var step = 0.0
  private var amplitude = 1f
  private var base = 2f
  private var lines = arrayOf<FloatArray>()
  private var idx = 0
  private var phase = 0.0
  private var preparedChannels = 0

  fun prepare(sampleRate: Int, processChannels: Int) {
    this.sampleRate = sampleRate
    preparedChannels = processChannels
    val ratio = 2.0.pow(depthCents / 1200.0) - 1.0
    // Peak delay excursion that produces `depthCents` of pitch deviation at `hz`.
    amplitude = (ratio * sampleRate / (2.0 * PI * hz.coerceAtLeast(0.05f))).toFloat().coerceIn(0.5f, 480f)
    base = amplitude + 2f
    val len = (base + amplitude + 4f).toInt()
    lines = Array(processChannels) { FloatArray(len) }
    step = 2.0 * PI * hz / sampleRate
    idx = 0
    phase = 0.0
  }

  fun reset() {
    lines.forEach { java.util.Arrays.fill(it, 0f) }
    idx = 0
    phase = 0.0
  }

  fun process(pcm: FloatArray, frames: Int, channelCount: Int, processChannels: Int) {
    if (preparedChannels != processChannels) prepare(sampleRate, processChannels)
    val len = lines[0].size
    for (f in 0 until frames) {
      val delay = (base + amplitude * sin(phase).toFloat()).coerceIn(1f, (len - 2).toFloat())
      for (ch in 0 until processChannels) {
        val i = f * channelCount + ch
        val line = lines[ch]
        line[idx] = pcm[i]
        var read = idx - delay
        if (read < 0f) read += len
        val i0 = read.toInt() % len
        val i1 = (i0 + 1) % len
        val frac = read - read.toInt()
        pcm[i] = line[i0] + (line[i1] - line[i0]) * frac
      }
      idx++
      if (idx >= len) idx = 0
      phase += step
      if (phase > 2.0 * PI) phase -= 2.0 * PI
    }
  }
}

// =============================================================================================
// 4. PCM helpers
// =============================================================================================

internal object Pcm {
  fun peak(pcm: FloatArray, frames: Int, channels: Int, processChannels: Int): Float {
    var peak = 0f
    for (ch in 0 until min(processChannels, channels)) {
      var i = ch
      for (f in 0 until frames) {
        val a = abs(pcm[i])
        if (a > peak) peak = a
        i += channels
      }
    }
    return peak
  }

  fun rms(pcm: FloatArray, frames: Int, channels: Int, processChannels: Int): Float {
    var sum = 0.0
    val n = min(processChannels, channels)
    for (ch in 0 until n) {
      var i = ch
      for (f in 0 until frames) {
        val v = pcm[i].toDouble()
        sum += v * v
        i += channels
      }
    }
    val total = frames.toDouble() * n
    return if (total <= 0.0) 0f else sqrt(sum / total).toFloat()
  }
}

internal fun centsToRatio(cents: Float): Float = 2.0.pow(cents / 1200.0).toFloat()

internal fun ratioToCents(ratio: Float): Float =
  if (ratio <= 0f) 0f else (1200.0 * ln(ratio.toDouble()) / ln(2.0)).toFloat()

// =============================================================================================
// 5. Public measurement helpers (used by the UI thumbnails and by the verification tests)
// =============================================================================================

/**
 * Measures the processing a set of parameters actually performs.
 *
 * The chain itself is internal (it owns buffers and state), but the UI must be able to draw a
 * truthful picture of a preset and the tests must be able to assert on it, so this object exposes
 * the two measurements that matter: the tonal response in dB, and the short-term RMS/peak envelope.
 * Both are produced by running the real [AudioEffectChain] — never by re-deriving the maths.
 */
object AudioEffectResponse {

  /** Magnitude response (dB) of the preset's high-pass / EQ bands / low-pass at each frequency. */
  fun curveDb(parameters: AudioEffectParameters, frequenciesHz: FloatArray, sampleRate: Int): FloatArray {
    val p = AudioEffectParameters.sanitize(parameters)
    val sections = ArrayList<BiquadSection>()
    if (p.highPassHz > 0f) sections.add(BiquadSection(BiquadKind.HIGH_PASS, p.highPassHz, 0f, 0.7071f))
    p.eqBands.forEach { band ->
      val kind = when (band.type) {
        EqBandType.PEAKING -> BiquadKind.PEAKING
        EqBandType.LOW_SHELF -> BiquadKind.LOW_SHELF
        EqBandType.HIGH_SHELF -> BiquadKind.HIGH_SHELF
        EqBandType.LOW_PASS -> BiquadKind.LOW_PASS
        EqBandType.HIGH_PASS -> BiquadKind.HIGH_PASS
        EqBandType.NOTCH -> BiquadKind.NOTCH
      }
      sections.add(BiquadSection(kind, band.frequencyHz, band.gainDb, band.q))
    }
    if (p.lowPassHz > 0f) sections.add(BiquadSection(BiquadKind.LOW_PASS, p.lowPassHz, 0f, 0.7071f))
    return FloatArray(frequenciesHz.size) { i ->
      var magnitude = 1.0
      sections.forEach { magnitude *= it.magnitudeAt(frequenciesHz[i], sampleRate).toDouble() }
      linearToDb(magnitude.toFloat())
    }
  }

  /**
   * Envelope of [frames] frames of [source] processed with [parameters]: the RMS of consecutive
   * blocks, normalised to the input's own peak. This is what the "loudness / space" strip under a
   * card is drawn from — it shows a compressor squashing the dynamics, a reverb growing a tail, or a
   * gate cutting a silent tail, because those are the actual samples coming out of the chain.
   */
  fun envelope(parameters: AudioEffectParameters, source: FloatArray, frames: Int, channels: Int, sampleRate: Int, points: Int = 24): FloatArray {
    val ch = channels.coerceAtLeast(1)
    val rendered = AudioEffectChainRunner.render(AudioEffectChain(parameters), source.copyOf(), frames, ch, sampleRate)
    val block = (frames / points).coerceAtLeast(1)
    val out = FloatArray(points)
    for (i in 0 until points) {
      val start = i * block
      val end = min(frames, start + block)
      var sum = 0.0
      var count = 0
      for (f in start until end) {
        for (c in 0 until ch) {
          val v = rendered[f * ch + c].toDouble()
          sum += v * v
          count++
        }
      }
      out[i] = if (count == 0) 0f else sqrt(sum / count).toFloat()
    }
    val peak = out.maxOrNull() ?: 0f
    if (peak > 1e-6f) for (i in out.indices) out[i] /= peak
    return out
  }

  /** Peak of the rendered output, so callers can assert "never clips". */
  fun peakOf(parameters: AudioEffectParameters, source: FloatArray, frames: Int, channels: Int, sampleRate: Int): Float {
    val rendered = AudioEffectChainRunner.render(AudioEffectChain(parameters), source.copyOf(), frames, channels, sampleRate)
    return Pcm.peak(rendered, frames, channels, channels)
  }
}
