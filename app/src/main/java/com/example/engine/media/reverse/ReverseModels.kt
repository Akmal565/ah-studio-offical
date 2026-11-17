package com.example.engine.media.reverse

/**
 * What happens to the audio of the clip that is being reversed.
 *
 * The video frames are ALWAYS reversed (that is what the tool does). Audio is a user choice
 * because reversed speech/music is not always wanted:
 *
 *  - [REVERSE]: every decoded PCM frame is written back to front, so the track plays backwards at
 *    its original speed and duration (no pitch change: this is sample-order reversal, NOT a
 *    negative playback rate).
 *  - [KEEP]: the original audio samples are copied unchanged into the reversed file, so the
 *    timeline keeps the same sound while the picture runs backwards.
 *  - [MUTE]: the reversed file is written without an audio track.
 */
enum class ReverseAudioMode(val label: String) {
  REVERSE("Reverse audio"),
  KEEP("Keep original audio"),
  MUTE("Mute audio");

  companion object {
    fun fromName(name: String?): ReverseAudioMode =
      entries.firstOrNull { it.name == name } ?: REVERSE
  }
}

/** Progress tick of a running reverse job: [fraction] in 0..1 plus a human readable [stage]. */
data class ReverseProgress(val fraction: Float, val stage: String) {
  val percent: Int get() = (fraction.coerceIn(0f, 1f) * 100f).toInt()
}

/** Everything the engine needs to reverse one clip window. */
data class ReverseRequest(
  /** Playable URI of the clip currently on the timeline (content://, file:// or a raw path). */
  val sourceUri: String,
  /** Source in-point (ms) of the clip window that must be reversed. */
  val windowStartMs: Long,
  /** Source out-point (ms) of the clip window that must be reversed. */
  val windowEndMs: Long,
  val audioMode: ReverseAudioMode = ReverseAudioMode.REVERSE,
  /** Display name used for the new clip name ("Clip name (reversed)"). */
  val displayName: String = "Clip",
  /** True when [windowStartMs]/[windowEndMs] came from a clip whose `isReversed` flag is set. */
  val sourceWasReversed: Boolean = false
) {
  val windowDurationMs: Long get() = (windowEndMs - windowStartMs).coerceAtLeast(1L)
}

/** The measurable result of a successful reversal. */
data class ReverseResult(
  val outputFile: java.io.File,
  val outputUri: String,
  val durationMs: Long,
  val frameCount: Int,
  val averageFrameRate: Float,
  val width: Int,
  val height: Int,
  /** Rotation metadata of the source, copied to the output container (frames stay coded). */
  val rotationDegrees: Int,
  val hasAudio: Boolean,
  val audioMode: ReverseAudioMode,
  val intermediateBytes: Long,
  val elapsedMs: Long,
  /** Non-fatal problems (e.g. "audio could not be reversed, the clip was written muted"). */
  val warnings: List<String> = emptyList()
)

/**
 * A reverse failure that must reach the user as a sentence (no stack traces, no silent no-op).
 * [retryable] tells the UI whether "Retry" can plausibly succeed (a full disk or an unsupported
 * codec will not fix itself, a busy codec or a cancelled preview grab might).
 */
/**
 * Machine-readable failure stage of a reverse job.
 *
 * The message of a [ReverseException] is what the user reads; the code is what the logs, the retry
 * policy and the UI use to decide whether a retry can possibly help and which pipeline stage failed
 * (decoder, encoder, muxer, storage, timeline apply).
 */
enum class ReverseErrorCode(val stage: String) {
  INVALID_SOURCE("source"),
  UNSUPPORTED_CODEC("decoder"),
  DECODER_INIT_FAILED("decoder"),
  DECODER_FAILED("decoder"),
  SURFACE_ONLY_DECODER("decoder"),
  ENCODER_INIT_FAILED("encoder"),
  ENCODER_FAILED("encoder"),
  UNSUPPORTED_COLOR_FORMAT("encoder"),
  CODEC_EXHAUSTED("codec"),
  STORAGE_FULL("storage"),
  LOW_MEMORY("memory"),
  MUXER_FAILED("muxer"),
  AUDIO_FAILED("audio"),
  OUTPUT_INVALID("validation"),
  FRAME_ORDER_INVALID("validation"),
  TIMELINE_APPLY_FAILED("timeline"),
  CANCELLED("cancelled"),
  UNKNOWN("unknown")
}

