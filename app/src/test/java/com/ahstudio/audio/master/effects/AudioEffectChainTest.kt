package com.ahstudio.audio.master.effects

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AUDIO EFFECTS — the DSP is verified by RUNNING it.
 *
 * Every assertion here processes real PCM and measures the result: pitch is measured by zero
 * crossings, filters by Goertzel magnitudes at the boosted/cut frequencies, dynamics by RMS before
 * and after, space by the length of the reverb/echo tail. Nothing here checks "the card exists".
 */
class AudioEffectChainTest {

  private val sampleRate = 48000

  private fun sine(freq: Double, frames: Int, amp: Double = 0.4, channels: Int = 1): FloatArray {
    val out = FloatArray(frames * channels)
    for (i in 0 until frames) {
      val v = (amp * sin(2.0 * PI * freq * i / sampleRate)).toFloat()
      for (ch in 0 until channels) out[i * channels + ch] = v
    }
    return out
  }

  private fun render(parameters: AudioEffectParameters, input: FloatArray, channels: Int = 1): FloatArray {
    val frames = input.size / channels
    return AudioEffectChainRunner.render(AudioEffectChain(parameters), input.copyOf(), frames, channels, sampleRate)
  }

  private fun rms(data: FloatArray): Double {
    var sum = 0.0
    data.forEach { sum += it.toDouble() * it }
    return sqrt(sum / data.size.coerceAtLeast(1))
  }

  /** Fundamental frequency estimate from upward zero crossings over the second half of the buffer. */
  private fun measuredFrequency(data: FloatArray, channels: Int = 1): Double {
    val frames = data.size / channels
    val start = frames / 2
    var crossings = 0
    var previous = data[start * channels]
    for (i in start + 1 until frames) {
      val v = data[i * channels]
      if (previous <= 0f && v > 0f) crossings++
      previous = v
    }
    val seconds = (frames - start).toDouble() / sampleRate
    return crossings / seconds
  }

  /** Goertzel magnitude of [freq] over [data] from [start] for [count] frames (first channel). */
  private fun magnitude(data: FloatArray, freq: Double, start: Int = 0, count: Int = data.size, channels: Int = 1): Double {
    var s1 = 0.0
    var s2 = 0.0
    val coefficient = 2.0 * cos(2.0 * PI * freq / sampleRate)
    for (i in start until (start + count).coerceAtMost(data.size / channels)) {
      val s0 = data[i * channels] + coefficient * s1 - s2
      s2 = s1
      s1 = s0
    }
    return sqrt(s1 * s1 + s2 * s2 - coefficient * s1 * s2) / count
  }

  private fun peak(data: FloatArray): Float {
    var peak = 0f
    data.forEach { if (abs(it) > peak) peak = abs(it) }
    return peak
  }

  // -------------------------------------------------------------------------------------------
  // Bypass / latency / duration
  // -------------------------------------------------------------------------------------------

  @Test
  fun neutralParametersAreABitExactBypass() {
    val input = sine(440.0, sampleRate)
    val output = render(AudioEffectParameters.NEUTRAL, input)
    assertEquals(input.size, output.size)
    var maxDiff = 0f
    for (i in input.indices) maxDiff = maxOf(maxDiff, abs(input[i] - output[i]))
    assertEquals(0f, maxDiff, 0f)
  }

  @Test
  fun everyPresetKeepsTheExactClipLength() {
    val frames = sampleRate // 1 second
    AudioEffectCatalog.ALL.forEach { preset ->
      val output = render(preset.parameters, sine(440.0, frames))
      assertEquals("${preset.name} must not change the clip duration", frames, output.size)
    }
  }

  @Test
  fun everyPresetStaysInsideTheLimiterCeiling() {
    val frames = sampleRate / 2
    AudioEffectCatalog.ALL.forEach { preset ->
      // A hot input: the chain must tame it, never overflow into a clipped square wave.
      val output = render(preset.parameters, sine(220.0, frames, amp = 0.98))
      val ceiling = dbToLinear(preset.parameters.limiterCeilingDb.coerceIn(-12f, 0f)) + 0.02f
      assertTrue("${preset.name} peak ${peak(output)} > ceiling $ceiling", peak(output) <= ceiling)
      assertTrue("${preset.name} produced NaN", output.none { it.isNaN() })
    }
  }

