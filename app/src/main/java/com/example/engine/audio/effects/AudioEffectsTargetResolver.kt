package com.example.engine.audio.effects

import com.example.domain.model.AudioClip
import com.example.domain.model.AudioEffectsToolState
import com.example.domain.model.VideoClip
import com.example.engine.SelectedTrackElement

/** Which track the targeted clip lives on (drives the panel's label and the sink addressing). */
enum class AudioEffectsTargetKind { AUDIO_TRACK, VIDEO, OVERLAY }

/**
 * The clip the Audio Effects tool edits: ANY clip that carries audio.
 * ====================================================================
 *
 * The tool was audio-track-only at first; it now works on a main video clip's and an overlay
 * clip's audio too (a preset is a persisted property of the clip, and the export renders it from
 * `VideoClip.audioEffectTool` exactly like it does for `AudioClip.audioEffectTool`). Still true,
 * and deliberate:
 *  - a text / sticker / shape / effect selection resolves to NOTHING (no audio to edit);
 *  - no selection resolves to nothing, never to "the first clip of the project";
 *  - a still-image clip (isVideo = false) or a clip recorded without audio (hasAudio = false)
 *    resolves to nothing — there is no audio to process, so the panel keeps its explanatory
 *    empty state instead of pretending to edit something inaudible.
 */
data class AudioEffectsTarget(
  val id: String,
  val name: String,
  val state: AudioEffectsToolState?,
  val kind: AudioEffectsTargetKind
) {
  /** True when the clip lives on the audio track (false = main video track or overlay track). */
  val isAudioTrackClip: Boolean get() = kind == AudioEffectsTargetKind.AUDIO_TRACK
}

object AudioEffectsTargetResolver {

  /**
   * The clip the tool may edit for [selection]:
   *  - an audio clip selection resolves to that clip;
   *  - a video selection resolves to that video clip's audio;
   *  - an overlay selection resolves to that overlay clip's audio;
   *  - anything else resolves to nothing.
   */
  fun resolve(
    selection: SelectedTrackElement?,
    audioClips: List<AudioClip>,
    videoClips: List<VideoClip>,
    overlayClips: List<VideoClip>
  ): AudioEffectsTarget? {
    return when (selection) {
      is SelectedTrackElement.Audio ->
        audioClips.firstOrNull { it.id == selection.clipId }?.let {
          AudioEffectsTarget(it.id, it.title, it.audioEffectTool, AudioEffectsTargetKind.AUDIO_TRACK)
        }
      is SelectedTrackElement.Video ->
        videoClips.firstOrNull { it.id == selection.clipId && it.isVideo && it.hasAudio }?.let {
          AudioEffectsTarget(it.id, it.name, it.audioEffectTool, AudioEffectsTargetKind.VIDEO)
        }
      is SelectedTrackElement.Overlay ->
        overlayClips.firstOrNull { it.id == selection.clipId && it.isVideo && it.hasAudio }?.let {
          AudioEffectsTarget(it.id, it.name, it.audioEffectTool, AudioEffectsTargetKind.OVERLAY)
        }
      else -> null
    }
  }
}