class ReverseException(
  message: String,
  cause: Throwable? = null,
  val retryable: Boolean = true,
  /** Which pipeline stage produced this failure (logs + UI recovery text). */
  val code: ReverseErrorCode = ReverseErrorCode.UNKNOWN
) : Exception(message, cause) {
  /** One line for logcat / the technical details section of the panel. */
  fun describe(): String = "[${code.name} stage=${code.stage} retryable=$retryable] ${message ?: ""}"
}

/**
 * The frame-ordering rules of a real reversal, kept pure so they are unit tested on the JVM
 * without a codec (see ReverseFrameOrderTest).
 *
 * Reversing a clip means: the LAST decoded frame is written FIRST. Timestamps are mirrored as
 * well, so a variable frame rate source keeps its exact frame spacing (mirrored) instead of being
 * flattened to a constant frame rate:
 *
 *     source pts: 0, 33, 66, 100, 133      (ms, VFR)
 *     output pts: 0, 33, 67, 100, 133      (mirrored; spacing preserved)
 */
object ReverseFrameOrder {

  /**
   * Presentation timestamps of the REVERSED sequence.
   *
   * Input are the decoded frames' presentation timestamps in DECODE/PLAY order (non-decreasing).
   * Output index j plays input frame (n - 1 - j) at time `(last - pts[n-1-j])`, so:
   *  - output frame 0 is the source's last frame, at time 0;
   *  - the gap after an output frame equals the gap that preceded its source frame, which is
   *    exactly the mirrored timing of a variable frame rate clip.
   *
   * Timestamps are forced to be strictly increasing (some encoders emit several frames with the
   * same timestamp; MediaMuxer rejects non-monotonic samples).
   */
  fun mirroredTimestampsUs(inputPtsUs: LongArray): LongArray {
    val n = inputPtsUs.size
    if (n == 0) return LongArray(0)
    if (n == 1) return longArrayOf(0L)
    val last = inputPtsUs[n - 1]
    val out = LongArray(n)
    for (j in 0 until n) {
      val src = n - 1 - j
      out[j] = (last - inputPtsUs[src]).coerceAtLeast(0L)
    }
    for (j in 1 until n) {
      if (out[j] <= out[j - 1]) out[j] = out[j - 1] + 1L
    }
    return out
  }

  /**
   * Average frames per second of a decoded frame list. Falls back to [fallbackFps] when the
   * timestamps are unusable (single frame / no duration).
   */
  fun averageFrameRate(ptsUs: LongArray, fallbackFps: Float = 30f): Float {
    if (ptsUs.size < 2) return fallbackFps.coerceIn(1f, 240f)
    val span = ptsUs.last() - ptsUs.first()
    if (span <= 0L) return fallbackFps.coerceIn(1f, 240f)
    val fps = ((ptsUs.size - 1) * 1_000_000.0 / span).toFloat()
    return if (fps.isFinite() && fps > 1f && fps < 241f) fps else fallbackFps.coerceIn(1f, 240f)
  }

  /** Frame duration implied by [fps], in microseconds (used for the last sample / single frames). */
  fun frameDurationUs(fps: Float): Long =
    (1_000_000.0 / fps.coerceIn(1f, 240f).toDouble()).toLong().coerceAtLeast(1L)

