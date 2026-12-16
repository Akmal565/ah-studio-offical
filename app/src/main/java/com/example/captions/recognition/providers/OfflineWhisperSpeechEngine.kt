package com.ahstudio.captions.recognition.providers

import com.ahstudio.captions.audio.AudioChunk
import com.ahstudio.captions.audio.AudioPreprocessor
import com.ahstudio.captions.audio.EnergyVad
import com.ahstudio.captions.audio.LinearResampler
import com.ahstudio.captions.audio.SpeechRegion
import com.ahstudio.captions.core.errors.CaptionEngineException
import com.ahstudio.captions.core.language.LanguageTag
import com.ahstudio.captions.model.WhisperModelVariant
import com.ahstudio.captions.recognition.CaptionLanguages
import com.ahstudio.captions.recognition.PcmSpeechRecognitionEngine
import com.ahstudio.captions.recognition.ProviderAvailability
import com.ahstudio.captions.recognition.RecognitionOptions
import com.ahstudio.captions.recognition.RecognitionProgress
import com.ahstudio.captions.recognition.RecognizedUtterance
import com.ahstudio.captions.recognition.RecognizedWord
import com.ahstudio.captions.recognition.SpeechRecognitionResult
import com.ahstudio.captions.recognition.SpeechSource
import com.ahstudio.captions.recognition.WhisperLoopDetector
import com.ahstudio.captions.recognition.WhisperArtifactFilter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max
import kotlin.math.min

/**
 * Offline speech recognition backed by native `whisper.cpp` (`libah_whisper.so`).
 * The verified, downloaded multilingual Whisper Small file is the only production model.
 * Multilingual model support does not guarantee language identification or transcript accuracy.
 * - VAD speech-island slicing with full encoder context and native beam decoding.
 * - Native single-pass `Any -> English` speech translation (`options.translateToEnglish = true`).
 * - Degenerate repetition loops trigger one sampling re-decode of that slice (recovery decode),
 *   mirroring the web prototype's flagged loop retry.
 * - No short per-slice deadline: slow inference is not silently discarded. Progress is real.
 */
class OfflineWhisperSpeechEngine : PcmSpeechRecognitionEngine {

  /** Model attached by [com.ahstudio.captions.model.WhisperSmallModelManager] after on-disk verification. */
  private data class AttachedModel(val variant: WhisperModelVariant, val file: File)

  @Volatile private var attached: AttachedModel? = null
  @Volatile private var smallValidated = false
  override val supportsEnglishTranslation: Boolean = true
  override val isOffline: Boolean = true

  /**
   * Provider identity derived from the attached model's quantization and checksum prefix, so
   * recognition-cache keys are isolated per model variant automatically.
   */
  override val id: String
    get() = attached?.let { "offline-whisper-small-${it.variant.quantTag}-${it.variant.sha256.take(8)}" }
      ?: UNATTACHED_PROVIDER_ID

  private val initMutex = Mutex()
  // Protects cancellation from racing a native handle free.
  private val pointerLock = Any()

  /** CP-11: detected big-core count, probed once per process from cpufreq (null = probe failed). */
  @Volatile private var cachedBigCoreCount: Int? = null

  @Volatile
  private var handlePtr: Long = 0L

  private val _availability = MutableStateFlow(computeAvailability())
  override val availability: StateFlow<ProviderAvailability> get() = _availability

  override fun refreshAvailability(): ProviderAvailability {
    val current = computeAvailability()
    _availability.value = current
    return current
  }

  override fun supportedLanguages(): Set<String> = SUPPORTED_LANGUAGES

  private fun computeAvailability(): ProviderAvailability = when {
    !smallValidated || handlePtr == 0L -> ProviderAvailability.Unavailable(
      "Whisper Small is not ready. Open Auto Captions to download or retry the model."
    )
    else -> ProviderAvailability.Available
  }

  override suspend fun prewarm(): Boolean = smallValidated && handlePtr != 0L

  /**
   * Registers the verified model file this engine must load. Called by the model manager before
   * [initializeVerifiedSmall]; replaces any previous attachment and resets validation state.
   */
  internal fun attachModel(variant: WhisperModelVariant, file: File) {
    synchronized(pointerLock) {
      attached = AttachedModel(variant, file)
      smallValidated = false
    }
    refreshAvailability()
  }

