package com.example.ai

import android.content.Context
import android.net.Uri
import com.ahstudio.captions.android.CaptionsGraph
import com.ahstudio.captions.engine.AutoCaptionOptions
import com.ahstudio.captions.engine.CaptionGenerationState
import com.ahstudio.captions.recognition.CaptionLanguages
import com.ahstudio.captions.translation.OfflineCaptionTranslator
import com.example.ai.providers.AndroidTextToSpeechProvider
import com.example.ai.providers.GeminiAIProvider
import com.example.ai.providers.NoiseReductionProvider
import com.example.ai.providers.SpeechToTextProvider
import com.example.ai.providers.SystemNoiseReductionProvider
import com.example.ai.providers.TextToSpeechProvider
import com.example.ai.providers.TranslationProvider
import com.example.ai.providers.secure.AISecurityConfig
import com.example.diagnostics.CrashReport
import com.example.domain.model.TextClip
import com.example.domain.model.Timeline
import com.example.domain.model.WordTiming
import com.example.engine.captions.CaptionAudioSourceMode
import com.example.engine.captions.CaptionPacingPreset
import com.example.engine.captions.TimelineCaptionPlanner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/**
 * Coordinates media intelligence services:
 * offline-first speech-to-text (`whisper.cpp` / Android On-Device / optional Gemini fallback),
 * offline script conversion & translation, DSP noise reduction, and device TTS.
 */
class AIToolsService(private val context: Context? = null) {

  val speechToText: SpeechToTextProvider = GeminiAIProvider(context)
  val translation: TranslationProvider = GeminiAIProvider(context)
  private val safeContext: Context?
    get() = context ?: runCatching { com.example.StudioApplication.instance }.getOrNull()

  val noiseReduction: NoiseReductionProvider by lazy {
    safeContext?.let { SystemNoiseReductionProvider(it) }
      ?: object : NoiseReductionProvider {
        override val providerName: String = "System Noise Reduction (Inactive)"
        override val isAvailable: Boolean = false
        override suspend fun reduceNoise(audioFile: File): Result<File> =
          Result.failure(IllegalStateException("Noise reduction unavailable: Context not initialized"))
      }
  }

  val textToSpeech: TextToSpeechProvider by lazy {
    safeContext?.let { AndroidTextToSpeechProvider(it) }
      ?: object : TextToSpeechProvider {
        override val providerName: String = "Android Text to Speech (Inactive)"
        override val isAvailable: Boolean = false
        override suspend fun synthesizeSpeech(text: String, pitch: Float, speed: Float): Result<File> =
          Result.failure(IllegalStateException("Text to speech service unavailable: Context not initialized"))
      }
  }

  val isAIConfigured: Boolean
    get() = AISecurityConfig.isConfigured(context)

  val isOfflineCaptionsAvailable: Boolean
    get() = safeContext?.let { CaptionsGraph.get(it).isOfflineReady() } ?: false

  fun getSecurityStatus(): String {
    val ctx = safeContext
    return when {
      ctx != null && CaptionsGraph.get(ctx).isOfflineReady() -> "Offline Engine Ready"
      ctx != null -> AISecurityConfig.getConnectionModeDescription(ctx)
      isAIConfigured -> "Configured"
      else -> "Offline"
    }
  }