  /**
   * Rough size of the disk-backed intermediate frames for one reversal.
   *
   * Every decoded frame is stored as a 4:2:0 JPEG (the only lossy step besides the encoder, and
   * the price of never holding the whole clip in RAM). ~0.14 bytes per pixel at [quality] 90 is
   * the measured average for camera footage; it is deliberately conservative.
   */
  fun estimateIntermediateBytes(frames: Int, width: Int, height: Int, quality: Int): Long {
    if (frames <= 0 || width <= 0 || height <= 0) return 0L
    val perPixel = when {
      quality >= 92 -> 0.20
      quality >= 88 -> 0.15
      quality >= 80 -> 0.11
      else -> 0.08
    }
    return (frames.toDouble() * width.toDouble() * height.toDouble() * perPixel).toLong()
  }

  /**
   * Chooses the JPEG quality for the intermediate frames: the best quality whose estimate fits in
   * [availableBytes] while respecting [hardCapBytes]. Returns null when even the lowest quality
   * cannot fit - the caller must fail with a clear "not enough storage" message instead of
   * filling the device.
   */
  fun chooseQuality(
    frames: Int,
    width: Int,
    height: Int,
    availableBytes: Long,
    hardCapBytes: Long = 3_500_000_000L
  ): Int? {
    val budget = minOf(availableBytes, hardCapBytes).coerceAtLeast(0L)
    val ladder = intArrayOf(92, 88, 84, 80, 74)
    for (quality in ladder) {
      if (estimateIntermediateBytes(frames, width, height, quality) <= budget) return quality
    }
    return null
  }

  /**
   * Number of frames a window of [durationMs] is expected to hold at [fps] (at least 1). Used for
   * the storage pre-flight before a single frame has been decoded.
   */
  fun expectedFrameCount(durationMs: Long, fps: Float): Int {
    val perSecond = fps.coerceIn(1f, 240f)
    val frames = (durationMs / 1000.0 * perSecond).toLong() + 1L
    // No arbitrary frame ceiling: how many frames one reversal can hold is decided by the device's
    // real free space / codec limits in ReverseFrameStoragePlanner, never by a magic constant.
    return frames.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
  }
}

/**
 * Sample-order reversal for interleaved 16-bit PCM.
 *
 * The unit of reversal is a FRAME (one sample of every channel), never a single short: swapping
 * shorts blindly would swap the left and right channels of a stereo track and destroy the image.
 * Duration, sample rate and channel count are untouched, so a reversed track stays in sync with
 * the reversed picture and no resampling/pitch change is involved.
 */
object ReverseAudioSamples {

  /** Reverses [frames] PCM frames in place, keeping channel interleaving intact. */
  fun reverseFramesInPlace(pcm: ShortArray, channels: Int, frames: Int = pcm.size / channels.coerceAtLeast(1)) {
    val ch = channels.coerceAtLeast(1)
    if (frames <= 1) return
    var head = 0
    var tail = (frames - 1) * ch
    while (head < tail) {
      for (c in 0 until ch) {
        val tmp = pcm[head + c]
        pcm[head + c] = pcm[tail + c]
        pcm[tail + c] = tmp
      }
      head += ch
      tail -= ch
    }
  }

  /**
   * Source block to read for output block [outputBlock] when walking a PCM stream of
   * [totalFrames] frames backwards in blocks of [blockFrames].
   *
   * @return the frame index of the block's FIRST (lowest) source frame and how many frames that
   *   block holds. Output block 0 is the LAST source block.
   */
  fun sourceBlockFor(
    totalFrames: Long,
    outputBlock: Int,
    blockFrames: Int
  ): Pair<Long, Int> {
    if (totalFrames <= 0L || blockFrames <= 0) return 0L to 0
    val block = blockFrames.coerceAtLeast(1)
    val blocks = ((totalFrames + block - 1) / block).toInt()
    if (outputBlock < 0 || outputBlock >= blocks) return 0L to 0
    val lastIndex = blocks - 1 - outputBlock
    val start = lastIndex.toLong() * block
    val count = (totalFrames - start).coerceAtMost(block.toLong()).toInt()
    return start to count
  }
}

