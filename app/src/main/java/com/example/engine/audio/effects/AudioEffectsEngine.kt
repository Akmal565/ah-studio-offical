package com.example.engine.audio.effects

import com.ahstudio.audio.master.effects.AudioEffectCatalog
import com.ahstudio.audio.master.effects.AudioEffectCategory
import com.ahstudio.audio.master.effects.AudioEffectEqBand
import com.ahstudio.audio.master.effects.AudioEffectParameters
import com.ahstudio.audio.master.effects.AudioEffectPreset
import com.ahstudio.audio.master.effects.ChorusSpec
import com.ahstudio.audio.master.effects.CompressorSpec
import com.ahstudio.audio.master.effects.EchoSpec
import com.ahstudio.audio.master.effects.EqBandType
import com.ahstudio.audio.master.effects.GateSpec
import com.ahstudio.audio.master.effects.ReverbSpec
import com.example.domain.model.AudioEffectChorusModel
import com.example.domain.model.AudioEffectCompressorModel
import com.example.domain.model.AudioEffectEchoModel
import com.example.domain.model.AudioEffectEqBandModel
import com.example.domain.model.AudioEffectGateModel
import com.example.domain.model.AudioEffectParametersModel
import com.example.domain.model.AudioEffectReverbModel
import com.example.domain.model.AudioEffectsToolState
import com.example.domain.model.AudioClip
import com.example.domain.model.VideoClip
import com.example.domain.model.Timeline

/**
 * AUDIO EFFECTS — the single mapping between the persisted clip state and the DSP parameters.
 * ==========================================================================================
 *
 * Every consumer (live preview processor, preview cache bake, export mix, panel UI) reads its
 * parameters through here, so there is exactly one place where "what the user picked" becomes
 * "what the DSP runs". A clip whose [AudioEffectsToolState] is null/inactive resolves to
 * [AudioEffectParameters.NEUTRAL] and the chain becomes a true bypass.
 */
object AudioEffectsEngine {

  /** Neutral parameters — what Reset writes and what an unprocessed clip resolves to. */
  val NEUTRAL: AudioEffectParameters get() = AudioEffectParameters.NEUTRAL

  fun parametersFor(clip: AudioClip?): AudioEffectParameters =
    parametersFor(clip?.audioEffectTool) ?: NEUTRAL

  fun parametersForVideoClip(clip: VideoClip?): AudioEffectParameters =
    parametersFor(clip?.audioEffectTool) ?: NEUTRAL

  fun parametersFor(state: AudioEffectsToolState?): AudioEffectParameters? {
    if (state == null || !state.isActive) return null
    return state.parameters?.toParameters()?.let { AudioEffectParameters.sanitize(it) }
  }

  /** Only this field changed: publish to resident sinks without touching the render clock. */
  fun isEffectOnlyEdit(previous: Timeline, next: Timeline): Boolean {
    if (previous == next || previous.copy(
        videoClips = next.videoClips, overlayClips = next.overlayClips, audioClips = next.audioClips
      ) != next
    ) return false
    fun sameVideo(a: List<VideoClip>, b: List<VideoClip>): Boolean = a === b ||
      (a.size == b.size && a.indices.all { a[it] === b[it] || a[it].copy(audioEffectTool = b[it].audioEffectTool) == b[it] })
    val a = previous.audioClips
    val b = next.audioClips
    return sameVideo(previous.videoClips, next.videoClips) && sameVideo(previous.overlayClips, next.overlayClips) &&
      (a === b || (a.size == b.size && a.indices.all { a[it] === b[it] || a[it].copy(audioEffectTool = b[it].audioEffectTool) == b[it] }))
  }

  /** True when the clip's audio must be processed at all (preview gate and export gate). */
  fun isActiveFor(clip: AudioClip?): Boolean {
    val state = clip?.audioEffectTool ?: return false
    if (state.presetId == null) return false
    if (!state.isEnabled) return false
    return parametersFor(state)?.let { it != NEUTRAL } ?: false
  }

  /** Same gate for a main video / overlay clip. */
  fun isActiveForVideoClip(clip: VideoClip?): Boolean {
    val state = clip?.audioEffectTool ?: return false
    if (state.presetId == null) return false
    if (!state.isEnabled) return false
    return parametersFor(state)?.let { it != NEUTRAL } ?: false
  }

  /** Builds the persisted state for a catalogue preset (used when a card is tapped). */
  fun stateFor(preset: AudioEffectPreset, enabled: Boolean = true): AudioEffectsToolState =
    AudioEffectsToolState(
      presetId = preset.id,
      parameters = preset.parameters.toModel(),
      isEnabled = enabled
    )

