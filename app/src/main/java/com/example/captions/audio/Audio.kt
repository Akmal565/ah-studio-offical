package com.ahstudio.captions.audio

import com.ahstudio.captions.core.time.TimelineUs
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class AudioChunk(
    val samples: FloatArray,
    val startMicros: Long,
    val sampleRateHz: Int,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as AudioChunk
        return startMicros == other.startMicros &&
            sampleRateHz == other.sampleRateHz &&
            samples.contentEquals(other.samples)
    }

    override fun hashCode(): Int =
        31 * (31 * startMicros.hashCode() + sampleRateHz.hashCode()) + samples.contentHashCode()
}

data class AudioInfo(
    val hasAudioTrack: Boolean,
    val durationUs: Long,
    val sampleRateHint: Int? = null,
    /** Container audio codec, e.g. `audio/mp4a-latm` (AAC), surfaced in diagnostics/error reports. */
    val mimeType: String? = null,
    /** Source channel count from the container track, when the extractor probed it. */
    val channelCount: Int? = null,
)

class LinearResampler(private val sourceRate: Int, private val targetRate: Int) {
    fun process(samples: FloatArray): FloatArray {
        if (sourceRate <= 0 || targetRate <= 0 || sourceRate == targetRate || samples.isEmpty()) return samples
        val ratio = sourceRate.toDouble() / targetRate.toDouble()
        val outLen = (samples.size / ratio).toInt()
        if (outLen <= 0) return FloatArray(0)
        val out = FloatArray(outLen)
        for (i in 0 until outLen) {
            val srcPos = i * ratio
            val idx = srcPos.toInt()
            val frac = (srcPos - idx).toFloat()
            val s0 = samples.getOrElse(idx) { samples.last() }
            val s1 = samples.getOrElse(idx + 1) { s0 }
            out[i] = s0 + (s1 - s0) * frac
        }
        return out
    }
}

/**
 * Stateful streaming linear resampler that preserves exact fractional sample phase across
 * arbitrary MediaCodec output buffers (eliminating boundary discontinuities and 48kHz->16kHz drift).
 */
class StreamingLinearResampler(sourceRate: Int, private val targetRate: Int) {
    private var curSourceRate: Int = sourceRate.coerceAtLeast(1)
    private var phase: Double = 0.0
    private var hasPrev: Boolean = false
    private var prevSample: Float = 0f

    fun updateSourceRate(newSourceRate: Int) {
        if (newSourceRate > 0 && newSourceRate != curSourceRate) {
            curSourceRate = newSourceRate
            phase = 0.0
        }
    }

    /**
     * Resample one streaming block while retaining fractional phase and boundary context.
     * Call [updateSourceRate] before this when the decoder reports a format change.
     */
    fun process(input: FloatArray): FloatArray {
        if (input.isEmpty()) return FloatArray(0)
        val estimated = if (curSourceRate == targetRate) input.size else
            ((input.size.toLong() * targetRate) / curSourceRate).toInt() + 2
        var out = FloatArray(estimated.coerceAtLeast(1))
        var count = 0
        push(input) { sample ->
            if (count == out.size) out = out.copyOf(out.size * 2)
            out[count++] = sample
        }
        return if (count == out.size) out else out.copyOf(count)
    }

    fun push(input: FloatArray, inputLen: Int = input.size, outSink: (Float) -> Unit) {
        if (inputLen <= 0) return
        if (curSourceRate == targetRate) {
            for (i in 0 until inputLen) outSink(input[i])
            prevSample = input[inputLen - 1]
            hasPrev = true
            return
        }
        val step = curSourceRate.toDouble() / targetRate.toDouble()
        if (!hasPrev) {
            prevSample = input[0]
            hasPrev = true
            phase = 0.0
        }
        // Index -1 corresponds to `prevSample`, 0..inputLen-1 correspond to `input`.
        while (phase < (inputLen - 1).toDouble()) {
            val idx = kotlin.math.floor(phase).toInt()
            val frac = (phase - idx).toFloat()
            val s0 = if (idx < 0) prevSample else input[idx]
            val s1 = input[(idx + 1).coerceIn(0, inputLen - 1)]
            outSink(s0 + (s1 - s0) * frac)
            phase += step
        }
        phase -= inputLen.toDouble()
        prevSample = input[inputLen - 1]
    }
}

