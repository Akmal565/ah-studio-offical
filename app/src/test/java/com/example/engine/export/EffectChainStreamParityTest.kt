package com.example.engine.export

import com.ahstudio.audio.master.effects.AudioEffectChain
import com.ahstudio.audio.master.effects.AudioEffectCatalog
import com.ahstudio.audio.master.effects.AudioEffectChainRunner
import com.ahstudio.audio.master.effects.AudioEffectParameters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/**
 * Proves that the streaming Audio Effects render produces **bit-identical** samples to the
 * whole-clip bake, for every one of the 40 presets.
 *
 * This is the property the 4-5 % freeze fix rests on. The old pipeline decoded the whole clip and
 * ran `AudioEffectChainRunner.renderShorts` over all of it inside the FIRST `decodeWindow` call of
 * the mix, so the first 5 s chunk could not complete, the AAC encoder never announced its format,
 * the muxer never started, the drain thread throttled the video encoder and the render thread parked
 * in `eglSwapBuffers` with 0 encoded frames - the frozen 5 % ring.
 *
 * [EffectChainStream.Session] replaces it with a *continuous* chain fed window by window as the mixer
 * walks the timeline. The chain is stateful (biquads, envelopes, STFT overlap-add, WSOLA phase), so
 * the only way to guarantee identical output is to keep one instance per track and let it continue:
 * that is what this test pins, and [aPerWindowReconstructionIsNotExactAndIsNotUsed] records *why* the
 * alternative was rejected.
 */
class EffectChainStreamParityTest {

  private val sampleRate = 48_000
  private val channels = 2

  /** 1 kHz tone + hum + a little noise, so every envelope/filter stage has real signal to work on. */
  private fun source(frames: Int, seed: Long = 7L): ShortArray {
    val rnd = Random(seed)
    val out = ShortArray(frames * channels)
    for (f in 0 until frames) {
      val t = f.toDouble() / sampleRate
      val tone = (kotlin.math.sin(2 * Math.PI * 1_000 * t) * 9_000).toInt()
      val hum = (kotlin.math.sin(2 * Math.PI * 180 * t) * 3_000).toInt()
      val noise = rnd.nextInt(600) - 300
      val l = (tone + hum + noise).coerceIn(-32768, 32767).toShort()
      val r = (tone * 0.8 + hum * 0.5 - noise).toInt().coerceIn(-32768, 32767).toShort()
      out[f * channels] = l
      out[f * channels + 1] = r
    }
    return out
  }

  private fun presets(): Map<String, AudioEffectParameters> =
    AudioEffectCatalog.ALL.associate { it.id to it.parameters }

  private fun planFor(params: AudioEffectParameters) =
    EffectChainStream.planFor(params, legacyWholeBufferDsp = false, reversed = false, speed = 1f)

  /**
   * A stand-in for `MediaCodec`: it hands back WHOLE buffers (it overshoots the requested range by
   * up to [bufferFrames], like a real decoder) and goes silent once the media ends. That overshoot
   * is the exact condition the export's window bookkeeping has to trim.
   */
  private class FakeDecoder(
    private val pcm: ShortArray,
    private val channels: Int,
    private val bufferFrames: Int = 4_096
  ) {
    var reads = 0
      private set
    fun fetch(fromFrame: Int, wantFrames: Int): ShortArray? {
      reads++
      val frames = pcm.size / channels
      if (fromFrame >= frames) return null
      val avail = minOf(frames - fromFrame, maxOf(wantFrames, 1) + bufferFrames)
      val out = ShortArray(avail * channels)
      System.arraycopy(pcm, fromFrame * channels, out, 0, out.size)
      return out
    }
  }

  @Test
  fun everyPresetReconstructsTheWholeClipBakeThroughTheRealWindowDriver() {
    val presets = presets()
    assertTrue("no presets found to verify", presets.isNotEmpty())
    val frames = sampleRate * 11 // spans two 5 s mix windows, i.e. real window boundaries
    val pcm = source(frames)
    // The mixer's own chunking (5 s at 48 kHz) - the windows are what the mix actually asks for.
    val chunk = AudioMixPlan.chunkFrames(sampleRate)
    var checked = 0
    for ((id, params) in presets) {
      val whole = AudioEffectChainRunner.renderShorts(params, pcm, channels, sampleRate)
      val reader = EffectChainStream.WindowReader(
        EffectChainStream.Session(planFor(params), sampleRate, channels), channels
      )
      val decoder = FakeDecoder(pcm, channels)
      val out = ShortArray(pcm.size)
      var written = 0
      while (written < frames) {
        val n = minOf(chunk, frames - written)
        val window = reader.window(written, n) { from, want -> decoder.fetch(from, want) }
        assertTrue("preset '$id': window at $written of $n frames came back empty", window != null)
        System.arraycopy(window!!, 0, out, written * channels, n * channels)
        written += n
      }
      var firstDiff = -1
      for (i in whole.indices) {
        if (whole[i] != out[i]) {
          firstDiff = i
          break
        }
      }
      assertEquals(
        "preset '$id' is not sample-identical at sample $firstDiff " +
          "(frame ${firstDiff / channels}): whole=${whole.getOrNull(firstDiff)} streamed=${out.getOrNull(firstDiff)}",
        -1,
        firstDiff
      )
      checked++
    }
    println("EffectChainStream parity: $checked/$checked presets bit-identical through WindowReader")
  }

