package com.example.domain.model

/**
 * AUDIO EFFECTS — persisted, non-destructive Audio Effects state of one clip.
 * ==========================================================================
 *
 * This is the editor-side twin of `com.ahstudio.audio.master.effects.AudioEffectParameters`.
 * It exists because the domain model must survive the project's Moshi serialization (plain data
 * classes, only primitives / lists / enums — no sealed classes, no `List<Float>` on the DSP side),
 * while the DSP package is `android`-free and is compiled by the JVM verification harness.
 *
 * The mapping is 1:1 and total: [toParameters] / [AudioEffectsEngineState.fromParameters]. There is
 * no third representation and no per-preset special case — which is what keeps preview and export
 * on the same signal path.
 *
 * A clip with `presetId == null` has never been touched by the Audio Effects tool and behaves
 * exactly as before this tool existed.
 */
data class AudioEffectsToolState(
  /** Preset id from the catalogue (`af_*` / `cv_*`); null = no Audio Effects tool state. */
  val presetId: String? = null,
  /** Snapshot of the preset's parameters, so a reopened project keeps its exact processing. */
  val parameters: AudioEffectParametersModel? = null,
  /** The catalogue preset is switched off for this clip; the parameters are kept. */
  val isEnabled: Boolean = true
) {
  val isActive: Boolean get() = presetId != null && isEnabled && parameters != null
}

/**
 * Serializable mirror of `AudioEffectParameters`. Only primitives, strings and lists so that
 * Moshi's reflective adapter can round-trip it without custom adapters or a schema migration.
 */
data class AudioEffectParametersModel(
  val presetId: String = "",
  val category: String = "FILTERS",
  val pitchSemitones: Float = 0f,
  val formantRatio: Float = 1f,
  val highPassHz: Float = 0f,
  val lowPassHz: Float = 0f,
  val eqBands: List<AudioEffectEqBandModel> = emptyList(),
  val outputGainDb: Float = 0f,
  val compressor: AudioEffectCompressorModel? = null,
  val gate: AudioEffectGateModel? = null,
  val limiterCeilingDb: Float = -0.8f,
  val reverb: AudioEffectReverbModel? = null,
  val echo: AudioEffectEchoModel? = null,
  val chorus: AudioEffectChorusModel? = null,
  val stereoWidth: Float = 1f,
  val drive: Float = 1f,
  val bitDepth: Int = 0,
  val ringModHz: Float = 0f,
  val ringModDepth: Float = 0f,
  val tremoloHz: Float = 0f,
  val tremoloDepth: Float = 0f,
  val vibratoHz: Float = 0f,
  val vibratoDepthCents: Float = 0f,
  val whisperAmount: Float = 0f,
  val noiseReduction: Float = 0f,
  val voicePreservation: Float = 0f,
  val hissDb: Float = 0f
)

data class AudioEffectEqBandModel(
  val type: String = "PEAKING",
  val frequencyHz: Float = 1000f,
  val gainDb: Float = 0f,
  val q: Float = 0.7071f
)

data class AudioEffectCompressorModel(
  val thresholdDb: Float = -18f,
  val ratio: Float = 3f,
  val attackMs: Float = 8f,
  val releaseMs: Float = 120f,
  val makeupDb: Float = 0f,
  val kneeDb: Float = 6f
)

data class AudioEffectGateModel(
  val thresholdDb: Float = -50f,
  val rangeDb: Float = -60f,
  val attackMs: Float = 3f,
  val releaseMs: Float = 90f,
  val holdMs: Float = 60f
)

data class AudioEffectReverbModel(
  val roomSize: Float = 0.5f,
  val damping: Float = 0.5f,
  val wet: Float = 0.3f,
  val preDelayMs: Float = 20f,
  val stereoSpread: Float = 0.5f
)

data class AudioEffectEchoModel(
  val delayMs: Float = 300f,
  val feedback: Float = 0.35f,
  val wet: Float = 0.35f
)

data class AudioEffectChorusModel(
  val delayMs: Float = 14f,
  val depthMs: Float = 3f,
  val rateHz: Float = 0.9f,
  val wet: Float = 0.3f
)
