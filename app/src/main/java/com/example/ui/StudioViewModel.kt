package com.example.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.ai.AIToolsService
import com.example.data.local.AppDatabase
import com.example.data.local.ExportedVideoEntity
import com.example.data.local.ProjectEntity
import com.example.data.local.TimelineSerializer
import com.example.data.presets.TemplatesCatalog
import com.example.data.presets.VideoTemplate
import com.example.data.repository.EditorToolsRepository
import com.example.data.repository.ProjectRepository
import com.example.domain.StudioPreferencesManager
import com.example.domain.UserSettings
import com.example.domain.model.*
import com.example.diagnostics.CrashReport
import com.example.engine.SelectedTrackElement
import com.example.engine.TimelineEngine
import com.example.engine.history.TimelineActionType
import com.example.engine.audio.AudioEngine
import com.example.engine.export.CodecProfile
import com.example.engine.export.ExportConfig
import com.example.engine.export.ExportState
import com.example.engine.export.VideoExporter
import com.example.engine.export.ProfessionalExportEngine
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.isActive
import com.ahstudio.face.deformation.isActive as isFaceDeformActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.example.data.local.CrashRecoveryEntity
import com.example.engine.media.MediaPersistenceManager
import com.example.engine.media.MediaPlayableUri
import com.example.engine.media.MediaMetadataHelper
import com.example.engine.media.MediaRelinkManager
import com.example.engine.media.ProjectThumbnailManager
import com.ahstudio.captions.android.CaptionsGraph
import com.ahstudio.captions.android.CaptionsGraphHolder
import com.ahstudio.captions.engine.AutoCaptionOptions
import com.ahstudio.captions.engine.CaptionGenerationState
import com.example.engine.ai.*
import com.example.engine.ai.tracking.Stabilizer
import com.example.engine.ai.tracking.StabilizeCodec
import com.example.engine.ai.tracking.TrackingSampler
import com.example.engine.ai.cutout.BgRemoveCodec
import com.example.engine.ai.cutout.BgRemoveParams
import com.example.engine.ai.cutout.SubjectCutoutRegistry
import com.example.engine.effects.media3.LivePreviewLook
import com.example.engine.effects.media3.PreviewLookPolicy
import com.example.engine.effects.master.scaledBy
import com.example.engine.ai.cutout.ClipCutoutStore
import com.example.engine.crop.CropDraftRegistry
import com.example.engine.crop.CropEditSession
import com.example.ui.components.captions.AutoCaptionsIndicatorPhase
import com.example.ui.components.captions.AutoCaptionsIndicatorState

// XC-14 wave 1: ProjectSaveStatus, ProjectSaveState, AppScreen, EditorToolbarTab and
// StabilizeAnalysisState moved verbatim to StudioUiState.kt (same package, zero caller changes).

class StudioViewModel(application: Application) : AndroidViewModel(application) {

  companion object {
    /** Wall-clock length of the CapCut-style tap-preview playback (the effect's visible window). */
    private const val EFFECT_PREVIEW_PLAY_MS = 3_000L
    /** Settle delay between the tap-preview seek and its playback start (first frame presents). */
    private const val EFFECT_PREVIEW_SEEK_SETTLE_MS = 160L
    /** Loading-indicator ceiling: never spin longer than this waiting for the compositor. */
    private const val EFFECT_PREVIEW_LOADING_TIMEOUT_MS = 2_500L
  }

  // Room is also deferred: corrupted/legacy DB state must never prevent HOME from launching.
  private val database: AppDatabase by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { AppDatabase.getDatabase(application) }
  val repository: ProjectRepository by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { ProjectRepository(database) }
  val timelineEngine = TimelineEngine()

  // Current primary selected clip id (first id of the timeline selection set) or null when
  // nothing is selected. Derived from the engine's selection state so caption planning and
  // auto-caption runs follow the live selection instead of holding a stale snapshot.
  private val selectedClipId: StateFlow<String?> =
    timelineEngine.selectedClipIds
      .map { ids -> ids.firstOrNull() }
      .stateIn(viewModelScope, SharingStarted.Eagerly, null)

