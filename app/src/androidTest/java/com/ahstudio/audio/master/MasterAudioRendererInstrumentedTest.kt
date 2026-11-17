package com.ahstudio.audio.master

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ahstudio.audio.master.decoder.WavPcmReader
import com.ahstudio.audio.master.integration.MasterAudioRenderer
import com.ahstudio.audio.master.integration.MasterAudioSettings
import com.ahstudio.audio.master.recording.WavWriter
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises real MediaExtractor/MediaCodec -> DSP -> WAV on a device. */
@RunWith(AndroidJUnit4::class)
class MasterAudioRendererInstrumentedTest {
    @Test fun realWavTrimEqTempoAndWaveform() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val source = File.createTempFile("master_source_", ".wav", context.cacheDir)
        val output = File.createTempFile("master_output_", ".wav", context.cacheDir)
        try {
            val sampleRate = 48000
            val samples = FloatArray(sampleRate * 2 * 2) { i ->
                (0.2 * sin(2 * PI * 1000 * (i / 2) / sampleRate)).toFloat()
            }
            val writer = WavWriter(source, sampleRate, 2, floatPcm = false)
            try { writer.write(samples, sampleRate * 2) } finally { writer.close() }
            val settings = MasterAudioSettings(eqEnabled = true, tempo = 2f,
                eqBands = MasterAudioSettings().eqBands.map {
                    if (it.frequencyHz == 1000f) it.copy(gainDb = 9f) else it
                })
            val result = MasterAudioRenderer(context).render(source.absolutePath, settings, output, 300, 1300)
            assertTrue("trimmed 1s at 2x should be 0.5s: ${result.durationMs}", abs(result.durationMs - 500) <= 2)
            assertTrue("EQ should boost the 1 kHz test tone", result.after.rmsDb > result.before.rmsDb + 4f)
            assertTrue(result.waveform.any { it > 0.2f })
            val pcm = WavPcmReader().read(output)
            assertEquals(2, pcm.channels)
            assertTrue(abs(pcm.data[0].size - sampleRate / 2) < 100)
        } finally {
            source.delete(); output.delete()
        }
    }
}
