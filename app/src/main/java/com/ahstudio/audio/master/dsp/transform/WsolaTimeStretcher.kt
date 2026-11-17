package com.ahstudio.audio.master.dsp.transform

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ceil
import kotlin.math.sqrt
import kotlin.math.max
import kotlin.math.pow

object WsolaTimeStretcher {
    fun stretch(input: Array<FloatArray>, channels: Int, stretch: Float, sampleRate: Int, checkCancelled: (() -> Unit)? = null): Array<FloatArray> {
        val inLen = input[0].size
        if (inLen == 0 || abs(stretch - 1f) < 1e-3f) return input
        val st = stretch.coerceIn(0.25f, 4f)
        require(inLen >= 128) { "Clip is too short for tempo or pitch processing" }
        // About 43 ms at the source rate, and short enough to find an overlap on short clips.
        val windowLimit = minOf(2048, (sampleRate * 0.043).toInt(), inLen / 2).coerceAtLeast(64)
        val n = Integer.highestOneBit(windowLimit); val hop = n / 2; val overlap = hop
        val maxDelta = minOf((0.006 * sampleRate).toInt(), hop / 2)
        val outLen = max(1, (inLen * st).toInt())
        val out = Array(channels) { FloatArray(outLen + n) }
        val weights = FloatArray(outLen + n)
        val win = FloatArray(n) { i -> (0.5 - 0.5 * cos(2.0 * PI * i / (n - 1))).toFloat() }
        // A silent left channel is common in recordings: use the loudest channel for alignment.
        val referenceChannel = (0 until channels).maxByOrNull { ch ->
            var energy = 0.0
            for (i in 0 until inLen step 16) energy += input[ch][i].toDouble() * input[ch][i]
            energy
        } ?: 0
        var synth = 0; var first = true
        while (synth < outLen) {
            checkCancelled?.invoke()
            val nominal = (synth / st).toInt().coerceIn(0, inLen - n)
            var delta = 0
            if (!first) {
                var best = -Double.MAX_VALUE
                var referenceEnergy = 0.0
                for (i in 0 until overlap step 4) {
                    val v = out[referenceChannel][synth + i].toDouble(); referenceEnergy += v * v
                }
                if (referenceEnergy > 1e-12) {
                    // Normalized correlation avoids preferring a louder, poorly matched section.
                    for (d in -maxDelta..maxDelta step 4) {
                        val p = nominal + d
                        if (p < 0 || p + n > inLen) continue
                        var dot = 0.0; var candidateEnergy = 0.0
                        for (i in 0 until overlap step 4) {
                            val v = input[referenceChannel][p + i].toDouble()
                            dot += out[referenceChannel][synth + i] * v; candidateEnergy += v * v
                        }
                        if (candidateEnergy <= 1e-12) continue
                        val score = dot / sqrt(referenceEnergy * candidateEnergy)
                        if (score > best) { best = score; delta = d }
                    }
                }
            }
            first = false
            for (i in 0 until n) {
                if (nominal + delta + i in 0 until inLen) weights[synth + i] += win[i]
            }
            for (ch in 0 until channels) {
                val src = input[ch]; val dst = out[ch]
                for (i in 0 until n) {
                    val p = nominal + delta + i
                    val s = if (p in 0 until inLen) src[p] else 0f
                    dst[synth + i] += s * win[i]
                }
            }
            synth += hop
        }
        return Array(channels) { ch ->
            FloatArray(outLen) { i ->
                if (weights[i] > 1e-6f) out[ch][i] / weights[i]
                else if (i == 0) input[ch][0] else 0f
            }
        }
    }
}

object AudioClipResampler {
    fun resample(input: Array<FloatArray>, channels: Int, step: Double): Array<FloatArray> {
        val inLen = input[0].size
        if (inLen < 2 || abs(step - 1.0) < 1e-9) return input
        require(step.isFinite() && step > 0.0) { "Invalid resampling step" }
        val outLen = max(1, ceil(inLen / step).toInt())
        val out = Array(channels) { FloatArray(outLen) }
        var pos = 0.0
        for (i in 0 until outLen) {
            val i0 = pos.toInt().coerceAtMost(inLen - 1); val frac = (pos - i0).toFloat().coerceIn(0f, 1f)
            val i1 = minOf(i0 + 1, inLen - 1)
            for (ch in 0 until channels) {
                val a = input[ch][i0]; val b = input[ch][i1]
                out[ch][i] = a + (b - a) * frac
            }
            pos += step
        }
        return out
    }
    fun resampleRate(input: Array<FloatArray>, channels: Int, inRate: Int, outRate: Int): Array<FloatArray> =
        resample(input, channels, inRate.toDouble() / outRate)
}

object PitchShifter {
    fun shift(input: Array<FloatArray>, channels: Int, semitones: Float, sampleRate: Int, checkCancelled: (() -> Unit)? = null): Array<FloatArray> {
        if (abs(semitones) < 0.01f) return input
        val targetLen = input[0].size
        val ratio = 2.0.pow(semitones / 12.0).toFloat()
        val stretched = WsolaTimeStretcher.stretch(input, channels, ratio, sampleRate, checkCancelled)
        val resampled = AudioClipResampler.resample(stretched, channels, ratio.toDouble())
        return Array(channels) { ch ->
            val src = resampled[ch]
            if (src.size == targetLen) src else src.copyOf(targetLen)
        }
    }
}

object ReverseAudio {
    fun reverse(input: Array<FloatArray>): Array<FloatArray> =
        Array(input.size) { ch -> input[ch].reversedArray() }
}
