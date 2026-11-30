package com.example.engine.export

import com.ahstudio.audio.master.effects.AudioEffectChain
import com.ahstudio.audio.master.effects.AudioEffectChainRunner
import com.ahstudio.audio.master.effects.AudioEffectParameters
import com.example.engine.audio.PitchSafeStretch
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * ## The reported defect this file fixes
 *
 * *"Apply an Audio Effects preset (or a retouch tool) and export: progress reaches 4-5 % and then
 * freezes forever."*
 *
 * 4-5 % is where the **pre-roll** ends: not one frame has reached the encoder yet
 * ([ExportProgressModel.PRE_ROLL_CEILING]). The one thing that runs before frame zero, scales with
 * the project, and only exists once an effect was applied is the **audio bake**.
 *
 * The timeline mixer streams audio in 5 s chunks ([AudioMixPlan]). A track with no effects is
 * decoded chunk by chunk. A track carrying an Audio Effects preset was excluded from that
 * (`AudioMixPlan.isStreamable` used to return false) and was therefore decoded **and DSP-processed
 * whole, inside the very first `decodeWindow` call**:
 *
 * ```
 * TimelineAudioMixer.mix()            // 5 s chunk loop
 *   └─ decodeWindow(chunk 0)
 *        └─ AudioExportProcessor.decodeTrackOrFail
 *             ├─ decodePcmFromMedia(whole trimmed clip)          // whole clip into RAM
 *             ├─ AudioEffectChainRunner.renderShorts(whole clip)  // seconds .. minutes of DSP
 *             └─ PitchSafeStretch.applySpeed(whole clip)
 * ```
 *
 * That single call is what turns "slow" into "frozen", and the reason is structural:
 *
 *  1. chunk 0 cannot complete, so `AudioChunkStream` never publishes a chunk;
 *  2. the AAC encoder therefore never announces its output format, so
 *     `MuxerCoordinator.checkStart()` never starts the muxer;
 *  3. the drain thread intentionally throttles the video encoder while the muxer waits for audio
 *     (bounded backlog), so the encoder queue fills and the render thread parks in
 *     `eglSwapBuffers` with `encodedFrames == 0`;
 *  4. every liveness clock in the pipeline (frame clock, encoder clock, and the drain thread's
 *     backpressure flag) is defined on frames that never arrive, so nothing reported the stall:
 *     the ring sat on 5 % until the process died.
 *
 * ## The fix
 *
 * [AudioEffectChain] is already a **stateful per-block processor** (`process(pcm, frames)`), and
 * `AudioEffectChainRunner.renderBlocks` is nothing more than "feed 1024-frame blocks through it and
 * drop `latencyFrames` of look-ahead at the front". The mixer already asks for its windows in
 * ascending order, so the chain can be driven **continuously**: one chain instance per track, fed
 * the source in timeline order, with the look-ahead carried across window boundaries.
 *
 * [Session] is that driver. It produces **bit-identical** samples to the whole-clip bake
 * (`EffectChainStreamParityTest` compares against `AudioEffectChainRunner.renderShorts` for every
 * one of the 40 presets) while the memory and latency cost of one window is one 5 s window, not one
 * clip. The first mix chunk completes after ~5 s of DSP, the AAC encoder announces its format, the
 * muxer starts, and frames flow - the export leaves the pre-roll and never sits at 5 %.
 *
 * ### Why a per-window reconstruction is NOT used
 *
 * The honest alternative ("re-run the chain for each window, warmed with a run-in") was measured and
 * rejected: the pitch/formant stage ([com.ahstudio.audio.master.effects.WsolaPitchShifter]) walks a
 * fractional read pointer (`stretchedRead += factor`), so its interpolation phase depends on the
 * absolute frame index and cannot be reproduced from any bounded run-in. That path produced
 * differences of up to 15 000 LSB against the whole-clip bake - i.e. it would have silently changed
 * the user's audio. Sequential continuation has no such approximation: it is the same chain, in the
 * same order, on the same samples.
 *
 * ### What still runs whole-buffer, and why
 *
 * [Plan.wholeBufferReason] is non-null (and the log says so) only for the features that are
 * genuinely not chunkable:
 *
 *  * **reverse** - a chunk-wise reverse is a different signal by definition;
 *  * **speed change** - WSOLA pitching/tempo over the whole clip (`PitchSafeStretch`);
 *  * **legacy per-clip DSP** (`AudioEffectsSettings.hasActiveEffects()`) - its `normalizeVolume` is a
 *    whole-clip loudness measurement, and it predates the Audio Effects tool.
 */
