package com.example.engine

import com.example.domain.model.*
import android.util.Log
import com.example.engine.audio.AutoDucking
import com.example.engine.audio.DuckEnvelopePoint
import com.example.engine.audio.SpeechInterval
import com.example.engine.history.TimelineAction
import com.example.engine.history.TimelineActionManager
import com.example.engine.history.TimelineActionType
import com.example.engine.timeline.CompoundClipOps
import com.example.engine.timeline.ClipTrimMath
import com.example.engine.timeline.TransitionDurationLimits
import com.example.engine.timeline.ClipView
import com.example.engine.timeline.TimelineClipQueries
import com.example.engine.timeline.TimelineFrameMath
import com.example.engine.timeline.TimelineAudioNav
import com.example.engine.timeline.TimelineSelection
import com.example.engine.timeline.TimelineSourceEdits
import com.example.engine.timeline.TimelineSplitEngine
import com.example.engine.timeline.TimelineRangeOps
import com.example.engine.timeline.ClipAttributes
import com.example.engine.timeline.AttributeGroup
import com.example.engine.captions.CaptionWordOps
import com.example.engine.captions.SpeechCleanup
import com.example.engine.ai.reframe.AutoReframePlanner
import com.example.engine.ai.reframe.ReframeKey
import com.example.engine.timeline.TimelineTrackCommands
import com.example.engine.timeline.TimelineDefaults
import com.example.engine.timeline.TimelineTrackRules
import com.example.engine.timeline.trackElementFor
import com.example.engine.timeline.clipIdOrNull
import com.example.engine.timeline.clipView
import com.example.engine.timeline.edit.TimelineClipEdits
import com.example.engine.timeline.withClipsShifted
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.sample
import java.util.UUID
import kotlin.math.roundToLong

class TimelineEngine : com.example.engine.integration.UnifiedAdvancedTimeline {

  companion object {
    private const val TAG = "TimelineEngine"

    /** Microseconds -> milliseconds (truncating). Inline, so hot-path reads allocate nothing. */
    @JvmStatic
    inline fun usToMs(us: Long): Long = us / 1_000L

    /** Milliseconds -> microseconds. */
    @JvmStatic
    inline fun msToUs(ms: Long): Long = ms * 1_000L

    /** Suffix the Reverse tool appends to the clip name, so a reversed clip is recognisable. */
    const val REVERSED_NAME_SUFFIX = " (reversed)"
  }

  // UnifiedAdvancedTimeline integration
  override val timelineSnapshot: Timeline
    get() = _timeline.value

  override val playheadMs: Long
    get() = _currentPositionMs.value

  override val fps: Int
    get() = _timelineFps.value

  override fun totalDurationMs(): Long = _timeline.value.totalDurationMs

  override fun snapPoints(): List<Long> = getAllCutPositions()

  fun asUnifiedTimeline(): com.example.engine.integration.UnifiedAdvancedTimeline = this

  @PublishedApi
  internal val stateLock = java.util.concurrent.locks.ReentrantLock()

  /**
   * XC-06 contract: EVERY read-modify-write of [_timeline] must run inside [withStateLock].
   * The write itself (`_timeline.value = ...`) is atomic per assignment, but the read-copy-write
   * sequence is not - interleaved writers from different threads lose updates. All mutators in
   * this file wrap their whole mutation in [withStateLock] for exactly this reason (see
   * addOverlayClip's Dispatchers.Default note below); a plain MutableStateFlow.update{} CAS loop
   * is deliberately NOT used because these are multi-step operations (history record + element
   * lookup + list map + selection) that must stay atomic as a whole, which update{} cannot
   * guarantee. If you add a new timeline mutator, wrap it in [withStateLock].
   */
  inline fun <T> withStateLock(block: () -> T): T {
    stateLock.lock()
    try {
      return block()
    } finally {
      stateLock.unlock()
    }
  }

  private val _timeline = MutableStateFlow(Timeline())
  val timeline: StateFlow<Timeline> = _timeline.asStateFlow()

  init {
    // lets expressions / bone rigs (ClipMotionEngine) read the live project
    com.example.engine.motion.ClipMotionRuntime.timelineProvider = { _timeline.value }
  }

  // --- Playhead: single source of truth ---------------------------------------------------
  //
  // `_playheadUs` is the ONLY mutable playhead state. Every write goes through
  // [commitPlayheadUs], which callers invoke while holding [stateLock]. Milliseconds and frame
  // indices are DERIVED from it on read. The old code wrote the ms and us flows as two separate
  // emissions, so collectors could observe them half-updated and each tick woke both.
  private val _playheadUs = MutableStateFlow(0L)

  /** Playhead in microseconds. Emits on every change; use for precise timing math. */
  val currentPositionUs: StateFlow<Long> = _playheadUs.asStateFlow()

  /**
   * Playhead in milliseconds, derived from [currentPositionUs]. It emits only when the MILLISECOND
   * value changes, so sub-millisecond hardware ticks do not wake its collectors.
   */
  val currentPositionMs: StateFlow<Long> = MappedStateFlow(_playheadUs) { usToMs(it) }

  /** Internal read alias, so existing engine code keeps reading the derived millisecond value. */
  private val _currentPositionMs: StateFlow<Long>
    get() = currentPositionMs

  /** Authoritative playhead in microseconds (lock-free read). */
  val playheadUs: Long
    get() = _playheadUs.value

  /** The single write path for the playhead. Callers must hold [stateLock]. */
  private fun commitPlayheadUs(posUs: Long) {
    _playheadUs.value = posUs
  }

  private fun setInternalPositionMs(posMs: Long) = commitPlayheadUs(msToUs(posMs))

  private val _isPlaying = MutableStateFlow(false)
  val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

  private val _isScrubbing = MutableStateFlow(false)
  val isScrubbing: StateFlow<Boolean> = _isScrubbing.asStateFlow()

  private val _isPlaybackSyncing = MutableStateFlow(false)
  val isPlaybackSyncing: StateFlow<Boolean> = _isPlaybackSyncing.asStateFlow()

  private val selection = TimelineSelection { _timeline.value }

  private val _selectedElement = selection.selectedElementState
  val selectedElement: StateFlow<SelectedTrackElement> = selection.selectedElement

  private val _isMultiSelectMode = selection.multiSelectModeState
  val isMultiSelectMode: StateFlow<Boolean> = selection.isMultiSelectMode

  private val _selectedClipIds = selection.selectedClipIdsState
  val selectedClipIds: StateFlow<Set<String>> = selection.selectedClipIds

  private val _selectedKeyframeIds = MutableStateFlow<Set<String>>(emptySet())
  val selectedKeyframeIds: StateFlow<Set<String>> = _selectedKeyframeIds.asStateFlow()

  private var keyframeClipboard: List<ClipKeyframe> = emptyList()

  private val _snapIndicatorMs = MutableStateFlow<Long?>(null)
  val snapIndicatorMs: StateFlow<Long?> = _snapIndicatorMs.asStateFlow()

  private val _clipboardClips = MutableStateFlow<List<Any>>(emptyList())
  val clipboardClips: StateFlow<List<Any>> = _clipboardClips.asStateFlow()

  private val _timelineZoom = MutableStateFlow(1.0f) // 0.25f to 8.0f
  val timelineZoom: StateFlow<Float> = _timelineZoom.asStateFlow()

  private val _isSnappingEnabled = MutableStateFlow(true)
  val isSnappingEnabled: StateFlow<Boolean> = _isSnappingEnabled.asStateFlow()

  private val _isMagneticEnabled = MutableStateFlow(true)
  val isMagneticEnabled: StateFlow<Boolean> = _isMagneticEnabled.asStateFlow()

  private val _timelineFps = MutableStateFlow(30)
  val timelineFps: StateFlow<Int> = _timelineFps.asStateFlow()

  private val _isFrameSnapping = MutableStateFlow(false)
  val isFrameSnapping: StateFlow<Boolean> = _isFrameSnapping.asStateFlow()

  // Track synchronization (All tracks move and edit together synchronously with CTI)
  private val _isTracksSyncEnabled = MutableStateFlow(true)
  val isTracksSyncEnabled: StateFlow<Boolean> = _isTracksSyncEnabled.asStateFlow()

  fun setTracksSyncEnabled(enabled: Boolean) = withStateLock {
    _isTracksSyncEnabled.value = enabled
  }

  fun toggleTracksSync() = withStateLock {
    _isTracksSyncEnabled.value = !_isTracksSyncEnabled.value
  }

  // Undo / Redo history & Timeline Action State Management
  val actionManager = TimelineActionManager(maxHistorySize = 50)
  val canUndo: StateFlow<Boolean> = actionManager.canUndo
  val canRedo: StateFlow<Boolean> = actionManager.canRedo
  val lastAction: StateFlow<TimelineAction?> = actionManager.lastAction
  val undoActionTitle: StateFlow<String?> = actionManager.undoActionTitle
  val redoActionTitle: StateFlow<String?> = actionManager.redoActionTitle
  val actionHistory: StateFlow<List<TimelineAction>> = actionManager.actionHistory
  val actionStatusMessage: StateFlow<String?> = actionManager.statusMessage

  fun loadTimeline(newTimeline: Timeline) = withStateLock {
    recordHistory()
    _timeline.value = newTimeline
    setInternalPositionMs(0L)
    selection.select(SelectedTrackElement.None)
    _selectedClipIds.value = emptySet()
  }

  /** Replace the timeline as an undoable edit WITHOUT resetting playhead or selection (unlike loadTimeline). */
  fun replaceTimelineKeepingState(newTimeline: Timeline) = withStateLock {
    recordHistory()
    _timeline.value = newTimeline
    validateSelectionAfterHistoryChange()
  }

  fun setTimelineFps(fps: Int) = withStateLock {
    _timelineFps.value = fps.coerceIn(12, 120)
  }

  fun toggleFrameSnapping() = withStateLock {
    _isFrameSnapping.value = !_isFrameSnapping.value
  }

  fun setFrameSnapping(enabled: Boolean) = withStateLock {
    _isFrameSnapping.value = enabled
  }

  // --- Frame Accurate Math Helpers (see TimelineFrameMath) ---

  fun timeToFrame(timeMs: Long, fps: Int): Long = TimelineFrameMath.timeToFrame(timeMs, fps)

  override fun timeToFrame(timeMs: Long): Long = timeToFrame(timeMs, _timelineFps.value)

  fun frameToTime(frameIndex: Long, fps: Int): Long = TimelineFrameMath.frameToTime(frameIndex, fps)

  override fun frameToTime(frameIndex: Long): Long = frameToTime(frameIndex, _timelineFps.value)

  fun alignToFrame(timeMs: Long, fps: Int = _timelineFps.value): Long = TimelineFrameMath.alignToFrame(timeMs, fps)

  fun frameDurationMs(fps: Int = _timelineFps.value): Long = TimelineFrameMath.frameDurationMs(fps)

  fun frameDurationUs(fps: Int = _timelineFps.value): Long = TimelineFrameMath.frameDurationUs(fps)

  fun timeUsToFrame(timeUs: Long, fps: Int = _timelineFps.value): Long = TimelineFrameMath.timeUsToFrame(timeUs, fps)

  fun frameToTimeUs(frameIndex: Long, fps: Int = _timelineFps.value): Long = TimelineFrameMath.frameToTimeUs(frameIndex, fps)

  /** Frame index of the playhead, derived from the microsecond source of truth. */
  fun currentFrame(fps: Int = _timelineFps.value): Long = timeUsToFrame(_playheadUs.value, fps)

  fun totalFrames(fps: Int = _timelineFps.value): Long = timeToFrame(_timeline.value.totalDurationMs, fps)

  fun formatTimecode(timeMs: Long, fps: Int = _timelineFps.value): String = TimelineFrameMath.formatTimecode(timeMs, fps)

  // --- CTI Playhead, Scrubbing & Hardware Sync Operations ---

  fun setPosition(positionMs: Long, snap: Boolean = _isSnappingEnabled.value) = withStateLock {
    commitPlayheadUs(msToUs(resolvePositionMs(positionMs, snap)))
  }

  fun setPositionUs(positionUs: Long, snap: Boolean = _isSnappingEnabled.value) = withStateLock {
    val requestedMs = usToMs(positionUs)
    val resolvedMs = resolvePositionMs(requestedMs, snap)
    // Keep the caller's sub-millisecond precision unless snapping moved the target. The old code
    // wrote Us only when the ms value happened to match, so a snapped target left Us stale.
    val resolvedUs = if (resolvedMs == requestedMs) {
      positionUs.coerceIn(0L, maxOf(_timeline.value.totalDurationMs + TimelineDefaults.PLAYHEAD_PAST_END_PAD_MS, TimelineDefaults.PLAYHEAD_PAST_END_PAD_MS) * 1000L)
    } else {
      msToUs(resolvedMs)
    }
    commitPlayheadUs(resolvedUs)
  }

  /**
   * Resolves a requested playhead time (ms) against frame snapping, object snapping and bounds.
   * Shared by [setPosition] and [setPositionUs] so both follow identical rules.
   * Callers must hold [stateLock].
   */
  private fun resolvePositionMs(positionMs: Long, snap: Boolean): Long {
    val total = _timeline.value.totalDurationMs
    val targetPos = if (_isFrameSnapping.value && snap) {
      alignToFrame(positionMs, _timelineFps.value)
    } else {
      positionMs
    }
    val snapped = if (snap) snapPosition(targetPos) else targetPos
    val maxAllowed = maxOf(total + TimelineDefaults.PLAYHEAD_PAST_END_PAD_MS, TimelineDefaults.PLAYHEAD_PAST_END_PAD_MS)
    return snapped.coerceIn(0L, maxAllowed)
  }

  // --- Scrubbing -----------------------------------------------------------------------------
  //
  // Scrub positions are TRANSIENT. They write only the playhead (and the snap indicator). They
  // never touch `_timeline` or the undo history, so a drag cannot create undoable project state.
  // The engine publishes exact positions. Consumers that render at UI rate should collect
  // [sampledPositionMs], which batches a fast drag into at most one emission per sample period.
  // This keeps `.value` exact for edit operations that run during a gesture.

  fun beginScrubbing() = withStateLock {
    _isScrubbing.value = true
    pause()
  }

  fun startScrubbing() = beginScrubbing()

  fun scrubTo(positionMs: Long, snap: Boolean = _isSnappingEnabled.value) = withStateLock {
    setPosition(positionMs, snap)
  }

  fun scrubToUs(positionUs: Long, snap: Boolean = _isSnappingEnabled.value) = withStateLock {
    setPositionUs(positionUs, snap)
  }

  fun endScrubbing(finalPositionMs: Long? = null) = withStateLock {
    val target = finalPositionMs ?: _currentPositionMs.value
    setPosition(target, snap = _isSnappingEnabled.value)
    _isScrubbing.value = false
    clearSnapIndicator()
  }

  fun stopScrubbing(finalPositionMs: Long? = null) = endScrubbing(finalPositionMs)

  // --- Hardware playback sync ----------------------------------------------------------------

  /** Playback ticks dropped because the edit/scrub lock was busy (diagnostics). */
  private val droppedPlaybackTicks = java.util.concurrent.atomic.AtomicLong(0L)

  val droppedPlaybackTickCount: Long
    get() = droppedPlaybackTicks.get()

  /** Re-entrancy guard for playback writes. Guarded by [stateLock]. */
  private var playbackWriteInFlight = false

  /**
   * Hardware clock -> playhead, in milliseconds. Delegates to [updatePlayheadFromPlaybackUs].
   */
  fun updatePlayheadFromPlayback(positionMs: Long) = updatePlayheadFromPlaybackUs(msToUs(positionMs))

  /**
   * Hardware clock -> playhead (ExoPlayer / playback thread, called on every position tick).
   *
   * - Never blocks. If the edit or scrub lock is held, the tick is dropped and counted. The next
   *   tick corrects the position, so playback never waits behind an edit.
   * - Ignored unless playing. A paused or scrubbed user position stays authoritative.
   * - Non-reentrant. A write that re-enters on the same thread (for example from a collector
   *   running inline) is ignored, so it cannot recurse.
   * - Never calls back into the player, so it cannot dispatch a seek.
   */
  fun updatePlayheadFromPlaybackUs(positionUs: Long) {
    if (!stateLock.tryLock()) {
      droppedPlaybackTicks.incrementAndGet()
      return
    }
    try {
      if (!_isPlaying.value || playbackWriteInFlight) return
      playbackWriteInFlight = true
      try {
        val totalUs = msToUs(_timeline.value.totalDurationMs).coerceAtLeast(0L)
        commitPlayheadUs(positionUs.coerceIn(0L, totalUs))
      } finally {
        playbackWriteInFlight = false
      }
    } finally {
      stateLock.unlock()
    }
  }

  /**
   * Re-synchronises the authoritative position when pausing or settling playback. This is a rare
   * path, so it is the only playback-side write that toggles [isPlaybackSyncing].
   */
  fun syncAuthoritativePosition(positionMs: Long) = withStateLock {
    val total = _timeline.value.totalDurationMs
    val bounded = positionMs.coerceIn(0L, total.coerceAtLeast(0L))
    _isPlaybackSyncing.value = true
    try {
      commitPlayheadUs(msToUs(bounded))
    } finally {
      _isPlaybackSyncing.value = false
    }
  }

  /**
   * UI-rate playhead for sliders, timecode and CTI. Emits at most once per [periodMs], and only
   * when the millisecond value changes. Collect it in a leaf composable, not at the screen root,
   * so a tick recomposes only the leaf.
   */
  fun sampledPositionMs(periodMs: Long = 50L): Flow<Long> =
    currentPositionMs.sample(periodMs).distinctUntilChanged()

  fun togglePlayPause() = withStateLock {
    if (!_isPlaying.value) {
      val total = _timeline.value.totalDurationMs
      if (total > 0L && _currentPositionMs.value >= total) {
        setInternalPositionMs(0L)
      }
      _isPlaying.value = true
    } else {
      _isPlaying.value = false
    }
  }

  fun play() = withStateLock {
    val total = _timeline.value.totalDurationMs
    if (total > 0L && _currentPositionMs.value >= total) {
      setInternalPositionMs(0L)
    }
    _isPlaying.value = true
  }

  fun pause() = withStateLock {
    _isPlaying.value = false
  }

  fun stop() = withStateLock {
    _isPlaying.value = false
    setInternalPositionMs(0L)
  }

  fun stepForwardOneFrame(fps: Int = _timelineFps.value) = withStateLock {
    pause()
    val currentFrame = timeToFrame(_currentPositionMs.value, fps)
    val nextTime = frameToTime(currentFrame + 1, fps)
    setPosition(nextTime, snap = false)
  }

  fun stepBackwardOneFrame(fps: Int = _timelineFps.value) = withStateLock {
    pause()
    val currentFrame = timeToFrame(_currentPositionMs.value, fps)
    val prevTime = frameToTime((currentFrame - 1).coerceAtLeast(0L), fps)
    setPosition(prevTime, snap = false)
  }

  fun stepFrames(frameCount: Int, fps: Int = _timelineFps.value) = withStateLock {
    pause()
    val currentFrame = timeToFrame(_currentPositionMs.value, fps)
    val targetTime = frameToTime((currentFrame + frameCount).coerceAtLeast(0L), fps)
    setPosition(targetTime, snap = false)
  }

  fun seekToFrame(frameIndex: Long, fps: Int = _timelineFps.value) = withStateLock {
    pause()
    val targetMs = frameToTime(frameIndex, fps)
    setPosition(targetMs, snap = false)
  }

  fun getAllCutPositions(): List<Long> = TimelineTrackRules.cutPositions(_timeline.value)

  fun seekToPreviousCut() {
    withStateLock {
      pause()
      val current = _currentPositionMs.value
      val cuts = getAllCutPositions()
      val prevCut = cuts.filter { it < current - 15L }.maxOrNull() ?: 0L
      setPosition(prevCut)
    }
  }

  fun seekToNextCut() {
    withStateLock {
      pause()
      val current = _currentPositionMs.value
      val cuts = getAllCutPositions()
      val nextCut = cuts.firstOrNull { it > current + 15L } ?: _timeline.value.totalDurationMs
      setPosition(nextCut)
    }
  }

  fun setZoom(zoom: Float) {
    withStateLock {
      _timelineZoom.value = zoom.coerceIn(0.25f, 8.0f)
    }
  }

  fun toggleSnapping() {
    withStateLock {
      _isSnappingEnabled.value = !_isSnappingEnabled.value
    }
  }

  fun toggleMagneticMovement() {
    withStateLock {
      _isMagneticEnabled.value = !_isMagneticEnabled.value
    }
  }

  fun setMagneticMovement(enabled: Boolean) {
    withStateLock {
      _isMagneticEnabled.value = enabled
    }
  }

  /**
   * Hard-enforces magnetic continuity and the Zero Point Lock (🔒 0.0s) rule on the Primary Media Track.
   * All video clips in the main track MUST be packed consecutively:
   * Clip 0 starts at 0.0s, Clip 1 immediately follows Clip 0 with zero gap, etc.
   * The track ends exactly where the last media clip ends.
   */
  fun enforceMainTrackContinuity(): Boolean {
    val packed = TimelineTrackRules.packMainTrack(_timeline.value) ?: return false
    _timeline.value = packed
    return true
  }

  fun enforceZeroPointLock(): Boolean {
    return enforceMainTrackContinuity()
  }

  private val _isVideoTrackEndLocked = MutableStateFlow(true)
  val isVideoTrackEndLocked: StateFlow<Boolean> = _isVideoTrackEndLocked.asStateFlow()

  val videoTrackEndMs: Long
    get() = _timeline.value.videoClips.maxOfOrNull { it.timelineStartMs + it.durationMs } ?: 0L

  fun setVideoTrackEndLocked(locked: Boolean) {
    withStateLock {
      _isVideoTrackEndLocked.value = locked
      if (locked) enforceVideoTrackBounds()
    }
  }

  fun toggleVideoTrackEndLock() {
    withStateLock {
      setVideoTrackEndLocked(!_isVideoTrackEndLocked.value)
    }
  }

  /**
   * Hard-enforces the Video Track End Point Lock (🔒 Video End) rule.
   * When locked, the master video track duration sets the timeline boundary limit.
   * Constrains non-video tracks (overlay, audio, text, sticker, effect) within [0.0s, videoTrackEndMs].
   */
  fun enforceVideoTrackBounds(): Boolean {
    enforceZeroPointLock()
    val vEnd = TimelineTrackRules.mainTrackEndMs(_timeline.value) ?: return false
    val clamped = TimelineTrackRules.clampToMainTrackEnd(_timeline.value)
    if (clamped != null) _timeline.value = clamped
    if (_currentPositionMs.value > vEnd) {
      setInternalPositionMs(vEnd)
    }
    return clamped != null
  }

  fun reorderVideoClips(fromIndex: Int, toIndex: Int): Boolean {
    if (isTrackLocked(TrackType.MAIN_VIDEO)) return false
    val reordered = TimelineTrackRules.reorderMainTrack(_timeline.value, fromIndex, toIndex) ?: return false
    recordHistory()
    _timeline.value = reordered
    return true
  }

  fun selectElement(element: SelectedTrackElement) = withStateLock { selection.select(element) }

  fun selectMultipleClips(clipIds: Set<String>) = withStateLock { selection.selectMultiple(clipIds) }

  fun selectClip(clipId: String, addToExisting: Boolean = false) = withStateLock {
    if (addToExisting) selection.add(clipId) else selection.selectClip(clipId)
  }

  fun addClipToSelection(clipId: String) = withStateLock { selection.add(clipId) }

  fun removeClipFromSelection(clipId: String) = withStateLock { selection.remove(clipId) }

  fun isClipSelected(clipId: String): Boolean = selection.isSelected(clipId)

  fun toggleMultiSelectMode() = withStateLock { selection.toggleMultiSelectMode() }

  fun toggleSelectClip(clipId: String, trackElement: SelectedTrackElement? = null) =
    withStateLock { selection.toggle(clipId, trackElement) }

  fun toggleClipSelection(clipId: String, trackElement: SelectedTrackElement? = null) = toggleSelectClip(clipId, trackElement)

  fun selectAllClips() = withStateLock { selection.selectAll() }

  fun clearSelection() = withStateLock { selection.clear() }

  fun findTrackElementForClip(clipId: String): SelectedTrackElement = _timeline.value.trackElementFor(clipId)

  private var snapCacheTimeline: Timeline? = null
  private var snapCacheIgnore: Set<String> = emptySet()
  private var snapCacheIndex: com.example.engine.integration.TimelineSnapIndex? = null

  /** Snap targets only change when the timeline does, so scrubbing reuses one index. */
  private fun snapIndexFor(timeline: Timeline, ignoreClipIds: Set<String>): com.example.engine.integration.TimelineSnapIndex =
    withStateLock {
      val cached = snapCacheIndex
      if (cached != null && snapCacheTimeline === timeline && snapCacheIgnore == ignoreClipIds) {
        cached
      } else {
        com.example.engine.integration.AdvancedTimelineIndex.buildSnapIndex(timeline, ignoreClipIds).also {
          snapCacheTimeline = timeline
          snapCacheIgnore = ignoreClipIds
          snapCacheIndex = it
        }
      }
    }

  fun calculateSnap(
    candidatePosMs: Long,
    thresholdMs: Long = 130L,
    ignoreClipIds: Set<String> = emptySet()
  ): SnapResult {
    if (!_isSnappingEnabled.value) return SnapResult(candidatePosMs, false, null)
    val timelineSnapshot = _timeline.value
    val snapIndex = snapIndexFor(timelineSnapshot, ignoreClipIds)
    val effectiveThreshold = (thresholdMs / _timelineZoom.value.coerceIn(0.5f, 4.0f)).toLong().coerceIn(30L, 200L)
    val closest = snapIndex.findClosest(
      candidatePosMs,
      effectiveThreshold,
      longArrayOf(timelineSnapshot.totalDurationMs, _currentPositionMs.value)
    )
    return if (closest != null) {
      _snapIndicatorMs.value = closest
      SnapResult(closest, true, closest)
    } else {
      _snapIndicatorMs.value = null
      SnapResult(candidatePosMs, false, null)
    }
  }

  fun clearSnapIndicator() {
    withStateLock {
      _snapIndicatorMs.value = null
    }
  }

  private fun snapPosition(pos: Long, thresholdMs: Long = 150L): Long {
    return calculateSnap(pos, thresholdMs).snappedPosMs
  }

  // --- History (Undo / Redo & Timeline Action Tracking) ---

  fun recordHistory(
    type: TimelineActionType = TimelineActionType.GENERIC_EDIT,
    description: String = type.displayName,
    clipIds: Set<String> = emptySet()
  ) {
    withStateLock {
      // A visibility/lock/other edit during a drag must not be folded into a second reorder entry.
      endLayerReorderGesture()
      actionManager.recordPreEditHistory(type, description, _timeline.value, clipIds)
    }
  }

  private var lastCoalesceKey: String? = null
  private var lastCoalesceTimeMs: Long = 0L

  /** Records one undo step for a burst of rapid slider updates of the same kind (avoids flooding the 50-step history). */
  private fun recordHistoryCoalesced(key: String, type: TimelineActionType = TimelineActionType.GENERIC_EDIT) {
    val now = android.os.SystemClock.elapsedRealtime()
    if (lastCoalesceKey == key && now - lastCoalesceTimeMs < 800L && actionManager.canUndo.value) {
      lastCoalesceTimeMs = now
      return
    }
    lastCoalesceKey = key
    lastCoalesceTimeMs = now
    recordHistory(type)
  }

  fun beginContinuousAction(
    type: TimelineActionType,
    description: String = type.displayName,
    clipId: String? = null
  ) {
    withStateLock {
      endLayerReorderGesture()
      actionManager.beginTransaction(type, description, _timeline.value, clipId)
    }
  }

  fun endContinuousAction(success: Boolean = true): Boolean {
    return if (success) {
      actionManager.commitTransaction(_timeline.value)
    } else {
      val reverted = actionManager.cancelTransaction()
      if (reverted != null) {
        _timeline.value = reverted
        true
      } else false
    }
  }

  // --- Direct-manipulation gesture transactions (Crop/Transform touch engine) -----------------
  //
  // The preview elements (overlay / PIP, sticker, text) are moved, pinched and rotated through
  // dozens of timeline writes per second while a finger moves. Writing each of those through
  // `recordHistory` would flood the 50-step undo stack; writing none of them (the old behaviour
  // of `updateOverlayClip` / `updateStickerClip`) made Undo skip the move entirely. The gesture
  // detector therefore opens ONE transaction on the first real movement of a gesture and closes
  // it when the fingers lift: one gesture = one undo step, matching the established
  // begin/commit continuous-action contract above.

  /**
   * Opens one undo transaction for a preview-element transform gesture (drag / pinch / rotate /
   * handle drag). Targets the currently selected clip when there is one. Nested or duplicate
   * calls while a transaction is already active are no-ops (see `beginTransaction`).
   */
  fun beginElementTransformGesture() {
    val clipId = when (val selected = _selectedElement.value) {
      is SelectedTrackElement.Video -> selected.clipId
      is SelectedTrackElement.Overlay -> selected.clipId
      is SelectedTrackElement.Text -> selected.clipId
      is SelectedTrackElement.Sticker -> selected.clipId
      else -> null
    }
    beginContinuousAction(
      TimelineActionType.TRANSFORM_ELEMENT,
      TimelineActionType.TRANSFORM_ELEMENT.displayName,
      clipId
    )
  }

  /**
   * Closes the transform-gesture transaction opened by [beginElementTransformGesture]. Commits
   * one undo step when the gesture actually changed the timeline; a gesture that moved nothing
   * (a pinch with no emitted delta) commits nothing.
   */
  fun endElementTransformGesture(success: Boolean = true) {
    endContinuousAction(success)
  }

  fun cancelContinuousAction() {
    withStateLock {
      val reverted = actionManager.cancelTransaction()
      if (reverted != null) {
        _timeline.value = reverted
      }
    }
  }

  fun isContinuousActionActive(): Boolean = actionManager.isTransactionActive

  fun undo(): Boolean = withStateLock {
    endLayerReorderGesture()
    val previousState = actionManager.undo(_timeline.value)
    if (previousState != null) {
      _timeline.value = previousState
      validateSelectionAfterHistoryChange()
      true
    } else false
  }

  fun redo(): Boolean = withStateLock {
    endLayerReorderGesture()
    val nextState = actionManager.redo(_timeline.value)
    if (nextState != null) {
      _timeline.value = nextState
      validateSelectionAfterHistoryChange()
      true
    } else false
  }

  fun clearHistory() {
    withStateLock {
      _layerGestureSnapshot = null
      actionManager.clear()
    }
  }

  fun dismissActionStatusMessage() {
    withStateLock {
      actionManager.dismissStatusMessage()
    }
  }

  private fun validateSelectionAfterHistoryChange() = selection.pruneMissing()

  // --- Video Clip Operations ---

  fun rippleDownstreamClips(fromTimeMs: Long, deltaMs: Long, includeMainVideo: Boolean = true) {
    withStateLock {
      if (deltaMs == 0L) return
      _timeline.value = TimelineTrackRules.rippleFrom(
        _timeline.value, fromTimeMs, deltaMs, ::isTrackLocked, includeMainVideo
      )
    }
  }

  fun moveSynchronizedTracksByDelta(deltaMs: Long, snap: Boolean = true): Boolean {
    val minStart = TimelineTrackRules.earliestUnlockedStart(_timeline.value, ::isTrackLocked) ?: return false
    val effectiveDelta = TimelineTrackRules.clampShiftDelta(deltaMs, minStart)
    if (effectiveDelta == 0L) return false

    recordHistory()
    _timeline.value = TimelineTrackRules.shiftTracks(
      _timeline.value, effectiveDelta, shouldShift = { !isTrackLocked(it) }, sortAll = true
    )
    return true
  }

  fun moveSelectedClipToPlayhead(alignStart: Boolean = true): Boolean {
    val playhead = _currentPositionMs.value
    val clipId = (_selectedElement.value as? SelectedTrackElement.Video)?.clipId
      ?: (_selectedElement.value as? SelectedTrackElement.Overlay)?.clipId
      ?: (_selectedElement.value as? SelectedTrackElement.Audio)?.clipId
      ?: (_selectedElement.value as? SelectedTrackElement.Text)?.clipId
      ?: (_selectedElement.value as? SelectedTrackElement.Sticker)?.clipId
      ?: (_selectedElement.value as? SelectedTrackElement.Effect)?.clipId
      ?: (_selectedElement.value as? SelectedTrackElement.Shape)?.clipId
      ?: findClipUnderPlayhead()
      ?: return false

    val element = findTrackElementForClip(clipId)
    val (startMs, durMs) = when (element) {
      is SelectedTrackElement.Video -> _timeline.value.videoClips.find { it.id == clipId }?.let { it.timelineStartMs to it.durationMs } ?: return false
      is SelectedTrackElement.Overlay -> _timeline.value.overlayClips.find { it.id == clipId }?.let { it.timelineStartMs to it.durationMs } ?: return false
      is SelectedTrackElement.Audio -> _timeline.value.audioClips.find { it.id == clipId }?.let { it.timelineStartMs to it.durationMs } ?: return false
      is SelectedTrackElement.Text -> _timeline.value.textClips.find { it.id == clipId }?.let { it.timelineStartMs to it.durationMs } ?: return false
      is SelectedTrackElement.Sticker -> _timeline.value.stickerClips.find { it.id == clipId }?.let { it.timelineStartMs to it.durationMs } ?: return false
      is SelectedTrackElement.Effect -> _timeline.value.effectClips.find { it.id == clipId }?.let { it.timelineStartMs to it.durationMs } ?: return false
      is SelectedTrackElement.Shape -> _timeline.value.shapeClips.find { it.id == clipId }?.let { it.timelineStartMs to it.durationMs } ?: return false
      SelectedTrackElement.None -> return false
    }

    val targetStart = if (alignStart) playhead else (playhead - durMs).coerceAtLeast(0L)
    val delta = targetStart - startMs
    if (delta == 0L) return true

    return if (_isTracksSyncEnabled.value) {
      moveSynchronizedTracksByDelta(delta, snap = false)
    } else {
      moveClip(clipId, targetStart, snap = false)
      true
    }
  }

  fun trimClipRightToPlayhead(targetClipId: String? = null): Boolean {
    val playhead = _currentPositionMs.value
    val clipId = targetClipId
      ?: (_selectedElement.value as? SelectedTrackElement.Video)?.clipId
      ?: (_selectedElement.value as? SelectedTrackElement.Overlay)?.clipId
      ?: (_selectedElement.value as? SelectedTrackElement.Audio)?.clipId
      ?: (_selectedElement.value as? SelectedTrackElement.Text)?.clipId
      ?: (_selectedElement.value as? SelectedTrackElement.Sticker)?.clipId
      ?: (_selectedElement.value as? SelectedTrackElement.Effect)?.clipId
      ?: (_selectedElement.value as? SelectedTrackElement.Shape)?.clipId
      ?: findClipUnderPlayhead()
      ?: return false

    val element = findTrackElementForClip(clipId) ?: return false
    val (startMs, oldDurMs) = when (element) {
      is SelectedTrackElement.Video -> _timeline.value.videoClips.find { it.id == clipId }?.let { it.timelineStartMs to it.durationMs } ?: return false
      is SelectedTrackElement.Overlay -> _timeline.value.overlayClips.find { it.id == clipId }?.let { it.timelineStartMs to it.durationMs } ?: return false
      is SelectedTrackElement.Audio -> _timeline.value.audioClips.find { it.id == clipId }?.let { it.timelineStartMs to it.durationMs } ?: return false
      is SelectedTrackElement.Text -> _timeline.value.textClips.find { it.id == clipId }?.let { it.timelineStartMs to it.durationMs } ?: return false
      is SelectedTrackElement.Sticker -> _timeline.value.stickerClips.find { it.id == clipId }?.let { it.timelineStartMs to it.durationMs } ?: return false
      is SelectedTrackElement.Effect -> _timeline.value.effectClips.find { it.id == clipId }?.let { it.timelineStartMs to it.durationMs } ?: return false
      is SelectedTrackElement.Shape -> _timeline.value.shapeClips.find { it.id == clipId }?.let { it.timelineStartMs to it.durationMs } ?: return false
      SelectedTrackElement.None -> return false
    }

    if (playhead <= startMs) return false
    val newDur = (playhead - startMs).coerceAtLeast(50L)
    trimClipRight(clipId, newDur, snap = false)

    if (_isTracksSyncEnabled.value) {
      val delta = newDur - oldDurMs
      if (delta != 0L) {
        val oldEnd = startMs + oldDurMs
        rippleDownstreamClips(fromTimeMs = oldEnd, deltaMs = delta)
      }
    }
    return true
  }

  fun trimClipLeftToPlayhead(targetClipId: String? = null): Boolean {
    val playhead = _currentPositionMs.value
    val clipId = targetClipId
      ?: (_selectedElement.value as? SelectedTrackElement.Video)?.clipId
      ?: (_selectedElement.value as? SelectedTrackElement.Overlay)?.clipId
      ?: (_selectedElement.value as? SelectedTrackElement.Audio)?.clipId
      ?: (_selectedElement.value as? SelectedTrackElement.Text)?.clipId
      ?: (_selectedElement.value as? SelectedTrackElement.Sticker)?.clipId
      ?: (_selectedElement.value as? SelectedTrackElement.Effect)?.clipId
      ?: (_selectedElement.value as? SelectedTrackElement.Shape)?.clipId
      ?: findClipUnderPlayhead()
      ?: return false

    val element = findTrackElementForClip(clipId) ?: return false
    val (startMs, durMs) = when (element) {
      is SelectedTrackElement.Video -> _timeline.value.videoClips.find { it.id == clipId }?.let { it.timelineStartMs to it.durationMs } ?: return false
      is SelectedTrackElement.Overlay -> _timeline.value.overlayClips.find { it.id == clipId }?.let { it.timelineStartMs to it.durationMs } ?: return false
      is SelectedTrackElement.Audio -> _timeline.value.audioClips.find { it.id == clipId }?.let { it.timelineStartMs to it.durationMs } ?: return false
      is SelectedTrackElement.Text -> _timeline.value.textClips.find { it.id == clipId }?.let { it.timelineStartMs to it.durationMs } ?: return false
      is SelectedTrackElement.Sticker -> _timeline.value.stickerClips.find { it.id == clipId }?.let { it.timelineStartMs to it.durationMs } ?: return false
      is SelectedTrackElement.Effect -> _timeline.value.effectClips.find { it.id == clipId }?.let { it.timelineStartMs to it.durationMs } ?: return false
      is SelectedTrackElement.Shape -> _timeline.value.shapeClips.find { it.id == clipId }?.let { it.timelineStartMs to it.durationMs } ?: return false
      SelectedTrackElement.None -> return false
    }

    val endMs = startMs + durMs
    if (playhead >= endMs) return false
    trimClipLeft(clipId, playhead, snap = false)
    return true
  }

  fun addVideoClip(
    uri: String,
    name: String,
    isVideo: Boolean = true,
    durationMs: Long = TimelineDefaults.DEFAULT_CLIP_DURATION_MS,
    atPlayhead: Boolean = true,
    width: Int = TimelineDefaults.DEFAULT_CLIP_WIDTH,
    height: Int = TimelineDefaults.DEFAULT_CLIP_HEIGHT,
    rotationDegrees: Int = 0,
    frameRate: Float = 30f,
    mimeType: String = TimelineDefaults.DEFAULT_VIDEO_MIME,
    hasAudio: Boolean = true,
    insertionMode: InsertionMode = if (atPlayhead) InsertionMode.RIPPLE else InsertionMode.APPEND
  ): String = withStateLock {
    recordHistory(TimelineActionType.ADD_CLIP, "Add Video Clip")
    val alignedDuration = if (_isFrameSnapping.value) alignToFrame(durationMs).coerceAtLeast(frameDurationMs()) else durationMs
    val currentClips = _timeline.value.videoClips.toMutableList()
    val currentMaxEnd = currentClips.maxOfOrNull { it.timelineStartMs + it.durationMs } ?: 0L
    
    val rawStart = when (insertionMode) {
      InsertionMode.APPEND -> currentMaxEnd
      InsertionMode.RIPPLE, InsertionMode.OVERWRITE -> if (atPlayhead) _currentPositionMs.value else currentMaxEnd
    }
    var startMs = if (_isFrameSnapping.value) alignToFrame(rawStart) else rawStart

    if (insertionMode == InsertionMode.OVERWRITE) {
      // Overwrite mode: trim or remove existing clips overlapping [startMs, startMs + alignedDuration]
      val endMs = startMs + alignedDuration
      val remaining = mutableListOf<VideoClip>()
      for (clip in currentClips) {
        val cStart = clip.timelineStartMs
        val cEnd = clip.timelineStartMs + clip.durationMs
        if (cEnd <= startMs || cStart >= endMs) {
          remaining.add(clip)
        } else if (cStart < startMs && cEnd > endMs) {
          // Clip surrounds the insertion window -> keep the part before and the part after it.
          val (left, rest) = TimelineSplitEngine.splitVideoUnchecked(clip, startMs)
          val (_, right) = TimelineSplitEngine.splitVideoUnchecked(rest, endMs)
          remaining.add(left)
          remaining.add(right)
        } else if (cStart < startMs) {
          remaining.add(TimelineSplitEngine.splitVideoUnchecked(clip, startMs).first)
        } else if (cEnd > endMs) {
          remaining.add(TimelineSplitEngine.splitVideoUnchecked(clip, endMs).second)
        }
      }
      currentClips.clear()
      currentClips.addAll(remaining)
    } else if (insertionMode == InsertionMode.RIPPLE && startMs < currentMaxEnd) {
      // Playhead-only insertion: the CTI marks WHERE the new media goes, it is never a split
      // command (cutting an existing clip happens ONLY via the user-invoked Split tool). If a
      // clip spans the CTI, the new clip is appended AFTER that whole clip (e.g. CTI at 9s
      // inside a 10s clip -> insert at 10s, the 10s clip keeps its full duration); CTI at 0.0
      // (or on a clip boundary / in a gap) inserts exactly at the CTI. Downstream clips shift
      // right (ripple) - nothing is trimmed, split or overwritten.
      val clipUnderPlayhead = currentClips.find { startMs > it.timelineStartMs && startMs < it.timelineStartMs + it.durationMs }
      val insertStart = clipUnderPlayhead?.let { it.timelineStartMs + it.durationMs } ?: startMs
      for (i in currentClips.indices) {
        if (currentClips[i].timelineStartMs >= insertStart) {
          currentClips[i] = currentClips[i].copy(
            timelineStartMs = currentClips[i].timelineStartMs + alignedDuration
          )
        }
      }
      startMs = insertStart
    }

    val newClip = VideoClip(
      uri = uri,
      name = name,
      isVideo = isVideo,
      timelineStartMs = startMs,
      durationMs = alignedDuration,
      sourceStartMs = 0L,
      sourceEndMs = alignedDuration,
      sourceTotalDurationMs = if (isVideo) durationMs else 0L,
      width = width,
      height = height,
      naturalRotation = rotationDegrees,
      frameRate = frameRate,
      mimeType = mimeType,
      hasAudio = hasAudio
    )
    currentClips.add(newClip)
    currentClips.sortBy { it.timelineStartMs }

    // Companion tracks must follow the manual main-video shift above. The video lane itself is
    // NOT re-rippled (includeMainVideo = false) - it was already shifted, and doing it twice made
    // every clip from the insert point jump by 2x. There is also no startMs > 0 special case:
    // companion clips starting at t=0 must shift just like they do for any other insert point.
    if (_isTracksSyncEnabled.value && insertionMode == InsertionMode.RIPPLE && startMs < currentMaxEnd) {
      rippleDownstreamClips(fromTimeMs = startMs, deltaMs = alignedDuration, includeMainVideo = false)
    }

    _timeline.value = _timeline.value.copy(videoClips = currentClips)
    if (insertionMode == InsertionMode.APPEND) {
      enforceMainTrackContinuity()
    }
    selection.select(SelectedTrackElement.Video(newClip.id))
    setInternalPositionMs(startMs + alignedDuration)
    newClip.id
  }

  // --- Overlay (PIP) Operations ---

  fun addOverlayClip(
    uri: String,
    name: String,
    isVideo: Boolean = true,
    startTimeMs: Long? = null,
    durationMs: Long = TimelineDefaults.DEFAULT_CLIP_DURATION_MS,
    scale: Float = 0.45f,
    posX: Float = 0.25f,
    posY: Float = -0.25f,
    opacity: Float = 1.0f,
    blendMode: String = "Normal",
    width: Int = TimelineDefaults.DEFAULT_CLIP_WIDTH,
    height: Int = TimelineDefaults.DEFAULT_CLIP_HEIGHT,
    rotationDegrees: Int = 0,
    frameRate: Float = 30f,
    mimeType: String = TimelineDefaults.DEFAULT_VIDEO_MIME,
    hasAudio: Boolean = true
  ) = withStateLock {
    // Entire mutation under the state lock: this variant is invoked from UI coroutines on
    // Dispatchers.Default while other mutators run on Main - the unlocked read-modify-write
    // of overlayClips raced and could drop/duplicate overlay tracks when several overlays
    // were added at once.
    recordHistory()
    val currentOverlays = _timeline.value.overlayClips.toMutableList()
    val nextOverlayTrack = com.example.engine.timeline.TimelineTrackManager.allocateOverlayTrackIndex(_timeline.value)
    val start = startTimeMs ?: com.example.engine.timeline.TimelineTrackManager.getAuthoritativeInsertionTime(_currentPositionMs.value)
    val newOverlay = VideoClip(
      uri = uri,
      name = name,
      isVideo = isVideo,
      timelineStartMs = start,
      durationMs = durationMs,
      sourceStartMs = 0L,
      sourceEndMs = durationMs,
      sourceTotalDurationMs = if (isVideo) durationMs else 0L,
      cropScale = scale,
      cropOffsetX = posX,
      cropOffsetY = posY,
      opacity = opacity,
      blendMode = blendMode,
      width = width,
      height = height,
      naturalRotation = rotationDegrees,
      frameRate = frameRate,
      mimeType = mimeType,
      hasAudio = hasAudio,
      trackIndex = nextOverlayTrack
    )
    currentOverlays.add(newOverlay)
    currentOverlays.sortBy { it.timelineStartMs }
    _timeline.value = _timeline.value.copy(overlayClips = currentOverlays)
    selection.select(SelectedTrackElement.Overlay(newOverlay.id))
  }

  fun replaceSelectedMedia(
    newUri: String,
    newName: String,
    width: Int,
    height: Int,
    durationMs: Long,
    isVideo: Boolean,
    rotationDegrees: Int = 0,
    frameRate: Float = 30f,
    mimeType: String = TimelineDefaults.DEFAULT_VIDEO_MIME,
    hasAudio: Boolean = true
  ) {
    // TL-14: validate the selection (and that the clip still exists) BEFORE recording history,
    // so an empty tap cannot push a no-op undo entry. Same check-then-record order and typed
    // action the other selected-* ops use (TL-03 pattern, see toggleSelectedClipReverse).
    val selected = _selectedElement.value
    val targetId = when (selected) {
      is SelectedTrackElement.Video -> selected.clipId
        .takeIf { id -> _timeline.value.videoClips.any { it.id == id } } ?: return
      is SelectedTrackElement.Overlay -> selected.clipId
        .takeIf { id -> _timeline.value.overlayClips.any { it.id == id } } ?: return
      else -> return
    }
    recordHistory(TimelineActionType.REPLACE_MEDIA, TimelineActionType.REPLACE_MEDIA.displayName, setOf(targetId))
    if (selected is SelectedTrackElement.Video) {
      val list = _timeline.value.videoClips.map { clip ->
        if (clip.id == selected.clipId) {
          clip.copy(
            uri = newUri,
            name = newName,
            isVideo = isVideo,
            durationMs = durationMs,
            sourceStartMs = 0L,
            sourceEndMs = durationMs,
            width = width,
            height = height,
            naturalRotation = rotationDegrees,
            frameRate = frameRate,
            mimeType = mimeType,
            hasAudio = hasAudio
          )
        } else clip
      }
      _timeline.value = _timeline.value.copy(videoClips = list)
    } else if (selected is SelectedTrackElement.Overlay) {
      val list = _timeline.value.overlayClips.map { clip ->
        if (clip.id == selected.clipId) {
          clip.copy(
            uri = newUri,
            name = newName,
            isVideo = isVideo,
            durationMs = durationMs,
            sourceStartMs = 0L,
            sourceEndMs = durationMs,
            width = width,
            height = height,
            naturalRotation = rotationDegrees,
            frameRate = frameRate,
            mimeType = mimeType,
            hasAudio = hasAudio
          )
        } else clip
      }
      _timeline.value = _timeline.value.copy(overlayClips = list)
    }
  }

  fun toggleSelectedClipMute() {
    withStateLock {
      // TL-14: resolve and validate the target first; history is recorded only when a clip is
      // really going to flip, so an empty tap no longer pollutes undoActionTitle.
      val selected = _selectedElement.value
      val targetId = when (selected) {
        is SelectedTrackElement.Video -> selected.clipId
          .takeIf { id -> _timeline.value.videoClips.any { it.id == id } }
        is SelectedTrackElement.Overlay -> selected.clipId
          .takeIf { id -> _timeline.value.overlayClips.any { it.id == id } }
        else -> null
      } ?: return@withStateLock
      val currentlyMuted = when (selected) {
        is SelectedTrackElement.Video -> _timeline.value.videoClips.firstOrNull { it.id == targetId }?.isMuted ?: false
        else -> _timeline.value.overlayClips.firstOrNull { it.id == targetId }?.isMuted ?: false
      }
      recordHistory(
        TimelineActionType.AUDIO_VOLUME,
        if (currentlyMuted) "Unmute Clip" else "Mute Clip",
        setOf(targetId)
      )
      if (selected is SelectedTrackElement.Video) {
        val list = _timeline.value.videoClips.map { clip ->
          if (clip.id == selected.clipId) clip.copy(isMuted = !clip.isMuted) else clip
        }
        _timeline.value = _timeline.value.copy(videoClips = list)
      } else if (selected is SelectedTrackElement.Overlay) {
        val list = _timeline.value.overlayClips.map { clip ->
          if (clip.id == selected.clipId) clip.copy(isMuted = !clip.isMuted) else clip
        }
        _timeline.value = _timeline.value.copy(overlayClips = list)
      }
    }
  }

  /**
   * Flips the playback-time reverse FLAG of the selected main-video clip.
   *
   * This is the legacy, metadata-only switch (the frame order on disk is untouched, so it depends on
   * the consumer honouring the flag). The Reverse TOOL does not use it any more: it bakes a real
   * reversed file through [com.example.engine.media.reverse.VideoReverseEngine] and applies it with
   * [applyReversedMedia]. History is only recorded when the flag really changed, so a tap on a
   * locked/absent clip can no longer push an empty Undo step.
   */
  fun toggleSelectedClipReverse() {
    withStateLock {
      val selected = _selectedElement.value
      if (selected !is SelectedTrackElement.Video) return@withStateLock
      val target = _timeline.value.videoClips.firstOrNull { it.id == selected.clipId } ?: return@withStateLock
      recordHistory(TimelineActionType.REVERSE_VIDEO, "Reverse Playback Flag", setOf(target.id))
      val list = _timeline.value.videoClips.map { clip ->
        if (clip.id == selected.clipId) clip.copy(isReversed = !clip.isReversed) else clip
      }
      _timeline.value = _timeline.value.copy(videoClips = list)
    }
  }

  fun updateOverlayClip(updated: VideoClip) {
    withStateLock {
      val list = _timeline.value.overlayClips.map { if (it.id == updated.id) updated else it }
      _timeline.value = _timeline.value.copy(overlayClips = list)
    }
  }

  fun updateSelectedOverlay(update: (VideoClip) -> VideoClip) {
    withStateLock {
      val selected = _selectedElement.value
      if (selected is SelectedTrackElement.Overlay) {
        val list = _timeline.value.overlayClips.map { clip ->
          if (clip.id == selected.clipId) update(clip) else clip
        }
        _timeline.value = _timeline.value.copy(overlayClips = list)
      }
    }
  }

  fun setOverlayPosition(clipId: String, posX: Float, posY: Float) {
    withStateLock {
      val list = _timeline.value.overlayClips.map { clip ->
        if (clip.id == clipId) clip.copy(cropOffsetX = posX, cropOffsetY = posY) else clip
      }
      _timeline.value = _timeline.value.copy(overlayClips = list)
    }
  }

  fun setOverlayScale(clipId: String, scale: Float) {
    withStateLock {
      val list = _timeline.value.overlayClips.map { clip ->
        if (clip.id == clipId) clip.copy(cropScale = scale.coerceIn(0.1f, 3f)) else clip
      }
      _timeline.value = _timeline.value.copy(overlayClips = list)
    }
  }

  fun setOverlayOpacity(clipId: String, opacity: Float) {
    withStateLock {
      val list = _timeline.value.overlayClips.map { clip ->
        if (clip.id == clipId) clip.copy(opacity = opacity.coerceIn(0f, 1f)) else clip
      }
      _timeline.value = _timeline.value.copy(overlayClips = list)
    }
  }

  fun setOverlayBlendMode(clipId: String, blendMode: String) {
    withStateLock {
      val list = _timeline.value.overlayClips.map { clip ->
        if (clip.id == clipId) clip.copy(blendMode = blendMode) else clip
      }
      _timeline.value = _timeline.value.copy(overlayClips = list)
    }
  }

  fun splitSelectedClipAtPlayhead(): Boolean {
    return splitAtPlayhead()
  }

  // --- Track Controls ---

  fun isTrackLocked(trackType: TrackType): Boolean =
    TimelineTrackCommands.isLocked(_timeline.value, trackType)

  fun toggleTrackLock(trackType: TrackType) = withStateLock {
    recordHistory()
    _timeline.value = TimelineTrackRules.withTrackSettings(_timeline.value, trackType) { it.copy(isLocked = !it.isLocked) }
  }

  fun toggleTrackHide(trackType: TrackType) = withStateLock {
    recordHistory()
    _timeline.value = TimelineTrackRules.withTrackSettings(_timeline.value, trackType) { it.copy(isHidden = !it.isHidden) }
  }

  fun toggleTrackMute(trackType: TrackType) = withStateLock {
    recordHistory()
    _timeline.value = TimelineTrackRules.withTrackSettings(_timeline.value, trackType) { it.copy(isMuted = !it.isMuted) }
  }

  fun toggleTrackSolo(trackType: TrackType) = withStateLock {
    recordHistory()
    _timeline.value = TimelineTrackRules.withTrackSettings(_timeline.value, trackType) { it.copy(isSolo = !it.isSolo) }
  }

  fun setTrackHeight(trackType: TrackType, height: TrackHeight) = withStateLock {
    recordHistory()
    _timeline.value = TimelineTrackRules.withTrackSettings(_timeline.value, trackType) { it.copy(height = height) }
  }

  fun cycleTrackHeight(trackType: TrackType) {
    withStateLock {
      val cur = _timeline.value.trackSettings[trackType]?.height ?: TrackHeight.NORMAL
      setTrackHeight(trackType, TimelineTrackCommands.nextHeight(cur))
    }
  }

  fun setTrackLocked(trackType: TrackType, locked: Boolean) = withStateLock {
    recordHistory()
    _timeline.value = TimelineTrackRules.withTrackSettings(_timeline.value, trackType) { it.copy(isLocked = locked) }
  }

  fun setTrackVisible(trackType: TrackType, visible: Boolean) = withStateLock {
    recordHistory()
    _timeline.value = TimelineTrackRules.withTrackSettings(_timeline.value, trackType) { it.copy(isHidden = !visible) }
  }

  fun setTrackMuted(trackType: TrackType, muted: Boolean) = withStateLock {
    recordHistory()
    _timeline.value = TimelineTrackRules.withTrackSettings(_timeline.value, trackType) { it.copy(isMuted = muted) }
  }

  fun setTrackSolo(trackType: TrackType, solo: Boolean) = withStateLock {
    recordHistory()
    _timeline.value = TimelineTrackRules.withTrackSettings(_timeline.value, trackType) { it.copy(isSolo = solo) }
  }

  fun selectClips(clipIds: Set<String>) = withStateLock { selection.replace(clipIds) }

  fun rippleDeleteClip(clipId: String): Boolean = withStateLock {
    rippleDelete(setOf(clipId))
  }

  fun addOverlayClip(clip: VideoClip) {
    addOverlayClips(listOf(clip))
  }

  /**
   * Batch append for multi-file overlay imports: ONE undo step and ONE timeline emission
   * for the whole batch instead of N (N history snapshots + N recomposition storms used to
   * freeze the editor when several overlay tracks were added at once). Clips with unset
   * trackIndex (>0 means caller-specified) and timelineStartMs (<0 means playhead) get the
   * authoritative values; each clip lands on its own overlay lane.
   */
  fun addOverlayClips(clips: List<VideoClip>): List<String> = withStateLock {
    if (clips.isEmpty()) return@withStateLock emptyList()
    recordHistory()
    val currentOverlays = _timeline.value.overlayClips.toMutableList()
    var working = _timeline.value
    val ids = ArrayList<String>(clips.size)
    for (clip in clips) {
      val nextTrack = if (clip.trackIndex > 0) clip.trackIndex else com.example.engine.timeline.TimelineTrackManager.allocateOverlayTrackIndex(working)
      val effectiveStart = if (clip.timelineStartMs >= 0) clip.timelineStartMs else com.example.engine.timeline.TimelineTrackManager.getAuthoritativeInsertionTime(_currentPositionMs.value)
      val finalClip = clip.copy(trackIndex = nextTrack, timelineStartMs = effectiveStart)
      currentOverlays.add(finalClip)
      // Keep the snapshot evolving so a batch never allocates the same lane twice.
      working = working.copy(overlayClips = currentOverlays.toList())
      ids.add(finalClip.id)
    }
    currentOverlays.sortBy { it.timelineStartMs }
    _timeline.value = _timeline.value.copy(overlayClips = currentOverlays)
    selection.select(SelectedTrackElement.Overlay(ids.last()))
    ids
  }

  // --- Advanced Clip Editing & Multi-Track Operations ---

  private fun isLaneLocked(timeline: Timeline, view: ClipView): Boolean =
    TimelineClipEdits.isLaneLocked(timeline, view)

  fun trimClipLeft(clipId: String, newStartMs: Long, snap: Boolean = true) = withStateLock {
    val current = _timeline.value
    val view = current.clipView(clipId) ?: return
    if (isLaneLocked(current, view)) return
    val isFirstMainClip = view.trackType == TrackType.MAIN_VIDEO &&
      current.videoClips.minByOrNull { it.timelineStartMs }?.id == clipId
    val requested = if (snap && _isSnappingEnabled.value && !isFirstMainClip) {
      calculateSnap(newStartMs, ignoreClipIds = setOf(clipId)).snappedPosMs
    } else newStartMs
    val next = TimelineClipEdits.trimLeft(current, clipId, requested) ?: return
    recordHistory(TimelineActionType.TRIM_LEFT, "Trim Start", setOf(clipId))
    _timeline.value = withClampedAudioFades(next, clipId)
    // Re-pack the main lane after EVERY main-track left trim (symmetric with trimClipRight).
    // Left-extending a middle clip used to overlap the previous clip (double audio) and
    // left-shortening used to leave a permanent hole in the packed track; packMainTrack
    // resolves both, keeping the TL-05 back-to-back invariant.
    if (view.trackType == TrackType.MAIN_VIDEO) enforceMainTrackContinuity()
  }

  fun trimClipRight(clipId: String, newDurationMs: Long, snap: Boolean = true) = withStateLock {
    val current = _timeline.value
    val view = current.clipView(clipId) ?: return
    if (isLaneLocked(current, view)) return
    val targetEnd = view.startMs + newDurationMs
    val snappedEnd = if (snap && _isSnappingEnabled.value) {
      calculateSnap(targetEnd, ignoreClipIds = setOf(clipId)).snappedPosMs
    } else targetEnd
    val next = TimelineClipEdits.trimRight(current, clipId, snappedEnd - view.startMs) ?: return
    recordHistory(TimelineActionType.TRIM_RIGHT, "Trim End", setOf(clipId))
    _timeline.value = withClampedAudioFades(next, clipId)
    if (view.trackType == TrackType.MAIN_VIDEO) enforceMainTrackContinuity()
  }

  /**
   * Audio fades are timeline-duration-bound: addAudioClip / setAudioFade / applyAutoFades clamp
   * them to durationMs / 2 and TimelineSplitEngine re-clamps on split. A TRIM was the one edit
   * that shrank durationMs without re-clamping, so after trimming, fadeInMs/fadeOutMs could
   * exceed the whole clip and audioClipPlaybackGain scaled the clip down forever (the preview
   * never reached full volume, and the export mix faded differently than the untrimmed clip).
   * Re-clamps the fades of the trimmed AUDIO clip; other clip types have no fade fields, and the
   * audioClips list keeps its identity when nothing changes (no spurious engine re-syncs).
   */
  private fun withClampedAudioFades(timeline: Timeline, clipId: String): Timeline {
    val clip = timeline.audioClips.find { it.id == clipId } ?: return timeline
    val maxFade = clip.durationMs.coerceAtLeast(0L) / 2
    if (clip.fadeInMs <= maxFade && clip.fadeOutMs <= maxFade) return timeline
    val updated = timeline.audioClips.map {
      if (it.id == clipId) {
        it.copy(
          fadeInMs = it.fadeInMs.coerceIn(0L, maxFade),
          fadeOutMs = it.fadeOutMs.coerceIn(0L, maxFade)
        )
      } else it
    }
    return timeline.copy(audioClips = updated)
  }

  fun trimClipLeftByDelta(clipId: String, deltaMs: Long, snap: Boolean = true) = withStateLock {
    val view = _timeline.value.clipView(clipId) ?: return
    trimClipLeft(clipId, (view.startMs + deltaMs).coerceAtLeast(0L), snap)
  }

  fun trimClipRightByDelta(clipId: String, deltaMs: Long, snap: Boolean = true) = withStateLock {
    val view = _timeline.value.clipView(clipId) ?: return
    trimClipRight(clipId, (view.durationMs + deltaMs).coerceAtLeast(ClipTrimMath.MIN_TRIM_DURATION_MS), snap)
  }

  fun moveClipByDelta(clipId: String, deltaMs: Long, snap: Boolean = true) = withStateLock {
    if (_selectedClipIds.value.contains(clipId) && _selectedClipIds.value.size > 1) {
      moveSelectedClipsByDelta(deltaMs, snap, referenceClipId = clipId)
      return
    }
    val view = _timeline.value.clipView(clipId) ?: return
    moveClip(clipId, (view.startMs + deltaMs).coerceAtLeast(0L), snap)
  }

  /**
   * Moves all tracks as one single cohesive unit horizontally by deltaMs.
   * When any track is moved, all clips, keyframes, transitions, waveforms, effects, and text on all tracks move together,
   * maintaining their relative positions and timeline alignment.
   */
  fun moveTrackByDelta(trackType: TrackType, trackIndex: Int, deltaMs: Long): Boolean = withStateLock {
    if (deltaMs == 0L) return false

    val minStart = TimelineTrackRules.earliestUnlockedStart(_timeline.value, ::isTrackLocked) ?: return false
    val effectiveDelta = TimelineTrackRules.clampShiftDelta(deltaMs, minStart)
    if (effectiveDelta == 0L) return false

    // Coalesced history: the "move all tracks" gesture fires this per pointer-move
    // delta; coalescing keeps one undo step per burst instead of ~60 snapshots/sec.
    recordHistoryCoalesced("move_all_tracks", TimelineActionType.MOVE_CLIP)
    // Main media track start is locked at 0.0s; keep video clips continuous from 0L.
    _timeline.value = TimelineTrackRules.shiftTracks(
      _timeline.value, effectiveDelta, shouldShift = { it != TrackType.MAIN_VIDEO && !isTrackLocked(it) }
    )

    setInternalPositionMs((minStart + effectiveDelta).coerceAtLeast(0L))
    return true
  }

  /**
   * Extends the duration of a clip by extensionMs (Requirement 9: Extending Clips).
   */
  fun extendClipDuration(clipId: String, extensionMs: Long): Boolean = withStateLock {
    if (extensionMs <= 0L) return false
    val element = findTrackElementForClip(clipId)
    if (element == SelectedTrackElement.None) return false
    val curDuration = when (element) {
      is SelectedTrackElement.Video -> _timeline.value.videoClips.find { it.id == clipId }?.durationMs ?: return false
      is SelectedTrackElement.Overlay -> _timeline.value.overlayClips.find { it.id == clipId }?.durationMs ?: return false
      is SelectedTrackElement.Audio -> _timeline.value.audioClips.find { it.id == clipId }?.durationMs ?: return false
      is SelectedTrackElement.Text -> _timeline.value.textClips.find { it.id == clipId }?.durationMs ?: return false
      is SelectedTrackElement.Sticker -> _timeline.value.stickerClips.find { it.id == clipId }?.durationMs ?: return false
      is SelectedTrackElement.Effect -> _timeline.value.effectClips.find { it.id == clipId }?.durationMs ?: return false
      is SelectedTrackElement.Shape -> _timeline.value.shapeClips.find { it.id == clipId }?.durationMs ?: return false
      SelectedTrackElement.None -> return false
    }
    trimClipRight(clipId, curDuration + extensionMs, snap = false)
    return true
  }

  /**
   * Sets the explicit target duration of a clip (Requirement 9: Extending Clips).
   */
  fun setClipDuration(clipId: String, targetDurationMs: Long): Boolean = withStateLock {
    if (targetDurationMs < 100L) return false
    val element = findTrackElementForClip(clipId)
    if (element == SelectedTrackElement.None) return false
    trimClipRight(clipId, targetDurationMs, snap = false)
    return true
  }

  fun moveSelectedClipsByDelta(deltaMs: Long, snap: Boolean = true, referenceClipId: String? = null): Boolean = withStateLock {
    val targets = _selectedClipIds.value
    if (targets.isEmpty()) return false
    val current = _timeline.value
    val movable = targets.mapNotNull { current.clipView(it) }.filter { !isLaneLocked(current, it) }
    if (movable.isEmpty()) return false
    val movableIds = movable.mapTo(HashSet()) { it.id }

    val minStart = movable.minOf { it.startMs }
    var effectiveDelta = if (deltaMs < 0) maxOf(deltaMs, -minStart) else deltaMs

    if (snap && _isSnappingEnabled.value) {
      val reference = movable.firstOrNull { it.id == referenceClipId } ?: movable.first()
      val snapRes = calculateSnap((reference.startMs + effectiveDelta).coerceAtLeast(0L), ignoreClipIds = movableIds)
      if (snapRes.didSnap) {
        val snappedDelta = snapRes.snappedPosMs - reference.startMs
        effectiveDelta = if (snappedDelta < 0L) maxOf(snappedDelta, -minStart) else snappedDelta
      }
    }
    if (effectiveDelta == 0L) return false

    val moveDesc = if (movableIds.size > 1) "Move (${movableIds.size} clips)" else "Move Clip"
    recordHistory(TimelineActionType.MOVE_CLIP, moveDesc, movableIds)
    _timeline.value = current.withClipsShifted(movableIds, effectiveDelta)
    setInternalPositionMs((minStart + effectiveDelta).coerceAtLeast(0L))
    true
  }

  fun moveSelectedClips(deltaMs: Long, snap: Boolean = true): Boolean {
    return moveSelectedClipsByDelta(deltaMs, snap)
  }

  fun moveClip(clipId: String, newStartMs: Long, snap: Boolean = true) = withStateLock {
    if (_selectedClipIds.value.contains(clipId) && _selectedClipIds.value.size > 1) {
      val currentStart = _timeline.value.clipView(clipId)?.startMs ?: return
      moveSelectedClipsByDelta(newStartMs - currentStart, snap, referenceClipId = clipId)
      return
    }

    val current = _timeline.value
    val view = current.clipView(clipId) ?: return
    if (isLaneLocked(current, view)) return

    var start = newStartMs.coerceAtLeast(0L)
    if (snap && _isSnappingEnabled.value) {
      val startSnap = calculateSnap(start, ignoreClipIds = setOf(clipId))
      if (startSnap.didSnap) {
        start = startSnap.snappedPosMs
      } else {
        val endSnap = calculateSnap(start + view.durationMs, ignoreClipIds = setOf(clipId))
        if (endSnap.didSnap) start = (endSnap.snappedPosMs - view.durationMs).coerceAtLeast(0L)
      }
    }
    if (start == view.startMs) return

    // A normal clip drag moves only the selected clip. Synchronized movement is reserved for the
    // explicit "move all tracks" action.
    recordHistory(TimelineActionType.MOVE_CLIP, "Move Clip", setOf(clipId))
    _timeline.value = TimelineClipEdits.moveClip(current, clipId, start) ?: current
    setInternalPositionMs(start)
  }

  fun slipClip(clipId: String, deltaMs: Long): Boolean = withStateLock {
    val next = TimelineClipEdits.slipClip(_timeline.value, clipId, deltaMs) ?: return false
    recordHistory(TimelineActionType.GENERIC_EDIT, "Slip Clip", setOf(clipId))
    _timeline.value = next
    true
  }

  fun slideClip(clipId: String, deltaMs: Long, snap: Boolean = true): Boolean = withStateLock {
    val element = findTrackElementForClip(clipId)
    if (element == SelectedTrackElement.None || deltaMs == 0L) return false
    recordHistory(TimelineActionType.MOVE_CLIP, "Slide Clip", setOf(clipId))
    if (element is SelectedTrackElement.Video) {
      if (isTrackLocked(TrackType.MAIN_VIDEO)) return false
      if (_timeline.value.videoClips.none { it.id == clipId }) return false
      val slid = TimelineSourceEdits.slideMainTrackClip(_timeline.value, clipId, deltaMs)
      if (slid != null) {
        _timeline.value = slid
        return true
      }
    }
    moveClipByDelta(clipId, deltaMs, snap)
    true
  }

  private fun alignedPlayheadMs(): Long =
    if (_isFrameSnapping.value) alignToFrame(_currentPositionMs.value) else _currentPositionMs.value

  private fun lockPredicate(timeline: Timeline): (TrackType, Int) -> Boolean =
    { type, lane -> com.example.engine.timeline.TimelineTrackManager.isTrackLocked(timeline, type, lane) }

  private fun findClipUnderPlayhead(): String? {
    val pos = _currentPositionMs.value
    val tl = _timeline.value
    tl.videoClips.firstOrNull { pos >= it.timelineStartMs && pos < it.timelineStartMs + it.durationMs }?.let { return it.id }
    tl.overlayClips.firstOrNull { pos >= it.timelineStartMs && pos < it.timelineStartMs + it.durationMs }?.let { return it.id }
    tl.audioClips.firstOrNull { pos >= it.timelineStartMs && pos < it.timelineStartMs + it.durationMs }?.let { return it.id }
    tl.textClips.firstOrNull { pos >= it.timelineStartMs && pos < it.timelineStartMs + it.durationMs }?.let { return it.id }
    tl.stickerClips.firstOrNull { pos >= it.timelineStartMs && pos < it.timelineStartMs + it.durationMs }?.let { return it.id }
    tl.effectClips.firstOrNull { pos >= it.timelineStartMs && pos < it.timelineStartMs + it.durationMs }?.let { return it.id }
    tl.shapeClips.firstOrNull { pos >= it.timelineStartMs && pos < it.timelineStartMs + it.durationMs }?.let { return it.id }
    return null
  }

  /** Splits the selected clip under the playhead, else the top clip under it; see [TimelineSplitEngine.findTargetClipAtTimestamp]. */
  fun splitAtPlayhead(targetClipId: String? = null): Boolean = withStateLock {
    val playhead = alignedPlayheadMs()
    val clipId = targetClipId
      ?: TimelineSplitEngine.findTargetClipAtTimestamp(_timeline.value, playhead, _selectedElement.value).second
      ?: return false
    splitClipAtTime(clipId, playhead) != null
  }

  /** Splits every clip on every lane that the playhead crosses, as one undoable step. */
  fun splitAllTracksAtPlayhead(): Boolean = withStateLock {
    splitAllClipsAtPlayhead().isNotEmpty()
  }

  /**
   * TL-11: one trim = one undo transaction. [trimClipLeft]/[trimClipRight] each record their own
   * history entry, so this compound trim used to push TWO undo steps for a single action (and a
   * rejected half-trim left a no-op entry behind). A gesture transaction folds both half-trims
   * into one before/after pair: a rejected trim (missing/locked clip, invalid range) commits
   * nothing, and a committed trim restores the exact pre-trim timeline in one Undo press.
   */
  fun trimClip(clipId: String, newStartMs: Long, newDurationMs: Long) {
    val ownsTransaction = !isContinuousActionActive()
    if (ownsTransaction) beginContinuousAction(TimelineActionType.TRIM_LEFT, "Trim Clip", clipId)
    try {
      withStateLock {
        trimClipLeft(clipId, newStartMs, snap = false)
        trimClipRight(clipId, newDurationMs, snap = false)
      }
      if (ownsTransaction) endContinuousAction(success = true)
    } catch (t: Throwable) {
      if (ownsTransaction) endContinuousAction(success = false)
      throw t
    }
  }

  /**
   * Trims a clip's underlying media by setting its source start and end points.
   * Recalculates contiguous timeline positions for main video track clips.
   */
  fun trimClipSourceRange(
    clipId: String,
    newSourceStartMs: Long,
    newSourceEndMs: Long,
    rippleContiguous: Boolean = true
  ): Boolean {
    val current = _timeline.value
    val updated = when (findTrackElementForClip(clipId)) {
      is SelectedTrackElement.Video -> if (isTrackLocked(TrackType.MAIN_VIDEO)) null
        else TimelineSourceEdits.setMainTrackSourceRange(current, clipId, newSourceStartMs, newSourceEndMs, rippleContiguous)
      is SelectedTrackElement.Overlay -> if (isTrackLocked(TrackType.OVERLAY)) null
        else TimelineSourceEdits.setOverlaySourceRange(current, clipId, newSourceStartMs, newSourceEndMs)
      is SelectedTrackElement.Audio -> if (isTrackLocked(TrackType.AUDIO)) null
        else TimelineSourceEdits.setAudioSourceRange(current, clipId, newSourceStartMs, newSourceEndMs)
      else -> null
    } ?: return false
    recordHistory()
    _timeline.value = updated
    return true
  }

  fun resetClipTrim(clipId: String): Boolean {
    val element = findTrackElementForClip(clipId) ?: return false
    if (element is SelectedTrackElement.Video) {
      val clip = _timeline.value.videoClips.find { it.id == clipId } ?: return false
      return trimClipSourceRange(clipId, 0L, TimelineSourceEdits.fullSourceDurationMs(clip), rippleContiguous = true)
    } else if (element is SelectedTrackElement.Overlay) {
      val clip = _timeline.value.overlayClips.find { it.id == clipId } ?: return false
      return trimClipSourceRange(clipId, 0L, TimelineSourceEdits.fullSourceDurationMs(clip), rippleContiguous = false)
    } else if (element is SelectedTrackElement.Audio) {
      // AUDIO-TIMELINE: "Reset trim" used to be a silent no-op for audio clips (no Audio branch
      // here), so an imported audio clip could never be restored to its full source. Restores
      // the whole real source window, bounded by the recorded total when one exists; audio lanes
      // are independent, so no ripple (same semantics as the Overlay branch).
      val clip = _timeline.value.audioClips.find { it.id == clipId } ?: return false
      val fullSource = if (clip.sourceTotalDurationMs > 0L) {
        clip.sourceTotalDurationMs
      } else {
        maxOf(clip.sourceEndMs, clip.durationMs)
      }
      return trimClipSourceRange(clipId, 0L, fullSource, rippleContiguous = false)
    }
    return false
  }

  fun setClipInPointAtPlayhead(clipId: String): Boolean {
    val element = findTrackElementForClip(clipId) ?: return false
    val currentPlayhead = _currentPositionMs.value
    if (element is SelectedTrackElement.Video) {
      val clip = _timeline.value.videoClips.find { it.id == clipId } ?: return false
      val sourcePos = clip.timelineToSourceMs(currentPlayhead)
      return trimClipSourceRange(clipId, sourcePos, clip.sourceEndMs, rippleContiguous = true)
    } else if (element is SelectedTrackElement.Overlay) {
      val clip = _timeline.value.overlayClips.find { it.id == clipId } ?: return false
      val sourcePos = clip.timelineToSourceMs(currentPlayhead)
      return trimClipSourceRange(clipId, sourcePos, clip.sourceEndMs, rippleContiguous = false)
    }
    return false
  }

  fun setClipOutPointAtPlayhead(clipId: String): Boolean {
    val element = findTrackElementForClip(clipId) ?: return false
    val currentPlayhead = _currentPositionMs.value
    if (element is SelectedTrackElement.Video) {
      val clip = _timeline.value.videoClips.find { it.id == clipId } ?: return false
      val sourcePos = clip.timelineToSourceMs(currentPlayhead)
      return trimClipSourceRange(clipId, clip.sourceStartMs, sourcePos, rippleContiguous = true)
    } else if (element is SelectedTrackElement.Overlay) {
      val clip = _timeline.value.overlayClips.find { it.id == clipId } ?: return false
      val sourcePos = clip.timelineToSourceMs(currentPlayhead)
      return trimClipSourceRange(clipId, clip.sourceStartMs, sourcePos, rippleContiguous = false)
    }
    return false
  }

  fun rippleDelete(clipIds: Set<String> = emptySet()): Boolean {
    val targets = if (clipIds.isNotEmpty()) clipIds else _selectedClipIds.value
    if (targets.isEmpty()) return deleteSelected()
    val desc = if (targets.size > 1) "Ripple Delete (${targets.size} clips)" else "Ripple Delete Clip"
    recordHistory(TimelineActionType.RIPPLE_DELETE, desc, targets)
    val next = TimelineClipEdits.rippleDelete(_timeline.value, targets) ?: return false
    _timeline.value = next
    enforceZeroPointLock()
    clearSelection()
    return true
  }

  fun normalDelete(clipIds: Set<String> = emptySet()): Boolean {
    val targets = if (clipIds.isNotEmpty()) clipIds else _selectedClipIds.value
    if (targets.isEmpty()) {
      val selected = _selectedElement.value
      val singleId = when (selected) {
        is SelectedTrackElement.Video -> selected.clipId
        is SelectedTrackElement.Overlay -> selected.clipId
        is SelectedTrackElement.Audio -> selected.clipId
        is SelectedTrackElement.Text -> selected.clipId
        is SelectedTrackElement.Sticker -> selected.clipId
        is SelectedTrackElement.Effect -> selected.clipId
        is SelectedTrackElement.Shape -> selected.clipId
        SelectedTrackElement.None -> null
      }
      if (singleId == null) return false
      return normalDelete(setOf(singleId))
    }
    val desc = if (targets.size > 1) "Delete (${targets.size} clips)" else "Delete Clip"
    recordHistory(TimelineActionType.DELETE_CLIP, desc, targets)
    val next = TimelineClipEdits.normalDelete(_timeline.value, targets) ?: return false
    _timeline.value = next
    enforceZeroPointLock()
    clearSelection()
    return true
  }

  fun deleteSelected(): Boolean {
    val targets = _selectedClipIds.value
    if (targets.isNotEmpty()) {
      return normalDelete(targets)
    }
    val selected = _selectedElement.value
    return when (selected) {
      is SelectedTrackElement.Video -> normalDelete(setOf(selected.clipId))
      is SelectedTrackElement.Overlay -> normalDelete(setOf(selected.clipId))
      is SelectedTrackElement.Audio -> normalDelete(setOf(selected.clipId))
      is SelectedTrackElement.Text -> normalDelete(setOf(selected.clipId))
      is SelectedTrackElement.Sticker -> normalDelete(setOf(selected.clipId))
      is SelectedTrackElement.Effect -> normalDelete(setOf(selected.clipId))
      is SelectedTrackElement.Shape -> normalDelete(setOf(selected.clipId))
      SelectedTrackElement.None -> false
    }
  }

  fun deleteSelectedClips(ripple: Boolean = false): Boolean {
    val targets = _selectedClipIds.value
    return if (ripple) rippleDelete(targets) else normalDelete(targets)
  }

  fun deleteClips(clipIds: Set<String>, ripple: Boolean = false): Boolean {
    return if (ripple) rippleDelete(clipIds) else normalDelete(clipIds)
  }

  fun duplicateClips(clipIds: Set<String> = emptySet()): Boolean {
    val targets = if (clipIds.isNotEmpty()) clipIds else _selectedClipIds.value
    if (targets.isEmpty()) return duplicateSelected()
    recordHistory()
    val newVideo = _timeline.value.videoClips.toMutableList()
    val newOverlay = _timeline.value.overlayClips.toMutableList()
    val newAudio = _timeline.value.audioClips.toMutableList()
    val newText = _timeline.value.textClips.toMutableList()
    val newSticker = _timeline.value.stickerClips.toMutableList()
    val newEffect = _timeline.value.effectClips.toMutableList()
    val newShape = _timeline.value.shapeClips.toMutableList()
    val newSelected = mutableSetOf<String>()
    // Duplicated media clip -> (new clip id, start-offset shift), consumed below to carry the
    // host's committed effect clips onto each duplicate.
    val duplicatedMedia = mutableMapOf<String, Pair<String, Long>>()

    if (!isTrackLocked(TrackType.MAIN_VIDEO)) {
      _timeline.value.videoClips.filter { it.id in targets }.forEach { clip ->
        val newId = UUID.randomUUID().toString()
        // TL-05: the main video track is PACKED back-to-back - the duplicate's start is exactly
        // where the next packed clip begins. RIPPLE-insert policy: shift every downstream main
        // clip by the copy's duration so the new copy never overlaps existing media.
        // Accumulate on the WORKING list: rebuilding from the still-uncommitted original here
        // erased the previous iteration's copy + ripple, silently dropping all but the last
        // duplicate when several main clips were duplicated in one multi-select operation. The
        // host's CURRENT (working-list) start is what matters: an earlier duplicate of the same
        // operation already rippled it, and a stale pre-edit start would tear the packing.
        val hostStartMs = newVideo.firstOrNull { it.id == clip.id }?.timelineStartMs
          ?: clip.timelineStartMs
        val copy = clip.copy(
          id = newId,
          timelineStartMs = hostStartMs + clip.durationMs,
          cutoutClip = duplicatedCutoutRecord(clip, newId),
        )
        val insertAt = copy.timelineStartMs
        for (i in newVideo.indices) {
          val it = newVideo[i]
          if (it.id != clip.id && it.timelineStartMs >= insertAt) {
            newVideo[i] = it.copy(timelineStartMs = it.timelineStartMs + clip.durationMs)
          }
        }
        newVideo.add(copy)
        newSelected.add(copy.id)
        // The effect-carry shift must be the duplicate's TRUE offset from the original host
        // start. Storing just `durationMs` is wrong for hosts that an earlier duplicate of this
        // same operation already rippled: the carried effect row would land beside the
        // duplicate's OLD position (for BODY effects, which use their own window, that means a
        // silent no-op on the duplicate).
        duplicatedMedia[clip.id] = newId to (copy.timelineStartMs - clip.timelineStartMs)
      }
    }
    if (!isTrackLocked(TrackType.OVERLAY)) {
      _timeline.value.overlayClips.filter { it.id in targets }.forEach { clip ->
        val newId = UUID.randomUUID().toString()
        val copy = clip.copy(
          id = newId,
          timelineStartMs = clip.timelineStartMs + clip.durationMs,
          cutoutClip = duplicatedCutoutRecord(clip, newId),
        )
        newOverlay.add(copy)
        newSelected.add(copy.id)
        duplicatedMedia[clip.id] = newId to clip.durationMs
      }
    }
    if (!isTrackLocked(TrackType.AUDIO)) {
      _timeline.value.audioClips.filter { it.id in targets }.forEach { clip ->
        val copy = clip.copy(id = UUID.randomUUID().toString(), timelineStartMs = clip.timelineStartMs + clip.durationMs)
        newAudio.add(copy)
        newSelected.add(copy.id)
      }
    }
    if (!isTrackLocked(TrackType.TEXT)) {
      _timeline.value.textClips.filter { it.id in targets }.forEach { clip ->
        val copy = clip.copy(
          id = UUID.randomUUID().toString(),
          timelineStartMs = clip.timelineStartMs,
          posX = (clip.posX + 0.05f).coerceIn(-1.5f, 1.5f),
          posY = (clip.posY + 0.05f).coerceIn(-1.5f, 1.5f)
        )
        newText.add(copy)
        newSelected.add(copy.id)
      }
    }
    if (!isTrackLocked(TrackType.STICKER)) {
      _timeline.value.stickerClips.filter { it.id in targets }.forEach { clip ->
        val copy = clip.copy(id = UUID.randomUUID().toString(), timelineStartMs = clip.timelineStartMs + clip.durationMs)
        newSticker.add(copy)
        newSelected.add(copy.id)
      }
    }
    if (!isTrackLocked(TrackType.EFFECT)) {
      _timeline.value.effectClips.filter { it.id in targets }.forEach { clip ->
        // When the effect row's HOST was duplicated in the same operation, the row copy rides to
        // the duplicate; otherwise it keeps targeting its original host (an effect-row duplicate
        // means "one more of this effect on the same target"). Without the retarget, a
        // multi-select of a clip AND its effect row would double the effect on the original host
        // (the row copy) AND on the duplicate (the carry block below).
        val newHostId = clip.targetClipId?.let { duplicatedMedia[it]?.first }
        val copy = clip.copy(
          id = UUID.randomUUID().toString(),
          timelineStartMs = clip.timelineStartMs + clip.durationMs,
          targetClipId = newHostId ?: clip.targetClipId
        )
        newEffect.add(copy)
        newSelected.add(copy.id)
      }
    }
    // Duplicated media clips must CARRY their per-clip effects: EffectClips attach to their host
    // by targetClipId, so a duplicate used to render without its committed Video/Photo effect
    // while the original kept it. Copy each host's effect clips onto its duplicate (new id,
    // retargeted host, window shifted by the duplicate's start offset - body effects keep their
    // clip-relative window).
    if (!isTrackLocked(TrackType.EFFECT) && duplicatedMedia.isNotEmpty()) {
      _timeline.value.effectClips.forEach { effect ->
        // An effect ROW that was explicitly duplicated above already rode to its new host -
        // carrying it again would put two copies on the duplicate.
        if (effect.id in targets) return@forEach
        val host = effect.targetClipId?.let { duplicatedMedia[it] } ?: return@forEach
        val (newHostId, startShiftMs) = host
        newEffect.add(
          effect.copy(
            id = UUID.randomUUID().toString(),
            targetClipId = newHostId,
            timelineStartMs = effect.timelineStartMs + startShiftMs
          )
        )
      }
    }

    // TL-02: shapes duplicate like every other clip type (timing, transform, color, opacity and
    // keyframes are carried by the data-class copy).
    if (!isTrackLocked(TrackType.SHAPE)) {
      _timeline.value.shapeClips.filter { it.id in targets }.forEach { clip ->
        val copy = clip.copy(id = UUID.randomUUID().toString(), timelineStartMs = clip.timelineStartMs + clip.durationMs)
        newShape.add(copy)
        newSelected.add(copy.id)
      }
    }

    _timeline.value = CompoundClipOps.rebindCopiedShells(
      _timeline.value.copy(
        videoClips = newVideo.sortedBy { it.timelineStartMs },
        overlayClips = newOverlay.sortedBy { it.timelineStartMs },
        audioClips = newAudio.sortedBy { it.timelineStartMs },
        textClips = newText.sortedBy { it.timelineStartMs },
        stickerClips = newSticker.sortedBy { it.timelineStartMs },
        effectClips = newEffect.sortedBy { it.timelineStartMs },
        shapeClips = newShape.sortedBy { it.timelineStartMs }
      )
    )
    // TL-03: single source of truth - replace() sets the id-set AND focuses the first clip,
    // so the focused element can never point at a clip outside the id-set.
    selection.replace(newSelected)
    return true
  }

  /** Duplicates the selected element. An undo step is recorded only when a duplicate was really created. */
  fun duplicateSelected(): Boolean {
    val before = _timeline.value
    val created = duplicateSelectedInternal()
    if (created && _timeline.value !== before) {
      withStateLock {
        actionManager.recordPreEditHistory(TimelineActionType.GENERIC_EDIT, TimelineActionType.GENERIC_EDIT.displayName, before, emptySet())
      }
    }
    return created
  }

  private fun duplicateSelectedInternal(): Boolean {
    val selected = _selectedElement.value
    when (selected) {
      is SelectedTrackElement.Video -> {
        if (isTrackLocked(TrackType.MAIN_VIDEO)) return false
        val clip = _timeline.value.videoClips.find { it.id == selected.clipId } ?: return false
        val copy = clip.copy(id = UUID.randomUUID().toString(), timelineStartMs = clip.timelineStartMs + clip.durationMs)
        val list = _timeline.value.videoClips.toMutableList()
        // TL-05 ripple-insert, same rule as duplicateClips: shift every downstream main clip so
        // the duplicate never overlaps the packed track. Without this, the single-selection
        // duplicate overlapped the next clip (double audio + nondeterministic mainVideoClipAt).
        for (i in list.indices) {
          val existing = list[i]
          if (existing.id != clip.id && existing.timelineStartMs >= copy.timelineStartMs) {
            list[i] = existing.copy(timelineStartMs = existing.timelineStartMs + clip.durationMs)
          }
        }
        list.add(copy)
        // Carry the host's effect clips onto the duplicate (same rule as duplicateClips), so a
        // single-clip duplicate keeps its committed Video/Photo effects too.
        val effectClips = if (isTrackLocked(TrackType.EFFECT)) _timeline.value.effectClips else {
          _timeline.value.effectClips + _timeline.value.effectClips.mapNotNull { effect ->
            if (effect.targetClipId != clip.id) return@mapNotNull null
            effect.copy(
              id = UUID.randomUUID().toString(),
              targetClipId = copy.id,
              timelineStartMs = effect.timelineStartMs + clip.durationMs
            )
          }
        }
        _timeline.value = CompoundClipOps.rebindCopiedShells(
          _timeline.value.copy(videoClips = list, effectClips = effectClips)
        )
        selectElement(SelectedTrackElement.Video(copy.id))
        return true
      }
      is SelectedTrackElement.Overlay -> {
        if (isTrackLocked(TrackType.OVERLAY)) return false
        val clip = _timeline.value.overlayClips.find { it.id == selected.clipId } ?: return false
        val copy = clip.copy(id = UUID.randomUUID().toString(), timelineStartMs = clip.timelineStartMs + clip.durationMs)
        val list = _timeline.value.overlayClips.toMutableList()
        list.add(copy)
        // Carry the host's effect clips onto the duplicate (same rule as duplicateClips).
        val effectClips = if (isTrackLocked(TrackType.EFFECT)) _timeline.value.effectClips else {
          _timeline.value.effectClips + _timeline.value.effectClips.mapNotNull { effect ->
            if (effect.targetClipId != clip.id) return@mapNotNull null
            effect.copy(
              id = UUID.randomUUID().toString(),
              targetClipId = copy.id,
              timelineStartMs = effect.timelineStartMs + clip.durationMs
            )
          }
        }
        _timeline.value = CompoundClipOps.rebindCopiedShells(
          _timeline.value.copy(overlayClips = list, effectClips = effectClips)
        )
        selectElement(SelectedTrackElement.Overlay(copy.id))
        return true
      }
      is SelectedTrackElement.Text -> {
        if (isTrackLocked(TrackType.TEXT)) return false
        val clip = _timeline.value.textClips.find { it.id == selected.clipId } ?: return false
        val copy = clip.copy(
          id = UUID.randomUUID().toString(),
          timelineStartMs = clip.timelineStartMs,
          posX = (clip.posX + 0.05f).coerceIn(-1.5f, 1.5f),
          posY = (clip.posY + 0.05f).coerceIn(-1.5f, 1.5f)
        )
        val list = _timeline.value.textClips.toMutableList()
        list.add(copy)
        _timeline.value = _timeline.value.copy(textClips = list)
        selectElement(SelectedTrackElement.Text(copy.id))
        return true
      }
      is SelectedTrackElement.Audio -> {
        if (isTrackLocked(TrackType.AUDIO)) return false
        val clip = _timeline.value.audioClips.find { it.id == selected.clipId } ?: return false
        val copy = clip.copy(id = UUID.randomUUID().toString(), timelineStartMs = clip.timelineStartMs + clip.durationMs)
        val list = _timeline.value.audioClips.toMutableList()
        list.add(copy)
        _timeline.value = _timeline.value.copy(audioClips = list)
        selectElement(SelectedTrackElement.Audio(copy.id))
        return true
      }
      is SelectedTrackElement.Sticker -> {
        if (isTrackLocked(TrackType.STICKER)) return false
        val clip = _timeline.value.stickerClips.find { it.id == selected.clipId } ?: return false
        val copy = clip.copy(id = UUID.randomUUID().toString(), timelineStartMs = clip.timelineStartMs + clip.durationMs)
        val list = _timeline.value.stickerClips.toMutableList()
        list.add(copy)
        _timeline.value = _timeline.value.copy(stickerClips = list)
        selectElement(SelectedTrackElement.Sticker(copy.id))
        return true
      }
      is SelectedTrackElement.Effect -> {
        if (isTrackLocked(TrackType.EFFECT)) return false
        val clip = _timeline.value.effectClips.find { it.id == selected.clipId } ?: return false
        val copy = clip.copy(id = UUID.randomUUID().toString(), timelineStartMs = clip.timelineStartMs + clip.durationMs)
        val list = _timeline.value.effectClips.toMutableList()
        list.add(copy)
        _timeline.value = _timeline.value.copy(effectClips = list)
        selectElement(SelectedTrackElement.Effect(copy.id))
        return true
      }
      is SelectedTrackElement.Shape -> {
        // TL-02: single-selection duplicate for shapes (previously fell through to `else -> false`).
        if (isTrackLocked(TrackType.SHAPE) || selected.clipId.let { id -> _timeline.value.shapeClips.find { it.id == id }?.isLocked == true }) return false
        val clip = _timeline.value.shapeClips.find { it.id == selected.clipId } ?: return false
        val copy = clip.copy(id = UUID.randomUUID().toString(), timelineStartMs = clip.timelineStartMs + clip.durationMs)
        val list = _timeline.value.shapeClips.toMutableList()
        list.add(copy)
        _timeline.value = _timeline.value.copy(shapeClips = list)
        selectElement(SelectedTrackElement.Shape(copy.id))
        return true
      }
      else -> return false
    }
  }

  fun copySelectedClips() {
    withStateLock {
      val targets = _selectedClipIds.value
      if (targets.isEmpty()) return
      val copies = mutableListOf<Any>()
      _timeline.value.videoClips.filter { it.id in targets }.forEach { copies.add(it) }
      _timeline.value.overlayClips.filter { it.id in targets }.forEach { copies.add(it) }
      _timeline.value.audioClips.filter { it.id in targets }.forEach { copies.add(it) }
      _timeline.value.textClips.filter { it.id in targets }.forEach { copies.add(it) }
      _timeline.value.stickerClips.filter { it.id in targets }.forEach { copies.add(it) }
      _timeline.value.effectClips.filter { it.id in targets }.forEach { copies.add(it) }
      _timeline.value.shapeClips.filter { it.id in targets }.forEach { copies.add(it) }
      _timeline.value.compoundClips.filter { it.id in targets }.forEach { copies.add(it) }
      _clipboardClips.value = copies
    }
  }

  fun pasteClipsAtPlayhead(): Boolean {
    val items = _clipboardClips.value
    if (items.isEmpty()) return false
    recordHistory()
    val playhead = _currentPositionMs.value
    val newVideo = _timeline.value.videoClips.toMutableList()
    val newOverlay = _timeline.value.overlayClips.toMutableList()
    val newAudio = _timeline.value.audioClips.toMutableList()
    val newText = _timeline.value.textClips.toMutableList()
    val newSticker = _timeline.value.stickerClips.toMutableList()
    val newEffect = _timeline.value.effectClips.toMutableList()
    val newShape = _timeline.value.shapeClips.toMutableList()
    val newSelected = mutableSetOf<String>()

    items.forEach { item ->
      when (item) {
        is VideoClip -> {
          if (item.trackIndex > 0) {
            // An overlay/PIP clip must return to its overlay lane. Pasting it onto the packed
            // main track rippled and corrupted the main track and destroyed the layering
            // (duplicate paths already route overlays back to their own lane).
            if (!isTrackLocked(TrackType.OVERLAY)) {
              val copy = item.copy(id = UUID.randomUUID().toString(), timelineStartMs = playhead)
              newOverlay.add(copy)
              newSelected.add(copy.id)
            }
          } else if (!isTrackLocked(TrackType.MAIN_VIDEO)) {
            val copy = item.copy(id = UUID.randomUUID().toString(), timelineStartMs = playhead)
            // TL-05: RIPPLE-insert policy on the packed main track - make room for the pasted
            // clip by shifting downstream main clips instead of overlapping them (which made
            // mainVideoClipAt nondeterministic and double-mixed the audio). Accumulate on the
            // WORKING list: rebuilding from the uncommitted original erased the previous
            // iteration's shift + copy, dropping all but the last pasted main clip.
            for (i in newVideo.indices) {
              val it = newVideo[i]
              if (it.timelineStartMs >= playhead) {
                newVideo[i] = it.copy(timelineStartMs = it.timelineStartMs + item.durationMs)
              }
            }
            newVideo.add(copy)
            newSelected.add(copy.id)
          }
        }
        is AudioClip -> {
          if (!isTrackLocked(TrackType.AUDIO)) {
            val copy = item.copy(id = UUID.randomUUID().toString(), timelineStartMs = playhead)
            newAudio.add(copy)
            newSelected.add(copy.id)
          }
        }
        is TextClip -> {
          if (!isTrackLocked(TrackType.TEXT)) {
            val copy = item.copy(id = UUID.randomUUID().toString(), timelineStartMs = playhead)
            newText.add(copy)
            newSelected.add(copy.id)
          }
        }
        is StickerClip -> {
          if (!isTrackLocked(TrackType.STICKER)) {
            val copy = item.copy(id = UUID.randomUUID().toString(), timelineStartMs = playhead)
            newSticker.add(copy)
            newSelected.add(copy.id)
          }
        }
        is EffectClip -> {
          if (!isTrackLocked(TrackType.EFFECT)) {
            val copy = item.copy(id = UUID.randomUUID().toString(), timelineStartMs = playhead)
            newEffect.add(copy)
            newSelected.add(copy.id)
          }
        }
        is ShapeClip -> {
          // TL-02: shapes paste like every other clip type.
          if (!isTrackLocked(TrackType.SHAPE)) {
            val copy = item.copy(id = UUID.randomUUID().toString(), timelineStartMs = playhead)
            newShape.add(copy)
            newSelected.add(copy.id)
          }
        }
      }
    }

    val pastedCompounds = items.filterIsInstance<CompoundClip>()
    _timeline.value = CompoundClipOps.rebindCopiedShells(
      _timeline.value.copy(
        videoClips = newVideo.sortedBy { it.timelineStartMs },
        overlayClips = newOverlay.sortedBy { it.timelineStartMs },
        audioClips = newAudio.sortedBy { it.timelineStartMs },
        textClips = newText.sortedBy { it.timelineStartMs },
        stickerClips = newSticker.sortedBy { it.timelineStartMs },
        effectClips = newEffect.sortedBy { it.timelineStartMs },
        shapeClips = newShape.sortedBy { it.timelineStartMs },
        compoundClips = (_timeline.value.compoundClips + pastedCompounds).distinctBy { it.id }
      )
    )
    // TL-03: single source of truth - replace() sets the id-set AND focuses the first clip,
    // so the focused element can never point at a clip outside the id-set.
    selection.replace(newSelected)
    return true
  }

  fun replaceMedia(
    clipId: String,
    newUri: String,
    newName: String,
    newDurationMs: Long? = null,
    isVideo: Boolean? = null
  ): Boolean = withStateLock {
    // XC-06: the whole mutation runs under the state lock. This method is invoked from UI
    // coroutines on Dispatchers.Default (the Replace Media picker extracts metadata off the
    // main thread first), while every other mutator runs on Main - the previously unlocked
    // read-modify-write of videoClips/overlayClips/audioClips could interleave with a
    // concurrent Main writer and lose one side's update (same race addOverlayClip was
    // fixed for). withStateLock, not update{}: history record + element lookup + list map
    // must stay atomic together (see the withStateLock contract above).
    val element = findTrackElementForClip(clipId)
    when (element) {
      is SelectedTrackElement.Video -> {
        if (isTrackLocked(TrackType.MAIN_VIDEO)) return false
        recordHistory()
        val list = _timeline.value.videoClips.map { clip ->
          if (clip.id == clipId) {
            clip.copy(
              uri = newUri,
              name = newName,
              isVideo = isVideo ?: clip.isVideo,
              durationMs = newDurationMs ?: clip.durationMs,
              sourceEndMs = newDurationMs ?: clip.sourceEndMs
            )
          } else clip
        }
        _timeline.value = _timeline.value.copy(videoClips = list)
        return true
      }
      is SelectedTrackElement.Overlay -> {
        if (isTrackLocked(TrackType.OVERLAY)) return false
        recordHistory()
        val list = _timeline.value.overlayClips.map { clip ->
          if (clip.id == clipId) {
            clip.copy(
              uri = newUri,
              name = newName,
              isVideo = isVideo ?: clip.isVideo,
              durationMs = newDurationMs ?: clip.durationMs,
              sourceEndMs = newDurationMs ?: clip.sourceEndMs
            )
          } else clip
        }
        _timeline.value = _timeline.value.copy(overlayClips = list)
        return true
      }
      is SelectedTrackElement.Audio -> {
        if (isTrackLocked(TrackType.AUDIO)) return false
        recordHistory()
        val list = _timeline.value.audioClips.map { clip ->
          if (clip.id == clipId) {
            // The new media replaces the whole source: keep the trim bounds and the stored
            // waveform consistent with the NEW file. The old code kept sourceTotalDurationMs of
            // the previous file (trim extension was bounded by a stale length) and the previous
            // waveform (peak/silence tools analyzed audio that is no longer on the clip).
            val uriChanged = clip.uri != newUri
            clip.copy(
              uri = newUri,
              title = newName,
              durationMs = newDurationMs ?: clip.durationMs,
              sourceEndMs = newDurationMs ?: clip.sourceEndMs,
              sourceTotalDurationMs = newDurationMs ?: clip.sourceTotalDurationMs,
              waveformData = if (uriChanged) emptyList() else clip.waveformData
            )
          } else clip
        }
        _timeline.value = _timeline.value.copy(audioClips = list)
        return true
      }
      else -> return false
    }
  }

  /**
   * Applies the reversed media produced by
   * [com.example.engine.media.reverse.VideoReverseEngine] to ONE timeline clip.
   *
   * What changes: only the clip's media reference (+ its source window, which now starts at 0 of the
   * new file, its total duration, and its audio/geometry facts that the reversed file reports).
   *
   * What is preserved on purpose, because a reverse is not a re-edit: timeline position, timeline
   * duration (so nothing else on the timeline moves), speed / speed curve, track + lane index,
   * transforms, crop, rotation, opacity, blend mode, every filter / grade / retouch / mask / keyframe
   * / animation / motion-track / AR / chroma value, and the surrounding overlays, text, stickers and
   * effects, which all live on their own clips.
   *
   * The ORIGINAL media is never deleted or overwritten: the reversed picture is a new file and the
   * previous URI is remembered in [VideoClip.reverseSourceUri], so Undo, Redo and "Restore original"
   * can all go back. Exactly one Undo step is recorded, and only when the media really changed.
   *
   * @return true when the clip was found (and the reversed media applied).
   */
  fun applyReversedMedia(
    clipId: String,
    reversedUri: String,
    reversedDurationMs: Long,
    hasAudio: Boolean,
    width: Int = 0,
    height: Int = 0,
    frameRate: Float = 0f,
    naturalRotation: Int = 0
  ): Boolean = withStateLock {
    if (reversedUri.isBlank() || reversedDurationMs <= 0L) return@withStateLock false
    val newSourceDuration = reversedDurationMs.coerceAtLeast(1L)

    fun applyTo(clip: VideoClip): VideoClip = clip.copy(
      uri = reversedUri,
      name = reversedClipName(clip.name),
      isVideo = true,
      // The picture itself is now reversed: keeping the playback flag would reverse it twice.
      isReversed = false,
      sourceStartMs = 0L,
      sourceEndMs = newSourceDuration,
      sourceTotalDurationMs = newSourceDuration,
      hasAudio = hasAudio,
      width = if (width > 0) width else clip.width,
      height = if (height > 0) height else clip.height,
      frameRate = if (frameRate > 1f) frameRate else clip.frameRate,
      naturalRotation = naturalRotation,
      reverseSourceUri = clip.reverseSourceUri ?: clip.uri,
      // TL-04: remember the exact source window of the pre-reverse clip so "Restore original"
      // can put back the trimmed window instead of the whole file.
      reverseSourceStartMs = clip.reverseSourceStartMs ?: clip.sourceStartMs,
      reverseSourceEndMs = clip.reverseSourceEndMs ?: clip.sourceEndMs,
      freezeFrameAtMs = clip.freezeFrameAtMs?.coerceIn(0L, newSourceDuration)
    )

    val videoClip = _timeline.value.videoClips.firstOrNull { it.id == clipId }
    if (videoClip != null) {
      if (isTrackLocked(TrackType.MAIN_VIDEO)) return@withStateLock false
      if (videoClip.uri == reversedUri) return@withStateLock false
      recordHistory(TimelineActionType.REVERSE_VIDEO, "Reverse Video", setOf(clipId))
      _timeline.value = _timeline.value.copy(
        videoClips = _timeline.value.videoClips.map { if (it.id == clipId) applyTo(it) else it }
      )
      return@withStateLock true
    }

    val overlayClip = _timeline.value.overlayClips.firstOrNull { it.id == clipId }
    if (overlayClip != null) {
      if (isTrackLocked(TrackType.OVERLAY)) return@withStateLock false
      if (overlayClip.uri == reversedUri) return@withStateLock false
      recordHistory(TimelineActionType.REVERSE_VIDEO, "Reverse Video", setOf(clipId))
      _timeline.value = _timeline.value.copy(
        overlayClips = _timeline.value.overlayClips.map { if (it.id == clipId) applyTo(it) else it }
      )
      return@withStateLock true
    }
    false
  }

  /**
   * Points a reversed clip back at the media it had before the first reversal
   * ([VideoClip.reverseSourceUri]); the reversed artifact stays on disk for Redo.
   *
   * [durationMs] of the original is supplied by the caller because it re-probes the source (the
   * timeline only remembers the current file's geometry). Undoable, one step.
   */
  fun restoreOriginalClipMedia(
    clipId: String,
    durationMs: Long,
    hasAudio: Boolean
  ): Boolean = withStateLock {
    fun restore(clip: VideoClip): VideoClip? {
      val original = clip.reverseSourceUri ?: return null
      if (original == clip.uri) return null
      val duration = durationMs.coerceAtLeast(1L)
      // TL-04: restore the EXACT pre-reverse source window. The clip's timeline slot
      // (durationMs/speed) was never changed by reversal, so the window is either the persisted
      // pre-reverse window (new projects) or derived from durationMs × speed (projects reversed
      // before that field existed). The old code wrote the WHOLE file duration into the window:
      // a 10s trimmed clip came back as a 30s window played at 1/3 speed on a 10s slot.
      val windowMs = clip.reverseSourceStartMs?.let { start ->
        val end = clip.reverseSourceEndMs ?: duration
        (end - start).coerceIn(1L, duration)
      } ?: (clip.durationMs.toFloat() * clip.speed.coerceAtLeast(0.01f)).toLong()
        .coerceIn(1L, duration)
      val start = (clip.reverseSourceStartMs ?: 0L).coerceIn(0L, (duration - windowMs).coerceAtLeast(0L))
      return clip.copy(
        uri = original,
        name = clip.name.removeSuffix(REVERSED_NAME_SUFFIX).ifBlank { clip.name },
        isReversed = false,
        sourceStartMs = start,
        sourceEndMs = start + windowMs,
        sourceTotalDurationMs = duration,
        hasAudio = hasAudio,
        reverseSourceUri = null,
        reverseSourceStartMs = null,
        reverseSourceEndMs = null,
        freezeFrameAtMs = clip.freezeFrameAtMs?.coerceIn(0L, windowMs)
      )
    }
    val videoClip = _timeline.value.videoClips.firstOrNull { it.id == clipId }
    if (videoClip != null) {
      val restored = restore(videoClip) ?: return@withStateLock false
      if (isTrackLocked(TrackType.MAIN_VIDEO)) return@withStateLock false
      recordHistory(TimelineActionType.REVERSE_VIDEO, "Restore Original Media", setOf(clipId))
      _timeline.value = _timeline.value.copy(
        videoClips = _timeline.value.videoClips.map { if (it.id == clipId) restored else it }
      )
      return@withStateLock true
    }
    val overlayClip = _timeline.value.overlayClips.firstOrNull { it.id == clipId }
    if (overlayClip != null) {
      val restored = restore(overlayClip) ?: return@withStateLock false
      if (isTrackLocked(TrackType.OVERLAY)) return@withStateLock false
      recordHistory(TimelineActionType.REVERSE_VIDEO, "Restore Original Media", setOf(clipId))
      _timeline.value = _timeline.value.copy(
        overlayClips = _timeline.value.overlayClips.map { if (it.id == clipId) restored else it }
      )
      return@withStateLock true
    }
    false
  }

  private fun reversedClipName(name: String): String {
    val base = name.removeSuffix(REVERSED_NAME_SUFFIX)
    return "$base$REVERSED_NAME_SUFFIX"
  }

  /**
   * Legacy playback-flag toggle (see [toggleSelectedClipReverse]).
   *
   * Kept because other call sites (and the keyframe/animation tooling) still use it, but the
   * History entry is now only written when a clip was actually found AND the flag changed; the old
   * code recorded a step first and returned false afterwards, which left Undo with no-op entries.
   */
  fun toggleReverseSelectedClip(clipId: String? = null): Boolean {
    val targetId = clipId ?: _selectedClipIds.value.firstOrNull() ?: return false
    val element = findTrackElementForClip(targetId)
    if (element !is SelectedTrackElement.Video &&
      element !is SelectedTrackElement.Overlay &&
      element !is SelectedTrackElement.Audio
    ) return false
    recordHistory(TimelineActionType.REVERSE_VIDEO, "Reverse Playback Flag", setOf(targetId))
    return when (element) {
      is SelectedTrackElement.Video -> {
        val list = _timeline.value.videoClips.map {
          if (it.id == targetId) it.copy(isReversed = !it.isReversed) else it
        }
        _timeline.value = _timeline.value.copy(videoClips = list)
        true
      }
      is SelectedTrackElement.Overlay -> {
        val list = _timeline.value.overlayClips.map {
          if (it.id == targetId) it.copy(isReversed = !it.isReversed) else it
        }
        _timeline.value = _timeline.value.copy(overlayClips = list)
        true
      }
      is SelectedTrackElement.Audio -> {
        val list = _timeline.value.audioClips.map {
          if (it.id == targetId) it.copy(isReversed = !it.isReversed) else it
        }
        _timeline.value = _timeline.value.copy(audioClips = list)
        true
      }
      else -> false
    }
  }

  fun toggleClipBackgroundRemoval(clipId: String? = null): Boolean {
    val targetId = clipId ?: _selectedClipIds.value.firstOrNull() ?: findClipUnderPlayhead() ?: return false
    // TL-14: confirm the target exists BEFORE recording history; a tap on an absent clip must
    // not push an empty undo entry.
    val targetIsVideo = _timeline.value.videoClips.any { it.id == targetId }
    val targetIsOverlay = !targetIsVideo && _timeline.value.overlayClips.any { it.id == targetId }
    if (!targetIsVideo && !targetIsOverlay) return false
    recordHistory(TimelineActionType.BG_REMOVAL, TimelineActionType.BG_REMOVAL.displayName, setOf(targetId))
    var updated = false
    val newVideos = _timeline.value.videoClips.map {
      if (it.id == targetId) { updated = true; it.copy(isBackgroundRemoved = !it.isBackgroundRemoved) } else it
    }
    if (updated) { _timeline.value = _timeline.value.copy(videoClips = newVideos); return true }
    val newOverlays = _timeline.value.overlayClips.map {
      if (it.id == targetId) { updated = true; it.copy(isBackgroundRemoved = !it.isBackgroundRemoved) } else it
    }
    if (updated) { _timeline.value = _timeline.value.copy(overlayClips = newOverlays); return true }
    return false
  }

  fun toggleMotionBlur(clipId: String? = null): Boolean {
    val targetId = clipId ?: _selectedClipIds.value.firstOrNull() ?: findClipUnderPlayhead() ?: return false
    recordHistory()
    var updated = false
    val newVideos = _timeline.value.videoClips.map {
      if (it.id == targetId) { updated = true; it.copy(motionBlurEnabled = !it.motionBlurEnabled) } else it
    }
    if (updated) { _timeline.value = _timeline.value.copy(videoClips = newVideos); return true }
    val newOverlays = _timeline.value.overlayClips.map {
      if (it.id == targetId) { updated = true; it.copy(motionBlurEnabled = !it.motionBlurEnabled) } else it
    }
    if (updated) { _timeline.value = _timeline.value.copy(overlayClips = newOverlays); return true }
    return false
  }

  fun setClipOpacity(clipId: String? = null, opacity: Float): Boolean {
    val targetId = clipId ?: _selectedClipIds.value.firstOrNull() ?: findClipUnderPlayhead() ?: return false
    val clamped = opacity.coerceIn(0f, 1f)
    recordHistory()
    var updated = false
    val newVideos = _timeline.value.videoClips.map {
      if (it.id == targetId) { updated = true; it.copy(opacity = clamped) } else it
    }
    if (updated) { _timeline.value = _timeline.value.copy(videoClips = newVideos); return true }
    val newOverlays = _timeline.value.overlayClips.map {
      if (it.id == targetId) { updated = true; it.copy(opacity = clamped) } else it
    }
    if (updated) { _timeline.value = _timeline.value.copy(overlayClips = newOverlays); return true }
    val newTexts = _timeline.value.textClips.map {
      if (it.id == targetId) { updated = true; it.copy(opacity = clamped) } else it
    }
    if (updated) { _timeline.value = _timeline.value.copy(textClips = newTexts); return true }
    val newStickers = _timeline.value.stickerClips.map {
      if (it.id == targetId) { updated = true; it.copy(opacity = clamped) } else it
    }
    if (updated) { _timeline.value = _timeline.value.copy(stickerClips = newStickers); return true }
    return false
  }

  fun extractAudioFromSelectedClip(): String? {
    val targetId = _selectedClipIds.value.firstOrNull()
      ?: (when (val sel = _selectedElement.value) {
        is SelectedTrackElement.Video -> sel.clipId
        is SelectedTrackElement.Overlay -> sel.clipId
        else -> findClipUnderPlayhead()
      }) ?: return null
    return extractAudioFromClip(targetId)
  }

  /**
   * ENHANCE VOICE toolbar tool — a real loudness boost, not a silent flag flip.
   *
   * Toggle semantics (matching how the other toolbar toggles feel):
   *  - ON  writes the full enhance chain: noise gate (+12 dB), rumble cut (-3 dB low band),
   *        presence lift (+4 dB high band), peak normalisation and the guaranteed +6 dB
   *        loudness boost ([AudioEffectsSettings.enhanceGainDb]) that even fully-loud clips hear,
   *  - OFF removes exactly the settings the tool wrote (voice/pitch settings untouched),
   *  - works on audio-track clips, main video clips AND overlay clips,
   *  - previews live: video/overlay sinks receive the boost through
   *        `AudioEffectsAudioProcessor`, while audio clips can use the legacy WAV preview cache.
   */
  fun enhanceSelectedAudio(clipId: String? = null): Boolean {
    val targetId = clipId ?: when (val sel = _selectedElement.value) {
      is SelectedTrackElement.Audio -> sel.clipId
      is SelectedTrackElement.Video -> sel.clipId
      is SelectedTrackElement.Overlay -> sel.clipId
      is SelectedTrackElement.None -> _selectedClipIds.value.firstOrNull() ?: findClipUnderPlayhead()
      else -> return false
    } ?: return false

    fun turnedOn(settings: com.example.domain.model.AudioEffectsSettings) =
      settings.copy(
        noiseReductionDb = 12f,
        lowGainDb = -3f,
        highGainDb = 4f,
        normalizeVolume = true,
        enhanceGainDb = ENHANCE_TOOL_GAIN_DB
      )

    fun turnedOff(settings: com.example.domain.model.AudioEffectsSettings) =
      settings.copy(
        noiseReductionDb = 0f,
        lowGainDb = 0f,
        highGainDb = 0f,
        normalizeVolume = false,
        enhanceGainDb = 0f
      )

    recordHistoryCoalesced("enhancevoice:$targetId")
    var updated = false
    var nowOn = false
    val newAudios = _timeline.value.audioClips.map { clip ->
      if (clip.id == targetId) {
        updated = true
        nowOn = !clip.audioEffects.hasVoiceEnhance()
        clip.copy(audioEffects = if (nowOn) turnedOn(clip.audioEffects) else turnedOff(clip.audioEffects))
      } else clip
    }
    if (updated) {
      _timeline.value = _timeline.value.copy(audioClips = newAudios)
      return true
    }
    val newVideos = _timeline.value.videoClips.map { clip ->
      if (clip.id == targetId) {
        updated = true
        nowOn = !clip.audioEffects.hasVoiceEnhance()
        clip.copy(audioEffects = if (nowOn) turnedOn(clip.audioEffects) else turnedOff(clip.audioEffects))
      } else clip
    }
    if (updated) {
      _timeline.value = _timeline.value.copy(videoClips = newVideos)
      return true
    }
    val newOverlays = _timeline.value.overlayClips.map { clip ->
      if (clip.id == targetId) {
        updated = true
        nowOn = !clip.audioEffects.hasVoiceEnhance()
        clip.copy(audioEffects = if (nowOn) turnedOn(clip.audioEffects) else turnedOff(clip.audioEffects))
      } else clip
    }
    if (updated) {
      _timeline.value = _timeline.value.copy(overlayClips = newOverlays)
      return true
    }
    return false
  }

  /** The boost level (dB) the Enhance Voice tool writes when it switches ON. */
  val ENHANCE_TOOL_GAIN_DB = 6f

  /**
   * UI state for the Enhance Voice tool: true when the currently-resolved clip (selection, then
   * the clip under the playhead) carries an active loudness boost. The toolbar reads this to keep
   * the tool's selected state in sync without a second engine round-trip.
   */
  fun isEnhanceActiveForSelection(): Boolean {
    val targetId = when (val sel = _selectedElement.value) {
      is SelectedTrackElement.Audio -> sel.clipId
      is SelectedTrackElement.Video -> sel.clipId
      is SelectedTrackElement.Overlay -> sel.clipId
      is SelectedTrackElement.None -> _selectedClipIds.value.firstOrNull() ?: findClipUnderPlayhead()
      else -> return false
    } ?: return false
    val tl = _timeline.value
    return (tl.audioClips.firstOrNull { it.id == targetId }?.audioEffects
      ?: tl.videoClips.firstOrNull { it.id == targetId }?.audioEffects
      ?: tl.overlayClips.firstOrNull { it.id == targetId }?.audioEffects
      )?.hasVoiceEnhance() ?: false
  }

  /**
   * TL-08 speed/duration/source invariant: a clip's source window maps linearly through its
   * speed — `sourceSpanMs = durationMs * speed` (see [com.example.engine.timeline.ClipTrimMath]
   * and `timelineToSourceMs`) — so a speed change must keep `duration = sourceSpan / speed`.
   *
   * When the 200 ms minimum-duration floor demands a LONGER clip than the existing window can
   * fill at the requested speed (`sourceSpan / requestedSpeed < 200ms`), growing the window is
   * not always possible (the clip may already be trimmed to the media end), so the SPEED is
   * recomputed (`sourceSpan / 200ms`) and the floor is honoured exactly: the invariant wins over
   * the user's requested rate, and the floor wins over nothing else. If even the slowest app
   * speed ([com.example.engine.timeline.ClipTrimMath.MIN_SPEED]) cannot reach 200 ms (a window
   * of a few ms), the invariant keeps priority and the clip keeps its window-derived duration.
   *
   * Keyframe times are timeline-relative, so they are rescaled by `oldSpeed / newSpeed` (the
   * same media moment moves to a new timeline offset) and clamped to the new duration.
   */
  private data class SpeedChange(val durationMs: Long, val speed: Float)

  private fun resolveSpeedChange(
    oldDurationMs: Long,
    oldSpeed: Float,
    requestedSpeed: Float,
    sourceSpanMs: Long
  ): SpeedChange {
    val computed = ((oldDurationMs.toDouble() * oldSpeed) / requestedSpeed).toLong()
    if (computed >= ClipTrimMath.MIN_TRIM_DURATION_MS) return SpeedChange(computed, requestedSpeed)
    val flooredSpeed = (sourceSpanMs.toDouble() / ClipTrimMath.MIN_TRIM_DURATION_MS)
      .toFloat()
      .coerceAtLeast(ClipTrimMath.MIN_SPEED)
    val duration = (sourceSpanMs.toDouble() / flooredSpeed).toLong().coerceAtLeast(1L)
    return SpeedChange(duration, flooredSpeed)
  }

  private fun rescaleKeyframes(keyframes: List<ClipKeyframe>, oldSpeed: Float, newSpeed: Float, newDurationMs: Long): List<ClipKeyframe> {
    if (keyframes.isEmpty()) return keyframes
    val factor = (oldSpeed.toDouble() / newSpeed.coerceAtLeast(ClipTrimMath.MIN_SPEED).toDouble())
    return keyframes.map { kf ->
      kf.copy(timeMs = (kf.timeMs * factor).roundToLong().coerceIn(0L, newDurationMs))
    }
  }

  fun setClipSpeed(clipId: String? = null, speed: Float): Boolean {
    val targetId = clipId ?: _selectedClipIds.value.firstOrNull() ?: findClipUnderPlayhead() ?: return false
    val element = findTrackElementForClip(targetId)
    val clampedSpeed = speed.coerceIn(0.1f, 10f)
    if (element !is SelectedTrackElement.Video && element !is SelectedTrackElement.Overlay && element !is SelectedTrackElement.Audio) return false
    recordHistoryCoalesced("speed:$targetId")
    return when (element) {
      is SelectedTrackElement.Video -> {
        val original = _timeline.value.videoClips.firstOrNull { it.id == targetId }
        val oldEnd = original?.let { it.timelineStartMs + it.durationMs } ?: 0L
        var durationDelta = 0L
        val list = _timeline.value.videoClips.map { clip ->
          if (clip.id == targetId) {
            val oldSpeed = clip.speed
            val change = resolveSpeedChange(clip.durationMs, oldSpeed, clampedSpeed, clip.sourceEndMs - clip.sourceStartMs)
            durationDelta = change.durationMs - clip.durationMs
            clip.copy(
              speed = change.speed,
              durationMs = change.durationMs,
              keyframes = rescaleKeyframes(clip.keyframes, oldSpeed, change.speed, change.durationMs)
            )
          } else clip
        }.map { clip ->
          // Ripple later main-track clips so speed changes don't leave gaps/overlaps
          if (clip.id != targetId && durationDelta != 0L && clip.timelineStartMs >= oldEnd && !isTrackLocked(TrackType.MAIN_VIDEO))
            clip.copy(timelineStartMs = (clip.timelineStartMs + durationDelta).coerceAtLeast(0L))
          else clip
        }
        _timeline.value = _timeline.value.copy(videoClips = list)
        true
      }
      is SelectedTrackElement.Overlay -> {
        val list = _timeline.value.overlayClips.map { clip ->
          if (clip.id == targetId) {
            val oldSpeed = clip.speed
            val change = resolveSpeedChange(clip.durationMs, oldSpeed, clampedSpeed, clip.sourceEndMs - clip.sourceStartMs)
            clip.copy(
              speed = change.speed,
              durationMs = change.durationMs,
              keyframes = rescaleKeyframes(clip.keyframes, oldSpeed, change.speed, change.durationMs)
            )
          } else clip
        }
        _timeline.value = _timeline.value.copy(overlayClips = list)
        true
      }
      is SelectedTrackElement.Audio -> {
        val list = _timeline.value.audioClips.map { clip ->
          if (clip.id == targetId) {
            val oldSpeed = clip.speed
            val change = resolveSpeedChange(clip.durationMs, oldSpeed, clampedSpeed, clip.sourceEndMs - clip.sourceStartMs)
            clip.copy(
              speed = change.speed,
              durationMs = change.durationMs,
              keyframes = rescaleKeyframes(clip.keyframes, oldSpeed, change.speed, change.durationMs)
            )
          } else clip
        }
        _timeline.value = _timeline.value.copy(audioClips = list)
        true
      }
      else -> false
    }
  }

  fun freezeFrameAtPlayhead(freezeDurationMs: Long = 2500L): Boolean {
    val selected = _selectedElement.value.takeIf { it != SelectedTrackElement.None }
      ?: findClipUnderPlayhead()?.let { findTrackElementForClip(it) }
      ?: SelectedTrackElement.None
    if (selected is SelectedTrackElement.Video) {
      if (isTrackLocked(TrackType.MAIN_VIDEO)) return false
      val index = _timeline.value.videoClips.indexOfFirst { it.id == selected.clipId }
      if (index == -1) return false
      val clip = _timeline.value.videoClips[index]
      val playhead = _currentPositionMs.value
      if (playhead <= clip.timelineStartMs + 10L || playhead >= clip.timelineStartMs + clip.durationMs - 10L) return false
      recordHistory()
      val firstDur = playhead - clip.timelineStartMs
      val secondDur = (clip.durationMs - firstDur).coerceAtLeast(10L)
      val splitSource = clip.timelineToSourceMs(playhead)
      val before = clip.copy(
        durationMs = firstDur,
        sourceEndMs = splitSource,
        keyframes = clip.keyframes.filter { it.timeMs <= firstDur }
      )
      val freezeClip = clip.copy(
        id = UUID.randomUUID().toString(),
        name = "${clip.name} (Freeze)",
        timelineStartMs = playhead,
        durationMs = freezeDurationMs,
        sourceStartMs = splitSource,
        sourceEndMs = splitSource + 1L,
        speed = 1.0f,
        isReversed = false,
        speedCurve = SpeedCurve(),
        keyframes = emptyList(),
        isMuted = true
      )
      val after = clip.copy(
        id = UUID.randomUUID().toString(),
        timelineStartMs = playhead + freezeDurationMs,
        durationMs = secondDur,
        sourceStartMs = splitSource,
        keyframes = clip.keyframes.filter { it.timeMs >= firstDur }.map { it.copy(timeMs = it.timeMs - firstDur) }
      )
      val list = _timeline.value.videoClips.toMutableList()
      list[index] = before
      list.add(index + 1, freezeClip)
      list.add(index + 2, after)
      // Shift every later main-track clip right by the inserted freeze duration
      for (i in (index + 3) until list.size) {
        list[i] = list[i].copy(timelineStartMs = list[i].timelineStartMs + freezeDurationMs)
      }
      val updatedTransitions = _timeline.value.transitions.map { tr ->
        if (tr.clipIndexBefore > index) tr.copy(clipIndexBefore = tr.clipIndexBefore + 2) else tr
      }
      _timeline.value = _timeline.value.copy(videoClips = list, transitions = updatedTransitions)
      // TL-09: companion tracks follow the freeze insert with the same RIPPLE insert policy the
      // media insert uses (TL-05): overlays/audio/text/stickers/effects/shapes starting at or
      // after the freeze point shift right by the freeze duration so they stay with the content
      // that now plays after the freeze. The video lane itself is NOT re-rippled
      // (includeMainVideo = false) - it was already shifted above; doing it twice made every
      // clip from the insert point jump by 2x.
      if (_isTracksSyncEnabled.value) {
        rippleDownstreamClips(fromTimeMs = playhead, deltaMs = freezeDurationMs, includeMainVideo = false)
      }
      selectElement(SelectedTrackElement.Video(freezeClip.id))
      return true
    } else if (selected is SelectedTrackElement.Overlay) {
      val clip = _timeline.value.overlayClips.find { it.id == selected.clipId } ?: return false
      recordHistory()
      val playhead = _currentPositionMs.value
      // Source position must go through timelineToSourceMs: a raw timeline offset ignores the
      // clip's speed / speed curve / reverse, freezing the wrong frame whenever speed != 1.
      val freezeSource = clip.timelineToSourceMs(playhead)
      val freezeClip = VideoClip(
        id = UUID.randomUUID().toString(),
        uri = clip.uri,
        name = "${clip.name} (Freeze)",
        isVideo = false,
        timelineStartMs = playhead,
        durationMs = freezeDurationMs,
        sourceStartMs = freezeSource,
        sourceEndMs = freezeSource + 1L,
        speed = 1.0f,
        isReversed = false,
        speedCurve = SpeedCurve(),
        cropScale = clip.cropScale,
        cropOffsetX = clip.cropOffsetX,
        cropOffsetY = clip.cropOffsetY,
        opacity = clip.opacity
      )
      val list = _timeline.value.overlayClips.toMutableList()
      list.add(freezeClip)
      list.sortBy { it.timelineStartMs }
      _timeline.value = _timeline.value.copy(overlayClips = list)
      selectElement(SelectedTrackElement.Overlay(freezeClip.id))
      return true
    }
    return false
  }

  fun rotateSelectedClip() {
    withStateLock {
      val selected = _selectedElement.value.takeIf { it != SelectedTrackElement.None }
        ?: findClipUnderPlayhead()?.let { findTrackElementForClip(it) }
        ?: SelectedTrackElement.None
      if (selected is SelectedTrackElement.Video) {
        recordHistory()
        val list = _timeline.value.videoClips.map { clip ->
          if (clip.id == selected.clipId) {
            val next = (clip.rotationDegrees + 90) % 360
            clip.copy(rotationDegrees = next)
          } else clip
        }
        _timeline.value = _timeline.value.copy(videoClips = list)
      } else if (selected is SelectedTrackElement.Overlay) {
        recordHistory()
        val list = _timeline.value.overlayClips.map { clip ->
          if (clip.id == selected.clipId) {
            val next = (clip.rotationDegrees + 90) % 360
            clip.copy(rotationDegrees = next)
          } else clip
        }
        _timeline.value = _timeline.value.copy(overlayClips = list)
      }
    }
  }

  fun flipSelectedClip(horizontal: Boolean) {
    withStateLock {
      val selected = _selectedElement.value.takeIf { it != SelectedTrackElement.None }
        ?: findClipUnderPlayhead()?.let { findTrackElementForClip(it) }
        ?: SelectedTrackElement.None
      if (selected is SelectedTrackElement.Video) {
        recordHistory()
        val list = _timeline.value.videoClips.map { clip ->
          if (clip.id == selected.clipId) {
            if (horizontal) clip.copy(flipHorizontal = !clip.flipHorizontal)
            else clip.copy(flipVertical = !clip.flipVertical)
          } else clip
        }
        _timeline.value = _timeline.value.copy(videoClips = list)
      } else if (selected is SelectedTrackElement.Overlay) {
        recordHistory()
        val list = _timeline.value.overlayClips.map { clip ->
          if (clip.id == selected.clipId) {
            if (horizontal) clip.copy(flipHorizontal = !clip.flipHorizontal)
            else clip.copy(flipVertical = !clip.flipVertical)
          } else clip
        }
        _timeline.value = _timeline.value.copy(overlayClips = list)
      }
    }
  }

  // --- Flip Tools: rotate-left / rotate-180 / reset-transform -------------------------------
  // The dedicated Flip tool's controls. flipSelectedClip above and rotateSelectedClip (+90° CW)
  // are the existing shared transform ops; these three complete the panel's control set with the
  // SAME targeting order (selection → clip under playhead), the SAME recordHistory undo wiring
  // and the SAME normalized rotation domain (0..359, always additive, never negative), so preview
  // (GpuCompositionRenderer) and export (VideoCompositionEngine / ExportOrientationPolicy) render
  // the exact same state with zero new transform math.

  /** The visual clip the Flip tool controls will target: the explicit video/overlay selection if
   *  any, else the clip under the playhead — the same resolution order the flip/rotate/reset ops
   *  use, so what this returns is exactly what the next operation will transform. Null when no
   *  visual clip is targeted (audio/text selection or an empty timeline). */
  fun transformTargetClip(): VideoClip? {
    val selected = _selectedElement.value.takeIf { it != SelectedTrackElement.None }
      ?: findClipUnderPlayhead()?.let { findTrackElementForClip(it) }
      ?: SelectedTrackElement.None
    return when (selected) {
      is SelectedTrackElement.Video -> _timeline.value.videoClips.find { it.id == selected.clipId }
      is SelectedTrackElement.Overlay -> _timeline.value.overlayClips.find { it.id == selected.clipId }
      else -> null
    }
  }

  /** Rotates the selected visual clip 90° COUNTER-CLOCKWISE (adds 270°, normalized 0..359).
   *  Undoable via the existing history; no-op when no visual clip is targeted. */
  fun rotateSelectedClipLeft() {
    withStateLock {
      val selected = _selectedElement.value.takeIf { it != SelectedTrackElement.None }
        ?: findClipUnderPlayhead()?.let { findTrackElementForClip(it) }
        ?: SelectedTrackElement.None
      if (selected is SelectedTrackElement.Video) {
        recordHistory()
        val list = _timeline.value.videoClips.map { clip ->
          if (clip.id == selected.clipId) clip.copy(rotationDegrees = (clip.rotationDegrees + 270) % 360)
          else clip
        }
        _timeline.value = _timeline.value.copy(videoClips = list)
      } else if (selected is SelectedTrackElement.Overlay) {
        recordHistory()
        val list = _timeline.value.overlayClips.map { clip ->
          if (clip.id == selected.clipId) clip.copy(rotationDegrees = (clip.rotationDegrees + 270) % 360)
          else clip
        }
        _timeline.value = _timeline.value.copy(overlayClips = list)
      }
    }
  }

  /** Rotates the selected visual clip by an ADDITIONAL 180° (normalized 0..359); flip states are
   *  preserved. Undoable via the existing history; no-op when no visual clip is targeted. */
  fun rotateSelectedClip180() {
    withStateLock {
      val selected = _selectedElement.value.takeIf { it != SelectedTrackElement.None }
        ?: findClipUnderPlayhead()?.let { findTrackElementForClip(it) }
        ?: SelectedTrackElement.None
      if (selected is SelectedTrackElement.Video) {
        recordHistory()
        val list = _timeline.value.videoClips.map { clip ->
          if (clip.id == selected.clipId) clip.copy(rotationDegrees = (clip.rotationDegrees + 180) % 360)
          else clip
        }
        _timeline.value = _timeline.value.copy(videoClips = list)
      } else if (selected is SelectedTrackElement.Overlay) {
        recordHistory()
        val list = _timeline.value.overlayClips.map { clip ->
          if (clip.id == selected.clipId) clip.copy(rotationDegrees = (clip.rotationDegrees + 180) % 360)
          else clip
        }
        _timeline.value = _timeline.value.copy(overlayClips = list)
      }
    }
  }

  /**
   * Reset Transform (the Flip tool's reset): restores rotationDegrees = 0, flipHorizontal = false
   * and flipVertical = false on the selected visual clip. ONLY these three fields change — crop,
   * position, scale, opacity, adjustments, filters, effects, keyframes, animation, audio and the
   * timeline placement are untouched. Returns false when there is no visual clip to target; a clip
   * already at identity is a no-op that records NO history entry (nothing changed, so the undo
   * history never fills with empty reset steps).
   */
  fun resetSelectedClipTransform(): Boolean {
    withStateLock {
      val selected = _selectedElement.value.takeIf { it != SelectedTrackElement.None }
        ?: findClipUnderPlayhead()?.let { findTrackElementForClip(it) }
        ?: SelectedTrackElement.None
      return when (selected) {
        is SelectedTrackElement.Video -> {
          val clip = _timeline.value.videoClips.find { it.id == selected.clipId } ?: return false
          if (clip.rotationDegrees == 0 && !clip.flipHorizontal && !clip.flipVertical) return true
          recordHistory()
          _timeline.value = _timeline.value.copy(
            videoClips = _timeline.value.videoClips.map {
              if (it.id == selected.clipId) {
                it.copy(rotationDegrees = 0, flipHorizontal = false, flipVertical = false)
              } else it
            }
          )
          true
        }
        is SelectedTrackElement.Overlay -> {
          val clip = _timeline.value.overlayClips.find { it.id == selected.clipId } ?: return false
          if (clip.rotationDegrees == 0 && !clip.flipHorizontal && !clip.flipVertical) return true
          recordHistory()
          _timeline.value = _timeline.value.copy(
            overlayClips = _timeline.value.overlayClips.map {
              if (it.id == selected.clipId) {
                it.copy(rotationDegrees = 0, flipHorizontal = false, flipVertical = false)
              } else it
            }
          )
          true
        }
        else -> false
      }
    }
  }

  // --- Adjustments & Filters ---

  fun updateAdjustments(adjustments: VideoAdjustments) {
    withStateLock {
      recordHistoryCoalesced("adjustments")
      _timeline.value = _timeline.value.copy(adjustments = adjustments)
    }
  }

  /**
   * Clip-wise Adjust / Video Quality. Writes only the target clip (explicit id, else the selected
   * clip, else the clip under the playhead). Returns false when there is no clip to target.
   */
  fun updateClipAdjustments(adjustments: VideoAdjustments, targetClipId: String? = null): Boolean {
    val tl = _timeline.value
    val playheadClipId = tl.videoClips.find {
      _currentPositionMs.value >= it.timelineStartMs && _currentPositionMs.value < it.timelineStartMs + it.durationMs
    }?.id ?: tl.videoClips.firstOrNull()?.id
    val clipId = targetClipId ?: when (val sel = _selectedElement.value) {
      is SelectedTrackElement.Video -> sel.clipId
      is SelectedTrackElement.Overlay -> sel.clipId
      else -> null
    } ?: playheadClipId ?: return false
    if (tl.videoClips.none { it.id == clipId } && tl.overlayClips.none { it.id == clipId }) return false
    recordHistoryCoalesced("clip_adjustments:$clipId")
    _timeline.value = tl.copy(
      videoClips = tl.videoClips.map { if (it.id == clipId) it.copy(adjustments = adjustments) else it },
      overlayClips = tl.overlayClips.map { if (it.id == clipId) it.copy(adjustments = adjustments) else it }
    )
    return true
  }

  /**
   * Project-wide chroma default. Used for clips that carry no setting of their own and by the panel's
   * "apply to all clips" action; a clip's own [VideoClip.chromaKey] wins over it.
   */
  fun updateChromaKey(chromaKey: ChromaKeySettings) {
    withStateLock {
      recordHistory()
      _timeline.value = _timeline.value.copy(chromaKey = chromaKey)
    }
  }

  /**
   * Writes the chroma key of ONE clip. The value lives on the clip, so it saves, undoes and exports with the
   * timeline and never leaks onto the other layers. Coalesced history keeps a slider drag one undo step.
   * Returns false when no clip matches [clipId].
   */
  fun updateClipChromaKey(clipId: String, chromaKey: ChromaKeySettings): Boolean {
    val tl = _timeline.value
    if (tl.videoClips.none { it.id == clipId } && tl.overlayClips.none { it.id == clipId }) return false
    if ((tl.videoClips + tl.overlayClips).firstOrNull { it.id == clipId }?.chromaKey == chromaKey) return true
    withStateLock {
      recordHistoryCoalesced("clip_chroma:$clipId")
      val update: (VideoClip) -> VideoClip = { c -> if (c.id == clipId) c.copy(chromaKey = chromaKey) else c }
      _timeline.value = tl.copy(
        videoClips = tl.videoClips.map(update),
        overlayClips = tl.overlayClips.map(update)
      )
    }
    return true
  }

  /** Removes a clip's own chroma key so it falls back to the project default again (undoable). */
  fun clearClipChromaKey(clipId: String): Boolean {
    val tl = _timeline.value
    if ((tl.videoClips + tl.overlayClips).firstOrNull { it.id == clipId }?.chromaKey == null) return false
    withStateLock {
      recordHistory()
      val update: (VideoClip) -> VideoClip = { c -> if (c.id == clipId) c.copy(chromaKey = null) else c }
      _timeline.value = tl.copy(
        videoClips = tl.videoClips.map(update),
        overlayClips = tl.overlayClips.map(update)
      )
    }
    return true
  }

  /**
   * Copies a chroma setting onto every video and overlay clip (the panel's "apply to all clips"), and keeps it
   * as the project default so clips added later are keyed the same way. One undo step.
   */
  fun applyChromaKeyToAllClips(chromaKey: ChromaKeySettings) {
    val tl = _timeline.value
    withStateLock {
      recordHistory()
      _timeline.value = tl.copy(
        chromaKey = chromaKey,
        videoClips = tl.videoClips.map { it.copy(chromaKey = chromaKey) },
        overlayClips = tl.overlayClips.map { it.copy(chromaKey = chromaKey) }
      )
    }
  }

  /** Clears every per-clip chroma key and the project default, for the panel's reset action. */
  fun resetChromaKeys() {
    val tl = _timeline.value
    withStateLock {
      recordHistory()
      _timeline.value = tl.copy(
        chromaKey = ChromaKeySettings(),
        videoClips = tl.videoClips.map { it.copy(chromaKey = null) },
        overlayClips = tl.overlayClips.map { it.copy(chromaKey = null) }
      )
    }
  }

  fun updateFilter(filter: FilterSettings, targetClipId: String? = null) {
    withStateLock {
      recordHistoryCoalesced("filter:$targetClipId")
      val playheadClipId = _timeline.value.videoClips.find {
        _currentPositionMs.value >= it.timelineStartMs && _currentPositionMs.value < it.timelineStartMs + it.durationMs
      }?.id ?: _timeline.value.videoClips.firstOrNull()?.id

      val clipId = targetClipId ?: when (val sel = _selectedElement.value) {
        is SelectedTrackElement.Video -> sel.clipId
        is SelectedTrackElement.Overlay -> sel.clipId
        else -> null
      } ?: playheadClipId

      if (clipId != null) {
        val newVideos = _timeline.value.videoClips.map {
          if (it.id == clipId) it.copy(filter = filter) else it
        }
        val newOverlays = _timeline.value.overlayClips.map {
          if (it.id == clipId) it.copy(filter = filter) else it
        }
        // Filters applied through the clip editor are clip-local.
        // Do not also write Timeline.filter, otherwise the same filter leaks onto
        // every other clip during preview/export.
        _timeline.value = _timeline.value.copy(
          videoClips = newVideos,
          overlayClips = newOverlays,
          filter = FilterSettings(type = FilterType.NONE, intensity = 1.0f)
        )
      } else {
        // No selected clip: keep the project filter disabled rather than applying
        // an implicitly global filter to unrelated media.
        _timeline.value = _timeline.value.copy(
          filter = FilterSettings(type = FilterType.NONE, intensity = 1.0f)
        )
      }
    }
  }

  fun applyFilterToAllClips(filter: FilterSettings) {
    withStateLock {
      recordHistory()
      val newVideos = _timeline.value.videoClips.map { it.copy(filter = filter) }
      val newOverlays = _timeline.value.overlayClips.map { it.copy(filter = filter) }
      _timeline.value = _timeline.value.copy(
        videoClips = newVideos,
        overlayClips = newOverlays,
        filter = FilterSettings(type = FilterType.NONE, intensity = 1.0f)
      )
    }
  }

  fun toggleClipFilter(clipId: String? = null): Boolean {
    val playheadClipId = _timeline.value.videoClips.find {
      _currentPositionMs.value >= it.timelineStartMs && _currentPositionMs.value < it.timelineStartMs + it.durationMs
    }?.id ?: _timeline.value.videoClips.firstOrNull()?.id

    val targetId = clipId ?: when (val sel = _selectedElement.value) {
      is SelectedTrackElement.Video -> sel.clipId
      is SelectedTrackElement.Overlay -> sel.clipId
      else -> null
    } ?: playheadClipId ?: return false

    recordHistory()
    var toggled = false
    val newVideos = _timeline.value.videoClips.map { clip ->
      if (clip.id == targetId) {
        toggled = true
        val current = clip.filter
        if (current == null || current.type == FilterType.NONE) {
          clip.copy(filter = FilterSettings(type = FilterType.ENHANCE, intensity = 1.0f))
        } else {
          clip.copy(filter = FilterSettings(type = FilterType.NONE, intensity = 1.0f))
        }
      } else clip
    }
    val newOverlays = _timeline.value.overlayClips.map { clip ->
      if (clip.id == targetId) {
        toggled = true
        val current = clip.filter
        if (current == null || current.type == FilterType.NONE) {
          clip.copy(filter = FilterSettings(type = FilterType.ENHANCE, intensity = 1.0f))
        } else {
          clip.copy(filter = FilterSettings(type = FilterType.NONE, intensity = 1.0f))
        }
      } else clip
    }
    if (toggled) {
      _timeline.value = _timeline.value.copy(
        videoClips = newVideos,
        overlayClips = newOverlays
      )
    }
    return toggled
  }

  fun clearAllClipFilters() {
    withStateLock {
      recordHistory()
      val noneFilter = FilterSettings(type = FilterType.NONE, intensity = 1.0f)
      val newVideos = _timeline.value.videoClips.map { it.copy(filter = noneFilter) }
      val newOverlays = _timeline.value.overlayClips.map { it.copy(filter = noneFilter) }
      _timeline.value = _timeline.value.copy(
        videoClips = newVideos,
        overlayClips = newOverlays,
        filter = noneFilter
      )
    }
  }


  // --- Audio Operations ---

  fun setClipVolume(clipId: String? = null, volume: Float): Boolean {
    val targetId = clipId ?: _selectedClipIds.value.firstOrNull() ?: findClipUnderPlayhead() ?: _timeline.value.videoClips.firstOrNull()?.id ?: _timeline.value.audioClips.firstOrNull()?.id ?: return false
    val clampedVol = volume.coerceIn(0f, TimelineDefaults.MAX_CLIP_VOLUME)
    recordHistoryCoalesced("volume:$targetId")

    var updated = false
    val newVideoClips = _timeline.value.videoClips.map { clip ->
      if (clip.id == targetId) {
        updated = true
        clip.copy(volume = clampedVol, isMuted = clampedVol == 0f)
      } else clip
    }
    if (updated) {
      _timeline.value = _timeline.value.copy(videoClips = newVideoClips)
      return true
    }

    val newOverlayClips = _timeline.value.overlayClips.map { clip ->
      if (clip.id == targetId) {
        updated = true
        clip.copy(volume = clampedVol, isMuted = clampedVol == 0f)
      } else clip
    }
    if (updated) {
      _timeline.value = _timeline.value.copy(overlayClips = newOverlayClips)
      return true
    }

    val newAudioClips = _timeline.value.audioClips.map { clip ->
      if (clip.id == targetId) {
        updated = true
        clip.copy(volume = clampedVol, isMuted = clampedVol == 0f)
      } else clip
    }
    if (updated) {
      _timeline.value = _timeline.value.copy(audioClips = newAudioClips)
      return true
    }

    // Target matched no video/overlay/audio clip (e.g. a text or sticker selection):
    // do nothing instead of silently rewriting the volume of every video clip.
    return false
  }

  // --- Masking, Blending, Speed Curves & Audio Effects ---

  fun setClipMask(clipId: String? = null, mask: MaskSettings): Boolean {
    val targetId = clipId ?: _selectedClipIds.value.firstOrNull() ?: findClipUnderPlayhead() ?: return false
    recordHistory()
    var updated = false
    val newVideos = _timeline.value.videoClips.map {
      if (it.id == targetId) { updated = true; it.copy(mask = mask) } else it
    }
    if (updated) {
      _timeline.value = _timeline.value.copy(videoClips = newVideos)
      return true
    }
    val newOverlays = _timeline.value.overlayClips.map {
      if (it.id == targetId) { updated = true; it.copy(mask = mask) } else it
    }
    if (updated) {
      _timeline.value = _timeline.value.copy(overlayClips = newOverlays)
      return true
    }
    return false
  }

  fun setClipBlendMode(clipId: String? = null, blendMode: String): Boolean {
    val targetId = clipId ?: _selectedClipIds.value.firstOrNull() ?: findClipUnderPlayhead() ?: return false
    recordHistory()
    var updated = false
    val newVideos = _timeline.value.videoClips.map {
      if (it.id == targetId) { updated = true; it.copy(blendMode = blendMode) } else it
    }
    if (updated) {
      _timeline.value = _timeline.value.copy(videoClips = newVideos)
      return true
    }
    val newOverlays = _timeline.value.overlayClips.map {
      if (it.id == targetId) { updated = true; it.copy(blendMode = blendMode) } else it
    }
    if (updated) {
      _timeline.value = _timeline.value.copy(overlayClips = newOverlays)
      return true
    }
    return false
  }

  fun setClipSpeedCurve(clipId: String? = null, speedCurve: SpeedCurve): Boolean {
    val targetId = clipId ?: _selectedClipIds.value.firstOrNull() ?: findClipUnderPlayhead() ?: return false
    recordHistory()
    var updated = false
    val newVideos = _timeline.value.videoClips.map {
      if (it.id == targetId) { updated = true; it.copy(speedCurve = speedCurve) } else it
    }
    if (updated) {
      _timeline.value = _timeline.value.copy(videoClips = newVideos)
      return true
    }
    val newAudios = _timeline.value.audioClips.map {
      if (it.id == targetId) { updated = true; it.copy(speedCurve = speedCurve) } else it
    }
    if (updated) {
      _timeline.value = _timeline.value.copy(audioClips = newAudios)
      return true
    }
    return false
  }

  /** Stores a clip's colour grade (ColorState JSON) in the timeline. Slider bursts share one undo step. */
  fun setClipColorGrade(clipId: String, gradeJson: String?): Boolean {
    if (_timeline.value.videoClips.none { it.id == clipId }) return false
    recordHistoryCoalesced("color_grade:$clipId", TimelineActionType.COLOR_GRADE_EDIT)
    _timeline.value = _timeline.value.copy(
      videoClips = _timeline.value.videoClips.map { if (it.id == clipId) it.copy(colorGradeJson = gradeJson) else it }
    )
    return true
  }

  /**
   * Stores a clip's Master Retouch state (RetouchStateCodec JSON); null clears it. Slider bursts
   * share one undo step. Applies to main-video AND overlay clips.
   */
  fun setClipRetouch(clipId: String, json: String?): Boolean {
    return updateClipFields(clipId, "retouch:$clipId", TimelineActionType.RETOUCH_EDIT) { clip ->
      if (clip.retouchJson == json) null else clip.copy(retouchJson = json)
    }
  }

  /**
   * Applies [json] (Master Retouch state JSON, or null to clear) across every main-track video
   * clip in one undoable edit so multi-clip / split-clip timelines render consistently across
   * every point of the timeline.
   */
  fun setRetouchOnAllClips(json: String?): Boolean = withStateLock {
    val tl = _timeline.value
    if (tl.videoClips.isEmpty() && tl.overlayClips.isEmpty()) return@withStateLock false
    // Fix (retouch audit B3, MEDIUM): "Apply to all" previously mapped ONLY main-track clips,
    // while the retouch panel can edit an OVERLAY clip (getSelectedRetouchClip reads
    // videoClips + overlayClips). Applying from an overlay session then wrote the overlay's
    // state onto every main clip and onto NO overlay — including the source itself — while the
    // UI showed "Applied all ✓". Both lanes are now updated, matching updateClipFields.
    val allMainMatched = tl.videoClips.all { it.retouchJson == json }
    val allOverlayMatched = tl.overlayClips.all { it.retouchJson == json }
    if (allMainMatched && allOverlayMatched) return@withStateLock true
    recordHistory()
    _timeline.value = tl.copy(
      videoClips = tl.videoClips.map { if (it.retouchJson == json) it else it.copy(retouchJson = json) },
      overlayClips = tl.overlayClips.map { if (it.retouchJson == json) it else it.copy(retouchJson = json) },
    )
    true
  }

  private fun updateClipFields(
    clipId: String,
    historyKey: String,
    action: TimelineActionType,
    transform: (VideoClip) -> VideoClip?,
  ): Boolean {
    val tl = _timeline.value
    val current = (tl.videoClips + tl.overlayClips).firstOrNull { it.id == clipId } ?: return false
    val updated = transform(current) ?: return true
    recordHistoryCoalesced(historyKey, action)
    val apply: (VideoClip) -> VideoClip = { c -> if (c.id == clipId) updated else c }
    _timeline.value = tl.copy(
      videoClips = tl.videoClips.map(apply),
      overlayClips = tl.overlayClips.map(apply)
    )
    return true
  }

  /**
   * Commits one crop edit for a main-track or overlay video/image clip. The crop is an independent
   * spatial field: source audio, duration, timeline position and source In/Out points are copied
   * unchanged. Each Apply creates one explicit undo step.
   */
  fun setClipCrop(clipId: String, crop: CropSettings?): Boolean = withStateLock {
    val tl = _timeline.value
    val inVideo = tl.videoClips.firstOrNull { it.id == clipId }
    val inOverlay = tl.overlayClips.firstOrNull { it.id == clipId }
    val current = inVideo ?: inOverlay ?: return@withStateLock false
    val trackType = if (inVideo != null) TrackType.MAIN_VIDEO else TrackType.OVERLAY
    if (current.isLocked || com.example.engine.timeline.TimelineTrackLocks.isLocked(tl, trackType, current.trackIndex)) {
      return@withStateLock false
    }
    val normalized = crop?.normalized()?.let { settings ->
      // An untouched Free/Original crop has no serialized payload. Preserve a selected ratio
      // preset even when its window happens to equal the full frame, so the panel can restore it.
      settings.takeUnless {
        it.isFullFrame && it.presetId == com.example.domain.model.CropPreset.CUSTOM.id
      }
    }
    if (current.crop?.normalized() == normalized) return@withStateLock true
    recordHistory(TimelineActionType.CROP_EDIT, "Crop ${current.name}", setOf(clipId))
    val apply: (VideoClip) -> VideoClip = { clip -> if (clip.id == clipId) clip.copy(crop = normalized) else clip }
    _timeline.value = tl.copy(
      videoClips = tl.videoClips.map(apply),
      overlayClips = tl.overlayClips.map(apply)
    )
    true
  }

  /** Stores a clip's Stabilization data (see [VideoClip.stabilize] / StabilizeCodec); null removes it. One undo step per change. */
  fun setClipStabilization(clipId: String, encoded: String?): Boolean {
    val clip = _timeline.value.videoClips.find { it.id == clipId } ?: return false
    if (!clip.isVideo || clip.isLocked || com.example.engine.timeline.TimelineTrackLocks.isLocked(_timeline.value, TrackType.MAIN_VIDEO, clip.trackIndex)) return false
    if (clip.stabilize == encoded) return true
    recordHistory()
    _timeline.value = _timeline.value.copy(
      videoClips = _timeline.value.videoClips.map { if (it.id == clipId) it.copy(stabilize = encoded) else it }
    )
    return true
  }

  /** Stores Object/Face/Body/Motion tracking (see [VideoClip.motionTrackJson] / MotionTrackCodec); null removes it. */
  fun setClipMotionTrack(clipId: String, encoded: String?): Boolean {
    val inVideo = _timeline.value.videoClips.find { it.id == clipId }
    if (inVideo != null) {
      if (inVideo.motionTrackJson == encoded) return true
      recordHistory()
      _timeline.value = _timeline.value.copy(
        videoClips = _timeline.value.videoClips.map { if (it.id == clipId) it.copy(motionTrackJson = encoded) else it }
      )
      return true
    }
    val inOverlay = _timeline.value.overlayClips.find { it.id == clipId } ?: return false
    if (inOverlay.motionTrackJson == encoded) return true
    recordHistory()
    _timeline.value = _timeline.value.copy(
      overlayClips = _timeline.value.overlayClips.map { if (it.id == clipId) it.copy(motionTrackJson = encoded) else it }
    )
    return true
  }

  /** Independent overlay-to-track binding on a video / PIP clip. Null removes it. */
  fun setClipTrackBind(clipId: String, encoded: String?): Boolean {
    val inVideo = _timeline.value.videoClips.find { it.id == clipId }
    if (inVideo != null) {
      if (inVideo.trackBindJson == encoded) return true
      recordHistory()
      _timeline.value = _timeline.value.copy(
        videoClips = _timeline.value.videoClips.map { if (it.id == clipId) it.copy(trackBindJson = encoded) else it }
      )
      return true
    }
    val inOverlay = _timeline.value.overlayClips.find { it.id == clipId } ?: return false
    if (inOverlay.trackBindJson == encoded) return true
    recordHistory()
    _timeline.value = _timeline.value.copy(
      overlayClips = _timeline.value.overlayClips.map { if (it.id == clipId) it.copy(trackBindJson = encoded) else it }
    )
    return true
  }

  /** Stores a clip's Face Reshape slider values (see [VideoClip.faceReshape]). Slider bursts share one undo step. */
  fun setClipFaceReshape(clipId: String, encoded: String?): Boolean {
    return updateClipFields(clipId, "face_reshape:$clipId", TimelineActionType.FACE_RESHAPE_EDIT) { clip ->
      if (clip.faceReshape == encoded) null else clip.copy(faceReshape = encoded)
    }
  }

  /**
   * Cutout record for a DUPLICATED clip.
   *
   * A still image's matte is a pure function of the source picture, so the copy points at the same
   * immutable file (no duplicated bytes, no second segmentation) while its record is re-hosted under
   * the new clip id. Records are immutable values, so the two clips can never share mutable
   * processing state — a reprocess of one cannot change the other.
   *
   * @return the encoded record, or the original encoding when there is nothing to re-host.
   */
  private fun duplicatedCutoutRecord(clip: VideoClip, newClipId: String): String? {
    val original = com.example.engine.ai.cutout.ClipCutoutCodec.decode(clip.cutoutClip) ?: return null
    return com.example.engine.ai.cutout.ClipCutoutCodec.encode(
      com.example.engine.ai.cutout.ClipCutoutCodec.rehost(original, newClipId)
    ) ?: clip.cutoutClip
  }

  /**
   * Stores a still image's PERSISTENT cutout record (see [VideoClip.cutoutClip]).
   *
   * Deliberately NOT coalesced: "Apply Background Remove" is one meaningful history operation, and
   * the record only changes when the processing result does (a matte landed, or its state changed) —
   * never once per rendered frame, because the runner only publishes actual transitions. Undo
   * therefore restores the clip's previous cutout (the original picture when removal was just
   * switched on) and Redo brings the processed result back.
   */
  fun setClipCutoutRecord(clipId: String, encoded: String?): Boolean {
    val tl = _timeline.value
    val current = (tl.videoClips + tl.overlayClips).firstOrNull { it.id == clipId } ?: return false
    if (current.cutoutClip == encoded) return true
    recordHistory(TimelineActionType.BG_REMOVAL, "Background Removal")
    val update: (VideoClip) -> VideoClip = { c -> if (c.id == clipId) c.copy(cutoutClip = encoded) else c }
    _timeline.value = tl.copy(
      videoClips = tl.videoClips.map(update),
      overlayClips = tl.overlayClips.map(update)
    )
    return true
  }

  /** Stores body-reshape strengths (see [VideoClip.bodyReshape]). Slider bursts share one undo step. */
  fun setClipBodyReshape(clipId: String, encoded: String?): Boolean {
    return updateClipFields(clipId, "body_reshape:$clipId", TimelineActionType.FACE_RESHAPE_EDIT) { clip ->
      if (clip.bodyReshape == encoded) null else clip.copy(bodyReshape = encoded)
    }
  }

  /** Stores a clip's AR face filter (see [VideoClip.arOverlay]). Slider bursts share one undo step. */
  fun setClipArOverlay(clipId: String, encoded: String?): Boolean {
    val clip = _timeline.value.videoClips.find { it.id == clipId } ?: return false
    if (clip.arOverlay == encoded) return true
    recordHistoryCoalesced("ar_overlay:$clipId", TimelineActionType.AR_OVERLAY_EDIT)
    _timeline.value = _timeline.value.copy(
      videoClips = _timeline.value.videoClips.map { if (it.id == clipId) it.copy(arOverlay = encoded) else it }
    )
    return true
  }

  /**
   * Turns background removal on/off for a main or overlay clip and stores its look
   * (see [VideoClip.bgRemove]). Slider bursts share one undo step.
   */
  fun setClipBgRemoval(clipId: String, enabled: Boolean, encoded: String?): Boolean {
    val tl = _timeline.value
    val current = (tl.videoClips + tl.overlayClips).firstOrNull { it.id == clipId } ?: return false
    if (current.isBackgroundRemoved == enabled && current.bgRemove == encoded) return true
    recordHistoryCoalesced("bg_remove:$clipId")
    val update: (VideoClip) -> VideoClip = { c ->
      if (c.id == clipId) c.copy(isBackgroundRemoved = enabled, bgRemove = encoded) else c
    }
    _timeline.value = tl.copy(
      videoClips = tl.videoClips.map(update),
      overlayClips = tl.overlayClips.map(update)
    )
    return true
  }

  /**
   * RESETS background removal for a clip: the switch goes off, the settings return to the defaults
   * (brush strokes included) and the stored matte reference is dropped, all in ONE undoable step.
   *
   * This is the "restore the original image" operation. It deliberately touches nothing else: the
   * clip keeps its position, scale, rotation, crop, duration and timeline placement, because the only
   * fields written here are the three that describe the cutout. Undo brings the whole cutout back
   * (settings, matte reference and all) exactly as it was.
   */
  fun resetClipBackgroundRemoval(clipId: String): Boolean {
    val tl = _timeline.value
    val current = (tl.videoClips + tl.overlayClips).firstOrNull { it.id == clipId } ?: return false
    if (!current.isBackgroundRemoved && current.bgRemove == null && current.cutoutClip == null) return true
    recordHistory(TimelineActionType.BG_REMOVAL, "Reset Background Removal")
    val update: (VideoClip) -> VideoClip = { c ->
      if (c.id == clipId) {
        c.copy(isBackgroundRemoved = false, bgRemove = null, cutoutClip = null)
      } else c
    }
    _timeline.value = tl.copy(
      videoClips = tl.videoClips.map(update),
      overlayClips = tl.overlayClips.map(update)
    )
    return true
  }

  fun getClipAudioEffects(clipId: String? = null): AudioEffectsSettings? {
    val targetId = clipId ?: _selectedClipIds.value.firstOrNull() ?: findClipUnderPlayhead() ?: return null
    return _timeline.value.videoClips.find { it.id == targetId }?.audioEffects
      ?: _timeline.value.audioClips.find { it.id == targetId }?.audioEffects
      ?: _timeline.value.overlayClips.find { it.id == targetId }?.audioEffects
  }

  fun setClipAudioEffects(clipId: String? = null, audioEffects: AudioEffectsSettings): Boolean {
    val targetId = clipId ?: _selectedClipIds.value.firstOrNull() ?: findClipUnderPlayhead() ?: return false
    recordHistory()
    var updated = false
    val newVideos = _timeline.value.videoClips.map {
      if (it.id == targetId) { updated = true; it.copy(audioEffects = audioEffects) } else it
    }
    if (updated) {
      _timeline.value = _timeline.value.copy(videoClips = newVideos)
      return true
    }
    val newAudios = _timeline.value.audioClips.map {
      if (it.id == targetId) { updated = true; it.copy(audioEffects = audioEffects) } else it
    }
    if (updated) {
      _timeline.value = _timeline.value.copy(audioClips = newAudios)
      return true
    }
    val newOverlays = _timeline.value.overlayClips.map {
      if (it.id == targetId) { updated = true; it.copy(audioEffects = audioEffects) } else it
    }
    if (updated) {
      _timeline.value = _timeline.value.copy(overlayClips = newOverlays)
      return true
    }
    return false
  }

  // ===========================================================================================
  // Audio Effects tool (a NEW tool: its own clip field, its own history entries)
  // ===========================================================================================

  /** Audio Effects state of one clip (audio, video or overlay); null when absent or never edited. */
  fun getClipAudioEffectTool(clipId: String): com.example.domain.model.AudioEffectsToolState? {
    val tl = _timeline.value
    return tl.audioClips.firstOrNull { it.id == clipId }?.audioEffectTool
      ?: tl.videoClips.firstOrNull { it.id == clipId }?.audioEffectTool
      ?: tl.overlayClips.firstOrNull { it.id == clipId }?.audioEffectTool
  }

  /** True when the clip carries an Audio Effects preset that is switched on and not neutral. */
  fun hasActiveAudioEffectTool(clipId: String): Boolean {
    val state = getClipAudioEffectTool(clipId) ?: return false
    if (!state.isEnabled) return false
    val params = com.example.engine.audio.effects.AudioEffectsEngine.parametersFor(state)
      ?: return false
    return params != com.ahstudio.audio.master.effects.AudioEffectParameters.NEUTRAL
  }

  /**
   * Applies/replaces/clears the Audio Effects preset of one clip (audio, video or overlay).
   *
   * Non-destructive by design: only this one clip's `audioEffectTool` field changes, so its media,
   * trim, gain, fades, keyframes, lane and every other tool's settings are untouched. A null state
   * (Reset) removes the tool's processing without removing the clip, and the change lands in the
   * normal undo/redo history, so it can be undone like any other edit.
   *
   * Only the list that OWNS the clip is rebuilt: rebuilding the other two would publish a new
   * Timeline whose clip lists are identical instances-wise but != as data classes, and every
   * timeline observer (compositor sync, player syncs, panels) would re-run on each preset tap.
   *
   * Preset taps are individual edits; the caller records the first changed value of a slider drag.
   */
  fun setClipAudioEffectTool(
    clipId: String,
    state: com.example.domain.model.AudioEffectsToolState?,
    description: String = "Audio Effects",
    recordUndo: Boolean = true
  ): Boolean {
    val tl = _timeline.value
    // The tool edits ANY clip that carries audio: an audio-track clip, a main video clip or an
    // overlay clip. The id decides; exactly one of the three lists holds it.
    val inAudio = tl.audioClips.any { it.id == clipId }
    val inVideo = tl.videoClips.any { it.id == clipId && it.isVideo && it.hasAudio }
    val inOverlay = tl.overlayClips.any { it.id == clipId && it.isVideo && it.hasAudio }
    if (!inAudio && !inVideo && !inOverlay) return false
    val current = when {
      inAudio -> tl.audioClips.first { it.id == clipId }.audioEffectTool
      inVideo -> tl.videoClips.first { it.id == clipId }.audioEffectTool
      else -> tl.overlayClips.first { it.id == clipId }.audioEffectTool
    }
    if (current == state) return true
    if (recordUndo) recordHistory(
      type = TimelineActionType.AUDIO_EFFECTS_EDIT,
      description = description,
      clipIds = setOf(clipId)
    )
    _timeline.value = when {
      inAudio -> tl.copy(
        audioClips = tl.audioClips.map { clip ->
          if (clip.id == clipId) clip.copy(audioEffectTool = state) else clip
        }
      )
      inVideo -> tl.copy(
        videoClips = tl.videoClips.map { clip ->
          if (clip.id == clipId) clip.copy(audioEffectTool = state) else clip
        }
      )
      else -> tl.copy(
        overlayClips = tl.overlayClips.map { clip ->
          if (clip.id == clipId) clip.copy(audioEffectTool = state) else clip
        }
      )
    }
    return true
  }

  /** Enables/disables the stored preset without losing its parameters. */
  fun setClipAudioEffectToolEnabled(clipId: String, enabled: Boolean): Boolean {
    val tl = _timeline.value
    val current = tl.audioClips.firstOrNull { it.id == clipId }?.audioEffectTool
      ?: tl.videoClips.firstOrNull { it.id == clipId }?.audioEffectTool
      ?: tl.overlayClips.firstOrNull { it.id == clipId }?.audioEffectTool
      ?: return false
    if (current.isEnabled == enabled) return true
    return setClipAudioEffectTool(
      clipId,
      current.copy(isEnabled = enabled),
      description = if (enabled) "Audio Effects on" else "Audio Effects off"
    )
  }

  fun toggleClipMute(clipId: String? = null): Boolean {
    val targetId = clipId ?: _selectedClipIds.value.firstOrNull() ?: findClipUnderPlayhead() ?: _timeline.value.videoClips.firstOrNull()?.id ?: return false
    recordHistory()

    var updated = false
    val newVideoClips = _timeline.value.videoClips.map { clip ->
      if (clip.id == targetId) {
        updated = true
        val newMute = !clip.isMuted
        val newVol = if (newMute) clip.volume else (if (clip.volume == 0f) 1.0f else clip.volume)
        clip.copy(isMuted = newMute, volume = newVol)
      } else clip
    }
    if (updated) {
      _timeline.value = _timeline.value.copy(videoClips = newVideoClips)
      return true
    }

    val newOverlayClips = _timeline.value.overlayClips.map { clip ->
      if (clip.id == targetId) {
        updated = true
        val newMute = !clip.isMuted
        val newVol = if (newMute) clip.volume else (if (clip.volume == 0f) 1.0f else clip.volume)
        clip.copy(isMuted = newMute, volume = newVol)
      } else clip
    }
    if (updated) {
      _timeline.value = _timeline.value.copy(overlayClips = newOverlayClips)
      return true
    }

    val newAudioClips = _timeline.value.audioClips.map { clip ->
      if (clip.id == targetId) {
        updated = true
        val newMute = !clip.isMuted
        val newVol = if (newMute) clip.volume else (if (clip.volume == 0f) 1.0f else clip.volume)
        clip.copy(isMuted = newMute, volume = newVol)
      } else clip
    }
    if (updated) {
      _timeline.value = _timeline.value.copy(audioClips = newAudioClips)
      return true
    }

    // Target matched no video/overlay/audio clip (e.g. a text or sticker selection):
    // do nothing instead of silently muting/unmuting every video clip.
    return false
  }

  fun increaseClipVolume(clipId: String? = null, step: Float = 0.10f): Boolean {
    val targetId = clipId ?: _selectedClipIds.value.firstOrNull() ?: findClipUnderPlayhead() ?: _timeline.value.videoClips.firstOrNull()?.id ?: return false
    val currentVol = when (val el = findTrackElementForClip(targetId)) {
      is SelectedTrackElement.Video -> _timeline.value.videoClips.find { it.id == targetId }?.volume ?: 1.0f
      is SelectedTrackElement.Overlay -> _timeline.value.overlayClips.find { it.id == targetId }?.volume ?: 1.0f
      is SelectedTrackElement.Audio -> _timeline.value.audioClips.find { it.id == targetId }?.volume ?: 1.0f
      else -> 1.0f
    }
    val newVol = (currentVol + step).coerceIn(0f, TimelineDefaults.MAX_CLIP_VOLUME)
    return setClipVolume(targetId, newVol)
  }

  fun decreaseClipVolume(clipId: String? = null, step: Float = 0.10f): Boolean {
    val targetId = clipId ?: _selectedClipIds.value.firstOrNull() ?: findClipUnderPlayhead() ?: _timeline.value.videoClips.firstOrNull()?.id ?: return false
    val currentVol = when (val el = findTrackElementForClip(targetId)) {
      is SelectedTrackElement.Video -> _timeline.value.videoClips.find { it.id == targetId }?.volume ?: 1.0f
      is SelectedTrackElement.Overlay -> _timeline.value.overlayClips.find { it.id == targetId }?.volume ?: 1.0f
      is SelectedTrackElement.Audio -> _timeline.value.audioClips.find { it.id == targetId }?.volume ?: 1.0f
      else -> 1.0f
    }
    val newVol = (currentVol - step).coerceIn(0f, TimelineDefaults.MAX_CLIP_VOLUME)
    return setClipVolume(targetId, newVol)
  }

  fun addAudioClip(
    title: String,
    durationMs: Long = 8000L,
    uri: String = "",
    waveformData: List<Float>? = null,
    fadeInMs: Long = 400L,
    fadeOutMs: Long = 600L,
    startTimeMs: Long? = null
  ) {
    recordHistory()
    val maxFade = durationMs / 2
    val nextAudioTrack = com.example.engine.timeline.TimelineTrackManager.allocateAudioTrackIndex(_timeline.value)
    val start = startTimeMs ?: com.example.engine.timeline.TimelineTrackManager.getAuthoritativeInsertionTime(_currentPositionMs.value)
    val newAudio = AudioClip(
      title = title,
      uri = uri,
      timelineStartMs = start,
      durationMs = durationMs,
      sourceEndMs = durationMs,
      sourceTotalDurationMs = if (uri.startsWith("internal://")) 0L else durationMs,
      fadeInMs = fadeInMs.coerceIn(0L, maxFade),
      fadeOutMs = fadeOutMs.coerceIn(0L, maxFade),
      waveformData = waveformData ?: if (uri.isNotBlank()) {
        com.example.engine.audio.AudioWaveformManager.getOrGenerateWaveform(title, uri, title, durationMs)
      } else {
        // No real audio source: show no waveform instead of a synthetic one.
        emptyList()
      },
      trackIndex = nextAudioTrack
    )
    val list = _timeline.value.audioClips.toMutableList()
    list.add(newAudio)
    _timeline.value = _timeline.value.copy(audioClips = list)
    selection.select(SelectedTrackElement.Audio(newAudio.id))
  }

  fun addAudioClipObject(newAudio: AudioClip) {
    withStateLock {
      recordHistory()
      val list = _timeline.value.audioClips.toMutableList()
      list.add(newAudio)
      _timeline.value = _timeline.value.copy(audioClips = list)
      selection.select(SelectedTrackElement.Audio(newAudio.id))
    }
  }

  // --- Text Operations ---

  fun addTextClip(
    text: String = "",
    timelineStartMs: Long? = null,
    durationMs: Long = TimelineDefaults.DEFAULT_CLIP_DURATION_MS,
    fontFamily: String = "Default",
    fontSizeSp: Float = 24f,
    textColor: Long = 0xFFFFFFFF,
    animationType: String = "None",
    hasGlow: Boolean = false,
    glowColor: Long = 0xFF00E5FF
  ) {
    recordHistory()
    val newTrackIndex = com.example.engine.timeline.TimelineTrackManager.allocateTextTrackIndex(_timeline.value)
    val start = timelineStartMs ?: com.example.engine.timeline.TimelineTrackManager.getAuthoritativeInsertionTime(_currentPositionMs.value)
    val newText = TextClip(
      text = text,
      timelineStartMs = start,
      durationMs = durationMs,
      trackIndex = newTrackIndex,
      fontFamily = fontFamily,
      fontSizeSp = fontSizeSp,
      fontWeight = 800,
      textColor = textColor,
      hasGradient = false,
      animationType = animationType,
      hasGlow = hasGlow,
      glowColor = glowColor
    )
    val list = _timeline.value.textClips.toMutableList()
    list.add(newText)
    _timeline.value = _timeline.value.copy(textClips = list)
    selection.select(SelectedTrackElement.Text(newText.id))
  }

  fun addTextClipObject(newClip: TextClip) {
    withStateLock {
      recordHistory()
      val list = _timeline.value.textClips.toMutableList()
      val existingIndex = list.indexOfFirst { it.id == newClip.id }
      // For a BRAND-NEW clip we ALWAYS allocate a fresh unique trackIndex — even if the
      // caller happened to set one (e.g. a template default like trackIndex = 1). The
      // previous code kept the caller-specified index when there was no collision, which
      // meant templates could reuse an existing lane and put the new text on top of an
      // earlier text instead of on its own fresh lane below. For an existing clip being
      // re-added (same id), we preserve its previously assigned trackIndex.
      val clipWithTrack = if (existingIndex != -1) {
        newClip
      } else {
        val newTrackIndex = com.example.engine.timeline.TimelineTrackManager.allocateTextTrackIndex(_timeline.value)
        newClip.copy(trackIndex = newTrackIndex)
      }
      if (existingIndex != -1) {
        list[existingIndex] = clipWithTrack
      } else {
        list.add(clipWithTrack)
      }
      _timeline.value = _timeline.value.copy(textClips = list)
      selection.select(SelectedTrackElement.Text(clipWithTrack.id))
    }
  }

  /**
   * Batch text creation for caption generators (auto captions, AI text tools).
   *
   * A caption RUN is ONE logical track: its clips are sequential and never overlap, so the
   * whole batch shares a single freshly allocated text lane below every existing text lane
   * ([TimelineTrackManager.allocateTextTrackIndex] = max + 1). Going one-clip-per-lane here
   * used to explode a 20-segment caption run into 20 separate "Text N" rows.
   *
   * Guarantees (same contract as [addTextClipObject]):
   *  - exactly ONE undo/history step for the whole batch;
   *  - a brand-new lane index that cannot collide with (or be reused from) any existing text lane;
   *  - existing text clips are untouched — ids, timings, animation and styling pass through via copy.
   */
  fun addTextClipBatchAsSingleTrack(clips: List<TextClip>) {
    if (clips.isEmpty()) return
    withStateLock {
      recordHistory()
      val batchTrackIndex = com.example.engine.timeline.TimelineTrackManager.allocateTextTrackIndex(_timeline.value)
      val list = _timeline.value.textClips.toMutableList()
      for (clip in clips) {
        // The batch owns a fresh lane; keep each clip's identity, timing and styling intact.
        list.add(clip.copy(trackIndex = batchTrackIndex))
      }
      _timeline.value = _timeline.value.copy(textClips = list)
    }
  }

  /**
   * Commits a fresh Auto Captions batch as ONE caption track and REPLACES any previous
   * auto-generated caption batch, so tapping Generate again never stacks duplicate caption
   * tracks or duplicated segments. Manually created text clips (autoCaptionRun == null) are
   * never touched; undo still restores the previous state via recordHistory().
   */
  fun replaceAutoCaptionBatch(
    clips: List<TextClip>,
    runId: String,
    speakers: List<com.example.domain.model.TimelineSpeaker> = emptyList()
  ) {
    if (clips.isEmpty()) return
    withStateLock {
      recordHistory()
      val previousCount = _timeline.value.textClips.count { it.autoCaptionRun != null }
      _timeline.value = com.example.engine.captions.TimelineCaptionPlanner.replaceAutoCaptionBatchOnTimeline(
        timeline = _timeline.value,
        clips = clips,
        runId = runId,
        speakers = speakers
      )
      if (previousCount > 0) {
        android.util.Log.i("TimelineEngine", "Auto captions: replaced previous batch of $previousCount clips with ${clips.size} new ones (run $runId)")
      }
    }
  }

  /**
   * Removes all auto-generated caption clips in a single undoable step while preserving
   * manually added title/text clips (`autoCaptionRun == null`).
   */
  fun clearAutoCaptionBatch(): Int {
    var removed = 0
    withStateLock {
      val current = _timeline.value.textClips
      val manual = current.filter { it.autoCaptionRun == null }
      removed = current.size - manual.size
      if (removed > 0) {
        recordHistory()
        _timeline.value = _timeline.value.copy(
          textClips = manual,
          captionSpeakers = emptyList()
        )
      }
    }
    return removed
  }

  /**
   * Live-applies a style transformation to all caption clips on the timeline in one undoable step.
   * Targets `autoCaptionRun != null` clips first, or all subtitle-styled clips if imported/edited.
   */
  fun applyStyleToCaptionClips(transform: (TextClip) -> TextClip): Int {
    var updatedCount = 0
    withStateLock {
      val current = _timeline.value.textClips
      if (current.isEmpty()) return@withStateLock
      val hasAutoBatch = current.any { it.autoCaptionRun != null }
      recordHistory()
      val next = current.map { clip ->
        val isCaption = if (hasAutoBatch) {
          clip.autoCaptionRun != null
        } else {
          clip.words.isNotEmpty() || clip.subtitleStyle != "None"
        }
        if (isCaption) {
          updatedCount++
          transform(clip)
        } else {
          clip
        }
      }
      if (updatedCount > 0) {
        _timeline.value = _timeline.value.copy(textClips = next)
      }
    }
    return updatedCount
  }

  fun updateTextClip(updated: TextClip) {
    withStateLock {
      // Record undo history for every text-style edit coming from the Add Text panel
      // (color swatch, alignment chip, bold/italic/underline/caps toggle, shadow/glow/bg
      // toggle, stroke-width chip, size/opacity/depth slider, Look chip, 3D switch).
      // Coalesce rapid slider drags into one undo step via the per-clip key (matches the
      // existing coalesced pattern at L645). Without this, Undo would skip the color
      // change and rewind straight to the clip's creation — making the user think the
      // color "didn't change".
      recordHistoryCoalesced(
        key = "text_style:${updated.id}",
        type = TimelineActionType.GENERIC_EDIT,
      )
      val list = _timeline.value.textClips.map { if (it.id == updated.id) updated else it }
      _timeline.value = _timeline.value.copy(textClips = list)
    }
  }

  fun updateTextClipPayload(
    clipId: String,
    newText: String? = null,
    fontFamily: String? = null,
    textColor: Long? = null,
    fontSizeSp: Float? = null,
    animation: String? = null
  ) {
    recordHistory()
    val list = _timeline.value.textClips.map { clip ->
      if (clip.id == clipId) {
        var updated = clip
        if (newText != null) updated = updated.copy(text = newText)
        if (fontFamily != null) updated = updated.copy(fontFamily = fontFamily)
        if (textColor != null) updated = updated.copy(textColor = textColor)
        if (fontSizeSp != null) updated = updated.copy(fontSizeSp = fontSizeSp)
        if (animation != null) updated = updated.copy(animationType = animation)
        updated
      } else clip
    }
    _timeline.value = _timeline.value.copy(textClips = list)
  }

  fun splitClipAt(ctiPositionMs: Long): Boolean {
    setInternalPositionMs(ctiPositionMs)
    return splitAtPlayhead()
  }

  // --- Sticker Operations ---

  fun updateStickerClip(updated: StickerClip) {
    withStateLock {
      val list = _timeline.value.stickerClips.map { if (it.id == updated.id) updated else it }
      _timeline.value = _timeline.value.copy(stickerClips = list)
    }
  }

  fun addStickerClip(
    emojiOrAsset: String,
    animationType: StickerAnimationType = StickerAnimationType.NONE,
    badgeType: BadgeType? = null,
    category: String = "Emoji & Emotions"
  ): StickerClip {
    recordHistory()
    val nextTrackIndex = com.example.engine.timeline.TimelineTrackManager.allocateStickerTrackIndex(_timeline.value)
    val newSticker = StickerClip(
      emojiOrAsset = emojiOrAsset,
      timelineStartMs = _currentPositionMs.value,
      durationMs = TimelineDefaults.DEFAULT_CLIP_DURATION_MS,
      animationType = animationType,
      badgeType = badgeType,
      category = category,
      trackIndex = nextTrackIndex
    )
    val list = _timeline.value.stickerClips.toMutableList()
    list.add(newSticker)
    _timeline.value = _timeline.value.copy(stickerClips = list.sortedBy { it.timelineStartMs })
    selection.select(SelectedTrackElement.Sticker(newSticker.id))
    return newSticker
  }

  fun addBadge(badgeType: BadgeType): StickerClip {
    return addStickerClip(
      emojiOrAsset = badgeType.displayName,
      animationType = StickerAnimationType.NONE,
      badgeType = badgeType,
      category = "Badges"
    )
  }

  fun addElementClip(
    elementId: String,
    elementCategory: String,
    title: String,
    iconSymbol: String,
    primaryColor: Long = 0xFF00E5FF,
    secondaryColor: Long = 0xFF7000FF,
    defaultScale: Float = 1.0f,
    durationMs: Long = TimelineDefaults.DEFAULT_CLIP_DURATION_MS
  ): StickerClip {
    recordHistory()
    val nextTrackIndex = com.example.engine.timeline.TimelineTrackManager.allocateStickerTrackIndex(_timeline.value)
    val cti = _currentPositionMs.value
    val newElement = StickerClip(
      emojiOrAsset = "$iconSymbol $title",
      timelineStartMs = cti,
      durationMs = durationMs,
      posX = 0f,
      posY = 0f,
      scale = defaultScale,
      rotation = 0f,
      opacity = 1f,
      category = elementCategory.replaceFirstChar { it.uppercase() },
      elementId = elementId,
      elementCategory = elementCategory,
      customColor = primaryColor,
      secondaryColor = secondaryColor,
      trackIndex = nextTrackIndex
    )
    val list = _timeline.value.stickerClips.toMutableList()
    list.add(newElement)
    _timeline.value = _timeline.value.copy(stickerClips = list.sortedBy { it.timelineStartMs })
    selection.select(SelectedTrackElement.Sticker(newElement.id))
    return newElement
  }

  fun addShapeClip(
    shapeType: MaskShape = MaskShape.RECTANGLE,
    durationMs: Long = TimelineDefaults.DEFAULT_CLIP_DURATION_MS,
    fillColor: Long = 0xFF00E5FF,
    strokeColor: Long = 0xFFFFFFFF,
    strokeWidth: Float = 2f,
    atPlayhead: Boolean = true
  ): ShapeClip = withStateLock {
    recordHistory(TimelineActionType.ADD_CLIP, "Add Shape")
    val startMs = if (atPlayhead) _currentPositionMs.value else _timeline.value.totalDurationMs
    // Allocate a fresh unique lane for each new shape — previously this was hardcoded to 1,
    // which put every shape on the same lane (new shape on top of the existing one).
    val nextTrackIndex = com.example.engine.timeline.TimelineTrackManager.allocateShapeTrackIndex(_timeline.value)
    val newShape = ShapeClip(
      shapeType = shapeType,
      timelineStartMs = startMs,
      durationMs = durationMs,
      fillColor = fillColor,
      strokeColor = strokeColor,
      strokeWidth = strokeWidth,
      trackIndex = nextTrackIndex
    )
    val list = _timeline.value.shapeClips.toMutableList()
    list.add(newShape)
    _timeline.value = _timeline.value.copy(shapeClips = list.sortedBy { it.timelineStartMs })
    return newShape
  }

  fun replaceSticker(clipId: String, newEmojiOrAsset: String, newBadgeType: BadgeType? = null) {
    withStateLock {
      recordHistory()
      val list = _timeline.value.stickerClips.map {
        if (it.id == clipId) {
          it.copy(
            emojiOrAsset = newEmojiOrAsset,
            badgeType = newBadgeType,
            category = if (newBadgeType != null) "Badges" else it.category
          )
        } else it
      }
      _timeline.value = _timeline.value.copy(stickerClips = list)
    }
  }

  fun updateStickerOpacity(clipId: String, opacity: Float) {
    withStateLock {
      val list = _timeline.value.stickerClips.map {
        if (it.id == clipId) it.copy(opacity = opacity.coerceIn(0f, 1f)) else it
      }
      _timeline.value = _timeline.value.copy(stickerClips = list)
    }
  }

  fun updateStickerAnimation(clipId: String, animationType: StickerAnimationType) {
    withStateLock {
      recordHistory()
      val list = _timeline.value.stickerClips.map {
        if (it.id == clipId) {
          // Keep the settings block in sync so the legacy sticker panel and the unified
          // Animation panel share one source of truth (and the renderer never double-applies
          // a loop: StickerLayerRenderer drives only from the settings block).
          val combo = when (animationType) {
            StickerAnimationType.PULSE -> ComboAnimationType.PULSE
            StickerAnimationType.HEARTBEAT -> ComboAnimationType.HEARTBEAT
            StickerAnimationType.BOUNCE -> ComboAnimationType.BOUNCE_LOOP
            StickerAnimationType.SPIN -> ComboAnimationType.SPIN_360
            StickerAnimationType.SHAKE -> ComboAnimationType.SHAKE_LOOP
            StickerAnimationType.FLOAT -> ComboAnimationType.FLOATING
            StickerAnimationType.SWING -> ComboAnimationType.PENDULUM
            StickerAnimationType.GLOW_PULSE -> ComboAnimationType.GLOWING_PULSE
            StickerAnimationType.POP_IN -> ComboAnimationType.NONE
            StickerAnimationType.NONE -> ComboAnimationType.NONE
          }
          val inType = if (animationType == StickerAnimationType.POP_IN) InAnimationType.POP_IN else InAnimationType.NONE
          it.copy(
            animationType = animationType,
            animation = it.animation.copy(comboType = combo, inType = inType)
          )
        } else it
      }
      _timeline.value = _timeline.value.copy(stickerClips = list)
    }
  }

  fun getClipAnimationSettings(clipId: String): ClipAnimationSettings {
    val video = _timeline.value.videoClips.find { it.id == clipId }
    if (video != null) return video.animation
    val overlay = _timeline.value.overlayClips.find { it.id == clipId }
    if (overlay != null) return overlay.animation
    val text = _timeline.value.textClips.find { it.id == clipId }
    if (text != null) {
      // Settings set from the unified panel are the source of truth; the legacy string fields
      // are only consulted for old projects created before the settings block existed.
      if (text.animation.hasAnimation) return text.animation
      // Legacy mapping: animationType is the primary field (TextLayerRenderer semantics), then
      // animationIn. The NONE enum itself must never match the DEFAULT field value "None" -
      // it short-circuits the search and hides a real preset stored in the other field.
      val inType = InAnimationType.values().find { it != InAnimationType.NONE && it.displayName.equals(text.animationType, ignoreCase = true) }
        ?: InAnimationType.values().find { it != InAnimationType.NONE && it.displayName.equals(text.animationIn, ignoreCase = true) }
        ?: InAnimationType.NONE
      val outType = OutAnimationType.values().find { it != OutAnimationType.NONE && it.displayName.equals(text.animationOut, ignoreCase = true) } ?: OutAnimationType.NONE
      return ClipAnimationSettings(
        inType = inType,
        inDurationMs = text.animDurationMs,
        outType = outType,
        outDurationMs = text.animDurationMs
      )
    }
    val sticker = _timeline.value.stickerClips.find { it.id == clipId }
    if (sticker != null) {
      if (sticker.animation.hasAnimation) return sticker.animation
      val comboType = when (sticker.animationType) {
        StickerAnimationType.PULSE -> ComboAnimationType.PULSE
        StickerAnimationType.HEARTBEAT -> ComboAnimationType.HEARTBEAT
        StickerAnimationType.BOUNCE -> ComboAnimationType.PULSE
        StickerAnimationType.SPIN -> ComboAnimationType.SPIN_360
        StickerAnimationType.SHAKE -> ComboAnimationType.SHAKE
        StickerAnimationType.FLOAT -> ComboAnimationType.FLOAT
        StickerAnimationType.GLOW_PULSE -> ComboAnimationType.FLASH_PULSE
        else -> ComboAnimationType.NONE
      }
      val inType = if (sticker.animationType == StickerAnimationType.POP_IN) InAnimationType.POP_IN else InAnimationType.NONE
      return ClipAnimationSettings(inType = inType, comboType = comboType)
    }
    return ClipAnimationSettings()
  }

  fun updateClipAnimation(clipId: String, update: (ClipAnimationSettings) -> ClipAnimationSettings) {
    withStateLock {
      recordHistory()
      val isMain = _timeline.value.videoClips.any { it.id == clipId }
      if (isMain) {
        val list = _timeline.value.videoClips.map { clip ->
          if (clip.id == clipId) clip.copy(animation = update(clip.animation)) else clip
        }
        _timeline.value = _timeline.value.copy(videoClips = list)
        return
      }
      val isOverlay = _timeline.value.overlayClips.any { it.id == clipId }
      if (isOverlay) {
        val list = _timeline.value.overlayClips.map { clip ->
          if (clip.id == clipId) clip.copy(animation = update(clip.animation)) else clip
        }
        _timeline.value = _timeline.value.copy(overlayClips = list)
        return
      }
      val textClip = _timeline.value.textClips.find { it.id == clipId }
      if (textClip != null) {
        val currentSettings = getClipAnimationSettings(clipId)
        val newSettings = update(currentSettings)
        // Full settings live on the clip and drive the SHARED evaluator (KeyframeInterpolator.
        // applyAnimation) for preview and export - the same code path video/overlay clips use.
        // No keyframe baking: user keyframes and motion paths coexist with the presets.
        val legacyBaked = textClip.animationIn != "None" || textClip.animationOut != "None" ||
          (textClip.animationType != "None" && textClip.animationType.isNotBlank())
        // When upgrading a legacy clip (old baked animation keyframes + string fields), drop the
        // bake once so the old animation does not double-apply with the new settings-driven one.
        val upgradedKeyframes =
          if (!textClip.animation.hasAnimation && newSettings.hasAnimation && legacyBaked) emptyList()
          else textClip.keyframes
        val list = _timeline.value.textClips.map { clip ->
          if (clip.id == clipId) {
            clip.copy(
              keyframes = upgradedKeyframes,
              animation = newSettings,
              // Legacy string fields are consumed (cleared) so the legacy text entrance in
              // TextLayerRenderer can never double-apply with the settings-driven animation.
              animationType = "None",
              animationIn = "None",
              animationOut = "None",
              animDurationMs = newSettings.inDurationMs
            )
          } else clip
        }
        _timeline.value = _timeline.value.copy(textClips = list)
        return
      }
      val stickerClip = _timeline.value.stickerClips.find { it.id == clipId }
      if (stickerClip != null) {
        val currentSettings = getClipAnimationSettings(clipId)
        val newSettings = update(currentSettings)
        // Legacy sticker panel chip (StickerAnimationType) stays in sync so both panels agree on
        // what is active; the RENDERING comes only from the settings-driven shared evaluator
        // (StickerLayerRenderer skips the legacy loop when the settings block has an animation).
        val mappedStickerAnim = when {
          newSettings.inType == InAnimationType.POP_IN -> StickerAnimationType.POP_IN
          newSettings.comboType == ComboAnimationType.PULSE || newSettings.comboType == ComboAnimationType.SMOOTH_PULSE -> StickerAnimationType.PULSE
          newSettings.comboType == ComboAnimationType.HEARTBEAT -> StickerAnimationType.HEARTBEAT
          newSettings.comboType == ComboAnimationType.BOUNCE_LOOP -> StickerAnimationType.BOUNCE
          newSettings.comboType == ComboAnimationType.SPIN_360 || newSettings.comboType == ComboAnimationType.CONTINUOUS_ROTATE -> StickerAnimationType.SPIN
          newSettings.comboType == ComboAnimationType.SHAKE || newSettings.comboType == ComboAnimationType.SHAKE_LOOP -> StickerAnimationType.SHAKE
          newSettings.comboType == ComboAnimationType.FLOAT || newSettings.comboType == ComboAnimationType.FLOATING -> StickerAnimationType.FLOAT
          newSettings.comboType == ComboAnimationType.PENDULUM -> StickerAnimationType.SWING
          newSettings.comboType == ComboAnimationType.FLASH_PULSE || newSettings.comboType == ComboAnimationType.GLOWING_PULSE -> StickerAnimationType.GLOW_PULSE
          else -> StickerAnimationType.NONE
        }
        val legacyBaked = stickerClip.animationType != StickerAnimationType.NONE
        val upgradedKeyframes =
          if (!stickerClip.animation.hasAnimation && newSettings.hasAnimation && legacyBaked) emptyList()
          else stickerClip.keyframes
        val list = _timeline.value.stickerClips.map { clip ->
          if (clip.id == clipId) clip.copy(
            keyframes = upgradedKeyframes,
            animation = newSettings,
            animationType = mappedStickerAnim
          ) else clip
        }
        _timeline.value = _timeline.value.copy(stickerClips = list)
        return
      }
    }
  }

  fun generateKeyframesForAnimation(
    settings: ClipAnimationSettings,
    durationMs: Long,
    basePosX: Float = 0f,
    basePosY: Float = 0f,
    baseScale: Float = 1f,
    baseRotation: Float = 0f,
    baseOpacity: Float = 1f
  ): List<ClipKeyframe> {
    if (!settings.hasAnimation) return emptyList()
    val kfs = mutableListOf<ClipKeyframe>()

    // Entrance In
    if (settings.inType != InAnimationType.NONE) {
      val inDur = settings.inDurationMs.coerceIn(50L, (durationMs / 2).coerceAtLeast(50L))
      when (settings.inType) {
        InAnimationType.NONE -> {}
        InAnimationType.FADE_IN -> {
          kfs.add(ClipKeyframe(timeMs = 0L, posX = basePosX, posY = basePosY, scaleX = baseScale, scaleY = baseScale, rotation = baseRotation, opacity = 0f))
          kfs.add(ClipKeyframe(timeMs = inDur, posX = basePosX, posY = basePosY, scaleX = baseScale, scaleY = baseScale, rotation = baseRotation, opacity = baseOpacity))
        }
        InAnimationType.ZOOM_IN -> {
          kfs.add(ClipKeyframe(timeMs = 0L, posX = basePosX, posY = basePosY, scaleX = 0f, scaleY = 0f, rotation = baseRotation, opacity = 0f))
          kfs.add(ClipKeyframe(timeMs = inDur, posX = basePosX, posY = basePosY, scaleX = baseScale, scaleY = baseScale, rotation = baseRotation, opacity = baseOpacity))
        }
        InAnimationType.ZOOM_OUT -> {
          kfs.add(ClipKeyframe(timeMs = 0L, posX = basePosX, posY = basePosY, scaleX = baseScale * 1.6f, scaleY = baseScale * 1.6f, rotation = baseRotation, opacity = 0f))
          kfs.add(ClipKeyframe(timeMs = inDur, posX = basePosX, posY = basePosY, scaleX = baseScale, scaleY = baseScale, rotation = baseRotation, opacity = baseOpacity))
        }
        InAnimationType.SLIDE_UP -> {
          kfs.add(ClipKeyframe(timeMs = 0L, posX = basePosX, posY = basePosY + 0.4f, scaleX = baseScale, scaleY = baseScale, rotation = baseRotation, opacity = 0f))
          kfs.add(ClipKeyframe(timeMs = inDur, posX = basePosX, posY = basePosY, scaleX = baseScale, scaleY = baseScale, rotation = baseRotation, opacity = baseOpacity))
        }
        InAnimationType.SLIDE_DOWN -> {
          kfs.add(ClipKeyframe(timeMs = 0L, posX = basePosX, posY = basePosY - 0.4f, scaleX = baseScale, scaleY = baseScale, rotation = baseRotation, opacity = 0f))
          kfs.add(ClipKeyframe(timeMs = inDur, posX = basePosX, posY = basePosY, scaleX = baseScale, scaleY = baseScale, rotation = baseRotation, opacity = baseOpacity))
        }
        InAnimationType.SLIDE_LEFT -> {
          kfs.add(ClipKeyframe(timeMs = 0L, posX = basePosX + 0.5f, posY = basePosY, scaleX = baseScale, scaleY = baseScale, rotation = baseRotation, opacity = 0f))
          kfs.add(ClipKeyframe(timeMs = inDur, posX = basePosX, posY = basePosY, scaleX = baseScale, scaleY = baseScale, rotation = baseRotation, opacity = baseOpacity))
        }
        InAnimationType.SLIDE_RIGHT -> {
          kfs.add(ClipKeyframe(timeMs = 0L, posX = basePosX - 0.5f, posY = basePosY, scaleX = baseScale, scaleY = baseScale, rotation = baseRotation, opacity = 0f))
          kfs.add(ClipKeyframe(timeMs = inDur, posX = basePosX, posY = basePosY, scaleX = baseScale, scaleY = baseScale, rotation = baseRotation, opacity = baseOpacity))
        }
        InAnimationType.SPIN_IN -> {
          kfs.add(ClipKeyframe(timeMs = 0L, posX = basePosX, posY = basePosY, scaleX = 0f, scaleY = 0f, rotation = baseRotation - 360f, opacity = 0f))
          kfs.add(ClipKeyframe(timeMs = inDur, posX = basePosX, posY = basePosY, scaleX = baseScale, scaleY = baseScale, rotation = baseRotation, opacity = baseOpacity))
        }
        InAnimationType.POP_IN -> {
          kfs.add(ClipKeyframe(timeMs = 0L, posX = basePosX, posY = basePosY, scaleX = 0f, scaleY = 0f, rotation = baseRotation, opacity = 0f))
          kfs.add(ClipKeyframe(timeMs = (inDur * 0.7f).toLong(), posX = basePosX, posY = basePosY, scaleX = baseScale * 1.2f, scaleY = baseScale * 1.2f, rotation = baseRotation, opacity = baseOpacity))
          kfs.add(ClipKeyframe(timeMs = inDur, posX = basePosX, posY = basePosY, scaleX = baseScale, scaleY = baseScale, rotation = baseRotation, opacity = baseOpacity))
        }
        InAnimationType.BOUNCE_IN -> {
          kfs.add(ClipKeyframe(timeMs = 0L, posX = basePosX, posY = basePosY, scaleX = 0f, scaleY = 0f, rotation = baseRotation, opacity = 0f))
          kfs.add(ClipKeyframe(timeMs = (inDur * 0.5f).toLong(), posX = basePosX, posY = basePosY, scaleX = baseScale * 1.25f, scaleY = baseScale * 1.25f, rotation = baseRotation, opacity = baseOpacity))
          kfs.add(ClipKeyframe(timeMs = (inDur * 0.75f).toLong(), posX = basePosX, posY = basePosY, scaleX = baseScale * 0.9f, scaleY = baseScale * 0.9f, rotation = baseRotation, opacity = baseOpacity))
          kfs.add(ClipKeyframe(timeMs = inDur, posX = basePosX, posY = basePosY, scaleX = baseScale, scaleY = baseScale, rotation = baseRotation, opacity = baseOpacity))
        }
        else -> {
          kfs.add(ClipKeyframe(timeMs = 0L, posX = basePosX, posY = basePosY, scaleX = 0.5f, scaleY = 0.5f, rotation = baseRotation, opacity = 0f))
          kfs.add(ClipKeyframe(timeMs = inDur, posX = basePosX, posY = basePosY, scaleX = baseScale, scaleY = baseScale, rotation = baseRotation, opacity = baseOpacity))
        }
      }
    }

    // Exit Out
    if (settings.outType != OutAnimationType.NONE) {
      val outDur = settings.outDurationMs.coerceIn(50L, (durationMs / 2).coerceAtLeast(50L))
      val outStart = (durationMs - outDur).coerceAtLeast(0L)
      when (settings.outType) {
        OutAnimationType.NONE -> {}
        OutAnimationType.FADE_OUT -> {
          kfs.add(ClipKeyframe(timeMs = outStart, posX = basePosX, posY = basePosY, scaleX = baseScale, scaleY = baseScale, rotation = baseRotation, opacity = baseOpacity))
          kfs.add(ClipKeyframe(timeMs = durationMs, posX = basePosX, posY = basePosY, scaleX = baseScale, scaleY = baseScale, rotation = baseRotation, opacity = 0f))
        }
        OutAnimationType.ZOOM_OUT -> {
          kfs.add(ClipKeyframe(timeMs = outStart, posX = basePosX, posY = basePosY, scaleX = baseScale, scaleY = baseScale, rotation = baseRotation, opacity = baseOpacity))
          kfs.add(ClipKeyframe(timeMs = durationMs, posX = basePosX, posY = basePosY, scaleX = 0f, scaleY = 0f, rotation = baseRotation, opacity = 0f))
        }
        OutAnimationType.ZOOM_IN_OUT -> {
          kfs.add(ClipKeyframe(timeMs = outStart, posX = basePosX, posY = basePosY, scaleX = baseScale, scaleY = baseScale, rotation = baseRotation, opacity = baseOpacity))
          kfs.add(ClipKeyframe(timeMs = durationMs, posX = basePosX, posY = basePosY, scaleX = baseScale * 1.8f, scaleY = baseScale * 1.8f, rotation = baseRotation, opacity = 0f))
        }
        OutAnimationType.SLIDE_DOWN_OUT -> {
          kfs.add(ClipKeyframe(timeMs = outStart, posX = basePosX, posY = basePosY, scaleX = baseScale, scaleY = baseScale, rotation = baseRotation, opacity = baseOpacity))
          kfs.add(ClipKeyframe(timeMs = durationMs, posX = basePosX, posY = basePosY + 0.5f, scaleX = baseScale, scaleY = baseScale, rotation = baseRotation, opacity = 0f))
        }
        OutAnimationType.SLIDE_UP_OUT -> {
          kfs.add(ClipKeyframe(timeMs = outStart, posX = basePosX, posY = basePosY, scaleX = baseScale, scaleY = baseScale, rotation = baseRotation, opacity = baseOpacity))
          kfs.add(ClipKeyframe(timeMs = durationMs, posX = basePosX, posY = basePosY - 0.5f, scaleX = baseScale, scaleY = baseScale, rotation = baseRotation, opacity = 0f))
        }
        OutAnimationType.SPIN_OUT -> {
          kfs.add(ClipKeyframe(timeMs = outStart, posX = basePosX, posY = basePosY, scaleX = baseScale, scaleY = baseScale, rotation = baseRotation, opacity = baseOpacity))
          kfs.add(ClipKeyframe(timeMs = durationMs, posX = basePosX, posY = basePosY, scaleX = 0f, scaleY = 0f, rotation = baseRotation + 360f, opacity = 0f))
        }
        OutAnimationType.POP_OUT -> {
          kfs.add(ClipKeyframe(timeMs = outStart, posX = basePosX, posY = basePosY, scaleX = baseScale, scaleY = baseScale, rotation = baseRotation, opacity = baseOpacity))
          kfs.add(ClipKeyframe(timeMs = outStart + (outDur * 0.3f).toLong(), posX = basePosX, posY = basePosY, scaleX = baseScale * 1.2f, scaleY = baseScale * 1.2f, rotation = baseRotation, opacity = baseOpacity))
          kfs.add(ClipKeyframe(timeMs = durationMs, posX = basePosX, posY = basePosY, scaleX = 0f, scaleY = 0f, rotation = baseRotation, opacity = 0f))
        }
        else -> {
          kfs.add(ClipKeyframe(timeMs = outStart, posX = basePosX, posY = basePosY, scaleX = baseScale, scaleY = baseScale, rotation = baseRotation, opacity = baseOpacity))
          kfs.add(ClipKeyframe(timeMs = durationMs, posX = basePosX, posY = basePosY, scaleX = 0f, scaleY = 0f, rotation = baseRotation, opacity = 0f))
        }
      }
    }

    // Combo / Loop
    if (settings.comboType != ComboAnimationType.NONE) {
      val step = (durationMs / 6).coerceAtLeast(100L)
      when (settings.comboType) {
        ComboAnimationType.NONE -> {}
        ComboAnimationType.PULSE -> {
          for (t in 0L..durationMs step step) {
            val s = if ((t / step) % 2L == 0L) baseScale * 1.15f else baseScale * 0.9f
            kfs.add(ClipKeyframe(timeMs = t, posX = basePosX, posY = basePosY, scaleX = s, scaleY = s, rotation = baseRotation, opacity = baseOpacity))
          }
        }
        ComboAnimationType.FLOAT -> {
          for (t in 0L..durationMs step step) {
            val yOff = if ((t / step) % 2L == 0L) 0.05f else -0.05f
            kfs.add(ClipKeyframe(timeMs = t, posX = basePosX, posY = basePosY + yOff, scaleX = baseScale, scaleY = baseScale, rotation = baseRotation, opacity = baseOpacity))
          }
        }
        ComboAnimationType.SPIN_360 -> {
          kfs.add(ClipKeyframe(timeMs = 0L, posX = basePosX, posY = basePosY, scaleX = baseScale, scaleY = baseScale, rotation = baseRotation, opacity = baseOpacity))
          kfs.add(ClipKeyframe(timeMs = durationMs, posX = basePosX, posY = basePosY, scaleX = baseScale, scaleY = baseScale, rotation = baseRotation + 360f, opacity = baseOpacity))
        }
        ComboAnimationType.SHAKE -> {
          for (t in 0L..durationMs step step) {
            val xOff = if ((t / step) % 2L == 0L) 0.03f else -0.03f
            kfs.add(ClipKeyframe(timeMs = t, posX = basePosX + xOff, posY = basePosY, scaleX = baseScale, scaleY = baseScale, rotation = baseRotation, opacity = baseOpacity))
          }
        }
        else -> {}
      }
    }

    return kfs.sortedBy { it.timeMs }
  }

  fun setClipInAnimation(clipId: String, inType: InAnimationType) {
    withStateLock {
      updateClipAnimation(clipId) { it.copy(inType = inType) }
    }
  }

  fun setClipOutAnimation(clipId: String, outType: OutAnimationType) {
    withStateLock {
      updateClipAnimation(clipId) { it.copy(outType = outType) }
    }
  }

  fun setClipComboAnimation(clipId: String, comboType: ComboAnimationType) {
    withStateLock {
      updateClipAnimation(clipId) { it.copy(comboType = comboType) }
    }
  }

  fun clearClipAnimation(clipId: String) {
    withStateLock {
      updateClipAnimation(clipId) { ClipAnimationSettings() }
    }
  }

  fun applyAnimationToAllClips(settings: ClipAnimationSettings) {
    withStateLock {
      recordHistory()
      val updatedVideos = _timeline.value.videoClips.map { it.copy(animation = settings) }
      val updatedOverlays = _timeline.value.overlayClips.map { it.copy(animation = settings) }
      _timeline.value = _timeline.value.copy(
        videoClips = updatedVideos,
        overlayClips = updatedOverlays
      )
    }
  }

  fun clearAllClipsAnimation() {
    withStateLock {
      recordHistory()
      val updatedVideos = _timeline.value.videoClips.map { it.copy(animation = ClipAnimationSettings()) }
      val updatedOverlays = _timeline.value.overlayClips.map { it.copy(animation = ClipAnimationSettings()) }
      _timeline.value = _timeline.value.copy(
        videoClips = updatedVideos,
        overlayClips = updatedOverlays
      )
    }
  }

  fun deleteSticker(clipId: String) {
    withStateLock {
      recordHistory()
      val list = _timeline.value.stickerClips.filterNot { it.id == clipId }
      _timeline.value = _timeline.value.copy(stickerClips = list)
      if ((_selectedElement.value as? SelectedTrackElement.Sticker)?.clipId == clipId) {
        selection.select(SelectedTrackElement.None)
      }
    }
  }

  // --- Effect Operations ---

  /**
   * Resolves the effect host for the current selection without retargeting to the main video.
   * Only an empty selection may use the historical main-clip fallback. An audio/text row, an
   * unbound effect row, or a stale visual id is not permission to attach the effect elsewhere.
   */
  private fun effectTargetForSelection(
    sel: SelectedTrackElement,
    fallbackToFirstVideo: Boolean = true,
  ): com.example.engine.effects.master.EffectLayerTarget? {
    val tl = _timeline.value
    val explicitId = when (sel) {
      is SelectedTrackElement.Video,
      is SelectedTrackElement.Overlay,
      is SelectedTrackElement.Sticker,
      is SelectedTrackElement.Shape -> sel.clipIdOrNull
      is SelectedTrackElement.Effect -> tl.effectClips.find { it.id == sel.clipId }?.targetClipId
      is SelectedTrackElement.Audio,
      is SelectedTrackElement.Text,
      SelectedTrackElement.None -> null
    }
    if (sel !is SelectedTrackElement.None) {
      return explicitId?.let { com.example.engine.effects.master.EffectLayerTarget.fromTimeline(tl, it) }
    }
    return TimelineClipQueries.mainVideoClipAt(tl, _currentPositionMs.value)
      ?.let { com.example.engine.effects.master.EffectLayerTarget.forVideoClip(it) }
      ?: tl.videoClips.firstOrNull().takeIf { fallbackToFirstVideo }
        ?.let { com.example.engine.effects.master.EffectLayerTarget.forVideoClip(it) }
  }

  fun applyEffectToCurrentClip(
    effectType: EffectType,
    intensity: Float = 0.8f,
    customName: String = ""
  ): EffectClip {
    val sel = _selectedElement.value
    val target = effectTargetForSelection(sel)
    val selectedGlobalEffect = (sel as? SelectedTrackElement.Effect)?.let { effectSelection ->
      _timeline.value.effectClips.find { it.id == effectSelection.clipId && it.targetClipId == null }
    }
    if (sel !is SelectedTrackElement.None && target == null && selectedGlobalEffect == null) {
      throw IllegalArgumentException("Select a visual layer or an untargeted global effect row first")
    }
    recordHistory()
    val startMs = target?.timelineStartMs ?: _currentPositionMs.value
    val durationMs = target?.durationMs ?: TimelineDefaults.DEFAULT_CLIP_DURATION_MS
    val targetClipId = target?.id

    val existing = if (targetClipId != null) {
      // STRICT targeting: an effect row binds to its host by targetClipId only. The old fallback
      // "same window" clause let applying an effect RETARGET an unrelated row (e.g. an effect
      // committed on an overlay that happened to span the same window), silently stripping that
      // overlay's effect. Everywhere else (delete, duplicate, evaluator) rows bind by host id.
      _timeline.value.effectClips.find { it.targetClipId == targetClipId }
    } else {
      (sel as? SelectedTrackElement.Effect)?.let { effSel ->
        _timeline.value.effectClips.find { it.id == effSel.clipId }
      } ?: _timeline.value.effectClips.find { _currentPositionMs.value >= it.timelineStartMs && _currentPositionMs.value < it.timelineStartMs + it.durationMs }
    }

    val effect = if (existing != null) {
      existing.copy(
        effectType = effectType,
        intensity = intensity,
        customName = customName.ifBlank { effectType.displayName },
        timelineStartMs = startMs,
        durationMs = durationMs,
        targetClipId = targetClipId
      )
    } else {
      EffectClip(
        effectType = effectType,
        timelineStartMs = startMs,
        durationMs = durationMs,
        intensity = intensity,
        customName = customName.ifBlank { effectType.displayName },
        targetClipId = targetClipId
      )
    }

    val list = _timeline.value.effectClips.filter { it.id != effect.id }.toMutableList()
    list.add(effect)
    _timeline.value = _timeline.value.copy(effectClips = list.sortedBy { it.timelineStartMs })
    selection.select(SelectedTrackElement.Effect(effect.id))
    return effect
  }

  fun removeEffectFromCurrentClip() {
    withStateLock {
      recordHistory()
      val sel = _selectedElement.value
      val target = effectTargetForSelection(sel)
      val targetClipId = target?.id

      // STRICT targeting: remove the rows bound to this host (or the explicitly selected row).
      // The old window-equality and playhead-overlap clauses deleted UNRELATED rows - e.g.
      // "remove effect" while the CTI sat inside any effect row's window erased that row even
      // though it targeted a different clip.
      val toRemove = _timeline.value.effectClips.filter {
        (targetClipId != null && it.targetClipId == targetClipId) ||
        (sel is SelectedTrackElement.Effect && it.id == sel.clipId)
      }

      if (toRemove.isNotEmpty()) {
        val removeIds = toRemove.map { it.id }.toSet()
        val list = _timeline.value.effectClips.filterNot { it.id in removeIds }
        _timeline.value = _timeline.value.copy(effectClips = list)
        if (sel is SelectedTrackElement.Effect && sel.clipId in removeIds) {
          if (targetClipId != null) {
            selection.selectClip(targetClipId)
          } else {
            selection.select(SelectedTrackElement.None)
          }
        }
      }
    }
  }

  fun addEffectClip(effectType: EffectType, targetClipId: String? = null): EffectClip {
    // Named `currentSelection`: a local named `selection` shadowed the TimelineSelection manager
    // property, so the final `selection.select(...)` below failed to resolve (compile break).
    val currentSelection = _selectedElement.value
    // EffectsEngine already resolved the host. Passing it explicitly avoids creating a row against
    // the currently selected/main clip and then repairing targetClipId in a second mutation.
    val target = if (targetClipId != null) {
      com.example.engine.effects.master.EffectLayerTarget.fromTimeline(_timeline.value, targetClipId)
        ?: error("Effect target $targetClipId is no longer on the timeline")
    } else {
      // Preserve the original addEffectClip contract for an empty selection: if the playhead is
      // outside every video clip, create a global row rather than inventing a first-clip target.
      // EffectsEngine and the panel pass an explicit host id for targeted commits.
      effectTargetForSelection(currentSelection, fallbackToFirstVideo = false)
    }
    val selectedGlobalEffect = (currentSelection as? SelectedTrackElement.Effect)?.let { effectSelection ->
      _timeline.value.effectClips.find { it.id == effectSelection.clipId && it.targetClipId == null }
    }
    if (targetClipId == null && currentSelection !is SelectedTrackElement.None &&
      target == null && selectedGlobalEffect == null
    ) {
      throw IllegalArgumentException("Select a visual layer or an untargeted global effect row first")
    }
    recordHistory()
    val nextTrack = com.example.engine.timeline.TimelineTrackManager.allocateEffectTrackIndex(_timeline.value)
    val startMs = target?.timelineStartMs ?: _currentPositionMs.value
    val durationMs = target?.durationMs ?: TimelineDefaults.DEFAULT_CLIP_DURATION_MS
    val newEffect = EffectClip(
      effectType = effectType,
      timelineStartMs = startMs,
      durationMs = durationMs,
      intensity = 0.8f,
      customName = effectType.displayName,
      targetClipId = target?.id,
      trackIndex = nextTrack
    )
    val list = _timeline.value.effectClips.toMutableList()
    list.add(newEffect)
    _timeline.value = _timeline.value.copy(effectClips = list.sortedBy { it.timelineStartMs })
    selection.select(SelectedTrackElement.Effect(newEffect.id))
    return newEffect
  }

  fun updateEffectIntensity(effectId: String, intensity: Float) {
    withStateLock {
      val list = _timeline.value.effectClips.map {
        if (it.id == effectId) it.copy(intensity = intensity.coerceIn(0f, 1f)) else it
      }
      _timeline.value = _timeline.value.copy(effectClips = list)
    }
  }

  fun updateEffectClip(updated: EffectClip) {
    withStateLock {
      val list = _timeline.value.effectClips.map {
        if (it.id == updated.id) updated else it
      }
      _timeline.value = _timeline.value.copy(effectClips = list)
    }
  }

  fun deleteEffectClip(effectId: String) {
    withStateLock {
      recordHistory()
      val list = _timeline.value.effectClips.filter { it.id != effectId }
      _timeline.value = _timeline.value.copy(effectClips = list)
      if ((_selectedElement.value as? SelectedTrackElement.Effect)?.clipId == effectId) {
        selection.select(SelectedTrackElement.None)
      }
    }
  }

  fun addEffectKeyframe(effectId: String, keyframe: ClipKeyframe? = null) {
    withStateLock {
      recordHistory()
      val list = _timeline.value.effectClips.map {
        if (it.id == effectId) {
          val relTime = (_currentPositionMs.value - it.timelineStartMs).coerceIn(0L, it.durationMs)
          val kf = keyframe ?: ClipKeyframe(timeMs = relTime, effectParam = it.intensity)
          val existing = it.keyframes.filter { k -> k.timeMs != kf.timeMs }.toMutableList()
          existing.add(kf)
          existing.sortBy { k -> k.timeMs }
          it.copy(keyframes = existing)
        } else it
      }
      _timeline.value = _timeline.value.copy(effectClips = list)
    }
  }

  fun removeEffectKeyframe(effectId: String, keyframeId: String) {
    withStateLock {
      recordHistory()
      val list = _timeline.value.effectClips.map {
        if (it.id == effectId) {
          it.copy(keyframes = it.keyframes.filter { kf -> kf.id != keyframeId })
        } else it
      }
      _timeline.value = _timeline.value.copy(effectClips = list)
    }
  }

  // --- Unified Multi-Layer Management (Z-Index, Lock, Visibility, Reordering) ---

  /** All arrangement and drag actions edit the same persisted, cross-type visual order. */
  fun bringLayerForward(clipId: String): Boolean = withStateLock {
    val pos = layerPositionInBand(clipId) ?: return@withStateLock false
    moveLayerToPosition(clipId, pos + 1)
  }

  fun sendLayerBackward(clipId: String): Boolean = withStateLock {
    val pos = layerPositionInBand(clipId) ?: return@withStateLock false
    moveLayerToPosition(clipId, pos - 1)
  }

  fun bringLayerToFront(clipId: String): Boolean = withStateLock {
    moveLayerToPosition(clipId, com.example.engine.layers.LayerOrdering.visualIds(_timeline.value).lastIndex)
  }

  fun sendLayerToBack(clipId: String): Boolean = moveLayerToPosition(clipId, 0)

  /** Compatibility name: position is now global, 0 = absolute back (not a lane index). */
  fun layerPositionInBand(clipId: String): Int? =
    com.example.engine.layers.LayerOrdering.visualIds(_timeline.value).indexOf(clipId).takeIf { it >= 0 }

  fun bandSize(band: TrackType): Int =
    com.example.engine.layers.LayerOrdering.buildLayers(_timeline.value).count { it.trackType == band }

  fun toggleClipLock(clipId: String) {
    withStateLock {
      recordHistory()
      if (_timeline.value.textClips.any { it.id == clipId }) {
        val list = _timeline.value.textClips.map {
          if (it.id == clipId) it.copy(isLocked = !it.isLocked) else it
        }
        _timeline.value = _timeline.value.copy(textClips = list)
      } else if (_timeline.value.overlayClips.any { it.id == clipId }) {
        val list = _timeline.value.overlayClips.map {
          if (it.id == clipId) it.copy(isLocked = !it.isLocked) else it
        }
        _timeline.value = _timeline.value.copy(overlayClips = list)
      } else if (_timeline.value.stickerClips.any { it.id == clipId }) {
        val list = _timeline.value.stickerClips.map {
          if (it.id == clipId) it.copy(isLocked = !it.isLocked) else it
        }
        _timeline.value = _timeline.value.copy(stickerClips = list)
      } else if (_timeline.value.videoClips.any { it.id == clipId }) {
        val list = _timeline.value.videoClips.map {
          if (it.id == clipId) it.copy(isLocked = !it.isLocked) else it
        }
        _timeline.value = _timeline.value.copy(videoClips = list)
      } else if (_timeline.value.audioClips.any { it.id == clipId }) {
        val list = _timeline.value.audioClips.map {
          if (it.id == clipId) it.copy(isLocked = !it.isLocked) else it
        }
        _timeline.value = _timeline.value.copy(audioClips = list)
      } else if (_timeline.value.shapeClips.any { it.id == clipId }) {
        _timeline.value = _timeline.value.copy(shapeClips = _timeline.value.shapeClips.map {
          if (it.id == clipId) it.copy(isLocked = !it.isLocked) else it
        })
      } else if (_timeline.value.effectClips.any { it.id == clipId }) {
        val list = _timeline.value.effectClips.map {
          if (it.id == clipId) it.copy(isLocked = !it.isLocked) else it
        }
        _timeline.value = _timeline.value.copy(effectClips = list)
      }
    }
  }

  fun toggleClipHide(clipId: String) = withStateLock {
    if (_timeline.value.trackElementFor(clipId) == SelectedTrackElement.None) return@withStateLock
    recordHistory(description = "Toggle Layer Visibility", clipIds = setOf(clipId))
    // recordHistory may have finalized a drag and restored its original implicit order.
    _timeline.value = com.example.engine.timeline.TimelineClipVisibility.toggle(_timeline.value, clipId)
  }

  /** Track type lookup retained for existing tools, not used as a stacking band. */
  fun zBandOf(clipId: String): TrackType? =
    com.example.engine.layers.LayerOrdering.buildLayers(_timeline.value)
      .firstOrNull { it.id == clipId }?.trackType

  /** Resolve a drop against the current snapshot, not a row index from an older composition. */
  fun moveLayerToLayer(clipId: String, targetId: String): Boolean = withStateLock {
    val position = layerPositionInBand(targetId) ?: return@withStateLock false
    moveLayerToPosition(clipId, position)
  }

  fun moveLayerToPosition(clipId: String, targetPosition: Int): Boolean = withStateLock {
    val before = _timeline.value
    val next = com.example.engine.layers.LayerOrdering.move(before, clipId, targetPosition)
    if (next == before) return@withStateLock false
    // A drag records only at gesture end; a toolbar tap records exactly once here.
    if (_layerGestureSnapshot == null) {
      actionManager.recordAction(TimelineActionType.MOVE_CLIP, "Reorder Layers", before, next, setOf(clipId))
    }
    _timeline.value = next
    true
  }

  fun beginLayerReorderGesture() = withStateLock {
    if (_layerGestureSnapshot == null) _layerGestureSnapshot = _timeline.value
  }

  fun endLayerReorderGesture(): Boolean = withStateLock {
    val before = _layerGestureSnapshot ?: return@withStateLock false
    _layerGestureSnapshot = null
    val after = _timeline.value
    val beforeIds = com.example.engine.layers.LayerOrdering.visualIds(before)
    val afterIds = com.example.engine.layers.LayerOrdering.visualIds(after)
    if (beforeIds == afterIds) {
      // Dragging out and back is not an edit. Preserve the exact original order representation,
      // including an old project's empty (implicit) order, without rolling back other fields.
      if (after.visualLayerOrder != before.visualLayerOrder) {
        _timeline.value = after.copy(visualLayerOrder = before.visualLayerOrder)
      }
      return@withStateLock false
    }
    val orderOnlyBefore = after.copy(visualLayerOrder = before.visualLayerOrder)
    actionManager.recordAction(TimelineActionType.MOVE_CLIP, "Reorder Layers", orderOnlyBefore, after,
      afterIds.filterIndexed { index, id -> beforeIds.getOrNull(index) != id }.toSet())
    true
  }

  private var _layerGestureSnapshot: Timeline? = null

  fun isLayerReorderable(clipId: String): Boolean =
    com.example.engine.layers.LayerOrdering.isReorderable(_timeline.value, clipId)

  // --- Transitions ---

  private val _selectedTransitionCutIndex = MutableStateFlow<Int>(0)
  val selectedTransitionCutIndex: StateFlow<Int> = _selectedTransitionCutIndex.asStateFlow()

  fun setSelectedTransitionCutIndex(cutIndex: Int) {
    withStateLock {
      _selectedTransitionCutIndex.value = cutIndex.coerceAtLeast(0)
    }
  }

  fun setTransition(clipIndexBefore: Int, type: TransitionType, durationMs: Long = 500L) {
    withStateLock {
      recordHistory()
      val current = _timeline.value.transitions.toMutableList()
      current.removeAll { it.clipIndexBefore == clipIndexBefore }
      if (type != TransitionType.NONE) {
        val clamped = clampTransitionDuration(clipIndexBefore, durationMs)
        current.add(Transition(clipIndexBefore = clipIndexBefore, type = type, durationMs = clamped))
      }
      _timeline.value = _timeline.value.copy(transitions = current)
      _selectedTransitionCutIndex.value = clipIndexBefore
    }
  }

  fun removeTransition(clipIndexBefore: Int) {
    withStateLock {
      recordHistory()
      val current = _timeline.value.transitions.filter { it.clipIndexBefore != clipIndexBefore }
      _timeline.value = _timeline.value.copy(transitions = current)
    }
  }

  fun clearAllTransitions() {
    withStateLock {
      recordHistory()
      _timeline.value = _timeline.value.copy(transitions = emptyList())
    }
  }

  fun applyTransitionToAllCuts(type: TransitionType, durationMs: Long = 500L) {
    withStateLock {
      val count = _timeline.value.videoClips.size
      if (count <= 1) return
      recordHistory()
      val list = mutableListOf<Transition>()
      if (type != TransitionType.NONE) {
        for (i in 0 until count - 1) {
          val clamped = clampTransitionDuration(i, durationMs)
          list.add(Transition(clipIndexBefore = i, type = type, durationMs = clamped))
        }
      }
      _timeline.value = _timeline.value.copy(transitions = list)
    }
  }

  fun setTransitionDuration(clipIndexBefore: Int, durationMs: Long) {
    withStateLock {
      val existing = _timeline.value.transitions.find { it.clipIndexBefore == clipIndexBefore } ?: return
      val clamped = clampTransitionDuration(clipIndexBefore, durationMs)
      if (existing.durationMs == clamped) return
      recordHistoryCoalesced("transition-duration-$clipIndexBefore")
      val updated = _timeline.value.transitions.map {
        if (it.clipIndexBefore == clipIndexBefore) it.copy(durationMs = clamped) else it
      }
      _timeline.value = _timeline.value.copy(transitions = updated)
    }
  }

  private fun clampTransitionDuration(clipIndexBefore: Int, durationMs: Long): Long {
    val clips = _timeline.value.videoClips
    if (clipIndexBefore < 0 || clipIndexBefore >= clips.size - 1) {
      return durationMs.coerceIn(TransitionDurationLimits.MIN_MS, TransitionDurationLimits.UI_MAX_MS)
    }
    return TransitionDurationLimits.clamp(
      durationMs,
      clips[clipIndexBefore].durationMs,
      clips[clipIndexBefore + 1].durationMs
    )
  }

  fun addTransitionSoundEffect(cutIndex: Int, soundName: String = "Cinematic Whoosh") {
    withStateLock {
      val videoClips = _timeline.value.videoClips
      if (cutIndex < 0 || cutIndex >= videoClips.size - 1) return
      val clipA = videoClips[cutIndex]
      val cutPosMs = clipA.timelineStartMs + clipA.durationMs - 300L
      // Keep the source window consistent with the timeline duration (sourceSpan = duration*speed,
      // the invariant ClipTrimMath / timelineToSourceMs rely on) and give the SFX its own audio
      // lane like every other audio creator, instead of the old durationMs=900 with the 3000ms
      // default sourceEnd and hardcoded lane 0.
      val sfxDurationMs = 900L
      val audioClip = com.example.domain.model.AudioClip(
        id = "sfx_trans_${System.currentTimeMillis()}",
        uri = "asset:///audio/whoosh.mp3",
        title = soundName,
        timelineStartMs = cutPosMs.coerceAtLeast(0L),
        durationMs = sfxDurationMs,
        sourceStartMs = 0L,
        sourceEndMs = sfxDurationMs,
        volume = 0.9f,
        fadeInMs = 100L,
        fadeOutMs = 200L,
        trackIndex = com.example.engine.timeline.TimelineTrackManager.allocateAudioTrackIndex(_timeline.value)
      )
      recordHistory()
      val currentAudio = _timeline.value.audioClips.toMutableList()
      currentAudio.add(audioClip)
      _timeline.value = _timeline.value.copy(audioClips = currentAudio)
    }
  }

  // --- Keyframe Animation System ---

  fun selectKeyframe(keyframeId: String, addToSelection: Boolean = false) {
    withStateLock {
      if (addToSelection) {
        val current = _selectedKeyframeIds.value
        _selectedKeyframeIds.value = if (keyframeId in current) current - keyframeId else current + keyframeId
      } else {
        _selectedKeyframeIds.value = setOf(keyframeId)
      }
    }
  }

  fun toggleKeyframeSelection(keyframeId: String) {
    withStateLock {
      selectKeyframe(keyframeId, addToSelection = true)
    }
  }

  fun clearKeyframeSelection() {
    withStateLock {
      _selectedKeyframeIds.value = emptySet()
    }
  }

  fun selectAllKeyframesInSelectedClip() {
    withStateLock {
      val keyframes = getSelectedClipKeyframes()?.second ?: emptyList()
      _selectedKeyframeIds.value = keyframes.map { it.id }.toSet()
    }
  }

  fun getSelectedClipKeyframes(): Pair<String, List<ClipKeyframe>>? {
    val selected = _selectedElement.value
    return when (selected) {
      is SelectedTrackElement.Video -> {
        val clip = _timeline.value.videoClips.find { it.id == selected.clipId }
        clip?.let { it.id to it.keyframes }
      }
      is SelectedTrackElement.Overlay -> {
        val clip = _timeline.value.overlayClips.find { it.id == selected.clipId }
        clip?.let { it.id to it.keyframes }
      }
      is SelectedTrackElement.Audio -> {
        val clip = _timeline.value.audioClips.find { it.id == selected.clipId }
        clip?.let { it.id to it.keyframes }
      }
      is SelectedTrackElement.Effect -> {
        val clip = _timeline.value.effectClips.find { it.id == selected.clipId }
        clip?.let { it.id to it.keyframes }
      }
      is SelectedTrackElement.Sticker -> {
        val clip = _timeline.value.stickerClips.find { it.id == selected.clipId }
        clip?.let { it.id to it.keyframes }
      }
      is SelectedTrackElement.Text -> {
        val clip = _timeline.value.textClips.find { it.id == selected.clipId }
        clip?.let { it.id to it.keyframes }
      }
      else -> null
    }
  }

  fun getKeyframeAtPlayhead(toleranceMs: Long = 150L): ClipKeyframe? {
    val selected = _selectedElement.value
    val (clipStartMs, keyframes) = when (selected) {
      is SelectedTrackElement.Video -> {
        val c = _timeline.value.videoClips.find { it.id == selected.clipId } ?: return null
        c.timelineStartMs to c.keyframes
      }
      is SelectedTrackElement.Overlay -> {
        val c = _timeline.value.overlayClips.find { it.id == selected.clipId } ?: return null
        c.timelineStartMs to c.keyframes
      }
      is SelectedTrackElement.Audio -> {
        val c = _timeline.value.audioClips.find { it.id == selected.clipId } ?: return null
        c.timelineStartMs to c.keyframes
      }
      is SelectedTrackElement.Effect -> {
        val c = _timeline.value.effectClips.find { it.id == selected.clipId } ?: return null
        c.timelineStartMs to c.keyframes
      }
      is SelectedTrackElement.Sticker -> {
        val c = _timeline.value.stickerClips.find { it.id == selected.clipId } ?: return null
        c.timelineStartMs to c.keyframes
      }
      is SelectedTrackElement.Text -> {
        val c = _timeline.value.textClips.find { it.id == selected.clipId } ?: return null
        c.timelineStartMs to c.keyframes
      }
      else -> return null
    }

    val relTime = _currentPositionMs.value - clipStartMs
    return keyframes.find { kotlin.math.abs(it.timeMs - relTime) <= toleranceMs }
  }

  fun addKeyframeToSelectedClip(customKeyframe: ClipKeyframe? = null) {
    withStateLock {
      val selected = _selectedElement.value
      when (selected) {
        is SelectedTrackElement.Video -> {
          recordHistory()
          var newlyAddedId: String? = null
          val list = _timeline.value.videoClips.map { clip ->
            if (clip.id == selected.clipId) {
              val relTime = (_currentPositionMs.value - clip.timelineStartMs).coerceIn(0L, clip.durationMs)
              val existing = clip.keyframes.filterNot { kotlin.math.abs(it.timeMs - relTime) < 50L }
              val interp = KeyframeInterpolator.interpolateRaw(clip, relTime)
              val newKf = customKeyframe?.copy(timeMs = relTime) ?: ClipKeyframe(
                timeMs = relTime,
                posX = interp.posX,
                posY = interp.posY,
                scaleX = interp.scaleX,
                scaleY = interp.scaleY,
                rotation = interp.rotation,
                opacity = interp.opacity,
                volume = interp.volume,
                blur = interp.blur,
                brightness = interp.brightness,
                contrast = interp.contrast,
                saturation = interp.saturation,
                effectParam = interp.effectParam
              )
              newlyAddedId = newKf.id
              clip.copy(keyframes = (existing + newKf).sortedBy { it.timeMs })
            } else clip
          }
          _timeline.value = _timeline.value.copy(videoClips = list)
          newlyAddedId?.let { selectKeyframe(it) }
        }
        is SelectedTrackElement.Overlay -> {
          recordHistory()
          var newlyAddedId: String? = null
          val list = _timeline.value.overlayClips.map { clip ->
            if (clip.id == selected.clipId) {
              val relTime = (_currentPositionMs.value - clip.timelineStartMs).coerceIn(0L, clip.durationMs)
              val existing = clip.keyframes.filterNot { kotlin.math.abs(it.timeMs - relTime) < 50L }
              val interp = KeyframeInterpolator.interpolateRaw(clip, relTime)
              val newKf = customKeyframe?.copy(timeMs = relTime) ?: ClipKeyframe(
                timeMs = relTime,
                posX = interp.posX,
                posY = interp.posY,
                scaleX = interp.scaleX,
                scaleY = interp.scaleY,
                rotation = interp.rotation,
                opacity = interp.opacity,
                volume = interp.volume,
                blur = interp.blur,
                brightness = interp.brightness,
                contrast = interp.contrast,
                saturation = interp.saturation,
                effectParam = interp.effectParam
              )
              newlyAddedId = newKf.id
              clip.copy(keyframes = (existing + newKf).sortedBy { it.timeMs })
            } else clip
          }
          _timeline.value = _timeline.value.copy(overlayClips = list)
          newlyAddedId?.let { selectKeyframe(it) }
        }
        is SelectedTrackElement.Audio -> {
          recordHistory()
          var newlyAddedId: String? = null
          val list = _timeline.value.audioClips.map { clip ->
            if (clip.id == selected.clipId) {
              val relTime = (_currentPositionMs.value - clip.timelineStartMs).coerceIn(0L, clip.durationMs)
              val existing = clip.keyframes.filterNot { kotlin.math.abs(it.timeMs - relTime) < 50L }
              val currentVol = KeyframeInterpolator.interpolateVolume(clip.keyframes, relTime, clip.volume)
              val newKf = customKeyframe?.copy(timeMs = relTime) ?: ClipKeyframe(
                timeMs = relTime,
                volume = currentVol
              )
              newlyAddedId = newKf.id
              clip.copy(keyframes = (existing + newKf).sortedBy { it.timeMs })
            } else clip
          }
          _timeline.value = _timeline.value.copy(audioClips = list)
          newlyAddedId?.let { selectKeyframe(it) }
        }
        is SelectedTrackElement.Effect -> {
          recordHistory()
          var newlyAddedId: String? = null
          val list = _timeline.value.effectClips.map { clip ->
            if (clip.id == selected.clipId) {
              val relTime = (_currentPositionMs.value - clip.timelineStartMs).coerceIn(0L, clip.durationMs)
              val existing = clip.keyframes.filterNot { kotlin.math.abs(it.timeMs - relTime) < 50L }
              val currentIntensity = KeyframeInterpolator.interpolateEffectIntensity(clip, relTime)
              val newKf = customKeyframe?.copy(timeMs = relTime) ?: ClipKeyframe(
                timeMs = relTime,
                effectParam = currentIntensity
              )
              newlyAddedId = newKf.id
              clip.copy(keyframes = (existing + newKf).sortedBy { it.timeMs })
            } else clip
          }
          _timeline.value = _timeline.value.copy(effectClips = list)
          newlyAddedId?.let { selectKeyframe(it) }
        }
        is SelectedTrackElement.Sticker -> {
          recordHistory()
          var newlyAddedId: String? = null
          val list = _timeline.value.stickerClips.map { clip ->
            if (clip.id == selected.clipId) {
              val relTime = (_currentPositionMs.value - clip.timelineStartMs).coerceIn(0L, clip.durationMs)
              val existing = clip.keyframes.filterNot { kotlin.math.abs(it.timeMs - relTime) < 50L }
              val interp = KeyframeInterpolator.interpolateRaw(clip, relTime)
              val newKf = customKeyframe?.copy(timeMs = relTime) ?: ClipKeyframe(
                timeMs = relTime,
                posX = interp.posX,
                posY = interp.posY,
                scaleX = interp.scaleX,
                scaleY = interp.scaleY,
                rotation = interp.rotation,
                opacity = interp.opacity
              )
              newlyAddedId = newKf.id
              clip.copy(keyframes = (existing + newKf).sortedBy { it.timeMs })
            } else clip
          }
          _timeline.value = _timeline.value.copy(stickerClips = list)
          newlyAddedId?.let { selectKeyframe(it) }
        }
        is SelectedTrackElement.Text -> {
          recordHistory()
          var newlyAddedId: String? = null
          val list = _timeline.value.textClips.map { clip ->
            if (clip.id == selected.clipId) {
              val relTime = (_currentPositionMs.value - clip.timelineStartMs).coerceIn(0L, clip.durationMs)
              val existing = clip.keyframes.filterNot { kotlin.math.abs(it.timeMs - relTime) < 50L }
              val interp = KeyframeInterpolator.interpolateRaw(clip, relTime)
              val newKf = customKeyframe?.copy(timeMs = relTime) ?: ClipKeyframe(
                timeMs = relTime,
                posX = interp.posX,
                posY = interp.posY,
                scaleX = interp.scaleX,
                scaleY = interp.scaleY,
                rotation = interp.rotation,
                opacity = interp.opacity
              )
              newlyAddedId = newKf.id
              clip.copy(keyframes = (existing + newKf).sortedBy { it.timeMs })
            } else clip
          }
          _timeline.value = _timeline.value.copy(textClips = list)
          newlyAddedId?.let { selectKeyframe(it) }
        }
        else -> {}
      }
    }
  }

  /**
   * TL-14 helper: the (timeline start, keyframes) of the clip the keyframe tools currently
   * target, or null when the selection is not a keyframe-capable element or the clip is gone.
   */
  private fun selectedKeyframeTarget(selected: SelectedTrackElement): Pair<Long, List<ClipKeyframe>>? {
    val tl = _timeline.value
    return when (selected) {
      is SelectedTrackElement.Video -> tl.videoClips.firstOrNull { it.id == selected.clipId }?.let { it.timelineStartMs to it.keyframes }
      is SelectedTrackElement.Overlay -> tl.overlayClips.firstOrNull { it.id == selected.clipId }?.let { it.timelineStartMs to it.keyframes }
      is SelectedTrackElement.Audio -> tl.audioClips.firstOrNull { it.id == selected.clipId }?.let { it.timelineStartMs to it.keyframes }
      is SelectedTrackElement.Effect -> tl.effectClips.firstOrNull { it.id == selected.clipId }?.let { it.timelineStartMs to it.keyframes }
      is SelectedTrackElement.Sticker -> tl.stickerClips.firstOrNull { it.id == selected.clipId }?.let { it.timelineStartMs to it.keyframes }
      is SelectedTrackElement.Text -> tl.textClips.firstOrNull { it.id == selected.clipId }?.let { it.timelineStartMs to it.keyframes }
      else -> null
    }
  }

  /** True when the pending keyframe delete (selected keyframe ids, else the playhead window) removes at least one keyframe. */
  private fun selectedKeyframeDeleteWouldRemove(selected: SelectedTrackElement, selectedIds: Set<String>): Boolean {
    val (clipStartMs, keyframes) = selectedKeyframeTarget(selected) ?: return false
    return if (selectedIds.isNotEmpty()) {
      keyframes.any { it.id in selectedIds }
    } else {
      val relTime = _currentPositionMs.value - clipStartMs
      keyframes.any { kotlin.math.abs(it.timeMs - relTime) < 200L }
    }
  }

  fun deleteSelectedKeyframes() {
    withStateLock {
      val selectedIds = _selectedKeyframeIds.value
      val selected = _selectedElement.value
      // TL-14: history is recorded only after the selection is validated and the delete is
      // known to remove at least one keyframe, so an empty tap can no longer push a no-op
      // undo entry that pollutes undoActionTitle.
      if (selectedKeyframeDeleteWouldRemove(selected, selectedIds)) {
        recordHistory(
          TimelineActionType.KEYFRAME_EDIT,
          TimelineActionType.KEYFRAME_EDIT.displayName,
          setOfNotNull(selected.clipIdOrNull)
        )
      }

      when (selected) {
        is SelectedTrackElement.Video -> {
          val list = _timeline.value.videoClips.map { clip ->
            if (clip.id == selected.clipId) {
              val updated = if (selectedIds.isNotEmpty()) {
                clip.keyframes.filterNot { it.id in selectedIds }
              } else {
                val relTime = _currentPositionMs.value - clip.timelineStartMs
                clip.keyframes.filterNot { kotlin.math.abs(it.timeMs - relTime) < 200L }
              }
              clip.copy(keyframes = updated)
            } else clip
          }
          _timeline.value = _timeline.value.copy(videoClips = list)
        }
        is SelectedTrackElement.Overlay -> {
          val list = _timeline.value.overlayClips.map { clip ->
            if (clip.id == selected.clipId) {
              val updated = if (selectedIds.isNotEmpty()) {
                clip.keyframes.filterNot { it.id in selectedIds }
              } else {
                val relTime = _currentPositionMs.value - clip.timelineStartMs
                clip.keyframes.filterNot { kotlin.math.abs(it.timeMs - relTime) < 200L }
              }
              clip.copy(keyframes = updated)
            } else clip
          }
          _timeline.value = _timeline.value.copy(overlayClips = list)
        }
        is SelectedTrackElement.Audio -> {
          val list = _timeline.value.audioClips.map { clip ->
            if (clip.id == selected.clipId) {
              val updated = if (selectedIds.isNotEmpty()) {
                clip.keyframes.filterNot { it.id in selectedIds }
              } else {
                val relTime = _currentPositionMs.value - clip.timelineStartMs
                clip.keyframes.filterNot { kotlin.math.abs(it.timeMs - relTime) < 200L }
              }
              clip.copy(keyframes = updated)
            } else clip
          }
          _timeline.value = _timeline.value.copy(audioClips = list)
        }
        is SelectedTrackElement.Effect -> {
          val list = _timeline.value.effectClips.map { clip ->
            if (clip.id == selected.clipId) {
              val updated = if (selectedIds.isNotEmpty()) {
                clip.keyframes.filterNot { it.id in selectedIds }
              } else {
                val relTime = _currentPositionMs.value - clip.timelineStartMs
                clip.keyframes.filterNot { kotlin.math.abs(it.timeMs - relTime) < 200L }
              }
              clip.copy(keyframes = updated)
            } else clip
          }
          _timeline.value = _timeline.value.copy(effectClips = list)
        }
        is SelectedTrackElement.Sticker -> {
          val list = _timeline.value.stickerClips.map { clip ->
            if (clip.id == selected.clipId) {
              val updated = if (selectedIds.isNotEmpty()) {
                clip.keyframes.filterNot { it.id in selectedIds }
              } else {
                val relTime = _currentPositionMs.value - clip.timelineStartMs
                clip.keyframes.filterNot { kotlin.math.abs(it.timeMs - relTime) < 200L }
              }
              clip.copy(keyframes = updated)
            } else clip
          }
          _timeline.value = _timeline.value.copy(stickerClips = list)
        }
        is SelectedTrackElement.Text -> {
          val list = _timeline.value.textClips.map { clip ->
            if (clip.id == selected.clipId) {
              val updated = if (selectedIds.isNotEmpty()) {
                clip.keyframes.filterNot { it.id in selectedIds }
              } else {
                val relTime = _currentPositionMs.value - clip.timelineStartMs
                clip.keyframes.filterNot { kotlin.math.abs(it.timeMs - relTime) < 200L }
              }
              clip.copy(keyframes = updated)
            } else clip
          }
          _timeline.value = _timeline.value.copy(textClips = list)
        }
        else -> {}
      }
      clearKeyframeSelection()
    }
  }

  fun deleteKeyframeFromSelectedClip() {
    withStateLock {
      deleteSelectedKeyframes()
    }
  }

  fun deleteKeyframe(keyframeId: String) {
    withStateLock {
      _selectedKeyframeIds.value = setOf(keyframeId)
      deleteSelectedKeyframes()
    }
  }

  fun moveKeyframe(keyframeId: String, newTimeMs: Long) {
    withStateLock {
      val selected = _selectedElement.value
      when (selected) {
        is SelectedTrackElement.Video -> {
          val list = _timeline.value.videoClips.map { clip ->
            if (clip.id == selected.clipId) {
              val clampedTime = newTimeMs.coerceIn(0L, clip.durationMs)
              val updated = clip.keyframes.map { kf ->
                if (kf.id == keyframeId) kf.copy(timeMs = clampedTime) else kf
              }.sortedBy { it.timeMs }
              clip.copy(keyframes = updated)
            } else clip
          }
          _timeline.value = _timeline.value.copy(videoClips = list)
        }
        is SelectedTrackElement.Overlay -> {
          val list = _timeline.value.overlayClips.map { clip ->
            if (clip.id == selected.clipId) {
              val clampedTime = newTimeMs.coerceIn(0L, clip.durationMs)
              val updated = clip.keyframes.map { kf ->
                if (kf.id == keyframeId) kf.copy(timeMs = clampedTime) else kf
              }.sortedBy { it.timeMs }
              clip.copy(keyframes = updated)
            } else clip
          }
          _timeline.value = _timeline.value.copy(overlayClips = list)
        }
        is SelectedTrackElement.Audio -> {
          val list = _timeline.value.audioClips.map { clip ->
            if (clip.id == selected.clipId) {
              val clampedTime = newTimeMs.coerceIn(0L, clip.durationMs)
              val updated = clip.keyframes.map { kf ->
                if (kf.id == keyframeId) kf.copy(timeMs = clampedTime) else kf
              }.sortedBy { it.timeMs }
              clip.copy(keyframes = updated)
            } else clip
          }
          _timeline.value = _timeline.value.copy(audioClips = list)
        }
        is SelectedTrackElement.Effect -> {
          val list = _timeline.value.effectClips.map { clip ->
            if (clip.id == selected.clipId) {
              val clampedTime = newTimeMs.coerceIn(0L, clip.durationMs)
              val updated = clip.keyframes.map { kf ->
                if (kf.id == keyframeId) kf.copy(timeMs = clampedTime) else kf
              }.sortedBy { it.timeMs }
              clip.copy(keyframes = updated)
            } else clip
          }
          _timeline.value = _timeline.value.copy(effectClips = list)
        }
        is SelectedTrackElement.Sticker -> {
          val list = _timeline.value.stickerClips.map { clip ->
            if (clip.id == selected.clipId) {
              val clampedTime = newTimeMs.coerceIn(0L, clip.durationMs)
              val updated = clip.keyframes.map { kf ->
                if (kf.id == keyframeId) kf.copy(timeMs = clampedTime) else kf
              }.sortedBy { it.timeMs }
              clip.copy(keyframes = updated)
            } else clip
          }
          _timeline.value = _timeline.value.copy(stickerClips = list)
        }
        is SelectedTrackElement.Text -> {
          val list = _timeline.value.textClips.map { clip ->
            if (clip.id == selected.clipId) {
              val clampedTime = newTimeMs.coerceIn(0L, clip.durationMs)
              val updated = clip.keyframes.map { kf ->
                if (kf.id == keyframeId) kf.copy(timeMs = clampedTime) else kf
              }.sortedBy { it.timeMs }
              clip.copy(keyframes = updated)
            } else clip
          }
          _timeline.value = _timeline.value.copy(textClips = list)
        }
        else -> {}
      }
    }
  }

  /**
   * Records the undo snapshot ONCE at the start of a preview drag gesture; the per-tick updates
   * in [dragKeyframePositionAtPlayhead] stay history-free so a whole drag = one undo step.
   */
  fun beginKeyframePositionDrag() {
    withStateLock {
      recordHistory(TimelineActionType.GENERIC_EDIT, "Keyframe Drag", setOfNotNull(selectedClipIdOrNull()))
    }
  }

  private fun selectedClipIdOrNull(): String? {
    return when (val s = _selectedElement.value) {
      is SelectedTrackElement.Video -> s.clipId
      is SelectedTrackElement.Overlay -> s.clipId
      is SelectedTrackElement.Sticker -> s.clipId
      is SelectedTrackElement.Text -> s.clipId
      else -> null
    }
  }

  /**
   * Direct preview keyframe editing (Advanced Animation > Keyframes): writes the dragged position
   * into the keyframe at the current playhead (replacing it when one is within tolerance, adding
   * a new one when not). Called on every drag tick - deliberately NOT history-recorded; the undo
   * snapshot was taken once by [beginKeyframePositionDrag].
   */
  fun dragKeyframePositionAtPlayhead(posX: Float, posY: Float) {
    withStateLock {
      val selected = _selectedElement.value
      when (selected) {
        is SelectedTrackElement.Video -> {
          val list = _timeline.value.videoClips.map { clip ->
            if (clip.id == selected.clipId) {
              val relTime = (_currentPositionMs.value - clip.timelineStartMs).coerceIn(0L, clip.durationMs)
              val existing = clip.keyframes.find { kotlin.math.abs(it.timeMs - relTime) < 50L }
              val newKf = existing?.copy(posX = posX, posY = posY) ?: run {
                val interp = KeyframeInterpolator.interpolateRaw(clip, relTime)
                ClipKeyframe(
                  timeMs = relTime, posX = posX, posY = posY,
                  scaleX = interp.scaleX, scaleY = interp.scaleY, rotation = interp.rotation,
                  opacity = interp.opacity, volume = interp.volume
                )
              }
              val others = clip.keyframes.filterNot { it.timeMs == newKf.timeMs }
              clip.copy(keyframes = (others + newKf).sortedBy { it.timeMs })
            } else clip
          }
          _timeline.value = _timeline.value.copy(videoClips = list)
        }
        is SelectedTrackElement.Overlay -> {
          val list = _timeline.value.overlayClips.map { clip ->
            if (clip.id == selected.clipId) {
              val relTime = (_currentPositionMs.value - clip.timelineStartMs).coerceIn(0L, clip.durationMs)
              val existing = clip.keyframes.find { kotlin.math.abs(it.timeMs - relTime) < 50L }
              val newKf = existing?.copy(posX = posX, posY = posY) ?: run {
                val interp = KeyframeInterpolator.interpolateRaw(clip, relTime)
                ClipKeyframe(
                  timeMs = relTime, posX = posX, posY = posY,
                  scaleX = interp.scaleX, scaleY = interp.scaleY, rotation = interp.rotation,
                  opacity = interp.opacity
                )
              }
              val others = clip.keyframes.filterNot { it.timeMs == newKf.timeMs }
              clip.copy(keyframes = (others + newKf).sortedBy { it.timeMs })
            } else clip
          }
          _timeline.value = _timeline.value.copy(overlayClips = list)
        }
        is SelectedTrackElement.Sticker -> {
          val list = _timeline.value.stickerClips.map { clip ->
            if (clip.id == selected.clipId) {
              val relTime = (_currentPositionMs.value - clip.timelineStartMs).coerceIn(0L, clip.durationMs)
              val existing = clip.keyframes.find { kotlin.math.abs(it.timeMs - relTime) < 50L }
              val newKf = existing?.copy(posX = posX, posY = posY) ?: run {
                val interp = KeyframeInterpolator.interpolateRaw(clip, relTime)
                ClipKeyframe(
                  timeMs = relTime, posX = posX, posY = posY,
                  scaleX = interp.scaleX, scaleY = interp.scaleY, rotation = interp.rotation,
                  opacity = interp.opacity
                )
              }
              val others = clip.keyframes.filterNot { it.timeMs == newKf.timeMs }
              clip.copy(keyframes = (others + newKf).sortedBy { it.timeMs })
            } else clip
          }
          _timeline.value = _timeline.value.copy(stickerClips = list)
        }
        is SelectedTrackElement.Text -> {
          val list = _timeline.value.textClips.map { clip ->
            if (clip.id == selected.clipId) {
              val relTime = (_currentPositionMs.value - clip.timelineStartMs).coerceIn(0L, clip.durationMs)
              val existing = clip.keyframes.find { kotlin.math.abs(it.timeMs - relTime) < 50L }
              val newKf = existing?.copy(posX = posX, posY = posY) ?: run {
                val interp = KeyframeInterpolator.interpolateRaw(clip, relTime)
                ClipKeyframe(
                  timeMs = relTime, posX = posX, posY = posY,
                  scaleX = interp.scaleX, scaleY = interp.scaleY, rotation = interp.rotation,
                  opacity = interp.opacity
                )
              }
              val others = clip.keyframes.filterNot { it.timeMs == newKf.timeMs }
              clip.copy(keyframes = (others + newKf).sortedBy { it.timeMs })
            } else clip
          }
          _timeline.value = _timeline.value.copy(textClips = list)
        }
        else -> {}
      }
    }
  }

  /**
   * Base object position at the playhead for direct preview keyframe editing: the keyframe at
   * the playhead when one exists, otherwise the currently interpolated transform position.
   * Mirrors exactly what [dragKeyframePositionAtPlayhead] writes, so preview drags are 1:1.
   */
  fun getSelectedClipPositionAtPlayhead(): Pair<Float, Float>? {
    val selected = _selectedElement.value
    val posMs = _currentPositionMs.value
    return when (selected) {
      is SelectedTrackElement.Video -> {
        val clip = _timeline.value.videoClips.find { it.id == selected.clipId } ?: return null
        val rel = (posMs - clip.timelineStartMs).coerceIn(0L, clip.durationMs)
        clip.keyframes.find { kotlin.math.abs(it.timeMs - rel) < 50L }?.let { it.posX to it.posY }
          ?: KeyframeInterpolator.interpolateRaw(clip, rel).let { it.posX to it.posY }
      }
      is SelectedTrackElement.Overlay -> {
        val clip = _timeline.value.overlayClips.find { it.id == selected.clipId } ?: return null
        val rel = (posMs - clip.timelineStartMs).coerceIn(0L, clip.durationMs)
        clip.keyframes.find { kotlin.math.abs(it.timeMs - rel) < 50L }?.let { it.posX to it.posY }
          ?: KeyframeInterpolator.interpolateRaw(clip, rel).let { it.posX to it.posY }
      }
      is SelectedTrackElement.Sticker -> {
        val clip = _timeline.value.stickerClips.find { it.id == selected.clipId } ?: return null
        val rel = (posMs - clip.timelineStartMs).coerceIn(0L, clip.durationMs)
        clip.keyframes.find { kotlin.math.abs(it.timeMs - rel) < 50L }?.let { it.posX to it.posY }
          ?: KeyframeInterpolator.interpolateRaw(clip, rel).let { it.posX to it.posY }
      }
      is SelectedTrackElement.Text -> {
        val clip = _timeline.value.textClips.find { it.id == selected.clipId } ?: return null
        val rel = (posMs - clip.timelineStartMs).coerceIn(0L, clip.durationMs)
        clip.keyframes.find { kotlin.math.abs(it.timeMs - rel) < 50L }?.let { it.posX to it.posY }
          ?: KeyframeInterpolator.interpolateRaw(clip, rel).let { it.posX to it.posY }
      }
      else -> null
    }
  }

  /**
   * Motion Path settings: rescales the time axis of the selected clip's path keyframes so the
   * whole drawn path spans [newSpanMs] (total movement time after the Duration/Speed settings).
   * Keyframe positions are preserved exactly; only their times change, so the drawn shape and
   * the renderer output stay identical while travel speed follows the sliders.
   */
  fun rescalePathKeyframes(clipId: String, newSpanMs: Long) {
    withStateLock {
      val span = newSpanMs.coerceIn(100L, 600000L)
      fun rescale(keyframes: List<ClipKeyframe>, durationMs: Long): List<ClipKeyframe> {
        if (keyframes.size < 2) return keyframes
        val sorted = keyframes.sortedBy { it.timeMs }
        val oldSpan = (sorted.last().timeMs - sorted.first().timeMs).coerceAtLeast(1L)
        val clampedSpan = span.coerceAtMost(durationMs)
        return sorted.map { kf ->
          kf.copy(timeMs = (kf.timeMs * clampedSpan / oldSpan).coerceIn(0L, durationMs))
        }
      }
      val t = _timeline.value
      val newVideos = t.videoClips.map { if (it.id == clipId) it.copy(keyframes = rescale(it.keyframes, it.durationMs)) else it }
      val newOverlays = t.overlayClips.map { if (it.id == clipId) it.copy(keyframes = rescale(it.keyframes, it.durationMs)) else it }
      val newTexts = t.textClips.map { if (it.id == clipId) it.copy(keyframes = rescale(it.keyframes, it.durationMs)) else it }
      val newStickers = t.stickerClips.map { if (it.id == clipId) it.copy(keyframes = rescale(it.keyframes, it.durationMs)) else it }
      _timeline.value = t.copy(videoClips = newVideos, overlayClips = newOverlays, textClips = newTexts, stickerClips = newStickers)
    }
  }

  /**
   * Motion Path "Clear Path": removes the path keyframes from the given clip (by id, usable from
   * the panel without changing the timeline selection). Positions on the clip return to rest.
   */
  fun clearPathKeyframes(clipId: String) {
    withStateLock {
      recordHistory()
      val t = _timeline.value
      _timeline.value = t.copy(
        videoClips = t.videoClips.map { if (it.id == clipId) it.copy(keyframes = emptyList()) else it },
        overlayClips = t.overlayClips.map { if (it.id == clipId) it.copy(keyframes = emptyList()) else it },
        textClips = t.textClips.map { if (it.id == clipId) it.copy(keyframes = emptyList()) else it },
        stickerClips = t.stickerClips.map { if (it.id == clipId) it.copy(keyframes = emptyList()) else it }
      )
    }
  }

  /** Assigns the clip's real 3D animation (Advanced Animation > 3D Animations). */
  fun setClip3DAnimation(clipId: String, anim: Clip3DAnimation) {
    withStateLock {
      recordHistory()
      val t = _timeline.value
      _timeline.value = t.copy(
        videoClips = t.videoClips.map { if (it.id == clipId) it.copy(anim3d = anim) else it },
        overlayClips = t.overlayClips.map { if (it.id == clipId) it.copy(anim3d = anim) else it },
        textClips = t.textClips.map { if (it.id == clipId) it.copy(anim3d = anim) else it },
        stickerClips = t.stickerClips.map { if (it.id == clipId) it.copy(anim3d = anim) else it }
      )
    }
  }

  /** Reads the clip's current real 3D animation settings. */
  fun getClip3DAnimation(clipId: String): Clip3DAnimation {
    val t = _timeline.value
    return t.videoClips.find { it.id == clipId }?.anim3d
      ?: t.overlayClips.find { it.id == clipId }?.anim3d
      ?: t.textClips.find { it.id == clipId }?.anim3d
      ?: t.stickerClips.find { it.id == clipId }?.anim3d
      ?: Clip3DAnimation()
  }

  fun moveSelectedKeyframes(deltaMs: Long) {
    withStateLock {
      val selectedIds = _selectedKeyframeIds.value
      if (selectedIds.isEmpty()) return
      val selected = _selectedElement.value

      when (selected) {
        is SelectedTrackElement.Video -> {
          val list = _timeline.value.videoClips.map { clip ->
            if (clip.id == selected.clipId) {
              val updated = clip.keyframes.map { kf ->
                if (kf.id in selectedIds) {
                  kf.copy(timeMs = (kf.timeMs + deltaMs).coerceIn(0L, clip.durationMs))
                } else kf
              }.sortedBy { it.timeMs }
              clip.copy(keyframes = updated)
            } else clip
          }
          _timeline.value = _timeline.value.copy(videoClips = list)
        }
        is SelectedTrackElement.Overlay -> {
          val list = _timeline.value.overlayClips.map { clip ->
            if (clip.id == selected.clipId) {
              val updated = clip.keyframes.map { kf ->
                if (kf.id in selectedIds) {
                  kf.copy(timeMs = (kf.timeMs + deltaMs).coerceIn(0L, clip.durationMs))
                } else kf
              }.sortedBy { it.timeMs }
              clip.copy(keyframes = updated)
            } else clip
          }
          _timeline.value = _timeline.value.copy(overlayClips = list)
        }
        is SelectedTrackElement.Audio -> {
          val list = _timeline.value.audioClips.map { clip ->
            if (clip.id == selected.clipId) {
              val updated = clip.keyframes.map { kf ->
                if (kf.id in selectedIds) {
                  kf.copy(timeMs = (kf.timeMs + deltaMs).coerceIn(0L, clip.durationMs))
                } else kf
              }.sortedBy { it.timeMs }
              clip.copy(keyframes = updated)
            } else clip
          }
          _timeline.value = _timeline.value.copy(audioClips = list)
        }
        is SelectedTrackElement.Effect -> {
          val list = _timeline.value.effectClips.map { clip ->
            if (clip.id == selected.clipId) {
              val updated = clip.keyframes.map { kf ->
                if (kf.id in selectedIds) {
                  kf.copy(timeMs = (kf.timeMs + deltaMs).coerceIn(0L, clip.durationMs))
                } else kf
              }.sortedBy { it.timeMs }
              clip.copy(keyframes = updated)
            } else clip
          }
          _timeline.value = _timeline.value.copy(effectClips = list)
        }
        is SelectedTrackElement.Sticker -> {
          val list = _timeline.value.stickerClips.map { clip ->
            if (clip.id == selected.clipId) {
              val updated = clip.keyframes.map { kf ->
                if (kf.id in selectedIds) {
                  kf.copy(timeMs = (kf.timeMs + deltaMs).coerceIn(0L, clip.durationMs))
                } else kf
              }.sortedBy { it.timeMs }
              clip.copy(keyframes = updated)
            } else clip
          }
          _timeline.value = _timeline.value.copy(stickerClips = list)
        }
        is SelectedTrackElement.Text -> {
          val list = _timeline.value.textClips.map { clip ->
            if (clip.id == selected.clipId) {
              val updated = clip.keyframes.map { kf ->
                if (kf.id in selectedIds) {
                  kf.copy(timeMs = (kf.timeMs + deltaMs).coerceIn(0L, clip.durationMs))
                } else kf
              }.sortedBy { it.timeMs }
              clip.copy(keyframes = updated)
            } else clip
          }
          _timeline.value = _timeline.value.copy(textClips = list)
        }
        else -> {}
      }
    }
  }

  fun updateKeyframe(keyframeId: String, transform: (ClipKeyframe) -> ClipKeyframe) {
    withStateLock {
      val selected = _selectedElement.value
      when (selected) {
        is SelectedTrackElement.Video -> {
          val list = _timeline.value.videoClips.map { clip ->
            if (clip.id == selected.clipId) {
              val updated = clip.keyframes.map { kf ->
                if (kf.id == keyframeId) transform(kf) else kf
              }
              clip.copy(keyframes = updated)
            } else clip
          }
          _timeline.value = _timeline.value.copy(videoClips = list)
        }
        is SelectedTrackElement.Overlay -> {
          val list = _timeline.value.overlayClips.map { clip ->
            if (clip.id == selected.clipId) {
              val updated = clip.keyframes.map { kf ->
                if (kf.id == keyframeId) transform(kf) else kf
              }
              clip.copy(keyframes = updated)
            } else clip
          }
          _timeline.value = _timeline.value.copy(overlayClips = list)
        }
        is SelectedTrackElement.Audio -> {
          val list = _timeline.value.audioClips.map { clip ->
            if (clip.id == selected.clipId) {
              val updated = clip.keyframes.map { kf ->
                if (kf.id == keyframeId) transform(kf) else kf
              }
              clip.copy(keyframes = updated)
            } else clip
          }
          _timeline.value = _timeline.value.copy(audioClips = list)
        }
        is SelectedTrackElement.Effect -> {
          val list = _timeline.value.effectClips.map { clip ->
            if (clip.id == selected.clipId) {
              val updated = clip.keyframes.map { kf ->
                if (kf.id == keyframeId) transform(kf) else kf
              }
              clip.copy(keyframes = updated)
            } else clip
          }
          _timeline.value = _timeline.value.copy(effectClips = list)
        }
        is SelectedTrackElement.Sticker -> {
          val list = _timeline.value.stickerClips.map { clip ->
            if (clip.id == selected.clipId) {
              val updated = clip.keyframes.map { kf ->
                if (kf.id == keyframeId) transform(kf) else kf
              }
              clip.copy(keyframes = updated)
            } else clip
          }
          _timeline.value = _timeline.value.copy(stickerClips = list)
        }
        is SelectedTrackElement.Text -> {
          val list = _timeline.value.textClips.map { clip ->
            if (clip.id == selected.clipId) {
              val updated = clip.keyframes.map { kf ->
                if (kf.id == keyframeId) transform(kf) else kf
              }
              clip.copy(keyframes = updated)
            } else clip
          }
          _timeline.value = _timeline.value.copy(textClips = list)
        }
        else -> {}
      }
    }
  }

  fun copySelectedKeyframes() {
    withStateLock {
      val keyframes = getSelectedClipKeyframes()?.second ?: return
      val selectedIds = _selectedKeyframeIds.value
      val toCopy = if (selectedIds.isNotEmpty()) {
        keyframes.filter { it.id in selectedIds }
      } else {
        getKeyframeAtPlayhead()?.let { listOf(it) } ?: emptyList()
      }
      if (toCopy.isNotEmpty()) {
        keyframeClipboard = toCopy
      }
    }
  }

  fun pasteKeyframes(targetTimeMs: Long? = null) {
    withStateLock {
      if (keyframeClipboard.isEmpty()) return
      val selected = _selectedElement.value ?: return
      val minTime = keyframeClipboard.minOf { it.timeMs }

      val clipStart = when (selected) {
        is SelectedTrackElement.Video -> _timeline.value.videoClips.find { it.id == selected.clipId }?.timelineStartMs ?: 0L
        is SelectedTrackElement.Overlay -> _timeline.value.overlayClips.find { it.id == selected.clipId }?.timelineStartMs ?: 0L
        is SelectedTrackElement.Audio -> _timeline.value.audioClips.find { it.id == selected.clipId }?.timelineStartMs ?: 0L
        is SelectedTrackElement.Sticker -> _timeline.value.stickerClips.find { it.id == selected.clipId }?.timelineStartMs ?: 0L
        else -> 0L
      }

      val basePasteTime = targetTimeMs ?: (_currentPositionMs.value - clipStart).coerceAtLeast(0L)
      val pastedKeyframes = keyframeClipboard.map { kf ->
        val offset = kf.timeMs - minTime
        kf.copy(
          id = java.util.UUID.randomUUID().toString(),
          timeMs = basePasteTime + offset
        )
      }

      recordHistory()
      when (selected) {
        is SelectedTrackElement.Video -> {
          val list = _timeline.value.videoClips.map { clip ->
            if (clip.id == selected.clipId) {
              val updated = (clip.keyframes + pastedKeyframes.map { it.copy(timeMs = it.timeMs.coerceIn(0L, clip.durationMs)) }).sortedBy { it.timeMs }
              clip.copy(keyframes = updated)
            } else clip
          }
          _timeline.value = _timeline.value.copy(videoClips = list)
        }
        is SelectedTrackElement.Overlay -> {
          val list = _timeline.value.overlayClips.map { clip ->
            if (clip.id == selected.clipId) {
              val updated = (clip.keyframes + pastedKeyframes.map { it.copy(timeMs = it.timeMs.coerceIn(0L, clip.durationMs)) }).sortedBy { it.timeMs }
              clip.copy(keyframes = updated)
            } else clip
          }
          _timeline.value = _timeline.value.copy(overlayClips = list)
        }
        is SelectedTrackElement.Audio -> {
          val list = _timeline.value.audioClips.map { clip ->
            if (clip.id == selected.clipId) {
              val updated = (clip.keyframes + pastedKeyframes.map { it.copy(timeMs = it.timeMs.coerceIn(0L, clip.durationMs)) }).sortedBy { it.timeMs }
              clip.copy(keyframes = updated)
            } else clip
          }
          _timeline.value = _timeline.value.copy(audioClips = list)
        }
        is SelectedTrackElement.Sticker -> {
          val list = _timeline.value.stickerClips.map { clip ->
            if (clip.id == selected.clipId) {
              val updated = (clip.keyframes + pastedKeyframes.map { it.copy(timeMs = it.timeMs.coerceIn(0L, clip.durationMs)) }).sortedBy { it.timeMs }
              clip.copy(keyframes = updated)
            } else clip
          }
          _timeline.value = _timeline.value.copy(stickerClips = list)
        }
        else -> {}
      }
      _selectedKeyframeIds.value = pastedKeyframes.map { it.id }.toSet()
    }
  }

  fun duplicateSelectedKeyframes(offsetMs: Long = 300L) {
    withStateLock {
      val keyframes = getSelectedClipKeyframes()?.second ?: return
      val selectedIds = _selectedKeyframeIds.value
      val toDuplicate = if (selectedIds.isNotEmpty()) {
        keyframes.filter { it.id in selectedIds }
      } else {
        getKeyframeAtPlayhead()?.let { listOf(it) } ?: emptyList()
      }
      if (toDuplicate.isEmpty()) return

      val duplicated = toDuplicate.map { kf ->
        kf.copy(
          id = java.util.UUID.randomUUID().toString(),
          timeMs = kf.timeMs + offsetMs
        )
      }

      recordHistory()
      val selected = _selectedElement.value
      when (selected) {
        is SelectedTrackElement.Video -> {
          val list = _timeline.value.videoClips.map { clip ->
            if (clip.id == selected.clipId) {
              val updated = (clip.keyframes + duplicated.map { it.copy(timeMs = it.timeMs.coerceIn(0L, clip.durationMs)) }).sortedBy { it.timeMs }
              clip.copy(keyframes = updated)
            } else clip
          }
          _timeline.value = _timeline.value.copy(videoClips = list)
        }
        is SelectedTrackElement.Overlay -> {
          val list = _timeline.value.overlayClips.map { clip ->
            if (clip.id == selected.clipId) {
              val updated = (clip.keyframes + duplicated.map { it.copy(timeMs = it.timeMs.coerceIn(0L, clip.durationMs)) }).sortedBy { it.timeMs }
              clip.copy(keyframes = updated)
            } else clip
          }
          _timeline.value = _timeline.value.copy(overlayClips = list)
        }
        is SelectedTrackElement.Audio -> {
          val list = _timeline.value.audioClips.map { clip ->
            if (clip.id == selected.clipId) {
              val updated = (clip.keyframes + duplicated.map { it.copy(timeMs = it.timeMs.coerceIn(0L, clip.durationMs)) }).sortedBy { it.timeMs }
              clip.copy(keyframes = updated)
            } else clip
          }
          _timeline.value = _timeline.value.copy(audioClips = list)
        }
        is SelectedTrackElement.Sticker -> {
          val list = _timeline.value.stickerClips.map { clip ->
            if (clip.id == selected.clipId) {
              val updated = (clip.keyframes + duplicated.map { it.copy(timeMs = it.timeMs.coerceIn(0L, clip.durationMs)) }).sortedBy { it.timeMs }
              clip.copy(keyframes = updated)
            } else clip
          }
          _timeline.value = _timeline.value.copy(stickerClips = list)
        }
        else -> {}
      }
      _selectedKeyframeIds.value = duplicated.map { it.id }.toSet()
    }
  }

  fun jumpToPreviousKeyframe() {
    withStateLock {
      val keyframesPair = getSelectedClipKeyframes() ?: return
      val keyframes = keyframesPair.second.sortedBy { it.timeMs }
      if (keyframes.isEmpty()) return

      val selected = _selectedElement.value
      val clipStart = when (selected) {
        is SelectedTrackElement.Video -> _timeline.value.videoClips.find { it.id == selected.clipId }?.timelineStartMs ?: 0L
        is SelectedTrackElement.Overlay -> _timeline.value.overlayClips.find { it.id == selected.clipId }?.timelineStartMs ?: 0L
        is SelectedTrackElement.Audio -> _timeline.value.audioClips.find { it.id == selected.clipId }?.timelineStartMs ?: 0L
        is SelectedTrackElement.Sticker -> _timeline.value.stickerClips.find { it.id == selected.clipId }?.timelineStartMs ?: 0L
        else -> 0L
      }

      val currentRelTime = _currentPositionMs.value - clipStart
      val prev = keyframes.lastOrNull { it.timeMs < currentRelTime - 50L } ?: keyframes.first()
      setPosition(clipStart + prev.timeMs)
      selectKeyframe(prev.id)
    }
  }

  fun jumpToNextKeyframe() {
    withStateLock {
      val keyframesPair = getSelectedClipKeyframes() ?: return
      val keyframes = keyframesPair.second.sortedBy { it.timeMs }
      if (keyframes.isEmpty()) return

      val selected = _selectedElement.value
      val clipStart = when (selected) {
        is SelectedTrackElement.Video -> _timeline.value.videoClips.find { it.id == selected.clipId }?.timelineStartMs ?: 0L
        is SelectedTrackElement.Overlay -> _timeline.value.overlayClips.find { it.id == selected.clipId }?.timelineStartMs ?: 0L
        is SelectedTrackElement.Audio -> _timeline.value.audioClips.find { it.id == selected.clipId }?.timelineStartMs ?: 0L
        is SelectedTrackElement.Sticker -> _timeline.value.stickerClips.find { it.id == selected.clipId }?.timelineStartMs ?: 0L
        else -> 0L
      }

      val currentRelTime = _currentPositionMs.value - clipStart
      val next = keyframes.firstOrNull { it.timeMs > currentRelTime + 50L } ?: keyframes.last()
      setPosition(clipStart + next.timeMs)
      selectKeyframe(next.id)
    }
  }

  fun clearAllKeyframesInSelectedClip() {
    withStateLock {
      val selected = _selectedElement.value ?: return
      recordHistory()
      when (selected) {
        is SelectedTrackElement.Video -> {
          val list = _timeline.value.videoClips.map { clip ->
            if (clip.id == selected.clipId) clip.copy(keyframes = emptyList()) else clip
          }
          _timeline.value = _timeline.value.copy(videoClips = list)
        }
        is SelectedTrackElement.Overlay -> {
          val list = _timeline.value.overlayClips.map { clip ->
            if (clip.id == selected.clipId) clip.copy(keyframes = emptyList()) else clip
          }
          _timeline.value = _timeline.value.copy(overlayClips = list)
        }
        is SelectedTrackElement.Audio -> {
          val list = _timeline.value.audioClips.map { clip ->
            if (clip.id == selected.clipId) clip.copy(keyframes = emptyList()) else clip
          }
          _timeline.value = _timeline.value.copy(audioClips = list)
        }
        is SelectedTrackElement.Effect -> {
          val list = _timeline.value.effectClips.map { clip ->
            if (clip.id == selected.clipId) clip.copy(keyframes = emptyList()) else clip
          }
          _timeline.value = _timeline.value.copy(effectClips = list)
        }
        is SelectedTrackElement.Sticker -> {
          val list = _timeline.value.stickerClips.map { clip ->
            if (clip.id == selected.clipId) clip.copy(keyframes = emptyList()) else clip
          }
          _timeline.value = _timeline.value.copy(stickerClips = list)
        }
        is SelectedTrackElement.Text -> {
          val list = _timeline.value.textClips.map { clip ->
            if (clip.id == selected.clipId) clip.copy(keyframes = emptyList()) else clip
          }
          _timeline.value = _timeline.value.copy(textClips = list)
        }
        else -> {}
      }
      clearKeyframeSelection()
    }
  }

  fun applyMotionPresetToSelectedClip(
    scaleStart: Float = 1f,
    scaleEnd: Float = 1f,
    posXStart: Float = 0f,
    posXEnd: Float = 0f,
    posYStart: Float = 0f,
    posYEnd: Float = 0f,
    rotationStart: Float = 0f,
    rotationEnd: Float = 0f,
    opacityStart: Float = 1f,
    opacityEnd: Float = 1f,
    interpolation: KeyframeInterpolation = KeyframeInterpolation.EASE_IN_OUT
  ) {
    val selected = _selectedElement.value ?: return
    recordHistory()
    when (selected) {
      is SelectedTrackElement.Video -> {
        val list = _timeline.value.videoClips.map { clip ->
          if (clip.id == selected.clipId) {
            val kfStart = ClipKeyframe(
              timeMs = 0L,
              scaleX = scaleStart,
              scaleY = scaleStart,
              posX = posXStart,
              posY = posYStart,
              rotation = rotationStart,
              opacity = opacityStart,
              interpolation = interpolation
            )
            val kfEnd = ClipKeyframe(
              timeMs = clip.durationMs,
              scaleX = scaleEnd,
              scaleY = scaleEnd,
              posX = posXEnd,
              posY = posYEnd,
              rotation = rotationEnd,
              opacity = opacityEnd,
              interpolation = interpolation
            )
            clip.copy(keyframes = listOf(kfStart, kfEnd))
          } else clip
        }
        _timeline.value = _timeline.value.copy(videoClips = list)
      }
      is SelectedTrackElement.Overlay -> {
        val list = _timeline.value.overlayClips.map { clip ->
          if (clip.id == selected.clipId) {
            val kfStart = ClipKeyframe(
              timeMs = 0L,
              scaleX = scaleStart,
              scaleY = scaleStart,
              posX = posXStart,
              posY = posYStart,
              rotation = rotationStart,
              opacity = opacityStart,
              interpolation = interpolation
            )
            val kfEnd = ClipKeyframe(
              timeMs = clip.durationMs,
              scaleX = scaleEnd,
              scaleY = scaleEnd,
              posX = posXEnd,
              posY = posYEnd,
              rotation = rotationEnd,
              opacity = opacityEnd,
              interpolation = interpolation
            )
            clip.copy(keyframes = listOf(kfStart, kfEnd))
          } else clip
        }
        _timeline.value = _timeline.value.copy(overlayClips = list)
      }
      is SelectedTrackElement.Sticker -> {
        val list = _timeline.value.stickerClips.map { clip ->
          if (clip.id == selected.clipId) {
            val kfStart = ClipKeyframe(
              timeMs = 0L,
              scaleX = scaleStart,
              scaleY = scaleStart,
              posX = posXStart,
              posY = posYStart,
              rotation = rotationStart,
              opacity = opacityStart,
              interpolation = interpolation
            )
            val kfEnd = ClipKeyframe(
              timeMs = clip.durationMs,
              scaleX = scaleEnd,
              scaleY = scaleEnd,
              posX = posXEnd,
              posY = posYEnd,
              rotation = rotationEnd,
              opacity = opacityEnd,
              interpolation = interpolation
            )
            clip.copy(keyframes = listOf(kfStart, kfEnd))
          } else clip
        }
        _timeline.value = _timeline.value.copy(stickerClips = list)
      }
      is SelectedTrackElement.Text -> {
        val list = _timeline.value.textClips.map { clip ->
          if (clip.id == selected.clipId) {
            val kfStart = ClipKeyframe(
              timeMs = 0L,
              scaleX = scaleStart,
              scaleY = scaleStart,
              posX = posXStart,
              posY = posYStart,
              rotation = rotationStart,
              opacity = opacityStart,
              interpolation = interpolation
            )
            val kfEnd = ClipKeyframe(
              timeMs = clip.durationMs,
              scaleX = scaleEnd,
              scaleY = scaleEnd,
              posX = posXEnd,
              posY = posYEnd,
              rotation = rotationEnd,
              opacity = opacityEnd,
              interpolation = interpolation
            )
            clip.copy(keyframes = listOf(kfStart, kfEnd))
          } else clip
        }
        _timeline.value = _timeline.value.copy(textClips = list)
      }
      else -> {}
    }
  }

  fun setAspectRatio(ratio: AspectRatio) = withStateLock {
    if (_timeline.value.aspectRatio != ratio) {
      recordHistory()
      _timeline.value = _timeline.value.copy(aspectRatio = ratio)
    }
  }

  fun setCanvasBackgroundColor(color: Long) = withStateLock {
    if (_timeline.value.canvasBackgroundColor != color) {
      recordHistory()
      _timeline.value = _timeline.value.copy(canvasBackgroundColor = color)
    }
  }

  fun seekTo(posMs: Long) = setPosition(posMs)

  // ==========================================
  // AUDIO VOLUME ENVELOPE & KEYFRAMING HELPERS
  // ==========================================

  /**
   * Explicitly extracts audio from a video/overlay clip into a dedicated audio track.
   * Mutes or disables audio on the source video so sound is not duplicated.
   */
  fun extractAudioFromClip(clipId: String): String? {
    val clip = _timeline.value.videoClips.find { it.id == clipId }
      ?: _timeline.value.overlayClips.find { it.id == clipId }
      ?: return null
    if (!clip.isVideo || !clip.hasAudio) return null

    recordHistory()
    val audioId = "audio_extracted_${UUID.randomUUID().toString().take(8)}"
    val neededSourceMs = (clip.durationMs * clip.speed.coerceAtLeast(ClipTrimMath.MIN_SPEED)).toLong()
    val sourceEnd = if (clip.sourceEndMs > clip.sourceStartMs) {
      maxOf(clip.sourceEndMs, clip.sourceStartMs + neededSourceMs)
    } else {
      clip.sourceStartMs + neededSourceMs
    }
    val extractedAudioClip = com.example.domain.model.AudioClip(
      id = audioId,
      uri = clip.uri,
      title = "Extracted Audio (${clip.name})",
      timelineStartMs = clip.timelineStartMs,
      durationMs = clip.durationMs,
      sourceStartMs = clip.sourceStartMs,
      sourceEndMs = sourceEnd,
      sourceTotalDurationMs = clip.sourceTotalDurationMs,
      volume = clip.volume,
      // The extracted clip must be AUDIBLE: inheriting the source clip's isMuted made the
      // detach flow produce a silent clip whenever the source was muted (the source clip gets
      // hasAudio=false + isMuted=true below, so muting it again adds nothing).
      isMuted = false,
      speed = clip.speed,
      fadeInMs = 0L,
      fadeOutMs = 0L,
      isReversed = clip.isReversed,
      audioEffects = clip.audioEffects,
      audioEffectTool = clip.audioEffectTool,
      keyframes = clip.keyframes,
      speedCurve = clip.speedCurve,
      trackIndex = com.example.engine.timeline.TimelineTrackManager.allocateAudioTrackIndex(_timeline.value)
    )

    val updatedVideos = _timeline.value.videoClips.map {
      if (it.id == clipId) it.copy(hasAudio = false, isMuted = true) else it
    }
    val updatedOverlays = _timeline.value.overlayClips.map {
      if (it.id == clipId) it.copy(hasAudio = false, isMuted = true) else it
    }
    val currentAudios = _timeline.value.audioClips.toMutableList().apply { add(extractedAudioClip) }
    currentAudios.sortBy { it.timelineStartMs }

    _timeline.value = _timeline.value.copy(
      videoClips = updatedVideos,
      overlayClips = updatedOverlays,
      audioClips = currentAudios
    )
    selection.select(SelectedTrackElement.Audio(audioId))
    return audioId
  }

  /**
   * Ensures at least one audio track exists on the timeline.
   * If none exists, creates a default background audio track matching the timeline duration.
   */
  fun ensureAudioTrackExists(): String {
    return _timeline.value.audioClips.firstOrNull()?.id.orEmpty()
  }

  /**
   * Adds a volume keyframe to the specified audio clip at [relTimeMs] with [volume] (0.0 to 1.5+).
   */
  fun addAudioVolumeKeyframe(clipId: String, relTimeMs: Long, volume: Float) {
    withStateLock {
      recordHistory()
      val list = _timeline.value.audioClips.map { clip ->
        if (clip.id == clipId) {
          val clampedTime = relTimeMs.coerceIn(0L, clip.durationMs)
          val clampedVol = volume.coerceIn(0f, TimelineDefaults.MAX_AUDIO_CLIP_VOLUME)
          val filtered = clip.keyframes.filterNot { kotlin.math.abs(it.timeMs - clampedTime) < 30L }
          val newKf = com.example.domain.model.ClipKeyframe(
            timeMs = clampedTime,
            volume = clampedVol
          )
          clip.copy(keyframes = (filtered + newKf).sortedBy { it.timeMs })
        } else clip
      }
      _timeline.value = _timeline.value.copy(audioClips = list)
    }
  }

  /**
   * Updates time and volume of an existing keyframe on an audio clip.
   */
  fun updateAudioVolumeKeyframe(clipId: String, keyframeId: String, newTimeMs: Long, newVolume: Float) {
    withStateLock {
      // Coalesced history: the envelope editor drags an existing keyframe through many pointer
      // events; without this the move was not undoable and silently swept into the NEXT
      // recorded edit's undo snapshot (add/delete keyframes already record).
      recordHistoryCoalesced("audio_kf:$clipId")
      val list = _timeline.value.audioClips.map { clip ->
        if (clip.id == clipId) {
          val clampedTime = newTimeMs.coerceIn(0L, clip.durationMs)
          val clampedVol = newVolume.coerceIn(0f, TimelineDefaults.MAX_AUDIO_CLIP_VOLUME)
          val updated = clip.keyframes.map { kf ->
            if (kf.id == keyframeId) kf.copy(timeMs = clampedTime, volume = clampedVol) else kf
          }.sortedBy { it.timeMs }
          clip.copy(keyframes = updated)
        } else clip
      }
      _timeline.value = _timeline.value.copy(audioClips = list)
    }
  }

  /**
   * Deletes a volume keyframe from the specified audio clip.
   */
  fun deleteAudioVolumeKeyframe(clipId: String, keyframeId: String) {
    withStateLock {
      recordHistory()
      val list = _timeline.value.audioClips.map { clip ->
        if (clip.id == clipId) {
          clip.copy(keyframes = clip.keyframes.filterNot { it.id == keyframeId })
        } else clip
      }
      _timeline.value = _timeline.value.copy(audioClips = list)
    }
  }

  /**
   * Sets the fade in / fade out durations in milliseconds for the audio clip.
   */
  fun setAudioFade(clipId: String, fadeInMs: Long, fadeOutMs: Long) {
    withStateLock {
      recordHistory()
      val list = _timeline.value.audioClips.map { clip ->
        if (clip.id == clipId) {
          clip.copy(
            fadeInMs = fadeInMs.coerceIn(0L, clip.durationMs / 2),
            fadeOutMs = fadeOutMs.coerceIn(0L, clip.durationMs / 2)
          )
        } else clip
      }
      _timeline.value = _timeline.value.copy(audioClips = list)
    }
  }

  /**
   * Converts or generates explicit volume keyframes for fading audio in and out.
   */
  fun applyAudioFadeKeyframes(clipId: String, fadeInMs: Long = 1000L, fadeOutMs: Long = 1000L) {
    withStateLock {
      recordHistory()
      val list = _timeline.value.audioClips.map { clip ->
        if (clip.id == clipId) {
          val dur = clip.durationMs
          val fIn = fadeInMs.coerceIn(100L, (dur / 2).coerceAtLeast(100L))
          val fOut = fadeOutMs.coerceIn(100L, (dur / 2).coerceAtLeast(100L))

          // Build 4 keyframes: start (0), fade-in peak (clip.volume), fade-out start (clip.volume), end (0)
          val kf0 = com.example.domain.model.ClipKeyframe(timeMs = 0L, volume = 0f)
          val kf1 = com.example.domain.model.ClipKeyframe(timeMs = fIn, volume = clip.volume)
          val kf2 = com.example.domain.model.ClipKeyframe(timeMs = (dur - fOut).coerceAtLeast(fIn + 50L), volume = clip.volume)
          val kf3 = com.example.domain.model.ClipKeyframe(timeMs = dur, volume = 0f)

          clip.copy(
            keyframes = listOf(kf0, kf1, kf2, kf3).sortedBy { it.timeMs },
            fadeInMs = fIn,
            fadeOutMs = fOut
          )
        } else clip
      }
      _timeline.value = _timeline.value.copy(audioClips = list)
    }
  }

  /**
   * Resets all volume keyframes and fades for the audio clip back to default flat volume.
   */
  fun resetAudioVolumeEnvelope(clipId: String) {
    withStateLock {
      recordHistory()
      val list = _timeline.value.audioClips.map { clip ->
        if (clip.id == clipId) {
          clip.copy(keyframes = emptyList(), fadeInMs = 0L, fadeOutMs = 0L)
        } else clip
      }
      _timeline.value = _timeline.value.copy(audioClips = list)
    }
  }

  /**
   * Applies automatic fade-in and fade-out transitions to all audio tracks in the project.
   */
  fun applyAutoFadesToAllAudioClips(fadeInMs: Long = 400L, fadeOutMs: Long = 600L) {
    withStateLock {
      recordHistory()
      val list = _timeline.value.audioClips.map { clip ->
        val maxFade = clip.durationMs / 2
        clip.copy(
          fadeInMs = fadeInMs.coerceIn(0L, maxFade),
          fadeOutMs = fadeOutMs.coerceIn(0L, maxFade)
        )
      }
      _timeline.value = _timeline.value.copy(audioClips = list)
    }
  }

  /**
   * Updates base volume level for an audio clip. The written value is clamped to
   * 0f..[TimelineDefaults.MAX_AUDIO_CLIP_VOLUME] — the same ceiling the audio ops and
   * the keyframe editor use (video/overlay clips allow up to [TimelineDefaults.MAX_CLIP_VOLUME]).
   */
  fun setAudioClipBaseVolume(clipId: String, volume: Float) {
    withStateLock {
      val list = _timeline.value.audioClips.map { clip ->
        if (clip.id == clipId) {
          clip.copy(volume = volume.coerceIn(0f, TimelineDefaults.MAX_AUDIO_CLIP_VOLUME))
        } else clip
      }
      _timeline.value = _timeline.value.copy(audioClips = list)
    }
  }

  /**
   * Updates extracted or generated waveform samples for an audio clip.
   */
  fun updateAudioClipWaveform(clipId: String, waveform: List<Float>) {
    withStateLock {
      val list = _timeline.value.audioClips.map { clip ->
        if (clip.id == clipId) {
          clip.copy(waveformData = waveform)
        } else clip
      }
      _timeline.value = _timeline.value.copy(audioClips = list)
    }
  }

  /**
   * Jumps playhead to the next audio peak / rhythm beat in the timeline.
   * XC-14: candidate selection + waveform lookup + peak search extracted to [TimelineAudioNav];
   * this body keeps only the playhead threshold check and the seek (behavior unchanged).
   */
  fun jumpToNextAudioPeak(): Boolean {
    val currentMs = _currentPositionMs.value
    val selectedId = (_selectedElement.value as? SelectedTrackElement.Audio)?.clipId
    for (clip in TimelineAudioNav.candidatesForward(_timeline.value, selectedId, currentMs)) {
      val targetMs = TimelineAudioNav.nextPeakTargetMs(clip, currentMs) ?: continue
      if (targetMs > currentMs + 20L) {
        seekTo(targetMs)
        return true
      }
    }
    return false
  }

  /**
   * Jumps playhead to the previous audio peak / rhythm beat in the timeline.
   * XC-14: candidate selection + waveform lookup + peak search extracted to [TimelineAudioNav].
   */
  fun jumpToPrevAudioPeak(): Boolean {
    val currentMs = _currentPositionMs.value
    val selectedId = (_selectedElement.value as? SelectedTrackElement.Audio)?.clipId
    for (clip in TimelineAudioNav.candidatesBackward(_timeline.value, selectedId, currentMs)) {
      val targetMs = TimelineAudioNav.prevPeakTargetMs(clip, currentMs) ?: continue
      if (targetMs < currentMs - 20L) {
        seekTo(targetMs)
        return true
      }
    }
    return false
  }

  /**
   * Jumps playhead to the start of the next silence interval in the timeline.
   * XC-14: candidate selection + waveform lookup + silence search extracted to [TimelineAudioNav].
   */
  fun jumpToNextAudioSilence(): Boolean {
    val currentMs = _currentPositionMs.value
    val selectedId = (_selectedElement.value as? SelectedTrackElement.Audio)?.clipId
    for (clip in TimelineAudioNav.candidatesForward(_timeline.value, selectedId, currentMs)) {
      val targetMs = TimelineAudioNav.nextSilenceTargetMs(clip, currentMs) ?: continue
      if (targetMs > currentMs + 20L) {
        seekTo(targetMs)
        return true
      }
    }
    return false
  }

  /**
   * Jumps playhead to the previous silence interval in the timeline.
   * XC-14: candidate selection + waveform lookup + silence search extracted to [TimelineAudioNav].
   */
  fun jumpToPrevAudioSilence(): Boolean {
    val currentMs = _currentPositionMs.value
    val selectedId = (_selectedElement.value as? SelectedTrackElement.Audio)?.clipId
    for (clip in TimelineAudioNav.candidatesBackward(_timeline.value, selectedId, currentMs)) {
      val targetMs = TimelineAudioNav.prevSilenceTargetMs(clip, currentMs) ?: continue
      if (targetMs < currentMs - 20L) {
        seekTo(targetMs)
        return true
      }
    }
    return false
  }

  /**
   * Automatically detects and removes dead air / silence regions from an audio clip,
   * splitting and stitching the active vocal/music portions with clean crossfades.
   */
  fun removeSilenceFromAudioClip(
    clipId: String,
    silenceThreshold: Float = 0.10f,
    minSilenceMs: Long = 250L
  ): Boolean {
    val clip = _timeline.value.audioClips.find { it.id == clipId } ?: return false
    // The persisted samples describe the WHOLE source file, so slicing them into the clip window
    // must divide by the real source length (same rule as TimelineAudioNav.waveformOf). The old
    // code sliced with the trimmed durationMs, which returned the FULL waveform for every trimmed
    // clip and detected "silence" in parts of the file the clip does not even cover.
    val effectiveSpeed = clip.speed.coerceAtLeast(ClipTrimMath.MIN_SPEED)
    val sourceWindowMs = (kotlin.math.abs(clip.sourceEndMs - clip.sourceStartMs).takeIf { it > 0L }
      ?: (clip.durationMs * effectiveSpeed).toLong())
    val waveform = if (clip.waveformData.isNotEmpty()) {
      com.example.engine.audio.AudioWaveformManager.sliceForTrim(
        clip.waveformData,
        clip.sourceStartMs,
        clip.sourceEndMs,
        clip.sourceTotalDurationMs.takeIf { it > 0L } ?: maxOf(sourceWindowMs, clip.durationMs, 1L)
      )
    } else {
      com.example.engine.audio.AudioWaveformManager.getOrGenerateWaveform(clip.id, clip.uri, clip.title, clip.durationMs)
    }

    // Silence regions are measured over the clip's SOURCE window (speed-aware), then mapped back
    // to timeline ms by /speed so the replacement clips keep duration = sourceSpan / speed.
    val silences = com.example.engine.audio.AudioWaveformManager.detectSilenceRegions(
      waveform,
      sourceWindowMs,
      silenceThreshold = silenceThreshold,
      minSilenceDurationMs = (minSilenceMs * effectiveSpeed).toLong().coerceAtLeast(1L)
    )

    if (silences.isEmpty()) return false

    recordHistory()

    // Calculate non-silent segments in source-window coordinates (0..sourceWindowMs)
    val activeSegments = mutableListOf<Pair<Long, Long>>()
    var currentStart = 0L

    for (s in silences) {
      if (s.startMs > currentStart + 100L) {
        activeSegments.add(Pair(currentStart, s.startMs))
      }
      currentStart = s.endMs
    }
    if (currentStart < sourceWindowMs - 100L) {
      activeSegments.add(Pair(currentStart, sourceWindowMs))
    }

    if (activeSegments.isEmpty()) return false

    val newClips = mutableListOf<AudioClip>()
    var runningTimelineStart = clip.timelineStartMs
    // Reversed clips play their source window backwards, so playback order is the DESCENDING
    // window order; every other field below already maps a window offset onto the source.
    val playbackOrder = if (clip.isReversed) activeSegments.reversed() else activeSegments
    val firstSeg = playbackOrder.first()
    val lastSeg = playbackOrder.last()

    for ((segStart, segEnd) in playbackOrder) {
      val segSourceStart = clip.sourceStartMs + segStart
      val segSourceEnd = clip.sourceStartMs + segEnd
      val segDuration = ((segEnd - segStart) / effectiveSpeed).toLong()

      val slicedWf = com.example.engine.audio.AudioWaveformManager.sliceForTrim(
        waveform,
        segStart,
        segEnd,
        sourceWindowMs
      )

      newClips.add(
        clip.copy(
          id = java.util.UUID.randomUUID().toString(),
          timelineStartMs = runningTimelineStart,
          durationMs = segDuration,
          sourceStartMs = segSourceStart,
          sourceEndMs = segSourceEnd,
          waveformData = slicedWf,
          fadeInMs = if (firstSeg.first == segStart) clip.fadeInMs else 20L,
          fadeOutMs = if (lastSeg.first == segStart) clip.fadeOutMs else 20L
        )
      )
      runningTimelineStart += segDuration
    }

    val allAudio = _timeline.value.audioClips.filter { it.id != clipId }.toMutableList()
    allAudio.addAll(newClips)
    allAudio.sortBy { it.timelineStartMs }
    _timeline.value = _timeline.value.copy(audioClips = allAudio)
    if (newClips.isNotEmpty()) {
      selection.select(SelectedTrackElement.Audio(newClips.first().id))
    }
    return true
  }

  // =========================================================================
  // --- UPGRADED MULTI-TRACK, TIMING, BRIDGE & ENGINE INTEGRATION APIS ---
  // =========================================================================

  /**
   * Converts a timeline millisecond timestamp to microseconds.
   */
  fun timeMsToMicros(timeMs: Long): Long = timeMs * 1000L

  /**
   * Converts microseconds to timeline millisecond timestamp.
   */
  fun microsToTimeMs(micros: Long): Long = micros / 1000L

  /**
   * Converts a frame index to microseconds at [fps].
   */
  fun frameToMicros(frame: Long, fps: Int = _timelineFps.value): Long = TimelineFrameMath.frameToMicros(frame, fps)

  /**
   * Converts microseconds to frame index at [fps].
   */
  fun microsToFrame(micros: Long, fps: Int = _timelineFps.value): Long = TimelineFrameMath.microsToFrame(micros, fps)

  /**
   * Returns total timeline duration in frames at [fps].
   */
  fun totalDurationFrames(fps: Int = _timelineFps.value): Long {
    return timeToFrame(_timeline.value.totalDurationMs, fps)
  }

  /**
   * Returns current playhead position in frames at [fps].
   */
  fun currentFrameIndex(fps: Int = _timelineFps.value): Long {
    return timeToFrame(_currentPositionMs.value, fps)
  }

  /**
   * Returns the distinct list of all video track indices present in the timeline.
   * Track 0 is the primary video track, and Track 1..N are overlay/PIP video tracks.
   */
  fun getVideoTrackIndices(): List<Int> = TimelineTrackCommands.videoTrackIndices(_timeline.value)

  /**
   * Returns the distinct list of all audio track indices present in the timeline.
   */
  fun getAudioTrackIndices(): List<Int> = TimelineTrackCommands.audioTrackIndices(_timeline.value)

  /**
   * Returns all video clips on the specified video track lane.
   * [trackIndex] = 0 returns main video clips; [trackIndex] >= 1 returns overlay clips for that lane.
   */
  fun getVideoClipsForTrack(trackIndex: Int): List<VideoClip> {
    return if (trackIndex == 0) {
      _timeline.value.videoClips
    } else {
      _timeline.value.overlayClips.filter { it.trackIndex == trackIndex }
    }
  }

  /**
   * Returns all audio clips on the specified audio track lane.
   */
  fun getAudioClipsForTrack(trackIndex: Int): List<AudioClip> {
    return _timeline.value.audioClips.filter { it.trackIndex == trackIndex }
  }

  /**
   * Returns all text clips on the specified text track lane.
   */
  fun getTextClipsForTrack(trackIndex: Int): List<TextClip> {
    return _timeline.value.textClips.filter { it.trackIndex == trackIndex }
  }

  /**
   * Removes a track (lane) and every clip on it as one undoable step. Returns false for the main
   * video track, unknown ids, or when a clip on the lane is locked.
   */
  fun removeTrack(trackId: String): Boolean = withStateLock {
    val current = _timeline.value
    val (type, lane) = com.example.engine.timeline.TimelineTrackManager.resolveTrack(current, trackId) ?: return false
    if (com.example.engine.timeline.TimelineTrackManager.isTrackLocked(current, type, lane.coerceAtLeast(0))) return false
    val ids = com.example.engine.timeline.TimelineTrackManager.laneClipIds(current, type, lane)
    if (ids.any { current.clipView(it)?.locked == true }) return false
    val updated = com.example.engine.timeline.TimelineTrackManager.removeLane(current, type, lane) ?: return false
    recordHistory(TimelineActionType.TRACK_SETTINGS_EDIT, "Remove Track", ids)
    _timeline.value = updated
    validateSelectionAfterHistoryChange()
    true
  }

  /** Moves a lane one step up (toward higher z-order) or down in its track type's stack. */
  fun moveTrackLane(trackType: TrackType, lane: Int, up: Boolean): Boolean = withStateLock {
    val current = _timeline.value
    val lanes = com.example.engine.timeline.TimelineTrackManager.lanesOf(current, trackType)
    val position = lanes.indexOf(lane)
    if (position < 0) return false
    val neighbour = lanes.getOrNull(if (up) position + 1 else position - 1) ?: return false
    if (com.example.engine.timeline.TimelineTrackManager.isTrackLocked(current, trackType, lane) ||
      com.example.engine.timeline.TimelineTrackManager.isTrackLocked(current, trackType, neighbour)
    ) return false
    val updated = com.example.engine.timeline.TimelineTrackManager.swapLanes(current, trackType, lane, neighbour) ?: return false
    recordHistory(TimelineActionType.TRACK_SETTINGS_EDIT, "Reorder Track")
    _timeline.value = updated
    true
  }

  /** Lock / hide / mute one lane without affecting the other lanes of the same type. */
  fun setLaneFlags(trackType: TrackType, lane: Int, locked: Boolean? = null, hidden: Boolean? = null, muted: Boolean? = null): Boolean =
    withStateLock {
      val current = _timeline.value
      val updated = com.example.engine.timeline.TimelineTrackManager.setLaneFlags(current, trackType, lane, locked, hidden, muted)
      if (updated == current) return false
      recordHistory(TimelineActionType.TRACK_SETTINGS_EDIT, "Track Settings")
      _timeline.value = updated
      true
    }

  /**
   * Dynamically adds a new track appended with a unique UUID and proper incremented order.
   */
  fun addTrack(trackType: TrackType = TrackType.OVERLAY, displayName: String? = null): NleTrack = withStateLock {
    recordHistory(TimelineActionType.TRACK_SETTINGS_EDIT, "Add Track")
    val (updated, newTrack) = com.example.engine.timeline.TimelineTrackManager.addTrack(_timeline.value, trackType, displayName)
    _timeline.value = updated
    newTrack
  }

  /**
   * Adds a video clip to a specific video track lane.
   * Track 0 appends or places it on the main video track; Track > 0 places it on the overlay track.
   */
  fun addVideoClipToTrack(
    trackIndex: Int,
    uri: String,
    name: String,
    startMs: Long = _currentPositionMs.value,
    durationMs: Long = TimelineDefaults.DEFAULT_CLIP_DURATION_MS,
    isVideo: Boolean = true,
    width: Int = TimelineDefaults.DEFAULT_CLIP_WIDTH,
    height: Int = TimelineDefaults.DEFAULT_CLIP_HEIGHT,
    rotationDegrees: Int = 0,
    frameRate: Float = 30f,
    mimeType: String = TimelineDefaults.DEFAULT_VIDEO_MIME,
    hasAudio: Boolean = true
  ): String = withStateLock {
    if (trackIndex == 0) {
      addVideoClip(
        uri = uri,
        name = name,
        durationMs = durationMs,
        isVideo = isVideo,
        width = width,
        height = height,
        rotationDegrees = rotationDegrees,
        frameRate = frameRate,
        mimeType = mimeType,
        hasAudio = hasAudio
      )
    } else {
      recordHistory(TimelineActionType.ADD_CLIP, "Add Clip to Track")
      val overlays = _timeline.value.overlayClips.toMutableList()
      val newClip = VideoClip(
        uri = uri,
        name = name,
        isVideo = isVideo,
        timelineStartMs = startMs,
        durationMs = durationMs,
        sourceStartMs = 0L,
        sourceEndMs = durationMs,
        sourceTotalDurationMs = if (isVideo) durationMs else 0L,
        width = width,
        height = height,
        naturalRotation = rotationDegrees,
        frameRate = frameRate,
        mimeType = mimeType,
        hasAudio = hasAudio,
        trackIndex = trackIndex
      )
      overlays.add(newClip)
      overlays.sortBy { it.timelineStartMs }
      _timeline.value = _timeline.value.copy(overlayClips = overlays)
      selection.select(SelectedTrackElement.Overlay(newClip.id))
      newClip.id
    }
  }

  /**
   * Adds an audio clip to a specific audio track lane.
   */
  fun addAudioClipToTrack(
    trackIndex: Int,
    uri: String,
    title: String,
    startMs: Long = _currentPositionMs.value,
    durationMs: Long = TimelineDefaults.DEFAULT_AUDIO_CLIP_DURATION_MS,
    volume: Float = 1.0f,
    fadeInMs: Long = 0L,
    fadeOutMs: Long = 0L
  ): String = withStateLock {
    recordHistory(TimelineActionType.ADD_CLIP, "Add Audio to Track")
    val audioClips = _timeline.value.audioClips.toMutableList()
    val newClip = AudioClip(
      uri = uri,
      title = title,
      timelineStartMs = startMs,
      durationMs = durationMs,
      sourceStartMs = 0L,
      sourceEndMs = durationMs,
      sourceTotalDurationMs = durationMs,
      volume = volume,
      fadeInMs = fadeInMs,
      fadeOutMs = fadeOutMs,
      trackIndex = trackIndex
    )
    audioClips.add(newClip)
    audioClips.sortBy { it.timelineStartMs }
    _timeline.value = _timeline.value.copy(audioClips = audioClips)
    selection.select(SelectedTrackElement.Audio(newClip.id))
    newClip.id
  }

  /**
   * Moves a clip to a different track lane or track type.
   */
  fun moveClipToTrackLane(clipId: String, targetTrackType: TrackType, targetTrackIndex: Int): Boolean = withStateLock {
    val element = findTrackElementForClip(clipId)
    if (element == SelectedTrackElement.None) return false
    val source = _timeline.value.clipView(clipId) ?: return false
    if (isLaneLocked(_timeline.value, source)) return false
    val wantsOverlay = targetTrackType == TrackType.OVERLAY || targetTrackIndex > 0
    val wantsMain = targetTrackType == TrackType.MAIN_VIDEO || targetTrackIndex == 0
    val isNoOp = when (element) {
      is SelectedTrackElement.Video -> !wantsOverlay
      is SelectedTrackElement.Overlay -> !wantsMain && source.lane == targetTrackIndex.coerceAtLeast(1)
      else -> source.lane == targetTrackIndex.coerceAtLeast(0)
    }
    if (isNoOp) return false
    if (com.example.engine.timeline.TimelineTrackManager.isTrackLocked(_timeline.value, targetTrackType, targetTrackIndex.coerceAtLeast(0))) return false
    recordHistory(TimelineActionType.MOVE_CLIP, "Move Clip to Track Lane", setOf(clipId))

    when (element) {
      is SelectedTrackElement.Video -> {
        if (wantsOverlay) {
          val clip = _timeline.value.videoClips.find { it.id == clipId } ?: return false
          val newVideos = _timeline.value.videoClips.filterNot { it.id == clipId }
          val newOverlays = (_timeline.value.overlayClips + clip.copy(trackIndex = targetTrackIndex.coerceAtLeast(1))).sortedBy { it.timelineStartMs }
          _timeline.value = _timeline.value.copy(videoClips = newVideos, overlayClips = newOverlays)
          selectElement(SelectedTrackElement.Overlay(clipId))
          enforceMainTrackContinuity()
          return true
        }
        return false
      }
      is SelectedTrackElement.Overlay -> {
        val clip = _timeline.value.overlayClips.find { it.id == clipId } ?: return false
        if (targetTrackType == TrackType.MAIN_VIDEO || targetTrackIndex == 0) {
          val newOverlays = _timeline.value.overlayClips.filterNot { it.id == clipId }
          val newVideos = (_timeline.value.videoClips + clip.copy(trackIndex = 0)).sortedBy { it.timelineStartMs }
          _timeline.value = _timeline.value.copy(videoClips = newVideos, overlayClips = newOverlays)
          selectElement(SelectedTrackElement.Video(clipId))
          enforceMainTrackContinuity()
          return true
        } else {
          val updated = _timeline.value.overlayClips.map {
            if (it.id == clipId) it.copy(trackIndex = targetTrackIndex.coerceAtLeast(1)) else it
          }
          _timeline.value = _timeline.value.copy(overlayClips = updated)
          return true
        }
      }
      is SelectedTrackElement.Audio -> {
        val updated = _timeline.value.audioClips.map {
          if (it.id == clipId) it.copy(trackIndex = targetTrackIndex.coerceAtLeast(0)) else it
        }
        _timeline.value = _timeline.value.copy(audioClips = updated)
        return true
      }
      is SelectedTrackElement.Text -> {
        val updated = _timeline.value.textClips.map {
          if (it.id == clipId) it.copy(trackIndex = targetTrackIndex.coerceAtLeast(0)) else it
        }
        _timeline.value = _timeline.value.copy(textClips = updated)
        return true
      }
      is SelectedTrackElement.Sticker -> {
        val updated = _timeline.value.stickerClips.map {
          if (it.id == clipId) it.copy(trackIndex = targetTrackIndex.coerceAtLeast(0)) else it
        }
        _timeline.value = _timeline.value.copy(stickerClips = updated)
        return true
      }
      is SelectedTrackElement.Effect -> {
        val updated = _timeline.value.effectClips.map {
          if (it.id == clipId) it.copy(trackIndex = targetTrackIndex.coerceAtLeast(0)) else it
        }
        _timeline.value = _timeline.value.copy(effectClips = updated)
        return true
      }
      is SelectedTrackElement.Shape -> {
        // TL-02: shapes support layer/lane changes like other clip types (trackBindJson keeps
        // the overlay binding, keyframes and transform travel with the data-class copy).
        val shape = _timeline.value.shapeClips.find { it.id == clipId } ?: return false
        if (shape.isLocked) return false
        val updated = _timeline.value.shapeClips.map {
          if (it.id == clipId) it.copy(trackIndex = targetTrackIndex.coerceAtLeast(0)) else it
        }
        _timeline.value = _timeline.value.copy(shapeClips = updated)
        return true
      }
      else -> return false
    }
  }

  /**
   * TL-11 helper: maps a main-track clip index through a list move (removeAt(from) + add(to)).
   * The moved clip lands on [toIndex]; every index it passes shifts by one in the move direction.
   */
  private fun remapIndexAfterMove(oldIndex: Int, fromIndex: Int, toIndex: Int): Int = when {
    oldIndex == fromIndex -> toIndex
    fromIndex < toIndex && oldIndex in (fromIndex + 1)..toIndex -> oldIndex - 1
    fromIndex > toIndex && oldIndex in toIndex until fromIndex -> oldIndex + 1
    else -> oldIndex
  }

  /**
   * Reorders clips within a specific track lane.
   *
   * TL-11: the whole reorder is validated and computed into [next] BEFORE history is recorded,
   * so an invalid request (index outside the lane, unknown track type) can no longer push an
   * empty undo entry (the old code recorded first and validated per branch afterwards). The
   * MAIN_VIDEO branch also remaps transition cut indices through the move: re-laying-out the
   * lane changes which clip sits at each index, so a transition left un-remapped would follow
   * the wrong clip after the reorder.
   */
  fun reorderTrackClips(trackType: TrackType, trackIndex: Int, fromIndex: Int, toIndex: Int): Boolean = withStateLock {
    if (fromIndex == toIndex) return@withStateLock false
    val current = _timeline.value
    val next: Timeline = when (trackType) {
      TrackType.MAIN_VIDEO -> {
        val clips = current.videoClips.toMutableList()
        if (fromIndex !in clips.indices || toIndex !in clips.indices) return@withStateLock false
        val item = clips.removeAt(fromIndex)
        clips.add(toIndex, item)
        var curStart = 0L
        for (i in clips.indices) {
          clips[i] = clips[i].copy(timelineStartMs = curStart)
          curStart += clips[i].durationMs
        }
        val transitions = current.transitions.map { tr ->
          tr.copy(clipIndexBefore = remapIndexAfterMove(tr.clipIndexBefore, fromIndex, toIndex))
        }
        current.copy(videoClips = clips, transitions = transitions)
      }
      TrackType.TEXT, TrackType.CAPTION -> {
        val trackClips = current.textClips.filter { it.trackIndex == trackIndex }.toMutableList()
        val otherClips = current.textClips.filter { it.trackIndex != trackIndex }
        if (fromIndex !in trackClips.indices || toIndex !in trackClips.indices) return@withStateLock false
        val oldStarts = trackClips.map { it.timelineStartMs }
        val item = trackClips.removeAt(fromIndex)
        trackClips.add(toIndex, item)
        var curStart = oldStarts.minOrNull() ?: 0L
        for (i in trackClips.indices) {
          trackClips[i] = trackClips[i].copy(timelineStartMs = curStart)
          curStart += trackClips[i].durationMs
        }
        current.copy(textClips = (otherClips + trackClips).sortedBy { it.timelineStartMs })
      }
      TrackType.STICKER -> {
        val trackClips = current.stickerClips.filter { it.trackIndex == trackIndex }.toMutableList()
        val otherClips = current.stickerClips.filter { it.trackIndex != trackIndex }
        if (fromIndex !in trackClips.indices || toIndex !in trackClips.indices) return@withStateLock false
        val oldStarts = trackClips.map { it.timelineStartMs }
        val item = trackClips.removeAt(fromIndex)
        trackClips.add(toIndex, item)
        var curStart = oldStarts.minOrNull() ?: 0L
        for (i in trackClips.indices) {
          trackClips[i] = trackClips[i].copy(timelineStartMs = curStart)
          curStart += trackClips[i].durationMs
        }
        current.copy(stickerClips = (otherClips + trackClips).sortedBy { it.timelineStartMs })
      }
      TrackType.EFFECT -> {
        val trackClips = current.effectClips.filter { it.trackIndex == trackIndex }.toMutableList()
        val otherClips = current.effectClips.filter { it.trackIndex != trackIndex }
        if (fromIndex !in trackClips.indices || toIndex !in trackClips.indices) return@withStateLock false
        val oldStarts = trackClips.map { it.timelineStartMs }
        val item = trackClips.removeAt(fromIndex)
        trackClips.add(toIndex, item)
        var curStart = oldStarts.minOrNull() ?: 0L
        for (i in trackClips.indices) {
          trackClips[i] = trackClips[i].copy(timelineStartMs = curStart)
          curStart += trackClips[i].durationMs
        }
        current.copy(effectClips = (otherClips + trackClips).sortedBy { it.timelineStartMs })
      }
      TrackType.AUDIO, TrackType.MUSIC, TrackType.SFX -> {
        val trackClips = current.audioClips.filter { it.trackIndex == trackIndex }.toMutableList()
        val otherClips = current.audioClips.filter { it.trackIndex != trackIndex }
        if (fromIndex !in trackClips.indices || toIndex !in trackClips.indices) return@withStateLock false
        val oldStarts = trackClips.map { it.timelineStartMs }
        val item = trackClips.removeAt(fromIndex)
        trackClips.add(toIndex, item)
        var curStart = oldStarts.minOrNull() ?: 0L
        for (i in trackClips.indices) {
          trackClips[i] = trackClips[i].copy(timelineStartMs = curStart)
          curStart += trackClips[i].durationMs
        }
        current.copy(audioClips = (otherClips + trackClips).sortedBy { it.timelineStartMs })
      }
      TrackType.OVERLAY, TrackType.ADJUSTMENT, TrackType.ELEMENT -> {
        val trackClips = current.overlayClips.filter { it.trackIndex == trackIndex }.toMutableList()
        val otherClips = current.overlayClips.filter { it.trackIndex != trackIndex }
        if (fromIndex !in trackClips.indices || toIndex !in trackClips.indices) return@withStateLock false
        val oldStarts = trackClips.map { it.timelineStartMs }
        val item = trackClips.removeAt(fromIndex)
        trackClips.add(toIndex, item)
        var curStart = oldStarts.minOrNull() ?: 0L
        for (i in trackClips.indices) {
          trackClips[i] = trackClips[i].copy(timelineStartMs = curStart)
          curStart += trackClips[i].durationMs
        }
        current.copy(overlayClips = (otherClips + trackClips).sortedBy { it.timelineStartMs })
      }
      else -> return@withStateLock false
    }
    recordHistory(TimelineActionType.MOVE_CLIP, "Reorder Track Clips", emptySet())
    _timeline.value = next
    true
  }

  fun isTrackChronologicallyOrdered(trackType: TrackType, trackIndex: Int = 0): Boolean {
    val starts = when (trackType) {
      TrackType.MAIN_VIDEO -> _timeline.value.videoClips.map { it.timelineStartMs }
      TrackType.OVERLAY, TrackType.ADJUSTMENT, TrackType.ELEMENT -> _timeline.value.overlayClips.filter { it.trackIndex == trackIndex }.map { it.timelineStartMs }
      TrackType.AUDIO, TrackType.MUSIC, TrackType.SFX -> _timeline.value.audioClips.filter { it.trackIndex == trackIndex }.map { it.timelineStartMs }
      TrackType.TEXT, TrackType.CAPTION -> _timeline.value.textClips.filter { it.trackIndex == trackIndex }.map { it.timelineStartMs }
      TrackType.STICKER -> _timeline.value.stickerClips.map { it.timelineStartMs }
      TrackType.EFFECT -> _timeline.value.effectClips.map { it.timelineStartMs }
      TrackType.SHAPE -> _timeline.value.shapeClips.filter { it.trackIndex == trackIndex }.map { it.timelineStartMs }
    }
    for (i in 0 until starts.size - 1) {
      if (starts[i] > starts[i + 1]) return false
    }
    return true
  }

  /**
   * Splits [clipId] at [splitTimeMs] (timeline time). Source in/out points, speed, reverse,
   * keyframes, audio fades and the following transition are all preserved by [TimelineSplitEngine].
   * Returns the (head, tail) clip ids, or null when nothing was split (missing/locked clip, or the
   * position is not strictly inside the clip). A failed split never creates an undo entry.
   */
  fun splitClipAtTime(clipId: String, splitTimeMs: Long): Pair<String, String>? = withStateLock {
    val current = _timeline.value
    val split = TimelineSplitEngine.splitClipInTimeline(current, clipId, splitTimeMs, lockPredicate(current)) ?: return null
    var working = split.timeline
    val originalVideo = current.videoClips.find { it.id == clipId }
      ?: current.overlayClips.find { it.id == clipId }
    if (originalVideo != null) {
      val linkedAudioIds = current.audioClips
        .filter { audio ->
          audio.id != clipId &&
            audio.timelineStartMs == originalVideo.timelineStartMs &&
            audio.durationMs == originalVideo.durationMs
        }
        .map { it.id }
      for (audioId in linkedAudioIds) {
        val audioSplit = TimelineSplitEngine.splitClipInTimeline(working, audioId, splitTimeMs, lockPredicate(working))
        if (audioSplit != null) working = audioSplit.timeline
      }
    }
    working = CompoundClipOps.applyCompoundSplit(working, split.headId, split.tailId)
    recordHistory(TimelineActionType.SPLIT_CLIP, "Split Clip", setOf(clipId))
    _timeline.value = working
    if (split.tailElement != SelectedTrackElement.None) selectElement(split.tailElement)
    Pair(split.headId, split.tailId)
  }

  // --- Smart editing: beat sync, scene split, auto reframe, speech cleanup, caption words, paste attributes ---

  private val _copiedAttributes = MutableStateFlow<ClipAttributes?>(null)
  val copiedAttributes: StateFlow<ClipAttributes?> = _copiedAttributes.asStateFlow()

  /** Replaces all markers of [type] with markers at [timesMs] (one undo step). */
  fun setMarkers(type: MarkerType, timesMs: List<Long>, label: String = ""): Int = withStateLock {
    val cur = _timeline.value
    val color = when (type) {
      MarkerType.BEAT -> 0xFFE040FB
      MarkerType.SCENE -> 0xFF40C4FF
      else -> 0xFFFFD700
    }
    val fresh = timesMs.distinct().sorted().map { TimelineMarker(timeMs = it, label = label, type = type, color = color) }
    recordHistory(TimelineActionType.BEAT_SYNC, "Markers")
    _timeline.value = cur.copy(markers = cur.markers.filter { it.type != type } + fresh)
    fresh.size
  }

  fun clearMarkers(type: MarkerType) = withStateLock {
    val cur = _timeline.value
    if (cur.markers.none { it.type == type }) return@withStateLock
    recordHistory(TimelineActionType.BEAT_SYNC, "Clear markers")
    _timeline.value = cur.copy(markers = cur.markers.filter { it.type != type })
  }

  /**
   * Splits the main track (and the audio that mirrors it) at every time in [timesMs] as one undo step.
   * Returns the number of cuts actually made.
   */
  fun splitMainTrackAtTimes(timesMs: List<Long>, type: TimelineActionType, description: String): Int = withStateLock {
    val cur = _timeline.value
    val out = TimelineRangeOps.splitMainTrackAt(cur, timesMs, lockPredicate(cur))
    if (out == cur) return@withStateLock 0
    recordHistory(type, description)
    _timeline.value = out
    out.videoClips.size - cur.videoClips.size
  }

  /** Takes [ranges] (timeline ms) out of every unlocked lane and closes the gaps, as one undo step. */
  fun removeTimeRanges(ranges: List<TimelineRangeOps.TimeRange>, type: TimelineActionType, description: String): Boolean = withStateLock {
    val cur = _timeline.value
    val out = TimelineRangeOps.removeRanges(cur, ranges, lockPredicate(cur))
    if (out == cur) return@withStateLock false
    recordHistory(type, description)
    _timeline.value = out
    if (_currentPositionMs.value > out.totalDurationMs) setPosition(out.totalDurationMs)
    true
  }

  /** Cuts every filler word ("um", "uh", ...) found in the word timings of the captions. Returns how many were removed. */
  fun removeFillerWords(includeLike: Boolean = false): Int = withStateLock {
    val cur = _timeline.value
    val fillers = SpeechCleanup.fillerWords(SpeechCleanup.wordsOf(cur.textClips), includeLike)
    if (fillers.isEmpty()) return@withStateLock 0
    // The words leave their captions first, so a half-cut word cannot stay behind on either side of the gap.
    val byClip = fillers.groupBy({ it.clipId }, { it.indexInClip })
    val cleaned = cur.copy(textClips = cur.textClips.mapNotNull { c ->
      val indices = byClip[c.id]?.toSet() ?: return@mapNotNull c
      if (c.isLocked) c else CaptionWordOps.deleteWords(c, indices)
    })
    val out = TimelineRangeOps.removeRanges(cleaned, SpeechCleanup.rangesFor(fillers), lockPredicate(cleaned))
    if (out == cur) return@withStateLock 0
    recordHistory(TimelineActionType.SPEECH_CLEANUP, "Remove filler words")
    _timeline.value = out
    if (_currentPositionMs.value > out.totalDurationMs) setPosition(out.totalDurationMs)
    fillers.size
  }

  /** Shortens every silent gap between spoken words longer than [minGapMs]. Returns how many gaps were shortened. */
  fun removePauses(minGapMs: Long = 700L, keepMs: Long = 250L): Int = withStateLock {
    val words = SpeechCleanup.wordsOf(_timeline.value.textClips)
    val gaps = SpeechCleanup.pauses(words, minGapMs, keepMs)
    if (gaps.isEmpty()) return@withStateLock 0
    if (removeTimeRanges(gaps, TimelineActionType.SPEECH_CLEANUP, "Remove pauses")) gaps.size else 0
  }

  /** Edits, deletes or retimes single words of a caption; deleting the last word removes the caption. */
  fun editCaptionWord(clipId: String, index: Int, newText: String?): Boolean = withStateLock {
    val cur = _timeline.value
    val clip = cur.textClips.firstOrNull { it.id == clipId } ?: return@withStateLock false
    if (isTrackLocked(TrackType.TEXT)) return@withStateLock false
    val updated: TextClip? = if (newText == null) CaptionWordOps.deleteWords(clip, setOf(index)) else CaptionWordOps.editWord(clip, index, newText)
    if (updated == clip) return@withStateLock false
    recordHistory(TimelineActionType.CAPTION_WORD_EDIT, "Edit caption word", setOf(clipId))
    _timeline.value = cur.copy(
      textClips = if (updated == null) cur.textClips.filter { it.id != clipId } else cur.textClips.map { if (it.id == clipId) updated else it }
    )
    true
  }

  fun nudgeCaptionWord(clipId: String, index: Int, startMs: Long, durationMs: Long): Boolean = withStateLock {
    val cur = _timeline.value
    val clip = cur.textClips.firstOrNull { it.id == clipId } ?: return@withStateLock false
    val updated = CaptionWordOps.retimeWord(clip, index, startMs, durationMs)
    if (updated == clip) return@withStateLock false
    recordHistory(TimelineActionType.CAPTION_WORD_EDIT, "Retime caption word", setOf(clipId))
    _timeline.value = cur.copy(textClips = cur.textClips.map { if (it.id == clipId) updated else it })
    true
  }

  /** Writes a planned follow-the-subject move onto a clip as keyframes; user scale/offset are reset to the fill scale. */
  fun applyAutoReframe(clipId: String, keys: List<ReframeKey>): Boolean = withStateLock {
    if (keys.isEmpty()) return@withStateLock false
    val cur = _timeline.value
    val onMain = cur.videoClips.any { it.id == clipId }
    val onOverlay = cur.overlayClips.any { it.id == clipId }
    if (!onMain && !onOverlay) return@withStateLock false
    val frames = keys.map {
      ClipKeyframe(timeMs = it.timeMs, posX = it.posX, posY = it.posY, scaleX = it.scale, scaleY = it.scale)
    }
    fun reframe(c: VideoClip) = if (c.id == clipId && !c.isLocked) c.copy(cropScale = 1f, cropOffsetX = 0f, cropOffsetY = 0f, keyframes = frames) else c
    recordHistory(TimelineActionType.AUTO_REFRAME, "Auto reframe", setOf(clipId))
    _timeline.value = cur.copy(
      videoClips = cur.videoClips.map(::reframe),
      overlayClips = cur.overlayClips.map(::reframe)
    )
    true
  }

  fun copyClipAttributes(clipId: String): Boolean = withStateLock {
    val clip = _timeline.value.videoClips.firstOrNull { it.id == clipId }
      ?: _timeline.value.overlayClips.firstOrNull { it.id == clipId }
      ?: return@withStateLock false
    _copiedAttributes.value = ClipAttributes.from(clip)
    true
  }

  /** Pastes the copied attributes onto [clipIds] (never speed, trim or tracking data); returns how many clips changed. */
  fun pasteClipAttributes(clipIds: Set<String>, groups: Set<AttributeGroup> = AttributeGroup.values().toSet()): Int = withStateLock {
    val attrs = _copiedAttributes.value ?: return@withStateLock 0
    val cur = _timeline.value
    var changed = 0
    fun paste(c: VideoClip): VideoClip {
      if (c.id !in clipIds || c.isLocked) return c
      val out = attrs.applyTo(c, groups)
      if (out != c) changed++
      return out
    }
    val video = cur.videoClips.map(::paste)
    val overlay = cur.overlayClips.map(::paste)
    if (changed == 0) return@withStateLock 0
    recordHistory(TimelineActionType.PASTE_ATTRIBUTES, "Paste attributes", clipIds)
    _timeline.value = cur.copy(videoClips = video, overlayClips = overlay)
    changed
  }

  /**
   * Professional NLE Roll Edit: Adjusts the edit point between two adjacent clips on the same track.
   * The source windows move with the cut so the timeline duration keeps matching the source span.
   */
  fun rollEditClip(clipAId: String, clipBId: String, deltaMs: Long): Boolean = withStateLock {
    if (isTrackLocked(TrackType.MAIN_VIDEO)) return@withStateLock false
    val cur = _timeline.value
    val clipA = cur.videoClips.firstOrNull { it.id == clipAId } ?: return@withStateLock false
    val clipB = cur.videoClips.firstOrNull { it.id == clipBId } ?: return@withStateLock false
    if (clipA.trackIndex != clipB.trackIndex) return@withStateLock false
    // Roll only makes sense for directly adjacent clips sharing the cut point; touching a
    // non-adjacent pair would silently corrupt both clips' timings.
    if (clipA.timelineStartMs + clipA.durationMs != clipB.timelineStartMs) return@withStateLock false
    recordHistory(TimelineActionType.TRIM_RIGHT, "Roll Edit", setOf(clipAId, clipBId))

    val newDurationA = (clipA.durationMs + deltaMs).coerceAtLeast(100L)
    val newDurationB = (clipB.durationMs - (newDurationA - clipA.durationMs)).coerceAtLeast(100L)
    var actualDelta = clipB.durationMs - newDurationB

    // Keep the source windows in sync with the timeline change and inside the available media.
    // "growing" reads the room on the side the cut maps to: for clipA (non-reversed) that is the
    // window END, for clipB (non-reversed) the window START. Speed ramps are compared with the
    // constant-speed integral (duration * speed); the window width change is the same either way.
    fun mediaRoomAtCutSide(clip: VideoClip, growing: Boolean): Long {
      val media = clip.totalMediaDurationMs
      return when {
        !clip.isReversed && growing -> (media - clip.sourceEndMs).coerceAtLeast(0L)
        !clip.isReversed && !growing -> clip.sourceStartMs.coerceAtLeast(0L)
        clip.isReversed && growing -> clip.sourceStartMs.coerceAtLeast(0L)
        else -> (media - clip.sourceEndMs).coerceAtLeast(0L)
      }
    }
    actualDelta = when {
      actualDelta > 0 && clipA.speed > 0f -> {
        // A grows into B's head: A's cut side is its source window end (start when reversed).
        val maxBySource = (mediaRoomAtCutSide(clipA, growing = true) / clipA.speed).toLong()
        minOf(actualDelta, maxBySource)
      }
      actualDelta < 0 && clipB.speed > 0f -> {
        // B grows into A's tail: B's cut side is its source window start (end when reversed).
        val maxBySource = (mediaRoomAtCutSide(clipB, growing = false) / clipB.speed).toLong()
        maxOf(actualDelta, -maxBySource)
      }
      else -> actualDelta
    }
    if (actualDelta == 0L) return@withStateLock false

    val finalDurationA = clipA.durationMs + actualDelta
    val finalDurationB = clipB.durationMs - actualDelta
    val sourceShiftA = (actualDelta * clipA.speed).toLong()
    val sourceShiftB = (actualDelta * clipB.speed).toLong()

    val updatedVideoClips = cur.videoClips.map { clip ->
      when (clip.id) {
        clipAId -> if (clipA.isReversed) {
          clip.copy(durationMs = finalDurationA, sourceStartMs = clip.sourceStartMs - sourceShiftA)
        } else {
          clip.copy(durationMs = finalDurationA, sourceEndMs = clip.sourceEndMs + sourceShiftA)
        }
        clipBId -> if (clipB.isReversed) {
          clip.copy(
            timelineStartMs = clip.timelineStartMs + actualDelta,
            durationMs = finalDurationB,
            sourceEndMs = clip.sourceEndMs - sourceShiftB
          )
        } else {
          clip.copy(
            timelineStartMs = clip.timelineStartMs + actualDelta,
            durationMs = finalDurationB,
            sourceStartMs = clip.sourceStartMs + sourceShiftB
          )
        }
        else -> clip
      }
    }
    _timeline.value = cur.copy(videoClips = updatedVideoClips)
    true
  }

  /**
   * Professional NLE Slip Edit: Shifts the source media range inside a clip without changing timeline
   * position. The whole window translates (start AND end) and is clamped to the available media.
   */
  fun slipEditClip(clipId: String, sourceDeltaMs: Long): Boolean = withStateLock {
    if (isTrackLocked(TrackType.MAIN_VIDEO)) return@withStateLock false
    val cur = _timeline.value
    val clip = cur.videoClips.firstOrNull { it.id == clipId } ?: return@withStateLock false
    if (sourceDeltaMs == 0L) return@withStateLock false
    recordHistory(TimelineActionType.TRIM_LEFT, "Slip Edit", setOf(clipId))

    // Translate the whole source window (a slip must not change the window's width).
    val lo = minOf(clip.sourceStartMs, clip.sourceEndMs)
    val hi = maxOf(clip.sourceStartMs, clip.sourceEndMs)
    val media = clip.totalMediaDurationMs
    // Clamp so the translated window stays inside [0, media] without shrinking it.
    val clampedDelta = when {
      sourceDeltaMs > 0 -> minOf(sourceDeltaMs, (media - hi).coerceAtLeast(0L))
      else -> maxOf(sourceDeltaMs, -lo)
    }
    if (clampedDelta == 0L) return@withStateLock false

    val updatedVideoClips = cur.videoClips.map { c ->
      if (c.id == clipId) {
        c.copy(sourceStartMs = c.sourceStartMs + clampedDelta, sourceEndMs = c.sourceEndMs + clampedDelta)
      } else c
    }
    _timeline.value = cur.copy(videoClips = updatedVideoClips)
    true
  }

  /**
   * Professional NLE Slide Edit: Moves a clip along the timeline while maintaining adjacent timing.
   */
  fun slideEditClip(clipId: String, deltaMs: Long): Boolean = withStateLock {
    if (isTrackLocked(TrackType.MAIN_VIDEO)) return@withStateLock false
    val cur = _timeline.value
    val clip = cur.videoClips.firstOrNull { it.id == clipId } ?: return@withStateLock false
    recordHistory(TimelineActionType.MOVE_CLIP, "Slide Edit", setOf(clipId))

    val newStart = (clip.timelineStartMs + deltaMs).coerceAtLeast(0L)
    val updatedVideoClips = cur.videoClips.map { c ->
      if (c.id == clipId) c.copy(timelineStartMs = newStart) else c
    }
    _timeline.value = cur.copy(videoClips = updatedVideoClips)
    true
  }

  /**
   * Adds a keyframe to a specific clip by ID.
   */
  fun addKeyframeToClip(clipId: String, keyframe: ClipKeyframe): Boolean = withStateLock {
    val element = findTrackElementForClip(clipId)
    if (element == SelectedTrackElement.None) return false
    recordHistory(TimelineActionType.KEYFRAME_EDIT, "Add Keyframe", setOf(clipId))

    when (element) {
      is SelectedTrackElement.Video -> {
        val updated = _timeline.value.videoClips.map { clip ->
          if (clip.id == clipId) {
            val kfs = (clip.keyframes.filterNot { Math.abs(it.timeMs - keyframe.timeMs) < 15L } + keyframe).sortedBy { it.timeMs }
            clip.copy(keyframes = kfs)
          } else clip
        }
        _timeline.value = _timeline.value.copy(videoClips = updated)
        return true
      }
      is SelectedTrackElement.Overlay -> {
        val updated = _timeline.value.overlayClips.map { clip ->
          if (clip.id == clipId) {
            val kfs = (clip.keyframes.filterNot { Math.abs(it.timeMs - keyframe.timeMs) < 15L } + keyframe).sortedBy { it.timeMs }
            clip.copy(keyframes = kfs)
          } else clip
        }
        _timeline.value = _timeline.value.copy(overlayClips = updated)
        return true
      }
      is SelectedTrackElement.Audio -> {
        val updated = _timeline.value.audioClips.map { clip ->
          if (clip.id == clipId) {
            val kfs = (clip.keyframes.filterNot { Math.abs(it.timeMs - keyframe.timeMs) < 15L } + keyframe).sortedBy { it.timeMs }
            clip.copy(keyframes = kfs)
          } else clip
        }
        _timeline.value = _timeline.value.copy(audioClips = updated)
        return true
      }
      is SelectedTrackElement.Sticker -> {
        val updated = _timeline.value.stickerClips.map { clip ->
          if (clip.id == clipId) {
            val kfs = (clip.keyframes.filterNot { Math.abs(it.timeMs - keyframe.timeMs) < 15L } + keyframe).sortedBy { it.timeMs }
            clip.copy(keyframes = kfs)
          } else clip
        }
        _timeline.value = _timeline.value.copy(stickerClips = updated)
        return true
      }
      is SelectedTrackElement.Effect -> {
        val updated = _timeline.value.effectClips.map { clip ->
          if (clip.id == clipId) {
            val kfs = (clip.keyframes.filterNot { Math.abs(it.timeMs - keyframe.timeMs) < 15L } + keyframe).sortedBy { it.timeMs }
            clip.copy(keyframes = kfs)
          } else clip
        }
        _timeline.value = _timeline.value.copy(effectClips = updated)
        return true
      }
      is SelectedTrackElement.Text -> {
        val updated = _timeline.value.textClips.map { clip ->
          if (clip.id == clipId) {
            val kfs = (clip.keyframes.filterNot { Math.abs(it.timeMs - keyframe.timeMs) < 15L } + keyframe).sortedBy { it.timeMs }
            clip.copy(keyframes = kfs)
          } else clip
        }
        _timeline.value = _timeline.value.copy(textClips = updated)
        return true
      }
      else -> return false
    }
  }

  /**
   * Sets or replaces the entire keyframes list on a specific clip.
   */
  fun updateClipKeyframes(clipId: String, keyframes: List<ClipKeyframe>): Boolean = withStateLock {
    val element = findTrackElementForClip(clipId)
    if (element == SelectedTrackElement.None) return false
    recordHistory(TimelineActionType.KEYFRAME_EDIT, "Update Keyframes", setOf(clipId))

    when (element) {
      is SelectedTrackElement.Video -> {
        val updated = _timeline.value.videoClips.map { clip ->
          if (clip.id == clipId) clip.copy(keyframes = keyframes.sortedBy { it.timeMs }) else clip
        }
        _timeline.value = _timeline.value.copy(videoClips = updated)
        return true
      }
      is SelectedTrackElement.Overlay -> {
        val updated = _timeline.value.overlayClips.map { clip ->
          if (clip.id == clipId) clip.copy(keyframes = keyframes.sortedBy { it.timeMs }) else clip
        }
        _timeline.value = _timeline.value.copy(overlayClips = updated)
        return true
      }
      is SelectedTrackElement.Audio -> {
        val updated = _timeline.value.audioClips.map { clip ->
          if (clip.id == clipId) clip.copy(keyframes = keyframes.sortedBy { it.timeMs }) else clip
        }
        _timeline.value = _timeline.value.copy(audioClips = updated)
        return true
      }
      is SelectedTrackElement.Sticker -> {
        val updated = _timeline.value.stickerClips.map { clip ->
          if (clip.id == clipId) clip.copy(keyframes = keyframes.sortedBy { it.timeMs }) else clip
        }
        _timeline.value = _timeline.value.copy(stickerClips = updated)
        return true
      }
      is SelectedTrackElement.Effect -> {
        val updated = _timeline.value.effectClips.map { clip ->
          if (clip.id == clipId) clip.copy(keyframes = keyframes.sortedBy { it.timeMs }) else clip
        }
        _timeline.value = _timeline.value.copy(effectClips = updated)
        return true
      }
      is SelectedTrackElement.Text -> {
        val updated = _timeline.value.textClips.map { clip ->
          if (clip.id == clipId) clip.copy(keyframes = keyframes.sortedBy { it.timeMs }) else clip
        }
        _timeline.value = _timeline.value.copy(textClips = updated)
        return true
      }
      else -> return false
    }
  }

  /**
   * Read-only keyframes of ANY clip by id (video/overlay/text/sticker). The Advanced Animation
   * panel resolves a target even when the engine selection is None (fallback target), so the
   * Motion Path UI must be able to read that target's path without a selection.
   */
  fun getClipKeyframes(clipId: String): List<ClipKeyframe> {
    val t = _timeline.value
    return t.videoClips.find { it.id == clipId }?.keyframes
      ?: t.overlayClips.find { it.id == clipId }?.keyframes
      ?: t.textClips.find { it.id == clipId }?.keyframes
      ?: t.stickerClips.find { it.id == clipId }?.keyframes
      ?: emptyList()
  }

  /** True when the clip carries a motion-tracking binding that drives its pose every frame. */
  fun isClipTracked(clipId: String): Boolean {
    val t = _timeline.value
    return t.videoClips.any { it.id == clipId && it.trackBindJson != null } ||
      t.overlayClips.any { it.id == clipId && it.trackBindJson != null } ||
      t.textClips.any { it.id == clipId && it.trackBindJson != null } ||
      t.stickerClips.any { it.id == clipId && it.trackBindJson != null }
  }

  /**
   * Detaches a motion-tracking binding from the clip. Drawing a manual motion path (or adding
   * manual keyframes) is explicit user intent for manual movement: while a tracking bind is
   * present it would take priority over the keyframes and the drawn path would never play.
   */
  fun detachClipTracking(clipId: String): Boolean = withStateLock {
    var changed = false
    val t = _timeline.value
    val newVideos = t.videoClips.map { if (it.id == clipId && it.trackBindJson != null) { changed = true; it.copy(trackBindJson = null) } else it }
    val newOverlays = t.overlayClips.map { if (it.id == clipId && it.trackBindJson != null) { changed = true; it.copy(trackBindJson = null) } else it }
    val newTexts = t.textClips.map { if (it.id == clipId && it.trackBindJson != null) { changed = true; it.copy(trackBindJson = null) } else it }
    val newStickers = t.stickerClips.map { if (it.id == clipId && it.trackBindJson != null) { changed = true; it.copy(trackBindJson = null) } else it }
    if (changed) {
      recordHistory(TimelineActionType.GENERIC_EDIT, "Detach Motion Tracking", setOf(clipId))
      _timeline.value = t.copy(
        videoClips = newVideos,
        overlayClips = newOverlays,
        textClips = newTexts,
        stickerClips = newStickers,
      )
    }
    changed
  }

  /**
   * Updates transformation parameters (position, scale, rotation, opacity, blendMode) for any clip.
   */
  fun updateClipTransformation(
    clipId: String,
    posX: Float? = null,
    posY: Float? = null,
    scale: Float? = null,
    rotation: Float? = null,
    opacity: Float? = null,
    blendMode: String? = null
  ): Boolean = withStateLock {
    val element = findTrackElementForClip(clipId)
    if (element == SelectedTrackElement.None) return false
    recordHistory(TimelineActionType.GENERIC_EDIT, "Transform Clip", setOf(clipId))

    when (element) {
      is SelectedTrackElement.Video -> {
        val updated = _timeline.value.videoClips.map { clip ->
          if (clip.id == clipId) {
            clip.copy(
              cropOffsetX = posX ?: clip.cropOffsetX,
              cropOffsetY = posY ?: clip.cropOffsetY,
              cropScale = scale ?: clip.cropScale,
              opacity = opacity ?: clip.opacity,
              blendMode = blendMode ?: clip.blendMode
            )
          } else clip
        }
        _timeline.value = _timeline.value.copy(videoClips = updated)
        return true
      }
      is SelectedTrackElement.Overlay -> {
        val updated = _timeline.value.overlayClips.map { clip ->
          if (clip.id == clipId) {
            clip.copy(
              cropOffsetX = posX ?: clip.cropOffsetX,
              cropOffsetY = posY ?: clip.cropOffsetY,
              cropScale = scale ?: clip.cropScale,
              opacity = opacity ?: clip.opacity,
              blendMode = blendMode ?: clip.blendMode
            )
          } else clip
        }
        _timeline.value = _timeline.value.copy(overlayClips = updated)
        return true
      }
      is SelectedTrackElement.Text -> {
        val updated = _timeline.value.textClips.map { clip ->
          if (clip.id == clipId) {
            clip.copy(
              posX = posX ?: clip.posX,
              posY = posY ?: clip.posY,
              scale = scale ?: clip.scale,
              rotation = rotation ?: clip.rotation,
              opacity = opacity ?: clip.opacity
            )
          } else clip
        }
        _timeline.value = _timeline.value.copy(textClips = updated)
        return true
      }
      is SelectedTrackElement.Sticker -> {
        val updated = _timeline.value.stickerClips.map { clip ->
          if (clip.id == clipId) {
            clip.copy(
              posX = posX ?: clip.posX,
              posY = posY ?: clip.posY,
              scale = scale ?: clip.scale,
              rotation = rotation ?: clip.rotation,
              opacity = opacity ?: clip.opacity
            )
          } else clip
        }
        _timeline.value = _timeline.value.copy(stickerClips = updated)
        return true
      }
      else -> return false
    }
  }

  /**
   * Evaluates and returns all active elements at [posMs] across all tracks and layers.
   */
  fun getActiveClipsAt(posMs: Long): TimelineActiveSnapshot =
    TimelineClipQueries.getActiveClipsAt(_timeline.value, posMs, _timelineFps.value)

  fun getActiveClipsAtFrame(frameIndex: Long, fps: Int = _timelineFps.value): TimelineActiveSnapshot =
    getActiveClipsAt(frameToTime(frameIndex, fps))

  fun getVideoTrackCount(): Int = getVideoTrackIndices().size

  fun getAudioTrackCount(): Int = getAudioTrackIndices().size

  fun getTextTrackCount(): Int = TimelineTrackCommands.textTrackCount(_timeline.value)

  fun getClipStartEnd(clipId: String): Pair<Long, Long>? = TimelineClipQueries.getClipStartEnd(_timeline.value, clipId)

  fun getClipDuration(clipId: String): Long? = getClipStartEnd(clipId)?.let { it.second - it.first }

  fun getClipTrimmedRange(clipId: String): ClipTrimmedRange? = TimelineClipQueries.getClipTrimmedRange(_timeline.value, clipId)

  fun getAllTrimmedRanges(): List<ClipTrimmedRange> = buildList {
    _timeline.value.videoClips.forEach { getClipTrimmedRange(it.id)?.let { r -> add(r) } }
    _timeline.value.overlayClips.forEach { getClipTrimmedRange(it.id)?.let { r -> add(r) } }
    _timeline.value.audioClips.forEach { getClipTrimmedRange(it.id)?.let { r -> add(r) } }
  }

  fun getTrackOverlaps(trackType: TrackType, trackIndex: Int = 0): List<ClipOverlapInfo> =
    TimelineClipQueries.getTrackOverlaps(_timeline.value, trackType, trackIndex)

  fun getAllOverlaps(): List<ClipOverlapInfo> = TimelineClipQueries.getAllOverlaps(_timeline.value)

  fun getOverlapsAt(posMs: Long): List<ClipOverlapInfo> =
    TimelineClipQueries.getOverlapsAt(_timeline.value, posMs)

  fun hasOverlapOnTrack(trackType: TrackType, trackIndex: Int, startMs: Long, durationMs: Long, ignoreClipId: String? = null): Boolean =
    TimelineClipQueries.hasOverlapOnTrack(_timeline.value, trackType, trackIndex, startMs, durationMs, ignoreClipId)

  fun resolveOverlapByTrimming(clipAId: String, clipBId: String): Boolean = withStateLock {
    val cur = _timeline.value
    val overlayA = cur.overlayClips.find { it.id == clipAId }
    val overlayB = cur.overlayClips.find { it.id == clipBId }
    if (overlayA != null && overlayB != null && overlayA.trackIndex == overlayB.trackIndex) {
      val earlier = if (overlayA.timelineStartMs <= overlayB.timelineStartMs) overlayA else overlayB
      val later = if (earlier.id == overlayA.id) overlayB else overlayA
      if (earlier.timelineStartMs + earlier.durationMs > later.timelineStartMs) {
        val newDur = (later.timelineStartMs - earlier.timelineStartMs).coerceAtLeast(100L)
        trimClipRight(earlier.id, newDur, snap = false)
        return true
      }
    }
    val audioA = cur.audioClips.find { it.id == clipAId }
    val audioB = cur.audioClips.find { it.id == clipBId }
    if (audioA != null && audioB != null && audioA.trackIndex == audioB.trackIndex) {
      val earlier = if (audioA.timelineStartMs <= audioB.timelineStartMs) audioA else audioB
      val later = if (earlier.id == audioA.id) audioB else audioA
      if (earlier.timelineStartMs + earlier.durationMs > later.timelineStartMs) {
        val newDur = (later.timelineStartMs - earlier.timelineStartMs).coerceAtLeast(100L)
        trimClipRight(earlier.id, newDur, snap = false)
        return true
      }
    }
    return false
  }

  fun resolveOverlapByRipple(clipAId: String, clipBId: String): Boolean = withStateLock {
    val cur = _timeline.value
    val overlayA = cur.overlayClips.find { it.id == clipAId }
    val overlayB = cur.overlayClips.find { it.id == clipBId }
    if (overlayA != null && overlayB != null && overlayA.trackIndex == overlayB.trackIndex) {
      val earlier = if (overlayA.timelineStartMs <= overlayB.timelineStartMs) overlayA else overlayB
      val later = if (earlier.id == overlayA.id) overlayB else overlayA
      val endOfEarlier = earlier.timelineStartMs + earlier.durationMs
      if (endOfEarlier > later.timelineStartMs) {
        val updated = cur.overlayClips.map {
          if (it.id == later.id) it.copy(timelineStartMs = endOfEarlier) else it
        }
        _timeline.value = cur.copy(overlayClips = updated)
        return true
      }
    }
    val audioA = cur.audioClips.find { it.id == clipAId }
    val audioB = cur.audioClips.find { it.id == clipBId }
    if (audioA != null && audioB != null && audioA.trackIndex == audioB.trackIndex) {
      val earlier = if (audioA.timelineStartMs <= audioB.timelineStartMs) audioA else audioB
      val later = if (earlier.id == audioA.id) audioB else audioA
      val endOfEarlier = earlier.timelineStartMs + earlier.durationMs
      if (endOfEarlier > later.timelineStartMs) {
        val updated = cur.audioClips.map {
          if (it.id == later.id) it.copy(timelineStartMs = endOfEarlier) else it
        }
        _timeline.value = cur.copy(audioClips = updated)
        return true
      }
    }
    return false
  }

  fun getTransitionTiming(transitionId: String, posMs: Long = _currentPositionMs.value): TransitionTimingInfo? =
    TimelineClipQueries.getTransitionTiming(_timeline.value, transitionId, posMs)

  fun getTransitionTimingAt(posMs: Long): TransitionTimingInfo? =
    TimelineClipQueries.getTransitionTimingAt(_timeline.value, posMs)

  fun addTransition(transition: Transition) {
    withStateLock {
      setTransition(transition.clipIndexBefore, transition.type, transition.durationMs)
    }
  }

  fun getTransitionForCut(clipIndexBefore: Int): Transition? =
    _timeline.value.transitions.find { it.clipIndexBefore == clipIndexBefore }

  // --- Expression + bone-rig scripts (ClipMotionEngine) ---

  fun getClipMotion(clipId: String): ClipMotionScript? {
    val t = _timeline.value
    t.videoClips.firstOrNull { it.id == clipId }?.let { return it.motion }
    t.overlayClips.firstOrNull { it.id == clipId }?.let { return it.motion }
    t.stickerClips.firstOrNull { it.id == clipId }?.let { return it.motion }
    t.textClips.firstOrNull { it.id == clipId }?.let { return it.motion }
    return null
  }

  /** Applies [transform] to the motion script of any video / overlay / sticker / text clip. One undo step per burst. */
  fun updateClipMotion(clipId: String, transform: (ClipMotionScript) -> ClipMotionScript) {
    withStateLock {
      val t = _timeline.value
      if (getClipMotion(clipId) == null) return
      recordHistoryCoalesced("motion_$clipId")
      _timeline.value = t.copy(
        videoClips = t.videoClips.map { if (it.id == clipId) it.copy(motion = transform(it.motion)) else it },
        overlayClips = t.overlayClips.map { if (it.id == clipId) it.copy(motion = transform(it.motion)) else it },
        stickerClips = t.stickerClips.map { if (it.id == clipId) it.copy(motion = transform(it.motion)) else it },
        textClips = t.textClips.map { if (it.id == clipId) it.copy(motion = transform(it.motion)) else it }
      )
    }
  }

  /** Sets (or clears when blank) the expression of one channel. */
  fun setClipExpression(clipId: String, channel: MotionChannel, source: String?) =
    updateClipMotion(clipId) { it.withExpression(channel, source) }

  /**
   * Links [clipId] as a child bone of [parentId] (null = unlink). With [keepPose] the clip stays exactly where it is
   * on screen at the playhead, so linking never makes it jump. Returns false if the link would create a loop.
   */
  fun setClipRigParent(
    clipId: String, parentId: String?, keepPose: Boolean = true,
    inheritScale: Boolean = true, inheritOpacity: Boolean = false
  ): Boolean {
    if (parentId == null) { updateClipMotion(clipId) { it.copy(rig = null) }; return true }
    val tl = _timeline.value
    if (parentId == clipId || com.example.engine.motion.ClipMotionEngine.wouldCycle(tl, clipId, parentId)) return false
    val binding = if (keepPose)
      com.example.engine.motion.ClipMotionEngine.bindKeepingPose(tl, clipId, parentId, _currentPositionMs.value, inheritScale, inheritOpacity)
    else ClipRigBinding(parentId, inheritScale, inheritOpacity)
    updateClipMotion(clipId) { it.copy(rig = binding) }
    return true
  }

  fun updateClipRigBinding(clipId: String, transform: (ClipRigBinding) -> ClipRigBinding) =
    updateClipMotion(clipId) { m -> m.rig?.let { m.copy(rig = transform(it)) } ?: m }

  fun setClipBoneLength(clipId: String, length: Float) =
    updateClipMotion(clipId) { it.copy(boneLength = length.coerceIn(0f, 2f)) }

  fun getClipTransformationAt(clipId: String, timelinePosMs: Long): InterpolatedClipTransform? {
    val cur = _timeline.value
    cur.videoClips.find { it.id == clipId }?.let { clip ->
      val rel = timelinePosMs - clip.timelineStartMs
      return KeyframeInterpolator.interpolate(clip, rel)
    }
    cur.overlayClips.find { it.id == clipId }?.let { clip ->
      val rel = timelinePosMs - clip.timelineStartMs
      return KeyframeInterpolator.interpolate(clip, rel)
    }
    cur.stickerClips.find { it.id == clipId }?.let { clip ->
      val rel = timelinePosMs - clip.timelineStartMs
      return KeyframeInterpolator.interpolate(clip, rel)
    }
    return null
  }

  fun getClipTransformationAtFrame(clipId: String, frameIndex: Long, fps: Int = _timelineFps.value): InterpolatedClipTransform? =
    getClipTransformationAt(clipId, frameToTime(frameIndex, fps))

  fun getActiveAudioSyncInfoAt(posMs: Long): List<AudioSyncInfo> =
    TimelineClipQueries.getActiveAudioSyncInfoAt(_timeline.value, posMs)

  fun toTimelineAudioTracks(): List<com.example.engine.audio.phase3.TimelineAudioTrack> {
    val cur = _timeline.value
    val tracks = mutableListOf<com.example.engine.audio.phase3.TimelineAudioTrack>()

    val mainVideoTrackSettings = cur.trackSettings[TrackType.MAIN_VIDEO]
    val mainAudioClips = cur.videoClips.filter { it.hasAudio && !it.isMuted }.map { clip ->
      com.example.engine.audio.phase3.TimelineAudioClip(
        id = clip.id,
        sourceMediaId = clip.id,
        sourceUri = clip.uri,
        sourceStartMs = clip.sourceStartMs,
        sourceEndMs = clip.sourceEndMs,
        timelineStartMs = clip.timelineStartMs,
        timelineEndMs = clip.timelineStartMs + clip.durationMs,
        trackId = "track_main_video_audio",
        volume = clip.volume,
        pan = 0f,
        mute = clip.isMuted,
        speed = clip.speed,
        enabled = !clip.isHidden
      )
    }
    if (mainAudioClips.isNotEmpty()) {
      tracks.add(
        com.example.engine.audio.phase3.TimelineAudioTrack(
          id = "track_main_video_audio",
          order = 0,
          volume = 1f,
          mute = mainVideoTrackSettings?.isMuted == true,
          solo = mainVideoTrackSettings?.isSolo == true,
          enabled = mainVideoTrackSettings?.isHidden != true,
          clips = mainAudioClips
        )
      )
    }

    val overlayTrackSettings = cur.trackSettings[TrackType.OVERLAY]
    val overlayAudioClips = cur.overlayClips.filter { it.hasAudio && !it.isMuted }.map { clip ->
      com.example.engine.audio.phase3.TimelineAudioClip(
        id = clip.id,
        sourceMediaId = clip.id,
        sourceUri = clip.uri,
        sourceStartMs = clip.sourceStartMs,
        sourceEndMs = clip.sourceEndMs,
        timelineStartMs = clip.timelineStartMs,
        timelineEndMs = clip.timelineStartMs + clip.durationMs,
        trackId = "track_overlay_audio_${clip.trackIndex}",
        volume = clip.volume,
        pan = 0f,
        mute = clip.isMuted,
        speed = clip.speed,
        enabled = !clip.isHidden
      )
    }
    val overlayAudioByTrack = overlayAudioClips.groupBy { it.trackId }
    overlayAudioByTrack.forEach { (trackId, clips) ->
      tracks.add(
        com.example.engine.audio.phase3.TimelineAudioTrack(
          id = trackId,
          order = 1,
          volume = 1f,
          mute = overlayTrackSettings?.isMuted == true,
          solo = overlayTrackSettings?.isSolo == true,
          enabled = overlayTrackSettings?.isHidden != true,
          clips = clips
        )
      )
    }

    val audioTrackSettings = cur.trackSettings[TrackType.AUDIO]
    val audioByLane = cur.audioClips.groupBy { it.trackIndex }
    audioByLane.forEach { (laneIdx, clips) ->
      val audioClips = clips.map { clip ->
        com.example.engine.audio.phase3.TimelineAudioClip(
          id = clip.id,
          sourceMediaId = clip.id,
          sourceUri = clip.uri,
          sourceStartMs = clip.sourceStartMs,
          sourceEndMs = clip.sourceEndMs,
          timelineStartMs = clip.timelineStartMs,
          timelineEndMs = clip.timelineStartMs + clip.durationMs,
          trackId = "track_audio_$laneIdx",
          volume = clip.volume,
          pan = 0f,
          mute = clip.isMuted,
          fadeInMs = clip.fadeInMs,
          fadeOutMs = clip.fadeOutMs,
          speed = clip.speed,
          enabled = !clip.isHidden
        )
      }
      tracks.add(
        com.example.engine.audio.phase3.TimelineAudioTrack(
          id = "track_audio_$laneIdx",
          order = 2 + laneIdx,
          volume = 1f,
          mute = audioTrackSettings?.isMuted == true,
          solo = audioTrackSettings?.isSolo == true,
          enabled = audioTrackSettings?.isHidden != true,
          clips = audioClips
        )
      )
    }

    return tracks
  }

  /**
   * Groups [selectedClipIds] into one compound shell. Children keep relative offsets, lanes and
   * keyframes inside the nest. The shell replaces them on the main track when the selection
   * contains main video, otherwise on a free overlay lane, then the main track is packed.
   * Returns the shell id, or null when the selection cannot be grouped.
   */
  fun createCompoundClipFromSelection(selectedClipIds: Set<String>, name: String = "Compound Clip"): String? = withStateLock {
    val created = CompoundClipOps.create(_timeline.value, selectedClipIds, name) ?: return null
    recordHistory(
      TimelineActionType.CREATE_COMPOUND_CLIP,
      "Create Compound Clip",
      selectedClipIds + created.compoundId
    )
    _timeline.value = created.timeline
    enforceMainTrackContinuity()
    selection.selectMultiple(setOf(created.compoundId))
    created.compoundId
  }

  /**
   * Explodes [compoundClipId] back onto its original tracks. A trimmed shell restores only the
   * visible window. Main-track children are packed so [enforceMainTrackContinuity] stays intact.
   */
  fun breakApartCompoundClip(compoundClipId: String): Boolean = withStateLock {
    val exploded = CompoundClipOps.breakApart(_timeline.value, compoundClipId) ?: return false
    recordHistory(
      TimelineActionType.BREAK_COMPOUND_CLIP,
      "Break Apart Compound Clip",
      setOf(compoundClipId) + exploded.restoredIds
    )
    _timeline.value = exploded.timeline
    enforceMainTrackContinuity()
    selection.selectMultiple(exploded.restoredIds)
    true
  }

  /** Nested sequence for child editing. Null when [compoundClipId] is not a compound. */
  fun openCompoundTimeline(compoundClipId: String): Timeline? = withStateLock {
    CompoundClipOps.open(_timeline.value, compoundClipId)
  }

  /**
   * Writes a child-edited nest back into the compound. A shell that still shows the whole
   * sequence adopts the new length and the main track is packed. One undo step.
   */
  fun replaceCompoundTimeline(compoundClipId: String, nested: Timeline): Boolean = withStateLock {
    val updated = CompoundClipOps.replaceNested(_timeline.value, compoundClipId, nested) ?: return false
    if (updated == _timeline.value) return false
    recordHistory(
      TimelineActionType.REPLACE_COMPOUND_TIMELINE,
      "Edit Compound Clip",
      setOf(compoundClipId)
    )
    _timeline.value = updated
    enforceMainTrackContinuity()
    true
  }

  fun splitAllClipsAtPlayhead(): List<Pair<String, String>> = withStateLock {
    val playhead = alignedPlayheadMs()
    val original = _timeline.value
    var working = original
    val results = mutableListOf<Pair<String, String>>()
    for (id in TimelineSplitEngine.clipIdsCrossing(original, playhead)) {
      val split = TimelineSplitEngine.splitClipInTimeline(working, id, playhead, lockPredicate(working)) ?: continue
      working = CompoundClipOps.applyCompoundSplit(split.timeline, split.headId, split.tailId)
      results += split.headId to split.tailId
    }
    if (results.isNotEmpty()) {
      recordHistory(TimelineActionType.SPLIT_CLIP, "Split All Clips")
      _timeline.value = working
    }
    results
  }

  // --- Auto-Ducking ---

  /**
   * Ducks audio lane [targetAudioTrackIndex] (background music / BGM) under speech: voiceover and dialogue lanes,
   * clips flagged as voiceover, and, when [duckUnderVideoAudio] is set, the original sound of main-track video.
   *
   * [duckIntensity] is the linear gain the lane drops to while speech plays (0.3 ≈ -10.5 dB, 0.25 ≈ -12 dB).
   * The duck ramps down over [attackMs] before each speech span and recovers over [releaseMs] after it.
   * The duck is evaluated live, so later edits to voice clips re-flow it, and it multiplies the lane's own
   * volume / keyframes / fades instead of rewriting them.
   *
   * Calling this again for a lane that is already ducked updates its settings; a burst of such updates
   * (dragging a slider) collapses into one undo step. Returns false for a negative lane, a lane whose role
   * is speech, a non-finite intensity, or when nothing changed.
   */
  fun enableAutoDucking(
    targetAudioTrackIndex: Int,
    duckIntensity: Float = 0.3f,
    attackMs: Long = 200L,
    releaseMs: Long = 350L,
    duckUnderVideoAudio: Boolean = true
  ): Boolean = withStateLock {
    if (targetAudioTrackIndex < 0 || !duckIntensity.isFinite()) return false
    val current = _timeline.value
    if (AutoDucking.roleOf(current, targetAudioTrackIndex).isSpeech) {
      Log.w(TAG, "Audio lane $targetAudioTrackIndex carries speech; change its role before ducking it")
      return false
    }
    val existing = AutoDucking.settingsFor(current, targetAudioTrackIndex)
    val settings = AudioDuckingSettings(
      targetTrackIndex = targetAudioTrackIndex,
      duckRatio = duckIntensity,
      attackMs = attackMs,
      releaseMs = releaseMs,
      duckUnderVideoAudio = duckUnderVideoAudio
    )
    val updated = AutoDucking.withDucking(current, settings)
    if (updated === current) return false
    if (existing == null) {
      recordHistory(TimelineActionType.AUTO_DUCKING_EDIT, "Enable Auto-Ducking", audioLaneClipIds(current, targetAudioTrackIndex))
    } else {
      recordHistoryCoalesced("auto_ducking:$targetAudioTrackIndex", TimelineActionType.AUTO_DUCKING_EDIT)
    }
    _timeline.value = updated
    true
  }

  /** Turns auto-ducking off for audio lane [targetAudioTrackIndex] as one undoable step. False when it was not on. */
  fun disableAutoDucking(targetAudioTrackIndex: Int): Boolean = withStateLock {
    val current = _timeline.value
    val updated = AutoDucking.withoutDucking(current, targetAudioTrackIndex)
    if (updated === current) return false
    recordHistory(TimelineActionType.AUTO_DUCKING_EDIT, "Disable Auto-Ducking", audioLaneClipIds(current, targetAudioTrackIndex))
    _timeline.value = updated
    true
  }

  /**
   * Marks what audio lane [trackIndex] carries. Speech roles make the lane a ducking trigger; giving a ducked lane a
   * speech role also turns its ducking off in the same undo step, since a lane cannot duck under itself.
   */
  fun setAudioTrackRole(trackIndex: Int, role: AudioTrackRole): Boolean = withStateLock {
    if (trackIndex < 0) return false
    val current = _timeline.value
    var updated = AutoDucking.withRole(current, trackIndex, role)
    if (role.isSpeech) updated = AutoDucking.withoutDucking(updated, trackIndex)
    if (updated == current) return false
    recordHistory(TimelineActionType.TRACK_SETTINGS_EDIT, "Audio Track Role: ${role.displayName}", audioLaneClipIds(current, trackIndex))
    _timeline.value = updated
    true
  }

  fun getAudioTrackRole(trackIndex: Int): AudioTrackRole = AutoDucking.roleOf(_timeline.value, trackIndex)

  fun isAutoDuckingEnabled(targetAudioTrackIndex: Int): Boolean =
    AutoDucking.settingsFor(_timeline.value, targetAudioTrackIndex) != null

  fun getAutoDuckingSettings(targetAudioTrackIndex: Int): AudioDuckingSettings? =
    AutoDucking.settingsFor(_timeline.value, targetAudioTrackIndex)

  /** Linear auto-ducking multiplier for [clip] at timeline position [posMs]; 1f when its lane is not ducked. */
  fun getAutoDuckingGainAt(clip: AudioClip, posMs: Long): Float =
    AutoDucking.gainAt(_timeline.value, clip, posMs)

  /** Duck curve across an audio clip (times relative to the clip start) for drawing on the clip's volume line. */
  fun getAutoDuckingEnvelope(clipId: String, rampStepMs: Long = AutoDucking.DEFAULT_RAMP_STEP_MS): List<DuckEnvelopePoint> {
    val snapshot = _timeline.value
    val clip = snapshot.audioClips.firstOrNull { it.id == clipId } ?: return emptyList()
    return AutoDucking.clipEnvelope(snapshot, clip, rampStepMs)
  }

  /** Merged speech spans currently driving the ducking of lane [targetAudioTrackIndex]; empty when it is not ducked. */
  fun getAutoDuckingSpeechIntervals(targetAudioTrackIndex: Int): List<SpeechInterval> {
    val snapshot = _timeline.value
    val settings = AutoDucking.settingsFor(snapshot, targetAudioTrackIndex) ?: return emptyList()
    return AutoDucking.speechIntervals(snapshot, settings.normalized())
  }

  private fun audioLaneClipIds(timeline: Timeline, trackIndex: Int): Set<String> =
    timeline.audioClips.filter { it.trackIndex == trackIndex }.mapTo(HashSet()) { it.id }

  /**
   * Calculates the exact audio volume level of an audio clip at [posMs], taking into account
   * base volume, track settings (mute/solo), fade in/out envelopes, keyframes, and auto-ducking.
   * Lock-free: it evaluates one immutable timeline snapshot, so audio threads never wait on edits.
   */
  fun getEffectiveAudioVolumeAt(clip: AudioClip, posMs: Long): Float =
    TimelineClipQueries.getEffectiveAudioVolumeAt(_timeline.value, clip, posMs)

  /**
   * Calculates the exact audio volume level of a video clip's audio stream at [posMs].
   */
  fun getVideoClipAudioVolumeAt(clip: VideoClip, posMs: Long): Float =
    TimelineClipQueries.getVideoClipAudioVolumeAt(_timeline.value, clip, posMs)

}

/**
 * Read-only [StateFlow] whose value is `transform(source.value)`.
 *
 * Derived playhead values are computed from the single authoritative flow, not stored separately.
 * Collectors receive a value only when the transformed value changes.
 */
private class MappedStateFlow<T, R>(
  private val source: StateFlow<T>,
  private val transform: (T) -> R
) : StateFlow<R> {

  override val value: R
    get() = transform(source.value)

  override val replayCache: List<R>
    get() = listOf(value)

  override suspend fun collect(collector: FlowCollector<R>): Nothing {
    val upstream: Flow<T> = source
    var hasLast = false
    var last: R? = null
    upstream.collect { raw ->
      val next = transform(raw)
      if (!hasLast || next != last) {
        hasLast = true
        last = next
        collector.emit(next)
      }
    }
    // A StateFlow never completes. Collection ends only when the collector is cancelled.
    awaitCancellation()
  }
}
