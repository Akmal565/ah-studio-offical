package com.ahstudio.audio.master.effects

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * AUDIO EFFECTS — preset model of the editor's Audio Effects tool.
 * ==============================================================
 *
 * A preset is *only* a parameter set. Every parameter maps onto a real DSP stage in
 * [AudioEffectChain]; nothing here is decorative, and no two presets share a parameter
 * fingerprint (asserted by `AudioEffectCatalogTest`).
 *
 * The same [AudioEffectParameters] instance drives:
 *  - the live preview, through the real-time Media3 audio processor
 *    (`com.example.engine.audio.effects.AudioEffectsAudioProcessor`), and
 *  - the export / offline render, through [AudioEffectChainRunner]
 * so preview and export cannot drift apart: there is exactly one parameter source and one chain.
 *
 * No `android.*` import anywhere in this file: it is compiled and executed by the repository's
 * plain-JVM verification harness (`toolchain/verify/run_audio_effects_tests.sh`).
 */
enum class AudioEffectCategory(val displayName: String) {
  FILTERS("Audio Filters"),
  CHARACTER("Character Voice")
}

/** One peaking / shelving / cutting band of the preset's equalizer (a real biquad). */
data class AudioEffectEqBand(
  val type: EqBandType,
  val frequencyHz: Float,
  val gainDb: Float = 0f,
  val q: Float = 0.7071f
) {
  fun describe(): String = "${type.name}@${frequencyHz.roundToInt()}Hz/${"%.1f".format(gainDb)}dB/q${"%.2f".format(q)}"
}

enum class EqBandType { PEAKING, LOW_SHELF, HIGH_SHELF, LOW_PASS, HIGH_PASS, NOTCH }

data class CompressorSpec(
  val thresholdDb: Float = -18f,
  val ratio: Float = 3f,
  val attackMs: Float = 8f,
  val releaseMs: Float = 120f,
  val makeupDb: Float = 0f,
  val kneeDb: Float = 6f
)

data class GateSpec(
  val thresholdDb: Float = -50f,
  val rangeDb: Float = -60f,
  val attackMs: Float = 3f,
  val releaseMs: Float = 90f,
  val holdMs: Float = 60f
)

/** Freeverb-style room: [roomSize] 0..1, [damping] 0..1, [wet] dry/wet mix 0..1. */
data class ReverbSpec(
  val roomSize: Float = 0.5f,
  val damping: Float = 0.5f,
  val wet: Float = 0.3f,
  val preDelayMs: Float = 20f,
  val stereoSpread: Float = 0.5f
)

/** Feedback echo (delay line). */
data class EchoSpec(
  val delayMs: Float = 300f,
  val feedback: Float = 0.35f,
  val wet: Float = 0.35f
)

/** Short modulated delay used for chorus / doubling. */
data class ChorusSpec(
  val delayMs: Float = 14f,
  val depthMs: Float = 3f,
  val rateHz: Float = 0.9f,
  val wet: Float = 0.3f
)

/**
 * The complete, editable configuration of one Audio Effects preset on one clip.
 *
 * Default values are the *neutral* ones: pitch 0, formant 1, no filter gain, no dynamics movement,
 * no space, no colour. Bypassing/removing the effect resolves to this neutral configuration.
 */
