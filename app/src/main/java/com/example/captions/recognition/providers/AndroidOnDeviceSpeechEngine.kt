package com.ahstudio.captions.recognition.providers

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.ahstudio.captions.audio.AudioChunk
import com.ahstudio.captions.audio.AudioPreprocessor
import com.ahstudio.captions.audio.EnergyVad
import com.ahstudio.captions.audio.LinearResampler
import com.ahstudio.captions.audio.SpeechRegion
import com.ahstudio.captions.core.errors.CaptionEngineException
import com.ahstudio.captions.core.language.LanguageTag
import com.ahstudio.captions.recognition.CaptionLanguages
import com.ahstudio.captions.recognition.PcmSpeechRecognitionEngine
import com.ahstudio.captions.recognition.ProviderAvailability
import com.ahstudio.captions.recognition.RecognitionOptions
import com.ahstudio.captions.recognition.RecognitionProgress
import com.ahstudio.captions.recognition.RecognizedUtterance
import com.ahstudio.captions.recognition.SpeechRecognitionResult
import com.ahstudio.captions.recognition.SpeechSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max

/**
 * Secondary 100% offline speech recognizer backed by Android 13+ (API 33+)
 * `SpeechRecognizer.createOnDeviceSpeechRecognizer` + `EXTRA_AUDIO_SOURCE` PCM pipe.
 *
 * Used automatically whenever no bundled/imported Whisper `.bin` model is present on a device
 * that ships Android System Intelligence / Google Speech Services offline packs.
 */