  @Test
  fun aWindowThatIsNotAContiguousNextWindowIsRefusedInsteadOfShiftingAudio() {
    // The driver must never "helpfully" serve an out-of-order window: that would silently repeat or
    // drop source samples inside the chain's state.
    val params = AudioEffectCatalog.ALL.first { it.id == "af_studio_clean" }.parameters
    val pcm = source(sampleRate * 4)
    val reader = EffectChainStream.WindowReader(
      EffectChainStream.Session(planFor(params), sampleRate, channels), channels
    )
    val decoder = FakeDecoder(pcm, channels)
    assertTrue(reader.window(0, 24_000) { f, w -> decoder.fetch(f, w) } != null)
    assertTrue("a window behind the emitted position must be refused", reader.isPast(0))
    assertTrue(reader.isPast(1_000))
    assertFalse(reader.isPast(24_000))
  }

  @Test
  fun aWindowBoundaryDoesNotIntroduceAStep() {
    // A seam artefact is what a missing look-ahead carry looks like. Deliberately off-grid window
    // lengths: a seam that only works on exact 5 s boundaries would be broken by the real mixer,
    // whose final window is a remainder.
    val params = AudioEffectCatalog.ALL.first { it.id == "af_studio_clean" }.parameters
    val frames = sampleRate * 6
    val pcm = source(frames, seed = 11)
    val whole = AudioEffectChainRunner.renderShorts(params, pcm, channels, sampleRate)
    for (window in listOf(37_333, 81_919, 143_777)) {
      val session = EffectChainStream.Session(planFor(params), sampleRate, channels)
      val out = ShortArray(pcm.size)
      var pos = 0
      var fed = 0
      while (pos < frames) {
        val n = minOf(window, frames - pos)
        // The mixer decodes ahead of the window it is filling: the chain trails the source by its
        // look-ahead plus the block it is filling, so feed up to `pos + n + lagFrames`.
        val target = minOf(frames, pos + n + session.lagFrames)
        if (fed < target) {
          session.push(pcm, fed * channels, target - fed, channels)
          fed = target
        }
        if (fed >= frames) session.finish()
        var got = 0
        while (got < n) {
          val took = session.take(out, (pos + got) * channels, n - got)
          if (took <= 0) break
          got += took
        }
        assertEquals("window=$window window $pos could only produce $got of $n frames", n, got)
        pos += n
      }
      for (i in 0 until frames * channels) {
        assertEquals("window=$window sample $i (frame ${i / channels})", whole[i], out[i])
      }
    }
  }

  /**
   * The measured reason the export does NOT rebuild the chain per window: the pitch/formant stage
   * keeps a fractional WSOLA read pointer (`stretchedRead += factor`), so its interpolation phase
   * depends on the absolute frame index. A per-window reconstruction - even warmed with seconds of
   * run-in - is therefore audibly wrong for the `cv_*` voice presets. This test records that finding
   * so nobody "optimises" the session back into a per-window re-run.
   */
  @Test
  fun aPerWindowReconstructionIsNotExactAndIsNotUsed() {
    val params = AudioEffectCatalog.CHARACTERS.first().parameters
    val frames = sampleRate * 4
    val pcm = source(frames, seed = 3)
    val whole = AudioEffectChainRunner.renderShorts(params, pcm, channels, sampleRate)
    // Rebuild a fresh chain per 1 s window, each warmed with 0.5 s of run-in (the "obvious" fix).
    val window = sampleRate
    val warm = sampleRate / 2
    var maxDiff = 0
    var pos = 0
    while (pos < frames) {
      val n = minOf(window, frames - pos)
      val from = (pos - warm).coerceAtLeast(0)
      val chain = AudioEffectChain(params).apply { prepare(sampleRate, channels) }
      val latency = chain.latencyFrames
      val block = FloatArray(EffectChainStream.BLOCK_FRAMES * channels)
      // Feed the run-in + the window + the chain's look-ahead + one block of padding, exactly the way
      // a "re-run the chain per window, warmed with a run-in" design would have to.
      val runEnd = pos + n + latency + EffectChainStream.BLOCK_FRAMES
      var abs = from
      while (abs < runEnd) {
        val bn = minOf(EffectChainStream.BLOCK_FRAMES, runEnd - abs).coerceAtLeast(1)
        java.util.Arrays.fill(block, 0f)
        for (f in 0 until bn) {
          val srcFrame = abs + f
          if (srcFrame >= frames) continue
          for (c in 0 until channels) block[f * channels + c] = pcm[srcFrame * channels + c] / 32768f
        }
        chain.process(block, bn)
        for (f in 0 until bn) {
          val dest = abs + f - latency
          if (dest >= pos && dest < pos + n) {
            val s = (block[f * channels].coerceIn(-1f, 1f) * 32767f).toInt()
            val d = kotlin.math.abs(s - whole[dest * channels].toInt())
            if (d > maxDiff) maxDiff = d
          }
        }
        abs += bn
      }
      pos += n
    }
    assertTrue(
      "a per-window reconstruction of a pitch/formant preset was expected to differ from the " +
        "whole-clip bake (WSOLA phase state); it did not (max diff $maxDiff) - re-check the finding " +
        "before switching the export to that design",
      maxDiff > 1
    )
    println("Per-window reconstruction of ${AudioEffectCatalog.CHARACTERS.first().id} differs by up to $maxDiff LSB " +
      "-> sequential Session is the only exact design (as implemented)")
  }