data class AudioEffectParameters(
  val presetId: String = "",
  val category: AudioEffectCategory = AudioEffectCategory.FILTERS,
  // --- pitch & formant: two independent stages (never "speed") ---
  val pitchSemitones: Float = 0f,
  /** Spectral-envelope multiplier: 1 = unchanged, >1 shorter/higher vocal tract, <1 longer/lower. */
  val formantRatio: Float = 1f,
  // --- tonal shaping: real biquad sections ---
  val highPassHz: Float = 0f,
  val lowPassHz: Float = 0f,
  val eqBands: List<AudioEffectEqBand> = emptyList(),
  /** Static output trim, applied after the EQ (dB). */
  val outputGainDb: Float = 0f,
  // --- dynamics ---
  val compressor: CompressorSpec? = null,
  val gate: GateSpec? = null,
  val limiterCeilingDb: Float = -0.8f,
  // --- space ---
  val reverb: ReverbSpec? = null,
  val echo: EchoSpec? = null,
  val chorus: ChorusSpec? = null,
  val stereoWidth: Float = 1f,
  // --- colour / voice character ---
  /** tanh saturation drive; 1 = unity (never applied), >1 adds harmonics. */
  val drive: Float = 1f,
  /** 0 = off, otherwise the bit depth the signal is quantised to (8/10/12). */
  val bitDepth: Int = 0,
  val ringModHz: Float = 0f,
  val ringModDepth: Float = 0f,
  val tremoloHz: Float = 0f,
  val tremoloDepth: Float = 0f,
  val vibratoHz: Float = 0f,
  val vibratoDepthCents: Float = 0f,
  /** 0 = off, 1 = fully whispered (phase randomised, magnitude envelope kept). */
  val whisperAmount: Float = 0f,
  /** Adaptive spectral noise reduction strength, 0 = off, 1 = maximum. */
  val noiseReduction: Float = 0f,
  /**
   * How strongly tonal content (harmonics, sustained notes, music) is protected from the noise
   * reducer. 0 lets the reducer work on everything; 1 protects anything that stands above its local
   * spectral envelope, so a voice keeps its body and only the noise floor is removed.
   */
  val voicePreservation: Float = 0f,
  /** Audible noise bed added at this level (dBFS, <= 0) — the AM hiss of “Vintage Radio”. */
  val hissDb: Float = 0f
) {
  /** True when this preset moves any stage at all. */
  val isActive: Boolean
    get() = presetId.isNotEmpty() && this != NEUTRAL

  /** Stable, complete signature of the processing configuration (tests, caches, diagnostics). */
  fun fingerprint(): String = buildString {
    append(presetId).append('|').append(category.name)
    append("|p=").append(fmt(pitchSemitones)).append("|f=").append(fmt(formantRatio))
    append("|hp=").append(fmt(highPassHz)).append("|lp=").append(fmt(lowPassHz))
    append("|g=").append(fmt(outputGainDb))
    eqBands.forEach { append("|eq:").append(it.describe()) }
    compressor?.let { append("|cmp:").append(fmt(it.thresholdDb)).append(',').append(fmt(it.ratio))
      .append(',').append(fmt(it.attackMs)).append(',').append(fmt(it.releaseMs))
      .append(',').append(fmt(it.makeupDb)).append(',').append(fmt(it.kneeDb)) }
    gate?.let { append("|gate:").append(fmt(it.thresholdDb)).append(',').append(fmt(it.rangeDb))
      .append(',').append(fmt(it.attackMs)).append(',').append(fmt(it.releaseMs)).append(',').append(fmt(it.holdMs)) }
    append("|lim=").append(fmt(limiterCeilingDb))
    reverb?.let { append("|rev:").append(fmt(it.roomSize)).append(',').append(fmt(it.damping))
      .append(',').append(fmt(it.wet)).append(',').append(fmt(it.preDelayMs)).append(',').append(fmt(it.stereoSpread)) }
    echo?.let { append("|echo:").append(fmt(it.delayMs)).append(',').append(fmt(it.feedback)).append(',').append(fmt(it.wet)) }
    chorus?.let { append("|cho:").append(fmt(it.delayMs)).append(',').append(fmt(it.depthMs))
      .append(',').append(fmt(it.rateHz)).append(',').append(fmt(it.wet)) }
    append("|w=").append(fmt(stereoWidth))
    append("|drv=").append(fmt(drive)).append("|bits=").append(bitDepth)
    append("|rm=").append(fmt(ringModHz)).append(',').append(fmt(ringModDepth))
    append("|tr=").append(fmt(tremoloHz)).append(',').append(fmt(tremoloDepth))
    append("|vi=").append(fmt(vibratoHz)).append(',').append(fmt(vibratoDepthCents))
    append("|wh=").append(fmt(whisperAmount)).append("|nr=").append(fmt(noiseReduction))
    append("|vp=").append(fmt(voicePreservation))
    append("|hiss=").append(fmt(hissDb))
  }

  private fun fmt(v: Float): String = String.format(java.util.Locale.US, "%.3f", v)

  companion object {
    /** Bypass configuration: no stage does anything. */
    val NEUTRAL = AudioEffectParameters()

    /** Parameter clamping — the engine never receives values outside the DSP's valid domain. */
    fun sanitize(input: AudioEffectParameters): AudioEffectParameters = input.copy(
      pitchSemitones = input.pitchSemitones.bounded(-24f, 24f, NEUTRAL.pitchSemitones),
      formantRatio = input.formantRatio.bounded(0.5f, 2.0f, NEUTRAL.formantRatio),
      highPassHz = input.highPassHz.bounded(0f, 8000f, NEUTRAL.highPassHz),
      lowPassHz = input.lowPassHz.bounded(0f, 22000f, NEUTRAL.lowPassHz),
      outputGainDb = input.outputGainDb.bounded(-24f, 24f, NEUTRAL.outputGainDb),
      eqBands = input.eqBands.take(16).map {
        it.copy(
          frequencyHz = it.frequencyHz.bounded(20f, 20000f, 1000f),
          gainDb = it.gainDb.bounded(-24f, 24f, 0f),
          q = it.q.bounded(0.1f, 10f, 0.7071f)
        )
      },
      limiterCeilingDb = input.limiterCeilingDb.bounded(-12f, 0f, NEUTRAL.limiterCeilingDb),
      compressor = input.compressor?.let {
        it.copy(
          thresholdDb = it.thresholdDb.bounded(-96f, 0f, -18f),
          ratio = it.ratio.bounded(1f, 30f, 3f),
          attackMs = it.attackMs.bounded(0.05f, 1000f, 8f),
          releaseMs = it.releaseMs.bounded(0.5f, 5000f, 120f),
          makeupDb = it.makeupDb.bounded(-24f, 24f, 0f),
          kneeDb = it.kneeDb.bounded(0f, 48f, 6f)
        )
      },
      gate = input.gate?.let {
        it.copy(
          thresholdDb = it.thresholdDb.bounded(-96f, 0f, -50f),
          rangeDb = it.rangeDb.bounded(-96f, 0f, -60f),
          attackMs = it.attackMs.bounded(0.05f, 1000f, 3f),
          releaseMs = it.releaseMs.bounded(0.5f, 5000f, 90f),
          holdMs = it.holdMs.bounded(0f, 5000f, 60f)
        )
      },
      echo = input.echo?.let {
        it.copy(delayMs = it.delayMs.bounded(1f, 2000f, 300f), feedback = it.feedback.bounded(0f, 0.92f, 0.35f),
          wet = it.wet.bounded(0f, 1f, 0.35f))
      },
      reverb = input.reverb?.let {
        it.copy(roomSize = it.roomSize.bounded(0f, 1f, 0.5f), damping = it.damping.bounded(0f, 1f, 0.5f),
          wet = it.wet.bounded(0f, 1f, 0.3f), preDelayMs = it.preDelayMs.bounded(0f, 250f, 20f),
          stereoSpread = it.stereoSpread.bounded(0f, 1f, 0.5f))
      },
      chorus = input.chorus?.let {
        it.copy(delayMs = it.delayMs.bounded(1f, 100f, 14f), depthMs = it.depthMs.bounded(0f, 30f, 3f),
          rateHz = it.rateHz.bounded(0f, 20f, 0.9f), wet = it.wet.bounded(0f, 1f, 0.3f))
      },
      stereoWidth = input.stereoWidth.bounded(0f, 2f, NEUTRAL.stereoWidth),
      drive = input.drive.bounded(1f, 8f, NEUTRAL.drive),
      bitDepth = if (input.bitDepth == 0) 0 else input.bitDepth.coerceIn(4, 16),
      ringModHz = input.ringModHz.bounded(0f, 2000f, NEUTRAL.ringModHz),
      ringModDepth = input.ringModDepth.bounded(0f, 1f, NEUTRAL.ringModDepth),
      tremoloHz = input.tremoloHz.bounded(0f, 20f, NEUTRAL.tremoloHz),
      tremoloDepth = input.tremoloDepth.bounded(0f, 1f, NEUTRAL.tremoloDepth),
      vibratoHz = input.vibratoHz.bounded(0f, 20f, NEUTRAL.vibratoHz),
      vibratoDepthCents = input.vibratoDepthCents.bounded(0f, 200f, NEUTRAL.vibratoDepthCents),
      whisperAmount = input.whisperAmount.bounded(0f, 1f, NEUTRAL.whisperAmount),
      noiseReduction = input.noiseReduction.bounded(0f, 1f, NEUTRAL.noiseReduction),
      voicePreservation = input.voicePreservation.bounded(0f, 1f, NEUTRAL.voicePreservation),
      hissDb = input.hissDb.bounded(-96f, 0f, NEUTRAL.hissDb)
    )

    private fun Float.bounded(low: Float, high: Float, default: Float): Float =
      if (isNaN()) default else coerceIn(low, high)
  }
}