object EffectChainStream {

  /** Largest block the chain is fed. Same value as [AudioEffectChainRunner.BLOCK_FRAMES]. */
  const val BLOCK_FRAMES = AudioEffectChainRunner.BLOCK_FRAMES

  /** Everything the export knows about one track's whole-buffer processing, in one value. */
  data class Plan(
    /** The Audio Effects tool preset of this clip, or null when the tool was never used. */
    val toolPreset: AudioEffectParameters? = null,
    /** Legacy per-clip DSP (`AudioEffectsSettings`) is present and must be bypassed whole-buffer. */
    val legacyWholeBufferDsp: Boolean = false,
    val reversed: Boolean = false,
    val speed: Float = 1f,
    /** Why this plan cannot stream; null = it can. Written for the log line, not for the UI. */
    val wholeBufferReason: String? = null
  ) {
    val hasToolChain: Boolean get() = toolPreset != null && toolPreset != AudioEffectParameters.NEUTRAL
    val speedApplies: Boolean get() = !PitchSafeStretch.isUnity(speed)
    val canStream: Boolean get() = wholeBufferReason == null
  }

  /**
   * Builds the plan for one track.
   *
   * `legacyWholeBufferDsp` is passed in (from `AudioEffectsSettings.hasActiveEffects()`) so this file
   * stays free of Android/domain dependencies and can be executed by the plain-JVM harness.
   */
  fun planFor(
    toolPreset: AudioEffectParameters?,
    legacyWholeBufferDsp: Boolean,
    reversed: Boolean,
    speed: Float
  ): Plan {
    val reason = when {
      reversed -> "the clip is reversed (a chunk-wise reverse is a different signal)"
      !PitchSafeStretch.isUnity(speed) -> "the clip has a speed change (WSOLA is stateful over the whole clip)"
      legacyWholeBufferDsp -> "legacy per-clip DSP needs the whole buffer (normalisation measures the whole clip)"
      else -> null
    }
    return Plan(
      toolPreset = toolPreset,
      legacyWholeBufferDsp = legacyWholeBufferDsp,
      reversed = reversed,
      speed = speed,
      wholeBufferReason = reason
    )
  }

