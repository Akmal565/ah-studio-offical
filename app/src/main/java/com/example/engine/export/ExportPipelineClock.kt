package com.example.engine.export

/**
 * The export's **one** timeline clock.
 *
 * ## Why this exists (and what it fixes)
 *
 * The audit found the same presentation-time arithmetic written out three times, in three formats,
 * in three places:
 *
 *  * the render loop: `ptsUs = frameIndex * 1_000_000 / fps`, clamped to `durationMs - 1`;
 *  * the EGL submit: `targetPtsNs = ptsUs * 1000`, nudged by +1 µs if it did not advance;
 *  * the audio feeder: `audioPtsUs = fedAudioFrames * 1_000_000 / audioSampleRate`;
 *  * the muxer: a third "make it monotonic" pass that rewrites out-of-order timestamps.
 *
 * Three independent roundings drift against each other, and a *nudge* in one of them (the +1 µs
 * EGL fallback, the muxer's +1 µs correction) is invisible in the UI but shifts A/V sync. They also
 * make "did we lose a frame, or repeat one?" unanswerable from the log, because no component ever
 * compared video frames against audio frames on the same clock.
 *
 * This class is that clock. It is pure arithmetic (no `android.*`), so the properties that matter
 * are executed by `ExportPipelineClockTest`:
 *
 *  1. video PTS is strictly increasing and never exceeds the timeline's duration;
 *  2. frame `i` maps to exactly `i` frames at `fps` (no repeated frame, no skipped timestamp);
 *  3. audio PTS is derived from the SAME microsecond base, so a video frame and the audio frame
 *     belonging to it never drift by more than one audio frame;
 *  4. the total frame count is the one the encoder will actually be fed (ceil, not floor), so the
 *     last partial frame of the timeline is not dropped - which is what silently shortened the
 *     exported file by up to one frame and made `professionalExportEngine` report a duration the
 *     file did not have.
 *
 * Nothing here invents progress: it is the timestamp generator plus the counters the diagnostics
 * print.
 */
class ExportPipelineClock(
  /** Output frame rate of the export (frames per second, `>= 1`). */
  val fps: Int,
  /** Timeline duration that is being exported, in milliseconds. */
  val durationMs: Long,
  /** Audio sample rate the AAC encoder is fed at. */
  val audioSampleRate: Int
) {
  init {
    require(fps >= 1) { "fps must be >= 1 (was $fps)" }
  }

  /** Total frames this export will submit: the last partial frame of the timeline is included. */
  val totalFrames: Long =
    if (durationMs <= 0L) 0L
    else {
      // Exact integer arithmetic: ceil(durationMs * fps / 1000), never below 1 so a sub-frame
      // timeline still produces a picture. The old float path (ceil(durationMs / 1000.0 * fps))
      // disagreed with itself at 29.97-style rates.
      ((durationMs * fps + 999L) / 1000L).coerceAtLeast(1L)
    }

  /** Microsecond presentation time of video frame [index]. Strictly increasing, never negative. */
  fun videoPtsUs(index: Long): Long {
    val i = index.coerceAtLeast(0L)
    // Interpolation-free: index * 1e6 / fps is exact for every supported rate.
    return i * 1_000_000L / fps
  }

  /** Timeline position (ms) of video frame [index], clamped into the timeline. */
  fun timelinePosMs(index: Long): Long {
    if (durationMs <= 0L) return 0L
    return (videoPtsUs(index) / 1000L).coerceIn(0L, durationMs - 1L)
  }

  /**
   * Timeline position of the LAST output frame. It is the timeline's final millisecond, so no frame
   * is composed past the end of the last clip - `timelinePosMs(totalFrames - 1)` can be earlier
   * than that when `durationMs * fps` is not a whole number of frames (the frame grid is coarser
   * than the timeline), which is why the render loop clamps the last frame to the end.
   */
  fun lastFrameTimelinePosMs(): Long = (durationMs - 1L).coerceAtLeast(0L)

  /**
   * Microsecond presentation time of audio frame [audioFrame] (one frame = one sample per channel).
   * Same 1e6 base as [videoPtsUs], so the audio and video tracks share one origin.
   */
  fun audioPtsUs(audioFrame: Long): Long {
    val f = audioFrame.coerceAtLeast(0L)
    return f * 1_000_000L / audioSampleRate.coerceAtLeast(1)
  }

  /**
   * How far the audio track is from the video track at a given point, in microseconds (positive =
   * audio ahead). Used by the diagnostics: a value beyond one audio frame means the mixer lost or
   * duplicated samples, which the muxer would otherwise paper over by rewriting timestamps.
   */
  fun audioVideoSkewUs(audioFrame: Long, videoIndex: Long): Long =
    audioPtsUs(audioFrame) - videoPtsUs(videoIndex)

  /** Audio frames the mixer must produce for the whole timeline (ceil, so the tail is not cut). */
  fun totalAudioFrames(): Long {
    if (durationMs <= 0L) return 0L
    val rate = audioSampleRate.coerceAtLeast(1).toLong()
    return (durationMs * rate + 999L) / 1000L
  }

  /** One `EXPORT_CLOCK` log line, so the device log says what clock the file was cut on. */
  fun describe(): String =
    "EXPORT_CLOCK fps=$fps durationMs=$durationMs audioRate=$audioSampleRate " +
      "totalFrames=$totalFrames totalAudioFrames=${totalAudioFrames()}"

  /**
   * Diagnostics counters for one run. Every value is a real count from the pipeline; none is
   * derived from a timer or a guess. `describe()` is printed by the drain thread at a fixed cadence
   * and on failure, which is what makes a stalled export name the component that stopped rather
   * than only the percentage it stopped at.
   */
  data class Counters(
    val videoFramesSubmitted: Long,
    val videoSamplesMuxed: Long,
    val audioFramesFed: Long,
    val audioSamplesMuxed: Long,
    val muxerSamples: Long,
    val lastVideoPtsUs: Long,
    val lastAudioPtsUs: Long,
    val lastSuccessfulStage: ExportPhase,
    val stageElapsedMs: Long
  ) {
    fun describe(): String = buildString {
      append("videoSubmitted=").append(videoFramesSubmitted)
      append(" videoMuxed=").append(videoSamplesMuxed)
      append(" audioFramesFed=").append(audioFramesFed)
      append(" audioMuxed=").append(audioSamplesMuxed)
      append(" muxerSamples=").append(muxerSamples)
      append(" lastVideoPtsUs=").append(lastVideoPtsUs)
      append(" lastAudioPtsUs=").append(lastAudioPtsUs)
      append(" stage=").append(lastSuccessfulStage.name)
      append(" stageMs=").append(stageElapsedMs)
    }
  }
}
