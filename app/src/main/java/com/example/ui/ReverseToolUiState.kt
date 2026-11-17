package com.example.ui

import com.example.engine.media.reverse.ReverseAudioMode

/**
 * Everything the Reverse panel needs to draw, in one immutable snapshot.
 *
 * The reverse job is a real MediaCodec decode-encode pass (seconds, not milliseconds), so the UI
 * must be able to show: which clip is being processed, 0-100% progress with the current stage, a
 * Cancel button, a success message with the result facts, and a failure with the REAL reason plus a
 * Retry that re-runs the exact same request. No state here is faked: every field is written by
 * [StudioViewModel.startReverseSelectedClip] from the engine's own progress/result/exception.
 */
data class ReverseToolUiState(
  val isRunning: Boolean = false,
  val progress: Float = 0f,
  val stage: String = "",
  /** Clip the job started for (so the panel can show its name and keep other clips disabled). */
  val clipId: String? = null,
  val clipName: String = "",
  val audioMode: ReverseAudioMode = ReverseAudioMode.REVERSE,
  val error: String? = null,
  /** False for failures a retry cannot fix (no storage, unsupported source, too long). */
  val canRetry: Boolean = false,
  val successMessage: String? = null,
  val warnings: List<String> = emptyList(),
  /** True when the selected clip already points at a reversed artifact (restore is available). */
  val canRestoreOriginal: Boolean = false,
  val cancelRequested: Boolean = false
) {
  val percent: Int get() = (progress.coerceIn(0f, 1f) * 100f).toInt()
  val isBusy: Boolean get() = isRunning || progress > 0f
}

/** Panel-facing facts about the clip the Reverse tool would process. */
data class ReverseToolTarget(
  val clipId: String,
  val name: String,
  val durationMs: Long,
  val sourceDurationMs: Long,
  val width: Int,
  val height: Int,
  val frameRate: Float,
  val hasAudio: Boolean,
  val isReversedFlag: Boolean,
  /** True when this clip's media is already a reversed artifact produced by this tool. */
  val isBakedReversed: Boolean,
  val isLocked: Boolean
)
