package com.ahstudio.captions.recognition.providers

import android.content.Context
import com.ahstudio.captions.core.errors.CaptionEngineException
import com.ahstudio.captions.core.language.LanguageTag
import com.ahstudio.captions.recognition.CaptionLanguages
import com.ahstudio.captions.recognition.ProviderAvailability
import com.ahstudio.captions.recognition.RecognitionOptions
import com.ahstudio.captions.recognition.RecognitionProgress
import com.ahstudio.captions.recognition.RecognizedUtterance
import com.ahstudio.captions.recognition.RecognizedWord
import com.ahstudio.captions.recognition.SpeechRecognitionEngine
import com.ahstudio.captions.recognition.SpeechRecognitionResult
import com.ahstudio.captions.recognition.SpeechSource
import com.example.ai.providers.GeminiAIProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/**
 * Speech recognition over the app's existing Gemini API provider ([GeminiAIProvider]):
 * the extracted PCM is written to a temp WAV and sent to the configured Gemini endpoint.
 * The recognizer runs against the user's own AI credentials (AI Settings) — there is no
 * Firebase dependency in this pipeline.
 */
class GeminiSpeechEngine(private val context: Context) : SpeechRecognitionEngine {
    override val id = "gemini-speech"
    override val isOffline: Boolean = false

    private val _availability = MutableStateFlow(computeAvailability())
    override val availability: StateFlow<ProviderAvailability> get() = _availability

    override fun refreshAvailability(): ProviderAvailability {
        val current = computeAvailability()
        _availability.value = current
        return current
    }

    private fun computeAvailability(): ProviderAvailability {
        return if (com.example.ai.providers.secure.AISecurityConfig.isConfigured(context)) {
            ProviderAvailability.Available
        } else {
            ProviderAvailability.Unavailable(
                "No online AI provider configured."
            )
        }
    }

    override fun supportedLanguages(): Set<String> =
        setOf("auto", "en", "ur", "ar", "hi", "es", "fr", "de", "zh", "ja", "ko", "pt", "it")

    override suspend fun transcribe(
        source: SpeechSource,
        options: RecognitionOptions,
        onProgress: (RecognitionProgress) -> Unit,
    ): SpeechRecognitionResult = withContext(Dispatchers.IO) {
        // Fail fast BEFORE the audio is decoded: an unconfigured provider must not waste
        // seconds of MediaCodec extraction just to then refuse (the reported "loading for
        // a few seconds then nothing happens" symptom).
        val availabilityNow = refreshAvailability()
        if (availabilityNow is ProviderAvailability.Unavailable) {
            throw CaptionEngineException.RecognitionUnavailable(availabilityNow.reason)
        }
        val pcm = source as? SpeechSource.Pcm
            ?: throw CaptionEngineException.RecognitionFailed("unsupported speech source")
        val language = CaptionLanguages.tag(LanguageTag.baseOf(options.languageTag))
        if (!supportsLanguage(language)) {
            throw CaptionEngineException.UnsupportedLanguage(language, id)
        }

        onProgress(RecognitionProgress(0.05f, 0))
        val wav = File.createTempFile("ahcap", ".wav", context.cacheDir)
        try {
            val durationMs = writeWav(wav, pcm, options.sampleRateHz)
            if (durationMs <= 0L) {
                return@withContext SpeechRecognitionResult(id, if (language == "auto") "en" else language, emptyList())
            }
            onProgress(RecognitionProgress(0.3f, 0))

            val provider = GeminiAIProvider(context)
            val promptLang = if (language == "auto") "Auto Detect" else Locale(language).displayLanguage
            val clips = provider.transcribeAudio(wav, promptLang).getOrElse { error ->
                throw CaptionEngineException.RecognitionFailed(
                    error.message ?: "Gemini transcription failed",
                    error,
                )
            }

            onProgress(RecognitionProgress(0.9f, clips.size))
            val utterances = clips.mapNotNull { clip ->
                val text = clip.text.trim()
                if (text.isEmpty()) return@mapNotNull null
                val startUs = clip.timelineStartMs.coerceAtLeast(0L) * 1000L
                val endUs = (clip.timelineStartMs.coerceAtLeast(0L) + clip.durationMs.coerceAtLeast(0L)) * 1000L
                val words = clip.words.mapNotNull { word ->
                    val token = word.word.trim()
                    if (token.isEmpty()) return@mapNotNull null
                    val wordStartUs = (clip.timelineStartMs.coerceAtLeast(0L) + word.startMs.coerceAtLeast(0L)) * 1000L
                    RecognizedWord(
                        text = token,
                        startUs = wordStartUs,
                        endUs = wordStartUs + word.durationMs.coerceAtLeast(100L) * 1000L,
                        confidence = 1f,
                    )
                }
                RecognizedUtterance(
                    text = text,
                    startUs = startUs,
                    endUs = endUs.coerceAtLeast(startUs),
                    words = words,
                )
            }
            onProgress(RecognitionProgress(1f, utterances.size))
            SpeechRecognitionResult(providerId = id, languageTag = language, utterances = utterances)
        } finally {
            wav.delete()
        }
    }

    private suspend fun writeWav(wav: File, pcm: SpeechSource.Pcm, targetRate: Int): Long {
        var written = 0L
        RandomAccessFile(wav, "rw").use { raf ->
            raf.seek(44)
            val resampler = com.ahstudio.captions.audio.StreamingLinearResampler(pcm.sampleRateHz, targetRate)
            pcm.chunks.collect { chunk ->
                currentCoroutineContext().ensureActive()
                resampler.updateSourceRate(chunk.sampleRateHz)
                val samples = if (chunk.sampleRateHz == targetRate) chunk.samples else resampler.process(chunk.samples)
                val buffer = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                for (sample in samples) {
                    buffer.putShort((sample.coerceIn(-1f, 1f) * 32767f).toInt().toShort())
                }
                val bytes = buffer.array()
                raf.write(bytes)
                written += bytes.size
            }
            raf.seek(0)
            raf.write(wavHeader(written.toInt(), targetRate))
        }
        return if (written <= 0) 0L else written / 2 * 1000L / targetRate
    }

    private fun wavHeader(dataLen: Int, sampleRate: Int): ByteArray {
        val byteRate = sampleRate * 2
        val buffer = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray())
        buffer.putInt(36 + dataLen)
        buffer.put("WAVE".toByteArray())
        buffer.put("fmt ".toByteArray())
        buffer.putInt(16)
        buffer.putShort(1)
        buffer.putShort(1)
        buffer.putInt(sampleRate)
        buffer.putInt(byteRate)
        buffer.putShort(2)
        buffer.putShort(16)
        buffer.put("data".toByteArray())
        buffer.putInt(dataLen)
        return buffer.array()
    }
}
