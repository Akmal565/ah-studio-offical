package com.ahstudio.audio.master.effects

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveAudioEffectChainTest {
  @Test fun allFortyPresetsChangePcmAndMatchTheAlignedOfflineSignal() {
    for ((rate, channels) in listOf(16000 to 1, 44100 to 2, 48000 to 2)) {
      val frames = rate / 3
      val pcm = ShortArray(frames * channels) { i ->
        val t = (i / channels).toDouble() / rate
        val level = 0.25 + 0.75 * (0.5 + 0.5 * sin(2 * PI * 8 * t))
        (9000 * level * (sin(2 * PI * (110 + i % channels * 11) * t) +
          0.35 * sin(2 * PI * 871 * t) + 0.2 * sin(2 * PI * 3700 * t))).toInt().toShort()
      }
      for (preset in AudioEffectCatalog.ALL) {
        val latency = AudioEffectChain(preset.parameters).also { it.prepare(rate, channels) }.latencyFrames
        val live = LiveAudioEffectChain(rate, channels, preset.parameters)
        val aligned = ShortArray(pcm.size)
        var pos = 0
        while (pos < frames + latency) {
          val count = minOf(317, frames + latency - pos)
          val block = FloatArray(count * channels) { i -> pcm.getOrNull(pos * channels + i)?.div(32768f) ?: 0f }
          live.process(block, count)
          for (i in block.indices) {
            val out = (pos - latency) * channels + i
            if (out in aligned.indices) aligned[out] = (block[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
          }
          pos += count
        }
        val offline = AudioEffectChainRunner.renderShorts(preset.parameters, pcm, channels, rate)
        assertEquals(pcm.size, offline.size)
        val deltaFromSource = rmsDifference(pcm, offline)
        assertTrue("${preset.id} at $rate/$channels was effectively dry (RMS $deltaFromSource PCM units)", deltaFromSource > 14.0)
        val deltaFromLive = rmsDifference(aligned, offline)
        assertTrue("${preset.id} at $rate/$channels live/export DSP mismatch $deltaFromLive", deltaFromLive < 2.0)
        assertTrue("${preset.id} clipped in test fixture", offline.none { abs(it.toInt()) >= 32767 })
      }
    }
  }

  @Test fun gainGestureRampsAndKeepsTheAlreadyBufferedEcho() {
    val parameters = AudioEffectParameters(presetId = "echo-test", echo = EchoSpec(100f, 0.3f, 0.8f))
    val live = LiveAudioEffectChain(48000, 1, parameters)
    val first = FloatArray(2400).apply { fill(0.14f, 0, 240) }
    live.process(first, first.size)
    live.update(parameters.copy(outputGainDb = -6f))
    val after = FloatArray(5000)
    live.process(after, after.size)
    assertTrue("gain change discarded the existing delay history", after.any { abs(it) > 0.03f })

    val steady = AudioEffectParameters(presetId = "gain-test")
    val gainLive = LiveAudioEffectChain(48000, 1, steady)
    gainLive.process(FloatArray(1000) { 0.1f }, 1000)
    gainLive.update(steady.copy(outputGainDb = -12f))
    val ramp = FloatArray(1200) { 0.1f }
    gainLive.process(ramp, ramp.size)
    assertEquals(0.1f, ramp.first(), 0.002f)
    assertEquals(0.0251f, ramp.last(), 0.001f)
    assertTrue(ramp.zipWithNextLargestStep() < 0.002f)
  }

  @Test fun rapidPresetSwitchWarmsTheNewChainAndResetDropsTheOldTail() {
    val mono = LiveAudioEffectChain(48000, 1, AudioEffectParameters.NEUTRAL)
    val pitch = AudioEffectCatalog.find("cv_deep_monster")!!.parameters
    mono.update(pitch)
    val next = FloatArray(128) { 0.15f }
    mono.process(next, next.size)
    assertTrue("cold WSOLA dropped the audible source", next.all { it == 0.15f })
    repeat(140) { i ->
      mono.update(AudioEffectCatalog.ALL[i % AudioEffectCatalog.ALL.size].parameters)
      val block = FloatArray(317) { j -> (0.65 * sin((i * 317 + j) * 0.07)).toFloat() }
      mono.process(block, block.size)
      assertTrue(block.all { it.isFinite() && abs(it) <= 1.0001f })
    }
    mono.reset(AudioEffectParameters.NEUTRAL)
    assertTrue(mono.isBypass)
    val afterSeek = FloatArray(1024)
    mono.process(afterSeek, afterSeek.size)
    assertTrue(afterSeek.all { it == 0f })
  }

  @Test fun malformedNestedValuesAreBoundedBeforeDspAllocates() {
    val corrupt = AudioEffectParameters(presetId = "unsafe-state", outputGainDb = Float.NaN,
      echo = EchoSpec(Float.MAX_VALUE, Float.NaN, 4f), reverb = ReverbSpec(preDelayMs = Float.POSITIVE_INFINITY),
      compressor = CompressorSpec(thresholdDb = Float.NaN, ratio = -3f))
    val safe = AudioEffectParameters.sanitize(corrupt)
    assertEquals(0f, safe.outputGainDb, 0f)
    assertEquals(2000f, safe.echo!!.delayMs, 0f)
    assertEquals(250f, safe.reverb!!.preDelayMs, 0f)
    assertEquals(1f, safe.compressor!!.ratio, 0f)
    val samples = FloatArray(4096) { 0.1f }
    LiveAudioEffectChain(48000, 1, corrupt).process(samples, samples.size)
    assertTrue(samples.all { it.isFinite() })
  }

  @Test fun cancellationInterruptsTheStatefulOfflineDspBetweenBlocks() {
    val fx = AudioEffectCatalog.find("cv_deep_monster")!!.parameters
    var blocks = 0
    val result = runCatching { AudioEffectChainRunner.renderShorts(fx, ShortArray(48000), 1, 48000) { ++blocks > 2 } }
    assertTrue(result.exceptionOrNull() is java.util.concurrent.CancellationException)
    assertEquals(3, blocks)
  }

  private fun rmsDifference(a: ShortArray, b: ShortArray): Double = sqrt(a.indices.sumOf { i ->
    val d = (a[i] - b[i]).toDouble()
    d * d
  } / a.size)

  private fun FloatArray.zipWithNextLargestStep(): Float = (1 until size).maxOf { abs(this[it] - this[it - 1]) }
}
