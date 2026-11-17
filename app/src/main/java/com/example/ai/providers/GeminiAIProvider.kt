package com.example.ai.providers

import android.content.Context
import android.util.Base64
import android.util.Log
import com.example.ai.providers.secure.AISecurityConfig
import com.ahstudio.captions.transcript.GeminiTranscriptParser
import com.example.domain.model.TextClip
import com.example.domain.model.WordTiming
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Real Gemini AI Provider supporting Speech-to-Text with actual audio,
 * multi-language Translation preserving timing, and Highlight Detection.
 *
 * Implements secure API abstraction through AISecurityConfig:
 * Never hardcodes private keys inside the APK.
 */
class GeminiAIProvider(private val context: Context? = null) :
  SpeechToTextProvider, TranslationProvider {

  override val providerName: String = "Google Gemini AI (Flash, model chain)"

  private val client = OkHttpClient.Builder()
    .connectTimeout(60, TimeUnit.SECONDS)
    .readTimeout(60, TimeUnit.SECONDS)
    .writeTimeout(60, TimeUnit.SECONDS)
    .build()

  override val isAvailable: Boolean
    get() = AISecurityConfig.isConfigured(context)

  /**
   * POSTs the payload to the Gemini endpoint, trying every documented model id in order
   * (see [AISecurityConfig.GEMINI_MODEL_CHAIN]). A model that is no longer served returns
   * HTTP 404 / a NOT_FOUND body - those responses move the request to the next model
   * instead of failing the user's caption run. The first accepted model is remembered.
   * All other HTTP errors fail immediately with the server's own message.
   */
  private fun postWithModelFallback(payload: JSONObject): Result<String> {
    var lastError: String = "AI request failed"
    for (model in AISecurityConfig.modelsToTry(context)) {
      val requestBuilder = Request.Builder()
        .url(AISecurityConfig.resolveGeminiEndpoint(context, model))
        .post(payload.toString().toRequestBody("application/json".toMediaType()))
      val customToken = context?.let { AISecurityConfig.getCustomAuthToken(it) } ?: ""
      if (customToken.isNotBlank()) {
        requestBuilder.addHeader("Authorization", "Bearer $customToken")
      }
      val response = client.newCall(requestBuilder.build()).execute()
      val bodyText = response.body?.string().orEmpty()
      if (response.isSuccessful) {
        AISecurityConfig.rememberWorkingModel(context, model)
        return Result.success(bodyText)
      }
      lastError = "HTTP ${response.code}: ${bodyText.take(220)}"
      Log.w(TAG, "Gemini model '$model' rejected: $lastError")
      val modelGone = response.code == 404 ||
        bodyText.contains("NOT_FOUND", ignoreCase = true) ||
        bodyText.contains("not found for API version", ignoreCase = true) ||
        bodyText.contains("is not supported", ignoreCase = true) ||
        bodyText.contains("Unsupported model", ignoreCase = true)
      if (!modelGone) break // auth/quota/invalid-request errors repeat for every model - stop
    }
    return Result.failure(Exception("AI service request failed ($lastError)"))
  }

  /** Reads the whole stream into a buffer - a single read() call is not guaranteed to fill it. */
  private fun readAllBytes(input: FileInputStream, length: Int): ByteArray {
    val buffer = ByteArray(length)
    var offset = 0
    while (offset < length) {
      val read = input.read(buffer, offset, length - offset)
      if (read < 0) break
      offset += read
    }
    return if (offset == length) buffer else buffer.copyOf(offset)
  }

  override suspend fun transcribeAudio(audioFile: File, language: String): Result<List<TextClip>> = withContext(Dispatchers.IO) {
    if (!isAvailable) {
      return@withContext Result.failure(
        IllegalStateException("Speech-to-Text unavailable: No AI provider or secure proxy is configured. Configure your backend endpoint or API credentials.")
      )
    }

    if (!audioFile.exists() || audioFile.length() == 0L) {
      return@withContext Result.failure(
        IllegalArgumentException("Cannot transcribe: Audio file is missing or empty.")
      )
    }

    try {
      // Read audio bytes (cap at 20MB - the documented inline request limit; our WAV is
      // 16kHz mono 16-bit = 32KB/s, so 20MB is about 10 minutes of audio).
      val maxBytes = 20 * 1024 * 1024
      val fileLen = audioFile.length().toInt()
      if (fileLen > maxBytes) {
        return@withContext Result.failure(
          IllegalArgumentException(
            "This clip's audio is too long for one transcription request (about 10 minutes max). Trim or split the clip, then generate captions again."
          )
        )
      }
      val audioBytes = FileInputStream(audioFile).use { readAllBytes(it, fileLen) }
      if (audioBytes.size < 44) {
        return@withContext Result.failure(
          IllegalArgumentException("The extracted audio is empty - the source clip may have a silent or broken audio track.")
        )
      }

      val mimeType = when {
        audioFile.name.endsWith(".wav", ignoreCase = true) -> "audio/wav"
        audioFile.name.endsWith(".mp3", ignoreCase = true) -> "audio/mpeg"
        audioFile.name.endsWith(".m4a", ignoreCase = true) -> "audio/mp4"
        audioFile.name.endsWith(".mp4", ignoreCase = true) -> "audio/mp4"
        else -> "audio/mp4"
      }

      val base64Audio = Base64.encodeToString(audioBytes, Base64.NO_WRAP)

      val prompt = """
        Listen to and transcribe this actual audio recording in $language.
        Detect spoken words and phrases with precise start and duration timings in milliseconds from the beginning of the audio.
        Return strictly a JSON array of caption objects with the following schema:
        [
          {
            "text": "spoken sentence or phrase",
            "startMs": 0,
            "durationMs": 2500,
            "words": [
              { "word": "spoken", "startMs": 0, "durationMs": 600 },
              { "word": "sentence", "startMs": 650, "durationMs": 800 }
            ]
          }
        ]
        If no speech is detected in the audio, return an empty array [].
        Do not include markdown or explanations outside the JSON array.
      """.trimIndent()

      val jsonPayload = JSONObject().apply {
        put("contents", JSONArray().apply {
          put(JSONObject().apply {
            put("parts", JSONArray().apply {
              put(JSONObject().apply { put("text", prompt) })
              put(JSONObject().apply {
                put("inlineData", JSONObject().apply {
                  put("mimeType", mimeType)
                  put("data", base64Audio)
                })
              })
            })
          })
        })
      }

      val responseResult = postWithModelFallback(jsonPayload)
      if (responseResult.isFailure) {
        return@withContext Result.failure(responseResult.exceptionOrNull() ?: Exception("AI request failed"))
      }

      val responseBody = responseResult.getOrDefault("")
      val json = JSONObject(responseBody)
      val candidates = json.optJSONArray("candidates")
      if (candidates == null || candidates.length() == 0) {
        val reason = json.optJSONObject("promptFeedback")
          ?.optJSONArray("safetyRatings")?.toString()?.take(150)
        return@withContext Result.failure(
          Exception("AI returned no transcription result" + (reason?.let { " (blocked: $it)" } ?: "."))
        )
      }

      val textResponse = candidates.getJSONObject(0)
        .getJSONObject("content")
        .getJSONArray("parts").getJSONObject(0).getString("text")

      val arrayText = GeminiTranscriptParser.extractJsonArrayBlock(textResponse)
        ?: return@withContext Result.failure(
          Exception("AI audio transcription returned an unexpected format: ${textResponse.take(120)}")
        )
      val parsed = GeminiTranscriptParser.parseTranscriptArray(arrayText)

      val clips = mutableListOf<TextClip>()
      for ((i, item) in parsed.withIndex()) {
        val wordsList = if (item.words.isNotEmpty()) {
          item.words.map { w -> WordTiming(w.word, w.startMs, w.durationMs) }
        } else {
          val tokens = item.text.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
          if (tokens.isNotEmpty()) {
            val wDur = (item.durationMs / tokens.size).coerceAtLeast(1L)
            tokens.mapIndexed { wIdx, token -> WordTiming(token, wIdx * wDur, wDur) }
          } else emptyList()
        }
        clips.add(
          TextClip(
            id = UUID.randomUUID().toString(),
            text = item.text,
            timelineStartMs = item.startMs,
            durationMs = item.durationMs,
            trackIndex = i,
            fontSizeSp = 22f,
            fontWeight = 800,
            textColor = 0xFFFFFFFF,
            strokeWidth = 2.5f,
            strokeColor = 0xFF000000,
            hasBackground = true,
            backgroundColor = 0xAA000000,
            posY = 0.35f,
            animationType = "Pop",
            subtitleStyle = "HighlightWord",
            words = wordsList
          )
        )
      }
      Result.success(clips)
    } catch (e: Exception) {
      Log.e(TAG, "transcribeAudio failed", e)
      Result.failure(e)
    }
  }

  override suspend fun transcribeAudio(audioUriOrPath: String, language: String): Result<List<TextClip>> = withContext(Dispatchers.IO) {
    val file = File(audioUriOrPath)
    if (file.exists() && file.length() > 0L) {
      return@withContext transcribeAudio(file, language)
    }

    val ctx = context
    if (ctx != null && audioUriOrPath.isNotBlank()) {
      val parsed = runCatching { android.net.Uri.parse(audioUriOrPath) }.getOrNull()
      val scheme = parsed?.scheme
      if (parsed != null && (scheme == "content" || scheme == "file")) {
        val copied = copyUriToTempFile(ctx, parsed)
        if (copied != null && copied.exists() && copied.length() > 0L) {
          return@withContext transcribeAudio(copied, language)
        }
      }
    }

    Result.failure(
      IllegalArgumentException("Cannot transcribe: no real audio file at the given path. Invented title captions are disabled.")
    )
  }

  private fun copyUriToTempFile(ctx: Context, uri: android.net.Uri): File? {
    return try {
      val ext = ctx.contentResolver.getType(uri)?.substringAfterLast('/') ?: "bin"
      val dest = File(ctx.cacheDir, "stt_${System.currentTimeMillis()}.$ext")
      ctx.contentResolver.openInputStream(uri)?.use { input ->
        dest.outputStream().use { output -> input.copyTo(output) }
      } ?: return null
      dest.takeIf { it.exists() && it.length() > 0L }
    } catch (_: Exception) {
      null
    }
  }

  override suspend fun translateText(text: String, targetLanguage: String): Result<String> = withContext(Dispatchers.IO) {
    if (!isAvailable) {
      return@withContext Result.failure(
        IllegalStateException("Translation unavailable: No AI provider or secure proxy configured.")
      )
    }

    try {
      val prompt = "Translate the following subtitle text directly into $targetLanguage. Return only the translated text without explanations or quotation marks:\n\n$text"
      val jsonPayload = JSONObject().apply {
        put("contents", JSONArray().apply {
          put(JSONObject().apply {
            put("parts", JSONArray().apply {
              put(JSONObject().apply { put("text", prompt) })
            })
          })
        })
      }

      return@withContext postWithModelFallback(jsonPayload).mapCatching { body ->
        JSONObject(body).getJSONArray("candidates")
          .getJSONObject(0).getJSONObject("content")
          .getJSONArray("parts").getJSONObject(0).getString("text").trim()
      }
    } catch (e: Exception) {
      Log.e(TAG, "translateText failed", e)
      Result.failure(e)
    }
  }

  override suspend fun translateCaptions(captions: List<TextClip>, targetLanguage: String): Result<List<TextClip>> = withContext(Dispatchers.IO) {
    if (!isAvailable) {
      return@withContext Result.failure(
        IllegalStateException("Translation unavailable: No AI provider configured.")
      )
    }
    if (captions.isEmpty()) {
      return@withContext Result.success(emptyList())
    }

    try {
      val textsArray = JSONArray()
      captions.forEach { textsArray.put(it.text) }

      val prompt = """
        Translate each subtitle string in this JSON array directly into $targetLanguage:
        $textsArray
        
        Maintain the exact same array length and item order.
        Return strictly a JSON array of strings:
        ["translated 1", "translated 2", ...]
      """.trimIndent()

      val jsonPayload = JSONObject().apply {
        put("contents", JSONArray().apply {
          put(JSONObject().apply {
            put("parts", JSONArray().apply {
              put(JSONObject().apply { put("text", prompt) })
            })
          })
        })
      }

      return@withContext postWithModelFallback(jsonPayload).mapCatching { body ->
        val json = JSONObject(body)
        val textResponse = json.getJSONArray("candidates")
          .getJSONObject(0).getJSONObject("content")
          .getJSONArray("parts").getJSONObject(0).getString("text")

        val arrayText = GeminiTranscriptParser.extractJsonArrayBlock(textResponse)
          ?: throw IllegalStateException("AI translation returned an unexpected format: ${textResponse.take(120)}")
        val resArray = JSONArray(arrayText)

        val translatedClips = mutableListOf<TextClip>()
        for (i in captions.indices) {
          val originalClip = captions[i]
          val translatedText = if (i < resArray.length()) resArray.getString(i) else originalClip.text

          // Re-distribute word timings proportionally across the translated words
          val translatedWords = translatedText.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
          val newWords = mutableListOf<WordTiming>()
          if (translatedWords.isNotEmpty() && originalClip.durationMs > 0) {
            val wordDur = originalClip.durationMs / translatedWords.size
            translatedWords.forEachIndexed { wIdx, w ->
              newWords.add(WordTiming(w, wIdx * wordDur, wordDur))
            }
          }

          translatedClips.add(
            originalClip.copy(
              id = UUID.randomUUID().toString(),
              text = translatedText,
              words = newWords
            )
          )
        }
        translatedClips
      }
    } catch (e: Exception) {
      Log.e(TAG, "translateCaptions failed", e)
      Result.failure(e)
    }
  }

  private companion object {
    const val TAG = "GeminiAIProvider"
  }
}
