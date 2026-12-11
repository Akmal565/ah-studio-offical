package com.ahstudio.captions.android

import android.content.Context
import com.ahstudio.captions.android.audio.AndroidAudioExtractor
import com.ahstudio.captions.cache.RecognitionCache
import com.ahstudio.captions.engine.AutoCaptionEngine
import com.ahstudio.captions.model.WhisperSmallModelManager
import com.ahstudio.captions.recognition.ProviderAvailability
import kotlinx.coroutines.flow.first
import com.ahstudio.captions.recognition.SpeechRecognitionProviderRegistry
import com.ahstudio.captions.recognition.providers.OfflineWhisperSpeechEngine
import com.ahstudio.captions.speaker.MfccDiarizationEngine
import java.io.File

object CaptionsGraph {
    @Volatile private var instance: CaptionsGraphHolder? = null

    fun get(context: Context): CaptionsGraphHolder {
        return instance ?: synchronized(this) {
            instance ?: CaptionsGraphHolder(context.applicationContext).also { instance = it }
        }
    }
}

class CaptionsGraphHolder(context: Context) {
    val extractor = AndroidAudioExtractor(context)
    val cache = RecognitionCache(File(context.filesDir, "rec_cache"))
    private val smallFile = File(context.noBackupFilesDir, "captions/models/${WhisperSmallModelManager.MODEL_FILE_NAME}")
    val smallWhisper = OfflineWhisperSpeechEngine(smallFile)
    val smallModelManager = WhisperSmallModelManager(context, smallWhisper, smallFile)
    // There is no recognition fallback: every caption entry point uses verified Whisper Small.
    val registry = SpeechRecognitionProviderRegistry(listOf(smallWhisper))
    val diarizer = MfccDiarizationEngine()
    val autoEngine = AutoCaptionEngine(registry, extractor, diarizer, cache)

    fun isOfflineReady(): Boolean = smallWhisper.refreshAvailability() is ProviderAvailability.Available

    /** Starts or resumes setup and waits for its real terminal result. */
    suspend fun awaitSmallReady() {
        smallModelManager.ensureStarted()
        val state = smallModelManager.state.first {
            it.phase == WhisperSmallModelManager.Phase.READY ||
                it.phase == WhisperSmallModelManager.Phase.FAILED ||
                it.phase == WhisperSmallModelManager.Phase.CANCELLED
        }
        if (state.phase != WhisperSmallModelManager.Phase.READY) {
            throw com.ahstudio.captions.core.errors.CaptionEngineException.RecognitionUnavailable(
                state.message.ifBlank { "Whisper Small is not ready. Open Auto Captions and retry." }
            )
        }
    }

    fun cancelActive() = smallWhisper.cancelActive()
}