  /**
   * Offline-first Auto Captions across all planned clips on [timeline].
   *
   * Prioritizes spoken video clips over background music (`CaptionAudioSourceMode.AUTO`),
   * decodes only the trimmed `[sourceStartUs..sourceEndUs]` window of each clip, and maps
   * word-level timestamps onto project timeline coordinates.
   */
  suspend fun generateAutoCaptions(
    timeline: Timeline,
    language: String = "Auto Detect",
    sourceMode: CaptionAudioSourceMode = CaptionAudioSourceMode.AUTO,
    selectedClipId: String? = null,
    pacing: CaptionPacingPreset = CaptionPacingPreset.STANDARD,
    translateToEnglish: Boolean = false,
    onProgress: (Float, String) -> Unit = { _, _ -> }
  ): Result<List<TextClip>> = withContext(Dispatchers.IO) {
    val ctx = safeContext ?: return@withContext Result.failure(
      IllegalStateException("Auto captions need the app context to reach the speech engine.")
    )
    val segments = TimelineCaptionPlanner.planSegments(timeline, sourceMode, selectedClipId)
    if (segments.isEmpty()) {
      return@withContext Result.failure(
        IllegalStateException("No spoken media on timeline: Import a video or audio clip first to generate captions.")
      )
    }

    try {
      val graph = CaptionsGraph.get(ctx)
      onProgress(0f, "Preparing Whisper Small model...")
      // Breadcrumb trail: every stage transition is persisted so a run that dies (process kill,
      // native crash) can be pinned to its exact phase afterwards via the in-app Crash Report.
      var lastBreadcrumbStage = ""
      val trackedProgress: (Float, String) -> Unit = { frac, stage ->
        if (stage.isNotEmpty() && stage != lastBreadcrumbStage) {
          lastBreadcrumbStage = stage
          CrashReport.breadcrumb("auto_captions: $stage")
        }
        onProgress(frac, stage)
      }
      graph.awaitSmallReady()
      val langTag = CaptionLanguages.tag(language)
      val assembled = ArrayList<TextClip>()

      for ((segIdx, seg) in segments.withIndex()) {
        val mediaUri = resolveMediaUri(seg.uri)
        val segBaseFrac = segIdx.toFloat() / segments.size.toFloat()
        val segSpanFrac = 1f / segments.size.toFloat()

        val project = graph.autoEngine.generate(
          mediaUri = mediaUri,
          options = AutoCaptionOptions(
            languageTag = langTag,
            segOptions = pacing.toSegmentationOptions(),
            detectSpeakers = false,
            translateToEnglish = translateToEnglish,
            startUs = seg.sourceStartUs,
            endUs = seg.sourceEndUs
          )
        ) { state ->
          when (state) {
            is CaptionGenerationState.ExtractingAudio ->
              trackedProgress(segBaseFrac + segSpanFrac * state.progress, "Extracting clip audio...")
            is CaptionGenerationState.Transcribing -> {
              val pct = (state.progress * 100).toInt()
              trackedProgress(
                segBaseFrac + segSpanFrac * state.progress,
                state.stage.ifBlank { "Transcribing… ($pct%)" }
              )
            }
            is CaptionGenerationState.Segmenting ->
              trackedProgress(segBaseFrac + segSpanFrac * state.progress, "Formatting captions...")
            else -> Unit
          }
        }

        val speed = if (seg.speed > 0.05f) seg.speed else 1f
        val window = MediaWindow(
          clipStartMs = seg.timelineStartMs,
          sourceStartMs = seg.sourceStartMs,
          sourceEndMs = seg.sourceEndUs / 1000L,
          durationMs = seg.durationMs,
          speed = speed
        )

        for (clip in project.tracks.firstOrNull()?.clips.orEmpty()) {
          val startMs = (clip.timing.start.micros / 1000L).coerceAtLeast(0L)
          val durMs = ((clip.timing.end.micros - clip.timing.start.micros) / 1000L).coerceAtLeast(350L)
          val (projectStart, projectDur) = mapToProjectWindow(startMs, durMs, window) ?: continue
          val wordTimings = clip.words.map { word ->
            val relStartMs = (((word.start.micros - clip.timing.start.micros) / 1000.0) / speed)
              .toLong()
              .coerceAtLeast(0L)
            val relDurMs = (((word.end.micros - word.start.micros) / 1000.0) / speed)
              .toLong()
              .coerceAtLeast(80L)
            WordTiming(word.text, relStartMs, relDurMs)
          }
          assembled += buildCaptionTextClip(
            startMs = projectStart,
            durationMs = projectDur,
            text = clip.displayText,
            words = wordTimings
          )
        }
      }

      // CP-03: NOT "Done"/1f here — the caller (StudioViewModel.generateOfflineAutoCaptions)
      // still runs post-processing (translation / Roman Urdu conversion) and commits to the
      // timeline before the real 1f "Done". Reporting 100% here used to make the following
      // post-processing emissions look like a backward jump on the progress ring.
      onProgress(0.995f, "Captions formatted...")
      Result.success(TimelineCaptionPlanner.resolveNonOverlappingTimelineClips(assembled))
    } catch (error: kotlinx.coroutines.CancellationException) {
      throw error
    } catch (error: Exception) {
      android.util.Log.e("AIToolsService", "generateAutoCaptions failed", error)
      CrashReport.breadcrumb(
        "auto_captions: failed (${error.javaClass.simpleName}: ${error.message ?: "no message"})"
      )
      Result.failure(error)
    }
  }

  private fun resolveMediaUri(raw: String): Uri {
    return if (raw.startsWith("content://") || raw.startsWith("file://")) {
      Uri.parse(raw)
    } else {
      Uri.fromFile(File(raw))
    }
  }

  /** File-relative caption window of the source media. */
  internal data class MediaWindow(
    val clipStartMs: Long,
    val sourceStartMs: Long,
    val sourceEndMs: Long,
    val durationMs: Long,
    val speed: Float,
  )

  /**
   * Maps a caption (file-relative start + duration) onto the project timeline through the
   * owning clip. Returns null when the caption lies outside the clip's placed window.
   *
   * Delegates to the single canonical core in [TimelineCaptionPlanner.mapFileSpanToTimeline];
   * the mapping logic itself lives in exactly one place.
   */
  internal fun mapToProjectWindow(startMs: Long, durationMs: Long, window: MediaWindow?): Pair<Long, Long>? {
    if (window == null) return startMs to durationMs
    return TimelineCaptionPlanner.mapFileSpanToTimeline(
      startMs,
      durationMs,
      clipStartMs = window.clipStartMs,
      sourceStartMs = window.sourceStartMs,
      sourceEndMs = window.sourceEndMs,
      clipDurationMs = window.durationMs,
      speed = window.speed
    )
  }

