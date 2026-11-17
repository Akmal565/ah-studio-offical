package com.example.engine.ai

import android.content.Context
import com.example.ai.AIToolsService
import com.example.domain.model.TextClip
import com.example.domain.model.Timeline
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class CaptionLanguage(val displayName: String, val code: String, val isRtl: Boolean) {
  AUTO("Auto Detect", "auto", false),
  URDU("Urdu (اردو)", "ur", true),
  ENGLISH("English (US/UK)", "en", false),
  ARABIC("Arabic (العربية)", "ar", true),
  HINDI("Hindi (हिंदी)", "hi", false),
  SPANISH("Spanish (Español)", "es", false)
}

data class TranscribedSegment(
  val startMs: Long,
  val endMs: Long,
  val text: String,
  val confidence: Float = 0.95f
)

/**
 * Production Offline-First Auto-Caption Engine.
 * Runs native on-device `whisper.cpp` (or Android On-Device Speech fallback) directly against
 * timeline media without requiring network access or fabricated placeholder captions.
 */
object AiAutoCaptionEngine {

  suspend fun generateCaptions(
    context: Context,
    timeline: Timeline,
    language: CaptionLanguage,
    onProgress: (progress: Float, status: String) -> Unit
  ): List<TextClip> = withContext(Dispatchers.Default) {
    if (timeline.videoClips.isEmpty() && timeline.overlayClips.isEmpty() && timeline.audioClips.isEmpty()) {
      onProgress(1.0f, "No media on timeline.")
      return@withContext emptyList()
    }

    onProgress(0.05f, "Preparing offline speech engine (${language.displayName})...")
    val service = AIToolsService(context)
    val result = service.generateAutoCaptions(
      timeline = timeline,
      language = language.code,
      onProgress = { frac, stage -> onProgress(frac.coerceIn(0.05f, 0.98f), stage) }
    )
    return@withContext result.fold(
      onSuccess = { clips ->
        val status = if (clips.isEmpty()) {
          "No spoken words detected in the audio."
        } else {
          "Generated ${clips.size} captions offline."
        }
        onProgress(1.0f, status)
        clips
      },
      onFailure = { error ->
        onProgress(1.0f, error.message ?: "Auto captions failed.")
        emptyList()
      },
    )
  }
}