/** One catalogue entry: the id, the label the card shows, and the real processing it applies. */
data class AudioEffectPreset(
  val id: String,
  val name: String,
  val category: AudioEffectCategory,
  val parameters: AudioEffectParameters
) {
  /**
   * True when this preset performs a genuine voice transformation: a pitch shift, a formant shift,
   * or a deliberate modulation of the voice (ring, tremolo, vibrato, whisper, doubling).
   */
  val isVoiceTransform: Boolean
    get() = abs(parameters.pitchSemitones) > 0.01f ||
      abs(parameters.formantRatio - 1f) > 0.01f ||
      parameters.ringModDepth > 0.05f ||
      parameters.vibratoDepthCents > 10f ||
      parameters.tremoloDepth > 0.05f ||
      parameters.whisperAmount > 0.1f ||
      parameters.chorus != null
}

/**
 * The 40 presets of the Audio Effects tool: exactly 20 Audio Filters and exactly 20 Character
 * Voices. Order is the display order of the 4-column grid.
 */
object AudioEffectCatalog {

  /** Audio Filters — EQ, dynamics, space and cleanup. No pitch/formant transformation. */
  val FILTERS: List<AudioEffectPreset> = listOf(
    filter(
      "af_studio_clean", "Studio Clean",
      AudioEffectParameters(
        highPassHz = 40f,
        eqBands = listOf(
          AudioEffectEqBand(EqBandType.PEAKING, 300f, -1.2f, 0.9f),
          AudioEffectEqBand(EqBandType.PEAKING, 3000f, 1.2f, 1.0f),
          AudioEffectEqBand(EqBandType.HIGH_SHELF, 12000f, 0.8f)
        ),
        compressor = CompressorSpec(thresholdDb = -20f, ratio = 2.6f, attackMs = 12f, releaseMs = 160f, makeupDb = 2.5f),
        limiterCeilingDb = -1.0f
      )
    ),
    filter(
      "af_vocal_clarity", "Vocal Clarity",
      AudioEffectParameters(
        highPassHz = 95f,
        eqBands = listOf(
          AudioEffectEqBand(EqBandType.PEAKING, 250f, -3.0f, 1.1f),
          AudioEffectEqBand(EqBandType.PEAKING, 3200f, 3.2f, 1.2f),
          AudioEffectEqBand(EqBandType.PEAKING, 7200f, -2.0f, 2.0f),
          AudioEffectEqBand(EqBandType.HIGH_SHELF, 9500f, 1.6f)
        ),
        compressor = CompressorSpec(thresholdDb = -22f, ratio = 3.2f, attackMs = 6f, releaseMs = 110f, makeupDb = 3f),
        limiterCeilingDb = -1.0f
      )
    ),
    filter(
      "af_podcast_pro", "Podcast Pro",
      AudioEffectParameters(
        highPassHz = 80f,
        eqBands = listOf(
          AudioEffectEqBand(EqBandType.LOW_SHELF, 120f, -2.0f),
          AudioEffectEqBand(EqBandType.PEAKING, 2400f, 2.2f, 1.0f),
          AudioEffectEqBand(EqBandType.PEAKING, 5200f, 2.0f, 1.4f),
          AudioEffectEqBand(EqBandType.PEAKING, 6800f, -2.5f, 2.4f)
        ),
        compressor = CompressorSpec(thresholdDb = -24f, ratio = 4f, attackMs = 5f, releaseMs = 90f, makeupDb = 5f),
        gate = GateSpec(thresholdDb = -55f, rangeDb = -45f, attackMs = 2f, releaseMs = 120f, holdMs = 90f),
        limiterCeilingDb = -1.0f
      )
    ),
    filter(
      "af_bass_boost", "Bass Boost",
      AudioEffectParameters(
        highPassHz = 25f,
        eqBands = listOf(
          AudioEffectEqBand(EqBandType.LOW_SHELF, 100f, 6.0f),
          AudioEffectEqBand(EqBandType.PEAKING, 250f, 2.0f, 0.9f)
        ),
        compressor = CompressorSpec(thresholdDb = -16f, ratio = 2.2f, attackMs = 18f, releaseMs = 220f, makeupDb = 0.5f),
        limiterCeilingDb = -1.2f
      )
    ),
    filter(
      "af_deep_bass", "Deep Bass",
      AudioEffectParameters(
        highPassHz = 20f,
        eqBands = listOf(
          AudioEffectEqBand(EqBandType.PEAKING, 45f, 4.0f, 1.1f),
          AudioEffectEqBand(EqBandType.LOW_SHELF, 80f, 8.5f),
          AudioEffectEqBand(EqBandType.PEAKING, 800f, -2.0f, 0.8f)
        ),
        compressor = CompressorSpec(thresholdDb = -18f, ratio = 3.0f, attackMs = 25f, releaseMs = 260f, makeupDb = 1.5f),
        limiterCeilingDb = -1.5f
      )
    ),
    filter(
      "af_treble_boost", "Treble Boost",
      AudioEffectParameters(
        highPassHz = 60f,
        eqBands = listOf(
          AudioEffectEqBand(EqBandType.HIGH_SHELF, 6000f, 6.5f),
          AudioEffectEqBand(EqBandType.PEAKING, 15000f, 2.0f, 0.9f)
        ),
        compressor = CompressorSpec(thresholdDb = -20f, ratio = 2.0f, attackMs = 8f, releaseMs = 100f, makeupDb = 1f),
        limiterCeilingDb = -1.2f
      )
    ),
    filter(
      "af_warm_tone", "Warm Tone",
      AudioEffectParameters(
        highPassHz = 45f,
        eqBands = listOf(
          AudioEffectEqBand(EqBandType.LOW_SHELF, 200f, 3.2f),
          AudioEffectEqBand(EqBandType.PEAKING, 3000f, -1.5f, 1.0f),
          AudioEffectEqBand(EqBandType.HIGH_SHELF, 8000f, -2.8f)
        ),
        compressor = CompressorSpec(thresholdDb = -20f, ratio = 2.0f, attackMs = 15f, releaseMs = 180f, makeupDb = 2f),
        drive = 1.6f,
        limiterCeilingDb = -1.0f
      )
    ),
    filter(
      "af_bright_voice", "Bright Voice",
      AudioEffectParameters(
        highPassHz = 105f,
        eqBands = listOf(
          AudioEffectEqBand(EqBandType.PEAKING, 350f, -2.2f, 1.0f),
          AudioEffectEqBand(EqBandType.PEAKING, 4200f, 3.6f, 1.1f),
          AudioEffectEqBand(EqBandType.HIGH_SHELF, 10500f, 2.8f)
        ),
        compressor = CompressorSpec(thresholdDb = -21f, ratio = 3.0f, attackMs = 6f, releaseMs = 90f, makeupDb = 2.5f),
        limiterCeilingDb = -1.0f
      )
    ),
    filter(
      "af_soft_voice", "Soft Voice",
      AudioEffectParameters(
        highPassHz = 70f,
        eqBands = listOf(
          AudioEffectEqBand(EqBandType.LOW_SHELF, 200f, 1.8f),
          AudioEffectEqBand(EqBandType.PEAKING, 2500f, -3.0f, 0.9f),
          AudioEffectEqBand(EqBandType.HIGH_SHELF, 7000f, -1.5f)
        ),
        compressor = CompressorSpec(thresholdDb = -26f, ratio = 4.5f, attackMs = 18f, releaseMs = 240f, makeupDb = 4f),
        reverb = ReverbSpec(roomSize = 0.35f, damping = 0.6f, wet = 0.14f, preDelayMs = 12f),
        limiterCeilingDb = -1.2f
      )
    ),
    filter(
      "af_radio_voice", "Radio Voice",
      AudioEffectParameters(
        highPassHz = 300f,
        lowPassHz = 3400f,
        eqBands = listOf(
          AudioEffectEqBand(EqBandType.PEAKING, 1200f, 4.0f, 1.0f),
          AudioEffectEqBand(EqBandType.PEAKING, 2600f, 2.0f, 1.2f)
        ),
        compressor = CompressorSpec(thresholdDb = -26f, ratio = 6f, attackMs = 4f, releaseMs = 80f, makeupDb = 6f),
        drive = 1.8f,
        limiterCeilingDb = -0.8f
      )
    ),
    filter(
      "af_telephone", "Telephone",
      AudioEffectParameters(
        highPassHz = 420f,
        lowPassHz = 3000f,
        eqBands = listOf(
          AudioEffectEqBand(EqBandType.PEAKING, 1000f, 3.0f, 0.9f),
          AudioEffectEqBand(EqBandType.PEAKING, 2000f, -1.5f, 1.6f)
        ),
        compressor = CompressorSpec(thresholdDb = -24f, ratio = 5f, attackMs = 3f, releaseMs = 70f, makeupDb = 5f),
        drive = 1.5f,
        bitDepth = 12,
        limiterCeilingDb = -1.0f
      )
    ),
    filter(
      "af_vintage_radio", "Vintage Radio",
      AudioEffectParameters(
        highPassHz = 500f,
        lowPassHz = 2500f,
        eqBands = listOf(AudioEffectEqBand(EqBandType.PEAKING, 1400f, 3.5f, 0.8f)),
        compressor = CompressorSpec(thresholdDb = -28f, ratio = 6.5f, attackMs = 3f, releaseMs = 60f, makeupDb = 7f),
        drive = 2.6f,
        bitDepth = 10,
        vibratoHz = 3.2f,
        vibratoDepthCents = 6f,
        hissDb = -38f,
        limiterCeilingDb = -1.0f
      )
    ),
    filter(
      "af_cinematic", "Cinematic Audio",
      AudioEffectParameters(
        highPassHz = 30f,
        eqBands = listOf(
          AudioEffectEqBand(EqBandType.LOW_SHELF, 60f, 4.0f),
          AudioEffectEqBand(EqBandType.PEAKING, 400f, -2.0f, 0.9f),
          AudioEffectEqBand(EqBandType.PEAKING, 5000f, 2.2f, 1.1f)
        ),
        compressor = CompressorSpec(thresholdDb = -22f, ratio = 3.0f, attackMs = 20f, releaseMs = 300f, makeupDb = 3f),
        reverb = ReverbSpec(roomSize = 0.78f, damping = 0.42f, wet = 0.24f, preDelayMs = 38f, stereoSpread = 0.7f),
        stereoWidth = 1.35f,
        limiterCeilingDb = -1.0f
      )
    ),
    filter(
      "af_concert_hall", "Concert Hall",
      AudioEffectParameters(
        eqBands = listOf(AudioEffectEqBand(EqBandType.LOW_SHELF, 120f, 1.5f)),
        reverb = ReverbSpec(roomSize = 0.92f, damping = 0.3f, wet = 0.45f, preDelayMs = 48f, stereoSpread = 0.8f),
        stereoWidth = 1.4f,
        limiterCeilingDb = -1.2f
      )
    ),
    filter(
      "af_small_room", "Small Room",
      AudioEffectParameters(
        reverb = ReverbSpec(roomSize = 0.34f, damping = 0.62f, wet = 0.28f, preDelayMs = 8f, stereoSpread = 0.35f),
        eqBands = listOf(AudioEffectEqBand(EqBandType.PEAKING, 1800f, 1.0f, 1.0f)),
        limiterCeilingDb = -1.2f
      )
    ),
    filter(
      "af_large_hall", "Large Hall",
      AudioEffectParameters(
        eqBands = listOf(AudioEffectEqBand(EqBandType.LOW_SHELF, 150f, 1.0f)),
        reverb = ReverbSpec(roomSize = 0.86f, damping = 0.46f, wet = 0.4f, preDelayMs = 30f, stereoSpread = 0.65f),
        stereoWidth = 1.25f,
        limiterCeilingDb = -1.2f
      )
    ),
    filter(
      "af_echo_space", "Echo Space",
      AudioEffectParameters(
        echo = EchoSpec(delayMs = 320f, feedback = 0.45f, wet = 0.4f),
        reverb = ReverbSpec(roomSize = 0.5f, damping = 0.5f, wet = 0.15f, preDelayMs = 18f),
        eqBands = listOf(AudioEffectEqBand(EqBandType.HIGH_SHELF, 9000f, -1.5f)),
        limiterCeilingDb = -1.2f
      )
    ),
    filter(
      "af_reverb_studio", "Reverb Studio",
      AudioEffectParameters(
        eqBands = listOf(
          AudioEffectEqBand(EqBandType.HIGH_SHELF, 8500f, 1.5f),
          AudioEffectEqBand(EqBandType.PEAKING, 500f, -1.2f, 1.0f)
        ),
        compressor = CompressorSpec(thresholdDb = -20f, ratio = 2.4f, attackMs = 10f, releaseMs = 140f, makeupDb = 1.5f),
        reverb = ReverbSpec(roomSize = 0.62f, damping = 0.24f, wet = 0.36f, preDelayMs = 22f, stereoSpread = 0.55f),
        limiterCeilingDb = -1.0f
      )
    ),
    filter(
      "af_noise_reduction", "Noise Reduction",
      AudioEffectParameters(
        highPassHz = 65f,
        noiseReduction = 0.75f,
        voicePreservation = 0.85f,
        gate = GateSpec(thresholdDb = -48f, rangeDb = -30f, attackMs = 2f, releaseMs = 140f, holdMs = 120f),
        eqBands = listOf(AudioEffectEqBand(EqBandType.PEAKING, 5200f, 1.5f, 1.2f)),
        compressor = CompressorSpec(thresholdDb = -22f, ratio = 2.8f, attackMs = 8f, releaseMs = 120f, makeupDb = 2f),
        limiterCeilingDb = -1.2f
      )
    ),
    filter(
      "af_voice_enhance", "Voice Enhance",
      AudioEffectParameters(
        highPassHz = 100f,
        eqBands = listOf(
          AudioEffectEqBand(EqBandType.PEAKING, 400f, -3.0f, 1.0f),
          AudioEffectEqBand(EqBandType.PEAKING, 3000f, 4.0f, 1.1f),
          AudioEffectEqBand(EqBandType.PEAKING, 6000f, 2.0f, 1.4f),
          AudioEffectEqBand(EqBandType.PEAKING, 7500f, -3.0f, 2.6f),
          AudioEffectEqBand(EqBandType.HIGH_SHELF, 11000f, 1.5f)
        ),
        compressor = CompressorSpec(thresholdDb = -22f, ratio = 4.0f, attackMs = 5f, releaseMs = 100f, makeupDb = 4f),
        limiterCeilingDb = -1.0f
      )
    )
  )

