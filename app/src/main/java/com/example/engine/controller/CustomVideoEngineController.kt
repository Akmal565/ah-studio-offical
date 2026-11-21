package com.example.engine.controller

import android.content.Context
import android.util.Log
import android.view.SurfaceView
import android.view.TextureView
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import com.example.domain.model.Timeline
import com.example.domain.model.TrackType
import com.example.domain.model.VideoClip
import com.example.engine.composition.VideoCompositionEngine
import com.example.engine.media.MediaPlayableUri
import com.example.engine.media.MediaRelinkManager
import com.example.engine.playback.ProxyMediaEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/** Project-level preview coordinator; PlaybackController is the only player command owner. */
class CustomVideoEngineController(
  private val context: Context,
  private val onTimelinePositionChanged: (Long) -> Unit,
  private val onPlaybackEnded: () -> Unit = {},
  proxyEngine: ProxyMediaEngine? = null
) {
  companion object { private const val TAG = "CustomVideoEngineCtrl" }

  val proxyMediaEngine: ProxyMediaEngine = proxyEngine ?: ProxyMediaEngine(context)
  private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
  val decoderManager = DecoderManager()
  val renderCacheManager = RenderCacheManager()
  private val compositionEngine = VideoCompositionEngine(context)
  val gpuRenderManager = GpuRenderManager(context, compositionEngine, renderCacheManager)

  // Indirect reference avoids Kotlin's recursive initializer/type-inference cycle:
  // PlaybackController is created before TimelineSyncManager, but STATE_ENDED must
  // still be routed to the timeline transition handler once the manager exists.
  private var timelineSyncManagerRef: TimelineSyncManager? = null

  val playbackController = PlaybackController(
    context = context,
    onTimelinePositionChanged = onTimelinePositionChanged,
    onPlaybackEnded = { timelineSyncManagerRef?.handlePlayerEnded() },
    onPlayerError = { error -> handlePlayerError(error) },
    proxyMediaEngine = proxyEngine ?: proxyMediaEngine
  )

  val playbackManager: PlaybackManager get() = playbackController.playbackManager
  val player get() = playbackController.player
  val surfaceManager = SurfaceManager(playbackController)

  val timelineSyncManager = TimelineSyncManager(
    playbackController = playbackController,
    onTimelinePositionUpdated = { posMs ->
      _engineState.value = _engineState.value.copy(currentPosition = posMs, isPlaying = playbackController.isPlaying)
      onTimelinePositionChanged(posMs)
    },
    onClipTransition = { clip, pos, resumeAfter -> handleClipTransition(clip, pos, resumeAfter) },
    onPlaybackEnded = {
      _engineState.value = _engineState.value.copy(
        playbackState = EnginePlaybackState.COMPLETED,
        isPlaying = false
      )
      onPlaybackEnded()
    }
  )

  private val _engineState = MutableStateFlow(
    VideoEngineState(
      playbackState = EnginePlaybackState.IDLE,
      decoderState = decoderManager.decoderState,
      renderingState = RenderingState.IDLE
    )
  )
  val engineState: StateFlow<VideoEngineState> = _engineState.asStateFlow()

  private var currentTimeline = Timeline()
  private var activeClip: VideoClip? = null
  private var loadedClipId: String? = null
  private var loadedUri: String? = null
  private var currentPosMs = 0L
  private var isScrubbingMode = false
  private var wasPlayingBeforeScrub = false
  private val seekSequence = AtomicLong(0L)
  private var coalescedSeekJob: Job? = null
  private val _trimPlaybackPositionMs = MutableStateFlow(0L)
  val trimPlaybackPositionMs: StateFlow<Long> = _trimPlaybackPositionMs.asStateFlow()

  val isScrubbing: Boolean get() = isScrubbingMode
  val isPlaying: Boolean get() = playbackController.isPlaying
  val currentPosition: Long get() = currentPosMs

  init {
    timelineSyncManagerRef = timelineSyncManager
    surfaceManager.onSurfaceAvailabilityChanged = { available ->
      _engineState.value = _engineState.value.copy(surfaceAvailable = available)
      if (available && activeClip != null && !isPlaying) {
        val clip = activeClip!!
        ensureClipLoaded(clip)
        playbackController.seekTo(clip.timelineToSourceMs(currentPosMs), resumeAfter = false, exact = true)
      }
    }
  }

  // See updateTimeline: last paused exact-seek target (skip redundant re-seeks on timeline refreshes).
  private var lastPausedSeekClipId: String? = null
  private var lastPausedSeekSourceMs: Long = Long.MIN_VALUE

  fun replaceAudioEffectsTimeline(timeline: Timeline) {
    currentTimeline = timeline
    timelineSyncManager.replaceTimelineWithoutSeeking(timeline)
    activeClip = timelineSyncManager.findClipAt(currentPosMs)
    timelineSyncManager.setActiveClip(activeClip)
    playbackController.replaceAudioEffectsTimeline(timeline)
  }

  fun updateTimeline(timeline: Timeline) {
    currentTimeline = timeline
    timelineSyncManager.updateTimeline(timeline)
    currentPosMs = currentPosMs.coerceIn(0L, timeline.totalDurationMs.coerceAtLeast(0L))
    activeClip = timelineSyncManager.findClipAt(currentPosMs)
    timelineSyncManager.setActiveClip(activeClip)
    _engineState.value = _engineState.value.copy(duration = timeline.totalDurationMs)
    playbackController.updateTimeline(timeline)

    // A timeline snapshot refresh (autosave, undo, filter tweak) must not reload / re-seek the
    // player while the Trimming tool owns it with its own clipped preview item.
    if (playbackController.isTrimPreviewActive) {
      _engineState.value = _engineState.value.copy(isReady = true)
      return
    }

    val clip = activeClip
    if (clip != null && clip.isVideo && isPlayableInPlayer(clip.uri)) {
      val needsReload = try {
        playbackController.player.mediaItemCount == 0 ||
          playbackController.player.playbackState == Player.STATE_IDLE ||
          playbackController.player.playerError != null
      } catch (_: Throwable) {
        true
      }
      ensureClipLoaded(clip, force = needsReload)
      playbackController.setPlaybackSpeed(clip.speed)
      val rel = (currentPosMs - clip.timelineStartMs).coerceAtLeast(0L)
      playbackController.setVolume(PreviewMixPolicy.clipGainAt(clip, timeline, TrackType.MAIN_VIDEO, rel))
      if (!isPlaying) {
        // Skip the exact seek when the player already shows this exact frame: every timeline
        // emission (overlay import, slider, undo) used to re-seek and freeze the paused editor.
        val sourceTarget = clip.timelineToSourceMs(currentPosMs)
        val redundant = !needsReload &&
          lastPausedSeekClipId == clip.id && lastPausedSeekSourceMs == sourceTarget
        if (!redundant) {
          playbackController.seekTo(sourceTarget, resumeAfter = false, exact = true)
        }
        lastPausedSeekClipId = clip.id
        lastPausedSeekSourceMs = sourceTarget
      }
      _engineState.value = _engineState.value.copy(isReady = true)
    } else {
      if (clip == null && !isPlaying) playbackController.pauseTimeline(resyncFrame = false)
      _engineState.value = _engineState.value.copy(playbackState = EnginePlaybackState.READY, isReady = true)
    }
  }

  fun seekTo(timelinePosMs: Long) {
    val requestedPosUs = timelinePosMs * 1000L
    val playerPosUs = playbackController.currentPosition * 1000L
    val timelinePosUs = currentPosMs * 1000L
    Log.d("CustomVideoEngineCtrl", "TIMELINE_SEEK: requestedPositionUs=$requestedPosUs, playerPositionUs=$playerPosUs, timelinePositionUs=$timelinePosUs, previewPositionUs=$requestedPosUs")
    // A user seek is an explicit pause + authoritative master-position update.
    // resyncFrame = false: the exact seek below supersedes it (no flush to the old frame first).
    timelineSyncManager.stopSyncLoop()
    playbackController.pauseTimeline(resyncFrame = false)
    val maxBound = maxOf(currentTimeline.totalDurationMs + 10000L, 10000L)
    val bounded = timelinePosMs.coerceIn(0L, maxBound)
    currentPosMs = bounded
    timelineSyncManager.setPosition(bounded)
    activeClip = timelineSyncManager.findClipAt(bounded)
    timelineSyncManager.setActiveClip(activeClip)
    playbackController.seekToTimeline(bounded, resumeAfter = false, exact = true)
    _engineState.value = _engineState.value.copy(currentPosition = bounded, playbackState = EnginePlaybackState.PAUSED, isPlaying = false)
    Log.d("CustomVideoEngineCtrl", "TIMELINE_SEEK_COMPLETE: previewPositionUs=${bounded * 1000L}")
  }

  fun startScrubbing() {
    isScrubbingMode = true
    wasPlayingBeforeScrub = isPlaying
    playbackController.startScrubbing()
  }

  fun scrubTo(timelinePosMs: Long) {
    if (!isScrubbingMode) startScrubbing()
    val maxBound = maxOf(currentTimeline.totalDurationMs + 10000L, 10000L)
    val bounded = timelinePosMs.coerceIn(0L, maxBound)
    currentPosMs = bounded
    timelineSyncManager.setPosition(bounded)
    activeClip = timelineSyncManager.findClipAt(bounded)
    timelineSyncManager.setActiveClip(activeClip)
    playbackController.scrubToTimeline(bounded)
  }

  fun stopScrubbing(finalPosMs: Long) {
    // Scrubbing/track touch is a seek gesture, not an implicit resume command.
    isScrubbingMode = false
    coalescedSeekJob?.cancel()
    coalescedSeekJob = null
    wasPlayingBeforeScrub = false
    playbackController.stopScrubbingTimeline(finalPosMs, resumeAfter = false)
    seekTo(finalPosMs)
  }

  fun play(startPosMs: Long? = null) {
    Log.d("CustomVideoEngineCtrl", "TIMELINE_PLAY: startPosUs=${(startPosMs ?: currentPosMs) * 1000L}, currentPosUs=${currentPosMs * 1000L}")
    if (currentTimeline.totalDurationMs <= 0L) return
    val requestedPos = startPosMs ?: currentPosMs
    // Only wrap to 0 if the playhead is at or past the total duration of the timeline
    currentPosMs = if (requestedPos >= currentTimeline.totalDurationMs && currentTimeline.totalDurationMs > 0L) {
      0L
    } else {
      requestedPos.coerceAtLeast(0L)
    }

    timelineSyncManager.setPosition(currentPosMs)
    activeClip = timelineSyncManager.findClipAt(currentPosMs)
    timelineSyncManager.setActiveClip(activeClip)

    val clip = activeClip
    if (clip != null && clip.isVideo && isPlayableInPlayer(clip.uri)) {
      ensureClipLoaded(clip, targetSeekMs = clip.timelineToSourceMs(currentPosMs), force = true)
    }

    playbackController.playTimeline(currentPosMs)
    timelineSyncManager.startSyncLoop(currentPosMs)
    _engineState.value = _engineState.value.copy(
      playbackState = EnginePlaybackState.PLAYING,
      isPlaying = true,
      currentPosition = currentPosMs
    )
  }

  fun pause() {
    // Never derive the master timeline position from a stale player position.
    // The master clock has already published the authoritative current position.
    timelineSyncManager.stopSyncLoop()
    currentPosMs = timelineSyncManager.timelinePositionMs.value
    playbackController.pauseTimeline()
    _engineState.value = _engineState.value.copy(
      playbackState = EnginePlaybackState.PAUSED,
      isPlaying = false,
      currentPosition = currentPosMs
    )
  }

  fun togglePlayPause() { if (isPlaying) pause() else play() }
  fun attachSurfaceView(surfaceView: SurfaceView) = surfaceManager.attachSurfaceView(surfaceView)
  fun attachTextureView(textureView: TextureView) = surfaceManager.attachTextureView(textureView)
  fun invalidateClip(clipId: String) { renderCacheManager.invalidateClip(clipId); gpuRenderManager.invalidateClip(clipId) }
  fun invalidateAll() { renderCacheManager.clear(); gpuRenderManager.invalidateAll() }

  private fun handleClipTransition(nextClip: VideoClip?, nextTimelinePos: Long, resumeAfter: Boolean = true) {
    // The clip boundary of the master clock must not re-bind the shared player while the
    // Trimming tool has its own clipped item loaded.
    if (playbackController.isTrimPreviewActive) return
    activeClip = nextClip
    currentPosMs = nextTimelinePos
    if (nextClip != null && nextClip.isVideo && isPlayableInPlayer(nextClip.uri)) {
      ensureClipLoaded(nextClip)
      playbackController.setPlaybackSpeed(nextClip.speed)
      val rel = (nextTimelinePos - nextClip.timelineStartMs).coerceAtLeast(0L)
      playbackController.setVolume(PreviewMixPolicy.clipGainAt(nextClip, currentTimeline, TrackType.MAIN_VIDEO, rel))
      playbackController.seekTo(
        nextClip.timelineToSourceMs(nextTimelinePos),
        resumeAfter = resumeAfter && timelineSyncManager.isPlaying,
        exact = true
      )
    } else {
      // Image/gap: pause only the source player. Do NOT stop the master timeline.
      playbackController.pause()
    }
    _engineState.value = _engineState.value.copy(
      currentPosition = nextTimelinePos,
      isPlaying = timelineSyncManager.isPlaying,
      playbackState = if (timelineSyncManager.isPlaying) EnginePlaybackState.PLAYING else EnginePlaybackState.PAUSED
    )
  }

  private fun ensureClipLoaded(clip: VideoClip, targetSeekMs: Long = clip.sourceStartMs, force: Boolean = false) {
    playbackManager.setAudioClip(clip)
    val uriString = MediaPlayableUri.resolvePlayableString(context, proxyMediaEngine.getProxyUri(clip))
    val playable = MediaPlayableUri.toExoPlayerUri(context, uriString)
    val key = playable.toString()
    val playerEmpty = try { playbackController.player.mediaItemCount == 0 } catch (_: Throwable) { true }
    val idle = try { playbackController.player.playbackState == Player.STATE_IDLE } catch (_: Throwable) { true }
    if (!force && key == loadedUri && !idle && !playerEmpty) {
      loadedClipId = clip.id
      return
    }
    loadedClipId = clip.id
    loadedUri = key
    _engineState.value = _engineState.value.copy(playbackState = EnginePlaybackState.PREPARING)
    playbackController.loadMedia(playable, targetSeekMs.coerceAtLeast(0L), autoPlay = false)
  }

  private fun isPlayableInPlayer(uriString: String): Boolean = MediaRelinkManager.isRealPlayableMedia(context, uriString)

  private fun handlePlayerError(error: PlaybackException) {
    Log.e(TAG, "Player exception: ${error.errorCodeName}: ${error.message}", error)
    val processingFailure = error.errorCode == PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED ||
      error.errorCode == PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSOR_INIT_FAILED
    if (processingFailure) {
      // Shader / GPU look failed: keep the loaded clip and last valid picture.
      // VideoPlaybackEngine rolls the effect list back; clearing the URI here would
      // reload the decoder and produce a black preview.
      _engineState.value = _engineState.value.copy(
        error = error.message ?: error.errorCodeName,
        decoderState = decoderManager.decoderState
      )
      return
    }
    decoderManager.handleCodecError(error)
    loadedClipId = null
    loadedUri = null
    _engineState.value = _engineState.value.copy(playbackState = EnginePlaybackState.ERROR, isPlaying = false, decoderState = decoderManager.decoderState, error = error.message ?: error.errorCodeName)
  }

  fun recoverFromError() {
    decoderManager.reset()
    _engineState.value = _engineState.value.copy(error = null, decoderState = decoderManager.decoderState)
    activeClip?.let(::ensureClipLoaded)
    seekTo(currentPosMs)
  }

  /**
   * Completely releases the previous ExoPlayer / MediaCodec / VideoFrameProcessor chain
   * so opening a new project cannot inherit a deadlocked decoder surface.
   */
  fun resetPlaybackSession() {
    timelineSyncManager.stopSyncLoop()
    loadedClipId = null
    loadedUri = null
    currentPosMs = 0L
    currentTimeline = Timeline()
    activeClip = null
    decoderManager.reset()
    playbackController.resetPlaybackSession()
    surfaceManager.rebind()
    _engineState.value = _engineState.value.copy(
      playbackState = EnginePlaybackState.IDLE,
      isPlaying = false,
      error = null,
      decoderState = decoderManager.decoderState
    )
    Log.i(TAG, "Playback session reset; player recreated")
  }

  fun release() {
    timelineSyncManager.release()
    surfaceManager.release()
    playbackController.release()
    gpuRenderManager.release()
    renderCacheManager.clear()
    proxyMediaEngine.release()
    scope.cancel()
    _engineState.value = _engineState.value.copy(playbackState = EnginePlaybackState.RELEASED, isPlaying = false)
  }
}