  fun presetFor(clip: AudioClip?): AudioEffectPreset? {
    val id = clip?.audioEffectTool?.presetId ?: return null
    return AudioEffectCatalog.find(id)
  }

  fun isSelected(clip: AudioClip?, presetId: String): Boolean =
    clip?.audioEffectTool?.presetId == presetId

  /** Compact, stable label for diagnostics and export logs. */
  fun summaryFor(clip: AudioClip?): String {
    val state = clip?.audioEffectTool ?: return "none"
    if (state.presetId == null) return "none"
    val preset = AudioEffectCatalog.find(state.presetId)
    val name = preset?.name ?: state.presetId
    return if (state.isEnabled) name else "$name (off)"
  }
}

// ---------------------------------------------------------------------------------------------
// Mapping: persisted model <-> DSP parameters
// ---------------------------------------------------------------------------------------------

fun AudioEffectParameters.toModel(): AudioEffectParametersModel = AudioEffectParametersModel(
  presetId = presetId,
  category = category.name,
  pitchSemitones = pitchSemitones,
  formantRatio = formantRatio,
  highPassHz = highPassHz,
  lowPassHz = lowPassHz,
  eqBands = eqBands.map { AudioEffectEqBandModel(it.type.name, it.frequencyHz, it.gainDb, it.q) },
  outputGainDb = outputGainDb,
  compressor = compressor?.let {
    AudioEffectCompressorModel(it.thresholdDb, it.ratio, it.attackMs, it.releaseMs, it.makeupDb, it.kneeDb)
  },
  gate = gate?.let {
    AudioEffectGateModel(it.thresholdDb, it.rangeDb, it.attackMs, it.releaseMs, it.holdMs)
  },
  limiterCeilingDb = limiterCeilingDb,
  reverb = reverb?.let {
    AudioEffectReverbModel(it.roomSize, it.damping, it.wet, it.preDelayMs, it.stereoSpread)
  },
  echo = echo?.let { AudioEffectEchoModel(it.delayMs, it.feedback, it.wet) },
  chorus = chorus?.let { AudioEffectChorusModel(it.delayMs, it.depthMs, it.rateHz, it.wet) },
  stereoWidth = stereoWidth,
  drive = drive,
  bitDepth = bitDepth,
  ringModHz = ringModHz,
  ringModDepth = ringModDepth,
  tremoloHz = tremoloHz,
  tremoloDepth = tremoloDepth,
  vibratoHz = vibratoHz,
  vibratoDepthCents = vibratoDepthCents,
  whisperAmount = whisperAmount,
  noiseReduction = noiseReduction,
  voicePreservation = voicePreservation,
  hissDb = hissDb
)

fun AudioEffectParametersModel.toParameters(): AudioEffectParameters = AudioEffectParameters(
  presetId = presetId,
  category = if (category == AudioEffectCategory.CHARACTER.name) {
    AudioEffectCategory.CHARACTER
  } else {
    AudioEffectCategory.FILTERS
  },
  pitchSemitones = pitchSemitones,
  formantRatio = formantRatio,
  highPassHz = highPassHz,
  lowPassHz = lowPassHz,
  eqBands = eqBands.map {
    AudioEffectEqBand(
      type = runCatching { EqBandType.valueOf(it.type) }.getOrDefault(EqBandType.PEAKING),
      frequencyHz = it.frequencyHz,
      gainDb = it.gainDb,
      q = it.q
    )
  },
  outputGainDb = outputGainDb,
  compressor = compressor?.let {
    CompressorSpec(it.thresholdDb, it.ratio, it.attackMs, it.releaseMs, it.makeupDb, it.kneeDb)
  },
  gate = gate?.let { GateSpec(it.thresholdDb, it.rangeDb, it.attackMs, it.releaseMs, it.holdMs) },
  limiterCeilingDb = limiterCeilingDb,
  reverb = reverb?.let {
    ReverbSpec(it.roomSize, it.damping, it.wet, it.preDelayMs, it.stereoSpread)
  },
  echo = echo?.let { EchoSpec(it.delayMs, it.feedback, it.wet) },
  chorus = chorus?.let { ChorusSpec(it.delayMs, it.depthMs, it.rateHz, it.wet) },
  stereoWidth = stereoWidth,
  drive = drive,
  bitDepth = bitDepth,
  ringModHz = ringModHz,
  ringModDepth = ringModDepth,
  tremoloHz = tremoloHz,
  tremoloDepth = tremoloDepth,
  vibratoHz = vibratoHz,
  vibratoDepthCents = vibratoDepthCents,
  whisperAmount = whisperAmount,
  noiseReduction = noiseReduction,
  voicePreservation = voicePreservation,
  hissDb = hissDb
)