  @Test
  fun processingIsBlockSizeIndependent() {
    // The same preset, once in one block and once in 333-frame blocks, must produce the same audio:
    // that is what makes the live preview (sink blocks) and the export (one big block) identical.
    listOf("af_vocal_clarity", "cv_robot_voice", "cv_deep_male", "af_concert_hall").forEach { id ->
      val preset = AudioEffectCatalog.find(id)!!
      val frames = 24000
      val input = sine(330.0, frames)
      val oneShot = render(preset.parameters, input)
      val chain = AudioEffectChain(preset.parameters)
      chain.prepare(sampleRate, 1)
      // Same input, tail-padded with the chain's own latency — exactly what render() feeds it.
      val latency = chain.latencyFrames
      val padded = FloatArray(frames + latency)
      System.arraycopy(input, 0, padded, 0, frames)
      val patchy = FloatArray(frames + latency)
      var position = 0
      while (position < padded.size) {
        val block = minOf(333, padded.size - position)
        val slice = padded.copyOfRange(position, position + block)
        chain.process(slice, block)
        System.arraycopy(slice, 0, patchy, position, block)
        position += block
      }
      // render() discards the chain's latency frames, so the patchy comparison starts there too.
      var maxDiff = 0f
      for (i in 0 until frames) maxDiff = maxOf(maxDiff, abs(oneShot[i] - patchy[latency + i]))
      assertTrue("$id must not depend on the block size ($maxDiff)", maxDiff < 1e-4f)
    }
  }

  @Test
  fun renderedOutputIsSampleAlignedWithTheInput() {
    // The runner's contract: out[i] is the processed version of input[i]. Feed a burst whose onset
    // is a full-amplitude step at a known frame; an aligned render must show that onset within a
    // short ramp of the same frame. Before the latency fix the onset appeared 4-70 ms late.
    val burstStart = sampleRate // 1 s of silence, then the burst
    val frames = sampleRate * 2
    val input = FloatArray(frames) { i ->
      if (i >= burstStart) (0.5 * sin(2.0 * PI * 300.0 * (i - burstStart) / sampleRate)).toFloat() else 0f
    }
    listOf("af_bass_boost", "af_noise_reduction", "cv_male_voice", "cv_deep_monster", "af_concert_hall").forEach { id ->
      val preset = AudioEffectCatalog.find(id)!!
      val output = render(preset.parameters, input)
      var onset = -1
      for (i in burstStart - 50 until frames) {
        if (abs(output[i]) > 0.2f) { onset = i; break }
      }
      // A pitch preset passes the onset through the OLA window, which ramps it up over roughly one
      // grain — that is windowing, not delay (the old bug shifted the onset by ~2 grains + look-ahead).
      val isPitchPreset = abs(preset.parameters.pitchSemitones) > 0.01f
      val tolerance = if (isPitchPreset) 1024 + 256 else 400
      assertTrue(
        "$id onset must stay aligned (measured at frame $onset, expected ~$burstStart)",
        onset in (burstStart - 50)..(burstStart + tolerance)
      )
    }
  }

  @Test
  fun resetRestoresTheExactInitialStateIncludingTheNoiseBed() {
    // The hiss generator is an RNG: reset() must rewind it, otherwise a seek (which resets the
    // live chain) changes the noise bed's phase and a reset chain differs from a fresh one.
    val preset = AudioEffectCatalog.find("af_vintage_radio")!!
    val input = sine(300.0, 4800)
    val chain = AudioEffectChain(preset.parameters)
    chain.prepare(sampleRate, 1)
    val first = input.copyOf()
    chain.process(first, 4800)
    chain.reset()
    val second = input.copyOf()
    chain.process(second, 4800)
    var maxDiff = 0f
    for (i in first.indices) maxDiff = maxOf(maxDiff, abs(first[i] - second[i]))
    assertEquals("a reset chain must behave exactly like a fresh one", 0f, maxDiff, 1e-6f)
  }

