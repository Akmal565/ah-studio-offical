package com.example.ui.audio

import android.content.Context
import com.ahstudio.audio.master.integration.AudioLevels
import com.ahstudio.audio.master.integration.MasterAudioRenderer
import com.ahstudio.audio.master.integration.MasterAudioSettings
import com.example.domain.model.AudioClip
import com.example.domain.model.MasterAudioEdit
import com.example.domain.model.TrackType
import com.example.engine.SelectedTrackElement
import com.example.engine.TimelineEngine
import com.example.engine.timeline.TimelineTrackManager
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import kotlin.math.roundToLong

data class MasterAudioUiState(
  val settings: MasterAudioSettings = MasterAudioSettings(),
  val targetClipId: String? = null,
  val targetTitle: String? = null,
  val canEdit: Boolean = false,
  val isWorking: Boolean = false,
  val progress: Float = 0f,
  val before: AudioLevels? = null,
  val after: AudioLevels? = null,
  val message: String? = null,
)

/** Debounced offline render, with the applied settings stored in the undoable timeline. */
class MasterAudioController(
  private val context: Context,
  private val timelineEngine: TimelineEngine,
  private val scope: CoroutineScope,
) {
  private val renderer by lazy { MasterAudioRenderer(context) }
  private val _state = MutableStateFlow(MasterAudioUiState())
  val state: StateFlow<MasterAudioUiState> = _state.asStateFlow()

  // Source fingerprint detects undo/redo, trim, or source replacement while a job is running.
  private data class SourceKey(val uri: String, val start: Long, val end: Long, val edit: MasterAudioEdit?)
  private fun sourceKey(clip: AudioClip) = SourceKey(clip.uri, clip.sourceStartMs, clip.sourceEndMs, clip.masterAudioEdit)
  private var observedSource: SourceKey? = null
  private val renderMutex = Mutex()
  private var job: Job? = null
  @Volatile private var generation = 0L

  init {
    // Continue watching after the panel is closed: never commit a render to a stale selection.
    scope.launch {
      combine(timelineEngine.selectedElement, timelineEngine.selectedClipIds, timelineEngine.timeline) { _, _, _ -> Unit }
        .collect { refreshTarget() }
    }
  }

  private fun locked(clip: AudioClip): Boolean = clip.isLocked ||
    TimelineTrackManager.isTrackLocked(timelineEngine.timeline.value, TrackType.AUDIO, clip.trackIndex)

  fun refreshTarget() {
    val selected = timelineEngine.selectedElement.value
    val id = when (selected) {
      is SelectedTrackElement.Audio -> selected.clipId
      is SelectedTrackElement.None -> timelineEngine.selectedClipIds.value.firstOrNull { cid ->
        timelineEngine.timeline.value.audioClips.any { it.id == cid }
      }
      else -> null
    }
    val clip = id?.let { cid -> timelineEngine.timeline.value.audioClips.firstOrNull { it.id == cid } }
    val source = clip?.let(::sourceKey)
    val canEdit = clip != null && !locked(clip)
    if (clip?.id != _state.value.targetClipId || source != observedSource || (!canEdit && _state.value.canEdit)) {
      cancelWork()
      observedSource = source
      _state.update { it.copy(targetClipId = clip?.id, targetTitle = clip?.title, canEdit = canEdit,
        settings = clip?.masterAudioEdit?.settings ?: MasterAudioSettings(), before = null, after = null,
        message = if (clip != null && !canEdit) "Unlock the audio clip and track to edit." else null) }
    } else {
      _state.update { it.copy(targetTitle = clip?.title, canEdit = canEdit) }
    }
  }

  fun update(transform: (MasterAudioSettings) -> MasterAudioSettings) {
    refreshTarget()
    if (!_state.value.canEdit) return
    val next = transform(_state.value.settings)
    if (next == _state.value.settings) return
    _state.update { it.copy(settings = next) }
    scheduleRender()
  }

  fun setEqBandGain(index: Int, gainDb: Float) = update { s ->
    s.copy(eqBands = s.eqBands.mapIndexed { i, b -> if (i == index) b.copy(gainDb = gainDb) else b }, eqEnabled = true)
  }
  fun setEqBandEnabled(index: Int, enabled: Boolean) = update { s ->
    s.copy(eqBands = s.eqBands.mapIndexed { i, b -> if (i == index) b.copy(enabled = enabled) else b }, eqEnabled = true)
  }
  fun applyEqPreset(name: String) = update { it.copy(eqBands = MasterAudioRenderer.eqPreset(name), eqEnabled = name != "flat") }
  fun resetSettings() = restoreOriginal()

  private fun selectedClip(): AudioClip? {
    refreshTarget()
    val id = _state.value.targetClipId ?: return null
    return timelineEngine.timeline.value.audioClips.firstOrNull { it.id == id }
  }

  private fun cancelWork() {
    generation++
    job?.cancel()
    job = null
    _state.update { it.copy(isWorking = false, progress = 0f) }
  }

  fun analyze() {
    val clip = selectedClip() ?: return setMessage("Select an audio clip on the timeline first.")
    cancelWork()
    val token = generation
    _state.update { it.copy(isWorking = true, message = "Analyzing…") }
    job = scope.launch {
      try {
        val analyzeJob = coroutineContext[Job]!!
        val levels = renderMutex.withLock {
          withContext(Dispatchers.Default) { renderer.analyze(clip.uri, clip.sourceStartMs, clip.sourceEndMs) { analyzeJob.ensureActive() } }
        }
        if (token == generation) _state.update { it.copy(before = levels, after = null, message = "Analysis complete.") }
      } catch (e: CancellationException) { throw e
      } catch (e: Exception) { if (token == generation) setMessage("Analysis failed: ${e.message ?: e.javaClass.simpleName}")
      } finally { if (token == generation) _state.update { it.copy(isWorking = false) } }
    }
  }

  fun apply() = scheduleRender(0L)

  private fun scheduleRender(waitMs: Long = 600L) {
    val clip = selectedClip() ?: return
    if (locked(clip)) return setMessage("Unlock the audio clip and track to edit.")
    val settings = _state.value.settings
    cancelWork()
    val token = generation
    _state.update { it.copy(isWorking = true, message = "Updating audio…", progress = 0f) }
    job = scope.launch {
      var out: File? = null
      var committed = false
      try {
        delay(waitMs)
        val previous = clip.masterAudioEdit
        if (previous != null && !matchesRenderedRange(clip, previous)) {
          setMessage("Clip source or trim changed after mastering. Undo that edit before changing master settings.")
          return@launch
        }
        if (!settings.hasAnyEffect) {
          bypassEffects(clip, settings)
          return@launch
        }
        val originalUri = previous?.originalUri ?: clip.uri
        val originalStart = previous?.originalSourceStartMs ?: clip.sourceStartMs
        val originalEnd = previous?.originalSourceEndMs ?: clip.sourceEndMs
        out = File.createTempFile("master_", ".wav", context.filesDir)
        val output = requireNotNull(out)
        val renderJob = coroutineContext[Job]!!
        val result = renderMutex.withLock {
          withContext(Dispatchers.Default) {
            renderer.render(originalUri, settings, output, originalStart, originalEnd) { p ->
              renderJob.ensureActive()
              if (token == generation) _state.update { it.copy(progress = p) }
            }
          }
        }
        coroutineContext.ensureActive()
        require(result.file.length() > 0L && result.durationMs > 0L) { "Render produced no audio" }
        val tl = timelineEngine.timeline.value
        val current = tl.audioClips.firstOrNull { it.id == clip.id }
        if (token != generation || current == null || sourceKey(current) != sourceKey(clip) || locked(current)) {
          if (token == generation) setMessage("Clip changed during rendering. Render again to retry.")
          return@launch
        }
        val edit = MasterAudioEdit(
          originalUri = originalUri, originalSourceStartMs = originalStart, originalSourceEndMs = originalEnd,
          originalDurationMs = previous?.originalDurationMs ?: clip.durationMs,
          originalSpeed = previous?.originalSpeed ?: clip.speed,
          originalSourceTotalDurationMs = previous?.originalSourceTotalDurationMs ?: clip.sourceTotalDurationMs,
          originalWaveformData = previous?.originalWaveformData ?: clip.waveformData,
          renderedUri = result.file.absolutePath, renderedDurationMs = result.durationMs, settings = settings,
        )
        val updated = tl.audioClips.map {
          if (it.id == clip.id) it.copy(uri = result.file.absolutePath, sourceStartMs = 0L,
            sourceEndMs = result.durationMs, durationMs = (edit.originalDurationMs * edit.originalSpeed.coerceAtLeast(0.01f) /
              it.speed.coerceAtLeast(0.01f) / settings.tempo.coerceIn(0.25f, 4f)).roundToLong().coerceAtLeast(1L),
            sourceTotalDurationMs = result.durationMs, waveformData = result.waveform, masterAudioEdit = edit) else it
        }
        observedSource = sourceKey(updated.first { it.id == clip.id })
        timelineEngine.replaceTimelineKeepingState(tl.copy(audioClips = updated))
        committed = true
        _state.update { it.copy(before = result.before, after = result.after, message = "Audio updated for preview and export.") }
      } catch (e: CancellationException) { throw e
      } catch (e: Exception) { if (token == generation) setMessage("Audio update failed: ${e.message ?: e.javaClass.simpleName}")
      } finally {
        if (!committed) out?.delete()
        if (token == generation) _state.update { it.copy(isWorking = false, progress = 0f) }
      }
    }
  }

  fun restoreOriginal() {
    val clip = selectedClip() ?: return
    if (locked(clip)) return setMessage("Unlock the audio clip and track to edit.")
    cancelWork()
    restoreOriginalInternal(clip)
  }

  private fun matchesRenderedRange(clip: AudioClip, edit: MasterAudioEdit) =
    clip.uri == edit.renderedUri &&
      clip.sourceStartMs == (if (edit.isBypassed) edit.originalSourceStartMs else 0L) &&
      clip.sourceEndMs == edit.renderedDurationMs

  /** Bypass the audio without losing the user's parameter choices. */
  private fun bypassEffects(clip: AudioClip, settings: MasterAudioSettings) {
    val previous = clip.masterAudioEdit
    if (previous == null && settings == MasterAudioSettings()) {
      setMessage("No master effects applied.")
      return
    }
    val original = previous ?: MasterAudioEdit(
      originalUri = clip.uri, originalSourceStartMs = clip.sourceStartMs, originalSourceEndMs = clip.sourceEndMs,
      originalDurationMs = clip.durationMs, originalSpeed = clip.speed,
      originalSourceTotalDurationMs = clip.sourceTotalDurationMs, originalWaveformData = clip.waveformData,
      renderedUri = clip.uri, renderedDurationMs = clip.sourceEndMs, settings = settings,
    )
    val bypassed = original.copy(renderedUri = original.originalUri,
      renderedDurationMs = original.originalSourceEndMs, settings = settings, isBypassed = true)
    val tl = timelineEngine.timeline.value
    val updated = tl.audioClips.map {
      if (it.id == clip.id) it.copy(uri = original.originalUri, sourceStartMs = original.originalSourceStartMs,
        sourceEndMs = original.originalSourceEndMs,
        durationMs = (original.originalDurationMs * original.originalSpeed.coerceAtLeast(0.01f) /
          it.speed.coerceAtLeast(0.01f)).roundToLong().coerceAtLeast(1L),
        sourceTotalDurationMs = original.originalSourceTotalDurationMs, waveformData = original.originalWaveformData,
        masterAudioEdit = bypassed) else it
    }
    observedSource = sourceKey(updated.first { it.id == clip.id })
    timelineEngine.replaceTimelineKeepingState(tl.copy(audioClips = updated))
    _state.update { it.copy(before = null, after = null, message = "Effects bypassed; settings retained.") }
  }

  private fun restoreOriginalInternal(clip: AudioClip) {
    val entry = clip.masterAudioEdit
    if (entry == null) {
      _state.update { it.copy(settings = MasterAudioSettings(), after = null, message = "No master effects applied.") }
      return
    }
    if (!matchesRenderedRange(clip, entry)) {
      setMessage("Cannot restore: undo the source change or trim made after mastering first.")
      return
    }
    val tl = timelineEngine.timeline.value
    val updated = tl.audioClips.map {
      if (it.id == clip.id) it.copy(uri = entry.originalUri, sourceStartMs = entry.originalSourceStartMs,
        sourceEndMs = entry.originalSourceEndMs,
        durationMs = (entry.originalDurationMs * entry.originalSpeed.coerceAtLeast(0.01f) / it.speed.coerceAtLeast(0.01f)).roundToLong().coerceAtLeast(1L),
        sourceTotalDurationMs = entry.originalSourceTotalDurationMs, waveformData = entry.originalWaveformData,
        masterAudioEdit = null) else it
    }
    observedSource = sourceKey(updated.first { it.id == clip.id })
    timelineEngine.replaceTimelineKeepingState(tl.copy(audioClips = updated))
    _state.update { it.copy(settings = MasterAudioSettings(), before = null, after = null, message = "Original restored.") }
  }

  private fun setMessage(m: String) = _state.update { it.copy(message = m) }
}
