package com.ahstudio.captions.android

import android.content.Context
import com.ahstudio.captions.android.audio.AndroidAudioExtractor
import com.ahstudio.captions.cache.RecognitionCache
import com.ahstudio.captions.engine.AutoCaptionEngine
import com.ahstudio.captions.model.WhisperSmallModelManager
import com.ahstudio.captions.recognition.ProviderAvailability
import com.ahstudio.captions.recognition.SpeechRecognitionProviderRegistry
import com.ahstudio.captions.recognition.providers.AndroidOnDeviceSpeechEngine
import com.ahstudio.captions.recognition.providers.GeminiSpeechEngine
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
    val offlineWhisper = OfflineWhisperSpeechEngine(context)
    private val smallFile = File(context.noBackupFilesDir, "captions/models/${WhisperSmallModelManager.MODEL_FILE_NAME}")
    val smallWhisper = OfflineWhisperSpeechEngine(context, smallFile)
    val smallModelManager = WhisperSmallModelManager(context, smallWhisper, smallFile)
    val androidOnDevice = AndroidOnDeviceSpeechEngine(context)
    val geminiSpeech = GeminiSpeechEngine(context)

    // Offline-first provider priority:
    // 1) Verified, inference-tested Small; 2) bundled Tiny; 3) Android device speech;
    // 4) optional online Gemini. The Auto-Captions panel pins Small or the explicit Tiny fallback.
    val registry = SpeechRecognitionProviderRegistry(
        listOf(smallWhisper, offlineWhisper, androidOnDevice, geminiSpeech)
    )
    val diarizer = MfccDiarizationEngine()
    val autoEngine = AutoCaptionEngine(registry, extractor, diarizer, cache)

    fun isOfflineReady(): Boolean =
        smallWhisper.refreshAvailability() is ProviderAvailability.Available ||
            offlineWhisper.refreshAvailability() is ProviderAvailability.Available ||
            androidOnDevice.refreshAvailability() is ProviderAvailability.Available

    fun isAnyProviderReady(): Boolean = registry.available().isNotEmpty()

    suspend fun prewarmOffline(): Boolean = offlineWhisper.prewarm()

    fun cancelActive() {
        offlineWhisper.cancelActive()
        smallWhisper.cancelActive()
        androidOnDevice.cancelActive()
    }
}