class AudioPreprocessor(
    private val highPassHz: Float = 80f,
    private val normalizePeak: Boolean = true,
    /**
     * Upper bound for the peak-normalization gain. 8.0 (legacy) exists so very quiet mic audio
     * crosses the EnergyVad floor; feeding THAT boosted waveform to Whisper is harmful: whisper.cpp
     * applies its own log-mel conditioning and works best on natural-level audio, and an 8x boost
     * lifts the noise floor between words into VAD-positive territory. The recognition feed uses a
     * gentle 2.0 cap (natural level, never clips: peak stays <= 0.96 by construction).
     */
    private val maxGain: Float = 8.0f,
) {
    private var prevX = 0f
    private var prevY = 0f

    fun process(chunk: AudioChunk): AudioChunk {
        val s = chunk.samples
        if (s.isEmpty()) return chunk
        val rc = 1.0f / (2.0f * Math.PI.toFloat() * highPassHz)
        val dt = 1.0f / chunk.sampleRateHz
        val alpha = rc / (rc + dt)

        val out = FloatArray(s.size)
        var sum = 0f
        for (i in s.indices) sum += s[i]
        val dc = sum / s.size

        var maxVal = 0f
        for (i in s.indices) {
            val x = s[i] - dc
            val y = alpha * (prevY + x - prevX)
            prevX = x
            prevY = y
            out[i] = y
            maxVal = maxOf(maxVal, abs(y))
        }

        if (normalizePeak && maxVal > 1e-5f) {
            // Cap raised 5.0 -> 8.0 so quiet mic recordings still cross the VAD energy floor
            // after peak normalisation (speech RMS must reach 0.008 to count as a speech frame).
            // [maxGain] bounds the boost: the Whisper feed runs with a 2.0 cap (natural level).
            val gain = minOf(0.96f / maxVal, maxGain)
            for (i in out.indices) out[i] *= gain
        }
        return chunk.copy(samples = out)
    }
}

data class SpeechRegion(val startMicros: Long, val endMicros: Long)
data class SilenceRegion(val start: TimelineUs, val end: TimelineUs)

/** Measurable properties of the actually decoded PCM, used to validate audio before inference. */
data class AudioQualityReport(
    val totalSamples: Long,
    val durationUs: Long,
    val sampleRateHz: Int,
    /** Max absolute sample value in [-1, 1]; 0f for an empty buffer. */
    val peak: Float,
    /** Root-mean-square of the samples; 0f for an empty buffer. */
    val rms: Float,
    /** True when the peak never rises above [AudioQualityValidator.SILENCE_PEAK_THRESHOLD]. */
    val isSilent: Boolean,
)

object AudioQualityValidator {

    /** ~-60 dBFS: codec dither noise stays below this, real recording noise floors do not. */
    const val SILENCE_PEAK_THRESHOLD = 1e-3f

    fun analyze(samples: FloatArray, sampleRateHz: Int): AudioQualityReport {
        if (samples.isEmpty() || sampleRateHz <= 0) {
            return AudioQualityReport(0L, 0L, sampleRateHz, 0f, 0f, true)
        }
        var peak = 0f
        var sumSquares = 0.0
        for (v in samples) {
            val a = if (v < 0f) -v else v
            if (a > peak) peak = a
            sumSquares += v.toDouble() * v.toDouble()
        }
        val rms = kotlin.math.sqrt(sumSquares / samples.size).toFloat()
        return AudioQualityReport(
            totalSamples = samples.size.toLong(),
            durationUs = (samples.size.toLong() * 1_000_000L) / sampleRateHz,
            sampleRateHz = sampleRateHz,
            peak = peak,
            rms = rms,
            isSilent = peak < SILENCE_PEAK_THRESHOLD,
        )
    }
}