  /** Character Voices — pitch and formant stages plus timbre, modulation and space. */
  val CHARACTERS: List<AudioEffectPreset> = listOf(
    character(
      "cv_male_voice", "Male Voice",
      AudioEffectParameters(
        pitchSemitones = -3.0f,
        formantRatio = 0.88f,
        eqBands = listOf(
          AudioEffectEqBand(EqBandType.LOW_SHELF, 150f, 2.2f),
          AudioEffectEqBand(EqBandType.PEAKING, 3000f, 1.2f, 1.0f)
        ),
        compressor = CompressorSpec(thresholdDb = -20f, ratio = 3.0f, attackMs = 8f, releaseMs = 120f, makeupDb = 2f),
        limiterCeilingDb = -1.0f
      )
    ),
    character(
      "cv_female_voice", "Female Voice",
      AudioEffectParameters(
        pitchSemitones = 3.2f,
        formantRatio = 1.14f,
        highPassHz = 120f,
        eqBands = listOf(
          AudioEffectEqBand(EqBandType.PEAKING, 320f, -2.0f, 1.0f),
          AudioEffectEqBand(EqBandType.HIGH_SHELF, 8000f, 2.2f)
        ),
        compressor = CompressorSpec(thresholdDb = -21f, ratio = 2.8f, attackMs = 7f, releaseMs = 110f, makeupDb = 1.8f),
        limiterCeilingDb = -1.0f
      )
    ),
    character(
      "cv_deep_male", "Deep Male",
      AudioEffectParameters(
        pitchSemitones = -5.0f,
        formantRatio = 0.8f,
        highPassHz = 35f,
        eqBands = listOf(
          AudioEffectEqBand(EqBandType.LOW_SHELF, 110f, 3.2f),
          AudioEffectEqBand(EqBandType.PEAKING, 2600f, -1.2f, 1.0f)
        ),
        compressor = CompressorSpec(thresholdDb = -22f, ratio = 3.4f, attackMs = 10f, releaseMs = 140f, makeupDb = 2.2f),
        limiterCeilingDb = -1.0f
      )
    ),
    character(
      "cv_deep_monster", "Deep Monster",
      AudioEffectParameters(
        pitchSemitones = -8.0f,
        formantRatio = 0.65f,
        highPassHz = 25f,
        eqBands = listOf(
          AudioEffectEqBand(EqBandType.PEAKING, 60f, 4.0f, 1.0f),
          AudioEffectEqBand(EqBandType.LOW_SHELF, 130f, 3.0f),
          AudioEffectEqBand(EqBandType.HIGH_SHELF, 6000f, -3.0f)
        ),
        compressor = CompressorSpec(thresholdDb = -24f, ratio = 4.0f, attackMs = 12f, releaseMs = 180f, makeupDb = 3f),
        drive = 1.9f,
        reverb = ReverbSpec(roomSize = 0.45f, damping = 0.6f, wet = 0.12f, preDelayMs = 16f),
        limiterCeilingDb = -1.2f
      )
    ),
    character(
      "cv_baby_voice", "Baby Voice",
      AudioEffectParameters(
        pitchSemitones = 6.0f,
        formantRatio = 1.35f,
        highPassHz = 180f,
        eqBands = listOf(
          AudioEffectEqBand(EqBandType.PEAKING, 900f, 2.0f, 1.0f),
          AudioEffectEqBand(EqBandType.HIGH_SHELF, 7500f, 3.0f)
        ),
        compressor = CompressorSpec(thresholdDb = -20f, ratio = 3.0f, attackMs = 5f, releaseMs = 80f, makeupDb = 1.5f),
        reverb = ReverbSpec(roomSize = 0.28f, damping = 0.5f, wet = 0.1f, preDelayMs = 8f),
        limiterCeilingDb = -1.0f
      )
    ),
    character(
      "cv_child_voice", "Child Voice",
      AudioEffectParameters(
        pitchSemitones = 4.5f,
        formantRatio = 1.25f,
        highPassHz = 150f,
        eqBands = listOf(
          AudioEffectEqBand(EqBandType.PEAKING, 2400f, 1.5f, 1.0f),
          AudioEffectEqBand(EqBandType.HIGH_SHELF, 9000f, 2.5f)
        ),
        compressor = CompressorSpec(thresholdDb = -21f, ratio = 2.6f, attackMs = 6f, releaseMs = 90f, makeupDb = 1.5f),
        limiterCeilingDb = -1.0f
      )
    ),
    character(
      "cv_teen_voice", "Teen Voice",
      AudioEffectParameters(
        pitchSemitones = 2.0f,
        formantRatio = 1.12f,
        highPassHz = 110f,
        eqBands = listOf(
          AudioEffectEqBand(EqBandType.PEAKING, 3500f, 2.0f, 1.1f),
          AudioEffectEqBand(EqBandType.PEAKING, 260f, -1.0f, 1.0f)
        ),
        compressor = CompressorSpec(thresholdDb = -20f, ratio = 2.8f, attackMs = 7f, releaseMs = 100f, makeupDb = 1.8f),
        limiterCeilingDb = -1.0f
      )
    ),
    character(
      "cv_elder_voice", "Elder Voice",
      AudioEffectParameters(
        pitchSemitones = -1.8f,
        formantRatio = 0.95f,
        highPassHz = 70f,
        eqBands = listOf(
          AudioEffectEqBand(EqBandType.PEAKING, 2000f, -2.2f, 1.0f),
          AudioEffectEqBand(EqBandType.PEAKING, 4800f, -1.5f, 1.2f)
        ),
        compressor = CompressorSpec(thresholdDb = -24f, ratio = 3.2f, attackMs = 14f, releaseMs = 160f, makeupDb = 2.4f),
        vibratoHz = 5.6f,
        vibratoDepthCents = 22f,
        reverb = ReverbSpec(roomSize = 0.3f, damping = 0.55f, wet = 0.12f, preDelayMs = 10f),
        limiterCeilingDb = -1.0f
      )
    ),
    character(
      "cv_robot_voice", "Robot Voice",
      AudioEffectParameters(
        ringModHz = 90f,
        ringModDepth = 0.55f,
        highPassHz = 220f,
        lowPassHz = 5200f,
        eqBands = listOf(AudioEffectEqBand(EqBandType.PEAKING, 1800f, 3.0f, 1.4f)),
        compressor = CompressorSpec(thresholdDb = -22f, ratio = 5.0f, attackMs = 3f, releaseMs = 60f, makeupDb = 4f),
        drive = 1.4f,
        limiterCeilingDb = -0.8f
      )
    ),
    character(
      "cv_ai_voice", "AI Voice",
      AudioEffectParameters(
        formantRatio = 1.06f,
        ringModHz = 220f,
        ringModDepth = 0.22f,
        chorus = ChorusSpec(delayMs = 12f, depthMs = 3.5f, rateHz = 1.6f, wet = 0.3f),
        highPassHz = 90f,
        eqBands = listOf(
          AudioEffectEqBand(EqBandType.PEAKING, 250f, -2.0f, 1.0f),
          AudioEffectEqBand(EqBandType.PEAKING, 5000f, 2.0f, 1.2f)
        ),
        compressor = CompressorSpec(thresholdDb = -20f, ratio = 4.0f, attackMs = 4f, releaseMs = 80f, makeupDb = 2.5f),
        limiterCeilingDb = -0.8f
      )
    ),
    character(
      "cv_alien_voice", "Alien Voice",
      AudioEffectParameters(
        pitchSemitones = 2.5f,
        formantRatio = 0.62f,
        ringModHz = 32f,
        ringModDepth = 0.32f,
        tremoloHz = 8.0f,
        tremoloDepth = 0.35f,
        highPassHz = 140f,
        eqBands = listOf(
          AudioEffectEqBand(EqBandType.PEAKING, 1200f, -2.5f, 1.0f),
          AudioEffectEqBand(EqBandType.HIGH_SHELF, 7000f, 3.0f)
        ),
        echo = EchoSpec(delayMs = 180f, feedback = 0.3f, wet = 0.24f),
        limiterCeilingDb = -1.0f
      )
    ),
    character(
      "cv_cartoon_voice", "Cartoon Voice",
      AudioEffectParameters(
        pitchSemitones = 5.0f,
        formantRatio = 1.3f,
        highPassHz = 160f,
        eqBands = listOf(
          AudioEffectEqBand(EqBandType.PEAKING, 1600f, 2.5f, 1.2f),
          AudioEffectEqBand(EqBandType.HIGH_SHELF, 8000f, 2.0f)
        ),
        compressor = CompressorSpec(thresholdDb = -22f, ratio = 4.0f, attackMs = 4f, releaseMs = 70f, makeupDb = 2.5f),
        drive = 1.4f,
        vibratoHz = 7.0f,
        vibratoDepthCents = 14f,
        reverb = ReverbSpec(roomSize = 0.3f, damping = 0.45f, wet = 0.1f, preDelayMs = 8f),
        limiterCeilingDb = -1.0f
      )
    ),
    character(
      "cv_chipmunk_voice", "Chipmunk Voice",
      AudioEffectParameters(
        pitchSemitones = 9.0f,
        formantRatio = 1.42f,
        highPassHz = 220f,
        eqBands = listOf(
          AudioEffectEqBand(EqBandType.PEAKING, 4000f, 2.0f, 1.2f),
          AudioEffectEqBand(EqBandType.HIGH_SHELF, 10000f, 2.5f)
        ),
        compressor = CompressorSpec(thresholdDb = -20f, ratio = 3.0f, attackMs = 4f, releaseMs = 70f, makeupDb = 1.5f),
        drive = 1.2f,
        limiterCeilingDb = -1.0f
      )
    ),
    character(
      "cv_giant_voice", "Giant Voice",
      AudioEffectParameters(
        pitchSemitones = -10.0f,
        formantRatio = 0.6f,
        highPassHz = 22f,
        eqBands = listOf(
          AudioEffectEqBand(EqBandType.PEAKING, 50f, 5.0f, 1.0f),
          AudioEffectEqBand(EqBandType.LOW_SHELF, 110f, 4.0f),
          AudioEffectEqBand(EqBandType.HIGH_SHELF, 5000f, -3.0f)
        ),
        compressor = CompressorSpec(thresholdDb = -26f, ratio = 4.5f, attackMs = 16f, releaseMs = 220f, makeupDb = 3.5f),
        drive = 1.7f,
        reverb = ReverbSpec(roomSize = 0.72f, damping = 0.5f, wet = 0.18f, preDelayMs = 34f),
        limiterCeilingDb = -1.2f
      )
    ),
    character(
      "cv_demon_voice", "Demon Voice",
      AudioEffectParameters(
        pitchSemitones = -7.0f,
        formantRatio = 0.7f,
        highPassHz = 30f,
        lowPassHz = 5000f,
        ringModHz = 28f,
        ringModDepth = 0.35f,
        eqBands = listOf(AudioEffectEqBand(EqBandType.PEAKING, 90f, 3.5f, 1.2f)),
        compressor = CompressorSpec(thresholdDb = -26f, ratio = 5.0f, attackMs = 12f, releaseMs = 180f, makeupDb = 4f),
        drive = 2.6f,
        reverb = ReverbSpec(roomSize = 0.6f, damping = 0.55f, wet = 0.2f, preDelayMs = 26f),
        limiterCeilingDb = -1.2f
      )
    ),
    character(
      "cv_ghost_voice", "Ghost Voice",
      AudioEffectParameters(
        pitchSemitones = -1.5f,
        formantRatio = 0.9f,
        whisperAmount = 0.85f,
        lowPassHz = 6000f,
        tremoloHz = 0.7f,
        tremoloDepth = 0.15f,
        reverb = ReverbSpec(roomSize = 0.88f, damping = 0.35f, wet = 0.34f, preDelayMs = 40f, stereoSpread = 0.75f),
        stereoWidth = 1.2f,
        limiterCeilingDb = -1.2f
      )
    ),
    character(
      "cv_radio_announcer", "Radio Announcer",
      AudioEffectParameters(
        pitchSemitones = -2.0f,
        formantRatio = 0.85f,
        highPassHz = 120f,
        eqBands = listOf(
          AudioEffectEqBand(EqBandType.PEAKING, 2000f, 4.0f, 1.1f),
          AudioEffectEqBand(EqBandType.PEAKING, 4500f, 2.0f, 1.4f),
          AudioEffectEqBand(EqBandType.PEAKING, 260f, -2.0f, 1.0f)
        ),
        compressor = CompressorSpec(thresholdDb = -26f, ratio = 6.0f, attackMs = 3f, releaseMs = 70f, makeupDb = 6f),
        drive = 1.5f,
        limiterCeilingDb = -0.8f
      )
    ),
    character(
      "cv_narrator_voice", "Narrator Voice",
      AudioEffectParameters(
        pitchSemitones = -1.2f,
        formantRatio = 0.92f,
        highPassHz = 65f,
        eqBands = listOf(
          AudioEffectEqBand(EqBandType.LOW_SHELF, 180f, 1.8f),
          AudioEffectEqBand(EqBandType.PEAKING, 2800f, 1.5f, 1.0f),
          AudioEffectEqBand(EqBandType.HIGH_SHELF, 8000f, -1.0f)
        ),
        compressor = CompressorSpec(thresholdDb = -22f, ratio = 3.0f, attackMs = 10f, releaseMs = 140f, makeupDb = 2.5f),
        reverb = ReverbSpec(roomSize = 0.25f, damping = 0.5f, wet = 0.08f, preDelayMs = 12f),
        limiterCeilingDb = -1.0f
      )
    ),
    character(
      "cv_helium_voice", "Helium Voice",
      AudioEffectParameters(
        pitchSemitones = 7.0f,
        formantRatio = 1.55f,
        highPassHz = 250f,
        eqBands = listOf(
          AudioEffectEqBand(EqBandType.PEAKING, 3000f, -1.5f, 1.0f),
          AudioEffectEqBand(EqBandType.HIGH_SHELF, 9000f, 3.0f)
        ),
        compressor = CompressorSpec(thresholdDb = -20f, ratio = 3.2f, attackMs = 4f, releaseMs = 70f, makeupDb = 1.5f),
        limiterCeilingDb = -1.0f
      )
    ),
    character(
      "cv_anime_voice", "Anime Voice",
      AudioEffectParameters(
        pitchSemitones = 3.6f,
        formantRatio = 1.28f,
        highPassHz = 150f,
        eqBands = listOf(
          AudioEffectEqBand(EqBandType.PEAKING, 1400f, 1.5f, 1.1f),
          AudioEffectEqBand(EqBandType.PEAKING, 5000f, 3.0f, 1.2f),
          AudioEffectEqBand(EqBandType.HIGH_SHELF, 10000f, 1.8f)
        ),
        compressor = CompressorSpec(thresholdDb = -21f, ratio = 3.4f, attackMs = 5f, releaseMs = 85f, makeupDb = 2f),
        drive = 1.15f,
        reverb = ReverbSpec(roomSize = 0.32f, damping = 0.4f, wet = 0.12f, preDelayMs = 10f),
        limiterCeilingDb = -1.0f
      )
    )
  )

