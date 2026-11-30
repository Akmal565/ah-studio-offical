package com.example.engine.timeline

import com.example.domain.model.Timeline
import com.example.domain.model.TrackType
import com.example.domain.model.VideoClip
import com.example.engine.SelectedTrackElement
import com.example.engine.TransitionTimingInfo

/**
 * Shared start-inclusive / end-exclusive clip activity test used by preview, playback and export
 * so a layer never appears for one extra millisecond on the paused preview that export omits.
 */
object TimelineClipVisibility {
  /** Toggle exactly one stored flag. Retain timing, lanes and painter rank, including while hidden. */
  fun toggle(t: Timeline, id: String): Timeline = when (t.trackElementFor(id)) {
    is SelectedTrackElement.Video -> t.copy(videoClips = t.videoClips.map { if (it.id == id) it.copy(isHidden = !it.isHidden) else it })
    is SelectedTrackElement.Overlay -> t.copy(overlayClips = t.overlayClips.map { if (it.id == id) it.copy(isHidden = !it.isHidden) else it })
    is SelectedTrackElement.Text -> t.copy(textClips = t.textClips.map { if (it.id == id) it.copy(isHidden = !it.isHidden) else it })
    is SelectedTrackElement.Sticker -> t.copy(stickerClips = t.stickerClips.map { if (it.id == id) it.copy(isHidden = !it.isHidden) else it })
    is SelectedTrackElement.Shape -> t.copy(shapeClips = t.shapeClips.map { if (it.id == id) it.copy(isHidden = !it.isHidden) else it })
    is SelectedTrackElement.Effect -> t.copy(effectClips = t.effectClips.map { if (it.id == id) it.copy(isHidden = !it.isHidden) else it })
    is SelectedTrackElement.Audio -> t.copy(audioClips = t.audioClips.map { if (it.id == id) it.copy(isHidden = !it.isHidden) else it })
    SelectedTrackElement.None -> t
  }

  fun isActiveAt(positionMs: Long, timelineStartMs: Long, durationMs: Long): Boolean {
    val endMs = timelineStartMs + durationMs
    return positionMs >= timelineStartMs && positionMs < endMs
  }

  fun mainAt(timeline: Timeline, posMs: Long): VideoClip? {
    if (timeline.trackSettings[TrackType.MAIN_VIDEO]?.isHidden == true) return null
    return timeline.videoClips.firstOrNull { !it.isHidden && isActiveAt(posMs, it.timelineStartMs, it.durationMs) }
  }

  fun overlaysAt(timeline: Timeline, posMs: Long): List<VideoClip> {
    if (timeline.trackSettings[TrackType.OVERLAY]?.isHidden == true) return emptyList()
    return timeline.overlayClips.filter { !it.isHidden && isActiveAt(posMs, it.timelineStartMs, it.durationMs) }
  }

  fun transitionAt(timeline: Timeline, posMs: Long): TransitionTimingInfo? {
    if (timeline.trackSettings[TrackType.MAIN_VIDEO]?.isHidden == true) return null
    for (transition in timeline.transitions) {
      // clipIndexBefore identifies a cut on the temporal main track, NOT a painter-order index.
      val before = timeline.videoClips.getOrNull(transition.clipIndexBefore) ?: continue
      val after = timeline.videoClips.getOrNull(transition.clipIndexBefore + 1) ?: continue
      if (before.isHidden || after.isHidden) continue
      val start = before.timelineStartMs + before.durationMs - transition.durationMs / 2
      if (isActiveAt(posMs, start, transition.durationMs)) {
        return TransitionTimingInfo(transition, start, start + transition.durationMs, transition.durationMs,
          (posMs - start).toFloat() / transition.durationMs, before, after)
      }
    }
    return null
  }
}