class AndroidOnDeviceSpeechEngine(
  private val context: Context
) : PcmSpeechRecognitionEngine {

  override val id: String = PROVIDER_ID
  override val isOffline: Boolean = true

  private val _availability = MutableStateFlow(computeAvailability())
  override val availability: StateFlow<ProviderAvailability> get() = _availability

  override fun refreshAvailability(): ProviderAvailability {
    val current = computeAvailability()
    _availability.value = current
    return current
  }

  private fun computeAvailability(): ProviderAvailability {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
      return ProviderAvailability.Unavailable(
        "Android On-Device audio-pipe SpeechRecognizer requires Android 13+ (use Offline Whisper on Android 7–12)."
      )
    }
    val supported = runCatching {
      SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
    }.getOrDefault(false)
    return if (supported) {
      ProviderAvailability.Available
    } else {
      ProviderAvailability.Unavailable("Android on-device speech recognition pack is not installed on this device.")
    }
  }

  override fun supportedLanguages(): Set<String> =
    setOf("*", "auto", "en", "ur", "hi", "ar", "zh", "es", "fr", "de", "ja", "ko", "pt", "it")

  override suspend fun transcribe(
    source: SpeechSource,
    options: RecognitionOptions,
    onProgress: (RecognitionProgress) -> Unit
  ): SpeechRecognitionResult = withContext(Dispatchers.Default) {
    val pcm = source as? SpeechSource.Pcm
      ?: throw CaptionEngineException.RecognitionFailed("Unsupported speech source")

    val prep = AudioPreprocessor()
    val vad = EnergyVad()
    val resampler = com.ahstudio.captions.audio.StreamingLinearResampler(pcm.sampleRateHz, SAMPLE_RATE)
    var buf = FloatArray(SAMPLE_RATE * 10)
    var len = 0
    val regions = ArrayList<SpeechRegion>()
    pcm.chunks.collect { raw ->
      currentCoroutineContext().ensureActive()
      resampler.updateSourceRate(raw.sampleRateHz)
      val rateChunk = if (raw.sampleRateHz == SAMPLE_RATE) {
        raw
      } else {
        AudioChunk(
          samples = resampler.process(raw.samples),
          startMicros = raw.startMicros,
          sampleRateHz = SAMPLE_RATE
        )
      }
      val clean = prep.process(rateChunk)
      if (len + clean.samples.size > buf.size) {
        buf = buf.copyOf(max(buf.size * 2, len + clean.samples.size))
      }
      System.arraycopy(clean.samples, 0, buf, len, clean.samples.size)
      val offUs = (len.toLong() * 1_000_000L) / SAMPLE_RATE
      len += clean.samples.size
      for (r in vad.analyze(clean.samples, SAMPLE_RATE)) {
        regions += SpeechRegion(offUs + r.startMicros, offUs + r.endMicros)
      }
    }
    transcribePreloadedPcm(
      samples = if (len == buf.size) buf else buf.copyOf(len),
      sampleRateHz = SAMPLE_RATE,
      speechRegions = regions,
      options = options,
      onProgress = onProgress
    )
  }

  /** Cooperative cancel: checked between recognition slices and before each slice starts. */
  @Volatile
  private var cancelRequested = false

  fun cancelActive() {
    cancelRequested = true
  }

  override suspend fun transcribePreloadedPcm(
    samples: FloatArray,
    sampleRateHz: Int,
    speechRegions: List<SpeechRegion>,
    options: RecognitionOptions,
    onProgress: (RecognitionProgress) -> Unit
  ): SpeechRecognitionResult = withContext(Dispatchers.Default) {
    cancelRequested = false
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
      throw CaptionEngineException.RecognitionUnavailable(
        "Android On-Device audio-pipe SpeechRecognizer requires Android 13+."
      )
    }
    val avail = refreshAvailability()
    if (avail is ProviderAvailability.Unavailable) {
      throw CaptionEngineException.RecognitionUnavailable(avail.reason)
    }

    val pcm16k = if (sampleRateHz == SAMPLE_RATE) {
      samples
    } else {
      LinearResampler(sampleRateHz, SAMPLE_RATE).process(samples)
    }
    val langTag = CaptionLanguages.tag(LanguageTag.baseOf(options.languageTag))
    val bcp47 = toBcp47Locale(langTag)
    val effectiveRegions = if (speechRegions.isNotEmpty()) speechRegions else EnergyVad().analyze(pcm16k, SAMPLE_RATE)
    val slices = VadSpeechChunker.buildSlices(pcm16k, SAMPLE_RATE, effectiveRegions)
    if (slices.isEmpty()) {
      onProgress(RecognitionProgress(1f, 0))
      return@withContext SpeechRecognitionResult(id, if (langTag == "auto") "en" else langTag, emptyList())
    }

    val utterances = ArrayList<RecognizedUtterance>(slices.size)
    for ((idx, slice) in slices.withIndex()) {
      currentCoroutineContext().ensureActive()
      if (cancelRequested) throw kotlinx.coroutines.CancellationException("Auto captions cancelled by user")
      val text = recognizeSliceOfflineApi33(
        sliceSamples = pcm16k.copyOfRange(slice.startSample, slice.endSample),
        bcp47Locale = bcp47
      )?.trim().orEmpty()

      if (text.isNotEmpty()) {
        val sliceDurUs = (slice.lengthSamples.toLong() * 1_000_000L) / SAMPLE_RATE
        utterances += RecognizedUtterance(
          text = text,
          startUs = slice.startOffsetUs,
          endUs = slice.startOffsetUs + sliceDurUs.coerceAtLeast(250_000L),
          words = null // WordTimestampEngine estimates proportional per-word timings downstream
        )
      }
      onProgress(RecognitionProgress((idx + 1).toFloat() / slices.size, utterances.size))
    }

    SpeechRecognitionResult(
      providerId = id,
      languageTag = if (langTag == "auto") "en" else langTag,
      utterances = utterances
    )
  }

  private suspend fun recognizeSliceOfflineApi33(
    sliceSamples: FloatArray,
    bcp47Locale: String?
  ): String? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || sliceSamples.isEmpty()) return null
    val pipe = ParcelFileDescriptor.createPipe()
    val readPfd = pipe[0]
    val writePfd = pipe[1]

    val deferred = CompletableDeferred<String?>()
    val writerJob = kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
      runCatching {
        ParcelFileDescriptor.AutoCloseOutputStream(writePfd).use { out ->
          val byteBuf = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN)
          var i = 0
          while (i < sliceSamples.size) {
            byteBuf.clear()
            val count = minOf(sliceSamples.size - i, byteBuf.capacity() / 2)
            for (k in 0 until count) {
              val clamped = sliceSamples[i + k].coerceIn(-1f, 1f)
              byteBuf.putShort((clamped * 32767f).toInt().toShort())
            }
            out.write(byteBuf.array(), 0, count * 2)
            i += count
          }
          out.flush()
        }
      }
    }

    var recognizer: SpeechRecognizer? = null
    return try {
      withContext(Dispatchers.Main) {
        val sr = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        recognizer = sr
        sr.setRecognitionListener(object : RecognitionListener {
          override fun onReadyForSpeech(params: Bundle?) = Unit
          override fun onBeginningOfSpeech() = Unit
          override fun onRmsChanged(rmsdB: Float) = Unit
          override fun onBufferReceived(buffer: ByteArray?) = Unit
          override fun onEndOfSpeech() = Unit
          override fun onEvent(eventType: Int, params: Bundle?) = Unit
          override fun onPartialResults(partialResults: Bundle?) = Unit
          override fun onError(error: Int) {
            if (!deferred.isCompleted) deferred.complete(null)
          }
          override fun onResults(results: Bundle?) {
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            if (!deferred.isCompleted) deferred.complete(matches?.firstOrNull())
          }
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
          putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
          putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
          if (!bcp47Locale.isNullOrBlank()) {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, bcp47Locale)
          }
          putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, readPfd)
          putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
          putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
          putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, SAMPLE_RATE)
        }
        sr.startListening(intent)
      }
      withTimeoutOrNull(30_000L) { deferred.await() }
    } finally {
      writerJob.cancel()
      runCatching { readPfd.close() }
      runCatching { writePfd.close() }
      withContext(Dispatchers.Main) {
        runCatching { recognizer?.destroy() }
      }
    }
  }

  private fun toBcp47Locale(tag: String): String? = when (tag) {
    "auto" -> null
    "ur" -> "ur-PK"
    "en" -> "en-US"
    "hi" -> "hi-IN"
    "ar" -> "ar-SA"
    "zh" -> "zh-CN"
    "es" -> "es-ES"
    "fr" -> "fr-FR"
    "de" -> "de-DE"
    else -> tag
  }

  companion object {
    const val PROVIDER_ID = "android-on-device"
    private const val SAMPLE_RATE = 16_000
  }
}