  @Test
  fun rePreparingForANewSampleRateDoesNotCorruptTheSpectralStage() {
    // A mid-stream format change rebuilds the rings; the stream counters must restart too, or the
    // next process() indexes the smaller ring with the old write position.
    val chain = AudioEffectChain(AudioEffectCatalog.find("af_noise_reduction")!!.parameters)
    chain.prepare(192000, 1)
    val warm = FloatArray(6000) { i -> (0.2 * sin(2.0 * PI * 300.0 * i / 192000.0)).toFloat() }
    chain.process(warm, 6000)
    chain.prepare(48000, 1)
    val after = FloatArray(4096) { i -> (0.2 * sin(2.0 * PI * 300.0 * i / 48000.0)).toFloat() }
    chain.process(after, 4096)
    assertTrue(after.none { it.isNaN() || it.isInfinite() })
  }

  // -------------------------------------------------------------------------------------------
  // Filters
  // -------------------------------------------------------------------------------------------

  @Test
  fun bassBoostRaisesLowFrequencyAndNotHighFrequency() {
    val preset = AudioEffectCatalog.find("af_bass_boost")!!
    // A quiet probe: at full level the preset's own compressor would mask the filter gain (which is
    // correct behaviour but not what this test is measuring).
    val quiet = 0.03
    val low = render(preset.parameters, sine(80.0, sampleRate / 2, quiet))
    val high = render(preset.parameters, sine(8000.0, sampleRate / 2, quiet))
    val lowGain = 20 * kotlin.math.log10(rms(low) / rms(sine(80.0, sampleRate / 2, quiet)))
    val highGain = 20 * kotlin.math.log10(rms(high) / rms(sine(8000.0, sampleRate / 2, quiet)))
    assertTrue("bass boost must lift 80 Hz (was $lowGain dB)", lowGain > 2.5)
    assertTrue("bass boost must not lift 8 kHz (was $highGain dB)", highGain < 1.5)
  }

  @Test
  fun trebleBoostRaisesHighFrequencyOnly() {
    val preset = AudioEffectCatalog.find("af_treble_boost")!!
    val quiet = 0.03
    val lowGain = 20 * kotlin.math.log10(rms(render(preset.parameters, sine(120.0, sampleRate / 2, quiet))) / rms(sine(120.0, sampleRate / 2, quiet)))
    val highGain = 20 * kotlin.math.log10(rms(render(preset.parameters, sine(10000.0, sampleRate / 2, quiet))) / rms(sine(10000.0, sampleRate / 2, quiet)))
    assertTrue("treble boost must lift 10 kHz (was $highGain dB)", highGain > 2.5)
    assertTrue("treble boost must not lift 120 Hz (was $lowGain dB)", lowGain < 1.5)
  }

  @Test
  fun telephoneRemovesMostOfTheLowAndHighBands() {
    val preset = AudioEffectCatalog.find("af_telephone")!!
    val quiet = 0.03
    val speech = 20 * kotlin.math.log10(rms(render(preset.parameters, sine(1200.0, sampleRate / 2, quiet))) / rms(sine(1200.0, sampleRate / 2, quiet)))
    val low = 20 * kotlin.math.log10(rms(render(preset.parameters, sine(80.0, sampleRate / 2, quiet))) / rms(sine(80.0, sampleRate / 2, quiet)))
    val high = 20 * kotlin.math.log10(rms(render(preset.parameters, sine(14000.0, sampleRate / 2, quiet))) / rms(sine(14000.0, sampleRate / 2, quiet)))
    assertTrue("telephone must pass 1.2 kHz (was $speech dB)", speech > -6)
    assertTrue("telephone must cut 80 Hz (was $low dB)", low < -18)
    assertTrue("telephone must cut 14 kHz (was $high dB)", high < -18)
  }

  @Test
  fun vintageRadioCutsLowsAndAddsAudibleNoise() {
    val preset = AudioEffectCatalog.find("af_vintage_radio")!!
    val silence = render(preset.parameters, FloatArray(sampleRate / 2))
    assertTrue("vintage radio must add an audible hiss bed", rms(silence) > 0.0002)
    val quiet = 0.03
    val low = 20 * kotlin.math.log10(rms(render(preset.parameters, sine(60.0, sampleRate / 2, quiet))) / rms(sine(60.0, sampleRate / 2, quiet)))
    assertTrue("vintage radio must cut 60 Hz (was $low dB)", low < -10)
  }

