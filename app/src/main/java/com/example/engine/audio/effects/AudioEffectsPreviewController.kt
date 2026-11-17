package com.example.engine.audio.effects

import android.util.Log
import com.ahstudio.audio.master.effects.AudioEffectParameters
import com.example.engine.TimelineEngine

/**
 * AUDIO EFFECTS — turns the editor's selection into what the live preview actually processes.
 *
 * Consumers: the [`AudioEffectsAudioProcessor`] in the MAIN preview player's sink (a main video
 * clip's or overlay clip's audio), the per-clip processors in the audio-track players
 * (`VideoPlaybackEngine.syncAudioTrackPlayers`) and the per-clip processors in the overlay
 * players (`syncOverlayPlayers`). Export reaches the same parameters through
 * `AudioExportProcessor`, which is why preview and export cannot drift.
 *
 * The rule that matters for correctness and for the user's data: **only the clip the panel is
 * editing** is addressed, whichever track it lives on. A preset is a persisted property of a
 * clip, so it keeps playing after the panel closes — closing the panel is not "undo". What
 * closing does do is un-bind the main preview sink, which must not keep a clip's preset.
 */
object AudioEffectsPreviewController {

  private const val TAG = "AudioEffectsPreview"

  /**
   * Resolves the clip the Audio Effects panel is editing. An explicit [clipId] (the clip the
   * panel opened with) wins over the current selection, so the effect keeps playing while the
   * user scrolls the timeline. Without one, the current selection decides.
   */
  fun targetClip(timeline: TimelineEngine, clipId: String?): AudioEffectsTarget? {
    val tl = timeline.timeline.value
    val direct = clipId?.let { id ->
      tl.audioClips.firstOrNull { it.id == id }?.let {
        AudioEffectsTarget(it.id, it.title, it.audioEffectTool, AudioEffectsTargetKind.AUDIO_TRACK)
      } ?: tl.videoClips.firstOrNull { it.id == id && it.isVideo && it.hasAudio }?.let {
        AudioEffectsTarget(it.id, it.name, it.audioEffectTool, AudioEffectsTargetKind.VIDEO)
      } ?: tl.overlayClips.firstOrNull { it.id == id && it.isVideo && it.hasAudio }?.let {
        AudioEffectsTarget(it.id, it.name, it.audioEffectTool, AudioEffectsTargetKind.OVERLAY)
      }
    }
    if (direct != null) return direct
    return AudioEffectsTargetResolver.resolve(
      timeline.selectedElement.value, tl.audioClips, tl.videoClips, tl.overlayClips
    )
  }

  /**
   * Recomputes and pushes the parameters for [clipId]. Cheap and idempotent: the processor ignores a
   * push that matches what it is already running, and swaps anything else at the next block.
   */
  fun sync(timeline: TimelineEngine, clipId: String?): AudioEffectParameters {
    val target = targetClip(timeline, clipId)
    val parameters = AudioEffectsEngine.parametersFor(target)
    when {
      // A main video / overlay clip's audio plays through the MAIN preview player's sink (overlays
      // also have their own players near the playhead). Point that sink at this clip so the
      // panel's preset is heard; the playhead sync will not fight the panel while it is open.
      target != null && !target.isAudioTrackClip ->
        AudioEffectsProcessorRegistry.bindMainPreview(target.id, fromPanel = true)
      // The panel edits an audio-track clip (or nothing): only RELEASE the panel's hold on the
      // main sink — do NOT unbind it. Its binding and parameters stay whatever the playhead sync
      // last set, so the playing video clip's own persisted preset keeps sounding while an audio
      // clip is edited, and the engine re-addresses the sink on its next tick if the playhead moved.
      else -> AudioEffectsProcessorRegistry.releaseMainPreviewPanelBinding()
    }
    AudioEffectsProcessorRegistry.apply(target?.id, parameters)
    Log.d(
      TAG,
      "Live preview preset -> ${if (target != null) target.name else "none"}: ${parameters.presetId}"
    )
    return parameters
  }

  /**
   * Un-binds the MAIN PREVIEW sink only (panel closed, export starting). Clips keep their own
   * presets: an applied effect is part of the project, and export renders it whether or not the
   * panel is open.
   */
  fun clear() {
    AudioEffectsProcessorRegistry.bindMainPreview(null, fromPanel = true)
    AudioEffectsProcessorRegistry.apply(null, AudioEffectParameters.NEUTRAL)
  }
}