/**
 * How the decoded frames of one reversal are kept between the decode pass and the encode pass.
 *
 * The reversal never holds the clip in RAM, so every decoded picture has to survive somewhere until
 * the encoder consumes it back to front. The three options trade size against fidelity:
 *
 *  - [RAW_YUV420]: the decoder's own 4:2:0 picture, byte for byte (lossless, largest, fastest - no
 *    bitmap round trip at all);
 *  - [PNG]: lossless compression of the same picture (smaller than raw, slower);
 *  - [JPEG]: the only lossy option, and therefore the LAST resort, used only when the clip is too
 *    big for either lossless store; the user is told about it in the result warnings.
 */
enum class ReverseFrameStorage(val label: String, val lossless: Boolean) {
  RAW_YUV420("raw YUV 4:2:0", true),
  PNG("lossless PNG", true),
  JPEG("JPEG", false)
}

/** Chosen intermediate format for one reversal plus its size estimate. */
data class FrameStoragePlan(
  val storage: ReverseFrameStorage,
  val quality: Int,
  val estimatedBytes: Long
) {
  val lossless: Boolean get() = storage.lossless
}

/**
 * Picks the intermediate frame format from the device's REAL free space instead of a fixed frame
 * ceiling: prefer lossless raw YUV, then lossless PNG, and only then (with a warning) JPEG.
 *
 * Pure math, so the policy is unit tested on the JVM (ReverseFrameOrderTest).
 */
object ReverseFrameStoragePlanner {

  /** Bytes of one raw 4:2:0 frame. */
  fun rawFrameBytes(width: Int, height: Int): Long {
    if (width <= 0 || height <= 0) return 0L
    return (width.toLong() * height.toLong() * 3L) / 2L
  }

  /**
   * Conservative size estimate for [frames] pictures stored as [storage].
   *
   * PNG of camera footage is measured around 0.6-0.9 bytes per pixel; 0.8 is deliberately on the
   * safe side because running out of space mid-job wastes the whole pass.
   */
  fun estimateBytes(
    storage: ReverseFrameStorage,
    frames: Int,
    width: Int,
    height: Int,
    quality: Int = 92
  ): Long {
    if (frames <= 0 || width <= 0 || height <= 0) return 0L
    return when (storage) {
      ReverseFrameStorage.RAW_YUV420 -> frames.toLong() * rawFrameBytes(width, height)
      ReverseFrameStorage.PNG ->
        (frames.toDouble() * width.toDouble() * height.toDouble() * 0.8).toLong()
      ReverseFrameStorage.JPEG -> ReverseFrameOrder.estimateIntermediateBytes(frames, width, height, quality)
    }
  }

  /**
   * Best intermediate format for [frames] pictures of [width]x[height] inside [availableBytes].
   *
   * Only 85% of the free space is offered to the intermediates, so the encoder + muxer still have
   * room for the real output file. Returns null when even the lowest quality JPEG cannot fit - the
   * caller must then fail with a clear storage message instead of filling the device.
   *
   * [allowLossy] exists for callers that prefer a failure over a lossy intermediate.
   */
  fun plan(
    frames: Int,
    width: Int,
    height: Int,
    availableBytes: Long,
    allowLossy: Boolean = true
  ): FrameStoragePlan? {
    if (frames <= 0 || width <= 0 || height <= 0) return null
    val budget = (availableBytes * 0.85).toLong().coerceAtLeast(0L)
    if (budget <= 0L) return null

    for (lossless in listOf(ReverseFrameStorage.RAW_YUV420, ReverseFrameStorage.PNG)) {
      val estimate = estimateBytes(lossless, frames, width, height)
      if (estimate in 1..budget) {
        return FrameStoragePlan(storage = lossless, quality = 100, estimatedBytes = estimate)
      }
    }
    if (!allowLossy) return null
    val quality = ReverseFrameOrder.chooseQuality(
      frames = frames,
      width = width,
      height = height,
      availableBytes = budget,
      hardCapBytes = budget
    ) ?: return null
    return FrameStoragePlan(
      storage = ReverseFrameStorage.JPEG,
      quality = quality,
      estimatedBytes = estimateBytes(ReverseFrameStorage.JPEG, frames, width, height, quality)
    )
  }
}