  /**
   * Auto captions require imported media. A title string is not a substitute for audio.
   */
  suspend fun generateAutoCaptions(
    videoTitle: String,
    @Suppress("UNUSED_PARAMETER") durationMs: Long,
    @Suppress("UNUSED_PARAMETER") language: String = "English"
  ): List<TextClip> = withContext(Dispatchers.IO) {
    throw IllegalStateException(
      "Auto captions require imported audio or video. Cannot transcribe '$videoTitle' without media."
    )
  }

  /**
   * Offline-first caption script conversion & translation, strictly preserving timestamps.
   * Supports offline `Roman Urdu` transliteration directly on device and falls back to the
   * configured translation provider for cross-language pairs when online.
   */
  suspend fun translateCaptions(
    captions: List<TextClip>,
    targetLanguage: String
  ): Result<List<TextClip>> = withContext(Dispatchers.IO) {
    if (captions.isEmpty()) {
      return@withContext Result.failure(
        IllegalStateException("No captions on timeline to translate. Please create or generate captions first.")
      )
    }
    val mode = OfflineCaptionTranslator.classifyOutputMode("", targetLanguage)
    if (mode == OfflineCaptionTranslator.OutputMode.ORIGINAL) {
      return@withContext Result.success(captions)
    }
    if (mode == OfflineCaptionTranslator.OutputMode.ROMAN_URDU_OFFLINE) {
      return@withContext Result.success(OfflineCaptionTranslator.toRomanUrduClips(captions))
    }
    if (translation.isAvailable) {
      return@withContext translation.translateCaptions(captions, targetLanguage)
    }
    Result.failure(
      IllegalStateException(
        "Offline script conversion supports Original, Any → English (during generation), and Urdu/Hindi → Roman Urdu. Connect an AI provider for post-generation $targetLanguage translation."
      )
    )
  }

  /**
   * DSP noise reduction: spectral gating and high-pass filtering on a real audio file.
   */
  suspend fun reduceAudioNoise(audioFile: File): Result<File> = withContext(Dispatchers.IO) {
    return@withContext noiseReduction.reduceNoise(audioFile)
  }

  /**
   * AI Text-to-Speech: Synthesizes written text into an actual WAV audio file.
   */
  suspend fun synthesizeSpeech(text: String, pitch: Float = 1.0f, speed: Float = 1.0f): Result<File> =
    withContext(Dispatchers.IO) {
      return@withContext textToSpeech.synthesizeSpeech(text, pitch, speed)
    }

  /**
   * Exports subtitles as standard SRT format.
   *
   * Single-source-of-truth formatting lives in `SubtitleExporter` (the Auto Captions panel uses
   * the same writer); this adapter converts timeline [TextClip]s into [SubtitleCue]s so both
   * export paths share one implementation instead of two diverging SRT writers.
   */
  fun exportSrt(captions: List<TextClip>): String {
    val cues = captions
      .asSequence()
      .filter { it.text.isNotBlank() }
      .sortedBy { it.timelineStartMs }
      .mapIndexed { index, clip ->
        com.ahstudio.captions.subtitle.SubtitleCue(
          index = index + 1,
          startUs = clip.timelineStartMs * 1_000L,
          endUs = (clip.timelineStartMs + clip.durationMs).coerceAtLeast(clip.timelineStartMs) * 1_000L,
          lines = clip.text.lines().map { it.trim() }.filter { it.isNotBlank() }
        )
      }
      .toList()
    return com.ahstudio.captions.subtitle.SubtitleExporter.export(cues, null, com.ahstudio.captions.subtitle.SubtitleFormat.SRT)
  }
}

/**
 * Shared assembler used by BOTH offline caption pipelines (`AIToolsService.generateAutoCaptions`
 * and `StudioViewModel.generateSpeakerCaptionClips`): builds the styled timeline [TextClip]
 * (HighlightWord karaoke + RTL Nastaliq font detection) from caption timing + word timings.
 * Previously this construction was duplicated verbatim in the two pipelines.
 */
internal fun buildCaptionTextClip(
  startMs: Long,
  durationMs: Long,
  text: String,
  words: List<WordTiming>
): TextClip {
  val isRtl = CaptionLanguages.isRtlLanguage(text)
  return TextClip(
    id = UUID.randomUUID().toString(),
    text = text,
    timelineStartMs = startMs,
    durationMs = durationMs,
    words = words,
    subtitleStyle = "HighlightWord",
    highlightColor = 0xFFFFEB3BL,
    fontFamily = if (isRtl) "Noto Nastaliq Urdu" else "sans-serif",
    customFontPath = if (isRtl) "fonts/urdu/NotoNastaliqUrdu-Regular.ttf" else null,
    posY = 0.62f
  )
}