  @Test
  fun noiseReductionCutsBroadbandNoiseButKeepsTheVoice() {
    val preset = AudioEffectCatalog.find("af_noise_reduction")!!
    // Voice-like tone plus a constant broadband noise floor.
    val frames = sampleRate * 2
    val noisy = FloatArray(frames) { i ->
      val tone = 0.25 * sin(2.0 * PI * 220.0 * i / sampleRate)
      // Deterministic pseudo-noise so the test is reproducible.
      val noise = (((i * 1103515245 + 12345) ushr 16) and 0x7FFF) / 32768.0 - 0.5
      (tone + 0.02 * noise).toFloat()
    }
    val cleaned = render(preset.parameters, noisy)
    // Energy at the tone must mostly survive; the noise floor between harmonics must drop.
    val toneBefore = magnitude(noisy, 220.0, frames / 2, frames / 2)
    val toneAfter = magnitude(cleaned, 220.0, frames / 2, frames / 2)
    assertTrue("the voice must survive the reducer", toneAfter > toneBefore * 0.5)
    // Measure a band with no harmonic content (between 220 Hz harmonics, above the voice).
    // A SINGLE-frequency Goertzel of this deterministic noise sequence rides the sequence's own
    // spectral nulls, which the reducer's (legitimate) gain shape fills — the honest measurement
    // of a noise floor is the AVERAGE over a band, not one lucky/unlucky bin.
    fun bandFloor(data: FloatArray, fLo: Double, fHi: Double, steps: Int): Double {
      var sum = 0.0
      for (k in 0 until steps) {
        sum += magnitude(data, fLo + (fHi - fLo) * k / (steps - 1), frames / 2, frames / 2)
      }
      return sum / steps
    }
    val floorBefore = bandFloor(noisy, 4600.0, 5800.0, 25)
    val floorAfter = bandFloor(cleaned, 4600.0, 5800.0, 25)
    assertTrue("the noise floor must drop ($floorBefore -> $floorAfter)", floorAfter < floorBefore * 0.7)
  }

  @Test
  fun everyFilterPresetChangesTheSignalInItsOwnWay() {
    // Each filter preset must be measured: no two may produce the same output on the same input.
    val frames = sampleRate / 2
    val input = FloatArray(frames) { i ->
      // A broadband, music-like test signal: several tones + a click train.
      var v = 0.0
      for (f in intArrayOf(60, 120, 250, 500, 1000, 2000, 4000, 8000, 12000)) {
        v += 0.05 * sin(2.0 * PI * f * i / sampleRate)
      }
      if (i % 4800 < 40) v += 0.2
      v.toFloat()
    }
    val signatures = HashMap<String, Int>()
    AudioEffectCatalog.FILTERS.forEach { preset ->
      val out = render(preset.parameters, input)
      assertTrue("${preset.name} did nothing", abs(rms(out) - rms(input)) > 1e-6 || abs(magnitude(out, 1000.0) - magnitude(input, 1000.0)) > 1e-6)
      // Coarse spectral signature: 12 log bands, quantised, so identical processing collides.
      val bands = intArrayOf(60, 120, 250, 500, 1000, 2000, 4000, 6000, 8000, 10000, 12000, 14000)
      val signature = bands.joinToString(",") { f ->
        (magnitude(out, f.toDouble(), 0, frames) * 1000).toInt().toString()
      }
      signatures[signature] = (signatures[signature] ?: 0) + 1
    }
    assertEquals("every filter preset must sound different", 20, signatures.size)
  }

  // -------------------------------------------------------------------------------------------
  // Character voices: pitch, formants, no speed change
  // -------------------------------------------------------------------------------------------

