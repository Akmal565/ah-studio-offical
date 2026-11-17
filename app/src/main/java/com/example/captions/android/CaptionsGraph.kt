package com.ahstudio.captions.android

import android.content.Context
import com.ahstudio.captions.android.audio.AndroidAudioExtractor
import com.ahstudio.captions.cache.RecognitionCache
import com.ahstudio.captions.engine.AutoCaptionEngine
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
    val androidOnDevice = AndroidOnDeviceSpeechEngine(context)
    val geminiSpeech = GeminiSpeechEngine(context)

    // Offline-first provider priority:
    // 1) Native C++ Offline Whisper (`libah_whisper.so`)
    // 2) Android 13+ On-Device SpeechRecognizer (`EXTRA_AUDIO_SOURCE`)
    // 3) Optional online Gemini Speech fallback (only if offline engines are unavailable)
    val registry = SpeechRecognitionProviderRegistry(
        listOf(offlineWhisper, androidOnDevice, geminiSpeech)
    )
    val diarizer = MfccDiarizationEngine()
    val autoEngine = AutoCaptionEngine(registry, extractor, diarizer, cache)

    fun isOfflineReady(): Boolean =
        offlineWhisper.refreshAvailability() is ProviderAvailability.Available ||
            androidOnDevice.refreshAvailability() is ProviderAvailability.Available

    fun isAnyProviderReady(): Boolean = registry.available().isNotEmpty()

    suspend fun prewarmOffline(): Boolean = offlineWhisper.prewarm()

    fun cancelActive() {
        offlineWhisper.cancelActive()
        androidOnDevice.cancelActive()
    }
}