/**
 * Single-pass peak/RMS accumulator for streaming PCM chunks (one object per decode pass,
 * O(1) memory), so a 30-minute clip can be validated without buffering the whole waveform.
 */
class AudioLevelAccumulator(private val sampleRateHz: Int) {
    var totalSamples: Long = 0L
        private set
    var peak: Float = 0f
        private set
    private var sumSquares = 0.0

    fun add(samples: FloatArray) {
        if (samples.isEmpty()) return
        for (v in samples) {
            val a = if (v < 0f) -v else v
            if (a > peak) peak = a
            sumSquares += v.toDouble() * v.toDouble()
        }
        totalSamples += samples.size
    }

    fun report(): AudioQualityReport {
        val rms = if (totalSamples > 0L) kotlin.math.sqrt(sumSquares / totalSamples).toFloat() else 0f
        return AudioQualityReport(
            totalSamples = totalSamples,
            durationUs = (totalSamples * 1_000_000L) / sampleRateHz.coerceAtLeast(1),
            sampleRateHz = sampleRateHz,
            peak = peak,
            rms = rms,
            isSilent = totalSamples > 0L && peak < AudioQualityValidator.SILENCE_PEAK_THRESHOLD,
        )
    }
}

class EnergyVad(
    private val frameDurationMs: Int = 30,
    private val energyThreshold: Float = 0.008f,
) {
    fun analyze(samples: FloatArray, sampleRate: Int): List<SpeechRegion> {
        val frameSize = sampleRate * frameDurationMs / 1000
        if (frameSize <= 0 || samples.size < frameSize) return emptyList()
        val out = ArrayList<SpeechRegion>()
        var inSpeech = false
        var speechStart = 0L

        for (i in 0..samples.size - frameSize step frameSize) {
            var energy = 0f
            for (j in 0 until frameSize) {
                val v = samples[i + j]
                energy += v * v
            }
            energy = sqrt(energy / frameSize)
            val timeUs = (i.toLong() * 1_000_000L) / sampleRate

            if (energy >= energyThreshold) {
                if (!inSpeech) {
                    inSpeech = true
                    speechStart = timeUs
                }
            } else {
                if (inSpeech) {
                    inSpeech = false
                    out += SpeechRegion(speechStart, timeUs)
                }
            }
        }
        if (inSpeech) {
            out += SpeechRegion(speechStart, (samples.size.toLong() * 1_000_000L) / sampleRate)
        }
        return out
    }

    companion object {
        fun merge(regions: List<SpeechRegion>, maxGapUs: Long = 300_000L): List<SpeechRegion> {
            if (regions.isEmpty()) return emptyList()
            val sorted = regions.sortedBy { it.startMicros }
            val merged = ArrayList<SpeechRegion>()
            var cur = sorted[0]
            for (i in 1 until sorted.size) {
                val next = sorted[i]
                if (next.startMicros - cur.endMicros <= maxGapUs) {
                    cur = SpeechRegion(cur.startMicros, maxOf(cur.endMicros, next.endMicros))
                } else {
                    merged += cur
                    cur = next
                }
            }
            merged += cur
            return merged
        }
    }
}

object SilenceAnalyzer {
    fun silences(
        speechRegions: List<SpeechRegion>,
        mediaDurationUs: Long,
        minSilenceUs: Long = 200_000L,
    ): List<SilenceRegion> {
        if (mediaDurationUs <= 0) return emptyList()
        val silences = ArrayList<SilenceRegion>()
        val sorted = speechRegions.sortedBy { it.startMicros }
        var cursor = 0L
        for (r in sorted) {
            if (r.startMicros - cursor >= minSilenceUs) {
                silences += SilenceRegion(TimelineUs(cursor), TimelineUs(r.startMicros))
            }
            cursor = maxOf(cursor, r.endMicros)
        }
        if (mediaDurationUs - cursor >= minSilenceUs) {
            silences += SilenceRegion(TimelineUs(cursor), TimelineUs(mediaDurationUs))
        }
        return silences
    }
}
