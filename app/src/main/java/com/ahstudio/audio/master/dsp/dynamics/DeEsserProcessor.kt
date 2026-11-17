package com.ahstudio.audio.master.dsp.dynamics

import com.ahstudio.audio.master.core.AudioBuffer
import com.ahstudio.audio.master.core.AudioFormat
import com.ahstudio.audio.master.core.AudioRenderContext
import com.ahstudio.audio.master.core.dbToLin
import com.ahstudio.audio.master.core.linToDb
import com.ahstudio.audio.master.dsp.AudioDspProcessor
import com.ahstudio.audio.master.dsp.eq.BiquadFilter
import com.ahstudio.audio.master.dsp.eq.BiquadType
import kotlin.math.abs
import kotlin.math.min

/** Linked stereo detector with a stateful crossover, independent of render block size. */
class DeEsserProcessor : AudioDspProcessor {
    override val name = "deesser"
    var splitFreqHz = 6000f; var thresholdDb = -30f; var reductionDb = -12f
    private val lp = BiquadFilter()
    private val env = EnvelopeFollower()
    private lateinit var low: AudioBuffer

    override fun prepare(format: AudioFormat, maxBlockFrames: Int) {
        lp.configure(BiquadType.LOW_PASS, splitFreqHz, 0f, 0.7071f)
        lp.prepare(format, maxBlockFrames)
        env.prepare(format.sampleRate, 1f, 60f)
        low = AudioBuffer(format.channels, maxBlockFrames)
    }

    override fun process(buffer: AudioBuffer, ctx: AudioRenderContext) {
        val n = ctx.frames
        for (c in 0 until buffer.channels) System.arraycopy(buffer.data[c], 0, low.data[c], 0, n)
        lp.process(low, ctx)
        for (i in 0 until n) {
            var peak = 0f
            for (c in 0 until buffer.channels) peak = maxOf(peak, abs(buffer.data[c][i] - low.data[c][i]))
            val envDb = linToDb(env.process(peak))
            val gr = if (envDb > thresholdDb) min(0f, reductionDb * ((envDb - thresholdDb) / 12f).coerceAtMost(1f)) else 0f
            val gain = dbToLin(gr)
            for (c in 0 until buffer.channels) {
                val l = low.data[c][i]
                buffer.data[c][i] = l + (buffer.data[c][i] - l) * gain
            }
        }
    }
    override fun reset() { lp.reset(); env.reset() }
    override fun setParam(key: String, value: Float) { when (key) {
        "threshold" -> thresholdDb = value; "reduction" -> reductionDb = value
    } }
}