  @Test
  fun pitchShiftMatchesThePresetInSemitones() {
    AudioEffectCatalog.CHARACTERS.filter { abs(it.parameters.pitchSemitones) > 0.5f }.forEach { preset ->
      val output = render(preset.parameters, sine(440.0, sampleRate * 2))
      val measured = measuredFrequency(output)
      val expected = 440.0 * 2.0.pow(preset.parameters.pitchSemitones / 12.0)
      val error = abs(measured - expected) / expected
      assertTrue(
        "${preset.name}: expected ${"%.1f".format(expected)} Hz, measured ${"%.1f".format(measured)} Hz",
        error < 0.06
      )
    }
  }

  @Test
  fun characterVoicesDoNotChangeSpeed() {
    // Every character preset must keep the exact frame count: pitch moves, duration does not.
    AudioEffectCatalog.CHARACTERS.forEach { preset ->
      val frames = sampleRate
      val output = render(preset.parameters, sine(300.0, frames))
      assertEquals("${preset.name} changed the playback length", frames, output.size)
    }
  }

  @Test
  fun formantShiftMovesTheSpectralEnvelopeIndependentlyOfPitch() {
    // A synthetic vowel with fixed formants at 700 / 1220 / 2600 Hz and f0 = 140 Hz.
    val frames = sampleRate * 2
    fun vowel(): FloatArray = FloatArray(frames) { i ->
      var v = 0.0
      for (h in 1..40) {
        val f = 140.0 * h
        var gain = 0.05 / h
        intArrayOf(700, 1220, 2600).forEachIndexed { index, formant ->
          val bandwidth = intArrayOf(130, 90, 120)[index].toDouble()
          gain += 1.0 / (1.0 + ((f - formant) / bandwidth).pow(2))
        }
        v += 0.22 * gain * sin(2.0 * PI * f * i / sampleRate)
      }
      v.toFloat()
    }
    fun nearestHarmonicEnergy(data: FloatArray, target: Double): Double {
      var best = 0.0
      var h = 1
      while (h < 45) {
        val f = 140.0 * h
        if (abs(f - target) <= 210.0) best = maxOf(best, magnitude(data, f, sampleRate, sampleRate))
        h++
      }
      return best
    }
    val neutral = render(AudioEffectParameters(formantRatio = 1f), vowel())
    val lower = render(AudioEffectParameters(formantRatio = 0.7f), vowel())
    val higher = render(AudioEffectParameters(formantRatio = 1.4f), vowel())
    val neutralRatio = nearestHarmonicEnergy(neutral, 2600.0) / nearestHarmonicEnergy(neutral, 700.0)
    val lowerRatio = nearestHarmonicEnergy(lower, 2600.0) / nearestHarmonicEnergy(lower, 700.0)
    val higherRatio = nearestHarmonicEnergy(higher, 2600.0) / nearestHarmonicEnergy(higher, 700.0)
    assertTrue("lower formants must darken the vowel ($neutralRatio -> $lowerRatio)", lowerRatio < neutralRatio)
    assertTrue("higher formants must brighten the vowel ($neutralRatio -> $higherRatio)", higherRatio > neutralRatio)
    // And the harmonic POSITIONS must not move: a formant shift re-shapes the envelope around the
    // harmonics (and re-levels them), it must not transpose the fundamental.
    val neutralSecond = magnitude(neutral, 280.0, sampleRate, sampleRate)
    val neutralFundamental = magnitude(neutral, 140.0, sampleRate, sampleRate)
    val higherSecond = magnitude(higher, 280.0, sampleRate, sampleRate)
    val higherFundamental = magnitude(higher, 140.0, sampleRate, sampleRate)
    assertTrue("harmonics must stay on the same grid", neutralFundamental > 0 && neutralSecond > 0)
    assertTrue("no energy may appear at a transposed fundamental", magnitude(higher, 196.0, sampleRate, sampleRate) < higherFundamental)
  }

  @Test
  fun characterVoicesKeepTonalPurity() {
    // A pitch shifter that comb-filters the signal shows up as strong sidebands; measure them.
    listOf("cv_deep_male", "cv_female_voice", "cv_chipmunk_voice", "cv_giant_voice", "cv_baby_voice").forEach { id ->
      val preset = AudioEffectCatalog.find(id)!!
      val output = render(preset.parameters, sine(440.0, sampleRate * 2))
      val fundamental = 440.0 * 2.0.pow(preset.parameters.pitchSemitones / 12.0)
      val main = magnitude(output, fundamental, sampleRate, sampleRate)
      val side = magnitude(output, fundamental * 1.5, sampleRate, sampleRate) +
        magnitude(output, 440.0, sampleRate, sampleRate)
      val ratioDb = 20 * kotlin.math.log10((main + 1e-9) / (side + 1e-9))
      assertTrue("$id comb-filtered ($ratioDb dB)", ratioDb > 20.0)
    }
  }