  /** Only called after repository checksum verification. A real native inference must succeed
   * before this provider becomes selectable. Silence need not yield a transcript.
   * [onStep] reports the model-load sub-phases so the install screen shows real work instead of
   * a silent multi-second wait between "downloaded" and "ready". */
  internal suspend fun initializeVerifiedSmall(onStep: (String) -> Unit = {}) = withContext(Dispatchers.IO) {
    val attachedNow = attached
    check(attachedNow != null) { "No verified model attached; attach a catalogue variant before initialization." }
    onStep("Loading Whisper Small model into memory…")
    val ptr = ensureHandleLoaded()
    check(ptr != 0L) { "Whisper Small could not be loaded on this device." }
    try {
      currentCoroutineContext().ensureActive()
      check(WhisperNativeBridge.nativeIsMultilingual(ptr)) { "Whisper Small model is not multilingual." }
      currentCoroutineContext().ensureActive()
      onStep("Warming up on-device inference…")
      // Warmup inference on the real thread budget (the fixed 2-thread call left the gate
      // noticeably slower than production runs on big.LITTLE devices).
      val json = WhisperNativeBridge.nativeTranscribeEx(
        ptr, FloatArray(17_600), optimalWhisperThreads(), "en", false, false, 0, 1, 1, TEMPERATURE_STRICT, null
      )
      val parsed = org.json.JSONObject(json)
      check(parsed.has("language") && parsed.optJSONArray("segments") != null) { "Whisper Small inference returned an invalid result." }
      currentCoroutineContext().ensureActive()
      smallValidated = true
      refreshAvailability()
    } catch (e: Throwable) {
      smallValidated = false
      withContext(kotlinx.coroutines.NonCancellable) {
        initMutex.withLock {
          synchronized(pointerLock) {
            if (handlePtr == ptr) {
              handlePtr = 0L
              WhisperNativeBridge.nativeFree(ptr)
            }
          }
        }
      }
      currentCoroutineContext().ensureActive()
      throw e
    }
  }

  internal fun deactivateSmall() {
    smallValidated = false
    refreshAvailability()
  }

  fun cancelActive() {
    synchronized(pointerLock) {
      val ptr = handlePtr
      if (ptr != 0L && WhisperNativeBridge.isLoaded()) WhisperNativeBridge.nativeCancel(ptr)
    }
  }

  private suspend fun ensureHandleLoaded(): Long = initMutex.withLock {
    if (handlePtr != 0L) return@withLock handlePtr
    val attachedNow = attached
    if (attachedNow == null || !attachedNow.file.isFile || !WhisperNativeBridge.ensureLoaded()) return@withLock 0L
    val newPtr = WhisperNativeBridge.nativeInitFromFile(attachedNow.file.absolutePath)
    synchronized(pointerLock) { handlePtr = newPtr }
    _availability.value = if (newPtr != 0L) ProviderAvailability.Processing
      else ProviderAvailability.Failed("Failed to initialize Whisper Small on this device.")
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
    if (!smallValidated) {
      throw CaptionEngineException.RecognitionUnavailable("Whisper Small has not passed model verification and initialization.")
    }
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
    // Detect once from the longest island only when auto was selected.
    var fallbackAutoLang = "en"
    if (requestedTag == "auto" && isMultilingual) {
      val probeSlice = slices.maxByOrNull { it.lengthSamples } ?: slices.first()
      val probeEnd = min(probeSlice.endSample, probeSlice.startSample + WHISPER_RATE * 6)
      val probeSamples = pcm16k.copyOfRange(probeSlice.startSample, probeEnd)
      onProgress(RecognitionProgress(0f, 0, "Detecting speech language…"))
      val detected = try {
        WhisperNativeBridge.nativeDetectLanguage(ptr, probeSamples, numThreads).trim()
      } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        throw CaptionEngineException.RecognitionFailed("Language detection failed; choose the spoken language and retry.", e)
      }
      currentCoroutineContext().ensureActive()
      if (detected.isNotBlank() && detected != "auto") {
        fallbackAutoLang = detected
      }
    }

    val allUtterances = ArrayList<RecognizedUtterance>(slices.size * 2)
    var processedSpeechSamples = 0
    val langSampleWeights = HashMap<String, Int>()
    var lastSliceLang = fallbackAutoLang
    var loopRetriedWindows = 0

