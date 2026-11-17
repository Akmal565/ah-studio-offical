package com.ahstudio.audio.master

import com.ahstudio.audio.master.core.AudioBuffer
import com.ahstudio.audio.master.core.AudioFormat
import com.ahstudio.audio.master.core.AudioRenderContext
import com.ahstudio.audio.master.core.PcmWaveform
import com.ahstudio.audio.master.dsp.AudioDspProcessor
import com.ahstudio.audio.master.dsp.dynamics.CompressorProcessor
import com.ahstudio.audio.master.dsp.dynamics.DeEsserProcessor
import com.ahstudio.audio.master.dsp.eq.EqualizerBand
import com.ahstudio.audio.master.dsp.eq.ParametricEqualizer
import com.ahstudio.audio.master.dsp.noise.NoiseReductionConfig
import com.ahstudio.audio.master.dsp.noise.SpectralNoiseReducer
import com.ahstudio.audio.master.dsp.transform.WsolaTimeStretcher
import com.ahstudio.audio.master.dsp.transform.PitchShifter
import com.ahstudio.audio.master.metering.LoudnessMeter
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class MasterDspTest {
    private val format = AudioFormat(48000, 2)
    private fun signal(freq: Double, frames: Int = 16000) = Array(2) { ch ->
        FloatArray(frames) { i -> (0.5 * sin(2 * PI * freq * i / format.sampleRate + ch * 0.2)).toFloat() }
    }
    private fun run(p: AudioDspProcessor, input: Array<FloatArray>, block: Int, latency: Int = 0): Array<FloatArray> {
        p.prepare(format, block)
        val output = Array(2) { FloatArray(input[0].size) }
        var pos = 0
        while (pos < input[0].size + latency) {
            val n = minOf(block, input[0].size + latency - pos)
            val buf = AudioBuffer(2, block)
            for (c in 0..1) for (i in 0 until n) if (pos + i < input[c].size) buf.data[c][i] = input[c][pos + i]
            p.process(buf, AudioRenderContext(format, pos.toDouble() / format.sampleRate, n))
            for (c in 0..1) for (i in 0 until n) {
                val index = pos + i - latency
                if (index in output[c].indices) output[c][index] = buf.data[c][i]
            }
            pos += n
        }
        return output
    }
    private fun energy(data: FloatArray) = data.map { it * it }.average()

    @Test fun eqAndCompressorAffectSamples() {
        val input = signal(1000.0)
        val eq = run(ParametricEqualizer(listOf(EqualizerBand(frequencyHz = 1000f, gainDb = 9f))), input, 512)
        assertTrue(energy(eq[0]) > energy(input[0]) * 3)
        val comp = CompressorProcessor().apply { thresholdDb = -30f; ratio = 8f; attackMs = 1f }
        assertTrue(energy(run(comp, input, 512)[0]) < energy(input[0]) * 0.2)
    }

    @Test fun deEsserIsBlockIndependentAndActuallyReducesSibilance() {
        val input = signal(9000.0)
        fun processor() = DeEsserProcessor().apply { thresholdDb = -45f; reductionDb = -18f }
        val a = run(processor(), input, 127)
        val b = run(processor(), input, 1024)
        assertTrue(energy(a[0]) < energy(input[0]) * 0.5)
        for (c in 0..1) for (i in input[c].indices) assertEquals(a[c][i], b[c][i], 1e-5f)
    }

    @Test fun noiseReducerUnityStrengthPreservesAlignmentAndStereo() {
        val input = signal(500.0)
        val nr = SpectralNoiseReducer(FloatArray(1025) { 10f }, NoiseReductionConfig(strength = 0f))
        val out = run(nr, input, 333, nr.latencySamples)
        for (c in 0..1) for (i in input[c].indices) assertTrue("channel $c sample $i", abs(input[c][i] - out[c][i]) < 0.002f)
    }

    @Test fun noiseReductionAttenuatesProfiledNoise() {
        val input = signal(500.0)
        val profile = com.ahstudio.audio.master.dsp.noise.NoiseProfileAnalyzer.analyze(input, 2, format.sampleRate)
        val nr = SpectralNoiseReducer(profile, NoiseReductionConfig(strength = 0.8f, voicePreservation = false))
        val out = run(nr, input, 512, nr.latencySamples)
        assertTrue(energy(out[0]) < energy(input[0]) * 0.5)
    }

    @Test fun antiphaseStereoStillProducesNoiseProfile() {
        val mono = signal(500.0)[0]
        val stereo = arrayOf(mono, FloatArray(mono.size) { -mono[it] })
        val profile = com.ahstudio.audio.master.dsp.noise.NoiseProfileAnalyzer.analyze(stereo, 2, format.sampleRate)
        assertTrue(profile.maxOrNull()!! > 1f)
    }

    @Test fun pitchShiftAndSlowTempoKeepAnAudibleTail() {
        val input = signal(440.0, 48000)
        val stretched = WsolaTimeStretcher.stretch(input, 2, 2f, format.sampleRate)
        assertTrue(energy(stretched[0].takeLast(512).toFloatArray()) > 0.01)
        val shifted = PitchShifter.shift(input, 2, 12f, format.sampleRate)
        assertEquals(input[0].size, shifted[0].size)
        assertTrue(energy(shifted[0].takeLast(512).toFloatArray()) > 0.01)
        val crossings = (1 until shifted[0].size).count { shifted[0][it - 1] < 0 && shifted[0][it] >= 0 }
        assertTrue("Octave shift should approach 880 Hz, got $crossings crossings", crossings in 850..910)
    }

    @Test fun shortClipTempoDoesNotTurnItsTailIntoSilence() {
        val input = signal(440.0, 1000)
        val out = WsolaTimeStretcher.stretch(input, 2, 2f, format.sampleRate)
        assertTrue(energy(out[0].takeLast(128).toFloatArray()) > 0.01)
    }

    @Test fun loudnessSumsStereoChannelPowers() {
        fun loudness(channels: Int): Double {
            val meter = LoudnessMeter().apply { configure(48000, channels) }
            val input = AudioBuffer(channels, 48000)
            for (c in 0 until channels) for (i in 0 until 48000) {
                input.data[c][i] = (0.1 * sin(2 * PI * 1000 * i / 48000)).toFloat()
            }
            meter.process(input, 48000)
            return meter.integratedLufs()
        }
        assertTrue(abs(loudness(2) - loudness(1) - 3.0103) < 0.05)
    }

    @Test fun waveformUsesRealSamplesAcrossTheEntireClip() {
        val input = arrayOf(FloatArray(1000), FloatArray(1000))
        input[1][750] = 0.8f
        val waveform = PcmWaveform.peaks(input, 10)
        assertEquals(0.8f, waveform[7], 0.00001f)
        assertEquals(0f, waveform[0], 0.00001f)
        assertEquals(0f, waveform[9], 0.00001f)
    }

    @Test fun tempoChangesDuration() {
        val input = signal(440.0)
        assertEquals(input[0].size / 2, WsolaTimeStretcher.stretch(input, 2, 0.5f, format.sampleRate)[0].size)
        assertEquals(input[0].size * 2, WsolaTimeStretcher.stretch(input, 2, 2f, format.sampleRate)[0].size)
    }
}