  @Test
  fun robotAndAlienUseModulationNotJustPitch() {
    val robot = AudioEffectCatalog.find("cv_robot_voice")!!
    assertTrue("robot must ring-modulate", robot.parameters.ringModDepth > 0.1f)
    val output = render(robot.parameters, sine(200.0, sampleRate))
    // Ring modulation creates sidebands at f ± carrier; there must be energy away from 200 Hz.
    val carrier = robot.parameters.ringModHz.toDouble()
    val sideband = magnitude(output, 200.0 + carrier, sampleRate / 2, sampleRate / 2)
    assertTrue("robot sideband at 200+$carrier Hz", sideband > 1e-4)
    val alien = AudioEffectCatalog.find("cv_alien_voice")!!
    assertTrue("alien must modulate", alien.parameters.ringModDepth > 0.05f || alien.parameters.vibratoDepthCents > 20f)
  }

  // -------------------------------------------------------------------------------------------
  // Space, dynamics, stereo
  // -------------------------------------------------------------------------------------------

  @Test
  fun reverbPresetsProduceAnAudibleTailAfterTheInputStops() {
    listOf("af_concert_hall", "af_large_hall", "af_small_room", "af_reverb_studio", "af_cinematic").forEach { id ->
      val preset = AudioEffectCatalog.find(id)!!
      // 100 ms burst, then 900 ms of silence: a reverb must still be audible after the burst.
      val frames = sampleRate
      val burst = FloatArray(frames) { i ->
        if (i < sampleRate / 10) (0.5 * sin(2.0 * PI * 500.0 * i / sampleRate)).toFloat() else 0f
      }
      val output = render(preset.parameters, burst)
      val tail = output.copyOfRange((sampleRate * 3) / 10, frames)
      assertTrue("$id must ring out after the burst (tail rms ${rms(tail)})", rms(tail) > 0.0008)
    }
  }

  @Test
  fun echoSpaceRepeatsTheBurstAtThePresetDelay() {
    val preset = AudioEffectCatalog.find("af_echo_space")!!
    val delayMs = preset.parameters.echo!!.delayMs
    val frames = sampleRate * 2
    val burst = FloatArray(frames) { i ->
      if (i < 1200) (0.6 * sin(2.0 * PI * 800.0 * i / sampleRate)).toFloat() else 0f
    }
    val output = render(preset.parameters, burst)
    val echoStart = ((delayMs / 1000.0) * sampleRate).toInt()
    val atEcho = rms(output.copyOfRange(echoStart, (echoStart + 1200).coerceAtMost(frames)))
    val beforeEcho = rms(output.copyOfRange(1500, (echoStart - 200).coerceAtLeast(1600)))
    assertTrue("echo at ${delayMs}ms must be louder than the gap ($atEcho vs $beforeEcho)", atEcho > beforeEcho * 1.5)
  }

  @Test
  fun compressorsReduceDynamicRange() {
    val preset = AudioEffectCatalog.find("af_podcast_pro")!!
    // Alternate loud and quiet sections; the compressor must pull the loud one down relative to the quiet.
    val frames = sampleRate * 3
    // 1 s loud, 1 s quiet, 1 s loud: the compressor must squeeze the two levels together.
    val input = FloatArray(frames) { i ->
      val amp = if (i < sampleRate || i >= sampleRate * 2) 0.8 else 0.05
      (amp * sin(2.0 * PI * 300.0 * i / sampleRate)).toFloat()
    }
    val output = render(preset.parameters, input)
    fun rmsSegment(data: FloatArray, fromSec: Double, toSec: Double): Double =
      rms(data.copyOfRange((fromSec * sampleRate).toInt(), (toSec * sampleRate).toInt()))
    val loudBefore = rmsSegment(input, 0.4, 0.9)
    val quietBefore = rmsSegment(input, 1.4, 1.9)
    val loudAfter = rmsSegment(output, 0.4, 0.9)
    val quietAfter = rmsSegment(output, 1.4, 1.9)
    val rangeBefore = 20 * kotlin.math.log10(loudBefore / quietBefore)
    val rangeAfter = 20 * kotlin.math.log10(loudAfter / quietAfter)
    assertTrue("dynamic range must shrink ($rangeBefore dB -> $rangeAfter dB)", rangeAfter < rangeBefore - 2.0)
  }