    try {
      for ((sliceIndex, slice) in slices.withIndex()) {
        currentCoroutineContext().ensureActive()
        val sliceSamples = pcm16k.copyOfRange(slice.startSample, slice.endSample)
        val baseSamplesDone = processedSpeechSamples
        // CP-04: the last section is where the run spends its longest uninterrupted stretch;
        // a meaningful stage instead of the same "Transcribing section N/N" wording tells the
        // user exactly what is happening (the old label read as a frozen 80-93% bar).
        val sliceStage = if (sliceIndex == slices.lastIndex) {
          "Finishing last audio section…"
        } else {
          "Transcribing section ${sliceIndex + 1}/${slices.size}…"
        }
        onProgress(RecognitionProgress(baseSamplesDone.toFloat() / totalSpeechSamples, allUtterances.size, sliceStage))

        val callback = object : WhisperProgressCallback {
          override fun onProgress(percent: Int) {
            val chunkFrac = (percent.coerceIn(0, 100) / 100f) * slice.lengthSamples
            val overall = ((baseSamplesDone + chunkFrac) / totalSpeechSamples).coerceIn(0f, 1f)
            onProgress(RecognitionProgress(overall, allUtterances.size, sliceStage))
          }
        }

        // Explicit language selection: for "auto", the language detected ONCE from the longest
        // speech island (fallbackAutoLang) is LOCKED for every slice of this run. Re-detecting
        // per slice can make a multilingual model flip between ur/hi/ar mid-clip, producing
        // mixed-script output. Explicit Urdu/Hindi requests remain fixed throughout inference.
        val sliceLangArg = when {
          !isMultilingual -> "en"
          requestedTag != "auto" -> requestedTag
          else -> fallbackAutoLang
        }

        // A full-context Small encoder/decoder may take minutes on low-end devices. Wall-clock
        // deadlines based on audio length abort valid work; only an explicit cancellation or a
        // real native error terminates this slice. Never commit a partially processed run.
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
        } catch (e: Exception) {
          currentCoroutineContext().ensureActive()
          throw CaptionEngineException.RecognitionFailed(
            "Whisper Small could not transcribe section ${sliceIndex + 1}/${slices.size}. No incomplete captions were saved. Try again after closing other apps.", e
          )
        }
        currentCoroutineContext().ensureActive()

        var parsed = WhisperResultParser.parse(rawJson, chunkOffsetUs = slice.startOffsetUs)

        // Degenerate decoder loop guard (port of the prototype's flagged retry): re-decode the
        // slice once with fixed-temperature sampling, which breaks repetition lock-in. The
        // retried text is only adopted when the recovery decode actually produced content.
        if (WhisperLoopDetector.looksLooped(parsed.segments.joinToString(" ") { it.text })) {
          loopRetriedWindows++
          val retryStage = "Re-decoding section ${sliceIndex + 1}/${slices.size} (repeated text detected)…"
          onProgress(RecognitionProgress(baseSamplesDone.toFloat() / totalSpeechSamples, allUtterances.size, retryStage))
          val retryJson = try {
            WhisperNativeBridge.nativeTranscribeEx(
              handlePtr = ptr,
              samples = sliceSamples,
              numThreads = numThreads,
              language = sliceLangArg,
              translate = options.translateToEnglish,
              wordTimestamps = options.wordTimestamps,
              maxSegmentChars = options.maxSegmentChars,
              beamSize = 2,
              maxTokens = 0,
              temperature = LOOP_RECOVERY_TEMPERATURE,
              progressCallback = callback
            )
          } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            throw CaptionEngineException.RecognitionFailed(
              "Whisper Small could not re-decode section ${sliceIndex + 1}/${slices.size}. No incomplete captions were saved.", e
            )
          }
          currentCoroutineContext().ensureActive()
          val retryParsed = WhisperResultParser.parse(retryJson, chunkOffsetUs = slice.startOffsetUs)
          if (retryParsed.segments.isNotEmpty()) {
            parsed = retryParsed
          }
        }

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
            fraction = (processedSpeechSamples.toFloat() / totalSpeechSamples).coerceIn(0f, 1f),
            utterancesSoFar = allUtterances.size,
            stage = sliceStage
          )
        )
      }
    } catch (ce: CancellationException) {
      WhisperNativeBridge.nativeCancel(ptr)
      throw ce
    }

    // Junk-word cleanup before anything downstream sees the transcript: non-speech decoder
    // markers ([Music], ♪, "..." variants) and known silence hallucinations ("Thank you.",
    // "Subscribe to my channel", …) over audio VAD found no speech in. Utterance-level
    // filtering keeps text and word timestamps perfectly consistent. Real speech — including
    // a genuine spoken "thank you" — always survives (see WhisperArtifactFilter docs).
    val spokenUtterances = WhisperArtifactFilter.filterUtterances(allUtterances, effectiveRegions)

    val dominantAutoLang = langSampleWeights.maxByOrNull { it.value }?.key ?: fallbackAutoLang
    val finalLanguage = if (requestedTag == "auto") dominantAutoLang else requestedTag

    onProgress(RecognitionProgress(1f, spokenUtterances.size))
    SpeechRecognitionResult(
      providerId = id,
      languageTag = if (options.translateToEnglish) "en" else finalLanguage,
      utterances = spokenUtterances,
      loopRetriedWindows = loopRetriedWindows
    )
  }

  /**
   * CP-11: whisper.cpp decode latency is bounded by the SLOWEST thread in the parallel section.
   * On ARM big.LITTLE-style SoCs an 8+ core device usually exposes only 2-4 performance ("big")
   * cores — the old fixed "5 threads for 8+ cores" policy scheduled the 5th thread onto a
   * LITTLE core and the whole parallel decode then waited on it. Budget instead from the actual
   * big-core tier: probe each core's maximum frequency from cpufreq (once per process, cached)
   * and cap at 4 decode threads. When the kernel hides per-core frequencies or the SoC is
   * homogeneous (all cores equal, no tiers to budget around), fall back to the conservative
   * core-count heuristic — still capped at 4 for 8+ cores, which is big.LITTLE-safe everywhere.
   * This stays a real hardware-derived heuristic; nothing here is a hardcoded device table.
   */
  private fun optimalWhisperThreads(): Int {
    val cores = Runtime.getRuntime().availableProcessors()
    val bigCores = cachedBigCoreCount ?: detectBigCoreCount()?.also { cachedBigCoreCount = it }
    return when {
      // Heterogeneous SoC: one thread per big core, bounded to [2, 4] and to the real core count.
      bigCores != null -> bigCores.coerceIn(2, 4).coerceAtMost(cores)
      cores >= 8 -> 4 // was 5: the 5th thread landed on a LITTLE core on big.LITTLE devices
      cores >= 4 -> 4
      else -> max(2, cores)
    }
  }

  /**
   * Big-core count from `/sys/devices/system/cpu/cpuN/cpufreq/cpuinfo_max_freq`, or null when
   * the frequencies are unavailable or the cluster is homogeneous (no big.LITTLE tiers).
   */
  private fun detectBigCoreCount(): Int? {
    val cores = Runtime.getRuntime().availableProcessors()
    return try {
      val freqs = ArrayList<Long>(cores)
      for (i in 0 until cores) {
        val f = File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq")
        if (f.isFile) f.readText().trim().toLongOrNull()?.let { if (it > 0) freqs.add(it) }
      }
      // Need honest coverage of the cluster; otherwise fall back to the core-count heuristic.
      if (freqs.size * 2 < cores) return null
      val maxFreq = freqs.maxOrNull() ?: return null
      val minFreq = freqs.minOrNull() ?: return null
      // Homogeneous cluster (frequencies within 10%): no big.LITTLE tiers to budget around.
      if (maxFreq - minFreq < maxFreq / 10) return null
      // Cores within 20% of the fastest core count as the big tier. This covers the common
      // splits: 1x Cortex-X + 3x mid cores at ~83% of the X core (tier = 4), 4x big + 4x LITTLE
      // (tier = 4) and 2x big + 6x LITTLE mid-SoCs (tier = 2).
      val threshold = maxFreq * 4 / 5
      freqs.count { it >= threshold }.takeIf { it in 1..cores }
    } catch (t: Throwable) {
      null
    }
  }

  companion object {
    /** Identity before the manager attaches a verified model file. Never a selectable state. */
    const val UNATTACHED_PROVIDER_ID = "offline-whisper-small-unattached"
    /** Fixed sampling temperature for the loop-recovery re-decode (breaks repetition lock-in). */
    const val LOOP_RECOVERY_TEMPERATURE = 0.6
    /** Strict decoding used by the initialization self-inference gate. */
    const val TEMPERATURE_STRICT = 0.0
    private const val WHISPER_RATE = 16_000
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
