package com.example.engine.timeline

import com.example.domain.model.AudioClip
import com.example.domain.model.Timeline
import com.example.engine.audio.AudioWaveformManager

/**
 * XC-14 (incremental god-class extraction): the shared candidate-selection, waveform-resolution
 * and peak/silence lookup steps of [com.example.engine.TimelineEngine]'s
 * `jumpToNextAudioPeak` / `jumpToPrevAudioPeak` / `jumpToNextAudioSilence` / `jumpToPrevAudioSilence`
 * navigation. Pure with respect to the engine: the timeline and current playhead position are
 * parameters, never engine state, so the engine keeps only the playhead threshold check and the
 * `seekTo` call. Every expression was moved verbatim from TimelineEngine, so behavior is unchanged.
 */
internal object TimelineAudioNav {

  /** Clips a forward jump may consider: the selected audio clip if any, else clips that end at/after the playhead. */
  fun candidatesForward(timeline: Timeline, selectedClipId: String?, currentMs: Long): List<AudioClip> =
    if (selectedClipId != null) {
      timeline.audioClips.filter { it.id == selectedClipId }
    } else {
      timeline.audioClips.filter { it.timelineStartMs + it.durationMs >= currentMs }
    }

  /** Clips a backward jump may consider: the selected audio clip if any, else clips started at/before the playhead, latest first. */
  fun candidatesBackward(timeline: Timeline, selectedClipId: String?, currentMs: Long): List<AudioClip> =
    if (selectedClipId != null) {
      timeline.audioClips.filter { it.id == selectedClipId }
    } else {
      timeline.audioClips.filter { it.timelineStartMs <= currentMs }.reversed()
    }

  /**
   * Display waveform of a clip: trimmed slice of the persisted samples, else the file-backed manager lookup.
   *
   * The persisted samples cover the WHOLE source file (every creator — addAudioClip, Record,
   * Text-to-Audio — stores the full-file extraction), so slicing them into the clip window must
   * divide by the real source length ([AudioClip.sourceTotalDurationMs]). Slicing with the trimmed
   * `durationMs` (the old code) mapped [sourceStartMs, sourceEndMs] against the wrong span, which
   * returned the FULL waveform for every right-trimmed clip and put peak/silence jump targets at
   * wrong timeline positions. Legacy clips without a recorded total fall back to their source
   * window span (exact for untrimmed clips, the previous behavior for trimmed ones).
   */
  fun waveformOf(clip: AudioClip): List<Float> =
    if (clip.waveformData.isNotEmpty()) {
      AudioWaveformManager.sliceForTrim(
        clip.waveformData,
        clip.sourceStartMs,
        clip.sourceEndMs,
        clip.sourceTotalDurationMs.takeIf { it > 0L }
          ?: maxOf(clip.sourceEndMs, clip.sourceStartMs + (clip.durationMs * clip.speed).toLong(), 1L)
      )
    } else {
      AudioWaveformManager.getOrGenerateWaveform(clip.id, clip.uri, clip.title, clip.durationMs)
    }

  /** Timeline position (ms) of the next rhythm peak in [clip] after the playhead, or null. */
  fun nextPeakTargetMs(clip: AudioClip, currentMs: Long): Long? {
    val analysis = AudioWaveformManager.analyzeWaveform(waveformOf(clip), clip.durationMs)
    val relPosMs = (currentMs - clip.timelineStartMs).coerceAtLeast(0L)
    val nextPeak = AudioWaveformManager.findNextPeak(relPosMs, analysis.peaks)
    return nextPeak?.let { clip.timelineStartMs + it.timeMs }
  }

  /** Timeline position (ms) of the previous rhythm peak in [clip] before the playhead, or null. */
  fun prevPeakTargetMs(clip: AudioClip, currentMs: Long): Long? {
    val analysis = AudioWaveformManager.analyzeWaveform(waveformOf(clip), clip.durationMs)
    val relPosMs = (currentMs - clip.timelineStartMs).coerceIn(0L, clip.durationMs)
    val prevPeak = AudioWaveformManager.findPrevPeak(relPosMs, analysis.peaks)
    return prevPeak?.let { clip.timelineStartMs + it.timeMs }
  }

  /** Timeline position (ms) of the start of the next silence interval in [clip], or null. */
  fun nextSilenceTargetMs(clip: AudioClip, currentMs: Long): Long? {
    val analysis = AudioWaveformManager.analyzeWaveform(waveformOf(clip), clip.durationMs)
    val relPosMs = (currentMs - clip.timelineStartMs).coerceAtLeast(0L)
    val nextSilence = AudioWaveformManager.findNextSilence(relPosMs, analysis.silenceRegions)
    return nextSilence?.let { clip.timelineStartMs + it.startMs }
  }

  /** Timeline position (ms) of the start of the previous silence interval in [clip], or null. */
  fun prevSilenceTargetMs(clip: AudioClip, currentMs: Long): Long? {
    val analysis = AudioWaveformManager.analyzeWaveform(waveformOf(clip), clip.durationMs)
    val relPosMs = (currentMs - clip.timelineStartMs).coerceIn(0L, clip.durationMs)
    val prevSilence = AudioWaveformManager.findPrevSilence(relPosMs, analysis.silenceRegions)
    return prevSilence?.let { clip.timelineStartMs + it.startMs }
  }
}
