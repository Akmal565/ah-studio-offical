package com.example.engine.timeline

/**
 * Single source of truth for clip-creation defaults and playhead bounds. Every value here
 * used to live as an inline literal duplicated across TimelineEngine, TimelineTrackManager,
 * CompoundClipOps, SingleClockPreviewCompositor, TimelineSnapshots and TimelineSyncManager,
 * where the copies had already started drifting apart (e.g. two different volume caps for
 * the same domain). Speed floors live in [ClipTrimMath]; volume caps next to the operations
 * that own them.
 */
object TimelineDefaults {
  /** Duration of a newly created video/overlay/text/sticker/shape clip. */
  const val DEFAULT_CLIP_DURATION_MS = 3000L

  /** Duration of a newly created audio clip. */
  const val DEFAULT_AUDIO_CLIP_DURATION_MS = 5000L

  /** Canvas size recorded for a newly added video/overlay clip when none is known yet. */
  const val DEFAULT_CLIP_WIDTH = 1920
  const val DEFAULT_CLIP_HEIGHT = 1080

  /** MIME type recorded for newly added video clips. */
  const val DEFAULT_VIDEO_MIME = "video/mp4"

  /** Project fps assumed wherever no explicit fps was configured. */
  const val DEFAULT_TIMELINE_FPS = 30

  /** How far the playhead may travel past the last clip before it is clamped. */
  const val PLAYHEAD_PAST_END_PAD_MS = 10000L

  /** Loudest base volume the editor UI and engine write into a video/overlay clip state. */
  const val MAX_CLIP_VOLUME = 3.0f

  /** Loudest base volume the audio-clip operations write into an audio clip's state. */
  const val MAX_AUDIO_CLIP_VOLUME = 2f
}
