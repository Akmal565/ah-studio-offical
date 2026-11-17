package com.example.engine.timeline

import com.example.domain.model.Timeline
import com.example.domain.model.TrackType

/** The shared clip-lane lock rule, independent of the track manager's UI lane projection. */
object TimelineTrackLocks {
  fun isLocked(timeline: Timeline, trackType: TrackType, trackIndex: Int = 0): Boolean {
    if (timeline.trackSettings[trackType]?.isLocked == true) return true
    return timeline.tracks.firstOrNull {
      it.trackType == trackType && it.zOrder == trackIndex
    }?.isLocked == true
  }
}