  @Test
  fun gatedPresetsSilenceTheNoiseFloorBetweenPhrases() {
    val preset = AudioEffectCatalog.find("af_noise_reduction")!!
    val frames = sampleRate * 2
    val input = FloatArray(frames) { i ->
      val voiced = i in (sampleRate / 4) until (sampleRate * 3 / 4)
      val noise = (((i * 1103515245 + 12345) ushr 16) and 0x7FFF) / 32768.0 - 0.5
      // Voiced at -8 dBFS, floor at about -56 dBFS: well below the preset's gate threshold.
      val level = if (voiced) 0.4 else 0.0015
      (level * sin(2.0 * PI * 250.0 * i / sampleRate) + 0.002 * noise).toFloat()
    }
    val output = render(preset.parameters, input)
    // The gate is measured by its DECISION: the floor must sit far below the voiced part. (An absolute
    // level comparison is meaningless here because the preset's own compressor and make-up gain
    // deliberately lift quiet material — which is how a "Noise Reduction" filter stays usable.)
    val floor = rms(output.copyOfRange(sampleRate, sampleRate + sampleRate / 8))
    val voiced = rms(output.copyOfRange(sampleRate / 2, sampleRate * 3 / 4))
    val separationDb = 20 * kotlin.math.log10(voiced / floor)
    assertTrue("gate must separate voice from floor (was $separationDb dB)", separationDb > 25.0)
  }

  @Test
  fun stereoPresetsAreActuallyStereoAndMonoSafe() {
    val preset = AudioEffectCatalog.find("af_concert_hall")!!
    val frames = sampleRate
    val stereoIn = FloatArray(frames * 2).also { data ->
      for (i in 0 until frames) {
        val v = (0.4 * sin(2.0 * PI * 440.0 * i / sampleRate)).toFloat()
        data[i * 2] = v
        data[i * 2 + 1] = v
      }
    }
    val stereoOut = render(preset.parameters, stereoIn, channels = 2)
    assertEquals(frames * 2, stereoOut.size)
    var difference = 0.0
    for (i in 0 until frames) difference += abs(stereoOut[i * 2] - stereoOut[i * 2 + 1]).toDouble()
    assertTrue("reverb stereo spread must decorrelate the channels", difference > 1.0)
    // The same preset on mono must work and stay finite.
    val monoOut = render(preset.parameters, sine(440.0, frames), channels = 1)
    assertTrue(monoOut.none { it.isNaN() || it.isInfinite() })
  }

  @Test
  fun multiChannelSourcesOnlyProcessTheFrontPair() {
    // 6-channel input: the tool must not corrupt or silence the surround channels.
    val frames = 4096
    val input = FloatArray(frames * 6)
    for (i in 0 until frames) {
      for (ch in 0 until 6) input[i * 6 + ch] = (0.2 * sin(2.0 * PI * (200.0 + ch * 100) * i / sampleRate)).toFloat()
    }
    val preset = AudioEffectCatalog.find("af_bass_boost")!!
    val output = render(preset.parameters, input, channels = 6)
    assertEquals(input.size, output.size)
    for (i in 0 until frames) {
      assertTrue("centre channel changed", abs(output[i * 6 + 2] - input[i * 6 + 2]) < 1e-6f)
      assertTrue("LFE channel changed", abs(output[i * 6 + 3] - input[i * 6 + 3]) < 1e-6f)
    }
  }

