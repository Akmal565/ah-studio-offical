package com.example.engine.export

/**
 * Verification-only stand-in for the `AudioTrackDescriptor` value class (which lives in
 * `AudioMixMath.kt` together with the timeline-mix arithmetic). Only the fields the streaming
 * effect renderer reads are declared, with the same types and defaults, so
 * [EffectChainStream] compiles and runs unmodified against the real production code.
 *
 * This file is under toolchain/ and is never compiled into the app.
 */
data class AudioTrackDescriptor(
  val uri: String,
  val title: String,
  val timelineStartMs: Long,
  val durationMs: Long,
  val sourceStartMs: Long,
  val sourceEndMs: Long,
  val speed: Float,
  val volume: Float,
  val gainDb: Float,
  val fadeInMs: Long,
  val fadeOutMs: Long,
  val isMuted: Boolean,
  val isReversed: Boolean = false,
  val audioEffects: EffectsShape = EffectsShape(),
  val keyframes: List<Any> = emptyList(),
  val audioEffectTool: Any? = null
)

/**
 * Shape-only stand-in for the domain `AudioEffectsSettings` (the legacy per-clip DSP state). Only
 * [hasActiveEffects] is read by the code under test ([AudioMixPlan.isStreamable]); the field set is
 * irrelevant to the streaming decision, so nothing is invented beyond that predicate.
 */
data class EffectsShape(
  val noiseReductionDb: Float = 0f,
  val voiceEffectActive: Boolean = false,
  val pitchShiftSemitones: Float = 0f,
  val normalizeVolume: Boolean = false
) {
  fun hasActiveEffects(): Boolean =
    noiseReductionDb > 0f || voiceEffectActive || pitchShiftSemitones != 0f || normalizeVolume
}
