package com.ahstudio.captions.recognition.providers

import android.content.Context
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
import com.ahstudio.captions.recognition.RecognizedWord
import com.ahstudio.captions.recognition.SpeechRecognitionResult
import com.ahstudio.captions.recognition.SpeechSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.min

/**
 * Primary 100% offline speech recognition engine powered by native C/C++ `whisper.cpp` (`libah_whisper.so`).
 *
 * Features:
 * - Zero network usage, zero API keys, 99-language multilingual support (Urdu, English, Hindi, Arabic, Chinese, Spanish, etc.).
 * - Prewarmed singleton `whisper_context` loaded from the SINGLE bundled model in uncompressed
 *   APK assets (`AAssetManager`): `assets/captions/models/ggml-tiny-q5_1.bin`.
 * - VAD speech-island slicing with full encoder context and native beam decoding.
 * - Native single-pass `Any -> English` speech translation (`options.translateToEnglish = true`).
 * - Per-slice heartbeat (progress never looks frozen) + watchdog (a pathological run is aborted
 *   with a readable error instead of hanging for minutes).
 */
class OfflineWhisperSpeechEngine(
  private val context: Context
) : PcmSpeechRecognitionEngine {

  override val id: String = PROVIDER_ID
  override val isOffline: Boolean = true

  private val initMutex = Mutex()

  @Volatile
  private var handlePtr: Long = 0L

  @Volatile
  private var loadedModelKey: String? = null

  private val _isPrewarmed = MutableStateFlow(false)
  val isPrewarmed: StateFlow<Boolean> get() = _isPrewarmed

  private val _availability = MutableStateFlow(computeAvailability())
  override val availability: StateFlow<ProviderAvailability> get() = _availability

  override fun refreshAvailability(): ProviderAvailability {
    val current = computeAvailability()
    _availability.value = current
    return current
  }

  override fun supportedLanguages(): Set<String> = SUPPORTED_LANGUAGES

  private sealed class ModelDescriptor(val key: String, val displayLabel: String) {
    class BundledAsset(val assetPath: String) : ModelDescriptor(
      key = "asset:$assetPath",
      displayLabel = assetPath.substringAfterLast('/').substringBeforeLast('.')
    )

    data object None : ModelDescriptor(key = "none", displayLabel = "No Whisper Model")
  }

  private fun modelsDir(): File = File(context.filesDir, MODELS_REL_DIR).apply { mkdirs() }

  /**
   * Single bundled model resolution. Exactly one Whisper model ships with the app
   * (`assets/captions/models/ggml-tiny-q5_1.bin`) — no model picker, no RAM-tier
   * selection, no user-import path: the engine always boots the same lightweight model.
   */
  private fun resolveActiveModelDescriptor(): ModelDescriptor {
    val assetNames = runCatching { context.assets.list(ASSET_MODELS_DIR)?.toList().orEmpty() }.getOrDefault(emptyList())
    val match = BUNDLED_MODEL_CANDIDATES.firstOrNull { it in assetNames }

    if (match != null) {
      return ModelDescriptor.BundledAsset("$ASSET_MODELS_DIR/$match")
    }
    return ModelDescriptor.None
  }

  private fun computeAvailability(): ProviderAvailability {
    if (handlePtr != 0L) return ProviderAvailability.Available
    val desc = resolveActiveModelDescriptor()
    if (desc is ModelDescriptor.None) {
      return ProviderAvailability.Unavailable(
        "Bundled offline Whisper model is missing from this build. Use Android On-Device Speech instead."
      )
    }
    if (!WhisperNativeBridge.ensureLoaded()) {
      return ProviderAvailability.Unavailable("Native offline Whisper library (libah_whisper.so) is unavailable on this ABI.")
    }
    return ProviderAvailability.Available
  }

  /**
   * Preloads `libah_whisper.so` and initializes the singleton `whisper_context` in RAM so
   * tapping **Generate Captions** starts C++ inference with `0 ms` model load latency.
   */
  override suspend fun prewarm(): Boolean = withContext(Dispatchers.IO) {
    runCatching { ensureHandleLoaded() != 0L }.getOrDefault(false)
  }

  fun cancelActive() {
    val ptr = handlePtr
    if (ptr != 0L && WhisperNativeBridge.isLoaded()) {
      WhisperNativeBridge.nativeCancel(ptr)
    }
  }

  private suspend fun ensureHandleLoaded(): Long = initMutex.withLock {
    val desc = resolveActiveModelDescriptor()
    if (desc is ModelDescriptor.None) {
      refreshAvailability()
      return@withLock 0L
    }
    if (handlePtr != 0L && loadedModelKey == desc.key) {
      _isPrewarmed.value = true
      return@withLock handlePtr
    }
    if (!WhisperNativeBridge.ensureLoaded()) {
      refreshAvailability()
      return@withLock 0L
    }
    if (handlePtr != 0L) {
      WhisperNativeBridge.nativeFree(handlePtr)
      handlePtr = 0L
      loadedModelKey = null
    }

    val newPtr = when (desc) {
      is ModelDescriptor.BundledAsset -> {
        val verified = context.assets.open(desc.assetPath).buffered().use {
          WhisperModelPackageValidator.computeSha256Hex(it)
        } == WhisperModelPackageValidator.EXPECTED_BUNDLED_MODEL_SHA256
        if (!verified) {
          throw CaptionEngineException.RecognitionFailed("Bundled Whisper model checksum mismatch; reinstall a verified build.")
        }
        val directPtr = WhisperNativeBridge.nativeInitFromAsset(context.assets, desc.assetPath)
        if (directPtr != 0L) {
          directPtr
        } else {
          // Fallback if asset was compressed in a custom packaging setup: materialize once into filesDir
          val fallbackFile = File(modelsDir(), desc.assetPath.substringAfterLast('/'))
          if (!WhisperModelPackageValidator.verifyProductionModelFile(fallbackFile).isValidProductionMultilingualModel) {
            runCatching {
              context.assets.open(desc.assetPath).use { input ->
                FileOutputStream(fallbackFile).use { output -> input.copyTo(output) }
              }
            }
          }
          if (WhisperModelPackageValidator.verifyProductionModelFile(fallbackFile).isValidProductionMultilingualModel) {
            WhisperNativeBridge.nativeInitFromFile(fallbackFile.absolutePath)
          } else {
            0L
          }
        }
      }
      ModelDescriptor.None -> 0L
    }

    handlePtr = newPtr
    loadedModelKey = if (newPtr != 0L) desc.key else null
    _isPrewarmed.value = newPtr != 0L
    _availability.value = if (newPtr != 0L) {
      ProviderAvailability.Available
    } else {
      ProviderAvailability.Failed("Failed to initialize offline Whisper model (${desc.displayLabel}).")
    }
    newPtr
  }

  override suspend fun transcribe(
    source: SpeechSource,
    options: RecognitionOptions,
    onProgress: (RecognitionProgress) -> Unit
  ): SpeechRecognitionResult = withContext(Dispatchers.Default) {
    val pcm = source as? SpeechSource.Pcm
      ?: throw CaptionEngineException.RecognitionFailed("Unsupported speech source for OfflineWhisperSpeechEngine")

    // Collect & preprocess incoming PCM chunks into a contiguous 16 kHz float buffer.
    // The Whisper feed keeps natural levels (2x gain cap); the VAD view keeps the legacy
    // boost so quiet mic audio still crosses the energy floor.
    val prepFeed = AudioPreprocessor(maxGain = 2.0f)
    val prep = AudioPreprocessor()
    val vad = EnergyVad()
    val resampler = com.ahstudio.captions.audio.StreamingLinearResampler(pcm.sampleRateHz, WHISPER_RATE)
    var buf = FloatArray(WHISPER_RATE * 10)
    var totalSamples = 0
    val regions = ArrayList<SpeechRegion>()

    pcm.chunks.collect { raw ->
      currentCoroutineContext().ensureActive()
      resampler.updateSourceRate(raw.sampleRateHz)
      val rateAdjusted = if (raw.sampleRateHz == WHISPER_RATE) {
        raw
      } else {
        AudioChunk(
          samples = resampler.process(raw.samples),
          startMicros = raw.startMicros,
          sampleRateHz = WHISPER_RATE
        )
      }
      val feed = prepFeed.process(rateAdjusted)
      val clean = prep.process(rateAdjusted)
      if (totalSamples + feed.samples.size > buf.size) {
        buf = buf.copyOf(max(buf.size * 2, totalSamples + feed.samples.size))
      }
      System.arraycopy(feed.samples, 0, buf, totalSamples, feed.samples.size)
      val offsetUs = (totalSamples.toLong() * 1_000_000L) / WHISPER_RATE
      totalSamples += feed.samples.size
      for (r in vad.analyze(clean.samples, WHISPER_RATE)) {
        regions += SpeechRegion(offsetUs + r.startMicros, offsetUs + r.endMicros)
      }
    }

    val fullPcm = if (totalSamples == buf.size) buf else buf.copyOf(totalSamples)
    transcribePreloadedPcm(
      samples = fullPcm,
      sampleRateHz = WHISPER_RATE,
      speechRegions = regions,
      options = options,
      onProgress = onProgress
    )
  }

  override suspend fun transcribePreloadedPcm(
    samples: FloatArray,
    sampleRateHz: Int,
    speechRegions: List<SpeechRegion>,
    options: RecognitionOptions,
    onProgress: (RecognitionProgress) -> Unit
  ): SpeechRecognitionResult = withContext(Dispatchers.Default) {
    currentCoroutineContext().ensureActive()
    val ptr = withContext(Dispatchers.IO) { ensureHandleLoaded() }
    if (ptr == 0L) {
      val reason = (availability.value as? ProviderAvailability.Unavailable)?.reason
        ?: (availability.value as? ProviderAvailability.Failed)?.message
        ?: "Offline Whisper model is not loaded."
      throw CaptionEngineException.RecognitionUnavailable(reason)
    }

    val pcm16k = if (sampleRateHz == WHISPER_RATE) {
      samples
    } else {
      LinearResampler(sampleRateHz, WHISPER_RATE).process(samples)
    }

    val requestedTag = CaptionLanguages.tag(LanguageTag.baseOf(options.languageTag))
    if (pcm16k.isEmpty()) {
      return@withContext SpeechRecognitionResult(
        providerId = id,
        languageTag = if (requestedTag == "auto") "en" else requestedTag,
        utterances = emptyList()
      )
    }

    val effectiveRegions = if (speechRegions.isNotEmpty()) {
      speechRegions
    } else {
      EnergyVad().analyze(pcm16k, WHISPER_RATE)
    }
    val slices = VadSpeechChunker.buildSlices(pcm16k, WHISPER_RATE, effectiveRegions)
      .ifEmpty {
        // VAD is advisory. Failure must not discard quiet speech, tails, or short clips.
        VadSpeechChunker.buildSlices(
          pcm16k, WHISPER_RATE,
          listOf(SpeechRegion(0L, pcm16k.size.toLong() * 1_000_000L / WHISPER_RATE))
        )
      }

    val numThreads = optimalWhisperThreads()
    val totalSpeechSamples = slices.sumOf { it.lengthSamples }.coerceAtLeast(1)
    val isMultilingual = WhisperNativeBridge.nativeIsMultilingual(ptr)
    if (!isMultilingual && requestedTag !in setOf("auto", "en")) {
      throw CaptionEngineException.RecognitionFailed("Selected language requires a multilingual Whisper model.")
    }
    // Per-slice time budget for the bundled tiny model: generous enough that slow-but-working
    // devices always finish, finite enough that no run can ever spin for 10 minutes on a 10 s
    // clip again.
    val watchdogBaseMs = 90_000L
    val watchdogPerSecondMs = 12_000L

    // Detect once from the longest island only when auto was selected.
    var fallbackAutoLang = "en"
    if (requestedTag == "auto" && isMultilingual) {
      val probeSlice = slices.maxByOrNull { it.lengthSamples } ?: slices.first()
      val probeEnd = min(probeSlice.endSample, probeSlice.startSample + WHISPER_RATE * 6)
      val probeSamples = pcm16k.copyOfRange(probeSlice.startSample, probeEnd)
      val detected = WhisperNativeBridge.nativeDetectLanguage(ptr, probeSamples, numThreads).trim()
      if (detected.isNotBlank() && detected != "auto") {
        fallbackAutoLang = detected
      }
    }

    val allUtterances = ArrayList<RecognizedUtterance>(slices.size * 2)
    var processedSpeechSamples = 0
    val langSampleWeights = HashMap<String, Int>()
    var lastSliceLang = fallbackAutoLang

    try {
      for (slice in slices) {
        currentCoroutineContext().ensureActive()
        val sliceSamples = pcm16k.copyOfRange(slice.startSample, slice.endSample)
        val baseSamplesDone = processedSpeechSamples

        // Atomic because the watchdog runs on a different Default-dispatcher thread while the
        // parent thread is blocked inside the JNI whisper_full call.
        val lastFractionPercent = java.util.concurrent.atomic.AtomicInteger(
          ((baseSamplesDone.toFloat() / totalSpeechSamples) * 10_000f).toInt()
        )
        val callback = object : WhisperProgressCallback {
          override fun onProgress(percent: Int) {
            val chunkFrac = (percent.coerceIn(0, 100) / 100f) * slice.lengthSamples
            val overall = ((baseSamplesDone + chunkFrac) / totalSpeechSamples).coerceIn(0.02f, 0.99f)
            lastFractionPercent.set((overall * 10_000f).toInt())
            onProgress(RecognitionProgress(overall, allUtterances.size))
          }
        }

        // Explicit language selection: for "auto", the language detected ONCE from the longest
        // speech island (fallbackAutoLang) is LOCKED for every slice of this run. Re-detecting
        // per slice made a quantized tiny model flip between ur/hi/ar mid-clip, producing
        // mixed-script output. Explicit Urdu/Hindi requests remain fixed throughout inference.
        val sliceLangArg = when {
          !isMultilingual -> "en"
          requestedTag != "auto" -> requestedTag
          else -> fallbackAutoLang
        }

        // Watchdog + heartbeat. whisper.cpp only fires the JNI progress callback once per
        // ~30 s decode window, so a 10 s clip reports 0% for the entire run and the UI looks
        // frozen. The heartbeat below nudges the bar forward every 2 s (monotonic, capped at
        // this slice's ceiling) so the user always sees life; the watchdog aborts a run that
        // grossly exceeds any realistic decode time instead of hanging forever.
        val sliceCeiling = ((baseSamplesDone + slice.lengthSamples).toFloat() / totalSpeechSamples)
          .coerceIn(0.02f, 0.985f)
        val sliceSeconds = slice.lengthSamples.toFloat() / WHISPER_RATE
        val watchdogBudgetMs = watchdogBaseMs + (sliceSeconds * watchdogPerSecondMs).toLong()
        val watchdogDone = java.util.concurrent.atomic.AtomicBoolean(false)
        val watchdogAborted = java.util.concurrent.atomic.AtomicBoolean(false)
        val watchdog = launch(start = CoroutineStart.UNDISPATCHED) {
          var waitedMs = 0L
          while (waitedMs < watchdogBudgetMs) {
            delay(2_000L)
            waitedMs += 2_000L
            if (watchdogDone.get()) return@launch
            val nudged = (lastFractionPercent.get() / 10_000f + 0.01f)
              .coerceIn(0.02f, minOf(sliceCeiling, 0.985f))
            lastFractionPercent.set((nudged * 10_000f).toInt())
            onProgress(RecognitionProgress(nudged, allUtterances.size))
          }
          watchdogAborted.set(true)
          WhisperNativeBridge.nativeCancel(ptr)
        }

        val rawJson = try {
          WhisperNativeBridge.nativeTranscribe(
            handlePtr = ptr,
            samples = sliceSamples,
            numThreads = numThreads,
            language = sliceLangArg,
            translate = options.translateToEnglish,
            wordTimestamps = options.wordTimestamps,
            maxSegmentChars = options.maxSegmentChars,
            progressCallback = callback
          )
        } finally {
          watchdogDone.set(true)
          watchdog.cancel()
        }
        if (watchdogAborted.get()) {
          throw CaptionEngineException.RecognitionFailed(
            "Offline recognition exceeded its ${"%d".format(watchdogBudgetMs / 1000)}s safety limit on this device. " +
              "Free up RAM (close background apps) and retry — the engine aborts stuck runs instead of hanging."
          )
        }

        val parsed = WhisperResultParser.parse(rawJson, chunkOffsetUs = slice.startOffsetUs)
        if (parsed.language.isNotBlank()) {
          lastSliceLang = parsed.language
          if (parsed.segments.isNotEmpty()) {
            langSampleWeights[parsed.language] = (langSampleWeights[parsed.language] ?: 0) + slice.lengthSamples
          }
        }
        for (seg in parsed.segments) {
          val words = if (seg.words.isNotEmpty()) {
            seg.words.map { w ->
              RecognizedWord(
                text = w.word,
                startUs = w.startUs,
                endUs = w.endUs,
                confidence = w.confidence
              )
            }
          } else {
            null
          }
          allUtterances += RecognizedUtterance(
            text = seg.text,
            startUs = seg.startUs,
            endUs = seg.endUs,
            words = words
          )
        }

        processedSpeechSamples += slice.lengthSamples
        onProgress(
          RecognitionProgress(
            fraction = (processedSpeechSamples.toFloat() / totalSpeechSamples).coerceIn(0.05f, 1f),
            utterancesSoFar = allUtterances.size
          )
        )
      }
    } catch (ce: CancellationException) {
      WhisperNativeBridge.nativeCancel(ptr)
      throw ce
    }

    val dominantAutoLang = langSampleWeights.maxByOrNull { it.value }?.key ?: fallbackAutoLang
    val finalLanguage = if (requestedTag == "auto") dominantAutoLang else requestedTag

    onProgress(RecognitionProgress(1f, allUtterances.size))
    SpeechRecognitionResult(
      providerId = id,
      languageTag = if (options.translateToEnglish) "en" else finalLanguage,
      utterances = allUtterances
    )
  }

  private fun optimalWhisperThreads(): Int {
    val cores = Runtime.getRuntime().availableProcessors()
    return when {
      cores >= 8 -> 5 // Big/mid performance cores on ARM big.LITTLE; oversubscribing hurts more than helps
      cores >= 4 -> 4
      else -> max(2, cores)
    }
  }

  companion object {
    const val PROVIDER_ID = "offline-whisper"
    private const val WHISPER_RATE = 16_000
    private const val MODELS_REL_DIR = "captions/models"
    const val ASSET_MODELS_DIR = "captions/models"
    const val MIN_VALID_MODEL_BYTES = 5_000_000L

    val BUNDLED_MODEL_CANDIDATES: List<String> get() = WhisperModelPackageValidator.BUNDLED_MODEL_CANDIDATES

    private val SUPPORTED_LANGUAGES = setOf(
      "*", "auto",
      "en", "ur", "hi", "ar", "zh", "es", "fr", "de", "ja", "ko",
      "pt", "it", "tr", "ru", "id", "bn", "pa", "ps", "fa", "nl",
      "pl", "uk", "vi", "th", "ms", "ta", "te", "mr", "gu"
    )

    fun isValidGgmlHeader(header: ByteArray, length: Int = header.size): Boolean =
      WhisperModelPackageValidator.isValidGgmlHeader(header, length)

    fun hasValidGgmlMagic(file: File): Boolean =
      WhisperModelPackageValidator.hasValidGgmlMagic(file)
  }
}