  /**
   * Master Effects engine: the Effects feature's own state/commit facade. Independent from the
   * Color Grading engine, the AI providers and the ML tracking module; persists through the
   * existing timeline store (EffectClips / BodyReshapeCodec / bg-removal flags).
   */
  val effectsEngine: com.example.engine.effects.master.EffectsEngine by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
    com.example.engine.effects.master.EffectsEngine(timelineEngine)
  }

  /** Master DSP (EQ / compressor / de-esser / spectral NR / WSOLA) bridge for the Audio panel. */
  val masterAudio: com.example.ui.audio.MasterAudioController by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
    com.example.ui.audio.MasterAudioController(application, timelineEngine, viewModelScope)
  }
  private val _isCreatingProject = MutableStateFlow(false)
  val isCreatingProject: StateFlow<Boolean> = _isCreatingProject.asStateFlow()
  // Keep heavyweight media/ML/GPU services lazy so the launcher can always reach HOME.
  // They are created on first real editor/playback/export use instead of during ViewModel construction.
  val audioEngine: AudioEngine by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { AudioEngine(application) }
  val aiTools: AIToolsService by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { AIToolsService(application) }
  val compositionEngine: com.example.engine.composition.VideoCompositionEngine by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { com.example.engine.composition.VideoCompositionEngine(application) }
  val videoExporter: VideoExporter by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { VideoExporter(application) }
  val professionalExportEngine: ProfessionalExportEngine by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { ProfessionalExportEngine(application) }
  val memoryManager: com.example.engine.memory.EngineMemoryManager by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { com.example.engine.memory.EngineMemoryManager.getInstance(application) }
  val proxyMediaEngine: com.example.engine.playback.ProxyMediaEngine by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { com.example.engine.playback.ProxyMediaEngine(application) }

  private var isSyncingFromPlayback = false
  private var wasPlayingBeforeScrub = false

  /**
   * How long a transport/engine play mismatch may persist before the transport flag is corrected
   * (see the reverse playback sync in [startEngineSync]). Long enough to cover a legitimate
   * buffering + first-decode start, short enough that a dead transport never outlives a second.
   */
  private val transportMismatchGraceMs = 1_200L

  // Kept as its own delegate so lifecycle callbacks can pause without forcing the heavy
  // engine (ExoPlayer + GPU compositor) to be created on screens that never need it.
  private val playbackEngineDelegate = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
    com.example.engine.playback.VideoPlaybackEngine(
    context = application,
    onTimelinePositionChanged = { posMs ->
      if (timelineEngine.isPlaying.value) {
        isSyncingFromPlayback = true
        timelineEngine.updatePlayheadFromPlayback(posMs)
        isSyncingFromPlayback = false
      }
    },
    onPlaybackEnded = {
      timelineEngine.pause()
    },
    proxyEngine = proxyMediaEngine,
    // System pause (audio focus lost / headphones unplugged): stop the editor transport as
    // well, so the playhead and the player stay together.
    onPlaybackInterrupted = {
      timelineEngine.pause()
    }
    )
  }

  val playbackEngine: com.example.engine.playback.VideoPlaybackEngine by playbackEngineDelegate

  val engineController: com.example.engine.controller.CustomVideoEngineController by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { playbackEngine.engineController }
  val engineState: StateFlow<com.example.engine.controller.VideoEngineState> by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { engineController.engineState }

  val allProjects: StateFlow<List<ProjectEntity>> = repository.allProjects
    .catch { e ->
      android.util.Log.e("StudioViewModel", "Error collecting allProjects", e)
      emit(emptyList())
    }
    .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

  val drafts: StateFlow<List<ProjectEntity>> = repository.drafts
    .catch { e ->
      android.util.Log.e("StudioViewModel", "Error collecting drafts", e)
      emit(emptyList())
    }
    .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

  val exportedVideos: StateFlow<List<ExportedVideoEntity>> = repository.exportedVideos
    .catch { e ->
      android.util.Log.e("StudioViewModel", "Error collecting exportedVideos", e)
      emit(emptyList())
    }
    .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

  val editorToolsRepository: EditorToolsRepository by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
    EditorToolsRepository()
  }

  val editorTools: StateFlow<List<EditorToolItem>> = editorToolsRepository.getEditorToolsStream()
    .stateIn(
      scope = viewModelScope,
      started = SharingStarted.Eagerly,
      initialValue = editorToolsRepository.getDefaultEditorTools()
    )

  fun getSelectedVideoClip(): VideoClip? {
    val sel = timelineEngine.selectedElement.value
    val selectedId = (sel as? SelectedTrackElement.Video)?.clipId ?: timelineEngine.selectedClipIds.value.firstOrNull()
    val clips = timelineEngine.timeline.value.videoClips
    val pos = timelineEngine.currentPositionMs.value
    return clips.find { it.id == selectedId }
      ?: clips.find { pos >= it.timelineStartMs && pos < it.timelineStartMs + it.durationMs }
      ?: clips.firstOrNull()
  }

  /** The Crop panel's target: an explicit main/overlay selection, else the visible clip at the playhead. */
  fun getSelectedCropClip(): VideoClip? {
    val tl = timelineEngine.timeline.value
    val all = tl.videoClips + tl.overlayClips
    val selectedId = timelineEngine.selectedClipIds.value.firstOrNull()
      ?: when (val selected = timelineEngine.selectedElement.value) {
        is SelectedTrackElement.Video -> selected.clipId
        is SelectedTrackElement.Overlay -> selected.clipId
        else -> null
      }
    all.firstOrNull { it.id == selectedId }?.let { return it }
    val pos = timelineEngine.currentPositionMs.value
    val active = all.filter { !it.isHidden && pos >= it.timelineStartMs && pos < it.timelineStartMs + it.durationMs }
    return active.firstOrNull { it in tl.videoClips } ?: active.firstOrNull()
      ?: tl.videoClips.firstOrNull { !it.isHidden }
      ?: tl.overlayClips.firstOrNull { !it.isHidden }
  }

  /**
   * Opens the Crop tool's preview session on [clipId]: the preview (and the GPU compositor, when
   * it is the active renderer) shows the FULL source frame with the crop window drawn on it.
   * Bumps the paused preview so a compositor-backed preview repaints with the suppression applied.
   */
  fun beginCropEditSession(clipId: String) {
    CropEditSession.begin(clipId)
    playbackEngine.notifyDraftEffectChanged()
  }

  /** Closes the Crop preview session and repaints the previously suppressed full frame/crop. */
  fun endCropEditSession() {
    CropEditSession.end()
    playbackEngine.notifyDraftEffectChanged()
  }

  /** Publishes a preview-only crop draft and refreshes the paused preview immediately. */
  fun updateCropDraft(clipId: String, crop: CropSettings) {
    CropDraftRegistry.publish(clipId, crop.normalized())
    playbackEngine.notifyDraftEffectChanged()
  }

  /** Commits a single clip's crop as one undo step; clip timing and audio remain untouched. */
  fun applyCropDraft(clipId: String, crop: CropSettings): Boolean {
    val applied = timelineEngine.setClipCrop(clipId, crop)
    if (applied) {
      CropDraftRegistry.clear(clipId)
      playbackEngine.notifyDraftEffectChanged()
    }
    return applied
  }

  /** Cancels an uncommitted crop without changing the saved timeline. */
  fun cancelCropDraft(clipId: String? = null) {
    if (clipId == null) CropDraftRegistry.clearAll() else CropDraftRegistry.clear(clipId)
    playbackEngine.notifyDraftEffectChanged()
  }

  // Global Undo / Redo Memento State
  val canUndo: StateFlow<Boolean> = timelineEngine.canUndo
  val canRedo: StateFlow<Boolean> = timelineEngine.canRedo
  val undoActionTitle: StateFlow<String?> = timelineEngine.undoActionTitle
  val redoActionTitle: StateFlow<String?> = timelineEngine.redoActionTitle

  fun undo() {
    timelineEngine.undo()
  }

  fun redo() {
    timelineEngine.redo()
  }

  val settings: StateFlow<UserSettings> = StudioPreferencesManager.settings

  // Navigation State - Home page as the initial opening screen
  private val _currentScreen = MutableStateFlow(AppScreen.HOME)
  val currentScreen: StateFlow<AppScreen> = _currentScreen.asStateFlow()

  // Active Project State
  private val _activeProjectId = MutableStateFlow("")
  val activeProjectId: StateFlow<String> = _activeProjectId.asStateFlow()

  private val _activeProjectName = MutableStateFlow("New Project")
  val activeProjectName: StateFlow<String> = _activeProjectName.asStateFlow()

  private val _activeAspectRatio = MutableStateFlow(AspectRatio.RATIO_9_16)
  val activeAspectRatio: StateFlow<AspectRatio> = _activeAspectRatio.asStateFlow()

  private val _isCanvasConfiguredByMedia = MutableStateFlow(false)
  val isCanvasConfiguredByMedia: StateFlow<Boolean> = _isCanvasConfiguredByMedia.asStateFlow()

  // The Settings screen's "Video Quality" preference used to write a value nothing consumed.
  // New blank projects now start at that quality (project/template/media canvases still override).
  private val _activeResolution = MutableStateFlow(defaultResolutionFromSettings())
  val activeResolution: StateFlow<Resolution> = _activeResolution.asStateFlow()

  private fun defaultResolutionFromSettings(): Resolution =
    when (StudioPreferencesManager.settings.value.videoQuality) {
      "720p" -> Resolution.RES_720P
      "2K" -> Resolution.RES_2K
      "4K UHD" -> Resolution.RES_4K
      else -> Resolution.RES_1080P
    }

  private val _activeFps = MutableStateFlow(FrameRate.FPS_30)
  val activeFps: StateFlow<FrameRate> = _activeFps.asStateFlow()

  private val _activeSampleRate = MutableStateFlow(48000)
  val activeSampleRate: StateFlow<Int> = _activeSampleRate.asStateFlow()

  private val _activeCanvasColor = MutableStateFlow(0xFF000000)
  val activeCanvasColor: StateFlow<Long> = _activeCanvasColor.asStateFlow()

  // Save State & Missing Media Tracking
  private val _saveState = MutableStateFlow(ProjectSaveState())
  val saveState: StateFlow<ProjectSaveState> = _saveState.asStateFlow()

  private val _missingMediaList = MutableStateFlow<List<MissingMediaItem>>(emptyList())
  val missingMediaList: StateFlow<List<MissingMediaItem>> = _missingMediaList.asStateFlow()

  val activeRecoverySession: StateFlow<CrashRecoveryEntity?> = repository.activeRecoverySession
    .catch { e ->
      android.util.Log.e("StudioViewModel", "Error collecting activeRecoverySession", e)
      emit(null)
    }
    .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

  // Active Bottom Sheet/Tool in Editor
  private val _activeToolbarTab = MutableStateFlow<EditorToolbarTab?>(null)
  val activeToolbarTab: StateFlow<EditorToolbarTab?> = _activeToolbarTab.asStateFlow()

  // AI Operation States
  private val _isAIBusy = MutableStateFlow(false)
  val isAIBusy: StateFlow<Boolean> = _isAIBusy.asStateFlow()

  private val _aiStatusMessage = MutableStateFlow("")
  val aiStatusMessage: StateFlow<String> = _aiStatusMessage.asStateFlow()

  // Playback & auto-save jobs
  private var autoSaveJob: Job? = null
  private var persistLookJob: Job? = null

  private val _livePreviewLook = MutableStateFlow<LivePreviewLook?>(null)
  val livePreviewLook: StateFlow<LivePreviewLook?> = _livePreviewLook.asStateFlow()

  /**
   * Wires timeline/playback collectors. Invoked from the last `init` block of this class: the collectors run
   * eagerly on Main.immediate and read state declared further down, so they must start after every property exists.
   */
  private fun startEngineSync() {
    // 1. Initialize with a clean, blank timeline
    timelineEngine.loadTimeline(Timeline())

    // A first paused mask request can occur before the model probe finishes and returns no
    // mask. Probe completion is not a mask completion, so it needs its own repaint signal.
    viewModelScope.launch {
      com.example.engine.ai.cutout.SubjectMaskWorker.availability.collect { state ->
        if (state is com.example.engine.ai.cutout.SegmentationAvailability.Available &&
          !timelineEngine.isPlaying.value &&
          (com.example.engine.effects.master.BodyEffectsDraftRegistry.isActive ||
            timelineEngine.timeline.value.effectClips.any {
              com.example.engine.effects.master.MasterEffectRegistry.maskModeForType(it.effectType) != null
            })) {
          playbackEngine.repaintPausedPreview()
        }
      }
    }

    // Sync Timeline changes with Playback Engine, mark unsaved, and persist recovery snapshot
    viewModelScope.launch {
      var previousTimeline: Timeline? = null
      timelineEngine.timeline.collectLatest { timeline ->
        // While the GPU compositor is the preview, a chroma-key edit only changes what the shader draws
        // from the (fresh) timeline, so it must not rebuild/restart the player on every slider tick.
        val compositorActive = playbackEngine.compositorActive.value
        val audioOnly = previousTimeline?.let {
          com.example.engine.audio.effects.AudioEffectsEngine.isEffectOnlyEdit(it, timeline)
        } == true
        val layerOnly = previousTimeline?.let {
          com.example.engine.layers.LayerOrdering.isPresentationOnlyEdit(it, timeline)
        } == true
        val lookOnly = !audioOnly && !layerOnly && previousTimeline
          ?.let { PreviewLookPolicy.isLookOnlyChange(it, timeline, compositorActive) } == true
        previousTimeline = timeline
        if (!audioOnly && !layerOnly) {
          // Hydration guards: a single corrupt clip payload (bad keyframe JSON, malformed
          // ML params) must never propagate out of this collectLatest — an uncaught
          // exception here kills the viewModelScope and with it the whole app. A failed
          // hydration only means that one feature starts from its default state.
          runCatching {
            com.example.engine.color.ColorEngineHost.syncFromTimeline(timeline.videoClips)
          }.onFailure {
            android.util.Log.w("StudioViewModel", "Color sync skipped", it)
          }
          runCatching {
            hydrateRetouch(timeline.videoClips + timeline.overlayClips)
          }.onFailure {
            android.util.Log.w("StudioViewModel", "Retouch sync skipped", it)
          }
          if (!lookOnly) {
            // Warm the person-segmentation probe once when the editor opens: by the time the user
            // taps a mask-based Body Effect the bundled model is built AND verified, so the first
            // preview is not spent discovering the model state. Idempotent + background thread.
            // The context lets the probe run the documented manual MlKitContext initialization
            // (idempotent) and report the component-registry state if a client still fails.
            com.example.engine.ai.cutout.SubjectMaskWorker.ensureProbed(getApplication())
            val mediaClips = timeline.videoClips + timeline.overlayClips
            runCatching {
              hydrateFaceReshape(mediaClips)
              hydrateBodyReshape(mediaClips)
              hydrateBodyPoseEffects(timeline)
            }.onFailure {
              android.util.Log.w("StudioViewModel", "Face/body hydrate skipped", it)
            }
            runCatching {
              hydrateArOverlays(timeline.videoClips)
              hydrateBgRemoval(timeline)
            }.onFailure {
              android.util.Log.w("StudioViewModel", "AR/BG hydrate skipped", it)
            }
            runCatching {
              hydrateMotionTracking()
            }.onFailure {
              android.util.Log.w("StudioViewModel", "Motion tracking hydrate skipped", it)
            }
          }
        }
        if (_currentScreen.value == AppScreen.EDITOR) {
          try {
            if (audioOnly) {
              playbackEngine.replaceAudioEffectsTimeline(timeline)
            } else if (lookOnly) {
              playbackEngine.replaceTimelineLooks(timeline)
            } else {
              playbackEngine.updateTimeline(timeline)
            }
          } catch (t: Throwable) {
            android.util.Log.w("StudioViewModel", "Playback update deferred", t)
          }
        }
        if (_activeAspectRatio.value != timeline.aspectRatio) {
          _activeAspectRatio.value = timeline.aspectRatio
        }
        if (_activeCanvasColor.value != timeline.canvasBackgroundColor) {
          _activeCanvasColor.value = timeline.canvasBackgroundColor
        }
        if (!_isCanvasConfiguredByMedia.value && timeline.videoClips.isNotEmpty()) {
          val firstClip = timeline.videoClips.first()
          val rot = if (firstClip.naturalRotation != 0) firstClip.naturalRotation else firstClip.rotationDegrees
          checkAndAutoConfigureCanvasFromMedia(
            width = firstClip.width,
            height = firstClip.height,
            rotationDegrees = rot,
            frameRate = firstClip.frameRate
          )
        }
        if (_activeProjectId.value.isNotBlank() && _currentScreen.value == AppScreen.EDITOR && timeline.hasAnyTrackContent) {
          _saveState.value = _saveState.value.copy(status = ProjectSaveStatus.UNSAVED)
          // Debounce crash recovery snapshot so every keystroke or trim is immediately protected
          delay(1200L)
          val currentSettings = ProjectSettings(
            aspectRatio = _activeAspectRatio.value,
            resolution = _activeResolution.value,
            fps = _activeFps.value,
            sampleRateHz = _activeSampleRate.value,
            canvasBackgroundColor = _activeCanvasColor.value,
            totalDurationMs = timeline.totalDurationMs,
            playheadMs = timelineEngine.currentPositionMs.value
          )
          try {
            repository.saveCrashRecoverySession(
              projectId = _activeProjectId.value,
              projectName = _activeProjectName.value,
              timeline = timeline,
              settings = currentSettings
            )
          } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
          } catch (e: Exception) {
            // Keep the previous recovery snapshot and keep the collector alive so later edits are still protected.
            android.util.Log.e("StudioViewModel", "Crash-recovery snapshot failed; previous snapshot kept", e)
          }
        }
      }
    }

    // Keep activeFps in lockstep with authoritative timelineFps
    viewModelScope.launch {
      timelineEngine.timelineFps.collectLatest { fpsInt ->
        val matchedFps = FrameRate.values().find { it.fps == fpsInt } ?: FrameRate.FPS_30
        if (_activeFps.value != matchedFps) {
          _activeFps.value = matchedFps
        }
      }
    }

    // Monitor playback state from TimelineEngine
    viewModelScope.launch {
      timelineEngine.isPlaying.collectLatest { isPlaying ->
        if (_currentScreen.value == AppScreen.EDITOR) {
          try {
            // Effect tap-preview ownership: a play event we did NOT start, or any pause, ends the
            // bounded ~3s auto preview immediately - the user takes the transport back.
            if (isPlaying && !autoPreviewOwnsPlayback) {
              cancelEffectPreviewRideAlong()
            } else if (!isPlaying && autoPreviewOwnsPlayback) {
              // A pause while the auto preview owns playback is a USER pause mid-preview.
              cancelEffectPreviewRideAlong()
            }
            if (isPlaying) {
              val currentCti = timelineEngine.currentPositionMs.value
              playbackEngine.play(currentCti)
            } else {
              playbackEngine.pause()
            }
          } catch (t: Throwable) {
            android.util.Log.w("StudioViewModel", "Playback state change error", t)
          }
        }
      }
    }

    // REVERSE playback sync (the missing half of the transport loop).
    //
    // The Play button reads timelineEngine.isPlaying, and the forward sync above drives the
    // ENGINE from that flag. Nothing used to drive the flag back from the ENGINE: when the real
    // playback could not continue (player error, source reload failure, the GPU compositor
    // falling back mid-playback, a decode stall) the engine stopped while the transport flag
    // stayed true - the button kept showing "playing" over a frozen frame, which is exactly the
    // reported "Play button active but the video is frozen after Retouch" symptom. Mirror the
    // MASTER CLOCK's real state back (the authority for "is anything actually moving" - the
    // ExoPlayer flag alone lies for audio-only or image-only timelines) so the UI can never
    // outlive the actual playback.
    viewModelScope.launch {
      engineController.timelineSyncManager.masterClock.isPlaying.collectLatest { clockPlaying ->
        if (_currentScreen.value != AppScreen.EDITOR) return@collectLatest
        if (clockPlaying) return@collectLatest
        // Intentional engine-side pauses are handled elsewhere: scrubbing owns the player
        // (resume decided by onScrubStop), the effect auto-preview owns its own ride-along,
        // trim preview runs its own player, and an end-of-timeline already pauses the
        // transport through onPlaybackEnded. Only a MISMATCH is repaired here.
        if (isSyncingFromPlayback) return@collectLatest
        if (timelineEngine.isScrubbing.value) return@collectLatest
        if (autoPreviewOwnsPlayback) return@collectLatest
        if (playbackEngine.isTrimPreview) return@collectLatest
        if (!timelineEngine.isPlaying.value) return@collectLatest
        // Grace window: a fresh play() passes through buffering/seek before the clock starts,
        // and the compositor's first decode takes a beat. collectLatest cancels this delay the
        // moment the clock state changes again (e.g. actually starts), so only a mismatch that
        // PERSISTS reaches the repair below - never a legitimate start.
        delay(transportMismatchGraceMs)
        if (engineController.timelineSyncManager.masterClock.isPlaying.value) return@collectLatest
        if (isSyncingFromPlayback || timelineEngine.isScrubbing.value || autoPreviewOwnsPlayback) return@collectLatest
        if (playbackEngine.isTrimPreview) return@collectLatest
        if (timelineEngine.isPlaying.value) {
          android.util.Log.w("StudioViewModel", "Master clock is not running while transport claims playing; syncing the transport flag")
          timelineEngine.pause()
        }
      }
    }

    // Sync seeking from timeline UI into playback engine
    viewModelScope.launch {
      timelineEngine.currentPositionMs.collectLatest { posMs ->
        if (_currentScreen.value == AppScreen.EDITOR) {
          try {
            if (!isSyncingFromPlayback && !timelineEngine.isPlaying.value && !timelineEngine.isScrubbing.value && !playbackEngine.isScrubbing) {
              playbackEngine.seekTo(posMs)
            }
          } catch (t: Throwable) {
            android.util.Log.w("StudioViewModel", "Playback seek error", t)
          }
        }
      }
    }

    // Periodic auto-save
    startAutoSave()
  }

  /**
   * Called when the activity leaves the foreground (ON_STOP).
   *
   * The preview clock is VSYNC driven, so backgrounded playback would keep decoding audio while
   * the playhead stands still — the two came back desynced. Pausing on background (instead of
   * letting ExoPlayer play audio focus games on its own) keeps clock and player together.
   */
  fun onAppBackgrounded() {
    try {
      if (timelineEngine.isPlaying.value) timelineEngine.pause()
      if (playbackEngineDelegate.isInitialized()) playbackEngine.pause()
    } catch (t: Throwable) {
      android.util.Log.w("StudioViewModel", "Background pause failed", t)
    }
  }

  /**
   * Drops the previous project's ExoPlayer / MediaCodec / VideoFrameProcessor so a dead
   * effect graph cannot paint every later session black.
   */
  private fun resetPlaybackForNewProject() {
    CropDraftRegistry.clearAll()
    com.example.engine.crop.CropEditSession.end()
    // Draft registries are PROCESS-WIDE singletons (not player state): a draft left live by the
    // previous project forced the GPU compositor on for the NEW project (the self-heal can't
    // fire — the registry is non-empty) and kept a stale draft keyed to a foreign clip id.
    // Clear them even when the playback engine is not initialized: this is exactly the state in
    // which they would otherwise survive (the early-return below skips every player call).
    runCatching { com.example.engine.effects.master.BodyEffectsDraftRegistry.clear() }
    runCatching { com.example.engine.effects.master.VideoEffectsDraftRegistry.clear() }
    runCatching { com.example.engine.effects.BodyWarpRegistry.clearDraft() }
    bodyDraftClipId = null
    bodyPresenceProbeJob?.cancel()
    bodyPresenceProbeJob = null
    _bodyPersonMissing.value = false
    cancelEffectPreviewRideAlong()
    if (!playbackEngineDelegate.isInitialized()) return
    try {
      playbackEngine.resetPlaybackSession()
    } catch (t: Throwable) {
      android.util.Log.w("StudioViewModel", "Playback session reset failed", t)
    }
  }

  fun navigateTo(screen: AppScreen) {
    if (screen != AppScreen.EDITOR && playbackEngineDelegate.isInitialized()) {
      playbackEngine.stopAudioEffectsAudition()
    }
    if (screen != AppScreen.EDITOR) {
      // Leaving the editor with the Filters sheet still open must not strand an uncommitted
      // look: commit it and drop the live override (which also hides the preview HUD).
      flushLiveLook()
      timelineEngine.pause()
      if (_currentScreen.value == AppScreen.EDITOR) {
        try {
          playbackEngine.pause()
        } catch (_: Throwable) {}
      }
    }
    _currentScreen.value = screen
    if (screen == AppScreen.EDITOR) {
      // Initialize the media pipeline immediately when the editor is opened.
      try {
        playbackEngine.updateTimeline(timelineEngine.timeline.value)
        playbackEngine.seekTo(timelineEngine.currentPositionMs.value)
        playbackEngine.prepareForEditorEntry()
      } catch (t: Throwable) {
        android.util.Log.w("StudioViewModel", "Editor entry playback initialization error", t)
      }
    }
  }

  fun seekTo(posMs: Long) {
    val safePos = posMs.coerceAtLeast(0L)
    if (timelineEngine.isPlaying.value) {
      timelineEngine.pause()
      playbackEngine.pause()
    }
    isSyncingFromPlayback = true
    try {
      timelineEngine.setPosition(safePos, snap = false)
    } finally {
      isSyncingFromPlayback = false
    }
    playbackEngine.seekTo(safePos)
  }

  /**
   * Publishes the latest Filters / Adjust / Video Quality values onto the
   * resident preview grading shader and persists them latest-wins. Does not
   * rebuild ExoPlayer, destroy the decoder, or seek.
   */
  fun publishLiveLook(clipId: String?, adjustments: VideoAdjustments, filter: FilterSettings) {
    val look = LivePreviewLook(clipId, adjustments, filter)
    _livePreviewLook.value = look
    if (playbackEngineDelegate.isInitialized()) {
      try {
        // publishLiveLook (not replaceTimelineLooks): the engine has to grade the clip the
        // look was applied to, then repaint the held frame. Publishing the playhead clip's
        // look instead was why off-screen / selected-clip edits appeared to do nothing.
        playbackEngine.publishLiveLook(look)
      } catch (t: Throwable) {
        android.util.Log.w("StudioViewModel", "Live look preview update failed", t)
      }
    }
    persistLookJob?.cancel()
    persistLookJob = viewModelScope.launch {
      delay(PreviewLookPolicy.LOOK_DEBOUNCE_MS)
      commitLiveLook()
    }
  }

  /**
   * Commits the pending look to the timeline and drops the live override.
   *
   * Clearing matters: [_livePreviewLook] also drives the on-preview "what is applied" HUD,
   * which must disappear when the Filters / Adjust / Video Quality sheet closes. The committed
   * timeline holds identical values, so the picture does not change.
   */
  fun flushLiveLook() {
    persistLookJob?.cancel()
    persistLookJob = null
    commitLiveLook()
    _livePreviewLook.value = null
  }


  private fun commitLiveLook() {
    val look = _livePreviewLook.value ?: return
    try {
      val tl = timelineEngine.timeline.value
      val clip = look.clipId?.let { id ->
        tl.videoClips.find { it.id == id } ?: tl.overlayClips.find { it.id == id }
      }
      val currentAdj = clip?.adjustments ?: tl.adjustments
      val currentFilter = clip?.filter ?: tl.filter
      if (currentAdj != look.adjustments) {
        if (!timelineEngine.updateClipAdjustments(look.adjustments, look.clipId)) {
          timelineEngine.updateAdjustments(look.adjustments)
        }
      }
      if (currentFilter != look.filter) {
        timelineEngine.updateFilter(look.filter, look.clipId)
      }
    } catch (t: Throwable) {
      android.util.Log.w("StudioViewModel", "Live look persist failed", t)
    }
  }

  /**
   * Re-applies LUT / VFX Media3 looks without reloading the decoder or seeking.
   * Color-matrix sliders must use [publishLiveLook] instead of this path.
   *
   * @param forceLook when true, the look apply step forces a graph rebuild even when the
   *   preview signature did not change. This is required for the Effect-tap path: the previous
   *   apply may have failed silently (the Media3 path can degrade to identity passthrough on
   *   some devices), and the re-tap is the recovery path. Slider drags pass false so they do
   *   not rebuild the graph on every tick.
   */
  fun refreshCurrentFrame(preferClipId: String? = null, forceLook: Boolean = false) {
    try {
      if (!playbackEngineDelegate.isInitialized()) return
      playbackEngine.replaceTimelineLooks(timelineEngine.timeline.value)
      playbackEngine.applyActiveLookToPlayers(force = forceLook, preferClipId = preferClipId)
      // LUT / VFX graph switches must repaint the held frame; applyActiveLookToPlayers only
      // does that when the graph id changed, which a value-only LUT tweak never is.
      playbackEngine.presentCurrentFrame(rebindSurface = false, force = true)
    } catch (t: Throwable) {
      android.util.Log.w("StudioViewModel", "Preview look refresh failed", t)
    }
  }

  /**
   * Moves the playhead onto [clip] when the filter/adjust was applied to a clip that is
   * not currently on screen, so the live preview shows the look immediately.
   */
  fun revealClipForLookPreview(clip: com.example.domain.model.VideoClip?) {
    val target = clip ?: return
    val pos = timelineEngine.currentPositionMs.value
    val onClip = pos >= target.timelineStartMs && pos < target.timelineStartMs + target.durationMs
    if (onClip) return
    val revealAt = target.timelineStartMs + minOf(80L, (target.durationMs / 2L).coerceAtLeast(0L))
    seekTo(revealAt)
  }

  fun seekToUs(posUs: Long) {
    seekTo(posUs / 1000L)
  }

  fun onScrubStart() {
    wasPlayingBeforeScrub = timelineEngine.isPlaying.value
    timelineEngine.startScrubbing()
    playbackEngine.startScrubbing()
  }

  fun onScrubProgress(posMs: Long) {
    // Any direct timeline touch/drag is an explicit seek gesture: pause first,
    // then publish the new master position. Never let the old play state resume it.
    if (!timelineEngine.isScrubbing.value) {
      timelineEngine.beginScrubbing()
    }
    isSyncingFromPlayback = true
    try {
      timelineEngine.setPosition(posMs, snap = false)
    } finally {
      isSyncingFromPlayback = false
    }
    playbackEngine.scrubTo(posMs)
  }

  fun onScrubStop(posMs: Long? = null) {
    val finalPos = (posMs ?: timelineEngine.currentPositionMs.value).coerceAtLeast(0L)
    val shouldResume = wasPlayingBeforeScrub
    wasPlayingBeforeScrub = false
    isSyncingFromPlayback = true
    try {
      timelineEngine.setPosition(finalPos, snap = false)
      timelineEngine.stopScrubbing()
    } finally {
      isSyncingFromPlayback = false
    }
    playbackEngine.stopScrubbing(finalPos)
    if (shouldResume) {
      timelineEngine.play()
    }
  }

  fun setActiveToolbarTab(tab: EditorToolbarTab?) {
    val previous = _activeToolbarTab.value
    _activeToolbarTab.value = tab
    if (previous == EditorToolbarTab.AUDIO_EFFECTS && tab != previous && playbackEngineDelegate.isInitialized()) {
      playbackEngine.stopAudioEffectsAudition()
    }
    // Crash-diagnosis breadcrumb (in-app Crash Report dialog): pins "panel opened" vs the
    // detection/engine work that follows, so a report that still mentions a Retouch crash
    // shows exactly how far the open path got.
    if (tab == EditorToolbarTab.RETOUCH && previous != EditorToolbarTab.RETOUCH) {
      com.example.diagnostics.CrashReport.breadcrumb("retouch: panel opened")
      // The preview overlay's "Live preview" pill is fed by REAL render feedback (the stage's
      // last preview pass) sampled here; it must run for the whole panel session.
      ensureRetouchPillPoller()
    }
    if (tab == EditorToolbarTab.MOTION_TRACKING || tab == EditorToolbarTab.AR_EFFECTS) {
      startLiveMotionDetection()
    } else if (previous == EditorToolbarTab.MOTION_TRACKING || previous == EditorToolbarTab.AR_EFFECTS) {
      stopLiveMotionDetection()
    }
    if (previous == EditorToolbarTab.STICKERS &&
      tab != EditorToolbarTab.STICKERS &&
      _motionTrackingState.value.pendingAttachment == AttachmentTarget.STICKER
    ) {
      _motionTrackingState.update { it.copy(pendingAttachment = null) }
    }
  }

  // Motion Tracking Engine & UI State
  val motionTrackerEngine = MotionTrackerEngine()
  private val _motionTrackingState = MutableStateFlow(MotionTrackingUiState())
  val motionTrackingState: StateFlow<MotionTrackingUiState> = _motionTrackingState.asStateFlow()
  private val trackingProgressController = com.example.engine.ai.TrackingProgressController()
  val trackingProgressState: StateFlow<com.example.engine.ai.TrackingProgressState> =
    trackingProgressController.state
  private val _pendingTrackedOverlayPick = MutableStateFlow(false)
  val pendingTrackedOverlayPick: StateFlow<Boolean> = _pendingTrackedOverlayPick.asStateFlow()
  private var trackingJob: Job? = null
  private var trackingAutoDismissJob: Job? = null
  private var liveDetectJob: Job? = null

  // --- Pause / Resume gate shared with the engine's analyze loop ---------------------------
  private val _trackingPaused = kotlinx.coroutines.flow.MutableStateFlow(false)

  // --- Tracking session undo/redo (track / correct / delete / smooth / target switches) ----
  private data class TrackingHistoryEntry(
    val activeResult: TrackingResult?,
    val activeTargetId: String?,
    val targets: List<TrackingResult>,
    val clipId: String?,
    val clipMotionTrackJson: String?
  )
  private val trackingUndoStack = ArrayDeque<TrackingHistoryEntry>()
  private val trackingRedoStack = ArrayDeque<TrackingHistoryEntry>()
  private var lastSmoothingHistoryPushMs = 0L

  /** Snapshot of the current tracking state for [trackingUndoStack] (oldest first). */
  private fun trackingHistoryEntry(): TrackingHistoryEntry {
    val state = _motionTrackingState.value
    val clip = getSelectedVideoClip()
    return TrackingHistoryEntry(
      activeResult = state.activeResult,
      activeTargetId = state.activeTargetId,
      targets = state.targets,
      clipId = clip?.id,
      clipMotionTrackJson = clip?.motionTrackJson
    )
  }

  private fun pushTrackingHistory() {
    trackingUndoStack.addLast(trackingHistoryEntry())
    if (trackingUndoStack.size > 25) trackingUndoStack.removeFirst()
    trackingRedoStack.clear()
    syncTrackingUndoFlags()
  }

  private fun syncTrackingUndoFlags() {
    _motionTrackingState.update {
      it.copy(canUndoTracking = trackingUndoStack.isNotEmpty(), canRedoTracking = trackingRedoStack.isNotEmpty())
    }
  }

  private fun restoreTrackingHistory(entry: TrackingHistoryEntry) {
    _motionTrackingState.update {
      it.copy(
        activeResult = entry.activeResult,
        activeTargetId = entry.activeTargetId,
        targets = entry.targets
      )
    }
    val clipId = entry.clipId
    if (clipId != null) {
      timelineEngine.setClipMotionTrack(clipId, entry.clipMotionTrackJson)
    }
    syncTrackingUndoFlags()
  }

  fun undoMotionTracking() {
    val entry = trackingUndoStack.removeLastOrNull() ?: return
    trackingRedoStack.addLast(trackingHistoryEntry())
    restoreTrackingHistory(entry)
    _motionTrackingState.update { it.copy(statusMessage = "Tracking edit undone") }
  }

  fun redoMotionTracking() {
    val entry = trackingRedoStack.removeLastOrNull() ?: return
    trackingUndoStack.addLast(trackingHistoryEntry())
    restoreTrackingHistory(entry)
    _motionTrackingState.update { it.copy(statusMessage = "Tracking edit redone") }
  }

  // --- Tracking controls: Start / Pause / Resume / Re-track --------------------------------

  fun pauseMotionTracking() {
    if (!_motionTrackingState.value.isTracking) return
    _trackingPaused.value = true
    trackingProgressController.setPaused(trackingProgressController.currentSessionId, true)
    _motionTrackingState.update { it.copy(isPaused = true, statusMessage = "Tracking paused") }
  }

  fun resumeMotionTracking() {
    if (!_trackingPaused.value) return
    _trackingPaused.value = false
    trackingProgressController.setPaused(trackingProgressController.currentSessionId, false)
    _motionTrackingState.update { it.copy(isPaused = false, statusMessage = "Tracking resumed") }
  }

  // --- Advanced settings (settings sheet) ---------------------------------------------------

  fun setTrackingAccuracyMode(mode: com.example.engine.ai.TrackingAccuracyMode) {
    _motionTrackingState.update {
      it.copy(settings = it.settings.copy(accuracyMode = mode, accuracyFps = mode.fps))
    }
  }

  fun updateLostTargetRecovery(enabled: Boolean) {
    _motionTrackingState.update { it.copy(settings = it.settings.copy(lostTargetRecovery = enabled)) }
  }

  fun updateSaveKeyframes(enabled: Boolean) {
    _motionTrackingState.update { it.copy(settings = it.settings.copy(saveKeyframesToTimeline = enabled)) }
  }

  // --- Multiple targets ----------------------------------------------------------------------

  /** Makes a stashed target the active track and re-persists it on the clip. */
  fun selectTrackingTarget(targetId: String) {
    val state = _motionTrackingState.value
    if (state.activeTargetId == targetId) return
    val target = state.targets.firstOrNull { it.targetId == targetId } ?: return
    pushTrackingHistory()
    val first = target.keyframes.first()
    _motionTrackingState.update {
      it.copy(
        activeResult = target,
        activeTargetId = targetId,
        targetRegion = TrackingSampler.boxFromCenter(
          first.centerX, first.centerY,
          (0.30f * first.scaleX).coerceIn(0.04f, 0.9f),
          (0.30f * first.scaleY).coerceIn(0.04f, 0.9f)
        ).clamped(),
        lockWidth = (0.30f * first.scaleX).coerceIn(0.04f, 0.9f),
        lockHeight = (0.30f * first.scaleY).coerceIn(0.04f, 0.9f),
        engineState = TrackingEngineState.COMPLETED,
        statusMessage = "Target selected — ${target.targetCategory.title}, ${target.keyframes.size} frames"
      )
    }
    getSelectedVideoClip()?.let { clip ->
      if (target.clipId == clip.id) persistClipMotionTrack(clip, target)
    }
  }

  /** Removes a stashed target from the session list. The active track is untouched. */
  fun removeTrackingTarget(targetId: String) {
    val state = _motionTrackingState.value
    if (state.targets.none { it.targetId == targetId }) return
    pushTrackingHistory()
    _motionTrackingState.update {
      it.copy(
        targets = it.targets.filterNot { t -> t.targetId == targetId },
        statusMessage = "Target removed"
      )
    }
  }

  /**
   * Bakes a completed track as position/scale/rotation keyframes onto the overlay layers
   * BOUND to this host + target lineage (sticker / text / image overlay) — **never onto the
   * video clip itself**. The video layer must keep its own independent transform; writing the
   * tracked path into the clip's keyframes made the whole video slide/scale/rotate after the
   * face during playback (the clip transform pipeline consumes keyframes as its own motion),
   * which is exactly the "video moves as if it were the sticker" bug.
   *
   * While a layer's trackBindJson binding is present the binding drives the pose every frame
   * (KeyframeInterpolator gives it priority), so the baked keyframes stay inert — no duplicate
   * transform. If the binding is later removed, the baked keyframes keep the recorded motion.
   * The layer's own binding flags/offsets are used so the baked path matches the composed pose.
   * Returns how many layers received keyframes.
   */
  private fun saveTrackingKeyframesToTimeline(host: VideoClip, result: TrackingResult): Int {
    if (result.keyframes.isEmpty()) return 0
    val tl = timelineEngine.timeline.value
    val otherTargets = _motionTrackingState.value.targets
      .map { it.targetId }.toSet() - result.targetId

    fun boundToThisTrack(encoded: String?): OverlayTrackBinding? {
      val binding = OverlayTrackCodec.decode(encoded) ?: return null
      val sameHost = binding.hostClipId == host.id ||
        (binding.hostUri.isNotBlank() && binding.hostUri == host.uri)
      if (!sameHost) return null
      if (binding.targetId.isNotBlank() && binding.targetId in otherTargets) return null
      return binding
    }

    fun bake(binding: OverlayTrackBinding, layerStartMs: Long): List<ClipKeyframe> =
      com.example.engine.integration.KeyframeAnimationEngine.convertTrackingResultToClipKeyframes(
        trackingResult = result,
        clipStartTimelineMs = layerStartMs,
        followPosition = binding.followPosition,
        followScale = binding.followScale,
        followRotation = binding.followRotation,
        offsetX = binding.offsetX,
        offsetY = binding.offsetY,
        hostClip = host,
        layerTimelineStartMs = layerStartMs
      )

    var baked = 0
    tl.stickerClips.forEach { clip ->
      val binding = boundToThisTrack(clip.trackBindJson) ?: return@forEach
      val keys = bake(binding, clip.timelineStartMs)
      if (keys.isNotEmpty()) {
        timelineEngine.updateStickerClip(clip.copy(keyframes = keys))
        baked++
      }
    }
    tl.textClips.forEach { clip ->
      val binding = boundToThisTrack(clip.trackBindJson) ?: return@forEach
      val keys = bake(binding, clip.timelineStartMs)
      if (keys.isNotEmpty()) {
        timelineEngine.updateTextClip(clip.copy(keyframes = keys))
        baked++
      }
    }
    tl.overlayClips.forEach { clip ->
      val binding = boundToThisTrack(clip.trackBindJson) ?: return@forEach
      val keys = bake(binding, clip.timelineStartMs)
      if (keys.isNotEmpty()) {
        timelineEngine.updateOverlayClip(clip.copy(keyframes = keys))
        baked++
      }
    }
    return baked
  }

  private fun scheduleTrackingProgressAutoDismiss(sessionId: Long) {
    trackingAutoDismissJob?.cancel()
    trackingAutoDismissJob = viewModelScope.launch {
      delay(550L)
      trackingProgressController.dismissIfCompleted(sessionId)
    }
  }

  fun resetMotionTracking() {
    trackingAutoDismissJob?.cancel()
    trackingAutoDismissJob = null
    trackingJob?.cancel()
    trackingJob = null
    _trackingPaused.value = false
    _pendingTrackedOverlayPick.value = false
    trackingProgressController.reset()
    val clip = getSelectedVideoClip()
    if (clip != null) {
      MotionTrackingCache.invalidateClip(clip.id)
      timelineEngine.setClipMotionTrack(clip.id, null)
    }
    trackingUndoStack.clear()
    trackingRedoStack.clear()
    _motionTrackingState.value = MotionTrackingUiState(
      activeCategory = _motionTrackingState.value.activeCategory,
      targetRegion = NormalizedRect.DEFAULT_CENTER,
      settings = _motionTrackingState.value.settings,
      engineState = TrackingEngineState.IDLE
    )
  }

  fun setTrackingCategory(category: TrackingCategory) {
    _motionTrackingState.update {
      it.copy(activeCategory = category, errorMessage = null, liveDetections = emptyList(), selectedLiveId = null)
    }
    // Pre-warm only the detectors this chip needs, so switching to Face/Body/Object has
    // warm models by the time live detection and Start Tracking run (pool no-ops if done).
    warmMotionDetectors(category)
  }

  fun updateTrackingRegion(region: NormalizedRect) {
    _motionTrackingState.update { it.copy(targetRegion = region.clamped()) }
  }

  fun cancelMotionTracking() {
    trackingAutoDismissJob?.cancel()
    trackingAutoDismissJob = null
    trackingJob?.cancel()
    trackingJob = null
    _trackingPaused.value = false
    trackingProgressController.cancelActiveSession()
    _motionTrackingState.update {
      it.copy(
        isTracking = false,
        isPaused = false,
        engineState = TrackingEngineState.CANCELLED,
        statusMessage = "Tracking cancelled by user",
        progress = 0f
      )
    }
  }

  fun startMotionTracking(
    category: TrackingCategory = _motionTrackingState.value.activeCategory,
    isForward: Boolean = true,
    range: TrackRange = if (isForward) TrackRange.FORWARD else TrackRange.BACKWARD,
    keepLineage: Boolean = false
  ) {
    val activeClip = getSelectedVideoClip()
    if (activeClip == null) {
      _motionTrackingState.update {
        it.copy(
          errorMessage = "No video clip selected on timeline. Please add or select a clip first.",
          statusMessage = "Select a clip to track"
        )
      }
      return
    }

    trackingAutoDismissJob?.cancel()
    trackingAutoDismissJob = null
    trackingJob?.cancel()
    // Keep any previously completed track so several targets can coexist; each one stays
    // selectable/attachable from the settings sheet. A fresh Start always begins a NEW
    // lineage (Re-track keeps the current one) so bound layers refresh correctly.
    pushTrackingHistory()
    val previous = _motionTrackingState.value
    val stash = previous.activeResult?.takeIf { result ->
      !keepLineage && result.keyframes.isNotEmpty() && result.clipId == activeClip.id &&
        previous.targets.none { it.targetId == result.targetId }
    }
    _trackingPaused.value = false
    val initialOp = com.example.engine.ai.TrackingOperationType.forCategory(
      category = category,
      engineState = TrackingEngineState.DETECTING
    )
    val sessionId = trackingProgressController.startSession(initialOp)
    trackingJob = viewModelScope.launch(Dispatchers.Default) {
      val region = MotionTrackingAttach.pickLockRegion(_motionTrackingState.value)
      if (!trackingProgressController.isCurrentSession(sessionId)) return@launch
      _motionTrackingState.update {
        it.copy(
          isTracking = true,
          isPaused = false,
          engineState = TrackingEngineState.DETECTING,
          progress = 0f,
          statusMessage = "Detecting ${category.title.lowercase()}...",
          errorMessage = null,
          activeCategory = category,
          targetRegion = region,
          lockWidth = region.width,
          lockHeight = region.height,
          targets = if (stash != null) it.targets + stash else it.targets,
          activeTargetId = if (keepLineage) it.activeTargetId else null
        )
      }

      try {
        warmMotionDetectors(category)
        val currentPlayheadMs = timelineEngine.currentPositionMs.value
        val playheadSourceUs = activeClip.timelineToSourceMs(currentPlayheadMs) * 1000L
        val sourceStartUs = activeClip.sourceStartMs * 1000L
        val sourceEndUs = activeClip.sourceEndMs * 1000L
        val startUs: Long
        val durationUs: Long
        when (range) {
          TrackRange.FORWARD -> {
            startUs = playheadSourceUs.coerceIn(sourceStartUs, sourceEndUs)
            durationUs = (sourceEndUs - startUs).coerceAtLeast(100_000L)
          }
          TrackRange.BACKWARD -> {
            startUs = sourceStartUs
            durationUs = (playheadSourceUs - sourceStartUs).coerceAtLeast(100_000L)
          }
          TrackRange.FULL -> {
            startUs = sourceStartUs
            durationUs = (sourceEndUs - sourceStartUs).coerceAtLeast(100_000L)
          }
        }

        val settings = _motionTrackingState.value.settings.copy(
          trackForward = range != TrackRange.BACKWARD,
          trackBackward = range != TrackRange.FORWARD,
          clipSourceStartUs = sourceStartUs
        )

        // The engine's final progress message carries the REAL failure reason
        // (frame decode failed / detector error / scanned N frames). Surface it
        // instead of the generic per-category string.
        var lastEngineMessage = ""

        val result = motionTrackerEngine.analyzeMotion(
          context = getApplication(),
          videoUri = activeClip.uri,
          targetClipId = activeClip.id,
          initialBox = region,
          startUs = startUs,
          durationUs = durationUs,
          category = category,
          settings = settings,
          isPaused = { _trackingPaused.value },
          onProgress = { p, msg, state ->
            if (!trackingProgressController.isCurrentSession(sessionId)) return@analyzeMotion
            lastEngineMessage = msg
            when (state) {
              TrackingEngineState.FAILED -> trackingProgressController.failSession(sessionId)
              TrackingEngineState.CANCELLED -> trackingProgressController.cancelSession(sessionId)
              TrackingEngineState.COMPLETED -> {
                // Hold at <= 99% until result persistence & keyframe baking finish below.
                trackingProgressController.updateProgress(
                  sessionId = sessionId,
                  operationType = com.example.engine.ai.TrackingOperationType.forCategory(
                    category,
                    TrackingEngineState.TRACKING
                  ),
                  rawProgress = 0.99f,
                  isPaused = _trackingPaused.value
                )
              }
              else -> {
                trackingProgressController.updateProgress(
                  sessionId = sessionId,
                  operationType = com.example.engine.ai.TrackingOperationType.forCategory(category, state),
                  rawProgress = p,
                  isPaused = _trackingPaused.value
                )
              }
            }
            _motionTrackingState.update {
              val next = when (state) {
                TrackingEngineState.FAILED, TrackingEngineState.CANCELLED -> it.progress
                TrackingEngineState.COMPLETED -> 0.99f
                else -> maxOf(it.progress, p.coerceIn(0f, 0.99f))
              }
              it.copy(progress = next.coerceIn(0f, 1f), statusMessage = msg, engineState = state)
            }
          },
          onPartial = { keys ->
            if (!trackingProgressController.isCurrentSession(sessionId)) return@analyzeMotion
            if (keys.size >= 2) {
              val partial = TrackingResult(
                targetId = "partial_${activeClip.id}",
                clipId = activeClip.id,
                startTimestampUs = startUs,
                endTimestampUs = startUs + durationUs,
                keyframes = keys,
                targetCategory = category
              )
              _motionTrackingState.update { it.copy(activeResult = partial) }
            }
          }
        )

        if (!trackingProgressController.isCurrentSession(sessionId)) return@launch

        // Stable lineage: a re-track of the active target reuses its id so bound layers
        // refresh onto the improved path; a fresh track keeps its new engine-assigned id.
        val lineageId = _motionTrackingState.value.activeTargetId
        val finalResult = if (lineageId != null) result.copy(targetId = lineageId) else result

        // Keyframes from the tracked path go ONLY to the bound overlay layers (never the
        // video clip — that made the whole video follow the face during playback).
        var bakedKeyframeLayers = 0
        val succeeded = finalResult.keyframes.isNotEmpty()
        if (succeeded) {
          if (lineageId == null) {
            _motionTrackingState.update { it.copy(activeTargetId = finalResult.targetId) }
          }
          timelineEngine.setClipMotionTrack(activeClip.id, MotionTrackCodec.encode(finalResult))
          refreshBoundLayerTracks(activeClip, finalResult)
          if (_motionTrackingState.value.settings.saveKeyframesToTimeline) {
            bakedKeyframeLayers = saveTrackingKeyframesToTimeline(activeClip, finalResult)
          }
        }

        val session = result.keyframes.lastOrNull()?.let { last ->
          TrackingSession(
            sessionId = finalResult.targetId,
            targetCategory = category,
            targetId = finalResult.targetId,
            startTimestampUs = result.startTimestampUs,
            endTimestampUs = result.endTimestampUs,
            currentTimeUs = last.timestampUs,
            confidence = result.averageConfidence,
            boundingBox = TrackingSampler.boxFromCenter(
              last.centerX, last.centerY,
              region.width * last.scaleX, region.height * last.scaleY
            ),
            centerX = last.centerX,
            centerY = last.centerY,
            width = region.width * last.scaleX,
            height = region.height * last.scaleY,
            rotation = last.rotationDeg,
            scale = last.scaleX,
            landmarks = last.landmarkPoints,
            state = if (succeeded) TrackingEngineState.COMPLETED else TrackingEngineState.FAILED,
            keyframes = result.keyframes
          )
        }

        if (succeeded) {
          _motionTrackingState.update {
            it.copy(
              isTracking = false,
              isPaused = false,
              engineState = TrackingEngineState.COMPLETED,
              activeResult = finalResult,
              activeSession = session,
              progress = 1.0f,
              keyframesSavedToLayers = bakedKeyframeLayers,
              detectedFaceCount = if (category == TrackingCategory.FACE) 1 else it.detectedFaceCount,
              detectedBodyCount = if (category == TrackingCategory.BODY) 1 else it.detectedBodyCount,
              detectedPointsCount = result.keyframes.size,
              statusMessage = "Tracked ${result.keyframes.size} frames"
            )
          }
          if (trackingProgressController.completeSession(sessionId)) {
            scheduleTrackingProgressAutoDismiss(sessionId)
          }
        } else {
          trackingProgressController.failSession(sessionId)
          _motionTrackingState.update {
            it.copy(
              isTracking = false,
              isPaused = false,
              engineState = TrackingEngineState.FAILED,
              activeResult = finalResult,
              activeSession = session,
              progress = 0f,
              keyframesSavedToLayers = 0,
              detectedPointsCount = 0,
              statusMessage = lastEngineMessage.ifBlank {
                when (category) {
                  TrackingCategory.FACE -> "No face detected in video"
                  TrackingCategory.BODY -> "No body pose detected in video"
                  TrackingCategory.OBJECT -> "No object locked — draw a box or tap a detection"
                  else -> "Not enough trackable detail in the selected area"
                }
              }
            )
          }
        }
      } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) {
          trackingProgressController.cancelSession(sessionId)
          if (trackingProgressController.isCurrentSession(sessionId)) {
            _motionTrackingState.update {
              it.copy(
                isTracking = false,
                isPaused = false,
                engineState = TrackingEngineState.CANCELLED,
                progress = 0f,
                statusMessage = "Tracking cancelled by user"
              )
            }
          }
        } else {
          android.util.Log.e("StudioViewModel", "Tracking failure", e)
          trackingProgressController.failSession(sessionId)
          if (trackingProgressController.isCurrentSession(sessionId)) {
            _motionTrackingState.update {
              it.copy(
                isTracking = false,
                isPaused = false,
                engineState = TrackingEngineState.FAILED,
                progress = 0f,
                errorMessage = "Tracking failed: ${e.localizedMessage ?: "Unknown error"}",
                statusMessage = "Tracking failed"
              )
            }
          }
        }
      }
    }
  }

  fun retrackCurrentTarget() {
    val activeClip = getSelectedVideoClip() ?: return
    val currentCat = _motionTrackingState.value.activeCategory
    MotionTrackingCache.invalidateClip(activeClip.id)
    startMotionTracking(currentCat, range = TrackRange.FULL, keepLineage = true)
  }

  fun selectLiveDetection(detection: LiveDetection) {
    val clip = getSelectedVideoClip()
    val playheadUs = clip?.let { it.timelineToSourceMs(timelineEngine.currentPositionMs.value) * 1000L } ?: 0L
    val seeded = clip?.let {
      MotionTrackingAttach.resultFromLive(
        clip = it,
        detections = listOf(detection),
        selectedId = detection.id,
        category = detection.category,
        playheadSourceUs = playheadUs,
        fallbackRegion = detection.box
      )
    }
    val nextResult = run {
      // Single snapshot: reading _motionTrackingState twice let the live-detection job (on
      // Dispatchers.Default) clear activeResult between the null-check and the !! deref.
      val snapshot = _motionTrackingState.value
      val keepFullTrack = snapshot.activeResult?.keyframes?.let { it.size > 3 } == true &&
        snapshot.engineState == TrackingEngineState.COMPLETED
      if (keepFullTrack) snapshot.activeResult else (seeded ?: snapshot.activeResult)
    }
    if (clip != null && nextResult != null && nextResult.keyframes.isNotEmpty()) {
      persistClipMotionTrack(clip, nextResult)
    }
    _motionTrackingState.update {
      it.copy(
        targetRegion = detection.box.clamped(),
        selectedLiveId = detection.id,
        lockWidth = detection.box.width,
        lockHeight = detection.box.height,
        statusMessage = "Locked ${detection.label}",
        errorMessage = null,
        activeResult = nextResult
      )
    }
  }

  fun updateFeatureMode(mode: MotionFeatureType) {
    _motionTrackingState.update {
      it.copy(settings = it.settings.copy(featureMode = mode))
    }
  }

  fun updateBodyRegion(region: BodyTrackingFeature) {
    _motionTrackingState.update {
      it.copy(settings = it.settings.copy(bodyRegion = region))
    }
  }

  fun updateFollowFlags(position: Boolean, scale: Boolean, rotation: Boolean) {
    _motionTrackingState.update {
      it.copy(
        settings = it.settings.copy(
          followPosition = position,
          followScale = scale,
          followRotation = rotation
        )
      )
    }
  }

  private fun startLiveMotionDetection() {
    if (liveDetectJob?.isActive == true) return
    // Warm the face models before the first live frame: an unwarmed detector's first
    // inferences exceed the live timeout and the overlay shows nothing for seconds.
    // Scoped + pooled: engine calls queue on the same mutex instead of racing it.
    warmMotionDetectors(TrackingCategory.FACE)
    liveDetectJob = viewModelScope.launch(Dispatchers.Default) {
      var lastUs = Long.MIN_VALUE
      var lastClip = ""
      var lastCat = TrackingCategory.ATTACH
      while (isActive) {
        val tab = _activeToolbarTab.value
        if (tab != EditorToolbarTab.MOTION_TRACKING && tab != EditorToolbarTab.AR_EFFECTS) break
        val state = _motionTrackingState.value
        if (state.isTracking) {
          delay(140)
          continue
        }
        val clip = getSelectedVideoClip()
        val cat = if (tab == EditorToolbarTab.AR_EFFECTS) {
          if (state.activeCategory == TrackingCategory.BODY) TrackingCategory.BODY else TrackingCategory.FACE
        } else {
          state.activeCategory
        }
        val trackable = cat == TrackingCategory.OBJECT ||
          cat == TrackingCategory.FACE ||
          cat == TrackingCategory.BODY ||
          cat == TrackingCategory.MOTION
        if (clip == null || !trackable) {
          if (state.liveDetections.isNotEmpty()) {
            _motionTrackingState.update { it.copy(liveDetections = emptyList()) }
          }
          delay(160)
          continue
        }
        val pos = timelineEngine.currentPositionMs.value
        val us = clip.timelineToSourceMs(pos) * 1000L
        val sameFrame = us == lastUs && clip.id == lastClip && cat == lastCat
        if (sameFrame && state.liveDetections.isNotEmpty()) {
          delay(90)
          continue
        }
        lastUs = us
        lastClip = clip.id
        lastCat = cat
        val detections = runCatching {
          motionTrackerEngine.detectLive(
            context = getApplication(),
            videoUri = clip.uri,
            timeUs = us,
            category = cat,
            region = state.targetRegion,
            settings = state.settings
          )
        }.getOrDefault(emptyList())
        _motionTrackingState.update {
          val playheadUs = clip.timelineToSourceMs(pos) * 1000L
          val seeded = if (it.activeResult == null && detections.isNotEmpty()) {
            MotionTrackingAttach.resultFromLive(
              clip = clip,
              detections = detections,
              selectedId = it.selectedLiveId,
              category = cat,
              playheadSourceUs = playheadUs,
              fallbackRegion = it.targetRegion
            )
          } else it.activeResult
          it.copy(
            liveDetections = detections,
            // Honest engine outcome for an empty pass: decode failure / detector error /
            // timeout — shown verbatim by the panel so "nothing on the overlay" is never
            // the only symptom (the silent-failure chain that hid the device bug).
            liveFailureMessage = if (detections.isEmpty()) motionTrackerEngine.lastLiveFailure else "",
            activeResult = seeded,
            detectedFaceCount = detections.count { d -> d.category == TrackingCategory.FACE },
            detectedBodyCount = detections.count { d -> d.category == TrackingCategory.BODY },
            detectedPointsCount = detections.sumOf { d ->
              if (d.category == TrackingCategory.MOTION) d.landmarks.size else 0
            },
            statusMessage = when {
              detections.isNotEmpty() && !it.isTracking &&
                (it.engineState != TrackingEngineState.COMPLETED) ->
                "Live: ${detections.joinToString { d -> d.label }}"
              else -> it.statusMessage
            }
          )
        }
        delay(70)
      }
    }
  }

  private fun stopLiveMotionDetection() {
    liveDetectJob?.cancel()
    liveDetectJob = null
    // Release the live loop's cached retrievers so they stop pinning the media file.
    runCatching { motionTrackerEngine.releaseLiveRetrievers() }
    _motionTrackingState.update { it.copy(liveDetections = emptyList()) }
  }

  /** Scoped one-time model warm-up: only the family the selected category needs, so the
   *  first live/analyze call never pays the model load inside its inference timeout.
   *  The pool serializes warm-up against every detector call, so this cannot race a
   *  detection and repeat calls for warmed families are no-ops. */
  private fun warmMotionDetectors(category: TrackingCategory) {
    val (face, body, objects) = when (category) {
      TrackingCategory.FACE -> Triple(true, false, false)
      TrackingCategory.BODY -> Triple(false, true, false)
      TrackingCategory.OBJECT, TrackingCategory.MOTION -> Triple(false, false, true)
      else -> Triple(true, false, true)
    }
    viewModelScope.launch(Dispatchers.Default) {
      runCatching { MlKitDetectorPool.warmUp(face = face, body = body, objects = objects) }
      android.util.Log.d("StudioViewModel", "Warmed motion detectors for $category")
    }
  }

  fun attachFaceEffect(effectType: EffectType) {
    attachTrackingToLayer(
      when (effectType) {
        EffectType.MOSAIC -> AttachmentTarget.EFFECT_MOSAIC
        else -> AttachmentTarget.EFFECT_BLUR
      }
    )
  }

  private fun encodeOverlayBinding(
    result: TrackingResult,
    hostClip: VideoClip,
    followPos: Boolean,
    followScale: Boolean,
    followRot: Boolean,
    extraOffsetX: Float = 0f,
    extraOffsetY: Float = 0f
  ): String {
    val settings = _motionTrackingState.value.settings
    val canvasAspect = timelineEngine.timeline.value.aspectRatio.ratio
    return OverlayTrackCodec.encode(
      OverlayTrackCodec.fromHost(
        result = result,
        host = hostClip,
        followPosition = followPos,
        followScale = followScale,
        followRotation = followRot,
        offsetX = settings.offsetX + extraOffsetX,
        offsetY = settings.offsetY + extraOffsetY,
        canvasAspect = canvasAspect
      )
    )
  }

  private fun trackedPoseAtPlayhead(result: TrackingResult, hostClip: VideoClip): OverlayTrackedPose {
    val binding = OverlayTrackCodec.fromHost(
      result = result,
      host = hostClip,
      followPosition = true,
      followScale = true,
      followRotation = true,
      offsetX = 0f,
      offsetY = 0f,
      canvasAspect = timelineEngine.timeline.value.aspectRatio.ratio
    )
    return OverlayTrackCodec.sample(
      binding = binding,
      timelinePosMs = timelineEngine.currentPositionMs.value,
      timeline = timelineEngine.timeline.value
    )
  }

  fun attachTrackingToLayer(
    target: AttachmentTarget,
    followPos: Boolean = true,
    followScale: Boolean = true,
    followRot: Boolean = true
  ) {
    val activeClip = getSelectedVideoClip()
    if (activeClip == null) {
      _motionTrackingState.update {
        it.copy(
          errorMessage = "Select a video clip first.",
          statusMessage = "Select a video clip first."
        )
      }
      return
    }
    val result = resolveAttachResult(activeClip)
    if (result == null || result.keyframes.isEmpty()) {
      _motionTrackingState.update {
        it.copy(
          errorMessage = "Detect a face, body, or object first, then attach.",
          statusMessage = "Detect a face, body, or object first, then attach."
        )
      }
      return
    }
    _motionTrackingState.update { it.copy(activeResult = result, errorMessage = null) }
    persistClipMotionTrack(activeClip, result)

    val layerStartMs = activeClip.sourceToTimelineMs(result.startTimestampUs / 1000L)
    val layerEndMs = activeClip.sourceToTimelineMs(result.endTimestampUs / 1000L)
    val clipDurationMs = (layerEndMs - layerStartMs).coerceAtLeast(1000L)
    val bindJson = encodeOverlayBinding(result, activeClip, followPos, followScale, followRot)
    val pose = trackedPoseAtPlayhead(result, activeClip)

    when (target) {
      AttachmentTarget.TEXT -> {
        val selectedText = timelineEngine.selectedElement.value as? SelectedTrackElement.Text
        if (selectedText != null) {
          val existing = timelineEngine.timeline.value.textClips.find { it.id == selectedText.clipId }
          if (existing != null) {
            val ox = existing.posX - pose.posX
            val oy = existing.posY - pose.posY
            timelineEngine.updateTextClip(
              existing.copy(
                trackBindJson = encodeOverlayBinding(result, activeClip, followPos, followScale, followRot),
                posX = ox,
                posY = oy,
                keyframes = emptyList()
              )
            )
            _motionTrackingState.update { it.copy(statusMessage = "Bound selected text to tracked target") }
            return
          }
        }
        val newTextClip = TextClip(
          id = UUID.randomUUID().toString(),
          text = "Tracked Text",
          timelineStartMs = layerStartMs,
          durationMs = clipDurationMs,
          posX = 0f,
          posY = 0f,
          trackBindJson = bindJson
        )
        timelineEngine.addTextClipObject(newTextClip)
        _motionTrackingState.update { it.copy(statusMessage = "Attached new text layer to tracking path") }
      }
      AttachmentTarget.STICKER -> {
        val selectedSticker = timelineEngine.selectedElement.value as? SelectedTrackElement.Sticker
        val existing = selectedSticker?.let { sel ->
          timelineEngine.timeline.value.stickerClips.find { it.id == sel.clipId }
        }
        if (existing != null) {
          timelineEngine.updateStickerClip(
            existing.copy(
              trackBindJson = bindJson,
              posX = existing.posX - pose.posX,
              posY = existing.posY - pose.posY,
              keyframes = emptyList()
            )
          )
          _motionTrackingState.update {
            it.copy(pendingAttachment = null, statusMessage = "Bound selected sticker to tracked target")
          }
        } else {
          requestTrackedStickerLibrary()
        }
      }
      AttachmentTarget.OVERLAY -> {
        val selected = timelineEngine.selectedElement.value
        val overlay = when (selected) {
          is SelectedTrackElement.Overlay ->
            timelineEngine.timeline.value.overlayClips.find { it.id == selected.clipId }
          is SelectedTrackElement.Video ->
            timelineEngine.timeline.value.overlayClips.find { it.id == selected.clipId }
          else -> null
        }
        if (overlay != null) {
          timelineEngine.updateOverlayClip(
            overlay.copy(
              trackBindJson = bindJson,
              cropOffsetX = overlay.cropOffsetX - pose.posX,
              cropOffsetY = overlay.cropOffsetY - pose.posY,
              keyframes = emptyList()
            )
          )
          _motionTrackingState.update {
            it.copy(pendingAttachment = null, statusMessage = "Attached overlay layer to tracking path")
          }
        } else {
          requestTrackedOverlayPicker()
        }
      }
      AttachmentTarget.EFFECT_BLUR -> {
        attachTrackedRegionEffect(EffectType.BLUR, activeClip, result, bindJson, layerStartMs, clipDurationMs, followRot)
      }
      AttachmentTarget.EFFECT_MOSAIC -> {
        attachTrackedRegionEffect(EffectType.MOSAIC, activeClip, result, bindJson, layerStartMs, clipDurationMs, followRot)
      }
      AttachmentTarget.EFFECT -> {
        val selectedEffect = timelineEngine.selectedElement.value as? SelectedTrackElement.Effect
        val existing = selectedEffect?.let { sel ->
          timelineEngine.timeline.value.effectClips.find { it.id == sel.clipId }
        }
        if (existing != null) {
          timelineEngine.updateEffectClip(existing.copy(trackBindJson = bindJson, keyframes = emptyList()))
          bindHostMask(activeClip, result, bindJson, followRot)
          _motionTrackingState.update { it.copy(statusMessage = "Attached selected effect to tracking path") }
        } else {
          attachTrackedRegionEffect(EffectType.BLUR, activeClip, result, bindJson, layerStartMs, clipDurationMs, followRot)
        }
      }
      AttachmentTarget.MASK -> {
        bindHostMask(activeClip, result, bindJson, followRot)
        _motionTrackingState.update { it.copy(statusMessage = "Attached clip mask to tracked target") }
      }
      AttachmentTarget.TRANSFORM -> {
        timelineEngine.setClipTrackBind(activeClip.id, bindJson)
        timelineEngine.updateClipKeyframes(activeClip.id, emptyList())
        _motionTrackingState.update { it.copy(statusMessage = "Attached transform to tracked target") }
      }
    }
  }

  fun consumeTrackedOverlayPickRequest() {
    _pendingTrackedOverlayPick.value = false
  }

  fun cancelPendingTrackedAttachment() {
    _pendingTrackedOverlayPick.value = false
    _motionTrackingState.update { it.copy(pendingAttachment = null) }
  }

  private fun requestTrackedOverlayPicker() {
    _motionTrackingState.update {
      it.copy(
        pendingAttachment = AttachmentTarget.OVERLAY,
        statusMessage = "Select an image overlay",
        errorMessage = null
      )
    }
    _pendingTrackedOverlayPick.value = true
  }

  private fun requestTrackedStickerLibrary() {
    _motionTrackingState.update {
      it.copy(
        pendingAttachment = AttachmentTarget.STICKER,
        statusMessage = "Select a sticker",
        errorMessage = null
      )
    }
    setActiveToolbarTab(EditorToolbarTab.STICKERS)
  }

  /**
   * Adds a gallery-picked image/video as a tracked overlay. Returns false when there is
   * no tracking data or the URI is empty — the caller must not create a placeholder clip.
   */
  fun addTrackedOverlayFromPersistedMedia(
    uri: String,
    name: String,
    isVideo: Boolean,
    durationMs: Long,
    width: Int,
    height: Int,
    rotationDegrees: Int,
    frameRate: Float,
    mimeType: String,
    hasAudio: Boolean
  ): Boolean {
    if (uri.isBlank()) {
      cancelPendingTrackedAttachment()
      return false
    }
    val activeClip = getSelectedVideoClip()
    val result = activeClip?.let { resolveAttachResult(it) }
    if (activeClip == null || result == null || result.keyframes.isEmpty()) {
      cancelPendingTrackedAttachment()
      _motionTrackingState.update {
        it.copy(
          errorMessage = "Detect a face, body, or object first, then attach.",
          statusMessage = "Detect a face, body, or object first, then attach."
        )
      }
      return false
    }
    persistClipMotionTrack(activeClip, result)
    val settings = _motionTrackingState.value.settings
    val layerStartMs = activeClip.sourceToTimelineMs(result.startTimestampUs / 1000L)
    val layerEndMs = activeClip.sourceToTimelineMs(result.endTimestampUs / 1000L)
    val trackDurationMs = (layerEndMs - layerStartMs).coerceAtLeast(1000L)
    val layerDuration = if (isVideo && durationMs > 0L) {
      minOf(durationMs, trackDurationMs).coerceAtLeast(1000L)
    } else {
      trackDurationMs
    }
    val bindJson = encodeOverlayBinding(
      result, activeClip, settings.followPosition, settings.followScale, settings.followRotation
    )
    timelineEngine.addOverlayClip(
      uri = uri,
      name = name,
      isVideo = isVideo,
      startTimeMs = layerStartMs,
      durationMs = layerDuration,
      scale = 0.45f,
      posX = 0f,
      posY = 0f,
      width = width,
      height = height,
      rotationDegrees = rotationDegrees,
      frameRate = frameRate,
      mimeType = mimeType,
      hasAudio = hasAudio
    )
    val createdId = (timelineEngine.selectedElement.value as? SelectedTrackElement.Overlay)?.clipId
    val created = timelineEngine.timeline.value.overlayClips.find { it.id == createdId }
    if (created != null) {
      timelineEngine.updateOverlayClip(
        created.copy(trackBindJson = bindJson, keyframes = emptyList())
      )
    }
    _pendingTrackedOverlayPick.value = false
    _motionTrackingState.update {
      it.copy(
        pendingAttachment = null,
        activeResult = result,
        statusMessage = "Attached overlay to tracking path",
        errorMessage = null
      )
    }
    return true
  }

  /**
   * Binds a sticker just added from the library to the pending track.
   * Returns false when Overlay/Sticker attach is not waiting so the library keeps its normal add.
   */
  fun bindPendingTrackedSticker(sticker: StickerClip): Boolean {
    if (_motionTrackingState.value.pendingAttachment != AttachmentTarget.STICKER) return false
    val activeClip = getSelectedVideoClip()
    val result = activeClip?.let { resolveAttachResult(it) }
    if (activeClip == null || result == null || result.keyframes.isEmpty()) {
      cancelPendingTrackedAttachment()
      return false
    }
    persistClipMotionTrack(activeClip, result)
    val settings = _motionTrackingState.value.settings
    val layerStartMs = activeClip.sourceToTimelineMs(result.startTimestampUs / 1000L)
    val layerEndMs = activeClip.sourceToTimelineMs(result.endTimestampUs / 1000L)
    val clipDurationMs = (layerEndMs - layerStartMs).coerceAtLeast(1000L)
    val bindJson = encodeOverlayBinding(
      result, activeClip, settings.followPosition, settings.followScale, settings.followRotation
    )
    timelineEngine.updateStickerClip(
      sticker.copy(
        timelineStartMs = layerStartMs,
        durationMs = clipDurationMs,
        posX = 0f,
        posY = 0f,
        scale = 1f,
        rotation = 0f,
        keyframes = emptyList(),
        trackBindJson = bindJson
      )
    )
    _motionTrackingState.update {
      it.copy(
        pendingAttachment = null,
        activeResult = result,
        statusMessage = "Attached sticker to tracking path",
        errorMessage = null
      )
    }
    setActiveToolbarTab(EditorToolbarTab.MOTION_TRACKING)
    return true
  }

  private fun refreshBoundLayerTracks(host: VideoClip, result: TrackingResult) {
    if (result.keyframes.isEmpty()) return
    // Multi-target: layers bound to a DIFFERENT stashed target on this host must keep
    // following their own path — only the bindings of the active lineage rebind.
    val otherTargets = _motionTrackingState.value.targets
      .map { it.targetId }.toSet() - result.targetId
    val tl = timelineEngine.timeline.value
    tl.textClips.forEach { clip ->
      val next = OverlayTrackCodec.rebindHost(clip.trackBindJson, result, host, otherTargets)
      if (next != clip.trackBindJson) timelineEngine.updateTextClip(clip.copy(trackBindJson = next))
    }
    tl.stickerClips.forEach { clip ->
      val next = OverlayTrackCodec.rebindHost(clip.trackBindJson, result, host, otherTargets)
      if (next != clip.trackBindJson) timelineEngine.updateStickerClip(clip.copy(trackBindJson = next))
    }
    tl.overlayClips.forEach { clip ->
      val next = OverlayTrackCodec.rebindHost(clip.trackBindJson, result, host, otherTargets)
      if (next != clip.trackBindJson) timelineEngine.updateOverlayClip(clip.copy(trackBindJson = next))
    }
    tl.effectClips.forEach { clip ->
      val next = OverlayTrackCodec.rebindHost(clip.trackBindJson, result, host, otherTargets)
      if (next != clip.trackBindJson) timelineEngine.updateEffectClip(clip.copy(trackBindJson = next))
    }
    val liveHost = timelineEngine.timeline.value.videoClips.find { it.id == host.id } ?: host
    val hostBind = OverlayTrackCodec.rebindHost(liveHost.trackBindJson, result, liveHost)
    if (hostBind != liveHost.trackBindJson) {
      timelineEngine.setClipTrackBind(liveHost.id, hostBind)
    }
    val maskBind = OverlayTrackCodec.rebindHost(liveHost.mask.trackBindJson, result, liveHost)
    if (maskBind != liveHost.mask.trackBindJson) {
      timelineEngine.setClipMask(liveHost.id, liveHost.mask.copy(trackBindJson = maskBind))
    }
  }

  private fun attachTrackedRegionEffect(
    type: EffectType,
    host: VideoClip,
    result: TrackingResult,
    bindJson: String,
    layerStartMs: Long,
    clipDurationMs: Long,
    followRot: Boolean
  ) {
    val created = timelineEngine.addEffectClip(type, targetClipId = host.id)
    timelineEngine.updateEffectClip(
      created.copy(
        timelineStartMs = layerStartMs,
        durationMs = clipDurationMs,
        trackBindJson = bindJson,
        keyframes = emptyList(),
        targetClipId = host.id
      )
    )
    bindHostMask(host, result, bindJson, followRot)
    _motionTrackingState.update {
      it.copy(statusMessage = "Attached ${type.displayName.lowercase()} to tracked target")
    }
  }

  private fun bindHostMask(host: VideoClip, result: TrackingResult, bindJson: String, followRot: Boolean) {
    val first = result.keyframes.first()
    val mask = host.mask.copy(
      enabled = true,
      shape = if (host.mask.shape == MaskShape.NONE) MaskShape.RECTANGLE else host.mask.shape,
      posX = ((first.centerX - 0.5f) * 2f).coerceIn(-2f, 2f),
      posY = ((first.centerY - 0.5f) * 2f).coerceIn(-2f, 2f),
      width = (first.scaleX * 0.35f).coerceIn(0.08f, 1.5f),
      height = (first.scaleY * 0.35f).coerceIn(0.08f, 1.5f),
      rotation = if (followRot) first.rotationDeg else host.mask.rotation,
      followTracking = true,
      trackBindJson = bindJson
    )
    timelineEngine.setClipMask(host.id, mask)
  }

  fun toggleMotionPathVisibility() {
    _motionTrackingState.update {
      it.copy(showMotionPath = !it.showMotionPath)
    }
  }

  /** Result instance produced by the last smoothing pass, with the raw keyframes it started from. */
  private var lastSmoothedResult: TrackingResult? = null
  private var rawBeforeSmoothing: List<MotionKeyframe>? = null

  fun updateSmoothingFactor(factor: Float) {
    val clamped = factor.coerceIn(0f, 0.95f)
    // One history entry per drag gesture (800ms gap) instead of one per slider tick.
    val now = android.os.SystemClock.uptimeMillis()
    if (now - lastSmoothingHistoryPushMs > 800) {
      pushTrackingHistory()
    }
    lastSmoothingHistoryPushMs = now
    val curResult = _motionTrackingState.value.activeResult
    val newResult = if (curResult != null && curResult.keyframes.size > 2) {
      // Smooth the RAW tracking data, not the previous smoothing output: activeResult is
      // overwritten on every slider tick, so re-smoothing it compounded the filter N times
      // per drag. A result we did not produce ourselves (identity change) is fresh raw data.
      val rawKeyframes = if (curResult !== lastSmoothedResult) {
        curResult.keyframes
      } else {
        rawBeforeSmoothing ?: curResult.keyframes
      }
      rawBeforeSmoothing = rawKeyframes
      curResult.copy(keyframes = motionTrackerEngine.smoothKeyframes(rawKeyframes, clamped)).also {
        lastSmoothedResult = it
      }
    } else {
      curResult
    }
    if (newResult != null && newResult.keyframes.isNotEmpty()) {
      timelineEngine.setClipMotionTrack(newResult.clipId, MotionTrackCodec.encode(newResult))
    }
    _motionTrackingState.update {
      it.copy(
        settings = it.settings.copy(smoothingFactor = clamped),
        activeResult = newResult
      )
    }
  }

  fun updateSearchWindowFactor(factor: Float) {
    val clamped = factor.coerceIn(1.0f, 4.0f)
    _motionTrackingState.update {
      it.copy(settings = it.settings.copy(searchWindowFactor = clamped))
    }
  }

  fun manualCorrectionAtCurrentTime(currentPosMs: Long) {
    val curResult = _motionTrackingState.value.activeResult ?: return
    pushTrackingHistory()
    val clip = getSelectedVideoClip()
    val currentUs = if (clip != null) clip.timelineToSourceMs(currentPosMs) * 1000L else currentPosMs * 1000L
    val curRegion = _motionTrackingState.value.targetRegion

    val correctedKf = MotionKeyframe(
      timestampUs = currentUs,
      centerX = curRegion.centerX,
      centerY = curRegion.centerY,
      scaleX = (curRegion.width / 0.3f).coerceIn(0.1f, 5.0f),
      scaleY = (curRegion.height / 0.3f).coerceIn(0.1f, 5.0f),
      confidence = 1.0f
    )

    val updatedKeys = (curResult.keyframes.filterNot { kotlin.math.abs(it.timestampUs - currentUs) < 20_000L } + correctedKf)
      .sortedBy { it.timestampUs }

    val updatedResult = curResult.copy(keyframes = updatedKeys)
    timelineEngine.setClipMotionTrack(updatedResult.clipId, MotionTrackCodec.encode(updatedResult))
    _motionTrackingState.update {
      it.copy(
        activeResult = updatedResult,
        statusMessage = "Keyframe corrected at ${currentPosMs}ms"
      )
    }
  }

  fun deleteActiveTrackingData() {
    pushTrackingHistory()
    val activeClip = getSelectedVideoClip()
    if (activeClip != null) {
      MotionTrackingCache.invalidateClip(activeClip.id)
      timelineEngine.setClipMotionTrack(activeClip.id, null)
    }
    _motionTrackingState.update {
      it.copy(
        activeResult = null,
        activeTargetId = null,
        engineState = TrackingEngineState.IDLE,
        statusMessage = "Tracking data cleared",
        progress = 0f
      )
    }
  }

  fun createNewProject(
    name: String,
    aspectRatio: AspectRatio,
    resolution: Resolution,
    fps: FrameRate,
    initialMediaClips: List<VideoClip> = emptyList()
  ) {
    val projectId = UUID.randomUUID().toString()
    _activeProjectId.value = projectId
    _activeProjectName.value = name.ifBlank { "Project ${System.currentTimeMillis() % 10000}" }
    _activeAspectRatio.value = aspectRatio
    _activeResolution.value = resolution
    _activeFps.value = fps
    _activeSampleRate.value = 48000
    _activeCanvasColor.value = 0xFF000000
    _isCanvasConfiguredByMedia.value = initialMediaClips.isNotEmpty()

    // Timeline is completely empty: no video clips, text, audio clips, overlays, stickers, or any other media
    val initialTimeline = Timeline(
      videoClips = initialMediaClips,
      overlayClips = emptyList(),
      audioClips = emptyList(),
      textClips = emptyList(),
      stickerClips = emptyList(),
      effectClips = emptyList(),
      transitions = emptyList(),
      adjustments = VideoAdjustments(),
      filter = FilterSettings(),
      aspectRatio = aspectRatio,
      canvasBackgroundColor = 0xFF000000
    )

    resetPlaybackForNewProject()
    timelineEngine.setTimelineFps(fps.fps)
    timelineEngine.loadTimeline(initialTimeline)
    // TL-01: a brand-new project must start with an empty undo history; the loadTimeline entry
    // (and anything left over from the previously open project) must not survive the switch.
    timelineEngine.clearHistory()
    saveCurrentProject()
    _isCreatingProject.value = false
    com.example.diagnostics.CrashReport.breadcrumb("newProject: state+save ok, navigating to editor")
    navigateTo(AppScreen.EDITOR)
    checkMissingMedia()
  }

  /**
   * Authoritatively configures the project canvas (aspect ratio, resolution, fps)
   * based on the intrinsic dimensions and metadata of the first imported video.
   * Subsequent media imports do NOT alter the established canvas aspect ratio.
   */
  fun checkAndAutoConfigureCanvasFromMedia(
    width: Int,
    height: Int,
    rotationDegrees: Int = 0,
    frameRate: Float = 30f,
    force: Boolean = false
  ): Boolean {
    val clips = timelineEngine.timeline.value.videoClips
    // Authoritative rule: If canvas is already configured by media and has clips, and not forced, keep established canvas locked
    if (!force && _isCanvasConfiguredByMedia.value && clips.isNotEmpty()) {
      return false
    }

    val (effWidth, effHeight) = AspectRatio.resolveEffectiveDimensions(width, height, rotationDegrees)
    val detectedAspect = AspectRatio.fromDimensions(effWidth, effHeight)
    val detectedFps = when {
      frameRate >= 50f -> FrameRate.FPS_60
      // PAL 25 fps must be checked before the wider 24 fps band (23.5..26.5 fully contains
      // 24.5..26.0, which made the 25 fps branch unreachable).
      frameRate in 24.5f..26.0f -> FrameRate.FPS_25
      frameRate in 23.5f..26.5f -> FrameRate.FPS_24
      else -> FrameRate.FPS_30
    }
    val detectedResolution = when (detectedAspect) {
      AspectRatio.RATIO_9_16 -> if (effWidth >= 1440 || effHeight >= 2560) Resolution.RES_VERTICAL_2K else Resolution.RES_1080P
      AspectRatio.RATIO_1_1 -> if (effWidth >= 2000 || effHeight >= 2000) Resolution.RES_SQUARE_2K else Resolution.RES_1080P
      AspectRatio.RATIO_16_9, AspectRatio.RATIO_21_9 -> if (effWidth >= 3840 || effHeight >= 2160) Resolution.RES_4K else if (effWidth >= 2560) Resolution.RES_2K else Resolution.RES_1080P
      else -> Resolution.RES_1080P
    }

    _activeAspectRatio.value = detectedAspect
    _activeResolution.value = detectedResolution
    _activeFps.value = detectedFps
    _isCanvasConfiguredByMedia.value = true
    timelineEngine.setAspectRatio(detectedAspect)
    timelineEngine.setTimelineFps(detectedFps.fps)
    saveCurrentProject()
    android.util.Log.d("StudioViewModel", "Canvas auto-configured from first imported video: ${detectedAspect.label} (${effWidth}x${effHeight}) at ${detectedFps.fps}fps")
    return true
  }

  fun createProjectFromPickedVideo(
    uri: String,
    projectName: String? = null
  ) {
    createProjectWithAutoAspect(
      uris = listOf(uri),
      name = projectName ?: "Video Project",
      isVideo = true
    )
  }

  fun createProjectWithAutoAspect(
    uris: List<String>,
    name: String = "Video Project",
    isVideo: Boolean = true
  ) {
    viewModelScope.launch {
      val appContext = getApplication<Application>().applicationContext
      val clips = withContext(Dispatchers.IO) {
        val persistentUris = MediaPersistenceManager.persistMediaList(appContext, uris)
        var runningStart = 0L
        persistentUris.mapIndexed { index, uri ->
          val meta = com.example.engine.media.MediaMetadataHelper.extractMetadata(appContext, uri)
          val duration = meta.durationMs
          val clip = VideoClip(
            uri = uri,
            name = if (meta.isVideo) "Video ${index + 1}" else "Photo ${index + 1}",
            timelineStartMs = runningStart,
            durationMs = duration,
            sourceStartMs = 0L,
            sourceEndMs = duration,
            isVideo = meta.isVideo,
            width = meta.width,
            height = meta.height,
            naturalRotation = meta.rotationDegrees,
            frameRate = meta.frameRate,
            mimeType = meta.mimeType,
            hasAudio = meta.hasAudio
          )
          runningStart += duration
          clip
        }
      }

      val firstClip = clips.firstOrNull()
      val (effW, effH) = if (firstClip != null) {
        val rot = if (firstClip.naturalRotation != 0) firstClip.naturalRotation else firstClip.rotationDegrees
        AspectRatio.resolveEffectiveDimensions(firstClip.width, firstClip.height, rot)
      } else Pair(1920, 1080)

      val detectedAspect = if (firstClip != null) {
        AspectRatio.fromDimensions(effW, effH)
      } else AspectRatio.RATIO_16_9

      val detectedFps = if (firstClip != null) {
        when {
          firstClip.frameRate >= 50f -> FrameRate.FPS_60
          // PAL 25 fps before the wider 24 fps band (see checkAndAutoConfigureCanvasFromMedia).
          firstClip.frameRate in 24.5f..26.0f -> FrameRate.FPS_25
          firstClip.frameRate in 23.5f..26.5f -> FrameRate.FPS_24
          else -> FrameRate.FPS_30
        }
      } else FrameRate.FPS_30

      val detectedResolution = if (firstClip != null) {
        when (detectedAspect) {
          AspectRatio.RATIO_9_16 -> if (effW >= 1440 || effH >= 2560) Resolution.RES_VERTICAL_2K else Resolution.RES_1080P
          AspectRatio.RATIO_1_1 -> if (effW >= 2000 || effH >= 2000) Resolution.RES_SQUARE_2K else Resolution.RES_1080P
          AspectRatio.RATIO_16_9, AspectRatio.RATIO_21_9 -> if (effW >= 3840 || effH >= 2160) Resolution.RES_4K else if (effW >= 2560) Resolution.RES_2K else Resolution.RES_1080P
          else -> Resolution.RES_1080P
        }
      } else Resolution.RES_1080P

      createNewProject(
        name = name,
        aspectRatio = detectedAspect,
        resolution = detectedResolution,
        fps = detectedFps,
        initialMediaClips = clips
      )
    }
  }

  fun createProjectWithMedia(
    name: String,
    uris: List<String>,
    isVideo: Boolean = true,
    aspectRatio: AspectRatio? = null
  ) {
    if (aspectRatio == null) {
      createProjectWithAutoAspect(uris = uris, name = name, isVideo = isVideo)
    } else {
      _isCreatingProject.value = true
      viewModelScope.launch {
        val appContext = getApplication<Application>().applicationContext
        try {
          val clips = withContext(Dispatchers.IO) {
            val persistentUris = MediaPersistenceManager.persistMediaList(appContext, uris)
            var runningStart = 0L
            persistentUris.mapIndexed { index, uri ->
              val meta = com.example.engine.media.MediaMetadataHelper.extractMetadata(appContext, uri)
              val duration = meta.durationMs
              val clip = VideoClip(
                uri = uri,
                name = if (meta.isVideo) "Video ${index + 1}" else "Photo ${index + 1}",
                timelineStartMs = runningStart,
                durationMs = duration,
                sourceStartMs = 0L,
                sourceEndMs = duration,
                isVideo = meta.isVideo,
                width = meta.width,
                height = meta.height,
                naturalRotation = meta.rotationDegrees,
                frameRate = meta.frameRate,
                mimeType = meta.mimeType,
                hasAudio = meta.hasAudio
              )
              runningStart += duration
              clip
            }
          }
          createNewProject(
            name = name,
            aspectRatio = aspectRatio,
            resolution = Resolution.RES_1080P,
            fps = FrameRate.FPS_30,
            initialMediaClips = clips
          )
        } catch (t: Throwable) {
          // Without this the flag stayed true forever: one unreadable file left the UI showing
          // the "creating project" spinner permanently and every later new-project click dead.
          android.util.Log.e("StudioViewModel", "Project creation from media failed", t)
        } finally {
          _isCreatingProject.value = false
        }
      }
    }
  }

  private val _projectLoadError = MutableStateFlow<String?>(null)
  /** Non-null when the last project open failed because its stored data is unreadable. The project is left untouched. */
  val projectLoadError: StateFlow<String?> = _projectLoadError.asStateFlow()
  fun clearProjectLoadError() { _projectLoadError.value = null }

  fun loadProject(project: ProjectEntity) {
    // Parse first. If the stored data is unreadable, refuse to open it: opening an empty timeline here would let
    // autosave overwrite the user's real (merely unreadable) project.
    val parsedPackage = TimelineSerializer.fromPackageJson(project.timelineJson)
    val parsedTimeline = parsedPackage?.timeline ?: TimelineSerializer.fromJsonOrNull(project.timelineJson)
    if (parsedTimeline == null) {
      android.util.Log.e("StudioViewModel", "Refusing to open project ${project.id}: stored timeline data is unreadable")
      _projectLoadError.value = "This project's saved data could not be read, so it was not opened. Your original data has not been changed."
      return
    }
    _projectLoadError.value = null
    com.example.diagnostics.CrashReport.breadcrumb("loadProject: parsed ok, id=${project.id.take(8)}")
    resetPlaybackForNewProject()
    _activeProjectId.value = project.id
    _activeProjectName.value = project.name
    _activeAspectRatio.value = AspectRatio.values().find { it.label == project.aspectRatio } ?: AspectRatio.RATIO_9_16
    _activeResolution.value = Resolution.values().find { it.label == project.resolution } ?: Resolution.RES_1080P
    _activeFps.value = FrameRate.values().find { it.fps == project.fps } ?: FrameRate.FPS_30
    _activeSampleRate.value = project.sampleRate
    _activeCanvasColor.value = project.canvasColor

    val pkg = parsedPackage
    val appContext = getApplication<Application>().applicationContext
    val loadedTimeline = MediaPlayableUri.hydrateTimeline(appContext, parsedTimeline)
    if (pkg != null && pkg.settings.sampleRateHz > 0) {
      _activeSampleRate.value = pkg.settings.sampleRateHz
      _activeCanvasColor.value = pkg.settings.canvasBackgroundColor
      _activeAspectRatio.value = pkg.settings.aspectRatio
      _activeResolution.value = pkg.settings.resolution
      _activeFps.value = pkg.settings.fps
    }
    timelineEngine.setTimelineFps(_activeFps.value.fps)
    timelineEngine.setAspectRatio(_activeAspectRatio.value)
    timelineEngine.setCanvasBackgroundColor(_activeCanvasColor.value)
    timelineEngine.loadTimeline(loadedTimeline.copy(
      aspectRatio = _activeAspectRatio.value,
      canvasBackgroundColor = _activeCanvasColor.value
    ))
    val restoredPlayhead = (pkg?.settings?.playheadMs ?: 0L)
      .coerceIn(0L, loadedTimeline.totalDurationMs.coerceAtLeast(0L))
    if (restoredPlayhead > 0L) {
      timelineEngine.setPosition(restoredPlayhead, snap = false)
    }
    // TL-01: loadTimeline() records an undo entry whose "before" snapshot is the PREVIOUS
    // project's timeline. Without wiping, one Undo press would restore project A's timeline
    // into project B and the next autosave would corrupt project B's database row. Wipe the
    // full history (old project entries + the load entry) and start clean for this project.
    timelineEngine.clearHistory()
    _isCanvasConfiguredByMedia.value = loadedTimeline.videoClips.isNotEmpty()
    _saveState.value = ProjectSaveState(ProjectSaveStatus.SAVED, project.lastEditedTime)
    navigateTo(AppScreen.EDITOR)
    checkMissingMedia()
    persistLoadedProjectMedia()
  }

  /**
   * Copies any leftover PhotoPicker `content://` grants into app storage and reloads
   * the player so a later reopen still has video + audio.
   */
  private fun persistLoadedProjectMedia() {
    val projectId = _activeProjectId.value
    if (projectId.isBlank()) return
    viewModelScope.launch(Dispatchers.IO) {
      val current = timelineEngine.timeline.value
      val persisted = try {
        MediaPersistenceManager.persistTimelineMedia(getApplication(), current)
      } catch (t: Throwable) {
        android.util.Log.w("StudioViewModel", "persistTimelineMedia failed", t)
        return@launch
      }
      if (!MediaPlayableUri.hasUriChanges(current, persisted)) return@launch
      withContext(Dispatchers.Main) {
        if (_activeProjectId.value != projectId) return@withContext
        timelineEngine.replaceTimelineKeepingState(persisted)
        try {
          playbackEngine.updateTimeline(persisted)
          playbackEngine.seekTo(timelineEngine.currentPositionMs.value)
          playbackEngine.prepareForEditorEntry()
        } catch (t: Throwable) {
          android.util.Log.w("StudioViewModel", "Playback reload after media persist failed", t)
        }
        saveCurrentProject()
      }
    }
  }

  // Template Creator Mode
  private val _isTemplateCreatorMode = MutableStateFlow(false)
  val isTemplateCreatorMode: StateFlow<Boolean> = _isTemplateCreatorMode.asStateFlow()

  fun enterTemplateCreatorMode() {
    _isTemplateCreatorMode.value = true
    createNewProject(
      name = "Template Project ${System.currentTimeMillis() % 1000}",
      aspectRatio = AspectRatio.RATIO_9_16,
      resolution = Resolution.RES_1080P,
      fps = FrameRate.FPS_30
    )
  }

  fun exitTemplateCreatorMode() {
    _isTemplateCreatorMode.value = false
  }

  fun applyTemplate(
    template: VideoTemplate,
    mediaReplacements: Map<String, String> = emptyMap(),
    textReplacements: Map<String, String> = emptyMap()
  ) {
    _isTemplateCreatorMode.value = false
    com.example.data.firebase.FirebaseTemplateManager.recordTemplateUse(template.id, template.creatorId)
    val projectId = UUID.randomUUID().toString()
    _activeProjectId.value = projectId
    _activeProjectName.value = "${template.title} Project"
    _activeAspectRatio.value = template.aspectRatio
    _activeResolution.value = template.resolution
    _activeFps.value = template.fps
    _activeSampleRate.value = 48000
    _activeCanvasColor.value = 0xFF000000

    val generatedTimeline = template.createTimeline(mediaReplacements, textReplacements).copy(
      aspectRatio = template.aspectRatio,
      canvasBackgroundColor = 0xFF000000
    )
    timelineEngine.setTimelineFps(template.fps.fps)
    timelineEngine.setAspectRatio(template.aspectRatio)
    timelineEngine.setCanvasBackgroundColor(0xFF000000)
    timelineEngine.loadTimeline(generatedTimeline)
    // TL-01: a template creates a NEW project - drop the previous project's undo history so
    // Undo can never restore the prior project's timeline over the template (cross-project
    // data loss). createNewProject / loadProject / restoreCrashRecoverySession all do this.
    timelineEngine.clearHistory()
    _isCanvasConfiguredByMedia.value = true
    saveCurrentProject()
    navigateTo(AppScreen.EDITOR)
    checkMissingMedia()
  }

  fun saveCurrentProject(isManual: Boolean = false) {
    // TL-01: capture the whole (project id, timeline, metadata) snapshot synchronously BEFORE the
    // coroutine starts. An autosave fired just before a project switch must persist the OLD
    // project's timeline under the OLD project's id - never a mix of old id + new timeline
    // (cross-project data corruption). All reads here happen on the caller (Main) thread, so the
    // snapshot is atomic with respect to loadProject/createNewProject/restoreCrashRecoverySession.
    val id = _activeProjectId.value
    if (id.isBlank()) return
    val saveName = _activeProjectName.value
    val saveAspectRatio = _activeAspectRatio.value
    val saveResolution = _activeResolution.value
    val saveFps = _activeFps.value
    val saveSampleRate = _activeSampleRate.value
    val saveCanvasColor = _activeCanvasColor.value
    val currentTimeline = timelineEngine.timeline.value.copy(
      aspectRatio = saveAspectRatio,
      canvasBackgroundColor = saveCanvasColor
    )
    viewModelScope.launch {
      // A project without a single clip on any track (media, overlay, audio, text, sticker, shape,
      // effect) is blank: it is not written to the database, so a new project the user skipped /
      // left untouched never appears in the saved project list. The moment a track is added the
      // next save (edit, back, export or the 15 s autosave) persists it normally.
      if (!currentTimeline.hasAnyTrackContent) {
        _saveState.value = _saveState.value.copy(status = ProjectSaveStatus.UNSAVED)
        return@launch
      }
      _saveState.value = _saveState.value.copy(status = ProjectSaveStatus.SAVING)
      // File-existence checks and JSON serialization are blocking work: keep them off the main thread.
      val missingList = withContext(Dispatchers.IO) {
        MediaRelinkManager.detectMissingMedia(getApplication(), currentTimeline)
      }
      _missingMediaList.value = missingList

      // Real cover frame of this project (first decodable video/photo clip) for the project list.
      // A cover problem must never block saving the project itself.
      val thumbnailPath = withContext(Dispatchers.IO) {
        try {
          ProjectThumbnailManager.ensureThumbnail(getApplication<Application>(), id, currentTimeline)
        } catch (e: kotlinx.coroutines.CancellationException) {
          throw e
        } catch (e: Exception) {
          android.util.Log.w("StudioViewModel", "Project cover generation failed; saving without a cover", e)
          ""
        }
      }

      try {
        withContext(Dispatchers.Default) {
          repository.saveProject(
            id = id,
            name = saveName,
            durationMs = currentTimeline.totalDurationMs,
            thumbnailPath = thumbnailPath,
            aspectRatio = saveAspectRatio.label,
            resolution = saveResolution.label,
            fps = saveFps.fps,
            timeline = currentTimeline,
            isDraft = false,
            sampleRate = saveSampleRate,
            canvasColor = saveCanvasColor,
            hasMissingMedia = missingList.isNotEmpty(),
            playheadMs = timelineEngine.currentPositionMs.value
          )
        }
        _saveState.value = ProjectSaveState(ProjectSaveStatus.SAVED, System.currentTimeMillis())
      } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
      } catch (e: Exception) {
        // The repository throws before touching the stored project or the crash-recovery session,
        // so nothing was overwritten. Report "not saved" instead of claiming SAVED.
        android.util.Log.e("StudioViewModel", "Saving project $id failed; stored project and recovery snapshot left intact", e)
        _saveState.value = _saveState.value.copy(status = ProjectSaveStatus.UNSAVED)
      }
    }
  }

  fun manualSaveProject() {
    saveCurrentProject(isManual = true)
  }

  fun restoreCrashRecoverySession() {
    viewModelScope.launch {
      val session: CrashRecoveryEntity = repository.getActiveRecoverySession() ?: return@launch
      resetPlaybackForNewProject()
      val appContext = getApplication<Application>().applicationContext
      _activeProjectId.value = session.projectId.ifBlank { UUID.randomUUID().toString() }
      _activeProjectName.value = session.projectName.ifBlank { "Recovered Project" }
      val pkg = TimelineSerializer.fromPackageJson(session.timelineJson)
      if (pkg != null && (pkg.timeline.videoClips.isNotEmpty() || pkg.timeline.audioClips.isNotEmpty() || pkg.timeline.textClips.isNotEmpty())) {
        _activeAspectRatio.value = pkg.settings.aspectRatio
        _activeResolution.value = pkg.settings.resolution
        _activeFps.value = pkg.settings.fps
        _activeSampleRate.value = pkg.settings.sampleRateHz
        _activeCanvasColor.value = pkg.settings.canvasBackgroundColor
        timelineEngine.setTimelineFps(pkg.settings.fps.fps)
        timelineEngine.setAspectRatio(pkg.settings.aspectRatio)
        timelineEngine.setCanvasBackgroundColor(pkg.settings.canvasBackgroundColor)
        val hydrated = MediaPlayableUri.hydrateTimeline(appContext, pkg.timeline)
        timelineEngine.loadTimeline(hydrated.copy(
          aspectRatio = pkg.settings.aspectRatio,
          canvasBackgroundColor = pkg.settings.canvasBackgroundColor
        ))
        val recoveredPlayhead = pkg.settings.playheadMs.coerceIn(0L, hydrated.totalDurationMs.coerceAtLeast(0L))
        if (recoveredPlayhead > 0L) {
          timelineEngine.setPosition(recoveredPlayhead, snap = false)
        }
      } else {
        val recoveredTimeline = MediaPlayableUri.hydrateTimeline(
          appContext,
          TimelineSerializer.fromJson(session.timelineJson)
        )
        timelineEngine.setTimelineFps(_activeFps.value.fps)
        timelineEngine.setAspectRatio(_activeAspectRatio.value)
        timelineEngine.setCanvasBackgroundColor(_activeCanvasColor.value)
        timelineEngine.loadTimeline(recoveredTimeline)
      }
      // TL-01: crash-recovery restores a different session - the previous project's undo history
      // must not survive it, and the recovery load itself must not become an undo entry.
      timelineEngine.clearHistory()
      _saveState.value = ProjectSaveState(ProjectSaveStatus.UNSAVED, session.timestamp)
      navigateTo(AppScreen.EDITOR)
      checkMissingMedia()
      persistLoadedProjectMedia()
    }
  }

  fun discardCrashRecoverySession() {
    viewModelScope.launch {
      repository.clearCrashRecoverySession()
    }
  }

  fun restorePreviousProject() {
    viewModelScope.launch {
      val mostRecent = allProjects.value.firstOrNull()
      if (mostRecent != null) {
        loadProject(mostRecent)
      }
    }
  }

  fun reorderVideoClips(fromIndex: Int, toIndex: Int) {
    val clips = timelineEngine.timeline.value.videoClips
    if (fromIndex in clips.indices && toIndex in clips.indices && fromIndex != toIndex) {
      val movedClip = clips[fromIndex]
      val success = timelineEngine.reorderVideoClips(fromIndex, toIndex)
      if (success) {
        val updatedClips = timelineEngine.timeline.value.videoClips
        val newClip = updatedClips.find { it.id == movedClip.id }
        if (newClip != null) {
          timelineEngine.selectElement(SelectedTrackElement.Video(newClip.id))
          timelineEngine.setPosition(newClip.timelineStartMs)
          playbackEngine.seekTo(newClip.timelineStartMs)
        }
      }
    }
  }

  fun checkMissingMedia() {
    // TL-01: bind the whole check to the project that was active when it started; a project
    // switch during the IO scan must not stamp the old scan result onto the new project's row.
    val checkedProjectId = _activeProjectId.value
    viewModelScope.launch(Dispatchers.IO) {
      val missing = MediaRelinkManager.detectMissingMedia(getApplication(), timelineEngine.timeline.value)
      _missingMediaList.value = missing
      if (checkedProjectId.isNotBlank() && _activeProjectId.value == checkedProjectId) {
        repository.updateMissingMediaStatus(checkedProjectId, missing.isNotEmpty())
      }
    }
  }

  fun relinkMedia(clipId: String, newUri: String) {
    viewModelScope.launch(Dispatchers.IO) {
      val persistentUri = MediaPersistenceManager.persistMedia(getApplication(), newUri)
      val currentTimeline = timelineEngine.timeline.value
      val updated = MediaRelinkManager.relinkClip(getApplication(), currentTimeline, clipId, persistentUri)
      withContext(Dispatchers.Main) {
        timelineEngine.replaceTimelineKeepingState(updated)
        try {
          playbackEngine.updateTimeline(updated)
          playbackEngine.seekTo(timelineEngine.currentPositionMs.value)
        } catch (t: Throwable) {
          android.util.Log.w("StudioViewModel", "Playback reload after relink failed", t)
        }
        saveCurrentProject(isManual = true)
        checkMissingMedia()
      }
    }
  }

  fun renameProject(id: String, newName: String) {
    viewModelScope.launch {
      repository.renameProject(id, newName)
      if (_activeProjectId.value == id) {
        _activeProjectName.value = newName
      }
    }
  }

  fun duplicateProject(id: String) {
    viewModelScope.launch {
      val duplicated = repository.duplicateProject(id) ?: return@launch
      val coverPath = withContext(Dispatchers.IO) {
        ProjectThumbnailManager.copyThumbnail(getApplication<Application>(), id, duplicated.id)
      }
      if (coverPath.isNotBlank()) {
        repository.updateThumbnailPath(duplicated.id, coverPath)
      }
    }
  }

  // --- Precision Video Trimming (Media3) ---

  val trimPlaybackPosition = playbackEngine.trimPlaybackPositionMs

  fun previewClipTrim(clip: VideoClip, startMs: Long, endMs: Long, loop: Boolean = true) {
    // The trim tool plays its own clipped item in the shared player: stop the timeline
    // transport first, otherwise the master clock keeps commanding the same player.
    if (timelineEngine.isPlaying.value) timelineEngine.pause()
    playbackEngine.previewTrimRange(clip, startMs, endMs, loop)
  }

  fun seekTrimPreview(offsetFromStartMs: Long) {
    playbackEngine.seekTrimPreview(offsetFromStartMs)
  }

  fun seekTrimPreviewToSourceMs(sourceTimeMs: Long) {
    playbackEngine.seekTrimPreviewToSourceMs(sourceTimeMs)
  }

  fun stepTrimFrame(forward: Boolean) {
    playbackEngine.stepTrimFrame(forward)
  }

  fun toggleTrimPlayPause() {
    playbackEngine.toggleTrimPlayPause()
  }

  fun exitTrimPreview() {
    playbackEngine.exitTrimPreview()
  }

  fun beginMoveClip(clipId: String) {
    timelineEngine.beginContinuousAction(TimelineActionType.MOVE_CLIP, "Move Clip", clipId)
  }

  fun endMoveClip() {
    timelineEngine.endContinuousAction()
  }

  fun beginTrimClipLeft(clipId: String) {
    timelineEngine.beginContinuousAction(TimelineActionType.TRIM_LEFT, "Trim Start", clipId)
  }

  fun endTrimClipLeft() {
    timelineEngine.endContinuousAction()
  }

  fun beginTrimClipRight(clipId: String) {
    timelineEngine.beginContinuousAction(TimelineActionType.TRIM_RIGHT, "Trim End", clipId)
  }

  fun endTrimClipRight() {
    timelineEngine.endContinuousAction()
  }

  fun moveClipByDelta(clipId: String, deltaMs: Long, snap: Boolean = true) {
    timelineEngine.moveClipByDelta(clipId, deltaMs, snap)
  }

  fun trimClipLeftByDelta(clipId: String, deltaMs: Long, snap: Boolean = true) {
    timelineEngine.trimClipLeftByDelta(clipId, deltaMs, snap)
    val clip = timelineEngine.timeline.value.videoClips.find { it.id == clipId }
      ?: timelineEngine.timeline.value.overlayClips.find { it.id == clipId }
    if (clip != null) {
      playbackEngine.seekTo(clip.timelineStartMs)
    }
  }

  fun trimClipRightByDelta(clipId: String, deltaMs: Long, snap: Boolean = true) {
    timelineEngine.trimClipRightByDelta(clipId, deltaMs, snap)
    val clip = timelineEngine.timeline.value.videoClips.find { it.id == clipId }
      ?: timelineEngine.timeline.value.overlayClips.find { it.id == clipId }
    if (clip != null) {
      playbackEngine.seekTo((clip.timelineStartMs + clip.durationMs - 1L).coerceAtLeast(clip.timelineStartMs))
    }
  }

  fun applyClipTrim(clipId: String, newSourceStartMs: Long, newSourceEndMs: Long) {
    val success = timelineEngine.trimClipSourceRange(clipId, newSourceStartMs, newSourceEndMs, rippleContiguous = true)
    playbackEngine.exitTrimPreview()
    if (success) {
      val clip = timelineEngine.timeline.value.videoClips.find { it.id == clipId }
      if (clip != null) {
        timelineEngine.setPosition(clip.timelineStartMs)
        playbackEngine.seekTo(clip.timelineStartMs)
      }
    }
  }

  fun resetClipTrim(clipId: String) {
    val success = timelineEngine.resetClipTrim(clipId)
    playbackEngine.exitTrimPreview()
    if (success) {
      val clip = timelineEngine.timeline.value.videoClips.find { it.id == clipId }
      if (clip != null) {
        timelineEngine.setPosition(clip.timelineStartMs)
        playbackEngine.seekTo(clip.timelineStartMs)
      }
    }
  }

  fun setClipInPointAtPlayhead(clipId: String) {
    timelineEngine.setClipInPointAtPlayhead(clipId)
    playbackEngine.exitTrimPreview()
  }

  fun setClipOutPointAtPlayhead(clipId: String) {
    timelineEngine.setClipOutPointAtPlayhead(clipId)
    playbackEngine.exitTrimPreview()
  }

  // --- Real-time Audio Waveform & Peak/Silence Actions ---

  private val _waveformStyle = MutableStateFlow(com.example.ui.components.timeline.WaveformStyle.MIRRORED_BARS)
  val waveformStyle: StateFlow<com.example.ui.components.timeline.WaveformStyle> = _waveformStyle.asStateFlow()

  fun cycleWaveformStyle() {
    val current = _waveformStyle.value
    val next = when (current) {
      com.example.ui.components.timeline.WaveformStyle.MIRRORED_BARS -> com.example.ui.components.timeline.WaveformStyle.SOLID_ENVELOPE
      com.example.ui.components.timeline.WaveformStyle.SOLID_ENVELOPE -> com.example.ui.components.timeline.WaveformStyle.BASELINE_UPWARD
      com.example.ui.components.timeline.WaveformStyle.BASELINE_UPWARD -> com.example.ui.components.timeline.WaveformStyle.MIRRORED_BARS
    }
    _waveformStyle.value = next
  }

  fun setWaveformStyle(style: com.example.ui.components.timeline.WaveformStyle) {
    _waveformStyle.value = style
  }

  fun jumpToNextAudioPeak() {
    val jumped = timelineEngine.jumpToNextAudioPeak()
    if (jumped) {
      playbackEngine.seekTo(timelineEngine.currentPositionMs.value)
    }
  }

  fun jumpToPrevAudioPeak() {
    val jumped = timelineEngine.jumpToPrevAudioPeak()
    if (jumped) {
      playbackEngine.seekTo(timelineEngine.currentPositionMs.value)
    }
  }

  fun jumpToNextAudioSilence() {
    val jumped = timelineEngine.jumpToNextAudioSilence()
    if (jumped) {
      playbackEngine.seekTo(timelineEngine.currentPositionMs.value)
    }
  }

  fun jumpToPrevAudioSilence() {
    val jumped = timelineEngine.jumpToPrevAudioSilence()
    if (jumped) {
      playbackEngine.seekTo(timelineEngine.currentPositionMs.value)
    }
  }

  fun removeSilenceInSelectedAudioClip() {
    val selectedId = (timelineEngine.selectedElement.value as? SelectedTrackElement.Audio)?.clipId
    if (selectedId != null) {
      val removed = timelineEngine.removeSilenceFromAudioClip(selectedId)
      if (removed) {
        playbackEngine.seekTo(timelineEngine.currentPositionMs.value)
      }
    }
  }

  fun deleteProject(id: String) {
    viewModelScope.launch {
      repository.deleteProject(id)
      withContext(Dispatchers.IO) {
        ProjectThumbnailManager.deleteThumbnail(getApplication<Application>(), id)
      }
    }
  }

  /** One cover-frame backfill at a time, so repeated visits to the list do not stack decodes. */
  private var projectThumbnailBackfillJob: Job? = null

  /**
   * Gives saved projects that predate project covers a real thumbnail, rendered from their own
   * timeline (nothing is invented). Projects whose cover already exists are skipped.
   */
  fun ensureProjectThumbnails() {
    if (projectThumbnailBackfillJob?.isActive == true) return
    projectThumbnailBackfillJob = viewModelScope.launch(Dispatchers.IO) {
      val context = getApplication<Application>()
      allProjects.value.forEach { project ->
        if (project.thumbnailPath.isNotBlank() && File(project.thumbnailPath).exists()) return@forEach
        val timeline = TimelineSerializer.fromPackageJson(project.timelineJson)?.timeline ?: return@forEach
        val coverPath = ProjectThumbnailManager.ensureThumbnail(context, project.id, timeline)
        if (coverPath.isNotBlank() && coverPath != project.thumbnailPath) {
          repository.updateThumbnailPath(project.id, coverPath)
        }
      }
    }
  }

  fun deleteExportedVideo(id: String) {
    viewModelScope.launch {
      repository.deleteExportedVideo(id)
    }
  }

  fun updateProjectSettings(
    aspectRatio: AspectRatio,
    resolution: Resolution,
    fps: FrameRate,
    sampleRate: Int = _activeSampleRate.value,
    canvasColor: Long = _activeCanvasColor.value
  ) {
    _activeAspectRatio.value = aspectRatio
    _activeResolution.value = resolution
    _activeFps.value = fps
    _activeSampleRate.value = sampleRate
    _activeCanvasColor.value = canvasColor
    _isCanvasConfiguredByMedia.value = true
    // Authoritatively synchronize timeline settings
    timelineEngine.setAspectRatio(aspectRatio)
    timelineEngine.setTimelineFps(fps.fps)
    timelineEngine.setCanvasBackgroundColor(canvasColor)
    saveCurrentProject()
  }

  private fun startAutoSave() {
    autoSaveJob?.cancel()
    autoSaveJob = viewModelScope.launch {
      while (isActive) {
        delay(15000L) // 15s auto-save
        // FK-02: the Auto Save setting now really controls the periodic autosave. Manual saves
        // (manualSaveProject) and crash-recovery restores are unaffected; turning the toggle off
        // stops the 15 s background write, turning it on resumes it.
        if (!com.example.domain.StudioPreferencesManager.settings.value.autoSaveEnabled) continue
        // DIRTY CHECK (20-agent project-audit): the 15 s tick used to rewrite the WHOLE project
        // package (multi-MB JSON serialize + Room REPLACE) forever while the editor simply sat
        // open, even with zero changes since the last save. Only an UNSAVED project needs the
        // periodic write; manual saves and the crash-recovery collector are unaffected.
        if (_saveState.value.status != ProjectSaveStatus.UNSAVED) continue
        if (_activeProjectId.value.isNotBlank() && _currentScreen.value == AppScreen.EDITOR) {
          saveCurrentProject()
        }
      }
    }
  }

  // --- AI Operations & Auto Captions Engine ---

  // --- Face reshape (mesh warp) UI state, keyed by video clip id ---
  private val _faceDeform = MutableStateFlow<Map<String, com.ahstudio.face.deformation.DeformationParams>>(emptyMap())
  val faceDeform: StateFlow<Map<String, com.ahstudio.face.deformation.DeformationParams>> = _faceDeform.asStateFlow()

  private var clipFaceTracker: com.ahstudio.face.tracking.ClipFaceTracker? = null

  fun setFaceDeform(
    clipId: String,
    transform: (com.ahstudio.face.deformation.DeformationParams) -> com.ahstudio.face.deformation.DeformationParams,
  ) {
    val cur = _faceDeform.value[clipId] ?: com.ahstudio.face.deformation.DeformationParams()
    _faceDeform.value = _faceDeform.value + (clipId to transform(cur))
    pushFaceDeformToRenderer(clipId)
  }

  fun resetFaceDeform(clipId: String) {
    _faceDeform.value = _faceDeform.value - clipId
    pushFaceDeformToRenderer(clipId)
  }

  private val _stabilizeAnalysis = MutableStateFlow(StabilizeAnalysisState())
  val stabilizeAnalysis = _stabilizeAnalysis.asStateFlow()
  private var stabilizeJob: Job? = null

  /** Stabilization smoothness (0 = light, 1 = very smooth) chosen in the Stabilize dialog; default 0.6. */
  private val _stabilizeSmoothness = MutableStateFlow(0.6f)
  val stabilizeSmoothness: StateFlow<Float> = _stabilizeSmoothness
  fun setStabilizeSmoothness(value: Float) { _stabilizeSmoothness.value = value.coerceIn(0f, 1f) }

  /** When true, Stabilize also fixes perspective warp and rolling-shutter jelly (uses planar tracking). */
  private val _stabilizeWarpFix = MutableStateFlow(true)
  val stabilizeWarpFix: StateFlow<Boolean> = _stabilizeWarpFix
  fun setStabilizeWarpFix(value: Boolean) { _stabilizeWarpFix.value = value }

  /** Sensor readout time (ms) used for rolling-shutter correction. Phone specific; 20 ms is only an estimate. */
  private val _stabilizeReadoutMs = MutableStateFlow(20f)
  val stabilizeReadoutMs: StateFlow<Float> = _stabilizeReadoutMs
  fun setStabilizeReadoutMs(value: Float) { _stabilizeReadoutMs.value = value.coerceIn(1f, 60f) }

  fun cancelStabilization() { stabilizeJob?.cancel() }

  fun removeStabilization(clipId: String) {
    if (_stabilizeAnalysis.value.running) return
    val removed = timelineEngine.setClipStabilization(clipId, null)
    _stabilizeAnalysis.value = StabilizeAnalysisState(clipId, message =
      if (removed) "Stabilization removed" else "Clip was removed or locked")
  }

  fun analyzeStabilization(clipId: String) {
    if (_stabilizeAnalysis.value.running) return
    fun finish(message: String) { _stabilizeAnalysis.value = StabilizeAnalysisState(clipId, message = message) }
    val clip = timelineEngine.timeline.value.videoClips.find { it.id == clipId && it.isVideo }
      ?: return finish("Select a video clip first")
    if (clip.isLocked || com.example.engine.timeline.TimelineTrackLocks.isLocked(timelineEngine.timeline.value, TrackType.MAIN_VIDEO, clip.trackIndex)) {
      return finish("Unlock the clip and track first")
    }
    val projectId = _activeProjectId.value
    val smoothness = _stabilizeSmoothness.value
    val warpFix = _stabilizeWarpFix.value
    val readoutUs = _stabilizeReadoutMs.value * 1000.0
    val working = StabilizeAnalysisState(clipId, running = true, message = "Analysing camera motion…")
    _stabilizeAnalysis.value = working
    stabilizeJob = viewModelScope.launch {
      try {
        val startUs = clip.sourceStartMs * 1000L
        val durationUs = (clip.sourceEndMs - clip.sourceStartMs).coerceAtLeast(1L) * 1000L
        // The tracker owns mutable pixel scratch; don't share it with live object/face tracking.
        val result = MotionTrackerEngine().analyzeMotion(
          context = getApplication(),
          videoUri = clip.uri,
          targetClipId = clip.id,
          initialBox = NormalizedRect(0.08f, 0.08f, 0.92f, 0.92f),
          startUs = startUs,
          durationUs = durationUs,
          category = TrackingCategory.MOTION,
          // smoothingFactor 0: the raw (shaky) camera path is what the stabilizer has to measure.
          settings = MotionTrackingSettings(
            // Rolling-shutter (jelly) measurement needs the real frame spacing: sample every source frame.
            accuracyFps = 24,
            stabilizationFps = if (warpFix) clip.frameRate else null,
            smoothingFactor = 0f,
            featureMode = if (warpFix) MotionFeatureType.PLANAR else MotionFeatureType.ROTATION_SCALE
          ),
          onProgress = { p, message, _ ->
            _stabilizeAnalysis.value = working.copy(progress = p.coerceIn(0f, 1f), message = message)
          }
        )
        if (result.keyframes.count { it.confidence > 0.22f } < 5) {
          finish("Not enough trackable detail to stabilize this clip")
          return@launch
        }
        _stabilizeAnalysis.value = working.copy(progress = 1f, message = "Fitting camera correction…")
        val (encoded, zoom) = withContext(Dispatchers.Default) {
          val corrections = Stabilizer.solve(result.keyframes, smoothness, warp = warpFix, readoutUs = readoutUs)
          val data = StabilizeCodec.build(smoothness, corrections)
          StabilizeCodec.encode(data) to data.zoom
        }
        val current = timelineEngine.timeline.value.videoClips.find { it.id == clipId }
        if (_activeProjectId.value != projectId || current == null || current.uri != clip.uri ||
          current.sourceStartMs != clip.sourceStartMs || current.sourceEndMs != clip.sourceEndMs ||
          current.stabilize != clip.stabilize) {
          finish("Clip changed during analysis; correction not applied")
        } else if (timelineEngine.setClipStabilization(clipId, encoded)) {
          finish("Stabilized · ${"%.0f".format((zoom - 1f) * 100)}% zoom to hide edges")
        } else finish("Clip was removed or locked")
      } catch (e: kotlinx.coroutines.CancellationException) {
        finish("Analysis cancelled; clip unchanged")
        throw e
      } catch (e: Exception) {
        finish("Stabilization failed: ${e.localizedMessage ?: "unknown error"}")
      }
    }
  }

  // --- Reverse tool (real frame-level reversal) ------------------------------------------------
  //
  // The toolbar "Reverse" entry used to only flip VideoClip.isReversed, a playback-time FLAG that
  // Media3 ignores, so tapping it produced no visible reversal at all. The tool now runs the real
  // MediaCodec reversal in com.example.engine.media.reverse.VideoReverseEngine, bakes a NEW MP4 and
  // swaps the clip's media reference (TimelineEngine.applyReversedMedia), which keeps the preview,
  // full-screen preview, save/reopen and the exporter in agreement because they all read clip.uri.

  private var reverseJob: Job? = null
  private var reverseEngine: com.example.engine.media.reverse.VideoReverseEngine? = null
  private var lastReverseRequest: Pair<String, com.example.engine.media.reverse.ReverseRequest>? = null

  private val _reverseState = MutableStateFlow(ReverseToolUiState())
  val reverseState: StateFlow<ReverseToolUiState> = _reverseState.asStateFlow()

  /** The clip the Reverse tool would process: selected video/overlay, else the clip under the CTI. */
  fun reverseTargetClip(): VideoClip? {
    val tl = timelineEngine.timeline.value
    val selected = timelineEngine.selectedElement.value
    val fromSelection = when (selected) {
      is SelectedTrackElement.Video -> tl.videoClips.firstOrNull { it.id == selected.clipId }
      is SelectedTrackElement.Overlay -> tl.overlayClips.firstOrNull { it.id == selected.clipId }
      else -> null
    }
    if (fromSelection != null) return fromSelection
    val byId = timelineEngine.selectedClipIds.value.firstOrNull()?.let { id ->
      tl.videoClips.firstOrNull { it.id == id } ?: tl.overlayClips.firstOrNull { it.id == id }
    }
    if (byId != null) return byId
    val pos = timelineEngine.currentPositionMs.value
    return tl.videoClips.firstOrNull { pos >= it.timelineStartMs && pos < it.timelineStartMs + it.durationMs }
      ?: tl.videoClips.firstOrNull()
  }

  private fun reverseClipById(clipId: String): VideoClip? {
    val tl = timelineEngine.timeline.value
    return tl.videoClips.firstOrNull { it.id == clipId } ?: tl.overlayClips.firstOrNull { it.id == clipId }
  }

  /** Panel snapshot of the target clip (null when there is nothing to reverse). */
  fun reverseToolTarget(): ReverseToolTarget? {
    val clip = reverseTargetClip() ?: return null
    val isMainVideo = timelineEngine.timeline.value.videoClips.any { it.id == clip.id }
    val locked = runCatching {
      if (isMainVideo) timelineEngine.isTrackLocked(TrackType.MAIN_VIDEO) else timelineEngine.isTrackLocked(TrackType.OVERLAY)
    }.getOrDefault(false)
    val windowStart = minOf(clip.sourceStartMs, clip.sourceEndMs)
    val windowEnd = maxOf(clip.sourceStartMs, clip.sourceEndMs)
    return ReverseToolTarget(
      clipId = clip.id,
      name = clip.name,
      durationMs = (windowEnd - windowStart).coerceAtLeast(0L),
      sourceDurationMs = clip.totalMediaDurationMs,
      width = clip.width,
      height = clip.height,
      frameRate = clip.frameRate,
      hasAudio = clip.hasAudio,
      isReversedFlag = clip.isReversed,
      isBakedReversed = clip.reverseSourceUri != null,
      isLocked = locked
    )
  }

  /** Audio option of the next reverse job (see [com.example.engine.media.reverse.ReverseAudioMode]). */
  fun setReverseAudioMode(mode: com.example.engine.media.reverse.ReverseAudioMode) {
    if (_reverseState.value.isRunning) return
    // XC-06: atomic read-modify-write - this state is also written from the reverse engine's
    // progress callback (worker thread), so unlocked read-copy-write can lose updates.
    _reverseState.update { it.copy(audioMode = mode) }
  }

  /**
   * Starts a real reversal of the selected clip.
   *
   * Guards (all user-visible, none silent): no target clip, an image/audio clip, a locked track, a
   * clip whose source window is too short, and a job already running for ANY clip - tapping Reverse
   * twice can never start two encodes of the same clip.
   */
  fun startReverseSelectedClip() {
    val clip = reverseTargetClip()
    if (clip == null) {
      _reverseState.update { it.copy(
        error = "Select a video clip on the timeline first.",
        canRetry = false
      ) }
      return
    }
    if (!clip.isVideo) {
      _reverseState.update { it.copy(
        error = "This clip is an image. Only video clips can be reversed.",
        canRetry = false,
        clipId = clip.id,
        clipName = clip.name
      ) }
      return
    }
    val state = _reverseState.value
    if (state.isRunning) {
      _reverseState.update { it.copy(
        error = if (state.clipId == clip.id) {
          "This clip is already being reversed (${state.percent}%)."
        } else {
          "Another clip is being reversed right now. Cancel it or wait for it to finish."
        }
      ) }
      return
    }
    val windowStart = minOf(clip.sourceStartMs, clip.sourceEndMs).coerceAtLeast(0L)
    val windowEnd = maxOf(clip.sourceStartMs, clip.sourceEndMs)
    if (windowEnd - windowStart < 50L) {
      _reverseState.update { it.copy(
        error = "This clip has no source range to reverse (${windowEnd - windowStart} ms).",
        canRetry = false,
        clipId = clip.id,
        clipName = clip.name
      ) }
      return
    }
    val request = com.example.engine.media.reverse.ReverseRequest(
      sourceUri = clip.uri,
      windowStartMs = windowStart,
      windowEndMs = windowEnd,
      audioMode = state.audioMode,
      displayName = clip.name,
      sourceWasReversed = clip.isReversed
    )
    lastReverseRequest = clip.id to request
    launchReverse(clip.id, clip.name, request)
  }

  /** Cancels the running job; the engine deletes its temporary frames and the partial MP4. */
  fun cancelReverse() {
    if (!_reverseState.value.isRunning) return
    _reverseState.update { it.copy(cancelRequested = true, stage = "Cancelling...") }
    reverseJob?.cancel()
  }

  /** Re-runs the exact last request (same clip, same window, same audio option). */
  fun retryReverse() {
    val last = lastReverseRequest
    if (last == null) {
      _reverseState.update { it.copy(error = "There is no reverse job to retry yet.", canRetry = false) }
      return
    }
    if (_reverseState.value.isRunning) return
    val clipName = reverseClipById(last.first)?.name ?: _reverseState.value.clipName
    launchReverse(last.first, clipName, last.second)
  }

  /** Clears the success/error banner without touching the timeline. */
  fun dismissReverseStatus() {
    if (_reverseState.value.isRunning) return
    // XC-06: atomic reset so a concurrent progress-callback write cannot resurrect old fields.
    _reverseState.update { ReverseToolUiState(audioMode = it.audioMode) }
  }

  /**
   * Points the clip back at the media it had before the first reversal (the reversed file stays on
   * disk so Redo still works). Undoable as one step.
   */
  fun restoreReverseOriginal() {
    val clip = reverseTargetClip()
    if (clip == null) {
      _reverseState.update { it.copy(error = "Select the reversed clip first.", canRetry = false) }
      return
    }
    val original = clip.reverseSourceUri
    if (original.isNullOrBlank()) {
      _reverseState.update { it.copy(error = "This clip has no original media to restore.", canRetry = false) }
      return
    }
    if (_reverseState.value.isRunning) return
    _reverseState.update { it.copy(
      isRunning = true, progress = 0f, stage = "Restoring the original media...",
      clipId = clip.id, clipName = clip.name, error = null, successMessage = null
    ) }
    viewModelScope.launch {
      val meta = withContext(Dispatchers.IO) {
        runCatching { MediaMetadataHelper.extractMetadata(getApplication(), original) }.getOrNull()
      }
      if (meta == null || meta.durationMs <= 0L) {
        _reverseState.update { it.copy(
          isRunning = false, stage = "",
          error = "The original media could not be read back, so nothing was restored.",
          canRetry = false
        ) }
        return@launch
      }
      val restored = timelineEngine.restoreOriginalClipMedia(clip.id, meta.durationMs, meta.hasAudio)
      if (restored) {
        runCatching { playbackEngine.onClipMediaReplaced(clip.id) }
        _reverseState.update { it.copy(
          isRunning = false, progress = 1f, stage = "Completed",
          successMessage = "Original media restored.",
          error = null, canRetry = false, warnings = emptyList(), canRestoreOriginal = false
        ) }
      } else {
        _reverseState.update { it.copy(
          isRunning = false, stage = "",
          error = "The clip is locked or was removed, so the original media was not restored.",
          canRetry = false
        ) }
      }
    }
  }

  private fun launchReverse(
    clipId: String,
    clipName: String,
    request: com.example.engine.media.reverse.ReverseRequest
  ) {
    reverseJob?.cancel()
    val engine = reverseEngine ?: com.example.engine.media.reverse.VideoReverseEngine(
      getApplication<Application>().applicationContext
    ).also { reverseEngine = it }
    _reverseState.value = ReverseToolUiState(
      isRunning = true,
      progress = 0.01f,
      stage = "Preparing...",
      clipId = clipId,
      clipName = clipName,
      audioMode = request.audioMode,
      canRestoreOriginal = reverseClipById(clipId)?.reverseSourceUri != null
    )
    reverseJob = viewModelScope.launch {
      try {
        val result = engine.reverse(request) { progress ->
          // XC-06 (the concrete race): this callback runs on the reverse engine's worker
          // thread while the coroutine below runs on Main. A plain read-copy-write could
          // interleave with the terminal Main-thread writes and resurrect a stale
          // "isRunning=true" state (tool stuck at an old progress forever). update{} applies
          // the progress atomically against the freshest value, so a terminal state written
          // between the read and write is never lost.
          _reverseState.update { current ->
            if (current.isRunning && current.clipId == clipId) {
              current.copy(
                progress = progress.fraction.coerceIn(0f, 1f),
                stage = progress.stage
              )
            } else current
          }
        }
        _reverseState.update { it.copy(
          progress = 0.99f,
          stage = "Applying to timeline\u2026"
        ) }
        val applied = timelineEngine.applyReversedMedia(
          clipId = clipId,
          reversedUri = result.outputUri,
          reversedDurationMs = result.durationMs,
          hasAudio = result.hasAudio,
          width = result.width,
          height = result.height,
          frameRate = result.averageFrameRate,
          naturalRotation = result.rotationDegrees
        )
        if (!applied) {
          throw com.example.engine.media.reverse.ReverseException(
            "The reversed video was created, but the clip is locked or no longer on the timeline, " +
              "so it was not applied.",
            retryable = false
          )
        }
        runCatching { engineController.invalidateClip(clipId) }
        runCatching { playbackEngine.onClipMediaReplaced(clipId) }
        _reverseState.update { it.copy(
          isRunning = false,
          progress = 1f,
          stage = "Completed",
          successMessage = buildReverseSuccessMessage(result),
          error = null,
          canRetry = false,
          warnings = result.warnings,
          canRestoreOriginal = true,
          cancelRequested = false
        ) }
      } catch (e: kotlinx.coroutines.CancellationException) {
        // Only the user's Cancel reaches here: the timeline was NOT touched, and the engine already
        // deleted its temporary frames and partial output in its own finally block.
        _reverseState.update { it.copy(
          isRunning = false,
          progress = 0f,
          stage = "",
          cancelRequested = false,
          successMessage = "Reverse cancelled. The timeline still uses the original clip.",
          error = null,
          canRetry = lastReverseRequest != null
        ) }
        throw e
      } catch (e: com.example.engine.media.reverse.ReverseException) {
        android.util.Log.w("ReverseTool", "Reverse failed: ${e.describe()}", e)
        _reverseState.update { it.copy(
          isRunning = false,
          progress = 0f,
          stage = "",
          cancelRequested = false,
          error = (e.localizedMessage ?: "Reversing this clip failed.") +
            if (e.code != com.example.engine.media.reverse.ReverseErrorCode.UNKNOWN) {
              "\n(${e.code.name} \u00b7 stage: ${e.code.stage})"
            } else {
              ""
            },
          canRetry = e.retryable
        ) }
      } catch (t: Throwable) {
        android.util.Log.e("ReverseTool", "Reverse failed with an unexpected error", t)
        _reverseState.update { it.copy(
          isRunning = false,
          progress = 0f,
          stage = "",
          cancelRequested = false,
          error = "Reversing this clip failed: ${t.localizedMessage ?: t.javaClass.simpleName}",
          canRetry = true
        ) }
      }
    }
  }

  private fun buildReverseSuccessMessage(
    result: com.example.engine.media.reverse.ReverseResult
  ): String {
    val duration = "%.1fs".format(result.durationMs / 1000.0)
    val audio = when {
      !result.hasAudio -> "no audio"
      result.audioMode == com.example.engine.media.reverse.ReverseAudioMode.REVERSE -> "audio reversed"
      result.audioMode == com.example.engine.media.reverse.ReverseAudioMode.KEEP -> "original audio kept"
      else -> "audio muted"
    }
    return "Reversed ${result.frameCount} frames ($duration, ${result.width}x${result.height}, " +
      "%.1f fps, $audio)".format(result.averageFrameRate)
  }

  /**
   * Toggles Motion Blur on the selected clip (main video or PIP overlay); returns the new state or null when
   * nothing is selected.
   */
  fun toggleMotionBlurOnSelection(): Boolean? {
    val overlayId = (timelineEngine.selectedElement.value as? SelectedTrackElement.Overlay)?.clipId
    if (overlayId != null) {
      if (!timelineEngine.toggleMotionBlur(overlayId)) return null
      return timelineEngine.timeline.value.overlayClips.find { it.id == overlayId }?.motionBlurEnabled
    }
    val clip = getSelectedVideoClip() ?: return null
    if (!timelineEngine.toggleMotionBlur(clip.id)) return null
    return timelineEngine.timeline.value.videoClips.find { it.id == clip.id }?.motionBlurEnabled
  }

  fun applyFaceReshapePreset(clipId: String, preset: com.ahstudio.face.deformation.DeformationParams) {
    _faceDeform.value = _faceDeform.value + (clipId to preset)
    pushFaceDeformToRenderer(clipId)
  }

  /**
   * Publishes slider state to the GL compositor (preview + export share FaceWarpRegistry), makes sure a
   * face source exists, and invalidates the clip's cached frames so the paused preview re-renders.
   */
  private fun pushFaceDeformToRenderer(clipId: String) {
    val registry = com.ahstudio.face.deformation.FaceWarpRegistry
    registry.update(_faceDeform.value)
    // Timeline is the source of truth (save / load / undo): persist the values on the clip.
    timelineEngine.setClipFaceReshape(
      clipId, com.ahstudio.face.deformation.DeformationCodec.encode(_faceDeform.value[clipId] ?: com.ahstudio.face.deformation.DeformationParams())
    )
    ensureFaceSource()
    runCatching { engineController.invalidateClip(clipId) }
  }

  private fun ensureFaceSource(force: Boolean = false) {
    val registry = com.ahstudio.face.deformation.FaceWarpRegistry
    val need = force || _faceDeform.value.isNotEmpty() || _arApplied.value.isNotEmpty()
    if (!need) return
    if (registry.faceSource is MotionFaceFallbackSource) return
    if (registry.faceSource == null) {
      val tracker = com.ahstudio.face.tracking.ClipFaceTracker(
        context = getApplication<Application>().applicationContext,
        uriFor = { id -> mediaClip(id)?.uri },
      )
      clipFaceTracker = tracker
      registry.faceSource = MotionFaceFallbackSource(tracker, ::motionFacesAt)
    } else {
      val existing = registry.faceSource
      if (existing != null) {
        registry.faceSource = MotionFaceFallbackSource(existing, ::motionFacesAt)
      }
    }
  }

  private fun motionFacesAt(clipId: String, sourceTimeUs: Long): List<com.ahstudio.face.core.TrackedFace> {
    val fromState = MotionTrackingAttach.facesFromState(_motionTrackingState.value, clipId, sourceTimeUs)
    if (fromState.isNotEmpty()) return fromState
    val clip = mediaClip(clipId) ?: return emptyList()
    val encoded = clip.motionTrackJson ?: return emptyList()
    val decoded = MotionTrackCodec.decode(encoded) ?: return emptyList()
    if (decoded.keyframes.isEmpty()) return emptyList()
    if (decoded.targetCategory != TrackingCategory.FACE &&
      decoded.targetCategory != TrackingCategory.BODY
    ) {
      return emptyList()
    }
    val kf = MotionTrackingEvaluator(decoded).evaluate(sourceTimeUs)
    val state = _motionTrackingState.value
    return listOf(
      MotionTrackingAttach.keyframeToTrackedFace(
        kf,
        decoded.targetCategory,
        state.lockWidth.coerceAtLeast(0.08f),
        state.lockHeight.coerceAtLeast(0.08f)
      )
    )
  }

  private fun resolveAttachResult(clip: VideoClip): TrackingResult? {
    val state = _motionTrackingState.value
    state.activeResult?.takeIf { it.keyframes.isNotEmpty() }?.let { return it }
    val playheadUs = clip.timelineToSourceMs(timelineEngine.currentPositionMs.value) * 1000L
    MotionTrackingAttach.resultFromLive(
      clip = clip,
      detections = state.liveDetections,
      selectedId = state.selectedLiveId,
      category = state.activeCategory,
      playheadSourceUs = playheadUs,
      fallbackRegion = if (state.liveDetections.isNotEmpty()) state.targetRegion else null
    )?.let { return it }
    val encoded = clip.motionTrackJson
    return MotionTrackCodec.decode(encoded)?.takeIf { it.keyframes.isNotEmpty() }
  }

  private var clipBodyTracker: com.example.engine.effects.ClipBodyTracker? = null
  private var bodyHydrated: Map<String, com.example.engine.effects.BodyReshapeParams> = emptyMap()

  /** Selected main video, selected overlay, or the main clip under the playhead. */
  fun targetClipForEffects(): VideoClip? {
    val tl = timelineEngine.timeline.value
    val sel = timelineEngine.selectedElement.value
    when (sel) {
      is SelectedTrackElement.Overlay -> tl.overlayClips.find { it.id == sel.clipId }?.let { return it }
      is SelectedTrackElement.Video -> tl.videoClips.find { it.id == sel.clipId }?.let { return it }
      else -> Unit
    }
    return getSelectedVideoClip()
  }

  /**
   * Resolves the actual selected visual layer for Body Effects. Unlike [targetClipForEffects],
   * this includes shapes and stickers and never falls back to an unrelated main video when the
   * selection is another layer type.
   */
  fun selectedEffectLayer(): com.example.engine.effects.master.EffectLayerTarget? {
    val tl = timelineEngine.timeline.value
    val selection = timelineEngine.selectedElement.value
    // Selecting an EffectClip selects the row, not its host. Resolve targetClipId explicitly so
    // draft/None/commit operations stay on that host instead of looking up the row id as a layer.
    val id = if (selection is com.example.engine.SelectedTrackElement.Effect) {
      tl.effectClips.find { it.id == selection.clipId }?.targetClipId
    } else {
      selection.clipIdOrNull
    } ?: return null
    return com.example.engine.effects.master.EffectLayerTarget.fromTimeline(tl, id)
  }

  /** Resolves a media id without changing the panel's explicit target semantics. */
  fun effectLayerForMediaClip(clip: VideoClip): com.example.engine.effects.master.EffectLayerTarget? =
    com.example.engine.effects.master.EffectLayerTarget.fromTimeline(timelineEngine.timeline.value, clip.id)

  private fun effectLayer(id: String): com.example.engine.effects.master.EffectLayerTarget? =
    com.example.engine.effects.master.EffectLayerTarget.fromTimeline(timelineEngine.timeline.value, id)

  /**
   * The BODY panel's target, with one deliberate fallback: no selection at all may use the
   * historical main-clip target. Any explicit selection (including audio/text or an unbound
   * effect row) must resolve to that exact layer or fail; it must never redirect to the main video.
   */
  private fun bodyEffectTargetForSelection(explicitClipId: String? = null): com.example.engine.effects.master.EffectLayerTarget? {
    if (explicitClipId != null) return effectLayer(explicitClipId)
    val selection = timelineEngine.selectedElement.value
    if (selection !is com.example.engine.SelectedTrackElement.None) return selectedEffectLayer()
    return targetClipForEffects()?.let { effectLayer(it.id) }
  }

  /**
   * Resolves the selected layer (or the historic empty-selection media fallback) without
   * discarding its type. Panels use this to explain an incompatible selection instead of turning
   * it into a different, apparently valid target.
   */
  fun effectLayerForSelection(): com.example.engine.effects.master.EffectLayerTarget? {
    val selection = timelineEngine.selectedElement.value
    if (selection !is com.example.engine.SelectedTrackElement.None) return selectedEffectLayer()
    return targetClipForEffects()?.let { effectLayer(it.id) }
  }

  /**
   * Strict media target for VIDEO/PHOTO/AI effect operations. An explicit non-media selection
   * resolves to null; only an empty selection retains the historic main-clip fallback.
   */
  fun mediaEffectLayerForSelection(): com.example.engine.effects.master.EffectLayerTarget? =
    effectLayerForSelection()?.takeIf { it.isMedia }

  private fun mediaClip(id: String): VideoClip? {
    val tl = timelineEngine.timeline.value
    return tl.videoClips.find { it.id == id } ?: tl.overlayClips.find { it.id == id }
  }

  private fun ensureBodySource() {
    if (com.example.engine.effects.BodyWarpRegistry.poseSource != null) return
    val tracker = com.example.engine.effects.ClipBodyTracker(
      context = getApplication<Application>().applicationContext,
      uriFor = { id -> mediaClip(id)?.uri },
      rasterSourceFor = { id -> effectLayer(id)?.let { it.videoClip == null } == true },
    )
    // A detection lands off the GL thread AFTER the frame that asked for it was rendered
    // (async, non-blocking preview). Without this nudge a PAUSED frame would never re-render,
    // i.e. the body effect would stay invisible until the user played the clip — the reported
    // "body effect selected but preview shows nothing" failure. Same contract as the AI
    // cutout's onMaskReady hook below.
    tracker.onPoseDetected = { id ->
      viewModelScope.launch(kotlinx.coroutines.Dispatchers.Main) {
        if (!timelineEngine.isPlaying.value) {
          runCatching { engineController.invalidateClip(id) }
          // The pose landed AFTER the paused frame was drawn; invalidateClip only evicts
          // caches, so the compositor must be asked to redraw or the warp/overlay stays
          // invisible until the user plays or seeks.
          playbackEngine.repaintPausedPreview()
        }
        // Fresh pose evidence while the compositor is OFF (exhausted retry budget, transient
        // activation miss) used to loop into a no-op repaint; give the engine one bounded
        // recovery attempt so the data is actually consumed.
        playbackEngine.onFreshTrackingDataForPreview()
      }
    }
    clipBodyTracker = tracker
    com.example.engine.effects.BodyWarpRegistry.poseSource = tracker
  }

  // --- Body Effects draft preview (tap -> live preview before the checkmark commits) ----------

  private var bodyDraftClipId: String? = null

  // --- Body person-presence honesty (spec: no fake preview when no person is detectable) ------

  private var bodyPresenceProbeJob: Job? = null
  private val _bodyPersonMissing = kotlinx.coroutines.flow.MutableStateFlow(false)

  /**
   * True when the CURRENT body draft's anchor frame has no detectable person: the honest panel
   * message is shown instead of letting the tap preview look like a silently broken no-op.
   * Only a decisive ABSENT from a real detection sets it — an inconclusive probe stays silent.
   */
  val bodyPersonMissing: kotlinx.coroutines.flow.StateFlow<Boolean> = _bodyPersonMissing

  /**
   * Probes the frame under the playhead with the SAME detection stack the effects render with —
   * the frame the user is actually looking at when the "no person" chip appears. Runs off the UI thread, one
   * probe per draft activation; a newer draft or a cancel supersedes the previous probe.
   */
  private fun launchBodyPresenceProbe(clip: com.example.domain.model.VideoClip) {
    bodyPresenceProbeJob?.cancel()
    _bodyPersonMissing.value = false
    bodyPresenceProbeJob = viewModelScope.launch(kotlinx.coroutines.Dispatchers.Default) {
      // probe never throws except CancellationException (which must propagate so a superseded
      // draft's probe stops without touching the state).
      // "This frame" from the user's perspective is the frame under the PLAYHEAD (the panel chip
      // tells them to scrub for a person, and re-tapping the preset re-probes) — not the clip's
      // first frame, which the user was never looking at.
      val playheadMs = timelineEngine.currentPositionMs.value
      val anchorSourceMs = clip.timelineToSourceMs(playheadMs)
      val presence = com.example.engine.effects.master.BodyPersonPresenceProbe.probe(
        getApplication(), clip, anchorSourceMs
      )
      _bodyPersonMissing.value =
        presence == com.example.engine.effects.master.BodyPersonPresenceProbe.Presence.ABSENT
    }
  }

  private fun resetBodyPresenceProbe() {
    bodyPresenceProbeJob?.cancel()
    bodyPresenceProbeJob = null
    _bodyPersonMissing.value = false
  }

  /**
   * Shows [definition] on the target clip with [intensity] WITHOUT committing it: the panel's
   * tap-preview. Presets layer a draft over the committed reshape; mask/pose effects publish a
   * draft the compositor renders on the next frame. X restores the committed look, the
   * checkmark commits through [EffectsEngine] (which then hydrates the real state).
   *
   * Returns false when no valid media clip was targeted: the caller then skips the auto-preview
   * (a tap with no clip on the timeline must not hijack the transport) and the state is
   * cleaned up honestly instead of silently keeping stale drafts alive.
   * Body effects target VIDEO and PHOTO clips alike (mask FX and pose landmarks both work on
   * stills — the old isVideo filter here silently refused every photo target).
   */
  fun previewBodyDraft(
    definition: com.example.engine.effects.master.MasterEffectDefinition,
    intensity: Float,
    colorArgb: Long? = null,
    clipId: String? = null,
  ): Boolean {
    // Use the same explicit target the panel will commit to. The descriptor includes shapes and
    // stickers; only the media-warp processor needs a VideoClip. All other Body presets are
    // layer effects and can use the layer's rasterised texture as their detection source.
    val target = bodyEffectTargetForSelection(clipId)
    if (target == null) {
      // HONEST NO-TARGET PATH (the "Applies to: no video clip on the timeline" state): a silent
      // return used to leave any stale draft alive — the compositor stayed mounted, the mask
      // chip kept running, and NONE could not undo anything (it returned even earlier). Clear
      // every draft surface so the panel state and the renderer agree: nothing is previewed.
      stopEffectAutoPreview()
      resetBodyPresenceProbe()
      com.example.engine.effects.BodyWarpRegistry.clearDraft()
      com.example.engine.effects.master.BodyEffectsDraftRegistry.clear()
      bodyDraftClipId = null
      val engine = playbackEngine
      if (engine.draftBodyPreviewActive) {
        engine.draftBodyPreviewActive = false
        engine.notifyDraftEffectChanged()
      }
      return false
    }
    if (definition.category != com.example.engine.effects.master.MasterEffectCategory.BODY ||
      !target.supportsBodyEffect(definition)
    ) {
      // Do not leave a previous layer's draft alive when the new explicit target is unsupported.
      cancelBodyDraft()
      return false
    }
    val strength = intensity.coerceIn(0f, 1f)
    when (definition.processor) {
      com.example.engine.effects.master.EffectProcessorKind.POSE_MESH_WARP -> {
        val clip = target.videoClip?.takeIf { it.isVideo } ?: return false
        val preset = definition.bodyPreset ?: return false
        com.example.engine.effects.master.BodyEffectsDraftRegistry.clear()
        com.example.engine.effects.BodyWarpRegistry.updateDraft(clip.id, preset.scaledBy(strength))
        ensureBodySource()
      }
      com.example.engine.effects.master.EffectProcessorKind.BODY_SEGMENTATION_FX,
      com.example.engine.effects.master.EffectProcessorKind.POSE_CANVAS_OVERLAY -> {
        // A real person probe is meaningful for media video. Shapes, stickers and still images
        // use their rasterised content as the detection source; do not run a video-only probe
        // against them or report a false "person absent" result.
        resetBodyPresenceProbe()
        val media = target.videoClip
        if (media?.isVideo == true) {
          val previousDraft = com.example.engine.effects.master.BodyEffectsDraftRegistry.draftFor(target.id, false)
          if (previousDraft?.definition?.id != definition.id) launchBodyPresenceProbe(media)
        }
        com.example.engine.effects.BodyWarpRegistry.clearDraft()
        com.example.engine.effects.master.BodyEffectsDraftRegistry.set(
          com.example.engine.effects.master.BodyEffectsDraft(target.id, definition, strength, colorArgb)
        )
        if (definition.processor == com.example.engine.effects.master.EffectProcessorKind.POSE_CANVAS_OVERLAY) {
          // Skeleton / trails / particles draw REAL BlazePose landmarks: without the tracker
          // registered as the pose source the renderer silently draws nothing at all (the
          // reported "pose effect selected but preview shows nothing" failure).
          ensureBodySource()
        } else if (media?.isVideo == true || target.isHumanCharacterSticker) {
          // Media video and character stickers use the person segmenter (with alpha fallback for
          // the latter). Generic shapes/stickers use their real alpha directly.
          com.example.engine.ai.cutout.SubjectMaskWorker.ensureProbed(getApplication())
          installBodyMaskReadyHook()
        }
      }
      else -> return false
    }
    bodyDraftClipId = target.id
    val engine = playbackEngine
    engine.draftBodyPreviewActive = true
    // ALWAYS re-evaluate + repaint, not only on the false->true transition: switching presets
    // while a draft is already live (Body Glow -> Body Blur) must re-render the paused preview,
    // and the draft lives outside the timeline so nothing else bumps the compositor generation.
    engine.notifyDraftEffectChanged()
    runCatching { engineController.invalidateClip(target.id) }
    return true
  }

  /** Preview None without mutating the timeline; discard restores the committed effect. */
  fun previewBodyNone(clipId: String?) {
    stopEffectAutoPreview()
    resetBodyPresenceProbe()
    com.example.engine.effects.BodyWarpRegistry.clearDraft()
    val target = bodyEffectTargetForSelection(clipId)
    if (target != null && target.supportsBodyClipEffect) {
      // Suppress only this layer's committed Body effect. The committed timeline is unchanged
      // until the user confirms, and X restores it through the same draft registry.
      com.example.engine.effects.master.BodyEffectsDraftRegistry.suppress(target.id)
      bodyDraftClipId = target.id
      playbackEngine.draftBodyPreviewActive = true
      playbackEngine.notifyDraftEffectChanged()
      runCatching { engineController.invalidateClip(target.id) }
    } else {
      // NO valid video target (photo main track / overlay-only project): there is nothing to
      // suppress — fully clear the draft surfaces instead of silently returning (the old early
      // return is what kept the compositor mounted and the mask chip running after None).
      com.example.engine.effects.master.BodyEffectsDraftRegistry.clear()
      bodyDraftClipId = null
      val engine = playbackEngine
      if (engine.draftBodyPreviewActive) {
        engine.draftBodyPreviewActive = false
        engine.notifyDraftEffectChanged()
      }
    }
  }

  /**
   * Ends the draft preview: X (discard) and the checkmark (commit hydrates the committed state)
   * both land here. The committed look is restored and the compositor re-evaluates its mode.
   */
  fun cancelBodyDraft() {
    stopEffectAutoPreview()
    val clipId = bodyDraftClipId
    com.example.engine.effects.BodyWarpRegistry.clearDraft()
    com.example.engine.effects.master.BodyEffectsDraftRegistry.clear()
    resetBodyPresenceProbe()
    bodyDraftClipId = null
    val engine = playbackEngine
    if (engine.draftBodyPreviewActive) {
      engine.draftBodyPreviewActive = false
      engine.notifyDraftEffectChanged()
    }
    clipId?.let { runCatching { engineController.invalidateClip(it) } }
  }

  /**
   * Lands the playhead back INSIDE the clip-relative window a committed body effect occupies.
   *
   * Body presets commit a window at the clip's start ([EffectsEngine.commitClipEffect] clamps it
   * to the first [com.example.engine.effects.master.EffectsEngine.BODY_EFFECT_MAX_DURATION_MS]),
   * while the tap preview plays exactly that window and then pauses at its (half-open) end. The
   * user taps the checkmark at the window's end, presses play, and everything past that instant
   * is the uneffected clip — the reported "track added, but the playback preview shows nothing".
   * Seeking to the window start makes the committed effect the first thing the user sees. A user
   * -owned playback (manual play/scrub in flight) is never hijacked.
   */
  fun revealCommittedBodyEffect(clipId: String) {
    val target = effectLayer(clipId) ?: return
    if (timelineEngine.isPlaying.value || timelineEngine.isScrubbing.value) return
    val total = timelineEngine.timeline.value.totalDurationMs
    val start = target.timelineStartMs.coerceIn(0L, (total - 1L).coerceAtLeast(0L))
    if (timelineEngine.currentPositionMs.value == start) return
    timelineEngine.seekTo(start)
  }

  // --- CapCut-style tap preview (Video / Photo GPU effects) -----------------------------------

  /**
   * Shows an UNCOMMITTED Video/Photo effect on the target clip: the draft lives in
   * [com.example.engine.effects.master.VideoEffectsDraftRegistry], the preview compositor merges
   * it into the evaluated frame and the REAL effect pipeline (the exact code a committed effect
   * rides) draws it on the current video frame. The timeline is untouched until the checkmark.
   */
  fun previewVideoEffectDraft(
    definition: com.example.engine.effects.master.MasterEffectDefinition,
    intensity: Float,
    colorArgb: Long? = null,
    clipId: String? = null,
  ): Boolean {
    // The panel passes the CATEGORY-FILTERED target (the PHOTO tab filters out video clips).
    // Resolving targetClipForEffects() again here ignored that filter, so tapping a photo
    // effect with a video clip selected previewed it ON the video while commit was blocked
    // for the same target — preview and commit disagreed.
    val target = if (clipId != null) effectLayer(clipId) else mediaEffectLayerForSelection()
    val clip = target?.videoClip ?: return false
    if (definition.effectType == null) return false
    com.example.engine.effects.master.VideoEffectsDraftRegistry.set(
      com.example.engine.effects.master.VideoEffectsDraft(clip.id, definition, intensity.coerceIn(0f, 1f), colorArgb)
    )
    bodyDraftClipId = null
    val engine = playbackEngine
    engine.draftVideoEffectActive = true
    // Always re-evaluate + repaint: switching presets while a draft is live must re-render the
    // paused preview, and a draft outside the timeline bumps no render generation by itself.
    engine.notifyDraftEffectChanged()
    runCatching { engineController.invalidateClip(clip.id) }
    return true
  }

  /**
   * None TAP-PREVIEW for Video/Photo: the committed effect of this category stops rendering in
   * the preview immediately (the original video shows), while the timeline is only changed by
   * the checkmark's commit. The old behaviour cleared only the DRAFT — a committed effect kept
   * rendering until ✓, which the user read as "selecting NONE does not restore".
   */
  fun previewVideoNone(clipId: String?) {
    val target = if (clipId != null) effectLayer(clipId) else mediaEffectLayerForSelection()
    val clip = target?.videoClip ?: return
    stopEffectAutoPreview()
    com.example.engine.effects.master.VideoEffectsDraftRegistry.suppress(
      clip.id,
      if (clip.isVideo) com.example.engine.effects.master.MasterEffectCategory.VIDEO
      else com.example.engine.effects.master.MasterEffectCategory.PHOTO
    )
    bodyDraftClipId = null
    val engine = playbackEngine
    engine.draftVideoEffectActive = true
    engine.notifyDraftEffectChanged()
    runCatching { engineController.invalidateClip(clip.id) }
  }

  /** Ends the Video/Photo draft preview (X / None card / checkmark commit / panel close). */
  fun cancelVideoEffectDraft() {
    // Stop the panel-owned auto-preview FIRST (mirrors cancelBodyDraft): a draft cancelled via
    // X/✓/None used to leave the ~3s preview job running with the panel already gone.
    stopEffectAutoPreview()
    if (!com.example.engine.effects.master.VideoEffectsDraftRegistry.isActive) return
    val clipId = com.example.engine.effects.master.VideoEffectsDraftRegistry.activeClipId
    com.example.engine.effects.master.VideoEffectsDraftRegistry.clear()
    val engine = playbackEngine
    if (engine.draftVideoEffectActive) {
      engine.draftVideoEffectActive = false
      engine.notifyDraftEffectChanged()
    }
    clipId?.let { runCatching { engineController.invalidateClip(it) } }
  }

  /** True while a Video/Photo GPU effect draft is live (the panel asks before discarding). */
  val isVideoEffectDraftActive: Boolean
    get() = com.example.engine.effects.master.VideoEffectsDraftRegistry.isActive

  /**
   * The clip id the BODY panel currently drafts against (the panel's own target resolution),
   * used to bind the person-mask status chip to the clip actually being previewed.
   */
  fun panelBodyClipId(): String? = bodyEffectTargetForSelection()?.id

  /** True only when the current BODY draft needs the media person-segmentation model. */
  fun panelBodyRequiresPersonMask(): Boolean {
    val id = bodyDraftClipId ?: bodyEffectTargetForSelection()?.id ?: return false
    val target = effectLayer(id) ?: return false
    return target.videoClip?.isVideo == true || target.isHumanCharacterSticker
  }

  // --- CapCut-style ~3s tap-preview playback + loading indicator ------------------------------

  /** Lightweight loading state while the compositor renders the FIRST tap-preview frame. */
  private val _effectPreviewLoading = kotlinx.coroutines.flow.MutableStateFlow(false)
  val effectPreviewLoading: kotlinx.coroutines.flow.StateFlow<Boolean> = _effectPreviewLoading

  private var effectAutoPreviewJob: Job? = null
  private var effectPreviewLoadingJob: Job? = null
  /** True between the auto-preview's own play() and its pause(), so a user play cancels the job. */
  @Volatile private var autoPreviewOwnsPlayback = false

  /**
   * Unified tap-preview entry for every category: shows [definition] on the current frame
   * immediately through the real engines, then plays a bounded ~3-second preview (the effect's
   * window starts at the clip start, so the animation is visible from its first frame), with a
   * lightweight loading indicator until the compositor presents the processed frame.
   */
  fun beginEffectTapPreview(
    definition: com.example.engine.effects.master.MasterEffectDefinition,
    intensity: Float,
    colorArgb: Long? = null,
    clipId: String? = null,
  ) {
    val draftSet = when (definition.category) {
      com.example.engine.effects.master.MasterEffectCategory.BODY ->
        previewBodyDraft(definition, intensity, colorArgb, clipId)
      com.example.engine.effects.master.MasterEffectCategory.VIDEO,
      com.example.engine.effects.master.MasterEffectCategory.PHOTO ->
        previewVideoEffectDraft(definition, intensity, colorArgb, clipId)
      else -> false
    }
    if (!draftSet) {
      // The draft was NOT set (no valid clip for this category, or a route-only definition):
      // do not hijack the transport with an auto-preview that would park the playhead and show
      // a canvas-only frame — the exact "tapped a preset and the preview went black" state
      // when the panel's target was not a playable video clip.
      _effectPreviewLoading.value = false
      return
    }
    // Resolve the playback window from the SAME explicit layer used by the draft. In particular,
    // a sticker/shape has no VideoClip: looking one up here used to fall back to the main media
    // clip and start an unrelated three-second playback.
    val previewTarget = if (definition.category == com.example.engine.effects.master.MasterEffectCategory.BODY) {
      bodyDraftClipId?.let(::effectLayer)
    } else {
      (clipId?.let(::effectLayer) ?: mediaEffectLayerForSelection())
    } ?: run {
      _effectPreviewLoading.value = false
      return
    }
    // Window: body presets commit a 3-second clip-relative window; video/photo effects span the
    // whole layer. The auto preview plays at most EFFECT_PREVIEW_PLAY_MS from the window start.
    val windowMs = if (definition.category == com.example.engine.effects.master.MasterEffectCategory.BODY) {
      minOf(com.example.engine.effects.master.EffectsEngine.BODY_EFFECT_MAX_DURATION_MS, previewTarget.durationMs)
    } else {
      previewTarget.durationMs
    }
    startEffectAutoPreview(previewTarget.timelineStartMs, windowMs)
    beginEffectPreviewLoadingWatch()
  }

  /**
   * Bounded CapCut-style preview playback: seek to the effect window start, play ~3 seconds, pause.
   * Fully cancellable - a user pause, a user play, a new tap, a draft cancel or a scrub replaces it.
   * The preview rides the EXISTING transport (TimelineEngine.play -> engine collector), so the
   * playhead, the master clock and the compositor stay in their normal synchronized relationship.
   */
  private fun startEffectAutoPreview(windowStartMs: Long, windowMs: Long) {
    // A preset change while already playing must not abandon a panel-owned playback job:
    // keep its existing stop timer and do not seek/restart the transport.
    if (timelineEngine.isPlaying.value || timelineEngine.isScrubbing.value) return
    effectAutoPreviewJob?.cancel()
    autoPreviewOwnsPlayback = false
    if (windowMs <= 0L) return
    val engine = playbackEngine
    effectAutoPreviewJob = viewModelScope.launch {
      try {
        val target = windowStartMs.coerceIn(0L, (timelineEngine.timeline.value.totalDurationMs - 1L).coerceAtLeast(0L))
        timelineEngine.seekTo(target)
        // Let the seek settle and the paused frame present before the preview starts, so the
        // effect's first animated frame is what the user sees when playback begins.
        kotlinx.coroutines.delay(EFFECT_PREVIEW_SEEK_SETTLE_MS)
        if (!isActive || timelineEngine.isScrubbing.value) return@launch
        autoPreviewOwnsPlayback = true
        timelineEngine.play()
        val previewMs = windowMs.coerceIn(250L, EFFECT_PREVIEW_PLAY_MS)
        kotlinx.coroutines.delay(previewMs)
        if (!isActive) return@launch
        timelineEngine.pause()
        autoPreviewOwnsPlayback = false
        // LAND INSIDE THE WINDOW (the 8-agent audit's end-parking finding): visibility is
        // HALF-OPEN [start, end) — pausing exactly at windowStart + previewMs puts the playhead
        // where NO clip is active (for any clip ≤3s that is the clip's END). The compositor then
        // rendered a canvas-only frame (black by default) that NONE could not undo — the user
        // had to scrub back to restore the video. Clamp the pause position back inside the
        // window so the paused frame is always REAL effect-window video, exactly like
        // revealCommittedBodyEffect already does for the commit path.
        val windowEnd = windowStartMs + windowMs
        val pausedPos = timelineEngine.currentPositionMs.value
        if (pausedPos >= windowEnd) {
          val target = (windowEnd - 1L).coerceAtLeast(windowStartMs)
          timelineEngine.seekTo(target)
        }
      } catch (t: Throwable) {
        android.util.Log.w("StudioViewModel", "Effect tap-preview playback failed", t)
        autoPreviewOwnsPlayback = false
      }
    }
  }

  /**
   * Lightweight loading indicator for the tap preview: set immediately on tap, cleared when the
   * compositor PROVES it presented a frame after the tap (renderedFrames advanced past the
   * baseline), or on timeout, or when the draft ends. During playback the indicator never shows -
   * frames are already flowing.
   */
  private fun beginEffectPreviewLoadingWatch() {
    effectPreviewLoadingJob?.cancel()
    if (timelineEngine.isPlaying.value) {
      _effectPreviewLoading.value = false
      return
    }
    val baseline = playbackEngine.compositorStatsFlow.value?.renderedFrames ?: 0L
    _effectPreviewLoading.value = true
    effectPreviewLoadingJob = viewModelScope.launch {
      val deadline = android.os.SystemClock.elapsedRealtime() + EFFECT_PREVIEW_LOADING_TIMEOUT_MS
      while (isActive && android.os.SystemClock.elapsedRealtime() < deadline) {
        val stats = playbackEngine.compositorStatsFlow.value
        if (stats != null && stats.renderedFrames > baseline) break
        kotlinx.coroutines.delay(50L)
      }
      _effectPreviewLoading.value = false
    }
  }

  /** Stop only transport playback started by this panel, never playback started by the user. */
  private fun stopEffectAutoPreview() {
    val pauseOwnedPlayback = autoPreviewOwnsPlayback && timelineEngine.isPlaying.value
    cancelEffectPreviewRideAlong()
    if (pauseOwnedPlayback) timelineEngine.pause()
  }

  /** Ends any tap-preview state (auto playback + loading) without touching the drafts themselves. */
  private fun cancelEffectPreviewRideAlong() {
    effectAutoPreviewJob?.cancel()
    autoPreviewOwnsPlayback = false
    effectPreviewLoadingJob?.cancel()
    _effectPreviewLoading.value = false
  }

  // --- End CapCut-style tap preview ------------------------------------------------------------

  /** A fresh PERSON MASK for a body mask effect lands off the GL thread -> re-render the paused frame. */
  private fun installBodyMaskReadyHook() {
    if (com.example.engine.ai.cutout.SubjectCutoutRegistry.onMaskReady != null) return
    com.example.engine.ai.cutout.SubjectCutoutRegistry.onMaskReady = { id ->
      viewModelScope.launch {
        if (!timelineEngine.isPlaying.value) {
          runCatching { engineController.invalidateClip(id) }
          // invalidateClip only evicts caches; the compositor's render gate needs an explicit
          // requestRender or the freshly landed mask is first shown on the NEXT user interaction.
          playbackEngine.repaintPausedPreview()
        }
        // Fresh mask evidence while the compositor is OFF (exhausted retry budget, transient
        // activation miss) used to loop into a no-op repaint; give the engine one bounded
        // recovery attempt so the data is actually consumed.
        playbackEngine.onFreshTrackingDataForPreview()
      }
    }
  }

  private fun hydrateBodyReshape(clips: List<VideoClip>) {
    val fromTimeline = clips.mapNotNull { c ->
      c.bodyReshape?.let { c.id to com.example.engine.effects.BodyReshapeCodec.decode(it) }
    }.toMap().filterValues { it.isActive() }
    if (fromTimeline == bodyHydrated) return
    val changed = (fromTimeline.keys + bodyHydrated.keys).filter { fromTimeline[it] != bodyHydrated[it] }
    bodyHydrated = fromTimeline
    com.example.engine.effects.BodyWarpRegistry.update(fromTimeline)
    if (fromTimeline.isNotEmpty()) ensureBodySource()
    changed.forEach { id ->
      runCatching { engineController.invalidateClip(id) }
      // Committed reshape changed (commit / undo / project load): the warp input changed
      // under a paused preview, so repaint instead of waiting for the next seek.
      playbackEngine.repaintPausedPreview()
    }
  }

  /**
   * Committed pose-canvas Body Effects (skeleton / trails / particles) draw REAL BlazePose
   * landmarks in the compositor. After a process restart no draft ever ran, so without this
   * hydration the tracker would stay unregistered and every committed pose effect would render
   * nothing until the user happened to touch a reshape preset.
   */
  private fun hydrateBodyPoseEffects(timeline: com.example.domain.model.Timeline) {
    // Legacy Body presets were REMOVED from the catalog; their stale segments used to surface
    // on the Effect lane from OLD PROJECTS and render nothing (maskModeForType/poseOverlayForType
    // return null for them), and the only sweep ran inside commitClipEffect — i.e. only when the
    // user committed a new body preset on that same clip. A loaded project must never show an
    // unrenderable body segment: sweep the removed types at hydration, before any state reads.
    timeline.effectClips
      .filter { com.example.engine.effects.master.MasterEffectRegistry.isRemovedBodyType(it.effectType) }
      .forEach { runCatching { timelineEngine.deleteEffectClip(it.id) } }
    val liveEffectClips = timeline.effectClips.filterNot {
      com.example.engine.effects.master.MasterEffectRegistry.isRemovedBodyType(it.effectType)
    }
    repairDesyncedEffectWindows(liveEffectClips, timeline)
    val hasPoseEffect = liveEffectClips.any {
      com.example.engine.effects.master.MasterEffectRegistry.poseOverlayForType(it.effectType) != null
    }
    if (hasPoseEffect) ensureBodySource()
    // Committed mask FX (Body Blur / Silhouette / Outline / Glow / Pixelate / Spotlight) also
    // depend on an ASYNC mask landing after the first paused frame was drawn. After a process
    // restart no draft ever ran, so the only hook install lived in previewBodyDraft and the
    // committed effect stayed invisible on a paused preview until the user played or seeked.
    // The hook is idempotent (a no-op when previewBodyDraft already installed it).
    val hasMaskEffect = timeline.effectClips.any {
      com.example.engine.effects.master.MasterEffectRegistry.maskModeForType(it.effectType) != null
    }
    if (hasMaskEffect) installBodyMaskReadyHook()
  }

  /**
   * Repairs clip-based effect segments whose stored window no longer overlaps the target
   * clip's CURRENT bounds. Effects are independently movable timeline segments, but their
   * rendering requires the playhead to be inside BOTH the segment window and the visible
   * target clip (TimelineEvaluator): after the host clip was moved/trimmed/split, a stale
   * window evaluates nowhere while [EffectsEngine.committedDefinition] still reports the
   * preset as committed — "preset selected, success toast, nothing renders", the exact
   * reported symptom, with no UI hint. This pass runs on every timeline update (project
   * load, undo/redo, clip edits) and converges: a repaired window overlaps, so no write
   * repeats. Windows that still overlap are deliberate user placements and stay untouched.
   */
  private fun repairDesyncedEffectWindows(
    effectClips: List<com.example.domain.model.EffectClip>,
    timeline: com.example.domain.model.Timeline,
  ) {
    if (effectClips.none { it.targetClipId != null }) return
    var repaired = 0
    for (effect in effectClips) {
      val clipId = effect.targetClipId ?: continue
      val target = com.example.engine.effects.master.EffectLayerTarget.fromTimeline(timeline, clipId)
        ?: continue
      val clipStartMs = target.timelineStartMs
      val clipEndMs = clipStartMs + target.durationMs
      val windowEndMs = effect.timelineStartMs + effect.durationMs
      if (effect.timelineStartMs < clipEndMs && windowEndMs > clipStartMs) continue
      val isBodyEffect =
        com.example.engine.effects.master.MasterEffectRegistry.maskModeForType(effect.effectType) != null ||
        com.example.engine.effects.master.MasterEffectRegistry.poseOverlayForType(effect.effectType) != null
      val durationMs = if (isBodyEffect) {
        minOf(
          com.example.engine.effects.master.EffectsEngine.BODY_EFFECT_MAX_DURATION_MS,
          target.durationMs
        ).coerceAtLeast(0L)
      } else {
        target.durationMs
      }
      runCatching {
        timelineEngine.updateEffectClip(
          effect.copy(timelineStartMs = clipStartMs, durationMs = durationMs)
        )
        repaired++
      }
    }
    if (repaired > 0) {
      android.util.Log.w("StudioViewModel", "Repaired $repaired effect window(s) that no longer overlapped their target clip")
    }
  }

  /** Rebuilds slider state from the timeline after project load / undo / redo. */
  private fun hydrateFaceReshape(clips: List<VideoClip>) {
    val fromTimeline = clips.mapNotNull { c ->
      c.faceReshape?.let { c.id to com.ahstudio.face.deformation.DeformationCodec.decode(it) }
    }.toMap().filterValues { it.isFaceDeformActive() }
    if (fromTimeline == _faceDeform.value.filterValues { it.isFaceDeformActive() }) return
    val changed = (fromTimeline.keys + _faceDeform.value.keys).filter { fromTimeline[it] != _faceDeform.value[it] }
    _faceDeform.value = fromTimeline
    com.ahstudio.face.deformation.FaceWarpRegistry.update(fromTimeline)
    if (fromTimeline.isNotEmpty()) ensureFaceSource()
    changed.forEach { id -> runCatching { engineController.invalidateClip(id) } }
  }

  // --- Master Retouch -----------------------------------------------------------------------

  /** Mirrors timeline retouch JSON into the render host + installs the mesh source when needed. */
  private fun hydrateRetouch(clips: List<VideoClip>) {
    com.example.engine.retouch.RetouchEngineHost.syncFromTimeline(clips)
    val activeClips = clips.filter { c ->
      !c.retouchJson.isNullOrBlank() && com.example.engine.retouch.RetouchEngineHost.isActive(c.id)
    }
    if (activeClips.isNotEmpty()) {
      ensureFaceSource()
      ensureRetouchSources()
      activeClips.forEach { warmRetouchTimelineForClip(it) }
    }
  }

  /** The clip the Retouch panel edits: selected main/overlay clip, else the clip under the playhead. */
  fun getSelectedRetouchClip(): VideoClip? = getSelectedCutoutClip()

  /** Retouch state for the panel (decoded from the timeline - the single source of truth). */
  fun retouchStateOf(clipId: String?): com.example.engine.retouch.state.RetouchState {
    val clip = clipId?.let { id -> (timelineEngine.timeline.value.videoClips + timelineEngine.timeline.value.overlayClips).firstOrNull { it.id == id } }
    return com.example.engine.retouch.RetouchEngineHost.decodeOrDefault(clip?.retouchJson)
  }

  /** Writes a tool intensity (write-through; undo coalesced by the timeline engine). */
  fun setRetouchTool(clipId: String, faceKey: String, category: com.example.engine.retouch.core.RetouchCategory, toolId: String, value: Float) {
    val spec = com.example.engine.retouch.core.RetouchCatalog.toolOf(toolId) ?: return
    // ONE store dispatch (RetouchToolStores) - the same one presets and resets use, so a slider
    // can never write a different store than the preset that applied the same tool.
    val state = retouchStateOf(clipId)
    val updated = when (spec.category) {
      com.example.engine.retouch.core.RetouchCategory.CLEANUP,
      com.example.engine.retouch.core.RetouchCategory.ADVANCED ->
        com.example.engine.retouch.core.RetouchToolStores.writeClipLevel(state, spec, value)
      else -> com.example.engine.retouch.core.RetouchToolStores.write(state, faceKey, spec, value)
    }
    commitRetouch(clipId, updated)
  }

  fun setRetouchMaster(clipId: String, value: Float) {
    val state = retouchStateOf(clipId)
    commitRetouch(clipId, state.copy(masterIntensity = value.coerceIn(0f, 2f)))
  }

  fun setRetouchAdvanced(clipId: String, toolId: String, value: Float) {
    val state = retouchStateOf(clipId)
    commitRetouch(clipId, state.copy(advanced = state.advanced + (toolId to value.coerceIn(-1f, 1f))))
  }

  fun setRetouchMakeupStyle(clipId: String, faceKey: String, toolId: String, style: String) {
    val state = retouchStateOf(clipId)
    val fs = state.faceState(faceKey)
    val m = fs.makeup
    commitRetouch(clipId, state.withFaceState(faceKey, fs.copy(makeup = m.copy(styles = m.styles + (toolId to style)))))
  }

  fun setRetouchColor(clipId: String, faceKey: String, store: String, toolId: String, argb: Long) {
    val state = retouchStateOf(clipId)
    val fs = state.faceState(faceKey)
    // Store ids come from RetouchToolStores (the writer that owns them), not from string
    // literals that a UI call site has to keep in sync by hand.
    val updated = when (store) {
      com.example.engine.retouch.core.RetouchToolStores.STORE_LIPS ->
        fs.copy(colors = fs.colors + (toolId to argb))
      com.example.engine.retouch.core.RetouchToolStores.STORE_MAKEUP ->
        fs.copy(makeup = fs.makeup.copy(colors = fs.makeup.colors + (toolId to argb)))
      com.example.engine.retouch.core.RetouchToolStores.STORE_HAIR ->
        fs.copy(hair = fs.hair.copy(colorArgb = argb))
      else -> fs
    }
    commitRetouch(clipId, state.withFaceState(faceKey, updated))
  }

  fun resetRetouchTool(clipId: String, faceKey: String, category: com.example.engine.retouch.core.RetouchCategory, toolId: String) {
    val spec = com.example.engine.retouch.core.RetouchCatalog.toolOf(toolId) ?: return
    val state = retouchStateOf(clipId)
    // Symmetric with setRetouchTool: removes the intensity AND any colour/style it wrote.
    val updated = when (spec.category) {
      com.example.engine.retouch.core.RetouchCategory.CLEANUP,
      com.example.engine.retouch.core.RetouchCategory.ADVANCED ->
        com.example.engine.retouch.core.RetouchToolStores.removeClipLevel(state, spec)
      else -> com.example.engine.retouch.core.RetouchToolStores.remove(state, faceKey, spec)
    }
    if (updated == state) return
    commitRetouch(clipId, updated)
  }

  fun resetAllRetouch(clipId: String) {
    selectedRelightLightId = null
    com.example.engine.retouch.lighting.RelightLayoutCache.clearForClip(clipId)
    timelineEngine.setClipRetouch(clipId, null)
    com.example.engine.retouch.RetouchEngineHost.applyToEngine(clipId, com.example.engine.retouch.state.RetouchState())
    com.example.engine.retouch.BrushMaskStore.invalidate(clipId)
    com.example.engine.retouch.cleanup.ObjectCleanupEngine.invalidate(clipId)
    // SKIN PRESETS FIX (reveal, symmetric with commitRetouch): a reset of an off-screen clip
    // must be visible too - the user pressed Reset on the clip the panel edits, so the preview
    // must show exactly that clip's original picture.
    revealClipForLookPreview(mediaClip(clipId))
    refreshCurrentFrame(preferClipId = clipId)
  }

  fun setRetouchCompare(clipId: String, on: Boolean) {
    com.example.engine.retouch.RetouchEngineHost.setBypass(clipId, on)
    _retouchCompareClips.value = if (on) _retouchCompareClips.value + clipId else _retouchCompareClips.value - clipId
    refreshCurrentFrame(preferClipId = clipId)
  }

  /** Preview-only Before & After split-face compare: left half original, right half enhanced. */
  fun setRetouchSplitPreview(clipId: String, on: Boolean) {
    if (clipId.isBlank()) return
    com.example.engine.retouch.RetouchEngineHost.setSplitPreview(clipId, on)
    _retouchSplitClips.value = if (on) _retouchSplitClips.value + clipId else _retouchSplitClips.value - clipId
    if (!on) {
      com.example.engine.retouch.RetouchEngineHost.setSplitPosition(clipId, null)
      _retouchSplitPositions.value = _retouchSplitPositions.value - clipId
    }
    refreshCurrentFrame(preferClipId = clipId)
  }

  fun setRetouchSplitPosition(clipId: String, fraction: Float?) {
    if (clipId.isBlank()) return
    com.example.engine.retouch.RetouchEngineHost.setSplitPosition(clipId, fraction)
    _retouchSplitPositions.value = if (fraction == null) {
      _retouchSplitPositions.value - clipId
    } else {
      _retouchSplitPositions.value + (clipId to fraction.coerceIn(0.05f, 0.95f))
    }
    refreshCurrentFrame(preferClipId = clipId)
  }

  // --- Retouch preview overlay <-> panel shared UI state ------------------------------------

  /** One detected face for the preview overlay (bounds in upright-frame normalized space). */
  data class RetouchFaceBox(
    val faceKey: String,
    val left: Float, val top: Float, val right: Float, val bottom: Float,
  )

  /** Face slot the Retouch panel edits; shared with the preview overlay face chips. */
  private val _retouchSelectedFace = MutableStateFlow(com.example.engine.retouch.state.RetouchState.FACE_PRIMARY)
  val retouchSelectedFace: StateFlow<String> = _retouchSelectedFace

  fun selectRetouchFace(key: String) { _retouchSelectedFace.value = key }

  /** Clips whose retouch stack is currently bypassed (Hold-to-compare). */
  private val _retouchCompareClips = MutableStateFlow<Set<String>>(emptySet())
  val retouchCompareClips: StateFlow<Set<String>> = _retouchCompareClips

  /** Clips showing Before & After split-face preview (preview only, never exported). */
  private val _retouchSplitClips = MutableStateFlow<Set<String>>(emptySet())
  val retouchSplitClips: StateFlow<Set<String>> = _retouchSplitClips

  /** Optional user-dragged split X fraction (0..1) per clip; absent = auto face-center. */
  private val _retouchSplitPositions = MutableStateFlow<Map<String, Float>>(emptyMap())
  val retouchSplitPositions: StateFlow<Map<String, Float>> = _retouchSplitPositions

  /** Faces detected at the playhead with their boxes (overlay face chips). */
  fun retouchPreviewFaces(clipId: String): List<RetouchFaceBox> {
    val clip = mediaClip(clipId) ?: return emptyList()
    ensureRetouchSources()
    val sourceTimeUs = clip.timelineToSourceMs(timelineEngine.currentPositionMs.value).coerceAtLeast(0L) * 1000L
    return com.example.engine.retouch.detection.RetouchDetection
      .meshesAt(clipId, sourceTimeUs, false)
      .map { m -> RetouchFaceBox(m.faceKey, m.bounds[0], m.bounds[1], m.bounds[2], m.bounds[3]) }
  }

  /** Stable face slots detected at the playhead (panel face targeting). */
  fun retouchDetectedFaceKeys(clipId: String): List<String> {
    return retouchPreviewFaces(clipId).map { it.faceKey }
      .ifEmpty { listOf(com.example.engine.retouch.state.RetouchState.FACE_PRIMARY) }
  }

  /** Adds a painted stroke to a brush tool's mask. */
  fun addRetouchStroke(clipId: String, faceKey: String, toolId: String, stroke: com.example.engine.retouch.state.RetouchStroke) {
    val state = retouchStateOf(clipId)
    val fs = state.faceState(faceKey)
    val updated = fs.copy(
      strokes = fs.strokes + (toolId to (fs.strokes[toolId].orEmpty() + stroke)),
      // Fix (retouch audit B4): the catalog's hair brush tool id is "hair_color"; the legacy
      // "hair" key never matched, so the mask epoch never advanced for hair strokes. Keep the
      // legacy bump for old projects and bump for the real catalog id too.
      hair = if (toolId == "hair" || toolId == "hair_color") fs.hair.copy(maskEpoch = fs.hair.maskEpoch + 1) else fs.hair,
    )
    commitRetouch(clipId, state.withFaceState(faceKey, updated))
  }

  fun clearRetouchStrokes(clipId: String, faceKey: String, toolId: String) {
    val state = retouchStateOf(clipId)
    val fs = state.faceState(faceKey)
    commitRetouch(clipId, state.withFaceState(faceKey, fs.copy(strokes = fs.strokes - toolId)))
  }

  fun setRetouchCleanupStrokes(clipId: String, strokes: List<com.example.engine.retouch.state.RetouchStroke>) {
    val state = retouchStateOf(clipId)
    commitRetouch(clipId, state.copy(cleanup = state.cleanup.copy(strokes = strokes, epoch = state.cleanup.epoch + 1)))
  }

  /**
   * Appends ONE cleanup stroke against the CURRENT state (VM-side), replacing the UI's
   * `setRetouchCleanupStrokes(state.cleanup.strokes + stroke)` pattern.
   *
   * Fix (retouch audit UI, CRITICAL): the brush canvas captures `onStrokeFinished` in a
   * `pointerInput(Unit)` lambda on first composition, so the lambda held the FIRST snapshot of
   * `state.cleanup.strokes` forever — stroke 2 committed `[stroke2]`, erasing stroke 1 from
   * engine state, JSON, undo history and canvas. Appending VM-side (like [addRetouchStroke])
   * makes every stroke survive.
   */
  fun addRetouchCleanupStroke(clipId: String, stroke: com.example.engine.retouch.state.RetouchStroke) {
    val state = retouchStateOf(clipId)
    commitRetouch(clipId, state.copy(cleanup = state.cleanup.copy(strokes = state.cleanup.strokes + stroke, epoch = state.cleanup.epoch + 1)))
  }

  fun setRetouchCleanupIntensity(clipId: String, toolId: String, value: Float) {
    val state = retouchStateOf(clipId)
    commitRetouch(
      clipId,
      state.copy(cleanup = state.cleanup.copy(intensities = state.cleanup.intensities + (toolId to value.coerceIn(0f, 1f))))
    )
  }

  fun setRetouchCleanupBindToFace(clipId: String, bind: Boolean) {
    val state = retouchStateOf(clipId)
    commitRetouch(clipId, state.copy(cleanup = state.cleanup.copy(bindToFace = bind, epoch = state.cleanup.epoch + 1)))
  }

  /** The mutually exclusive light-look tool ids (single source of truth: RetouchPresets). */
  private val lightLookKeys = com.example.engine.retouch.core.RetouchPresets.LIGHT_LOOK_TOOLS

  fun setRetouchLight(clipId: String, faceKey: String, field: String, value: Float) {
    val state = retouchStateOf(clipId)
    val fs = state.faceState(faceKey)
    val l = fs.lighting
    // LIGHT-CONTROL HONESTY (audit E7, CapCut contract): the control the user touches is the
    // one in charge. A look preset (Studio/Soft/Directional/...) hard-codes its own direction
    // and softness and PortraitLightingEngine applies THOSE instead of the manual fields, so
    // moving a manual slider while a look was active silently did nothing. Touching one now
    // retires the look; its strength transfers to the additive "relighting" tool in the SAME
    // commit so the light neither jumps off nor double-applies, and the manual values render.
    // Temperature stays additive by design (look temperature + tool temperature).
    val manualTakesCharge = field == "azimuth" || field == "elevation" || field == "softness"
    val lookActive = manualTakesCharge && lightLookKeys.any { (l.intensities[it] ?: 0f) > 0.001f }
    val intensities = if (lookActive) {
      val lookStrength = lightLookKeys.maxOf { l.intensities[it] ?: 0f }
      val cleaned = l.intensities.filterKeys { it !in lightLookKeys }
      cleaned + ("relighting" to maxOf(cleaned["relighting"] ?: 0f, lookStrength))
    } else l.intensities
    val updated = when (field) {
      "azimuth" -> l.copy(azimuth = value.coerceIn(0f, 360f), intensities = intensities)
      "elevation" -> l.copy(elevation = value.coerceIn(0f, 90f), intensities = intensities)
      "softness" -> l.copy(softness = value.coerceIn(0f, 1f), intensities = intensities)
      "temperature" -> l.copy(temperature = value.coerceIn(-1f, 1f))
      "shadow" -> l.copy(shadow = value.coerceIn(0f, 1f))
      "highlight" -> l.copy(highlight = value.coerceIn(0f, 1f))
      // Audit E8: the old "radius" branch wrote state nothing ever rendered (no uRadius in
      // LIGHT_FS) - the dead Radius slider and its state field were removed.
      else -> l
    }
    commitRetouch(clipId, state.withFaceState(faceKey, fs.copy(lighting = updated)))
  }

  // ---- Positional relight light sources (multi-light) ---------------------------------------
  // Every mutation funnels through commitRetouch -> setClipRetouch (RETOUCH_EDIT history,
  // coalesced per clip), so add/duplicate/delete/move/resize/keyframe edits are all undoable
  // and persist in the project JSON exactly like every other retouch field.

  /** The light the panel and the preview handles operate on (shared UI selection). */
  var selectedRelightLightId: String? by mutableStateOf(null)

  fun relightLightsOf(clipId: String, faceKey: String): List<com.example.engine.retouch.state.RelightSource> =
    retouchStateOf(clipId).faceState(faceKey).lighting.lights

  fun addRelightLight(clipId: String, faceKey: String, seedFromPreset: Boolean = false): String? {
    val state = retouchStateOf(clipId)
    val fs = state.faceState(faceKey)
    if (fs.lighting.lights.size >= com.example.engine.retouch.state.RelightSource.MAX_LIGHTS) return null
    val id = "relight_" + java.util.UUID.randomUUID().toString().take(8)
    val index = fs.lighting.lights.size
    val rawIntensity = if (seedFromPreset) fs.lighting.intensityOf("relighting") else 0f
    val startIntensity = if (rawIntensity > 0.001f) rawIntensity.coerceIn(0.15f, 1.5f) else 0.7f
    val presetTemp = fs.lighting.temperature
    val light = com.example.engine.retouch.state.RelightSource(
      id = id,
      name = "Light ${index + 1}",
      intensity = startIntensity,
      temperature = presetTemp,
    )
    commitRetouch(
      clipId,
      state.withFaceState(faceKey, fs.copy(lighting = fs.lighting.copy(lights = fs.lighting.lights + light))),
    )
    selectedRelightLightId = id
    return id
  }

  /**
   * PRESETS CONNECT TO THE ADDED LIGHT DIRECTLY. Applying a look preset to the selected
   * positional light reconfigures THAT source (geometry, softness, strength, temperature,
   * color) from [RetouchPresets.LIGHT_LOOK_PROFILES] and records the look on the light
   * ([RelightSource.lookId]) so the gallery badge and the panel chips stay in sync. One commit
   * = one undoable RETOUCH_EDIT step, like every other light edit. Tapping the SAME look again
   * is a no-op (the light is already that look; fine-tune with the sliders).
   */
  fun applyRelightLookToLight(clipId: String, faceKey: String, lightId: String, lookToolId: String): Boolean {
    val profile = com.example.engine.retouch.core.RetouchPresets.lightLookProfileFor(lookToolId) ?: return false
    val state = retouchStateOf(clipId)
    val fs = state.faceState(faceKey)
    val light = fs.lighting.lights.firstOrNull { it.id == lightId } ?: return false
    val configured = light.copy(
      enabled = true,
      radius = profile.radius,
      spreadX = profile.spreadX,
      spreadY = profile.spreadY,
      rotation = profile.rotation,
      feather = profile.feather,
      falloff = profile.falloff,
      intensity = profile.intensity,
      temperature = profile.temperature,
      colorArgb = profile.colorArgb,
      lookId = lookToolId,
    )
    if (configured == light) return true
    updateRelightLight(clipId, faceKey, lightId) { configured }
    return true
  }

  /**
   * The redesigned Relighting workspace's preset tap handler (18-preset row).
   *
   * LOOK presets (Studio/Soft/Directional/.../Portrait Light - the ids with a
   * [com.example.engine.retouch.core.RetouchPresets.LIGHT_LOOK_PROFILES] entry) reconfigure ONE
   * positional light and SELECT it, so the draggable circle on the preview IS the preset:
   *  1. a light already bound to this look ([RelightSource.lookId]) is reused - switching
   *     presets never piles up duplicate lights;
   *  2. else the currently selected light is reconfigured;
   *  3. else the FIRST existing light is rebound (a preset never resets unrelated lights;
   *     only this one changes);
   *  4. else (no lights at all) ONE new light is added, seeded from the profile in one commit.
   *
   * TONE presets (Shadow Recovery, Face Exposure, ... - pure face-light grades) go through the
   * existing [applyRetouchPreset] path (real PresetConfig, one undo step, single-look
   * replacement semantics) without touching positional lights.
   */
  fun applyRelightPresetFromWorkspace(clipId: String, faceKey: String, tool: com.example.engine.retouch.core.RetouchToolSpec) {
    val profile = com.example.engine.retouch.core.RetouchPresets.lightLookProfileFor(tool.id)
    if (profile == null) {
      applyRetouchPreset(clipId, faceKey, tool)
      return
    }
    val lights = relightLightsOf(clipId, faceKey)
    // 1. reuse the light already bound to this look.
    lights.firstOrNull { it.lookId == tool.id }?.let { bound ->
      applyRelightLookToLight(clipId, faceKey, bound.id, tool.id)
      selectedRelightLightId = bound.id
      return
    }
    // 2. reconfigure the selected light.
    val selectedId = selectedRelightLightId
    if (selectedId != null && lights.any { it.id == selectedId } &&
      applyRelightLookToLight(clipId, faceKey, selectedId, tool.id)
    ) {
      return
    }
    // 3. rebind the first existing light (only its geometry/look changes).
    lights.firstOrNull()?.let { first ->
      applyRelightLookToLight(clipId, faceKey, first.id, tool.id)
      selectedRelightLightId = first.id
      return
    }
    // 4. no lights yet: create ONE light already configured with the profile (single undo step).
    val state = retouchStateOf(clipId)
    val fs = state.faceState(faceKey)
    if (fs.lighting.lights.size >= com.example.engine.retouch.state.RelightSource.MAX_LIGHTS) return
    val newId = "relight_" + java.util.UUID.randomUUID().toString().take(8)
    val created = com.example.engine.retouch.state.RelightSource(
      id = newId,
      name = "Light ${fs.lighting.lights.size + 1}",
      enabled = true,
      radius = profile.radius,
      spreadX = profile.spreadX,
      spreadY = profile.spreadY,
      rotation = profile.rotation,
      feather = profile.feather,
      falloff = profile.falloff,
      intensity = profile.intensity,
      temperature = profile.temperature,
      colorArgb = profile.colorArgb,
      lookId = tool.id,
    )
    commitRetouch(
      clipId,
      state.withFaceState(faceKey, fs.copy(lighting = fs.lighting.copy(lights = fs.lighting.lights + created))),
    )
    selectedRelightLightId = newId
  }

  fun updateRelightLight(clipId: String, faceKey: String, lightId: String, transform: (com.example.engine.retouch.state.RelightSource) -> com.example.engine.retouch.state.RelightSource) {
    val state = retouchStateOf(clipId)
    val fs = state.faceState(faceKey)
    val lights = fs.lighting.lights
    val idx = lights.indexOfFirst { it.id == lightId }
    if (idx < 0) return
    val updated = transform(lights[idx])
    if (updated == lights[idx]) return
    val newLights = lights.toMutableList(); newLights[idx] = updated
    commitRetouch(
      clipId,
      state.withFaceState(faceKey, fs.copy(lighting = fs.lighting.copy(lights = newLights))),
    )
  }

  fun duplicateRelightLight(clipId: String, faceKey: String, lightId: String) {
    val state = retouchStateOf(clipId)
    val fs = state.faceState(faceKey)
    val src = fs.lighting.lights.firstOrNull { it.id == lightId } ?: return
    if (fs.lighting.lights.size >= com.example.engine.retouch.state.RelightSource.MAX_LIGHTS) return
    val id = "relight_" + java.util.UUID.randomUUID().toString().take(8)
    // A duplicate starts beside its source (a face-width to the right) so the user sees two
    // independent handles immediately. Clear lookId so the original keeps its preset binding.
    val copy = src.copy(
      id = id,
      name = "${src.name} copy",
      x = (src.x + 0.12f).coerceIn(0.02f, 0.98f),
      offsetX = (src.offsetX + 1.0f).coerceIn(
        com.example.engine.retouch.lighting.RelightSliderMath.OFFSET_MIN,
        com.example.engine.retouch.lighting.RelightSliderMath.OFFSET_MAX,
      ),
      lookId = "",
      keyframes = src.keyframes.mapValues { (_, frames) -> frames.map { it.copy() } },
    )
    commitRetouch(
      clipId,
      state.withFaceState(faceKey, fs.copy(lighting = fs.lighting.copy(lights = fs.lighting.lights + copy))),
    )
    selectedRelightLightId = id
  }

  fun deleteRelightLight(clipId: String, faceKey: String, lightId: String) {
    val state = retouchStateOf(clipId)
    val fs = state.faceState(faceKey)
    if (fs.lighting.lights.none { it.id == lightId }) return
    val remaining = fs.lighting.lights.filter { it.id != lightId }
    commitRetouch(
      clipId,
      state.withFaceState(
        faceKey,
        fs.copy(lighting = fs.lighting.copy(lights = remaining)),
      ),
    )
    if (selectedRelightLightId == lightId) {
      selectedRelightLightId = remaining.firstOrNull()?.id
    }
    if (remaining.isEmpty()) {
      com.example.engine.retouch.lighting.RelightLayoutCache.clearForClip(clipId)
    }
  }

  fun resetRelightLight(clipId: String, faceKey: String, lightId: String) {
    updateRelightLight(clipId, faceKey, lightId) {
      com.example.engine.retouch.state.RelightSource(id = it.id, name = it.name)
    }
  }

  fun toggleRelightLight(clipId: String, faceKey: String, lightId: String, enabled: Boolean) {
    updateRelightLight(clipId, faceKey, lightId) { it.copy(enabled = enabled) }
  }

  /** Set or update the keyframe of one animatable property at the given clip-local time. */
  fun setRelightLightKeyframe(
    clipId: String,
    faceKey: String,
    lightId: String,
    key: String,
    tMs: Long,
    value: Float,
  ) {
    updateRelightLight(clipId, faceKey, lightId) { l ->
      val frames = (l.keyframes[key] ?: emptyList())
        .filter { kotlin.math.abs(it.tMs - tMs) > 16L } // one sample per ~frame; re-key replaces
        .sortedBy { it.tMs }
      val updated = (frames + com.example.engine.retouch.state.RelightKeyframe(tMs, value)).sortedBy { it.tMs }
      l.copy(keyframes = l.keyframes + (key to updated))
    }
  }

  fun clearRelightLightKeyframes(clipId: String, faceKey: String, lightId: String, key: String) {
    updateRelightLight(clipId, faceKey, lightId) { l ->
      l.copy(keyframes = l.keyframes - key)
    }
  }

  /**
   * The clip-local media time the render pipeline will evaluate the light keyframes at for the
   * CURRENT playhead - the exact same time base the stage feeds RelightLights (speed/trim/
   * reverse aware via VideoClip.timelineToSourceMs), so a key dropped at the playhead is the
   * value rendered on that frame.
   */
  fun relightKeyTimeMs(clipId: String): Long {
    val clip = timelineEngine.timeline.value.videoClips.firstOrNull { it.id == clipId }
      ?: timelineEngine.timeline.value.overlayClips.firstOrNull { it.id == clipId }
      ?: return 0L
    return clip.timelineToSourceMs(timelineEngine.currentPositionMs.value).coerceAtLeast(0L)
  }

  private fun commitRetouch(clipId: String, state: com.example.engine.retouch.state.RetouchState) {
    val json = com.example.engine.retouch.RetouchEngineHost.encode(state)
    timelineEngine.setClipRetouch(clipId, json)
    com.example.engine.retouch.RetouchEngineHost.applyToEngine(clipId, state)
    // First retouch edit of the session flips the preview to the GPU compositor (the only
    // renderer the retouch stage lives in). Breadcrumb that transition: a report whose last
    // line is this breadcrumb pins the crash/freeze to the compositor switch, not the panel.
    if (!retouchActivationLogged) {
      retouchActivationLogged = true
      com.example.diagnostics.CrashReport.breadcrumb("retouch: first edit committed -> compositor switch")
    }
    ensureRetouchSources()
    // SKIN PRESETS FIX (reveal-before-refresh, 2026-11-21): the panel edits the timeline-SELECTED
    // clip (getSelectedRetouchClip prefers selectedClipIds / selectedElement; the playhead clip
    // is only the fallback), while the live preview renders the clip under the PLAYHEAD. When
    // that selection is stale (the clip was tapped earlier, then the user scrubbed away) or
    // points at an off-screen overlay, every preset tap / slider tick / stroke wrote state to an
    // INVISIBLE clip: the panel showed the preset applied while the preview changed nothing -
    // the reported "skin presets select but nothing happens / face colour never changes" bug
    // (reported twice). The Filters panel already solves exactly this with
    // revealClipForLookPreview (seek the playhead onto the edited clip when it is off screen);
    // retouch edits now reveal the same way, so an edit always lands on the frame the user is
    // looking at. Self-limiting: after the first seek the clip is on screen and every later
    // commit no-ops (revealClipForLookPreview returns early when the clip is under the playhead).
    revealClipForLookPreview(mediaClip(clipId))
    val nonIdentity = !state.isIdentity()
    if (nonIdentity) {
      warmRetouchTimelineForClip(mediaClip(clipId))
    }
    // Synchronous first refresh: activates the compositor and renders the current frame.
    // On the very first preset tap this render usually has NO mesh cached yet (the async
    // warming kicked off above hasn't landed), so the plan is empty and the frame passes
    // through unchanged. That's expected — the second refresh below produces the visible
    // preset once the mesh is warm.
    refreshCurrentFrame(preferClipId = clipId)
    if (nonIdentity) {
      // FIX (skin-presets audit B1, CRITICAL): the first compositor render after a preset
      // tap runs BEFORE ClipMeshTracker's async analysis lands, so meshesAt(blocking=false)
      // returns emptyList(), the plan is empty, and RetouchStage returns srcTex unchanged
      // (the "preset does nothing" symptom). The async onMeshReady -> kickRetouchPreview ->
      // repaintPausedPreview -> requestRender chain is the only recovery, and it has
      // multiple silent-failure modes (compositor not active, compositorFailed latched,
      // isPlaying=true, surface lost).
      //
      // This fix warms the mesh for the CURRENT playhead frame synchronously on a background
      // thread (blocking=true caches the mesh in ClipMeshTracker.cache and fires
      // onMeshReady), then dispatches back to Main for a second refreshCurrentFrame. The
      // second render hits the cache, the plan is non-empty, the skin shader runs and the
      // preset becomes visible. The user perceives a brief delay (mesh analysis latency,
      // typically 50-300ms) then sees the preset applied, instead of "nothing happens".
      viewModelScope.launch(kotlinx.coroutines.Dispatchers.Default) {
        val clip = mediaClip(clipId)
        if (clip == null || !clip.isVideo) {
          kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
            refreshCurrentFrame(preferClipId = clipId)
          }
          return@launch
        }
        val timelineMs = timelineEngine.currentPositionMs.value
        val sourceTimeUs = clip.timelineToSourceMs(timelineMs).coerceAtLeast(0L) * 1000L
        val tracker = com.example.engine.retouch.detection.RetouchSourceInstaller.currentTracker()
        // blocking=true: runs the ML analysis synchronously on this background thread,
        // caches the result, and fires onMeshReady (which itself triggers a third repaint
        // via onRetouchMeshReady -> kickRetouchPreview -> repaintPausedPreview).
        runCatching { tracker?.meshAt(clipId, sourceTimeUs, blocking = true) }
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
          refreshCurrentFrame(preferClipId = clipId)
        }
      }
    }
  }

  /**
   * Copies [sourceClipId]'s retouch configuration (skin presets, skin tools, face, makeup, etc.)
   * across every video clip on the timeline in one undoable edit so multi-clip / split-clip
   * timelines show the effect across every point of the timeline.
   */
  fun applyRetouchToAllClips(sourceClipId: String): Boolean {
    val state = retouchStateOf(sourceClipId)
    val json = com.example.engine.retouch.RetouchEngineHost.encode(state)
    val changed = timelineEngine.setRetouchOnAllClips(json)
    if (!changed) return false
    val clips = timelineEngine.timeline.value.videoClips + timelineEngine.timeline.value.overlayClips
    com.example.engine.retouch.RetouchEngineHost.syncFromTimeline(clips)
    if (!state.isIdentity()) {
      ensureRetouchSources()
      timelineEngine.timeline.value.videoClips.forEach { warmRetouchTimelineForClip(it) }
    }
    // SKIN PRESETS FIX (reveal, symmetric with commitRetouch): "Apply to all" copies the edited
    // clip's look everywhere - the preview must show the clip the look came FROM.
    revealClipForLookPreview(mediaClip(sourceClipId))
    refreshCurrentFrame(preferClipId = sourceClipId)
    return true
  }

  private fun warmRetouchTimelineForClip(clip: VideoClip?) {
    val target = clip ?: return
    if (!target.isVideo) return
    val tracker = com.example.engine.retouch.detection.RetouchSourceInstaller.currentTracker() ?: return
    val loMs = minOf(target.sourceStartMs, target.sourceEndMs).coerceAtLeast(0L)
    val hiMs = maxOf(target.sourceStartMs, target.sourceEndMs).coerceAtLeast(loMs + target.durationMs)
    tracker.warmPreviewTimeline(target.id, loMs * 1000L, hiMs * 1000L)
  }

  @Volatile private var retouchActivationLogged = false

  private fun ensureRetouchSources() {
    // THE BOX-LEVEL FALLBACK MUST EXIST whenever retouch runs. It used to be installed only
    // when face-deform / AR state was non-empty (ensureFaceSource's `need` gate), so on a
    // fresh session RetouchDetection.boxSource was null: when the mesh detection returned
    // nothing (point-less BOUNDING_BOX_ONLY-style result, model range limit, native load
    // failure), meshesAt had NO fallback -> honest NO_FACE -> the user saw "face detect ni
    // kr raha" even though the bundled face detector (ClipFaceTracker) could detect the face.
    // Installed FIRST so RetouchSourceInstaller.ensure's boxSource read (last line) sees it.
    ensureFaceSource(force = true)
    if (com.example.engine.retouch.RetouchEngineHost.meshSource == null) {
      com.example.engine.retouch.detection.RetouchSourceInstaller.ensure(
        getApplication(),
        uriFor = { id -> mediaClip(id)?.uri },
        onMeshReady = ::onRetouchMeshReady,
      )
    } else {
      // ViewModel instances are recreated on editor re-entry while the tracker survives:
      // rebind the repaint hook so the async-mesh refresh keeps working in THIS session.
      com.example.engine.retouch.detection.RetouchSourceInstaller.currentTracker()
        ?.onMeshReady = ::onRetouchMeshReady
    }
  }

  @Volatile private var lastRetouchMeshKickMs = 0L

  /**
   * A face-mesh analysis for a PREVIEW request landed off the GL thread -> re-render the paused
   * frame. Without this the FIRST preset tap (and every tap before the analysis of the paused
   * frame lands) rendered with empty meshes -> pass-through -> the ORIGINAL frame stayed on
   * screen and the freshly applied preset looked dead until the next seek/play. Same contract
   * as the proven body-pose (onPoseDetected) and person-mask (onMaskReady) hooks.
   */
  @Volatile private var retouchMeshKickPending = false

  private fun onRetouchMeshReady(clipId: String) {
    viewModelScope.launch(kotlinx.coroutines.Dispatchers.Main) {
      val now = android.os.SystemClock.uptimeMillis()
      if (timelineEngine.isPlaying.value) return@launch
      if (now - lastRetouchMeshKickMs > 100) {
        lastRetouchMeshKickMs = now
        kickRetouchPreview(clipId)
      } else {
        // TRAILING EDGE (audit E9): a mesh result landing inside the 100 ms window used to be
        // DROPPED - the paused preview then kept showing the pre-edit frame until the next
        // user interaction. Schedule the repaint for the end of the window instead.
        if (retouchMeshKickPending) return@launch
        retouchMeshKickPending = true
        kotlinx.coroutines.delay(101L - (now - lastRetouchMeshKickMs))
        retouchMeshKickPending = false
        if (!timelineEngine.isPlaying.value) {
          lastRetouchMeshKickMs = android.os.SystemClock.uptimeMillis()
          kickRetouchPreview(clipId)
        }
      }
    }
  }

  private fun kickRetouchPreview(clipId: String) {
    runCatching { engineController.invalidateClip(clipId) }
    // invalidateClip only evicts caches; the compositor render gate needs an explicit
    // requestRender or the landed mesh is first shown on the NEXT user interaction.
    playbackEngine.repaintPausedPreview()
  }

  /**
   * The RESET half of a preset tap: clears EVERY value the preset's configuration wrote (the
   * primary tool AND its supporting keys, colors, hair color) - symmetric with
   * [applyRetouchPreset], so apply -> adjust -> Reset returns to a clean state. One commit
   * (one undo step). Falls back to the per-tool reset for tools without a configuration.
   */
  fun resetRetouchPreset(
    clipId: String,
    faceKey: String,
    tool: com.example.engine.retouch.core.RetouchToolSpec,
  ) {
    val state = retouchStateOf(clipId)
    val updated = com.example.engine.retouch.core.RetouchPresets.removePreset(state, faceKey, tool.id)
    if (updated == state) {
      // Select-only presets (Master Strength / Cleanup Brush) or unknown ids: keep the exact
      // per-tool reset semantics the panel always had.
      val category = tool.category
      when {
        category == com.example.engine.retouch.core.RetouchCategory.ADVANCED && tool.id == "master" ->
          setRetouchMaster(clipId, 1f)
        category == com.example.engine.retouch.core.RetouchCategory.ADVANCED ->
          setRetouchAdvanced(clipId, tool.id, 0f)
        category == com.example.engine.retouch.core.RetouchCategory.CLEANUP ->
          setRetouchCleanupIntensity(clipId, tool.id, 0f)
        else -> resetRetouchTool(clipId, faceKey, category, tool.id)
      }
      return
    }
    commitRetouch(clipId, updated)
    android.util.Log.i("SkinRetouch", "SKIN_PRESET_RESET preset=${tool.id} clip=$clipId face=$faceKey")
  }

  // --- Live Preview indicator: REAL render feedback, not a static label -----------------------

  /**
   * Sampled render feedback for the preview overlay's "Live preview" pill. The GL stage notes
   * every preview pass (changed output? face count?); this poller combines it with the
   * committed retouch state so the pill shows: LIVE (displayed frame is the processed output),
   * NO_FACE (state active but detection found no face - honest), or IDLE (nothing applied).
   */
  private val _retouchPillState =
    kotlinx.coroutines.flow.MutableStateFlow(com.example.engine.retouch.RetouchRenderFeedback.Snapshot(0L, null, false, 0, false))
  val retouchPillState: kotlinx.coroutines.flow.StateFlow<com.example.engine.retouch.RetouchRenderFeedback.Snapshot> = _retouchPillState

  /**
   * Why the retouch stage is passing frames through right now, or null when it is rendering.
   * Published by the stage itself (shader failure, latch, no face, bypass, identity), so the UI
   * never has to guess and a user report can be matched to a cause.
   */
  private val _retouchBlockedReason = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
  val retouchBlockedReason: kotlinx.coroutines.flow.StateFlow<String?> = _retouchBlockedReason

  private var retouchPillJob: kotlinx.coroutines.Job? = null

  private fun ensureRetouchPillPoller() {
    if (retouchPillJob?.isActive == true) return
    retouchPillJob = viewModelScope.launch {
      // viewModelScope cancellation ends this loop (delay is a cancellation checkpoint).
      // 16-agent battery audit: the poll previously ran for the REST OF THE SESSION once the
      // Retouch tab had been opened (2.5 wake-ups/s forever). The pill is only visible while
      // the RETOUCH tab is up - park the loop while any other tab is active.
      while (true) {
        if (_activeToolbarTab.value != EditorToolbarTab.RETOUCH) {
          kotlinx.coroutines.delay(800)
          continue
        }
        val clip = getSelectedRetouchClip()
        val state = clip?.let { retouchStateOf(it.id) }
        val active = state != null && !state.isIdentity()
        if (!active) com.example.engine.retouch.RetouchRenderFeedback.markInactive()
        _retouchPillState.value = com.example.engine.retouch.RetouchRenderFeedback.snapshot()
        _retouchBlockedReason.value = com.example.engine.retouch.RetouchRenderFeedback.blockedReasonText()
        kotlinx.coroutines.delay(400)
      }
    }
  }

  /**
   * Applies a gallery preset's REAL configuration in ONE transaction: same state fields the
   * sliders write, one commit (one undo step), one preview refresh. Returns true when the
   * preset actually wrote values (select-only presets return false - honest, no fake success).
   */
  // --- Skin look presets (Natural / Smooth / Soft / Fair / Warm / Golden / Rosy / Bright /
  // Fresh) + their ten adjustments ------------------------------------------------------------
  //
  // These are NOT a parallel rendering system: they write the per-face [RetouchFaceState.skinLook]
  // / [RetouchFaceState.skinAdjust] fields, which the SAME [RetouchFrameProcessor.buildPlan]
  // evaluation reads and the SAME skin pass renders for preview and export. Every call is one
  // commit (one undo step) and immediately repaints the paused frame.

  /**
   * Taps a skin preset card: replaces the previous skin look (one preset at a time), stores its
   * configured intensity, clears the previous preset's adjustments, and commits once.
   * Returns true when a real preset was applied (unknown ids change nothing - never a fake
   * success).
   */
  fun applySkinPreset(clipId: String, faceKey: String, presetId: String): Boolean {
    val preset = com.example.engine.retouch.skin.SkinLookPresets.byId(presetId) ?: return false
    val state = retouchStateOf(clipId)
    val fs = state.faceState(faceKey)
    val updated = com.example.engine.retouch.skin.SkinLookPresets.applyPreset(fs, preset.id)
    if (updated == fs) return false
    commitRetouch(clipId, state.withFaceState(faceKey, updated))
    android.util.Log.i(
      "SkinRetouch",
      "SKIN_LOOK_SELECTED preset=${preset.id} clip=$clipId face=$faceKey " +
        "intensity=${preset.intensity} smoothness=${preset.smoothness} " +
        "brightness=${preset.brightness} warmth=${preset.warmth} skinTone=${preset.skinTone}",
    )
    return true
  }

  /** Removes the active skin look (and its adjustments) for a face. One commit. */
  fun clearSkinPreset(clipId: String, faceKey: String) {
    val state = retouchStateOf(clipId)
    val fs = state.faceState(faceKey)
    val updated = com.example.engine.retouch.skin.SkinLookPresets.clearPreset(fs)
    if (updated == fs) return
    commitRetouch(clipId, state.withFaceState(faceKey, updated))
  }

  /**
   * Moves ONE adjustment slider of the currently selected skin preset. Live preview updates
   * through the same commit path as a preset tap (no Apply button, no re-open of the panel).
   * A key/identity guard keeps a slider from writing state that would render nothing.
   */
  fun setSkinAdjustment(clipId: String, faceKey: String, key: String, value: Float) {
    val state = retouchStateOf(clipId)
    val fs = state.faceState(faceKey)
    val updated = com.example.engine.retouch.skin.SkinLookPresets.setAdjustment(fs, key, value)
    if (updated == fs) return
    commitRetouch(clipId, state.withFaceState(faceKey, updated))
  }

  /** Effective value of one adjustment for the face's active skin preset (panel slider). */
  fun skinAdjustmentValue(clipId: String, faceKey: String, key: String): Float {
    val fs = retouchStateOf(clipId).faceState(faceKey)
    return com.example.engine.retouch.skin.SkinLookPresets.adjustmentValue(fs, key)
  }

  fun applyRetouchPreset(
    clipId: String,
    faceKey: String,
    tool: com.example.engine.retouch.core.RetouchToolSpec,
  ): Boolean {
    val config = com.example.engine.retouch.core.RetouchPresets.configFor(tool.id)
    if (config == null || config.selectOnly) {
      android.util.Log.i(
        "SkinRetouch",
        "SKIN_PRESET_SELECTED preset=${tool.id} clip=$clipId face=$faceKey applied=false " +
          "(${config?.note ?: "unknown preset - not fabricated"})"
      )
      return false
    }
    val state = retouchStateOf(clipId)
    // PRESETS CONNECT TO THE SELECTED LIGHT: with a positional relight light selected, a look
    // preset reconfigures THAT light (the draggable circle) instead of piling another face-level
    // intensity onto the base pass. The face-level path below stays for the no-selection case.
    val routedLightId = selectedRelightLightId
    if (tool.id in lightLookKeys && routedLightId != null &&
      applyRelightLookToLight(clipId, faceKey, routedLightId, tool.id)
    ) {
      android.util.Log.i(
        "SkinRetouch",
        "SKIN_PRESET_SELECTED preset=${tool.id} target=light:$routedLightId clip=$clipId face=$faceKey"
      )
      return true
    }
    // Skin presets are mutually exclusive LOOKS (single active look per face): the new preset
    // replaces the previous skin look's state keys, so the previous preset's applied badge
    // genuinely clears instead of accumulating multiple checkmarks (the reported screenshot
    // bug). Brush-driven skin work (painted strokes) survives; other categories are additive.
    // Relighting look presets follow the same single-look contract (CapCut: one light at a
    // time) - tapping every light card used to accumulate all intensities into one blob.
    val replaced = com.example.engine.retouch.core.RetouchPresets.replaceSkinLook(state, faceKey, config)
    val replacedLight = com.example.engine.retouch.core.RetouchPresets.replaceLightLook(replaced, faceKey, config)
    val updated = com.example.engine.retouch.core.RetouchPresets.applyToState(replacedLight, faceKey, config)
    commitRetouch(clipId, updated)
    android.util.Log.i(
      "SkinRetouch",
      "SKIN_PRESET_SELECTED preset=${tool.id} clip=$clipId face=$faceKey " +
        "keys=${config.values.keys} colors=${config.colors.keys} brush=${config.armBrush} " +
        "master=${updated.masterIntensity} playheadMs=${timelineEngine.currentPositionMs.value} " +
        "note=${config.note}"
    )
    return true
  }

  // --- Background removal (AI cutout) ---------------------------------------------------------

  private var bgRemovalHydrated: Map<String, BgRemoveParams> = emptyMap()

  /** Clip the Remove BG panel acts on: the selected main/overlay clip, else the main clip under the playhead. */
  fun getSelectedCutoutClip(): VideoClip? {
    val tl = timelineEngine.timeline.value
    val all = tl.videoClips + tl.overlayClips
    val selectedId = timelineEngine.selectedClipIds.value.firstOrNull()
      ?: (timelineEngine.selectedElement.value as? SelectedTrackElement.Overlay)?.clipId
      ?: (timelineEngine.selectedElement.value as? SelectedTrackElement.Video)?.clipId
    all.find { it.id == selectedId }?.let { return it }
    val pos = timelineEngine.currentPositionMs.value
    return tl.videoClips.find { pos >= it.timelineStartMs && pos < it.timelineStartMs + it.durationMs }
      ?: tl.videoClips.firstOrNull()
  }

  /**
   * The clip the Chroma Key panel edits: only an explicit selection counts. With no selection the panel
   * edits the project default instead (see [setChromaKeyFor]), so a slider never silently keys whichever
   * clip the playhead happens to sit on.
   */
  fun getSelectedChromaClip(): VideoClip? {
    val tl = timelineEngine.timeline.value
    val selectedId = timelineEngine.selectedClipIds.value.firstOrNull()
      ?: (timelineEngine.selectedElement.value as? SelectedTrackElement.Overlay)?.clipId
      ?: (timelineEngine.selectedElement.value as? SelectedTrackElement.Video)?.clipId
    (tl.videoClips + tl.overlayClips).find { it.id == selectedId }?.let { return it }
    // No visual clip selected (or a text / sticker is selected): key the picture the playhead shows.
    val pos = timelineEngine.currentPositionMs.value
    return tl.videoClips.find { pos >= it.timelineStartMs && pos < it.timelineStartMs + it.durationMs }
  }

  /**
   * Writes a chroma key. With a clip it is stored on that clip (so it saves, undoes and exports with the
   * timeline and never keys another layer); with no clip it becomes the project default that every clip
   * without its own key inherits.
   */
  fun setChromaKeyFor(clipId: String?, settings: ChromaKeySettings) {
    if (clipId == null) timelineEngine.updateChromaKey(settings)
    else timelineEngine.updateClipChromaKey(clipId, settings)
  }

  /** Removes a clip's own chroma key (falling back to the project default), or resets the default itself. */
  fun resetChromaKey(clipId: String?) {
    if (clipId == null) {
      timelineEngine.updateChromaKey(ChromaKeySettings())
    } else if (!timelineEngine.clearClipChromaKey(clipId)) {
      timelineEngine.updateClipChromaKey(clipId, ChromaKeySettings())
    }
  }

  /** Copies the current key onto every clip and keeps it as the project default. One undo step. */
  fun applyChromaKeyToAllClips(settings: ChromaKeySettings) {
    timelineEngine.applyChromaKeyToAllClips(settings)
  }

  /**
   * Turns background removal on/off for a clip and stores its look on the clip, so it saves, undoes
   * and exports with the timeline. The compositor is fed by [hydrateBgRemoval] from the same timeline,
   * so preview and export always agree.
   */
  // --- Background-removal brush (restore / erase corrections) -------------------------------

  private val _cutoutBrushTool =
    kotlinx.coroutines.flow.MutableStateFlow(com.example.engine.ai.cutout.CutoutBrushTool())

  /** Which correction the next stroke makes, and its radius. UI state; the strokes are the document. */
  val cutoutBrushTool: kotlinx.coroutines.flow.StateFlow<com.example.engine.ai.cutout.CutoutBrushTool> =
    _cutoutBrushTool.asStateFlow()

  /** Main-track or overlay clip by id (the brush can target either). */
  private fun clipForBrush(clipId: String): VideoClip? {
    val tl = timelineEngine.timeline.value
    return tl.videoClips.firstOrNull { it.id == clipId }
      ?: tl.overlayClips.firstOrNull { it.id == clipId }
  }

  fun setCutoutBrushTool(tool: com.example.engine.ai.cutout.CutoutBrushTool) {
    _cutoutBrushTool.value = tool
  }

  /** Adds one painted stroke (normalised frame coordinates) to [clipId]'s existing correction list. */
  fun addCutoutBrushStroke(clipId: String, points: List<Float>, erase: Boolean, radius: Float) {
    if (points.size < 2 || points.size % 2 != 0) return
    val clip = clipForBrush(clipId) ?: return
    val params = BgRemoveCodec.decode(clip.bgRemove)
    val next = com.example.engine.ai.cutout.CutoutBrushStroke.sanitize(
      params.brush + com.example.engine.ai.cutout.CutoutBrushStroke(
        points = points, radius = radius, erase = erase,
      )
    )
    setBackgroundRemoval(clipId, true, params.copy(brush = next))
  }

  /** Removes the most recent stroke (the panel's Undo). */
  fun undoCutoutBrushStroke(clipId: String) {
    val clip = clipForBrush(clipId) ?: return
    val params = BgRemoveCodec.decode(clip.bgRemove)
    if (params.brush.isEmpty()) return
    setBackgroundRemoval(clipId, true, params.copy(brush = params.brush.dropLast(1)))
  }

  fun clearCutoutBrush(clipId: String) {
    val clip = clipForBrush(clipId) ?: return
    val params = BgRemoveCodec.decode(clip.bgRemove)
    if (params.brush.isEmpty()) return
    setBackgroundRemoval(clipId, true, params.copy(brush = emptyList()))
  }

  fun setBackgroundRemoval(clipId: String, enabled: Boolean, params: BgRemoveParams) {
    timelineEngine.setClipBgRemoval(clipId, enabled, BgRemoveCodec.encode(params))
    // The compositor's render gate has to be asked explicitly, exactly like the retouch and body
    // panels do: the timeline edit alone evicts caches but does not repaint the paused frame, so a
    // slider would appear to do nothing until the next seek or play.
    runCatching { engineController.invalidateClip(clipId) }
    playbackEngine.repaintPausedPreview()
  }

  /**
   * RESET: the original picture comes back, with every setting, brush stroke and stored matte
   * dropped, as ONE undo step.
   *
   * Nothing else about the clip is touched - not its position, scale, rotation, crop, duration or
   * timeline placement - and the source media file is never modified (the cutout is a matte plus
   * parameters, never an overwrite). Undo restores the cutout exactly as it was.
   */
  fun resetBackgroundRemoval(clipId: String) {
    timelineEngine.resetClipBackgroundRemoval(clipId)
    // The matte file belongs to the cutout, not to the project: dropping the record without dropping
    // the file would leave app storage growing forever (the old Reset did exactly that).
    com.example.engine.ai.cutout.ClipCutoutRunner.forget(clipId)
    runCatching { engineController.invalidateClip(clipId) }
    playbackEngine.repaintPausedPreview()
  }

  /**
   * Applies automatic background removal in one action.
   *
   * The method stays AUTO: the on-device subject segmenter handles people, pets and products, and a
   * colour key takes over only where no model can run. The key colour is detected from the picture
   * itself when the user has not chosen one, so the very first frame after the tap is already the
   * cutout rather than a pass-through.
   */
  fun autoRemoveBackground(clipId: String) {
    val clip = clipForBrush(clipId) ?: return
    // Defaults are METHOD_AUTO with the matte refinement at its neutral midpoint: one tap, no
    // per-clip setup, and every control still adjustable afterwards.
    val params = BgRemoveParams()
    setBackgroundRemoval(clipId, true, params)
    ensureKeyColour(clip, params)
  }

  /**
   * Detects the background colour of [clip] when the look uses a colour key and none was chosen.
   *
   * Runs off the main thread (one decode + one border histogram) and writes the result back through
   * [setBackgroundRemoval], so the pick is undoable, saved with the project and used identically by
   * the preview and the export.
   */
  fun ensureKeyColour(clip: VideoClip, params: BgRemoveParams) {
    if (!params.usesColorKey || params.keyColor != 0) return
    val clipId = clip.id
    viewModelScope.launch(Dispatchers.IO) {
      val detected = runCatching {
        com.example.engine.ai.cutout.KeyColourDetector.detectForClip(getApplication(), clip)
      }.getOrNull() ?: return@launch
      val current = timelineEngine.timeline.value
        .let { tl -> (tl.videoClips + tl.overlayClips).firstOrNull { it.id == clipId } }
        ?: return@launch
      // Only fill in a key the user has not chosen in the meantime.
      val live = BgRemoveCodec.decode(current.bgRemove)
      if (!live.usesColorKey || live.keyColor != 0) return@launch
      val next = live.copy(keyColor = detected)
      setBackgroundRemoval(clipId, true, next)
    }
  }

  /** Reprocesses the current clip: the stored matte is invalidated and produced again. */
  fun reprocessBackgroundRemoval(clipId: String) {
    val clip = clipForBrush(clipId) ?: return
    com.example.engine.ai.cutout.ClipCutoutRunner.retry(clip)
    runCatching { engineController.invalidateClip(clipId) }
    playbackEngine.repaintPausedPreview()
  }

  /** Re-applies a failed / not-yet-downloaded cutout model attempt. */
  fun retryBackgroundRemoval() {
    SubjectCutoutRegistry.retry()
    // Also re-arm the segmentation worker: resetAvailability() now REALLY tears down and re-probes
    // both model clients (the play-services model may have installed; a transient construction
    // failure must not stay latched for the whole process).
    com.example.engine.ai.cutout.SubjectMaskWorker.resetAvailability(getApplication())
    bgRemovalHydrated.keys.forEach { id -> runCatching { engineController.invalidateClip(id) } }
    // A paused frame previewing a mask Body Effect must re-render too, or the retry would look
    // like it did nothing until the next seek. invalidateClip alone does not reach the
    // compositor's render gate — the explicit repaint does.
    bodyDraftClipId?.let { id -> runCatching { engineController.invalidateClip(id) } }
    playbackEngine.repaintPausedPreview()
  }

  private var lastHydratedTrackClipId: String? = null
  private var lastHydratedTrackJson: String? = null

  /** Restores Object/Face/Body tracking from the selected clip so closing the panel does not drop it. */
  private fun hydrateMotionTracking() {
    if (_motionTrackingState.value.isTracking) return
    val clip = getSelectedVideoClip()
    val json = clip?.motionTrackJson
    if (clip?.id == lastHydratedTrackClipId && json == lastHydratedTrackJson) return
    lastHydratedTrackClipId = clip?.id
    lastHydratedTrackJson = json
    val decoded = MotionTrackCodec.decode(json)
    _motionTrackingState.update { state ->
      when {
        decoded != null && state.activeResult?.targetId == decoded.targetId &&
          state.activeResult?.keyframes?.size == decoded.keyframes.size -> state
        decoded != null -> state.copy(
          activeResult = decoded,
          engineState = TrackingEngineState.COMPLETED
        )
        state.activeResult != null && state.activeResult?.clipId != clip?.id -> state.copy(
          activeResult = null,
          engineState = TrackingEngineState.IDLE
        )
        else -> state
      }
    }
  }

  private fun persistClipMotionTrack(clip: VideoClip, result: TrackingResult) {
    if (result.keyframes.isEmpty()) return
    timelineEngine.setClipMotionTrack(clip.id, MotionTrackCodec.encode(result))
  }

  /** Rebuilds the compositor's cutout registry from the timeline after edit / load / undo / redo. */
  private fun hydrateBgRemoval(timeline: Timeline) {
    val mediaClips = timeline.videoClips + timeline.overlayClips
    // The shared rule (SubjectCutoutRegistry.hydrateFrom): the export engine hydrates the same map
    // from the same clips, so preview and export cannot disagree about a clip's cutout settings.
    val fromTimeline = com.example.engine.ai.cutout.SubjectCutoutRegistry.hydrateFrom(mediaClips)
    // Restore / sync every STILL IMAGE's persistent cutout state from the project before the first
    // frame of a reopened project is drawn: this is what makes the removed background survive
    // "Save -> close -> reopen" without re-running the segmenter when the matte file is still valid.
    ClipCutoutStore.update(clipCutoutRecordsOf(mediaClips))
    val paramsChanged = fromTimeline != bgRemovalHydrated
    if (paramsChanged) {
      val changed = (fromTimeline.keys + bgRemovalHydrated.keys).filter { fromTimeline[it] != bgRemovalHydrated[it] }
      bgRemovalHydrated = fromTimeline
      SubjectCutoutRegistry.update(fromTimeline)
      installBodyMaskReadyHook()
      changed.forEach { id -> runCatching { engineController.invalidateClip(id) } }
    }
    // A clip whose persistent matte became invalid (media replaced, cut point changed) must be
    // re-segmented even when its parameters did not change: the runner answers "not usable" and
    // starts a job on the next rendered frame.
    clipCutoutRecordsOf(mediaClips).forEach { (id, record) ->
      if (record.state == com.example.engine.ai.cutout.CutoutProcessState.PENDING) {
        runCatching { engineController.invalidateClip(id) }
      }
    }
  }

  /**
   * Every still image's persistent cutout record, decoded from the clip. The project is the source of
   * truth here: the store is only the render-side mirror, which keeps a reopened project's masks
   * available before any frame is rendered.
   */
  private fun clipCutoutRecordsOf(clips: List<VideoClip>): Map<String, com.example.engine.ai.cutout.ClipCutoutRecord> {
    val out = LinkedHashMap<String, com.example.engine.ai.cutout.ClipCutoutRecord>()
    for (clip in clips) {
      if (clip.isVideo || !clip.isBackgroundRemoved) continue
      val record = com.example.engine.ai.cutout.ClipCutoutCodec.decode(clip.cutoutClip) ?: continue
      // A record with a stored matte is the state the renderer can use; an UNAVAILABLE one carries
      // the real failure the panel must show. Anything else (IDLE, PENDING, PROCESSING) is re-armed
      // by the runner, so it does not need to be pre-published here.
      if (record.hasMatte || record.state == com.example.engine.ai.cutout.CutoutProcessState.UNAVAILABLE) {
        out[clip.id] = record
      }
    }
    return out
  }

  /** Serialisable form matching FaceEffectClipData.deform keys, for the render/export bridge. */
  fun faceDeformMapFor(clipId: String): Map<String, Float> {
    val d = _faceDeform.value[clipId] ?: return emptyMap()
    return mapOf(
      "eyeEnlarge" to d.eyeEnlarge, "faceSlim" to d.faceSlim, "jawSharp" to d.jawSharp,
      "noseReshape" to d.noseReshape, "chinAdjust" to d.chinAdjust, "smileAdjust" to d.smileAdjust,
    ).filterValues { it > 0f }
  }

  // --- Speaker diarization (MFCC) UI state ---
  data class SpeakerCaptionResult(
    val clips: List<TextClip>,
    /** Parallel to [clips]: dominant speaker id per caption, or null. */
    val speakerIds: List<String?>,
    val speakers: List<com.ahstudio.captions.core.model.CaptionSpeaker>,
  )

  /** Speakers of the current timeline (label + colour). Derived from the timeline, so it survives save / reload / undo. */
  val captionSpeakers: StateFlow<List<com.ahstudio.captions.core.model.CaptionSpeaker>> =
    timelineEngine.timeline
      .map { tl ->
        val used = tl.textClips.mapNotNullTo(HashSet()) { it.speakerId }
        tl.captionSpeakers.filter { it.id in used }
          .map { com.ahstudio.captions.core.model.CaptionSpeaker(it.id, it.label, it.colorArgb) }
      }
      .distinctUntilChanged()
      .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

  /** TextClip id -> speaker id, derived from [TextClip.speakerId] on the timeline (persisted with the project). */
  val clipSpeakerMap: StateFlow<Map<String, String>> =
    timelineEngine.timeline
      .map { tl -> tl.textClips.mapNotNull { c -> c.speakerId?.let { c.id to it } }.toMap() }
      .distinctUntilChanged()
      .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

  private val _colorCodeSpeakers = MutableStateFlow(true)
  /** "Colour-code" switch: when true, a speaker's colour is applied to that speaker's captions. */
  val colorCodeSpeakers: StateFlow<Boolean> = _colorCodeSpeakers.asStateFlow()

  /** Turning it ON recolours existing speaker captions; turning it OFF just stops further recolouring. */
  fun setColorCodeSpeakers(enabled: Boolean) {
    if (_colorCodeSpeakers.value == enabled) return
    _colorCodeSpeakers.value = enabled
    if (!enabled) return
    val tl = timelineEngine.timeline.value
    val colorOf = tl.captionSpeakers.associate { it.id to it.colorArgb }
    if (tl.textClips.none { it.speakerId != null }) return
    timelineEngine.replaceTimelineKeepingState(
      tl.copy(textClips = tl.textClips.map { c -> colorOf[c.speakerId]?.let { c.copy(textColor = it) } ?: c })
    )
  }

  fun cancelAutoCaptions() {
    // Cancels the ViewModel-owned run job (generation survives panel close, so an explicit
    // cancel must reach the job itself) AND aborts any native inference in flight.
    autoCaptionsRunJob?.cancel()
    autoCaptionsRunJob = null
    runCatching { CaptionsGraph.get(getApplication()).cancelActive() }
  }

  // ── Auto Captions floating progress indicator: single source of truth ─────────────
  // Idle → Generating → (Completed | Failed | Cancelled) → Idle. BOTH caption-generation
  // entry points (AutoCaptionsPanel and AI Suite's runAIAutoCaptions) report into this ONE
  // flow, and EditorScreen renders exactly ONE AutoCaptionsFloatingProgress from it — a
  // second indicator can never exist. Progress values are the engine's own reported
  // fractions: this layer clamps them, dedupes no-op emissions, and NEVER invents progress
  // (the ring's tween only smooths the displayed stroke between real reported ticks).
  private val _autoCaptionsIndicator = MutableStateFlow(AutoCaptionsIndicatorState())
  val autoCaptionsIndicator: StateFlow<AutoCaptionsIndicatorState> = _autoCaptionsIndicator.asStateFlow()
  private var autoCaptionsIndicatorDismissJob: Job? = null

  /** Called when caption generation actually starts. Repeated calls while running are ignored (no reset, no duplicates). */
  fun beginAutoCaptionsIndicator() {
    autoCaptionsIndicatorDismissJob?.cancel()
    autoCaptionsIndicatorDismissJob = null
    if (_autoCaptionsIndicator.value.phase == AutoCaptionsIndicatorPhase.GENERATING) return
    _autoCaptionsIndicator.value = AutoCaptionsIndicatorState(
      phase = AutoCaptionsIndicatorPhase.GENERATING,
      progress = 0f,
      stage = "Preparing offline caption engine..."
    )
  }

  fun updateAutoCaptionsIndicator(progress: Float, stage: String) {
    val current = _autoCaptionsIndicator.value
    if (current.phase != AutoCaptionsIndicatorPhase.GENERATING) return
    val clamped = progress.coerceIn(0f, 1f)
    // CP-03: the ring is a single monotonic journey. Post-processing steps that used to report
    // below the engine's 99.5% 'Formatting captions...' ceiling (translation, Roman Urdu
    // conversion) and the engine's honest full-window re-extract restart must never pull the
    // displayed fraction backward; the stage label still updates so the user sees the real phase.
    val forward = maxOf(clamped, current.progress)
    // Skip no-op emissions so a chatty engine cannot force needless recompositions.
    if (kotlin.math.abs(forward - current.progress) < 0.002f && stage == current.stage) return
    _autoCaptionsIndicator.value = current.copy(progress = forward, stage = stage)
  }

  /**
   * Real completion ONLY: captions were generated and inserted successfully. The card shows
   * the engine-reported 100% briefly, then auto-dismisses — no user close action needed.
   */
  fun completeAutoCaptionsIndicator() {
    _autoCaptionsIndicator.value = _autoCaptionsIndicator.value.copy(
      phase = AutoCaptionsIndicatorPhase.COMPLETED,
      progress = 1f,
      stage = "Done"
    )
    scheduleAutoCaptionsIndicatorDismiss(1_200L)
  }

  /** Keep failures visible until dismissed, including when the originating panel is closed. */
  fun failAutoCaptionsIndicator(message: String? = null) {
    autoCaptionsIndicatorDismissJob?.cancel()
    _autoCaptionsIndicator.value = _autoCaptionsIndicator.value.copy(
      phase = AutoCaptionsIndicatorPhase.FAILED,
      stage = message?.takeIf { it.isNotBlank() } ?: "Could not generate captions. Please try again."
    )
  }

  fun dismissAutoCaptionsFailure() {
    if (_autoCaptionsIndicator.value.phase == AutoCaptionsIndicatorPhase.FAILED) {
      _autoCaptionsIndicator.value = AutoCaptionsIndicatorState()
    }
  }

  /** Cancellation path: close the card, clean up the pending auto-dismiss timer. */
  fun cancelAutoCaptionsIndicator() {
    _autoCaptionsIndicator.value = _autoCaptionsIndicator.value.copy(
      phase = AutoCaptionsIndicatorPhase.CANCELLED
    )
    scheduleAutoCaptionsIndicatorDismiss(500L)
  }

  private fun scheduleAutoCaptionsIndicatorDismiss(delayMs: Long) {
    autoCaptionsIndicatorDismissJob?.cancel()
    autoCaptionsIndicatorDismissJob = viewModelScope.launch {
      delay(delayMs)
      _autoCaptionsIndicator.value = AutoCaptionsIndicatorState()
    }
  }
  // ──────────────────────────────────────────────────────────────────────────────────────

  // ── ViewModel-owned Auto Captions run ────────────────────────────────────────────────
  // The generation job lives in viewModelScope, NOT in the panel's rememberCoroutineScope:
  // closing the Auto Captions panel (back gesture, tool switch, Activity recreation) must
  // never kill a running transcription. The floating indicator + [autoCaptionsRunning] keep
  // reporting progress while no panel is open, and reopening the panel shows the busy state.

  private var autoCaptionsRunJob: Job? = null

  private val _autoCaptionsRunning = MutableStateFlow(false)

  /** True while a caption generation run is in flight — independent of any panel instance. */
  val autoCaptionsRunning: StateFlow<Boolean> = _autoCaptionsRunning.asStateFlow()

  /**
   * Starts one offline Auto Captions run in a ViewModel-owned job. A no-op (returns false)
   * while another run is active. The panel observes [autoCaptionsRunning] for its busy UI and
   * receives the outcome through [onFinished]; the floating indicator lifecycle (begin →
   * progress → complete/fail/cancel) is owned entirely here so it is identical whichever UI
   * entry point started the run.
   */
  fun startOfflineAutoCaptions(
    spokenLanguage: String = "Auto Detect",
    outputLanguage: String = "Same as Spoken",
    sourceMode: com.example.engine.captions.CaptionAudioSourceMode = com.example.engine.captions.CaptionAudioSourceMode.AUTO,
    pacing: com.example.engine.captions.CaptionPacingPreset = com.example.engine.captions.CaptionPacingPreset.STANDARD,
    detectSpeakers: Boolean = false,
    colorCodeSpeakers: Boolean = true,
    prefixSpeakerLabels: Boolean = false,
    builtInPreset: com.example.engine.captions.CaptionBuiltInPreset? = com.example.engine.captions.CaptionStyleCatalog.BUILT_IN_PRESETS.first(),
    installedTemplate: com.example.engine.text.registry.RegisteredTextTemplate? = null,
    onStage: (String) -> Unit = {},
    onFinished: (Result<AutoCaptionRunSummary>) -> Unit = {},
  ): Boolean {
    if (autoCaptionsRunJob?.isActive == true) return false
    _autoCaptionsRunning.value = true
    beginAutoCaptionsIndicator()
    CrashReport.breadcrumb("auto_captions: run start (speakers=$detectSpeakers)")
    autoCaptionsRunJob = viewModelScope.launch(Dispatchers.Default) {
      val result = try {
        generateOfflineAutoCaptions(
          spokenLanguage = spokenLanguage,
          outputLanguage = outputLanguage,
          sourceMode = sourceMode,
          pacing = pacing,
          detectSpeakers = detectSpeakers,
          colorCodeSpeakers = colorCodeSpeakers,
          prefixSpeakerLabels = prefixSpeakerLabels,
          builtInPreset = builtInPreset,
          installedTemplate = installedTemplate,
          onProgress = { frac, stage ->
            onStage(stage)
            updateAutoCaptionsIndicator(frac, stage)
          }
        )
      } catch (ce: kotlinx.coroutines.CancellationException) {
        Result.failure(ce)
      } catch (t: Throwable) {
        // Throwable, not Exception: Errors (OutOfMemoryError and friends) previously escaped
        // both catch blocks and died silently in a zombie background thread — the user saw the
        // progress ring vanish mid-run with no captions and no error. Every failure must land
        // in the visible FAILED state.
        CrashReport.breadcrumb("auto_captions: failed (${t.javaClass.simpleName}: ${t.message ?: "no message"})")
        Result.failure(t)
      }
      // Finalize under NonCancellable: after cancelAutoCaptions() the job is cancelled, and a
      // plain withContext(Main) below would throw CancellationException before the indicator
      // is cleaned up or the caller's onFinished runs — leaking the busy flag forever.
      withContext(kotlinx.coroutines.NonCancellable) {
        result.fold(
          onSuccess = { completeAutoCaptionsIndicator() },
          onFailure = { err ->
            if (err is kotlinx.coroutines.CancellationException) {
              cancelAutoCaptionsIndicator()
            } else {
              failAutoCaptionsIndicator(err.message ?: "Could not generate captions for this clip.")
            }
          }
        )
        withContext(Dispatchers.Main.immediate) { onFinished(result) }
        _autoCaptionsRunning.value = false
      }
    }
    return true
  }
  // ──────────────────────────────────────────────────────────────────────────────────

  /**
   * Human-readable failure report for a run that decoded audio but recognized zero words.
   * Reads the engine's last-run diagnostics so the user sees WHY (decoded seconds, speech
   * regions, recognized words, silence) plus the exact switches to flip, instead of a dead-end
   * message. Zero-decoded-audio runs never reach this: the engine throws a specific
   * AudioExtraction error for them, so a diagnostic here always means real PCM was decoded.
   */
  private fun buildNoSpeechDiagnostic(graph: CaptionsGraphHolder): String {
    val diag = graph.autoEngine.lastRunDiagnostics.value
    val stats = if (diag != null) {
      val decodedSec = String.format("%.1f", diag.decodedSamples / 16_000f)
      " [decoded ${decodedSec}s audio \u2022 ${diag.speechRegionCount} speech region(s) \u2022 " +
        "${diag.utteranceCount} word(s) recognized" +
        (if (diag.isSilent) " \u2022 audio is silent" else "") +
        (if (diag.usedFullWindowFallback) " \u2022 full-clip retry used" else "") + "]"
    } else {
      ""
    }
    return "No speech recognized in the clip's audio$stats. Try: " +
      "(1) Spoken language = Auto Detect, " +
      "(2) Audio Source = Video (this reads the clip's original audio even when the clip is muted), " +
      "(3) confirm the clip actually contains speech \u2014 silence or music-only audio transcribes to nothing, " +
      "(4) keep the clip at least 2 seconds long."
  }

  data class AutoCaptionRunSummary(
    val clipCount: Int,
    val speakerCount: Int,
    val elapsedMs: Long,
    val notice: String? = null
  )

  /**
   * Unified offline-first Auto Captions pipeline for `AutoCaptionsPanel` and AI Suite.
   * Commits generated captions and speaker metadata in a SINGLE atomic undo step.
   */
  /** CP-09: bounded wait for the online translation step — a slow/unreachable network must not
   *  stall the caption journey forever; on timeout the run completes in the spoken language. */
  private val CAPTION_TRANSLATION_TIMEOUT_MS = 30_000L

  suspend fun generateOfflineAutoCaptions(
    spokenLanguage: String = "Auto Detect",
    outputLanguage: String = "Same as Spoken",
    sourceMode: com.example.engine.captions.CaptionAudioSourceMode = com.example.engine.captions.CaptionAudioSourceMode.AUTO,
    pacing: com.example.engine.captions.CaptionPacingPreset = com.example.engine.captions.CaptionPacingPreset.STANDARD,
    detectSpeakers: Boolean = false,
    colorCodeSpeakers: Boolean = true,
    prefixSpeakerLabels: Boolean = false,
    builtInPreset: com.example.engine.captions.CaptionBuiltInPreset? = com.example.engine.captions.CaptionStyleCatalog.BUILT_IN_PRESETS.first(),
    installedTemplate: com.example.engine.text.registry.RegisteredTextTemplate? = null,
    onProgress: (Float, String) -> Unit = { _, _ -> }
  ): Result<AutoCaptionRunSummary> = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
    val startedAtMs = android.os.SystemClock.elapsedRealtime()
    try {
      val app = getApplication<android.app.Application>()
      val graph = CaptionsGraph.get(app)
      val timeline = timelineEngine.timeline.value
      val currentSelectedId = selectedClipId.value

      val outputMode = com.ahstudio.captions.translation.OfflineCaptionTranslator.classifyOutputMode(
        spokenLanguage = spokenLanguage,
        targetLanguage = outputLanguage
      )
      val translateDirectToEn = (outputMode == com.ahstudio.captions.translation.OfflineCaptionTranslator.OutputMode.ENGLISH_OFFLINE)

      var rawClips: List<TextClip>
      var detectedSpeakers: List<com.ahstudio.captions.core.model.CaptionSpeaker> = emptyList()
      var clipSpeakerIds: List<String?> = emptyList()

      if (detectSpeakers) {
        val spkRes = generateSpeakerCaptionClips(
          language = spokenLanguage,
          sourceMode = sourceMode,
          selectedClipIdOverride = currentSelectedId,
          pacing = pacing,
          translateToEnglish = translateDirectToEn,
          onProgress = onProgress
        ).getOrThrow()
        rawClips = spkRes.clips
        clipSpeakerIds = spkRes.speakerIds
        detectedSpeakers = spkRes.speakers
      } else {
        rawClips = aiTools.generateAutoCaptions(
          timeline = timeline,
          language = spokenLanguage,
          sourceMode = sourceMode,
          selectedClipId = currentSelectedId,
          pacing = pacing,
          translateToEnglish = translateDirectToEn,
          onProgress = onProgress
        ).getOrThrow()
      }

      if (rawClips.isEmpty()) {
        return@withContext Result.failure(
          IllegalStateException(buildNoSpeechDiagnostic(graph))
        )
      }

      var notice: String? = null
      // The audio decoded fine but was digital silence: warn instead of silently returning
      // (possibly empty) captions so the user knows to check the clip's original audio.
      graph.autoEngine.lastRunDiagnostics.value?.let { diag ->
        if (diag.isSilent) {
          notice = "Audio is silent: ${String.format("%.1f", diag.decodedSamples / 16_000f)}s decoded " +
            "but the clip's audio track carries no audible signal, so captions may be empty."
        }
      }
      when (outputMode) {
        com.ahstudio.captions.translation.OfflineCaptionTranslator.OutputMode.ORIGINAL,
        com.ahstudio.captions.translation.OfflineCaptionTranslator.OutputMode.ENGLISH_OFFLINE -> Unit

        com.ahstudio.captions.translation.OfflineCaptionTranslator.OutputMode.ROMAN_URDU_OFFLINE -> {
          // CP-03: mapped at/above the engine's 99.5% formatting ceiling so the unified journey
          // stays monotonic (this conversion previously reported 0.96 AFTER 'Formatting...').
          onProgress(0.996f, "Converting to Roman Urdu offline...")
          rawClips = com.ahstudio.captions.translation.OfflineCaptionTranslator.toRomanUrduClips(rawClips)
        }

        com.ahstudio.captions.translation.OfflineCaptionTranslator.OutputMode.TARGET_LANGUAGE -> {
          // CP-03: monotonic mapping (>= 0.995; was 0.95, a visible rewind at the end of the run).
          // CP-09: this step is ONLINE (Gemini) with no provider-side timeout — a slow or
          // unreachable network used to hang 'Translating...' indefinitely. Bound it: on timeout
          // the captions still complete in the spoken language and the notice says so honestly.
          onProgress(0.996f, "Translating captions to $outputLanguage (online)...")
          val translationOutcome = try {
            kotlinx.coroutines.withTimeout(CAPTION_TRANSLATION_TIMEOUT_MS) {
              aiTools.translateCaptions(rawClips, outputLanguage)
            }
          } catch (te: kotlinx.coroutines.TimeoutCancellationException) {
            null
          }
          if (translationOutcome == null) {
            notice = "Translation to $outputLanguage timed out after ${CAPTION_TRANSLATION_TIMEOUT_MS / 1000}s " +
              "(network unreachable or too slow) — kept captions in the spoken language."
          } else if (translationOutcome.isSuccess) {
            rawClips = translationOutcome.getOrThrow()
          } else {
            notice = "Kept captions in spoken language (offline translation supports Original, English, and Roman Urdu)."
          }
        }
      }

      val speakerLabelMap = detectedSpeakers.associate { it.id to it.label }
      val speakerColorMap = detectedSpeakers.associate { it.id to it.colorArgb }

      val styledClips = rawClips.mapIndexed { idx, base ->
        val spkId = clipSpeakerIds.getOrNull(idx)
        val prefixedText = if (detectSpeakers && prefixSpeakerLabels && spkId != null) {
          val lbl = speakerLabelMap[spkId]
          if (!lbl.isNullOrBlank()) "$lbl: ${base.text}" else base.text
        } else {
          base.text
        }
        val withText = base.copy(text = prefixedText, speakerId = spkId)
        val templated = when {
          installedTemplate != null -> applyTextTemplateFields(withText, installedTemplate.templateClip)
          builtInPreset != null -> builtInPreset.applyTo(withText)
          else -> withText
        }
        if (detectSpeakers && colorCodeSpeakers && spkId != null) {
          val spkColor = speakerColorMap[spkId]
          if (spkColor != null) templated.copy(textColor = spkColor) else templated
        } else {
          templated
        }
      }

      val runId = "auto_${System.currentTimeMillis()}"
      val timelineSpeakers = if (detectSpeakers) {
        detectedSpeakers.map { TimelineSpeaker(it.id, it.label, it.colorArgb) }
      } else {
        emptyList()
      }
      kotlinx.coroutines.currentCoroutineContext().ensureActive()
      CrashReport.breadcrumb("auto_captions: committing ${styledClips.size} clips")
      timelineEngine.replaceAutoCaptionBatch(
        clips = styledClips,
        runId = runId,
        speakers = timelineSpeakers
      )

      val elapsedMs = (android.os.SystemClock.elapsedRealtime() - startedAtMs).coerceAtLeast(1L)
      onProgress(1f, "Done")
      Result.success(
        AutoCaptionRunSummary(
          clipCount = styledClips.size,
          speakerCount = timelineSpeakers.size,
          elapsedMs = elapsedMs,
          notice = notice
        )
      )
    } catch (ce: kotlinx.coroutines.CancellationException) {
      throw ce
    } catch (t: Throwable) {
      // Throwable, not Exception: Errors must surface as a failed Result (never a silent
      // zombie death) and must not be reported as user cancellation.
      Result.failure(t)
    }
  }

  fun applyCaptionPresetLive(preset: com.example.engine.captions.CaptionBuiltInPreset): Int {
    return timelineEngine.applyStyleToCaptionClips { clip ->
      val styled = preset.applyTo(clip)
      // Preserve speaker color coding if active on diarized clips
      val speakerColor = if (_colorCodeSpeakers.value && clip.speakerId != null) {
        timelineEngine.timeline.value.captionSpeakers.firstOrNull { it.id == clip.speakerId }?.colorArgb
      } else null
      if (speakerColor != null) styled.copy(textColor = speakerColor) else styled
    }
  }

  fun applyCaptionTemplateLive(template: com.example.engine.text.registry.RegisteredTextTemplate): Int {
    val tpl = template.templateClip
    return timelineEngine.applyStyleToCaptionClips { clip ->
      applyTextTemplateFields(clip, tpl)
    }
  }

  /**
   * Single source of truth for projecting an installed text template onto a caption clip
   * (previously duplicated verbatim in [generateOfflineAutoCaptions] and [applyCaptionTemplateLive]).
   */
  private fun applyTextTemplateFields(target: TextClip, tpl: TextClip): TextClip = target.copy(
    fontFamily = tpl.fontFamily,
    customFontPath = tpl.customFontPath,
    fontSizeSp = tpl.fontSizeSp,
    fontWeight = tpl.fontWeight,
    isItalic = tpl.isItalic,
    textColor = tpl.textColor,
    highlightColor = tpl.highlightColor,
    subtitleStyle = if (tpl.subtitleStyle != "None") tpl.subtitleStyle else target.subtitleStyle,
    strokeWidth = tpl.strokeWidth,
    strokeColor = tpl.strokeColor,
    hasShadow = tpl.hasShadow,
    shadowColor = tpl.shadowColor,
    hasGlow = tpl.hasGlow,
    glowColor = tpl.glowColor,
    hasGradient = tpl.hasGradient,
    gradientColorStart = tpl.gradientColorStart,
    gradientColorEnd = tpl.gradientColorEnd,
    effectStyle = tpl.effectStyle,
    animationType = tpl.animationType,
    animationIn = tpl.animationIn,
    animationOut = tpl.animationOut,
    hasBackground = tpl.hasBackground,
    backgroundColor = tpl.backgroundColor,
    backgroundShape = tpl.backgroundShape,
    cornerRadius = tpl.cornerRadius,
    bgPadding = tpl.bgPadding
  )

  fun importSubtitleFile(
    uri: android.net.Uri,
    preset: com.example.engine.captions.CaptionBuiltInPreset = com.example.engine.captions.CaptionStyleCatalog.BUILT_IN_PRESETS.first(),
    onResult: (Result<Int>) -> Unit = {}
  ) {
    viewModelScope.launch(Dispatchers.IO) {
      val outcome = runCatching {
        val content = getApplication<android.app.Application>()
          .contentResolver
          .openInputStream(uri)
          ?.bufferedReader(Charsets.UTF_8)
          ?.use { it.readText() }
          ?: throw IllegalArgumentException("Cannot read selected subtitle file.")
        val cues = com.ahstudio.captions.subtitle.SubtitleImporter.autoDetectAndParse(content)
        val clips = com.example.engine.captions.TimelineCaptionPlanner.cuesToTextClips(cues, preset)
        if (clips.isEmpty()) throw IllegalArgumentException("No valid subtitle cues found in file.")
        val runId = "auto_import_${System.currentTimeMillis()}"
        withContext(Dispatchers.Main) {
          timelineEngine.replaceAutoCaptionBatch(clips, runId)
        }
        clips.size
      }
      withContext(Dispatchers.Main) {
        onResult(outcome)
      }
    }
  }

  fun exportTimelineSubtitles(
    format: com.ahstudio.captions.subtitle.SubtitleFormat = com.ahstudio.captions.subtitle.SubtitleFormat.SRT
  ): String {
    val tl = timelineEngine.timeline.value
    val sourceClips = tl.textClips.filter { it.autoCaptionRun != null }
      .ifEmpty { tl.textClips }
      .sortedBy { it.timelineStartMs }
    val cues = sourceClips.mapIndexed { idx, clip ->
      com.ahstudio.captions.subtitle.SubtitleCue(
        index = idx + 1,
        startUs = clip.timelineStartMs.coerceAtLeast(0L) * 1000L,
        endUs = (clip.timelineStartMs + clip.durationMs).coerceAtLeast(clip.timelineStartMs + 100L) * 1000L,
        lines = clip.text.split('\n').ifEmpty { listOf(clip.text) }
      )
    }
    return com.ahstudio.captions.subtitle.SubtitleExporter.export(
      cues = cues,
      style = com.ahstudio.captions.core.model.CaptionStyle.DEFAULT,
      format = format
    )
  }

  /**
   * Runs the caption engine WITH MFCC speaker diarization (offline-first) and returns TextClips + per-clip speaker.
   */
  suspend fun generateSpeakerCaptionClips(
    language: String,
    sourceMode: com.example.engine.captions.CaptionAudioSourceMode = com.example.engine.captions.CaptionAudioSourceMode.AUTO,
    selectedClipIdOverride: String? = null,
    pacing: com.example.engine.captions.CaptionPacingPreset = com.example.engine.captions.CaptionPacingPreset.STANDARD,
    translateToEnglish: Boolean = false,
    onProgress: (Float, String) -> Unit = { _, _ -> }
  ): Result<SpeakerCaptionResult> =
    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
      try {
        val timeline = timelineEngine.timeline.value
        val segments = com.example.engine.captions.TimelineCaptionPlanner.planSegments(
          timeline = timeline,
          mode = sourceMode,
          selectedClipId = selectedClipIdOverride ?: selectedClipId.value
        )
        if (segments.isEmpty()) {
          return@withContext Result.failure(IllegalStateException("No spoken media on timeline."))
        }
        val langTag = com.ahstudio.captions.recognition.CaptionLanguages.tag(language)
        val graph = CaptionsGraph.get(getApplication())
        onProgress(0f, "Preparing Whisper Small model...")
        // Stage-transition breadcrumb trail (same as AIToolsService) for post-mortem diagnosis.
        var lastBreadcrumbStage = ""
        val trackedProgress: (Float, String) -> Unit = { frac, stage ->
          if (stage.isNotEmpty() && stage != lastBreadcrumbStage) {
            lastBreadcrumbStage = stage
            CrashReport.breadcrumb("auto_captions: $stage")
          }
          onProgress(frac, stage)
        }
        graph.awaitSmallReady()

        val clips = ArrayList<TextClip>()
        val ids = ArrayList<String?>()
        val speakerBuckets = LinkedHashMap<String, com.ahstudio.captions.core.model.CaptionSpeaker>()

        for ((segIdx, seg) in segments.withIndex()) {
          val mediaUri = if (seg.uri.startsWith("content://") || seg.uri.startsWith("file://")) {
            android.net.Uri.parse(seg.uri)
          } else {
            android.net.Uri.fromFile(File(seg.uri))
          }
          val segBase = segIdx.toFloat() / segments.size.toFloat()
          val segSpan = 1f / segments.size.toFloat()

          val project = graph.autoEngine.generate(
            mediaUri = mediaUri,
            options = AutoCaptionOptions(
              languageTag = langTag,
              segOptions = pacing.toSegmentationOptions(),
              detectSpeakers = true,
              translateToEnglish = translateToEnglish,
              startUs = seg.sourceStartUs,
              endUs = seg.sourceEndUs
            )
          ) { state ->
            when (state) {
              is CaptionGenerationState.ExtractingAudio -> {
                val msg = "Extracting clip audio..."
                _aiStatusMessage.value = "Captions Engine: $msg"
                trackedProgress(segBase + segSpan * state.progress, msg)
              }
              is CaptionGenerationState.Transcribing -> {
                val pct = (state.progress * 100).toInt()
                val msg = state.stage.ifBlank { "Transcribing… ($pct%)" }
                _aiStatusMessage.value = "Captions Engine: $msg"
                trackedProgress(segBase + segSpan * state.progress, msg)
              }
              is CaptionGenerationState.Diarizing -> {
                val msg = "Detecting speakers offline..."
                _aiStatusMessage.value = "Captions Engine: $msg"
                trackedProgress(segBase + segSpan * state.progress, msg)
              }
              is CaptionGenerationState.Segmenting -> {
                val msg = "Formatting ${state.clipCount} words..."
                _aiStatusMessage.value = "Captions Engine: $msg"
                trackedProgress(segBase + segSpan * state.progress, msg)
              }
              else -> Unit
            }
          }

          project.speakers.forEach { sp ->
            if (!speakerBuckets.containsKey(sp.id)) speakerBuckets[sp.id] = sp
          }

          val speed = if (seg.speed > 0.05f) seg.speed else 1f
          val window = AIToolsService.MediaWindow(
            clipStartMs = seg.timelineStartMs,
            sourceStartMs = seg.sourceStartMs,
            sourceEndMs = seg.sourceEndUs / 1000L,
            durationMs = seg.durationMs,
            speed = speed
          )

          for (clip in project.tracks.firstOrNull()?.clips.orEmpty()) {
            val startMs = (clip.timing.start.micros / 1000L).coerceAtLeast(0L)
            val durMs = ((clip.timing.end.micros - clip.timing.start.micros) / 1000L).coerceAtLeast(350L)
            val (projectStart, projectDur) = aiTools.mapToProjectWindow(startMs, durMs, window) ?: continue
            val wordTimings = clip.words.map { w ->
              WordTiming(
                w.text,
                (((w.start.micros - clip.timing.start.micros) / 1000.0) / speed).toLong().coerceAtLeast(0L),
                (((w.end.micros - w.start.micros) / 1000.0) / speed).toLong().coerceAtLeast(80L)
              )
            }
            clips += com.example.ai.buildCaptionTextClip(
              startMs = projectStart,
              durationMs = projectDur,
              text = clip.displayText,
              words = wordTimings
            )
            ids += clip.words.mapNotNull { it.speakerId }.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
          }
        }

        val palette = longArrayOf(0xFF4FC3F7, 0xFFFFB74D, 0xFF81C784, 0xFFF06292, 0xFFBA68C8, 0xFFFFF176)
        if (clips.isEmpty()) {
          return@withContext Result.failure(
            IllegalStateException(buildNoSpeechDiagnostic(graph))
          )
        }
        val speakers = speakerBuckets.values.toList().ifEmpty {
          ids.filterNotNull().distinct().mapIndexed { i, id ->
            com.ahstudio.captions.core.model.CaptionSpeaker(id, "Speaker ${i + 1}")
          }
        }.mapIndexed { i, sp -> sp.copy(colorArgb = palette[i % palette.size]) }
        Result.success(SpeakerCaptionResult(clips, ids, speakers))
      } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
      } catch (e: Exception) {
        Result.failure(e)
      }
    }

  /**
   * Call after committing diarized clips. Stores the speaker per clip ([TextClip.speakerId]) and the
   * speaker list on the timeline so both persist with the project.
   */
  fun registerSpeakerClips(map: Map<String, String>, speakers: List<com.ahstudio.captions.core.model.CaptionSpeaker>) {
    val tl = timelineEngine.timeline.value
    timelineEngine.replaceTimelineKeepingState(
      tl.copy(
        textClips = tl.textClips.map { c ->
          val sid = map[c.id]
          when {
            sid != null -> c.copy(speakerId = sid)
            c.speakerId != null -> c.copy(speakerId = null)
            else -> c
          }
        },
        captionSpeakers = speakers.map { TimelineSpeaker(it.id, it.label, it.colorArgb) },
      )
    )
  }

  fun setSpeakerColor(speakerId: String, argb: Long) {
    val tl = timelineEngine.timeline.value
    val recolour = _colorCodeSpeakers.value
    timelineEngine.replaceTimelineKeepingState(
      tl.copy(
        captionSpeakers = tl.captionSpeakers.map { if (it.id == speakerId) it.copy(colorArgb = argb) else it },
        textClips = if (recolour) tl.textClips.map { if (it.speakerId == speakerId) it.copy(textColor = argb) else it } else tl.textClips,
      )
    )
  }

  fun renameSpeaker(speakerId: String, newLabel: String) {
    val tl = timelineEngine.timeline.value
    val old = tl.captionSpeakers.firstOrNull { it.id == speakerId }?.label ?: return
    val label = newLabel.trim().ifEmpty { return }
    timelineEngine.replaceTimelineKeepingState(
      tl.copy(
        captionSpeakers = tl.captionSpeakers.map { if (it.id == speakerId) it.copy(label = label) else it },
        textClips = tl.textClips.map {
          if (it.speakerId == speakerId && it.text.startsWith("$old: ")) it.copy(text = "$label: " + it.text.removePrefix("$old: ")) else it
        },
      )
    )
  }

  fun runAIAutoCaptions(language: String = "Auto Detect") {
    // Same ViewModel-owned run as the Auto Captions panel: ONE job, ONE busy flag, ONE native
    // handle. Directly launching a second generateOfflineAutoCaptions coroutine here used to
    // allow two concurrent whisper runs fighting over the same model + memory.
    _aiStatusMessage.value = "Offline Captions: Preparing audio..."
    val started = startOfflineAutoCaptions(
      spokenLanguage = language,
      onStage = { stage -> _aiStatusMessage.value = stage },
      onFinished = { result ->
        _isAIBusy.value = false
        result.fold(
          onSuccess = { summary ->
            _aiStatusMessage.value =
              "Generated ${summary.clipCount} captions (${summary.elapsedMs}ms)"
          },
          onFailure = { error ->
            _aiStatusMessage.value = if (error is kotlinx.coroutines.CancellationException) {
              "Caption generation cancelled."
            } else {
              error.message ?: "Auto captions failed."
            }
          }
        )
      }
    )
    if (started) {
      _isAIBusy.value = true
    } else {
      _aiStatusMessage.value = "Captions are already generating — wait for the current run to finish."
    }
  }

  fun runAITranslateCaptions(targetLanguage: String) {
    viewModelScope.launch {
      _isAIBusy.value = true
      _aiStatusMessage.value = "AI translating captions to $targetLanguage (preserving timings)..."
      try {
        val result = aiTools.translateCaptions(timelineEngine.timeline.value.textClips, targetLanguage)
        val translated = result.getOrThrow()
        timelineEngine.replaceTimelineKeepingState(timelineEngine.timeline.value.copy(textClips = translated))
        _aiStatusMessage.value = "Captions translated to $targetLanguage!"
      } catch (e: Exception) {
        _aiStatusMessage.value = e.message ?: "Translation unavailable."
      } finally {
        _isAIBusy.value = false
      }
    }
  }

  /**
   * Decodes one real frame from the selected clip and segments it with the on-device subject model.
   * Does not paint a stand-in image and does not fall back to border-color removal.
   */
  fun runSubjectCutoutPreview(onResult: (Bitmap, Bitmap) -> Unit) {
    viewModelScope.launch {
      _isAIBusy.value = true
      _aiStatusMessage.value = "Decoding a frame from the selected clip..."
      var frame: Bitmap? = null
      try {
        val clip = targetClipForEffects()
        if (clip == null || clip.uri.isBlank()) {
          _aiStatusMessage.value = "No clip with media is selected. Import a video or photo first."
          return@launch
        }
        val playhead = timelineEngine.currentPositionMs.value
        frame = withContext(Dispatchers.IO) { decodeClipFrame(clip, playhead) }
        if (frame == null) {
          _aiStatusMessage.value = "Could not decode a frame from this clip. Nothing was generated."
          return@launch
        }
        _aiStatusMessage.value = "Segmenting the decoded frame with the on-device subject model..."
        val decoded = frame
        val pair = withContext(Dispatchers.Default) {
          val mask = com.example.engine.ai.cutout.SubjectMaskWorker.segmentTopDown(decoded)
          if (mask == null) null else com.example.engine.ai.cutout.SubjectMaskWorker.applyForeground(decoded, mask)
        }
        if (pair == null) {
          _aiStatusMessage.value = "Subject model is unavailable or returned no mask. No cutout was invented."
          return@launch
        }
        onResult(pair.first, pair.second)
        _aiStatusMessage.value = "Cutout uses the on-device subject mask of one decoded frame. It is a preview, not a timeline effect."
      } catch (e: Exception) {
        _aiStatusMessage.value = e.message ?: "Subject cutout failed."
      } finally {
        frame?.let { if (!it.isRecycled) it.recycle() }
        _isAIBusy.value = false
      }
    }
  }

  private fun decodeClipFrame(clip: VideoClip, timelineMs: Long): Bitmap? {
    val context = getApplication<Application>().applicationContext
    if (!clip.isVideo || clip.mimeType.startsWith("image/")) {
      return decodeStill(context, clip.uri)
    }
    val sourceUs = clip.timelineToSourceMs(timelineMs) * 1000L
    val retriever = MediaMetadataRetriever()
    return try {
      val parsed = MediaPlayableUri.toExoPlayerUri(context, clip.uri)
      if (parsed.scheme == "content" || parsed.scheme == "android.resource") {
        retriever.setDataSource(context, parsed)
      } else {
        val file = MediaPlayableUri.resolveLocalFile(clip.uri)
        if (file != null && file.isFile) retriever.setDataSource(file.absolutePath)
        else retriever.setDataSource(context, parsed)
      }
      if (Build.VERSION.SDK_INT >= 27) {
        retriever.getScaledFrameAtTime(sourceUs, MediaMetadataRetriever.OPTION_CLOSEST, 480, 480)
      } else {
        retriever.getFrameAtTime(sourceUs, MediaMetadataRetriever.OPTION_CLOSEST)
      }
    } catch (_: Throwable) {
      null
    } finally {
      runCatching { retriever.release() }
    }
  }

  private fun decodeStill(context: android.content.Context, uri: String): Bitmap? {
    fun open() = runCatching {
      val parsed = MediaPlayableUri.toExoPlayerUri(context, uri)
      if (parsed.scheme == "content" || parsed.scheme == "android.resource") {
        context.contentResolver.openInputStream(parsed)
      } else {
        val file = MediaPlayableUri.resolveLocalFile(uri)
        if (file != null && file.isFile) file.inputStream() else context.contentResolver.openInputStream(parsed)
      }
    }.getOrNull()
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    open()?.use { BitmapFactory.decodeStream(it, null, bounds) }
    val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
    if (maxDim <= 0) return null
    var sample = 1
    while (maxDim / sample > 480) sample *= 2
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    return open()?.use { BitmapFactory.decodeStream(it, null, opts) }
  }

  fun runAINoiseReduction() {
    viewModelScope.launch {
      _isAIBusy.value = true
      _aiStatusMessage.value = "AI Noise Reduction: Sampling noise floor & applying spectral suppression..."
      try {
        val timeline = timelineEngine.timeline.value
        // XC-01: audio extraction (MediaExtractor readSampleData loop over the full track) and
        // the spectral denoise are heavy disk/codec work - they used to run on the MAIN thread
        // here and froze the UI for seconds (ANR). Everything blocking runs on Dispatchers.IO;
        // only the timeline mutation below comes back to Main.
        val audioFile: File = withContext(Dispatchers.IO) {
          var candidate: File? = null
          val firstAudio = timeline.audioClips.firstOrNull()
          if (firstAudio != null && firstAudio.uri.isNotBlank()) {
            val resolved = MediaPlayableUri.resolveLocalFile(firstAudio.uri)
            if (resolved != null && resolved.exists() && resolved.length() > 0L) candidate = resolved
          }
          if (candidate == null && timeline.videoClips.isNotEmpty()) {
            candidate = audioEngine.extractAudioFromVideo(timeline.videoClips.first().uri)
          }
          candidate ?: throw IllegalStateException("No audio source found on timeline to denoise. Please import a clip with audio.")
        }
        if (!audioFile.exists() || audioFile.length() == 0L) {
          throw IllegalStateException("No audio source found on timeline to denoise. Please import a clip with audio.")
        }

        val denoisedFile = withContext(Dispatchers.IO) {
          aiTools.reduceAudioNoise(audioFile).getOrThrow()
        }
        val durationMs = withContext(Dispatchers.IO) {
          com.example.engine.audio.AudioMediaDuration.durationMs(getApplication(), denoisedFile.absolutePath)
            ?: com.example.engine.audio.WavDuration.durationMs(denoisedFile)
            ?: throw IllegalStateException("Denoised audio was written, but its duration could not be read.")
        }

        val newAudioClip = AudioClip(
          id = UUID.randomUUID().toString(),
          title = "Denoised Audio",
          uri = denoisedFile.absolutePath,
          timelineStartMs = 0L,
          durationMs = durationMs,
          sourceEndMs = durationMs,
          sourceTotalDurationMs = durationMs,
          volume = 1.0f
        )
        val updatedAudioClips = timeline.audioClips.toMutableList().apply { add(newAudioClip) }
        timelineEngine.replaceTimelineKeepingState(timeline.copy(audioClips = updatedAudioClips))
        _aiStatusMessage.value = "Noise reduction applied to timeline!"
      } catch (e: Exception) {
        _aiStatusMessage.value = e.message ?: "Noise reduction failed."
      } finally {
        _isAIBusy.value = false
      }
    }
  }

  fun runAITextToSpeech(text: String, pitch: Float = 1.0f, speed: Float = 1.0f) {
    viewModelScope.launch {
      _isAIBusy.value = true
      _aiStatusMessage.value = "Synthesizing actual voice audio..."
      try {
        val result = aiTools.synthesizeSpeech(text, pitch, speed)
        val file = result.getOrThrow()
        val durationMs = com.example.engine.audio.WavDuration.durationMs(file)
        if (durationMs == null || durationMs <= 0L) {
          _aiStatusMessage.value = "Speech was synthesized, but its duration could not be read. It was not added."
          return@launch
        }
        val newAudioClip = AudioClip(
          id = UUID.randomUUID().toString(),
          title = "TTS: ${text.take(20)}...",
          uri = file.absolutePath,
          timelineStartMs = timelineEngine.currentPositionMs.value,
          durationMs = durationMs,
          sourceEndMs = durationMs,
          sourceTotalDurationMs = durationMs,
          volume = 1.0f
        )
        val currentAudio = timelineEngine.timeline.value.audioClips.toMutableList().apply { add(newAudioClip) }
        timelineEngine.replaceTimelineKeepingState(timelineEngine.timeline.value.copy(audioClips = currentAudio))
        _aiStatusMessage.value = "Speech audio added to the timeline."
      } catch (e: Exception) {
        _aiStatusMessage.value = e.message ?: "Voice synthesis failed."
      } finally {
        _isAIBusy.value = false
      }
    }
  }

  // --- Export Operation ---

  private var exportJob: Job? = null

  // =============================================================================================
  // Export Settings bottom sheet + floating export progress (the export UI redesign's single
  // source of truth). The old standalone Export screen owned its selections in local
  // `remember { mutableStateOf(...) }` state, so they died with the composition. The sheet's
  // selections now live HERE on the ViewModel: reopening the sheet during the same editing
  // session restores exactly what the user last chose, a fresh session (new ViewModel / app
  // start) begins at the spec defaults, and the floating progress overlay + the sheet both
  // read/write the same fields - no second configuration store, no duplicate state.
  // =============================================================================================

  /** Resolution tier selected in the export settings sheet (spec default: 1080p). */
  var exportSheetResolution: Resolution by mutableStateOf(
    com.example.ui.components.export.ExportSheetSpec.DEFAULT_RESOLUTION
  )
    // `internal`, not `private`: a private property setter generates the same JVM signature
    // (setExportSheetResolution) as the public setter fun below and Kotlin fails the build with
    // a platform declaration clash. Internal setters are name-mangled on the JVM, and the
    // module-internal write path stays the clamped fun below.
    internal set

  /** Frame rate selected in the export settings sheet (spec default: 30 FPS). */
  var exportSheetFps: FrameRate by mutableStateOf(
    com.example.ui.components.export.ExportSheetSpec.DEFAULT_FPS
  )
    internal set

  /** Bitrate in Mbps selected with the sheet's slider (spec default: 12 Mbps, 1..50 range). */
  var exportSheetBitrateMbps: Int by mutableStateOf(
    com.example.ui.components.export.ExportSheetSpec.DEFAULT_BITRATE_MBPS
  )
    internal set

  /**
   * EX-09: codec profile the sheet's Export Now hands to the pipeline. The sheet itself does not
   * render codec option chips (no such plumbing exists), but it DOES disclose the resolved
   * encoding via [com.example.ui.components.export.ExportSettingsSheet]'s
   * "Encodes as ..." note, which inspects [buildExportConfigFromSheet] - so a profile set through
   * this state is honestly reflected there. Default stays [CodecProfile.AUTO] (previous behavior).
   */
  var exportSheetCodecProfile: CodecProfile by mutableStateOf(CodecProfile.AUTO)
    internal set

  fun setExportSheetResolution(resolution: Resolution) {
    exportSheetResolution = resolution
  }

  fun setExportSheetFps(fps: FrameRate) {
    exportSheetFps = fps
  }

  fun setExportSheetBitrateMbps(mbps: Int) {
    exportSheetBitrateMbps = com.example.ui.components.export.ExportSheetSpec.clampBitrateMbps(mbps)
  }

  /** EX-09: user-selectable codec profile for the export sheet (default AUTO = previous behavior). */
  fun setExportSheetCodecProfile(profile: CodecProfile) {
    exportSheetCodecProfile = profile
  }

  /**
   * The REAL [ExportConfig] the sheet's Export Now button starts the existing pipeline with.
   * The bitrate flows through [ExportQuality.CUSTOM] + [ExportConfig.customBitrateKbps], which
   * the encoder planner consumes verbatim (clamped to the device's encoder range) - the same
   * verbatim path the old settings page used, so no engine math changes.
   */
  fun buildExportConfigFromSheet(): ExportConfig = ExportConfig(
    resolution = exportSheetResolution,
    frameRate = exportSheetFps,
    quality = ExportQuality.CUSTOM,
    customBitrateKbps = com.example.ui.components.export.ExportSheetSpec.bitrateKbps(exportSheetBitrateMbps),
    // EX-09: selectable through setExportSheetCodecProfile; AUTO keeps the historical behavior.
    codecProfile = exportSheetCodecProfile
  )

  /**
   * True while the user dismissed the floating progress overlay during a still-running export
   * (system back, or the overlay's minimize action). The editor top-bar's export button then
   * re-opens the overlay (it already shows the live mini progress ring while a render runs).
   * A terminal result (Success / Error) always shows the overlay again.
   */
  private val _exportOverlayMinimized = MutableStateFlow(false)
  val exportOverlayMinimized: StateFlow<Boolean> = _exportOverlayMinimized.asStateFlow()

  fun minimizeExportOverlay() {
    _exportOverlayMinimized.value = true
  }

  fun restoreExportOverlay() {
    _exportOverlayMinimized.value = false
  }

  /**
   * Dismisses a terminal export result (Success / Error) from the floating overlay's Done /
   * Close action and restores the editor preview the export suspended. This replaces the old
   * navigate-away dismissal hook (the export no longer has its own screen to leave).
   */
  fun dismissExportResultAndResumeEditor() {
    try {
      videoExporter.dismissTerminalExportResult()
    } catch (t: Throwable) {
      android.util.Log.w("StudioViewModel", "dismissTerminalExportResult failed", t)
    }
    _exportOverlayMinimized.value = false
    resumeEditorPreviewAfterExport()
  }

  /**
   * Rebuilds the editor preview an export suspended (see [startExport]). Shared by the Done/Close
   * dismissal and the cancel path, so every way an export ends leaves the editor playable again.
   */
  private fun resumeEditorPreviewAfterExport() {
    if (_currentScreen.value == AppScreen.EDITOR) {
      try {
        playbackEngine.updateTimeline(timelineEngine.timeline.value)
        playbackEngine.seekTo(timelineEngine.currentPositionMs.value)
        playbackEngine.prepareForEditorEntry()
      } catch (t: Throwable) {
        android.util.Log.w("StudioViewModel", "Editor resume after export failed", t)
      }
    }
  }

  fun startExport(config: ExportConfig) {
    // Re-entrancy guard. The Rendering-state branch the UI checks flips asynchronously inside the
    // launched coroutine, and every export() call builds a fresh pipeline, so a fast double-tap
    // (or an "Export" from the editor while one runs) launched TWO full pipelines: two GPU
    // renderers and encoders, interleaved progress, two gallery saves, and the cancel hook
    // rewired to only the newest one.
    if (exportJob?.isActive == true) {
      android.util.Log.w("StudioViewModel", "startExport ignored: an export is already running")
      return
    }
    // A fresh export always shows the overlay again (the old "restore on every Rendering tick"
    // made the Hide button spring back within 200 ms; the reset now happens once, here, per run).
    _exportOverlayMinimized.value = false
    timelineEngine.pause()
    // Hold-to-compare bypasses are RENDER-ONLY preview state; an export must always render
    // the committed look (a compare flag that outlived the panel would silently export the
    // ORIGINAL video while the UI showed retouch applied).
    com.example.engine.retouch.RetouchEngineHost.clearAllBypass()
    // The GPU preview compositor (active whenever the project uses chroma key / effects / grades)
    // holds up to four hardware decoders plus its own GL context. The export opens its own decoders,
    // and together they exceed what devices grant: MediaCodec ERROR_INSUFFICIENT_RESOURCE, i.e. the
    // "filters/effects set ho to export fail hota hai" failure. Hand the whole codec budget to the
    // export; prepareForEditorEntry rebuilds the preview when the editor is entered again.
    try {
      playbackEngine.suspendPreviewForExport()
    } catch (t: Throwable) {
      android.util.Log.w("StudioViewModel", "Preview suspension before export failed", t)
    }
    // NO navigation: the export now runs while the user stays in the editor behind the floating
    // progress overlay (Export Settings bottom sheet -> Export Now). The old standalone Export
    // screen is gone; the overlay renders from videoExporter.exportState, which this job keeps
    // updating exactly as before.
    // XC-05: anchor the export with a foreground service so backgrounding the app (Doze /
    // cached-process kill on targetSdk 36) cannot silently destroy hours of encoding. The
    // service shows the REAL pipeline progress and a cancel action; it is stopped in the
    // export job's finally block. The cancel hook is cleared there too (no dead-VM retention).
    com.example.engine.export.ExportForegroundService.onCancelRequested = { videoExporter.cancelExport() }
    com.example.engine.export.ExportForegroundService.start(getApplication())
    exportJob = viewModelScope.launch(Dispatchers.Default) {
      runCatching {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_FOREGROUND)
      }
      val timelineSnapshot = timelineEngine.timeline.value
      // XC-09/DP: stage the render into cacheDir/exports/ instead of the cacheDir root. One
      // dedicated subdir keeps stray staging files contained and mirrors the exported-library's
      // filesDir/exports backing store. The FileProvider declaration covers it (cache-path
      // path="."), and GalleryMediaSaver reads the verified file from any path, so nothing else
      // changes.
      val exportStagingDir = File(getApplication<Application>().cacheDir, "exports")
      if (!exportStagingDir.exists()) exportStagingDir.mkdirs()
      val outputFile = File(
        exportStagingDir,
        "ah_studio_" + System.currentTimeMillis() + ".mp4"
      )

      videoExporter.beginExternalExport(config)
      // Diagnostic breadcrumb: pins the exact UI-click -> engine handoff. If anything between
      // this point and the encoder init kills the process, the surviving breadcrumbs show the
      // export got past configuration (engine-side stages are logged by AsyncFramePipelineEngine).
      android.util.Log.i("StudioViewModel", "EXPORT_ENGINE_STARTING ${config.resolution.label} @ ${config.frameRate.fps}fps quality=${config.quality} codec=${config.codecProfile}")
      com.example.diagnostics.CrashReport.breadcrumb("export_vm: engine starting (${config.resolution.label} @ ${config.frameRate.fps}fps)")
      videoExporter.onExternalCancel = { professionalExportEngine.cancel() }
      // Clear the previous run's progress BEFORE the collector starts: the StateFlow otherwise
      // replays its stale "100% / Export completed successfully!" into the new collection.
      professionalExportEngine.resetProgress()
      val progressJob = launch {
        professionalExportEngine.progress.collect { progress ->
          com.example.engine.export.ExportForegroundService.updateProgress(
            progress.fraction,
            progress.message
          )
          videoExporter.updateExternalExportProgress(
            progress = progress.fraction,
            status = progress.message,
            currentFrame = progress.currentFrame.toInt().coerceAtLeast(0),
            totalFrames = progress.totalFrames.toInt().coerceAtLeast(0),
            fps = progress.encodeFps,
            estimatedRemainingSec = ((progress.estimatedRemainingMs ?: 0L) / 1000L).toInt(),
            phaseLabel = progress.phase.label,
            elapsedMs = progress.elapsedMs,
            encoderName = progress.encoderName,
            encoderHardware = progress.encoderHardware,
            plannedWidth = progress.plannedWidth,
            plannedHeight = progress.plannedHeight,
            planDegraded = progress.planDegraded,
            thermalStatus = progress.thermalStatus
          )
        }
      }

      try {
        val exportWallStartMs = System.currentTimeMillis()
        val result = professionalExportEngine.export(
          projectName = _activeProjectName.value,
          timeline = timelineSnapshot,
          config = config,
          outputFile = outputFile,
          requireAudio = com.example.engine.export.AudioExportProcessor(getApplication()).hasActiveAudio(timelineSnapshot),
          shouldCancel = { videoExporter.isCancelRequested() },
          isPaused = { videoExporter.isPauseRequested() }
        )
        val exportWallClockMs = System.currentTimeMillis() - exportWallStartMs

        val verifiedFile = result.getOrElse { error ->
          videoExporter.failExternalExport(error.message ?: "Export failed.")
          return@launch
        }

        val saveResult = com.example.engine.media.GalleryMediaSaver.saveVideoToGallery(
          context = getApplication(),
          sourceFile = verifiedFile,
          title = _activeProjectName.value
        )

        if (!saveResult.isSavedToPublicGallery && saveResult.notice.isBlank()) {
          // Do not strand the full-size verified MP4 in cacheDir: repeated failures (e.g. storage
          // full) used to accumulate multi-GB cache files that worsened the very storage pressure
          // that caused the failure.
          runCatching { verifiedFile.delete() }
          videoExporter.failExternalExport("Export completed, but the video could not be saved to the device Gallery.")
          return@launch
        }

        val finalFile = saveResult.file
        repository.recordExport(
          projectId = _activeProjectId.value,
          title = _activeProjectName.value + ".mp4",
          filePath = finalFile.absolutePath,
          durationMs = timelineSnapshot.totalDurationMs,
          resolution = config.resolution.label,
          fps = config.frameRate.fps,
          fileSizeBytes = finalFile.length()
        )
        videoExporter.completeExternalExport(
          finalFile,
          timelineSnapshot.totalDurationMs,
          exportWallClockMs,
          savedDisplayName = saveResult.displayName.ifBlank { null },
          galleryNotice = saveResult.notice.ifBlank { null },
          completionNotice = professionalExportEngine.lastVerificationNotice
        )
        if (verifiedFile.absolutePath != finalFile.absolutePath) {
          verifiedFile.delete()
        }
      } catch (e: kotlinx.coroutines.CancellationException) {
        videoExporter.markExternalCancelled()
        // Cancel used to leave the editor preview suspended (the overlay vanished but the
        // compositor the export tore down was never rebuilt) - a black/frozen editor until the
        // user navigated away and back. Restore it exactly like the Done/Close path does.
        resumeEditorPreviewAfterExport()
        throw e
      } catch (t: Throwable) {
        videoExporter.failExternalExport(t.message ?: "Export failed.")
      } finally {
        progressJob.cancel()
        // XC-05: release the foreground anchor no matter how the export ends (success, failure,
        // cancel, exception). Without this the notification would linger after the export.
        com.example.engine.export.ExportForegroundService.stop(getApplication())
      }
    }
  }

  // ==========================================
  // AR Filter & Face Mesh State
  // ==========================================
  private val _activeArFilter = MutableStateFlow<com.example.ui.components.ar.ArFilterItem?>(null)
  val activeArFilter: StateFlow<com.example.ui.components.ar.ArFilterItem?> = _activeArFilter.asStateFlow()

  private val _showFaceMeshGrid = MutableStateFlow(false)
  val showFaceMeshGrid: StateFlow<Boolean> = _showFaceMeshGrid.asStateFlow()

  private val _arFilterScale = MutableStateFlow(1.0f)
  val arFilterScale: StateFlow<Float> = _arFilterScale.asStateFlow()

  private val _arFilterOffsetX = MutableStateFlow(0.0f)
  val arFilterOffsetX: StateFlow<Float> = _arFilterOffsetX.asStateFlow()

  private val _arFilterOffsetY = MutableStateFlow(0.0f)
  val arFilterOffsetY: StateFlow<Float> = _arFilterOffsetY.asStateFlow()

  private val _arFilterRotation = MutableStateFlow(0.0f)
  val arFilterRotation: StateFlow<Float> = _arFilterRotation.asStateFlow()

  private val _arFilterOpacity = MutableStateFlow(1.0f)
  val arFilterOpacity: StateFlow<Float> = _arFilterOpacity.asStateFlow()

  private val _arStatusMessage = MutableStateFlow<String?>(null)
  val arStatusMessage: StateFlow<String?> = _arStatusMessage.asStateFlow()

  fun selectArFilter(filter: com.example.ui.components.ar.ArFilterItem?) {
    _activeArFilter.value = filter
    _arStatusMessage.value = null
    if (filter != null) {
      _arFilterScale.value = filter.defaultScale
      _arFilterOffsetX.value = 0.0f
      _arFilterOffsetY.value = filter.defaultOffsetY
      _arFilterRotation.value = 0.0f
      // FIX (AR reset audit B2): the opacity slider was the only one of the three that
      // was NEVER reset anywhere — `selectArFilter` reset Scale and OffsetY to the filter's
      // defaults, but Opacity stayed at whatever the previous filter left it. A user who
      // lowered Filter A's opacity to 0.5 then picked Filter B got B at 0.5 instead of 1.0.
      _arFilterOpacity.value = 1.0f
      if (filter.isMeshOverlay) {
        _showFaceMeshGrid.value = true
      }
      ensureFaceSource(force = true)
      startLiveMotionDetection()
    } else {
      // FIX (AR reset audit B1, CRITICAL): clearing the panel selection MUST also clear
      // the filter baked onto the clip's [VideoClip.arOverlay] field, otherwise
      // [ArOverlayRegistry.paramsFor] keeps returning the params and the GL compositor
      // keeps drawing the filter on every frame while the panel shows "no filter
      // selected". The user then has no way to remove the filter through the panel
      // (the "Remove from Clip" button at ArEffectSelectorPanel.kt:444 is hidden once
      // _activeArFilter is null, because it lives inside an
      // `AnimatedVisibility(visible = activeArFilter != null)` block at L356).
      //
      // This branch is reached from BOTH the top "Reset" button (ArEffectSelectorPanel.kt:94)
      // AND the tap-to-deselect card path (ArEffectSelectorPanel.kt:240), so fixing it
      // here covers both call sites.
      //
      // removeArFilterFromClip() is a safe no-op when no clip is selected or the filter
      // is not applied (early returns at L5874-5875), so adding it to the else branch is
      // safe for the "Reset button on a clip with no applied filter" edge case.
      removeArFilterFromClip()
      // Reset all slider StateFlows so the next filter selection starts clean.
      _arFilterScale.value = 1.0f
      _arFilterOffsetX.value = 0.0f
      _arFilterOffsetY.value = 0.0f
      _arFilterRotation.value = 0.0f
      _arFilterOpacity.value = 1.0f
    }
  }

  fun setShowFaceMeshGrid(enabled: Boolean) {
    _showFaceMeshGrid.value = enabled
  }

  fun setArFilterScale(scale: Float) {
    _arFilterScale.value = scale
    syncAppliedArOverlay()
  }

  fun setArFilterOffsetX(offsetX: Float) {
    _arFilterOffsetX.value = offsetX
    syncAppliedArOverlay()
  }

  fun setArFilterOffsetY(offsetY: Float) {
    _arFilterOffsetY.value = offsetY
    syncAppliedArOverlay()
  }

  fun setArFilterRotation(rotation: Float) {
    _arFilterRotation.value = rotation
    syncAppliedArOverlay()
  }

  fun setArFilterOpacity(opacity: Float) {
    _arFilterOpacity.value = opacity
    syncAppliedArOverlay()
  }

  /**
   * Restores the selected filter's transform adjustments to its defaults in ONE timeline commit.
   * Unlike the top "Reset" button (which clears the filter), this keeps the filter selected and
   * attached while resetting Scale / Offset X / Offset Y / Rotation / Opacity.
   */
  fun resetArFilterAdjustments() {
    val filter = _activeArFilter.value ?: return
    _arFilterScale.value = filter.defaultScale
    _arFilterOffsetX.value = 0.0f
    _arFilterOffsetY.value = filter.defaultOffsetY
    _arFilterRotation.value = 0.0f
    _arFilterOpacity.value = 1.0f
    syncAppliedArOverlay()
  }

  // --- AR filters baked into the clip (GL compositor: preview + export) ---

  private val _arApplied = MutableStateFlow<Map<String, com.ahstudio.face.overlay.ArOverlayParams>>(emptyMap())
  /** AR filters currently attached to clips, by clip id. */
  val arApplied: StateFlow<Map<String, com.ahstudio.face.overlay.ArOverlayParams>> = _arApplied.asStateFlow()

  /** The AR filter attached to [clipId], if any. */
  fun appliedArOverlayFor(clipId: String?): com.ahstudio.face.overlay.ArOverlayParams? =
    clipId?.let { _arApplied.value[it] }

  private fun commitArOverlay(clipId: String, params: com.ahstudio.face.overlay.ArOverlayParams?) {
    val codec = com.ahstudio.face.overlay.ArOverlayCodec
    // Round-trip through the codec so the in-memory value equals what hydrate() later decodes.
    val stored = codec.decode(codec.encode(params))
    _arApplied.value = if (stored == null) _arApplied.value - clipId else _arApplied.value + (clipId to stored)
    com.ahstudio.face.overlay.ArOverlayRegistry.update(_arApplied.value)
    timelineEngine.setClipArOverlay(clipId, codec.encode(stored))
    if (stored != null) ensureFaceSource(force = true)
    runCatching { engineController.invalidateClip(clipId) }
    // FIX (AR reset audit B3): invalidateClip only evicts caches; the compositor's render
    // gate needs an explicit requestRender for the paused preview to repaint — otherwise
    // a paused preview with the compositor active (other effects still on) would keep the
    // last rendered frame (with the AR overlay) until the user plays or seeks. The
    // StateFlow chain via updateTimeline covers the EDITOR-screen case, but a defensive
    // repaintPausedPreview matches the pattern at L3437 / L3726 / L3745 and covers the
    // off-screen / short-circuit edge cases.
    runCatching { playbackEngine.repaintPausedPreview() }
  }

  /** Slider moves on an already applied filter update the clip live (and in the export). */
  private fun syncAppliedArOverlay() {
    val filter = _activeArFilter.value ?: return
    val clip = getSelectedVideoClip() ?: return
    val cur = _arApplied.value[clip.id] ?: return
    if (cur.filterId != filter.id) return
    commitArOverlay(clip.id, currentArOverlayParams(filter.id))
  }

  private fun currentArOverlayParams(filterId: String) = com.ahstudio.face.overlay.ArOverlayParams(
    filterId = filterId,
    scale = _arFilterScale.value,
    offsetY = _arFilterOffsetY.value,
    opacity = _arFilterOpacity.value,
    offsetX = _arFilterOffsetX.value,
    rotationDeg = _arFilterRotation.value,
  )

  fun removeArFilterFromClip() {
    val clip = getSelectedVideoClip() ?: return
    if (!_arApplied.value.containsKey(clip.id)) return
    commitArOverlay(clip.id, null)
    _arStatusMessage.value = "AR filter removed from the clip."
  }

  /** Rebuilds applied-filter state from the timeline after project load / undo / redo. */
  private fun hydrateArOverlays(clips: List<VideoClip>) {
    val fromTimeline = clips.mapNotNull { c ->
      com.ahstudio.face.overlay.ArOverlayCodec.decode(c.arOverlay)?.let { c.id to it }
    }.toMap()
    if (fromTimeline == _arApplied.value) return
    val changed = (fromTimeline.keys + _arApplied.value.keys).filter { fromTimeline[it] != _arApplied.value[it] }
    _arApplied.value = fromTimeline
    com.ahstudio.face.overlay.ArOverlayRegistry.update(fromTimeline)
    if (fromTimeline.isNotEmpty()) ensureFaceSource(force = true)
    changed.forEach { id -> runCatching { engineController.invalidateClip(id) } }
  }

  /** Clip the AR preview tracks: the selected clip, but only while the playhead is inside it. */
  fun arPreviewClip(): VideoClip? {
    val clip = getSelectedVideoClip() ?: return null
    val pos = timelineEngine.currentPositionMs.value
    return clip.takeIf { pos >= it.timelineStartMs && pos < it.timelineStartMs + it.durationMs }
  }

  /**
   * Real tracked faces at the current playhead, in the upright source frame.
   * Uses ClipFaceTracker first, then the live motion-tracking lock so filters
   * sit on the detected face / body even while the face engine is still warming.
   */
  fun arPreviewFaces(): List<com.ahstudio.face.core.TrackedFace> {
    val clip = arPreviewClip() ?: return emptyList()
    ensureFaceSource(force = true)
    val posMs = timelineEngine.currentPositionMs.value
    val sourceMs = clip.freezeFrameAtMs ?: clip.timelineToSourceMs(posMs)
    val sourceUs = sourceMs.coerceAtLeast(0L) * 1000L
    val source = com.ahstudio.face.deformation.FaceWarpRegistry.faceSource
    val fromEngine = runCatching { source?.facesAt(clip.id, sourceUs, false).orEmpty() }
      .getOrDefault(emptyList())
    if (fromEngine.isNotEmpty()) return fromEngine
    return motionFacesAt(clip.id, sourceUs)
  }

  /**
   * Attaches the selected AR filter to the selected clip. The GL compositor draws it on the tracked
   * faces in preview and export alike. Privacy Mosaic keeps its dedicated pixelating effect.
   */
  fun applyArFilterToTimeline() {
    val filter = _activeArFilter.value ?: return
    val clip = getSelectedVideoClip()
    if (clip == null) {
      _arStatusMessage.value = "Select a video clip first."
      return
    }
    ensureFaceSource(force = true)
    val result = resolveAttachResult(clip)
    if (result != null && result.keyframes.isNotEmpty()) {
      _motionTrackingState.update { it.copy(activeResult = result, errorMessage = null) }
      persistClipMotionTrack(clip, result)
    }
    if (filter.canExport) {
      if (result == null) {
        _arStatusMessage.value = "No face detected yet — wait for the box on the face, then apply."
        return
      }
      attachFaceEffect(com.example.domain.model.EffectType.MOSAIC)
      _arStatusMessage.value = "Mosaic applied to the tracked face."
      return
    }
    commitArOverlay(clip.id, currentArOverlayParams(filter.id))
    _arStatusMessage.value = "${filter.name} applied on the detected face / body."
  }

  // ==========================================
  // Multi-Layer Operations (Z-Index, Lock, Hide, Duplicate, Delete)
  // ==========================================
  fun bringLayerForward(clipId: String): Boolean = timelineEngine.bringLayerForward(clipId)
  fun sendLayerBackward(clipId: String): Boolean = timelineEngine.sendLayerBackward(clipId)
  fun bringLayerToFront(clipId: String): Boolean = timelineEngine.bringLayerToFront(clipId)
  fun sendLayerToBack(clipId: String): Boolean = timelineEngine.sendLayerToBack(clipId)
  fun toggleClipLock(clipId: String) = timelineEngine.toggleClipLock(clipId)
  fun toggleClipHide(clipId: String) = timelineEngine.toggleClipHide(clipId)
  fun duplicateClip(clipId: String): Boolean = timelineEngine.duplicateClips(setOf(clipId))

  /**
   * Deletes a clip. When the clip hosts a live tap-preview draft (Body or Video/Photo), the draft
   * and its ride-along playback are torn down FIRST - the old code left the draft flag set, the
   * self-heal had to clean it up one refresh later, and the preview could show a draft frame for
   * a clip that no longer exists.
   */
  fun deleteClip(clipId: String): Boolean {
    if (bodyDraftClipId == clipId ||
      com.example.engine.effects.master.VideoEffectsDraftRegistry.activeClipId == clipId
    ) {
      cancelEffectPreviewRideAlong()
      cancelBodyDraft()
      cancelVideoEffectDraft()
    }
    return timelineEngine.deleteClips(setOf(clipId))
  }

  override fun onCleared() {
    super.onCleared()
    CropDraftRegistry.clearAll()
    com.example.engine.crop.CropEditSession.end()
    com.example.engine.effects.master.BodyEffectsDraftRegistry.clear()
    // The export must not outlive its ViewModel: viewModelScope dies here, so a still-running
    // export would burn GPU/codec resources on a dead coroutine and then DELETE the finished file
    // via the engine's cancellation handler. Cancel the job and the engine first, then release.
    runCatching { exportJob?.cancel() }
    runCatching { professionalExportEngine.cancel() }
    // XC-05/XC-07: drop the static cancel hook (a dead-VM reference) and the foreground anchor.
    com.example.engine.export.ExportForegroundService.onCancelRequested = null
    runCatching { com.example.engine.export.ExportForegroundService.stop(getApplication()) }
    // XC-07: the remaining process-singleton callback hooks were registered in init and capture
    // this ViewModel (persistClipCutout / engineController / playbackEngine / ::onRetouchMeshReady).
    // The next StudioViewModel instance overwrites them in its own init, but until then they keep
    // the dead VM and its StateFlows reachable. Register-on-start / unregister-on-cleared, same
    // contract as the ExportForegroundService hook above. SubjectCutoutRegistry.onMaskReady is
    // already dropped by SubjectCutoutRegistry.clear() below.
    com.example.engine.ai.cutout.ClipCutoutRunner.onPersist = null
    com.example.engine.ai.cutout.ClipCutoutRunner.onReady = null
    com.example.engine.retouch.detection.RetouchSourceInstaller.currentTracker()?.onMeshReady = null
    persistLookJob?.cancel()
    autoSaveJob?.cancel()
    trackingAutoDismissJob?.cancel()
    trackingJob?.cancel()
    liveDetectJob?.cancel()
    runCatching { motionTrackerEngine.releaseLiveRetrievers() }
    trackingProgressController.reset()
    com.ahstudio.face.deformation.FaceWarpRegistry.clear()
    com.example.engine.effects.BodyWarpRegistry.clear()
    com.ahstudio.face.overlay.ArOverlayRegistry.clear()
    SubjectCutoutRegistry.clear()
    runCatching { clipFaceTracker?.shutdown() }
    clipFaceTracker = null
    runCatching { clipBodyTracker?.shutdown() }
    clipBodyTracker = null
    // The mesh tracker is a process-wide singleton: without this teardown its per-clip caches,
    // analyzer pools and MediaMetadataRetriever pools survived every project close. The next
    // retouch session lazily rebuilds it (RetouchSourceInstaller.ensure is idempotent).
    runCatching { com.example.engine.retouch.detection.RetouchSourceInstaller.shutdown() }
    playbackEngine.release()
    audioEngine.release()
    videoExporter.release()
    proxyMediaEngine.release()
    compositionEngine.releaseGpu()
  }

  init {
    // Persistent still-image cutouts: the runner owns the app-managed matte storage and publishes
    // results back into the clip (one undoable timeline edit per real state change), so the preview,
    // the project file and the export all read the same record.
    runCatching {
      com.example.engine.ai.cutout.ClipCutoutRunner.init(getApplication())
      com.example.engine.ai.cutout.ClipCutoutRunner.onPersist = { clipId, record ->
        persistClipCutout(clipId, record)
      }
      com.example.engine.ai.cutout.ClipCutoutRunner.onReady = { clipId ->
        runCatching { engineController.invalidateClip(clipId) }
        runCatching { playbackEngine.repaintPausedPreview() }
      }
    }.onFailure {
      android.util.Log.w("StudioViewModel", "Clip cutout init skipped", it)
    }
    startEngineSync()
  }

  /**
   * Writes a finished (or failed) persistent cutout onto its clip.
   *
   * Called from the segmenter's worker and from the export's GL thread, so it is marshalled onto the
   * main thread before touching the timeline. [TimelineEngine.setClipCutoutRecord] records exactly one
   * history step per real transition — never one per rendered frame, because the runner only publishes
   * when the record actually changed.
   */
  private fun persistClipCutout(clipId: String, record: com.example.engine.ai.cutout.ClipCutoutRecord) {
    val encoded = com.example.engine.ai.cutout.ClipCutoutCodec.encode(record)
    val apply = {
      runCatching { timelineEngine.setClipCutoutRecord(clipId, encoded) }
      runCatching { engineController.invalidateClip(clipId) }
      runCatching { playbackEngine.repaintPausedPreview() }
      Unit
    }
    if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
      apply()
    } else {
      mainHandler.post(apply)
    }
  }

  private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

  /** Re-arms a still image whose persistent matte failed (the panel's Retry). */
  fun retryClipCutout(clipId: String) {
    val clip = (timelineEngine.timeline.value.videoClips + timelineEngine.timeline.value.overlayClips)
      .firstOrNull { it.id == clipId } ?: return
    com.example.engine.ai.cutout.ClipCutoutRunner.retry(clip)
    runCatching { engineController.invalidateClip(clipId) }
    playbackEngine.repaintPausedPreview()
  }
}