  val ALL: List<AudioEffectPreset> = FILTERS + CHARACTERS

  private val byId: Map<String, AudioEffectPreset> = ALL.associateBy { it.id }

  fun forCategory(category: AudioEffectCategory): List<AudioEffectPreset> = when (category) {
    AudioEffectCategory.FILTERS -> FILTERS
    AudioEffectCategory.CHARACTER -> CHARACTERS
  }

  fun find(id: String?): AudioEffectPreset? = if (id.isNullOrEmpty()) null else byId[id]

  /** The preset's processing configuration, or the neutral one when [id] is unknown/empty. */
  fun parametersFor(id: String?): AudioEffectParameters =
    find(id)?.parameters ?: AudioEffectParameters.NEUTRAL

  private fun filter(id: String, name: String, p: AudioEffectParameters) = AudioEffectPreset(
    id = id,
    name = name,
    category = AudioEffectCategory.FILTERS,
    parameters = AudioEffectParameters.sanitize(p.copy(presetId = id, category = AudioEffectCategory.FILTERS))
  )

  private fun character(id: String, name: String, p: AudioEffectParameters) = AudioEffectPreset(
    id = id,
    name = name,
    category = AudioEffectCategory.CHARACTER,
    parameters = AudioEffectParameters.sanitize(p.copy(presetId = id, category = AudioEffectCategory.CHARACTER))
  )
}