  @Test
  fun reversedAndSpeedClipsAreDeclaredWholeBufferInsteadOfBeingSilentlyChunked() {
    val params = presets().values.first()
    assertTrue(EffectChainStream.planFor(params, false, reversed = true, speed = 1f).wholeBufferReason != null)
    assertTrue(EffectChainStream.planFor(params, false, reversed = false, speed = 2f).wholeBufferReason != null)
    assertTrue(EffectChainStream.planFor(params, legacyWholeBufferDsp = true, reversed = false, speed = 1f).wholeBufferReason != null)
    val streamable = planFor(params)
    assertTrue("a plain effect clip must be streamable", streamable.canStream)
    assertTrue(streamable.hasToolChain)
  }

  @Test
  fun theSessionCarriesTheChainsLookAheadAcrossWindows() {
    // Every preset declares a latency; the session must report it and flush it at the end, or the
    // last `latencyFrames` samples of the clip are lost (an audible cutoff on the last word).
    for (params in presets().values) {
      val chain = AudioEffectChain(params).apply { prepare(sampleRate, channels) }
      val session = EffectChainStream.Session(planFor(params), sampleRate, channels)
      assertEquals("session latency must match the chain's own", chain.latencyFrames, session.latencyFrames)
    }
    // And the streamed output of a clip equals the whole-clip output INCLUDING its tail.
    val params = AudioEffectCatalog.ALL.first { it.id == "af_podcast_pro" }.parameters
    val frames = 48_000 + 12_345 // deliberately not a whole number of blocks
    val pcm = source(frames, seed = 5)
    val whole = AudioEffectChainRunner.renderShorts(params, pcm, channels, sampleRate)
    val streamed = EffectChainStream.renderWhole(planFor(params), pcm, channels, sampleRate, 48_000)
    assertEquals(whole.size, streamed.size)
    for (i in frames * channels - 2_000 until frames * channels) {
      assertEquals("tail sample $i", whole[i], streamed[i])
    }
  }

  @Test
  fun streamingReportsNothingItCannotMeasureAndStaysBounded() {
    // Peak memory of the session must not scale with the clip: feed a long source and check the FIFO
    // never holds more than a window, never the whole clip.
    val params = AudioEffectCatalog.ALL.first { it.id == "af_vocal_clarity" }.parameters
    val session = EffectChainStream.Session(planFor(params), sampleRate, channels)
    val chunk = AudioMixPlan.chunkFrames(sampleRate)
    val src = source(chunk)
    var maxAvailable = 0
    val dest = ShortArray(chunk * channels)
    repeat(20) {
      session.push(src, 0, chunk, channels)
      var got = 0
      while (got < chunk) {
        val n = session.take(dest, got * channels, chunk - got)
        if (n <= 0) break
        got += n
      }
      // The chain trails by `lagFrames`; after the first window the deficit is constant, never
      // growing - that is the property that matters (a leak would grow with the clip).
      // The chain trails by at most one block (the block it is still filling). Anything more would
      // mean output was lost rather than delayed.
      assertTrue(
        "window $it produced only $got of $chunk frames - more than one block of look-ahead was lost",
        got >= chunk - EffectChainStream.BLOCK_FRAMES - session.latencyFrames
      )
      maxAvailable = kotlin.math.max(maxAvailable, session.availableFrames)
    }
    // Delayed, never lost: after finish() flushes the look-ahead, the session has handed out every
    // one of the pushed samples and holds nothing.
    session.finish()
    var tail = 0
    while (true) {
      val n = session.take(dest, 0, chunk)
      if (n <= 0) break
      tail += n
    }
    assertEquals("the session must hand out every pushed frame", chunk * 20L, session.outputFramesTaken)
    assertTrue("finish() must leave the FIFO empty (took $tail extra frames)", tail < chunk)
    assertTrue("the session buffered $maxAvailable frames - it must not grow with the clip", maxAvailable <= chunk)
  }
}
