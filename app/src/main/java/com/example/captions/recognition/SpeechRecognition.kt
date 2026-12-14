package com.ahstudio.captions.recognition

import com.ahstudio.captions.audio.AudioChunk
import com.ahstudio.captions.audio.SpeechRegion
import com.ahstudio.captions.core.errors.CaptionEngineException
import com.ahstudio.captions.core.language.LanguageTag
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

sealed class ProviderAvailability {
    data object Available : ProviderAvailability()
    data class Unavailable(val reason: String) : ProviderAvailability()
    data class Downloading(val progress: Float) : ProviderAvailability()
    data object Processing : ProviderAvailability()
    data class Failed(val message: String) : ProviderAvailability()
}

data class RecognitionOptions(
    val languageTag: String,
    val wordTimestamps: Boolean = true,
    val sampleRateHz: Int = 16_000,
    val totalDurationUs: Long? = null,
    val translateToEnglish: Boolean = false,
    val maxSegmentChars: Int = 0,
)

@Serializable
data class RecognizedWord(val text: String, val startUs: Long, val endUs: Long, val confidence: Float)

@Serializable
data class RecognizedUtterance(
    val text: String,
    val startUs: Long,
    val endUs: Long,
    val words: List<RecognizedWord>?,
)

@Serializable
data class SpeechRecognitionResult(
    val providerId: String,
    val languageTag: String,
    val utterances: List<RecognizedUtterance>,
    /** Slices whose degenerate repetition loop needed the sampling recovery re-decode. */
    val loopRetriedWindows: Int = 0,
) {
    val hasMeasuredWordTimings: Boolean get() = utterances.all { it.words != null }
}

sealed class SpeechSource {
    data class Pcm(val sampleRateHz: Int, val chunks: Flow<AudioChunk>) : SpeechSource()
}

typealias AudioSource = SpeechSource

data class RecognitionProgress(val fraction: Float, val utterancesSoFar: Int, val stage: String = "")

interface SpeechRecognitionEngine {
    val id: String
    val isOffline: Boolean get() = false
    /** True only when this provider implements speech-to-English translation. */
    val supportsEnglishTranslation: Boolean get() = false
    val availability: StateFlow<ProviderAvailability>

    fun refreshAvailability(): ProviderAvailability = availability.value

    fun supportedLanguages(): Set<String>

    fun supportsLanguage(languageTag: String): Boolean {
        val norm = LanguageTag.baseOf(languageTag)
        if (norm.isEmpty() || norm == "auto" || norm == "*") return true
        val supported = supportedLanguages()
        if ("*" in supported || "auto" in supported) return true
        return supported.any { languageMatches(it, languageTag) }
    }

    suspend fun prewarm(): Boolean = refreshAvailability() is ProviderAvailability.Available

    suspend fun transcribe(
        source: SpeechSource,
        options: RecognitionOptions,
        onProgress: (RecognitionProgress) -> Unit = {},
    ): SpeechRecognitionResult

    companion object {
        fun languageMatches(supported: String, requested: String): Boolean {
            if (supported == "*" || supported == "auto" || requested == "auto") return true
            val s = LanguageTag.baseOf(supported)
            val r = LanguageTag.baseOf(requested)
            return s == r
        }
    }
}

/**
 * Fast-path interface implemented by engines (such as [com.ahstudio.captions.recognition.providers.OfflineWhisperSpeechEngine])
 * that operate directly on an already-decoded, preprocessed 16 kHz mono PCM buffer + VAD islands,
 * avoiding a duplicate MediaCodec decode pass.
 */
interface PcmSpeechRecognitionEngine : SpeechRecognitionEngine {
    suspend fun transcribePreloadedPcm(
        samples: FloatArray,
        sampleRateHz: Int,
        speechRegions: List<SpeechRegion>,
        options: RecognitionOptions,
        onProgress: (RecognitionProgress) -> Unit = {},
    ): SpeechRecognitionResult
}

data class ProviderInfo(
    val id: String,
    val isOffline: Boolean,
    val availability: ProviderAvailability,
    val languages: Set<String>,
)

class SpeechRecognitionProviderRegistry(private val engines: List<SpeechRecognitionEngine>) {
    fun providers(): List<SpeechRecognitionEngine> = engines

    fun providerInfo(): List<ProviderInfo> =
        engines.map {
            ProviderInfo(
                id = it.id,
                isOffline = it.isOffline,
                availability = it.refreshAvailability(),
                languages = it.supportedLanguages(),
            )
        }

    fun availableOffline(): List<SpeechRecognitionEngine> =
        engines.filter { it.isOffline && it.refreshAvailability() is ProviderAvailability.Available }

    fun available(): List<SpeechRecognitionEngine> =
        engines.filter { it.refreshAvailability() is ProviderAvailability.Available }

    fun select(preferredId: String?, languageTag: String): SpeechRecognitionEngine {
        preferredId?.let { id ->
            val e = engines.firstOrNull { it.id == id }
                ?: throw CaptionEngineException.RecognitionUnavailable("provider '$id' not registered")
            if (!e.supportsLanguage(languageTag)) {
                throw CaptionEngineException.UnsupportedLanguage(languageTag, id)
            }
            return e
        }

        val matching = engines.filter { it.supportsLanguage(languageTag) }
        if (matching.isEmpty()) {
            throw CaptionEngineException.RecognitionUnavailable(
                "no registered provider supports language '$languageTag'"
            )
        }

        // Strictly prioritize AVAILABLE offline engines first (`isOffline == true`), falling back
        // to cloud engines ONLY when no offline engine is available.
        matching.firstOrNull { it.isOffline && it.refreshAvailability() is ProviderAvailability.Available }
            ?.let { return it }

        matching.firstOrNull { it.refreshAvailability() is ProviderAvailability.Available }
            ?.let { return it }

        // Otherwise return the primary offline matching engine so its Unavailable(reason) surfaces clearly.
        return matching.firstOrNull { it.isOffline } ?: matching.first()
    }
}