  /**
   * One continuous Audio Effects render for ONE track of ONE export.
   *
   * Usage (exactly what [com.example.engine.export.AudioExportProcessor] does): push the source in
   * timeline order with [push], then [take] what the current mix window needs. The session holds at
   * most `latencyFrames + BLOCK_FRAMES` frames not yet emitted ([lagFrames]), so a caller that needs
   * output for `[0, end)` must have pushed source up to `end + lagFrames` (or called [finish]). At
   * the end of the clip call [finish] so the chain's own look-ahead is flushed instead of being cut -
   * that is the same zero padding `AudioEffectChainRunner.renderBlocks` feeds past the end of a clip.
   *
   * [take] is sequential by design: it never asks the caller where to put the samples, so a short
   * read can never shift the output. The result is bit-identical to the whole-clip bake
   * ([AudioEffectChainRunner.renderShorts]) for every preset - including the fractional-pointer
   * pitch stage - because it is literally the same chain instance in the same sample order.
   *
   * Thread-safety: confined to the mixer thread (`AH-AudioMix`), like the PCM it consumes.
   */
  class Session(
    plan: Plan,
    private val sampleRate: Int,
    private val channels: Int
  ) {
    private val ch = channels.coerceAtLeast(1)
    private val chain: AudioEffectChain? = plan.toolPreset
      ?.takeIf { plan.hasToolChain }
      ?.let { AudioEffectChain(it).apply { prepare(sampleRate, ch) } }

    /** The chain's constant look-ahead; [finish] flushes it so the clip keeps its length. */
    val latencyFrames: Int = chain?.latencyFrames ?: 0

    /**
     * How far the output stream trails the input: the chain's look-ahead plus the tail of the block
     * being filled (the chain is fed in [BLOCK_FRAMES] blocks, exactly like the whole-clip bake).
     */
    val lagFrames: Int get() = latencyFrames + BLOCK_FRAMES

    /** Source frames (per channel) pushed so far. */
    var sourceFramesPushed: Long = 0L
      private set

    /** Frames (per channel) handed out to the mixer. */
    var outputFramesTaken: Long = 0L
      private set

    private var finished = false
    private var dropped = 0 // chain look-ahead frames discarded so far (must reach latencyFrames)

    /** Finished 16-bit output not yet taken. Grows to one window at most, never to one clip. */
    private var fifo = ShortArray(max(BLOCK_FRAMES * 4 + lagFrames * 2, 8_192) * ch)
    private var fifoHead = 0 // in frames
    private var fifoCount = 0 // in frames

    /** Reusable input block; the chain is fed in [BLOCK_FRAMES] blocks like the whole-clip bake. */
    private val block = FloatArray(BLOCK_FRAMES * ch)
    private var blockFill = 0

    /** Frames ready to take right now. */
    val availableFrames: Int get() = fifoCount

    /**
     * Queues [frames] interleaved source frames from [src] at [srcOffsetSamples].
     *
     * A mono source feeds every output channel; a wider source is mapped channel by channel (the
     * mixer hands this the clipped track's own PCM, so the counts match).
     */
    fun push(src: ShortArray, srcOffsetSamples: Int, frames: Int, srcChannels: Int) {
      require(!finished) { "push() after finish()" }
      if (frames <= 0) return
      val sc = srcChannels.coerceAtLeast(1)
      if (chain == null) {
        // No tool chain on this track: the session is a pure FIFO, so it must not touch a sample.
        appendShorts(src, srcOffsetSamples, frames, sc)
        sourceFramesPushed += frames
        return
      }
      var remaining = frames
      var srcIndex = srcOffsetSamples
      while (remaining > 0) {
        val n = min(BLOCK_FRAMES - blockFill, remaining)
        for (f in 0 until n) {
          for (c in 0 until ch) {
            val sample = if (sc == 1) src[srcIndex + f] else src[srcIndex + f * sc + min(c, sc - 1)]
            block[(blockFill + f) * ch + c] = sample / 32768f
          }
        }
        blockFill += n
        srcIndex += if (sc == 1) n else n * sc
        remaining -= n
        if (blockFill == BLOCK_FRAMES) processBlock(BLOCK_FRAMES)
      }
      sourceFramesPushed += frames
    }

    /**
     * End of the clip: pads with the same zeros the whole-clip bake pads with, so the last
     * `latencyFrames` samples of real audio come out instead of being swallowed by the look-ahead.
     * Idempotent.
     */
    fun finish() {
      if (finished) return
      finished = true
      if (chain == null) return
      // renderBlocks' contract: the chain sees exactly `frames + latency` input frames in total, so
      // pad with `latencyFrames` zeros and hand the chain its final (possibly partial) block. Because
      // the source is fed in whole BLOCK_FRAMES blocks, this reproduces renderBlocks' block
      // partitioning exactly - the last block is the remainder plus this padding.
      var pad = latencyFrames
      while (pad > 0) {
        val n = min(BLOCK_FRAMES - blockFill, pad)
        java.util.Arrays.fill(block, blockFill * ch, (blockFill + n) * ch, 0f)
        blockFill += n
        pad -= n
        if (blockFill == BLOCK_FRAMES) processBlock(BLOCK_FRAMES)
      }
      if (blockFill > 0) processBlock(blockFill)
    }

    /**
     * Takes up to [frames] finished frames into [dest] at [destOffsetSamples], sequentially.
     * Returns the number of frames written; 0 means "feed more source (or [finish]) and call again".
     */
    fun take(dest: ShortArray, destOffsetSamples: Int, frames: Int): Int {
      val n = min(frames, fifoCount)
      if (n <= 0) return 0
      val cap = fifo.size / ch
      for (f in 0 until n) {
        val from = ((fifoHead + f) % cap) * ch
        val to = destOffsetSamples + f * ch
        for (c in 0 until ch) dest[to + c] = fifo[from + c]
      }
      fifoHead = (fifoHead + n) % cap
      fifoCount -= n
      outputFramesTaken += n
      return n
    }

    /** Drops any pending output (a cancelled or out-of-order request). Not a valid mid-clip reset. */
    fun resetOutput() {
      fifoHead = 0
      fifoCount = 0
    }

    /**
     * Converts and queues finished float output, dropping the chain's look-ahead exactly once.
     *
     * The conversion is `(x * 32767).toInt().toShort()` - the *same* expression
     * `AudioEffectChainRunner.renderShorts` uses, truncating, so the samples match bit for bit.
     */
    private fun appendBlock(src: FloatArray, frames: Int) {
      val skip = min(frames, (latencyFrames - dropped).coerceAtLeast(0))
      dropped += skip
      val usable = frames - skip
      if (usable <= 0) return
      ensureCapacity(fifoCount + usable)
      val cap = fifo.size / ch
      val tail = (fifoHead + fifoCount) % cap
      for (f in 0 until usable) {
        val from = (skip + f) * ch
        val to = ((tail + f) % cap) * ch
        for (c in 0 until ch) {
          fifo[to + c] = (src[from + c].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
        }
      }
      fifoCount += usable
    }

    private fun appendShorts(src: ShortArray, offset: Int, frames: Int, srcChannels: Int) {
      ensureCapacity(fifoCount + frames)
      val cap = fifo.size / ch
      val tail = (fifoHead + fifoCount) % cap
      for (f in 0 until frames) {
        val to = ((tail + f) % cap) * ch
        for (c in 0 until ch) {
          fifo[to + c] = if (srcChannels == 1) src[offset + f] else src[offset + f * srcChannels + min(c, srcChannels - 1)]
        }
      }
      fifoCount += frames
    }

    private fun processBlock(frames: Int) {
      chain?.process(block, frames)
      appendBlock(block, frames)
      java.util.Arrays.fill(block, 0f)
      blockFill = 0
    }

    private fun ensureCapacity(frames: Int) {
      val cap = fifo.size / ch
      if (frames <= cap) return
      var newCap = cap
      while (newCap < frames) newCap = newCap shl 1
      val grown = ShortArray(newCap * ch)
      for (f in 0 until fifoCount) {
        val from = ((fifoHead + f) % cap) * ch
        System.arraycopy(fifo, from, grown, f * ch, ch)
      }
      fifo = grown
      fifoHead = 0
    }
  }

  /**
   * Drives one [Session] the way the export mixer actually consumes a track: it is handed the
   * *output* window the mixer wants (`origin`, `spanFrames`) and pulls source from a `fetch`
   * callback that decodes the clip forward - exactly the sequence `AudioExportProcessor` performs
   * with `MediaExtractor`/`MediaCodec`.
   *
   * It exists as a separate, pure class for one reason: the window bookkeeping is where a streaming
   * render silently goes wrong (a short read, an overshooting codec buffer, the look-ahead of the
   * chain, a source that ends before the clip). Keeping it here means the harness can execute it
   * with a fake decoder and assert that the windows the mixer receives reconstruct the whole-clip
   * bake **sample for sample** (`EffectChainStreamParityTest`), instead of that being a claim about
   * Android code nobody can run in CI.
   *
   * `fetch(fromFrame, wantFrames)` returns the clip's source samples starting at `fromFrame` (it may
   * return MORE than asked - a codec hands back whole buffers - and may return null/empty when the
   * media ended). Nothing else about the source is assumed.
   */
  class WindowReader(
    private val session: Session,
    private val channels: Int
  ) {
    private val ch = channels.coerceAtLeast(1)

    /** Source frames (of the clip's in-point) already pushed into [session]. */
    var fedFrames: Int = 0
      private set

    /** True once the source ended and the chain has been flushed. */
    var sourceExhausted: Boolean = false
      private set

    val latencyFrames: Int get() = session.latencyFrames

    /** Output frames the mixer has already received. */
    val emittedFrames: Long get() = session.outputFramesTaken

    /** True when this reader cannot serve [origin] because it is already past it. */
    fun isPast(origin: Int): Boolean = origin < session.outputFramesTaken

    /**
     * Returns the session's output for `[origin, origin + spanFrames)`, decoding forward as needed.
     * Null when the source cannot supply it (a failed decode) - never a silent buffer.
     */
    fun window(
      origin: Int,
      spanFrames: Int,
      fetch: (fromFrame: Int, wantFrames: Int) -> ShortArray?
    ): ShortArray? {
      if (spanFrames <= 0) return null
      // The session is sequential, so drop anything the mixer skipped before this window.
      var toSkip = (origin.toLong() - session.outputFramesTaken).coerceAtLeast(0L).toInt()
      if (toSkip > 0) {
        val bin = ShortArray(min(toSkip, 8_192) * ch)
        while (toSkip > 0) {
          val n = session.take(bin, 0, min(toSkip, bin.size / ch))
          if (n <= 0) break
          toSkip -= n
        }
      }
      val out = ShortArray(spanFrames * ch)
      var got = 0
      var failures = 0
      while (got < spanFrames) {
        if (sourceExhausted && session.availableFrames <= 0) break
        val n = session.take(out, got * ch, spanFrames - got)
        if (n > 0) {
          got += n
          continue
        }
        // The chain trails its input by its look-ahead plus the block it is filling.
        val target = fedFrames + (spanFrames - got) + session.lagFrames
        while (fedFrames < target && !sourceExhausted) {
          val want = max(target - fedFrames, 8_192)
          val src = fetch(fedFrames, want)
          if (src == null || src.isEmpty()) {
            if (fedFrames == 0) return null
            sourceExhausted = true
            session.finish()
            break
          }
          val read = src.size / ch
          val usable = min(read, want)
          if (usable <= 0) {
            failures++
            break
          }
          session.push(src, 0, usable, ch)
          fedFrames += usable
          if (usable < want) {
            // Short read: the source is running out. The chain's look-ahead is the clip's last audio.
            sourceExhausted = true
            session.finish()
          }
        }
        if (fedFrames < target && !sourceExhausted) {
          failures++
          if (got == 0 && failures > 1) return null
        }
      }
      if (got <= 0) return null
      return if (got == spanFrames) out else out.copyOf(got * ch)
    }
  }

  /**
   * Renders the WHOLE clip through a [Session] with [windowFrames]-sized windows, exactly the way the
   * timeline mixer consumes a track. Used by the parity test and by any caller that wants the
   * streaming result for a whole buffer; production goes through
   * [com.example.engine.export.AudioExportProcessor], which feeds the session window by window while
   * the mixer runs.
   */
  fun renderWhole(
    plan: Plan,
    pcm: ShortArray,
    channels: Int,
    sampleRate: Int,
    windowFrames: Int = 240_000
  ): ShortArray {
    val ch = channels.coerceAtLeast(1)
    val frames = pcm.size / ch
    if (frames <= 0) return ShortArray(0)
    val session = Session(plan, sampleRate, ch)
    val out = ShortArray(pcm.size)
    var written = 0
    var fed = 0
    // Deliberately off-grid window boundaries are the interesting case, so no rounding here.
    while (written < frames) {
      val windowEnd = min(frames, fed + windowFrames)
      while (fed < windowEnd) {
        val n = min(windowFrames, windowEnd - fed)
        session.push(pcm, fed * ch, n, ch)
        fed += n
      }
      if (fed >= frames) session.finish()
      // Drain whatever the chain has produced; if the block/latency lag holds samples back, feed
      // more of the clip (that is what the mixer does by decoding ahead) instead of shifting output.
      while (true) {
        val n = session.take(out, written * ch, frames - written)
        if (n <= 0) break
        written += n
        if (written >= frames) break
      }
      if (written < frames && fed >= frames) {
        // finish() could not produce the remainder - a real defect, not a slow feed.
        throw IllegalStateException(
          "EffectChainStream finished but produced $written of $frames frames " +
            "(latency=${session.latencyFrames})"
        )
      }
    }
    return out
  }
}