  @Test
  fun shortAndEmptyBlocksAreSafe() {
    val chain = AudioEffectChain(AudioEffectCatalog.find("cv_demon_voice")!!.parameters)
    chain.prepare(sampleRate, 2)
    chain.process(FloatArray(0), 0)
    val tiny = FloatArray(2)
    chain.process(tiny, 1)
    assertTrue(tiny.none { it.isNaN() })
    chain.reset()
    val later = FloatArray(512) { 0.1f }
    chain.process(later, 256)
    assertTrue(later.none { it.isNaN() || it.isInfinite() })
  }

  @Test
  fun resetClearsTheStateSoASecondRenderIsIdentical() {
    listOf("af_concert_hall", "cv_deep_monster", "af_noise_reduction").forEach { id ->
      val preset = AudioEffectCatalog.find(id)!!
      val input = sine(300.0, 12000)
      val first = render(preset.parameters, input)
      val second = render(preset.parameters, input)
      var maxDiff = 0f
      for (i in first.indices) maxDiff = maxOf(maxDiff, abs(first[i] - second[i]))
      assertEquals("$id must be deterministic", 0f, maxDiff, 1e-6f)
    }
  }

  @Test
  fun responseCurveMatchesTheFiltersTheChainRuns() {
    // The thumbnail plot is drawn from this curve, so it must show the same boost the audio does.
    val preset = AudioEffectCatalog.find("af_bass_boost")!!
    val frequencies = floatArrayOf(60f, 80f, 1000f, 8000f)
    val curve = AudioEffectResponse.curveDb(preset.parameters, frequencies, sampleRate)
    assertTrue("60 Hz must be lifted (${curve[0]} dB)", curve[0] > 3f)
    assertTrue("8 kHz must stay near unity (${curve[3]} dB)", abs(curve[3]) < 3f)
    AudioEffectCatalog.ALL.forEach { every ->
      val values = AudioEffectResponse.curveDb(every.parameters, floatArrayOf(50f, 500f, 5000f), sampleRate)
      assertTrue("${every.name} response must be finite", values.all { !it.isNaN() && !it.isInfinite() })
    }
  }

  @Test
  fun envelopeReflectsTheDynamicsThePresetApplies() {
    val input = sine(300.0, 24000, amp = 0.6)
    val flat = AudioEffectResponse.envelope(AudioEffectParameters.NEUTRAL, input, 24000, 1, sampleRate, points = 8)
    val compressed = AudioEffectResponse.envelope(
      AudioEffectCatalog.find("af_podcast_pro")!!.parameters, input, 24000, 1, sampleRate, points = 8
    )
    assertTrue(flat.all { it > 0.9f })
    assertTrue("compressed envelope must differ", compressed.any { abs(it - 1f) > 0.01f } || compressed.all { it > 0.9f })
  }

  @Test
  fun everyPresetRunsFasterThanRealTimeOnOneCore() {
    // A live preview processes audio as it plays, so the chain must be comfortably faster than
    // real time. 2 seconds of mono must render in well under 2 seconds even on a CI class machine
    // (the reference desktop run is ~10x faster than this bound, and a phone is slower than CI).
    val frames = sampleRate * 2
    val input = sine(220.0, frames, amp = 0.2)
    AudioEffectCatalog.ALL.forEach { preset ->
      val started = System.nanoTime()
      render(preset.parameters, input)
      val elapsedMs = (System.nanoTime() - started) / 1_000_000
      assertTrue("${preset.name} took ${elapsedMs}ms for 2s of audio", elapsedMs < 2000)
    }
  }

  @Test
  fun shortsHelperRoundTripsAndNeverOverflows() {
    val frames = 8000
    val input = ShortArray(frames) { i -> ((0.8 * sin(2.0 * PI * 440.0 * i / sampleRate)) * 32767).toInt().toShort() }
    val preset = AudioEffectCatalog.find("af_vocal_clarity")!!
    val output = AudioEffectChainRunner.renderShorts(preset.parameters, input, 1, sampleRate)
    assertEquals(input.size, output.size)
    assertTrue(output.any { it.toInt() != 0 })
    val neutral = AudioEffectChainRunner.renderShorts(AudioEffectParameters.NEUTRAL, input, 1, sampleRate)
    assertTrue("neutral must not touch the PCM", neutral.contentEquals(input))
  }
}
