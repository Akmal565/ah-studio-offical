package com.example.captions

import android.net.Uri
import com.ahstudio.captions.audio.AudioChunk
import com.ahstudio.captions.audio.AudioExtractor
import com.ahstudio.captions.audio.AudioInfo
import com.ahstudio.captions.audio.EnergyVad
import com.ahstudio.captions.audio.SpeechRegion
import com.ahstudio.captions.audio.StreamingLinearResampler
import com.ahstudio.captions.engine.AutoCaptionEngine
import com.ahstudio.captions.engine.AutoCaptionOptions
import com.ahstudio.captions.engine.CaptionGenerationState
import com.ahstudio.captions.recognition.PcmSpeechRecognitionEngine
import com.ahstudio.captions.recognition.ProviderAvailability
import com.ahstudio.captions.recognition.RecognitionOptions
import com.ahstudio.captions.recognition.RecognitionProgress
import com.ahstudio.captions.recognition.RecognizedUtterance
import com.ahstudio.captions.recognition.RecognizedWord
import com.ahstudio.captions.recognition.SpeechRecognitionEngine
import com.ahstudio.captions.recognition.SpeechRecognitionProviderRegistry
import com.ahstudio.captions.recognition.SpeechRecognitionResult
import com.ahstudio.captions.recognition.SpeechSource
import com.ahstudio.captions.recognition.providers.VadSpeechChunker
import com.ahstudio.captions.recognition.providers.WhisperModelPackageValidator
import com.ahstudio.captions.recognition.providers.WhisperNativeBridge
import com.ahstudio.captions.recognition.providers.WhisperProgressCallback
import com.ahstudio.captions.recognition.providers.WhisperResultParser
import com.ahstudio.captions.speaker.MfccDiarizationEngine
import com.ahstudio.captions.speaker.SingleSpeakerDiarizationEngine
import com.ahstudio.captions.subtitle.SubtitleCue
import com.ahstudio.captions.subtitle.SubtitleExporter
import com.ahstudio.captions.subtitle.SubtitleFormat
import com.ahstudio.captions.translation.OfflineCaptionTranslator
import com.example.domain.model.TextClip
import com.example.domain.model.Timeline
import com.example.domain.model.TimelineSpeaker
import com.example.domain.model.VideoClip
import com.example.domain.model.WordTiming
import com.example.engine.captions.CaptionAudioSourceMode
import com.example.engine.captions.CaptionRenderSyncPolicy
import com.example.engine.captions.CaptionStyleCatalog
import com.example.engine.captions.TimelineCaptionPlanner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.junit.Assume.assumeTrue
import org.junit.AssumptionViolatedException
import org.junit.Test
import java.awt.Color as AwtColor
import java.awt.Font as AwtFont
import java.awt.RenderingHints
import java.awt.font.FontRenderContext
import java.awt.font.TextAttribute
import java.awt.font.TextLayout
import java.awt.image.BufferedImage
import java.io.File
import java.io.IOException
import java.lang.management.ManagementFactory
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.SocketException
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.text.AttributedString
import java.text.Bidi
import java.text.Normalizer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Comprehensive verification suite for AH Studio's 100% offline Auto Captions architecture:
 *
 * 01. Real Urdu Audio Recognition (`ur`) — zero silent pass
 * 02. Real Hindi Audio Recognition (`hi`) — zero silent pass
 * 03. Real English Audio Recognition (`en` via `"auto"`) — zero silent pass
 * 04. Roman Urdu Conversion Accuracy (`>= 95%` + 1:1 `WordTiming` preservation)
 * 05. Internet Disabled / Airplane Mode (live native Whisper + `0` sockets + `.srt`/`.vtt`)
 * 06. Production APK & AAB Model Packaging, Size, SHA-256, GGML Header & Release Fail Gate
 * 07. 30-Minute Long Video Bounded Epoch Memory (supplementary synthetic stress)
 * 08. Word-by-Word Timeline Synchronization (`0.5x`/`1.5x` speed, trim, 1ms precision)
 * 09. Caption Preview vs Export Policy Parity & Collision-Free GPU Cache Hash
 * 10. Cancel & Re-Generate (Coroutine cancel + Timeline atomic replace + live C++ `nativeCancel`)
 * 11. Missing Native Library / Model Guard (never silently passes; `Assume` skip vs CI fail)
 * 12. Urdu & Hindi Code-Switching (preserves spoken English words inside Urdu & Hindi speech)
 * 13. Real Multi-Speaker Diarization (speaker separation & consistency on real human recordings)
 * 14. Rendered Caption Frame Comparison (Preview vs Export `ARGB_8888` bitmaps, Karaoke, Urdu RTL & `NotoNastaliqUrdu-Regular.ttf`)
 * 15. 30-Minute Real-Speech Performance, Native RSS (`VmRSS`/`VmHWM`), CPU Time, Cancellation & Low-Memory (`-Xmx96m`)
 */
// Robolectric: tests 07/10 pass real android.net.Uri values into the caption pipeline; on the
// plain JVM host (returnDefaultValues) Uri.parse returns null and the pipeline NPEs. Running the
// class under Robolectric provides the real framework implementations on the JVM.
@RunWith(RobolectricTestRunner::class)
class AutoCaptionsTenPointVerificationTest {

  companion object {
    @Volatile
    private var cachedSharedModelPath: String? = null

    @Volatile
    private var cachedSharedHandle: Long = 0L

    @Synchronized
    fun obtainSharedWhisperHandle(modelFile: File): Long {
      val abs = modelFile.absolutePath
      if (cachedSharedHandle != 0L && cachedSharedModelPath == abs) {
        return cachedSharedHandle
      }
      if (cachedSharedHandle != 0L) {
        WhisperNativeBridge.nativeFree(cachedSharedHandle)
        cachedSharedHandle = 0L
      }
      val ptr = WhisperNativeBridge.nativeInitFromFile(abs)
      if (ptr != 0L) {
        cachedSharedModelPath = abs
        cachedSharedHandle = ptr
      }
      return ptr
    }

    @Synchronized
    fun releaseSharedWhisperHandle() {
      if (cachedSharedHandle != 0L) {
        WhisperNativeBridge.nativeFree(cachedSharedHandle)
        cachedSharedHandle = 0L
        cachedSharedModelPath = null
      }
    }
  }

  private fun <T> runSuspendBlocking(
    context: CoroutineContext = EmptyCoroutineContext,
    block: suspend () -> T
  ): T {
    var result: Result<T>? = null
    block.startCoroutine(
      object : Continuation<T> {
        override val context: CoroutineContext = context
        override fun resumeWith(value: Result<T>) {
          result = value
        }
      }
    )
    return checkNotNull(result) { "Suspend block did not complete synchronously" }.getOrThrow()
  }

  private fun resolveRepoFile(relPath: String): File {
    val candidates = listOf(
      File(relPath),
      File("..", relPath),
      File("/home/user/Ah-Studio-Official-3", relPath)
    )
    return candidates.firstOrNull { it.exists() } ?: File(relPath)
  }

  private fun readWavMono16k(file: File): FloatArray {
    assertTrue("Expected WAV fixture to exist: ${file.absolutePath}", file.isFile && file.length() > 44L)
    val bytes = file.readBytes()
    assertEquals("RIFF", String(bytes, 0, 4, Charsets.US_ASCII))
    assertEquals("WAVE", String(bytes, 8, 4, Charsets.US_ASCII))

    var sampleRate = 16_000
    var channels = 1
    var bitsPerSample = 16
    var pos = 12
    while (pos + 8 <= bytes.size) {
      val chunkId = String(bytes, pos, 4, Charsets.US_ASCII)
      val chunkSize = ByteBuffer.wrap(bytes, pos + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
      val dataStart = pos + 8
      if (chunkId == "fmt " && chunkSize >= 16 && dataStart + 16 <= bytes.size) {
        val fmtBuf = ByteBuffer.wrap(bytes, dataStart, 16).order(ByteOrder.LITTLE_ENDIAN)
        val audioFormat = fmtBuf.short.toInt() and 0xFFFF
        assertEquals("WAV must be uncompressed PCM (1)", 1, audioFormat)
        channels = fmtBuf.short.toInt() and 0xFFFF
        sampleRate = fmtBuf.int
        fmtBuf.int // byteRate
        fmtBuf.short // blockAlign
        bitsPerSample = fmtBuf.short.toInt() and 0xFFFF
      } else if (chunkId == "data") {
        assertEquals("WAV fixture must be 16 kHz", 16_000, sampleRate)
        assertEquals("WAV fixture must be mono", 1, channels)
        assertEquals("WAV fixture must be 16-bit PCM", 16, bitsPerSample)
        val usableBytes = min(chunkSize, bytes.size - dataStart)
        val sampleCount = usableBytes / 2
        val pcm = FloatArray(sampleCount)
        val pcmBuf = ByteBuffer.wrap(bytes, dataStart, sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until sampleCount) {
          pcm[i] = (pcmBuf.short.toInt() / 32768.0f).coerceIn(-1f, 1f)
        }
        return pcm
      }
      pos = dataStart + chunkSize + (chunkSize and 1)
    }
    throw IllegalStateException("Missing PCM data chunk in ${file.absolutePath}")
  }

  private fun isMandatoryNativeMode(): Boolean {
    val prop = System.getProperty("ah.tests.requireNative")
    if (prop != null) return prop.equals("true", ignoreCase = true)
    return System.getenv("CI")?.equals("true", ignoreCase = true) == true
  }

  private fun ensureNativeWhisperLoaded(): Boolean {
    val explicitProp = System.getProperty("ah.whisper.so")?.takeIf { it.isNotBlank() }?.let(::File)
    if (explicitProp != null) {
      return explicitProp.isFile && WhisperNativeBridge.loadFromExplicitPath(explicitProp.absolutePath)
    }
    val defaultCandidates = listOf(
      File("/tmp/ahstudio-whisper-native/libah_whisper.so"),
      File("/tmp/whisper-verify/libah_whisper.so")
    )
    for (so in defaultCandidates) {
      if (so.isFile && WhisperNativeBridge.loadFromExplicitPath(so.absolutePath)) {
        return true
      }
    }
    return WhisperNativeBridge.ensureLoaded()
  }

  private fun locateRealMultilingualWhisperModel(): File? {
    val prop = System.getProperty("ah.whisper.model")?.takeIf { it.isNotBlank() }?.let(::File)
    if (prop != null) {
      return prop.takeIf {
        it.isFile && it.length() >= 10_000_000L && WhisperModelPackageValidator.hasValidGgmlMagic(it)
      }
    }
    val candidates = listOf(
      resolveRepoFile("app/src/main/assets/captions/models/ggml-tiny-q5_1.bin"),
      resolveRepoFile("app/src/main/assets/captions/models/ggml-tiny.bin"),
      File(System.getProperty("user.home", ""), ".gradle/caches/ahstudio-whisper/ggml-tiny-q5_1.bin"),
      File("/tmp/whisper-verify/ggml-tiny-q5_1.bin"),
      File("/tmp/whisper-verify/ggml-tiny.bin")
    )
    return candidates.firstOrNull {
      it.isFile && it.length() >= 10_000_000L && WhisperModelPackageValidator.hasValidGgmlMagic(it)
    }
  }

  /**
   * Enforces the strict rule that real-audio Whisper tests MUST NEVER silently `return` and pass:
   * - In mandatory CI / `requireNative=true` mode: throws `AssertionError` (`FAIL`) if missing.
   * - In optional local mode (`requireNative=false`): throws `AssumptionViolatedException` (`SKIP`),
   *   which `TestRunner` and JUnit report separately from passed tests.
   */
  internal fun enforceNativeAndModelPrerequisite(
    nativeLoaded: Boolean,
    modelFile: File?,
    mandatoryMode: Boolean
  ): File {
    if (!nativeLoaded) {
      val msg = "Native Whisper JNI library (libah_whisper.so) is not loaded on this host."
      if (mandatoryMode) fail(msg) else assumeTrue(msg, false)
    }
    if (modelFile == null || !modelFile.isFile) {
      val msg = "Multilingual Whisper GGML model (ggml-tiny-q5_1.bin) is missing."
      if (mandatoryMode) fail(msg) else assumeTrue(msg, false)
    }
    return modelFile!!
  }

  private fun requireOrAssumeNativeWhisper(): File =
    enforceNativeAndModelPrerequisite(
      nativeLoaded = ensureNativeWhisperLoaded(),
      modelFile = locateRealMultilingualWhisperModel(),
      mandatoryMode = isMandatoryNativeMode()
    )

  /**
   * Fixed-rate streaming [AudioExtractor] backed directly by a real 16 kHz mono WAV fixture.
   */
  private class WavFixtureAudioExtractor(private val pcm16k: FloatArray) : AudioExtractor {
    private val durationUs = (pcm16k.size.toLong() * 1_000_000L) / 16_000L

    override fun probe(uri: Uri): AudioInfo = AudioInfo(
      hasAudioTrack = true,
      durationUs = durationUs,
      sampleRateHint = 16_000
    )

    override fun extract(uri: Uri, targetSampleRate: Int): Flow<AudioChunk> =
      extractWindow(uri, targetSampleRate, 0L, Long.MAX_VALUE)

    override fun extractWindow(
      uri: Uri,
      targetSampleRate: Int,
      startUs: Long,
      endUs: Long
    ): Flow<AudioChunk> = flow {
      val s0 = ((startUs.coerceAtLeast(0L) * 16_000L) / 1_000_000L).toInt().coerceIn(0, pcm16k.size)
      val s1 = if (endUs == Long.MAX_VALUE) {
        pcm16k.size
      } else {
        ((endUs * 16_000L) / 1_000_000L).toInt().coerceIn(s0, pcm16k.size)
      }
      val frameSamples = 16_000 / 2 // 500ms streaming chunks
      var idx = s0
      while (idx < s1) {
        val len = min(frameSamples, s1 - idx)
        val offsetUs = ((idx - s0).toLong() * 1_000_000L) / 16_000L
        emit(AudioChunk(pcm16k.copyOfRange(idx, idx + len), offsetUs, 16_000))
        idx += len
      }
    }
  }

  /**
   * Pure-JVM offline Whisper engine wrapper invoking the real C++ JNI [WhisperNativeBridge] +
   * [VadSpeechChunker] + [WhisperResultParser] stack with per-slice code-switch support.
   * Supports reusing a prewarmed handle across multi-epoch runs (matching [OfflineWhisperSpeechEngine]).
   */
  private class NativeJniWhisperEngine(
    private val modelFile: File,
    private val prewarmedHandle: Long = obtainSharedWhisperHandle(modelFile),
    private val ownsHandle: Boolean = false
  ) : PcmSpeechRecognitionEngine {
    override val id: String = "offline-whisper"
    override val isOffline: Boolean = true
    private val avail = MutableStateFlow<ProviderAvailability>(ProviderAvailability.Available)
    override val availability: StateFlow<ProviderAvailability> get() = avail
    override fun supportedLanguages(): Set<String> = setOf("*", "auto", "en", "ur", "hi")

    override suspend fun transcribe(
      source: SpeechSource,
      options: RecognitionOptions,
      onProgress: (RecognitionProgress) -> Unit
    ): SpeechRecognitionResult {
      val pcm = source as SpeechSource.Pcm
      val chunks = ArrayList<FloatArray>()
      var total = 0
      pcm.chunks.collect {
        chunks += it.samples
        total += it.samples.size
      }
      val merged = FloatArray(total)
      var p = 0
      for (c in chunks) {
        System.arraycopy(c, 0, merged, p, c.size)
        p += c.size
      }
      val regions = EnergyVad().analyze(merged, pcm.sampleRateHz)
      return transcribePreloadedPcm(merged, pcm.sampleRateHz, regions, options, onProgress)
    }

    override suspend fun transcribePreloadedPcm(
      samples: FloatArray,
      sampleRateHz: Int,
      speechRegions: List<SpeechRegion>,
      options: RecognitionOptions,
      onProgress: (RecognitionProgress) -> Unit
    ): SpeechRecognitionResult {
      val ctx = if (prewarmedHandle != 0L) prewarmedHandle else WhisperNativeBridge.nativeInitFromFile(modelFile.absolutePath)
      val shouldFree = ownsHandle || (prewarmedHandle == 0L)
      check(ctx != 0L) { "Failed to initialize Whisper context from ${modelFile.absolutePath}" }
      try {
        val slices = VadSpeechChunker.buildSlices(samples, sampleRateHz, speechRegions)
        if (slices.isEmpty()) {
          onProgress(RecognitionProgress(1f, 0))
          return SpeechRecognitionResult(providerId = id, languageTag = "en", utterances = emptyList())
        }
        val reqLang = options.languageTag.lowercase().substringBefore('-').let {
          if (it.isBlank() || it == "*") "auto" else it
        }
        val probeSlice = slices.maxByOrNull { it.lengthSamples } ?: slices.first()
        val probeSamples = samples.copyOfRange(
          probeSlice.startSample,
          min(probeSlice.endSample, probeSlice.startSample + sampleRateHz * 6)
        )
        var fallbackAutoLang = if (reqLang == "auto") {
          WhisperNativeBridge.nativeDetectLanguage(ctx, probeSamples, 2).ifBlank { "en" }
        } else {
          reqLang
        }
        if (fallbackAutoLang == "auto") fallbackAutoLang = "en"

        val utterances = ArrayList<RecognizedUtterance>()
        val langWeights = HashMap<String, Int>()
        var lastSliceLang = fallbackAutoLang

        for ((idx, slice) in slices.withIndex()) {
          val sliceSamples = samples.copyOfRange(slice.startSample, slice.endSample)
          val sliceLangArg = when {
            reqLang != "auto" -> reqLang
            slice.lengthSamples >= (sampleRateHz * 3) / 2 -> "auto"
            else -> lastSliceLang
          }
          val rawJson = WhisperNativeBridge.nativeTranscribe(
            handlePtr = ctx,
            samples = sliceSamples,
            numThreads = 2,
            language = sliceLangArg,
            translate = options.translateToEnglish,
            wordTimestamps = options.wordTimestamps,
            maxSegmentChars = options.maxSegmentChars,
            progressCallback = object : WhisperProgressCallback {
              override fun onProgress(percent: Int) {
                val base = idx.toFloat() / slices.size.coerceAtLeast(1)
                val frac = base + (percent / 100f) / slices.size.coerceAtLeast(1)
                onProgress(RecognitionProgress(frac.coerceIn(0f, 0.99f), utterances.size))
              }
            }
          )
          val parsed = WhisperResultParser.parse(rawJson, chunkOffsetUs = slice.startOffsetUs)
          if (parsed.language.isNotBlank()) {
            lastSliceLang = parsed.language
            if (parsed.segments.isNotEmpty()) {
              langWeights[parsed.language] = (langWeights[parsed.language] ?: 0) + slice.lengthSamples
            }
          }
          for (seg in parsed.segments) {
            utterances += RecognizedUtterance(
              text = seg.text,
              startUs = seg.startUs,
              endUs = seg.endUs,
              words = seg.words.map { w ->
                RecognizedWord(
                  text = w.word,
                  startUs = w.startUs,
                  endUs = w.endUs,
                  confidence = w.confidence
                )
              }
            )
          }
        }
        val dominantLang = if (reqLang == "auto") {
          langWeights.maxByOrNull { it.value }?.key ?: fallbackAutoLang
        } else {
          reqLang
        }
        onProgress(RecognitionProgress(1f, utterances.size))
        return SpeechRecognitionResult(
          providerId = id,
          languageTag = if (options.translateToEnglish) "en" else dominantLang,
          utterances = utterances
        )
      } finally {
        if (shouldFree) {
          WhisperNativeBridge.nativeFree(ctx)
        }
      }
    }
  }

  // =========================================================================
  // 1. Real Urdu Audio Recognition Test (NEVER silently returns!)
  // =========================================================================
  @Test
  fun test01_realUrduAudioRecognition() {
    val urduWav = resolveRepoFile("app/src/test/resources/captions/urdu_sample.wav")
    val pcm = readWavMono16k(urduWav)
    val durationSec = pcm.size.toDouble() / 16_000.0
    assertTrue("Urdu WAV fixture must contain >= 5s of spoken Urdu (got ${durationSec}s)", durationSec >= 5.0)

    val vadRegions = EnergyVad().analyze(pcm, 16_000)
    assertTrue("EnergyVad must detect active speech regions in Urdu audio", vadRegions.isNotEmpty())
    val slices = VadSpeechChunker.buildSlices(pcm, 16_000, vadRegions)
    assertTrue("VadSpeechChunker must produce valid speech slices", slices.isNotEmpty())

    val modelFile = requireOrAssumeNativeWhisper()
    val registry = SpeechRecognitionProviderRegistry(listOf(NativeJniWhisperEngine(modelFile)))
    val engine = AutoCaptionEngine(
      registry = registry,
      extractor = WavFixtureAudioExtractor(pcm),
      diarizer = SingleSpeakerDiarizationEngine()
    )

    val project = runSuspendBlocking {
      engine.generate(
        mediaUri = Uri.parse("file://${urduWav.absolutePath}"),
        options = AutoCaptionOptions(languageTag = "ur")
      ) {}
    }

    assertEquals("ur", project.metadata.languageTag)
    val clips = project.tracks.firstOrNull()?.clips.orEmpty()
    assertTrue("Real Urdu audio must generate >= 1 caption clips", clips.isNotEmpty())

    val fullUrduTranscript = clips.joinToString(" ") { it.displayText }
    assertFalse("Urdu transcript must never contain UTF-8 replacement diamonds", fullUrduTranscript.contains('\uFFFD'))
    val hasUrduScript = fullUrduTranscript.any { it.code in 0x0600..0x06FF }
    assertTrue("Urdu transcript must be rendered in native Arabic/Urdu script, got: $fullUrduTranscript", hasUrduScript)

    val matchedExpectedKeywords = listOf("زندگی", "میں", "کامیابی", "مشکل", "کوشش", "راستہ", "بھی", "ہر", "ملتی")
      .count { fullUrduTranscript.contains(it) }
    assertTrue(
      "Expected >= 4 recognized Urdu keywords from studio sample, matched=$matchedExpectedKeywords in '$fullUrduTranscript'",
      matchedExpectedKeywords >= 4
    )

    val allWords = clips.flatMap { it.words }
    assertTrue("Expected >= 15 aligned Urdu words with timestamps, got ${allWords.size}", allWords.size >= 15)
    for (w in allWords) {
      assertTrue("Word '${w.text}' must have non-blank text", w.text.isNotBlank())
      assertTrue("Word '${w.text}' must satisfy start < end (${w.start.micros}..${w.end.micros})", w.end.micros > w.start.micros)
    }

    val nastaliqPreset = checkNotNull(CaptionStyleCatalog.findById("preset_urdu_nastaliq"))
    val styled = nastaliqPreset.applyTo(
      TextClip(id = "u1", text = clips.first().displayText, timelineStartMs = 0L, durationMs = 2000L)
    )
    assertEquals("Noto Nastaliq Urdu", styled.fontFamily)
    assertTrue(CaptionRenderSyncPolicy.isRtlTextOrFont(styled.text, styled.fontFamily))
  }

  // =========================================================================
  // 2. Real Hindi Audio Recognition Test (NEVER silently returns!)
  // =========================================================================
  @Test
  fun test02_realHindiAudioRecognition() {
    val hindiWav = resolveRepoFile("app/src/test/resources/captions/hindi_sample.wav")
    val pcm = readWavMono16k(hindiWav)
    val durationSec = pcm.size.toDouble() / 16_000.0
    assertTrue("Hindi WAV fixture must contain >= 4s of spoken Hindi (got ${durationSec}s)", durationSec >= 4.0)

    val vadRegions = EnergyVad().analyze(pcm, 16_000)
    assertTrue("EnergyVad must detect active speech regions in Hindi audio", vadRegions.isNotEmpty())

    val modelFile = requireOrAssumeNativeWhisper()
    val registry = SpeechRecognitionProviderRegistry(listOf(NativeJniWhisperEngine(modelFile)))
    val engine = AutoCaptionEngine(
      registry = registry,
      extractor = WavFixtureAudioExtractor(pcm),
      diarizer = SingleSpeakerDiarizationEngine()
    )

    val project = runSuspendBlocking {
      engine.generate(
        mediaUri = Uri.parse("file://${hindiWav.absolutePath}"),
        options = AutoCaptionOptions(languageTag = "hi")
      ) {}
    }

    assertEquals("hi", project.metadata.languageTag)
    val clips = project.tracks.firstOrNull()?.clips.orEmpty()
    assertTrue("Real Hindi audio must generate >= 1 caption clips", clips.isNotEmpty())

    val fullHindiTranscript = clips.joinToString(" ") { it.displayText }
    assertFalse("Hindi transcript must never contain UTF-8 replacement diamonds", fullHindiTranscript.contains('\uFFFD'))
    val devanagariCharCount = fullHindiTranscript.count { it.code in 0x0900..0x097F }
    assertTrue(
      "Hindi transcript must contain authentic Devanagari characters (count=$devanagariCharCount), got: $fullHindiTranscript",
      devanagariCharCount >= 8
    )

    val allWords = clips.flatMap { it.words }
    assertTrue("Expected >= 6 aligned Hindi words with timestamps, got ${allWords.size}", allWords.size >= 6)
    var prevStartUs = 0L
    for (w in allWords) {
      assertTrue("Hindi word '${w.text}' timestamps must be valid (${w.start.micros}..${w.end.micros})", w.end.micros > w.start.micros)
      assertTrue("Hindi word start timestamps must be monotonic", w.start.micros >= prevStartUs)
      prevStartUs = w.start.micros
    }
  }

  // =========================================================================
  // 3. English Audio Recognition Test (NEVER silently returns!)
  // =========================================================================
  @Test
  fun test03_englishAudioRecognition() {
    val englishWav = resolveRepoFile("app/src/test/resources/captions/english_sample.wav")
    val pcm = readWavMono16k(englishWav)
    val durationSec = pcm.size.toDouble() / 16_000.0
    assertTrue("English WAV fixture must contain >= 5s of spoken English (got ${durationSec}s)", durationSec >= 5.0)

    val modelFile = requireOrAssumeNativeWhisper()
    val registry = SpeechRecognitionProviderRegistry(listOf(NativeJniWhisperEngine(modelFile)))
    val engine = AutoCaptionEngine(
      registry = registry,
      extractor = WavFixtureAudioExtractor(pcm),
      diarizer = SingleSpeakerDiarizationEngine()
    )

    val project = runSuspendBlocking {
      engine.generate(
        mediaUri = Uri.parse("file://${englishWav.absolutePath}"),
        options = AutoCaptionOptions(languageTag = "auto")
      ) {}
    }

    assertEquals("en", project.metadata.languageTag)
    val clips = project.tracks.firstOrNull()?.clips.orEmpty()
    assertTrue("English speech must generate >= 2 segmented caption clips", clips.size >= 2)

    val transcriptLower = clips.joinToString(" ") { it.displayText }.lowercase()
    assertTrue("Expected 'fellow' in '$transcriptLower'", transcriptLower.contains("fellow"))
    assertTrue("Expected 'americans' in '$transcriptLower'", transcriptLower.contains("americans"))
    assertTrue("Expected 'country' in '$transcriptLower'", transcriptLower.contains("country"))

    val words = clips.flatMap { it.words }
    assertTrue("Expected >= 18 aligned English words, got ${words.size}", words.size >= 18)
    val maxDurationUs = ((pcm.size.toLong() * 1_000_000L) / 16_000L) + 500_000L
    for (w in words) {
      assertTrue("English word '${w.text}' out of media bounds", w.start.micros >= 0L && w.end.micros <= maxDurationUs)
    }
  }

  // =========================================================================
  // 4. Roman Urdu Conversion Accuracy Test
  // =========================================================================
  @Test
  fun test04_romanUrduConversionAccuracy() {
    val benchmarkCorpus = listOf(
      "السلام علیکم دوستو کیا حال ہے؟" to "Assalam o Alaikum dosto kya hal hai?",
      "آج کی ویڈیو بہت خاص ہے۔" to "Aaj ki video bohat khas hai.",
      "زندگی میں کامیابی محنت سے ملتی ہے۔" to "Zindagi main kamyabi mehnat se milti hai.",
      "ہر مشکل راستہ اور ہر کوشش۔" to "Har mushkil raasta aur har koshish.",
      "چینل کو سبسکرائب اور شیئر ضرور کریں۔" to "Channel ko subscribe aur share zaroor karein.",
      "بھائی آپ کا بہت شکریہ۔" to "Bhai aap ka bohat shukriya.",
      "پاکستان ہماری محبت اور ہماری دنیا ہے۔" to "Pakistan hamari mohabbat aur hamari dunya hai.",
      "آفلائن ماڈل انٹرنیٹ کے بغیر کام کرتا ہے۔" to "Offline model internet ke baghair kaam karta hai.",
      "یہ ایپ تیز اور بہترین ہے۔" to "Yeh app tez aur behtareen hai.",
      "دوبارہ کوشش کریں، کامیابی ملے گی۔" to "Dobara koshish karein, kamyabi mile gi.",
      "ماشاءاللہ آج کا دن بہت اچھا تھا۔" to "MashaAllah aaj ka din bohat acha tha.",
      "سال ۲۰۲۶ میں نئی شروعات۔" to "Sal 2026 main nayi shroa'at.",
      "नमस्ते दोस्तों कैसे हो?" to "Namaste doston kaise ho?",
      "यह वीडियो बहुत अच्छा है।" to "Yeh video bohat acha hai.",
      "ज़िंदगी में मेहनत और कोशिश ज़रूर करना।" to "Zindagi main mehnat aur koshish zaroor karna.",
      "शुक्रिया भाई चैनल को लाइक और सब्सक्राइब।" to "Shukriya bhai channel ko like aur subscribe."
    )

    var totalExpectedTokens = 0
    var exactMatchedTokens = 0
    val t0Ns = System.nanoTime()

    for ((src, expected) in benchmarkCorpus) {
      val actual = OfflineCaptionTranslator.toRomanUrdu(src)
      val expTokens = expected.lowercase().split(Regex("\\s+")).filter { it.isNotBlank() }
      val actTokens = actual.lowercase().split(Regex("\\s+")).filter { it.isNotBlank() }
      assertEquals(
        "Word count must stay 1:1 for '$src' -> '$actual' (expected '$expected')",
        expTokens.size,
        actTokens.size
      )
      for (i in expTokens.indices) {
        totalExpectedTokens++
        if (expTokens[i] == actTokens[i]) {
          exactMatchedTokens++
        }
      }
    }

    val elapsedMs = (System.nanoTime() - t0Ns) / 1_000_000.0
    val accuracyPercent = (exactMatchedTokens.toDouble() / totalExpectedTokens.toDouble()) * 100.0
    assertTrue(
      "Roman Urdu token accuracy must be >= 95.0%, got ${"%.2f".format(accuracyPercent)}% ($exactMatchedTokens/$totalExpectedTokens)",
      accuracyPercent >= 95.0
    )
    assertTrue("Offline Roman Urdu corpus conversion must take < 50ms, took ${elapsedMs}ms", elapsedMs < 50.0)

    val nastaliqClip = TextClip(
      id = "ur_clip_1",
      text = "زندگی میں کامیابی محنت سے ملتی ہے",
      timelineStartMs = 2_500L,
      durationMs = 2_800L,
      fontFamily = "Noto Nastaliq Urdu",
      subtitleStyle = "HighlightWord",
      words = listOf(
        WordTiming("زندگی", 0L, 400L),
        WordTiming("میں", 400L, 350L),
        WordTiming("کامیابی", 750L, 500L),
        WordTiming("محنت", 1_250L, 450L),
        WordTiming("سے", 1_700L, 300L),
        WordTiming("ملتی", 2_000L, 400L),
        WordTiming("ہے", 2_400L, 400L)
      )
    )

    val romanClip = OfflineCaptionTranslator.toRomanUrduClips(listOf(nastaliqClip)).single()
    assertEquals("Zindagi main kamyabi mehnat se milti hai", romanClip.text)
    assertEquals("sans-serif", romanClip.fontFamily)
    assertEquals(nastaliqClip.words.size, romanClip.words.size)
    for (i in nastaliqClip.words.indices) {
      assertEquals(nastaliqClip.words[i].startMs, romanClip.words[i].startMs)
      assertEquals(nastaliqClip.words[i].durationMs, romanClip.words[i].durationMs)
      assertTrue("Converted word must be Latin ASCII: ${romanClip.words[i].word}", romanClip.words[i].word.all { it.code < 128 })
    }
  }

  // =========================================================================
  // 5. Internet Disabled / Airplane Mode Test (Live Native Whisper + 0 Sockets)
  // =========================================================================
  @Test
  fun test05_internetDisabledOfflineMode() {
    val modelFile = requireOrAssumeNativeWhisper()
    val urduPcm = readWavMono16k(resolveRepoFile("app/src/test/resources/captions/urdu_sample.wav"))

    val networkAttempts = AtomicInteger(0)
    val cloudProviderInvocations = AtomicInteger(0)
    val previousProxySelector = ProxySelector.getDefault()

    val airplaneModeGuard = object : ProxySelector() {
      override fun select(uri: URI?): List<Proxy> {
        networkAttempts.incrementAndGet()
        throw IllegalStateException("Internet is disabled in Airplane Mode test (attempted URI: $uri)")
      }
      override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
        networkAttempts.incrementAndGet()
      }
    }

    val cloudGeminiBlockedProvider = object : SpeechRecognitionEngine {
      override val id: String = "gemini-cloud"
      override val isOffline: Boolean = false
      private val avail = MutableStateFlow<ProviderAvailability>(ProviderAvailability.Available)
      override val availability: StateFlow<ProviderAvailability> get() = avail
      override fun supportedLanguages(): Set<String> = setOf("*")
      override suspend fun transcribe(
        source: SpeechSource,
        options: RecognitionOptions,
        onProgress: (RecognitionProgress) -> Unit
      ): SpeechRecognitionResult {
        cloudProviderInvocations.incrementAndGet()
        throw SocketException("Network is unreachable (Airplane Mode)")
      }
    }

    // Even when cloud provider is listed FIRST in constructor, registry MUST select real offline Whisper!
    val registry = SpeechRecognitionProviderRegistry(
      listOf(cloudGeminiBlockedProvider, NativeJniWhisperEngine(modelFile))
    )
    val engine = AutoCaptionEngine(
      registry = registry,
      extractor = WavFixtureAudioExtractor(urduPcm),
      diarizer = MfccDiarizationEngine()
    )

    ProxySelector.setDefault(airplaneModeGuard)
    try {
      val project = runSuspendBlocking {
        engine.generate(
          mediaUri = Uri.parse("file:///offline_airplane_urdu.wav"),
          options = AutoCaptionOptions(
            languageTag = "ur",
            preferredProviderId = null,
            detectSpeakers = true
          )
        ) {}
      }

      assertEquals("offline-whisper", project.metadata.providerId)
      assertEquals("Cloud provider must NEVER be invoked in offline-first mode", 0, cloudProviderInvocations.get())
      assertEquals("Zero network socket/proxy lookups allowed when internet is disabled", 0, networkAttempts.get())

      val rawClips = project.tracks.first().clips.mapIndexed { idx, c ->
        TextClip(
          id = "off_$idx",
          text = c.displayText,
          timelineStartMs = c.timing.start.micros / 1000L,
          durationMs = (c.timing.end.micros - c.timing.start.micros) / 1000L,
          words = c.words.map { w ->
            WordTiming(
              word = w.text,
              startMs = (w.start.micros - c.timing.start.micros) / 1000L,
              durationMs = (w.end.micros - w.start.micros) / 1000L
            )
          }
        )
      }
      assertTrue("Live offline Whisper in Airplane Mode must produce Urdu caption clips", rawClips.isNotEmpty())
      val romanClips = OfflineCaptionTranslator.toRomanUrduClips(rawClips)
      val combinedRoman = romanClips.joinToString(" ") { it.text }.lowercase()
      assertTrue(
        "Expected offline Roman Urdu output from real Urdu audio, got '$combinedRoman'",
        combinedRoman.contains("zindagi") || combinedRoman.contains("mushkil") || combinedRoman.contains("koshish")
      )

      val cues = romanClips.mapIndexed { i, tc ->
        SubtitleCue(
          index = i + 1,
          startUs = tc.timelineStartMs * 1000L,
          endUs = (tc.timelineStartMs + tc.durationMs) * 1000L,
          lines = listOf(tc.text)
        )
      }
      val srt = SubtitleExporter.export(cues, null, SubtitleFormat.SRT)
      val vtt = SubtitleExporter.export(cues, null, SubtitleFormat.VTT)
      assertTrue(srt.contains("00:00:"))
      assertTrue(vtt.startsWith("WEBVTT"))
      assertEquals(0, networkAttempts.get())
    } finally {
      ProxySelector.setDefault(previousProxySelector)
    }
  }

  // =========================================================================
  // 6. Production APK/AAB Model Packaging, Size, SHA-256, GGML Init & Release Fail Gate
  // =========================================================================
  @Test
  fun test06_apkBundledModelPresenceAndUncompressedGgmlVerification() {
    // Layer A: Verify the ACTUAL bundled production model file inside app/src/main/assets/captions/models/
    val bundledModelFile = resolveRepoFile("app/src/main/assets/captions/models/ggml-tiny-q5_1.bin")
    assertTrue(
      "Production multilingual model MUST be bundled at app/src/main/assets/captions/models/ggml-tiny-q5_1.bin",
      bundledModelFile.isFile
    )
    val verification = WhisperModelPackageValidator.verifyProductionModelFile(bundledModelFile)
    assertTrue("Bundled model file must exist", verification.exists)
    assertEquals(
      "Bundled ggml-tiny-q5_1.bin must match exact byte size",
      WhisperModelPackageValidator.EXPECTED_BUNDLED_MODEL_BYTES,
      verification.sizeBytes
    )
    assertEquals(
      "Bundled ggml-tiny-q5_1.bin must match exact SHA-256 checksum",
      WhisperModelPackageValidator.EXPECTED_BUNDLED_MODEL_SHA256,
      verification.sha256Hex
    )
    assertNotNull("Bundled model 48-byte GGML header must parse", verification.header)
    assertTrue("GGML magic must be 0x67676d6c", verification.header!!.isValidMagic)
    assertTrue("Bundled model must be 99-language multilingual (n_vocab >= 51865)", verification.header!!.isMultilingual)
    assertEquals(WhisperModelPackageValidator.EXPECTED_MULTILINGUAL_VOCAB_SIZE, verification.header!!.nVocab)
    assertEquals(WhisperModelPackageValidator.EXPECTED_Q5_1_FTYPE, verification.header!!.ftype)
    assertTrue("Production model verification flag must be true", verification.isValidProductionMultilingualModel)

    // Verify native C++ GGML initialization & multilingual check on the exact bundled asset file!
    val modelForInit = requireOrAssumeNativeWhisper()
    val nativeCtx = WhisperNativeBridge.nativeInitFromFile(bundledModelFile.absolutePath)
    assertTrue("nativeInitFromFile must succeed on bundled ggml-tiny-q5_1.bin (ref=${modelForInit.name})", nativeCtx != 0L)
    try {
      assertTrue(
        "nativeIsMultilingual(ctx) must return true on bundled ggml-tiny-q5_1.bin",
        WhisperNativeBridge.nativeIsMultilingual(nativeCtx)
      )
    } finally {
      WhisperNativeBridge.nativeFree(nativeCtx)
    }

    // Layer B: Verify Gradle Release build failure gate & uncompressed noCompress contract
    val gradleFile = resolveRepoFile("app/build.gradle.kts")
    assertTrue("app/build.gradle.kts must exist", gradleFile.isFile)
    val gradleSrc = gradleFile.readText()
    assertTrue(
      "androidResources.noCompress must keep .bin and .ggml uncompressed",
      gradleSrc.contains("noCompress") && gradleSrc.contains("\"bin\"") && gradleSrc.contains("\"ggml\"")
    )
    assertTrue(
      "Gradle must register VerifyReleaseWhisperModelTask throwing GradleException on missing/corrupt Release model",
      gradleSrc.contains("VerifyReleaseWhisperModelTask") &&
        gradleSrc.contains("verifyReleaseWhisperModel") &&
        gradleSrc.contains("throw GradleException") &&
        gradleSrc.contains(WhisperModelPackageValidator.EXPECTED_BUNDLED_MODEL_SHA256)
    )

    // Layer C: Stream the ACTUAL 32,152,673-byte bundled model into both an Android APK (STORED)
    // and an Android App Bundle (.aab) archive using a 64 KB buffer (zero 32 MB heap spike!) and
    // verify exact size, STORED method, GGML header, and SHA-256!
    val tempDir = Files.createTempDirectory("apk-aab-model-verify").toFile()
    try {
      val crcCalc = CRC32()
      val copyBuf = ByteArray(64 * 1024)
      bundledModelFile.inputStream().buffered().use { ins ->
        while (true) {
          val n = ins.read(copyBuf)
          if (n <= 0) break
          crcCalc.update(copyBuf, 0, n)
        }
      }
      val realCrc = crcCalc.value
      val realSize = bundledModelFile.length()

      val simulatedApk = File(tempDir, "app-release-unsigned.apk")
      ZipOutputStream(simulatedApk.outputStream().buffered()).use { zos ->
        val entry = ZipEntry("assets/captions/models/ggml-tiny-q5_1.bin").apply {
          method = ZipEntry.STORED
          size = realSize
          compressedSize = realSize
          crc = realCrc
        }
        zos.putNextEntry(entry)
        bundledModelFile.inputStream().buffered().use { it.copyTo(zos, 64 * 1024) }
        zos.closeEntry()
      }

      val apkReport = WhisperModelPackageValidator.inspectApkArchive(simulatedApk, computeChecksum = true)
      assertTrue(apkReport.found)
      assertEquals("assets/captions/models/ggml-tiny-q5_1.bin", apkReport.entryName)
      assertEquals(WhisperModelPackageValidator.EXPECTED_BUNDLED_MODEL_BYTES, apkReport.uncompressedBytes)
      assertTrue("APK entry MUST use ZipEntry.STORED", apkReport.isStoredUncompressed)
      assertTrue(apkReport.hasValidGgmlMagic)
      assertTrue(apkReport.isMultilingualHeader)
      assertEquals(WhisperModelPackageValidator.EXPECTED_MULTILINGUAL_VOCAB_SIZE, apkReport.nVocab)
      assertEquals(WhisperModelPackageValidator.EXPECTED_BUNDLED_MODEL_SHA256, apkReport.sha256Hex)

      val simulatedAab = File(tempDir, "app-release.aab")
      ZipOutputStream(simulatedAab.outputStream().buffered()).use { zos ->
        val entry = ZipEntry("base/assets/captions/models/ggml-tiny-q5_1.bin").apply {
          method = ZipEntry.STORED
          size = realSize
          compressedSize = realSize
          crc = realCrc
        }
        zos.putNextEntry(entry)
        bundledModelFile.inputStream().buffered().use { it.copyTo(zos, 64 * 1024) }
        zos.closeEntry()
      }
      val aabReport = WhisperModelPackageValidator.inspectAabArchive(simulatedAab, computeChecksum = true)
      assertTrue(aabReport.found)
      assertEquals("base/assets/captions/models/ggml-tiny-q5_1.bin", aabReport.entryName)
      assertEquals(WhisperModelPackageValidator.EXPECTED_BUNDLED_MODEL_BYTES, aabReport.uncompressedBytes)
      assertTrue(aabReport.isMultilingualHeader)
      assertEquals(WhisperModelPackageValidator.EXPECTED_BUNDLED_MODEL_SHA256, aabReport.sha256Hex)

      // Negative checks: English-only (n_vocab = 51864), DEFLATED APK, and Git LFS pointer must all be caught!
      val englishOnlyHeader = ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN)
        .putInt(0x67676d6c)
        .putInt(51_864) // English-only .en vocab!
        .array()
      val parsedEnOnly = WhisperModelPackageValidator.parseGgmlHeader(englishOnlyHeader)!!
      assertTrue(parsedEnOnly.isValidMagic)
      assertFalse("English-only .en model (n_vocab=51864) must be rejected as non-multilingual!", parsedEnOnly.isMultilingual)

      val lfsPointerBytes = "version https://git-lfs.github.com/spec/v1\noid sha256:deadbeef\n".toByteArray()
      assertFalse(WhisperModelPackageValidator.isValidGgmlHeader(lfsPointerBytes))
    } finally {
      tempDir.deleteRecursively()
    }
  }

  // =========================================================================
  // 7. Supplementary Synthetic 30-Minute Bounded Epoch Test
  // =========================================================================
  @Test
  fun test07_thirtyMinuteLongVideoBoundedMemory() {
    val totalSeconds = 30 * 60
    val sampleRate = 16_000
    val totalSamplesExpected = totalSeconds.toLong() * sampleRate
    val totalDurationUs = totalSeconds * 1_000_000L

    fun usedHeapBytes(): Long {
      val rt = Runtime.getRuntime()
      return rt.totalMemory() - rt.freeMemory()
    }

    System.gc()
    Thread.sleep(20)
    val baselineHeapBytes = usedHeapBytes()
    val peakHeapDeltaBytes = AtomicLong(0L)

    val thirtyMinStreamingExtractor = object : AudioExtractor {
      override fun probe(uri: Uri): AudioInfo = AudioInfo(
        hasAudioTrack = true,
        durationUs = totalDurationUs,
        sampleRateHint = sampleRate
      )

      override fun extract(uri: Uri, targetSampleRate: Int): Flow<AudioChunk> =
        extractWindow(uri, targetSampleRate, 0L, Long.MAX_VALUE)

      override fun extractWindow(
        uri: Uri,
        targetSampleRate: Int,
        startUs: Long,
        endUs: Long
      ): Flow<AudioChunk> = flow {
        val chunkSec = 4
        val chunkSamples = sampleRate * chunkSec
        val reusableTemplateSilence = FloatArray(chunkSamples)
        for (sec in 0 until totalSeconds step chunkSec) {
          val minuteIdx = sec / 60
          val secInMinute = sec % 60
          val samples = if (secInMinute == 4 || secInMinute == 52) {
            val lowVoice = ((minuteIdx + if (secInMinute == 52) 1 else 0) % 2 == 0)
            FloatArray(chunkSamples) { i ->
              val t = i.toDouble() / sampleRate
              if (lowVoice) {
                (0.55 * sin(2.0 * PI * 115.0 * t) + 0.25 * sin(2.0 * PI * 230.0 * t)).toFloat()
              } else {
                (0.50 * sin(2.0 * PI * 310.0 * t) + 0.30 * sin(2.0 * PI * 1850.0 * t)).toFloat()
              }
            }
          } else {
            reusableTemplateSilence.copyOf()
          }
          emit(AudioChunk(samples, sec * 1_000_000L, sampleRate))
        }
      }
    }

    val epochCallCount = AtomicInteger(0)
    val boundedEpochEngine = object : PcmSpeechRecognitionEngine {
      override val id: String = "offline-whisper"
      override val isOffline: Boolean = true
      private val avail = MutableStateFlow<ProviderAvailability>(ProviderAvailability.Available)
      override val availability: StateFlow<ProviderAvailability> get() = avail
      override fun supportedLanguages(): Set<String> = setOf("*", "ur", "en")

      override suspend fun transcribe(
        source: SpeechSource,
        options: RecognitionOptions,
        onProgress: (RecognitionProgress) -> Unit
      ): SpeechRecognitionResult = error("Must use bounded preloaded epoch slice")

      override suspend fun transcribePreloadedPcm(
        samples: FloatArray,
        sampleRateHz: Int,
        speechRegions: List<SpeechRegion>,
        options: RecognitionOptions,
        onProgress: (RecognitionProgress) -> Unit
      ): SpeechRecognitionResult {
        epochCallCount.incrementAndGet()
        assertTrue(
          "Epoch buffer (${samples.size} samples) exceeded 120s bounded memory cap!",
          samples.size <= 16_000 * 120
        )
        val deltaNow = (usedHeapBytes() - baselineHeapBytes).coerceAtLeast(0L)
        peakHeapDeltaBytes.accumulateAndGet(deltaNow, ::max)

        val slices = VadSpeechChunker.buildSlices(samples, sampleRateHz, speechRegions)
        val utterances = slices.mapIndexed { idx, slice ->
          val durUs = (slice.lengthSamples.toLong() * 1_000_000L) / sampleRateHz
          val w1End = slice.startOffsetUs + durUs / 2
          val w2End = slice.startOffsetUs + durUs
          RecognizedUtterance(
            text = "طویل ویڈیو جملہ $idx",
            startUs = slice.startOffsetUs,
            endUs = w2End,
            words = listOf(
              RecognizedWord("طویل", slice.startOffsetUs, w1End, 0.95f),
              RecognizedWord("ویڈیو", w1End, w2End, 0.95f)
            )
          )
        }
        onProgress(RecognitionProgress(1f, utterances.size))
        return SpeechRecognitionResult(providerId = id, languageTag = "ur", utterances = utterances)
      }
    }

    val resampler = StreamingLinearResampler(48_000, 16_000)
    val inBlock = FloatArray(4_800)
    var resampledCount = 0L
    repeat(totalSeconds * 10) {
      resampler.push(inBlock, inBlock.size) { resampledCount++ }
    }
    assertTrue(
      "30-minute 48kHz->16kHz resampler must have <= 2 samples drift across 28,800,000 samples (got $resampledCount)",
      abs(resampledCount - totalSamplesExpected) <= 2L
    )

    val engine = AutoCaptionEngine(
      registry = SpeechRecognitionProviderRegistry(listOf(boundedEpochEngine)),
      extractor = thirtyMinStreamingExtractor,
      diarizer = MfccDiarizationEngine(maxSpeakers = 2)
    )

    val project = runSuspendBlocking {
      engine.generate(
        mediaUri = Uri.parse("file:///thirty_minute_lecture.mp4"),
        options = AutoCaptionOptions(languageTag = "ur", detectSpeakers = true)
      ) {}
    }

    assertTrue("30-minute video must stream across >= 15 bounded 2-minute epochs", epochCallCount.get() >= 15)
    assertEquals(totalDurationUs, project.metadata.mediaDurationUs ?: 0L)

    val clips = project.tracks.firstOrNull()?.clips.orEmpty()
    assertTrue("Expected >= 55 caption clips across 30 minutes, got ${clips.size}", clips.size >= 55)
    assertEquals("Global MFCC speaker diarization across 30 minutes must identify 2 speakers", 2, project.speakers.size)

    System.gc()
    val retainedAfterMb = ((usedHeapBytes() - baselineHeapBytes).coerceAtLeast(0L)) / (1024.0 * 1024.0)
    assertTrue(
      "Retained heap after 30-minute caption generation must be < 25 MB (got ${"%.2f".format(retainedAfterMb)} MB)",
      retainedAfterMb < 25.0
    )
  }

  // =========================================================================
  // 8. Word-by-word Timeline Synchronization Test
  // =========================================================================
  @Test
  fun test08_wordByWordTimelineSynchronization() {
    val timeline = Timeline(
      videoClips = listOf(
        VideoClip(
          id = "fast_clip",
          uri = "file:///talk_part1.mp4",
          name = "talk_part1.mp4",
          timelineStartMs = 10_000L,
          durationMs = 4_000L,
          sourceStartMs = 4_000L,
          sourceEndMs = 10_000L,
          speed = 1.5f,
          hasAudio = true,
          isMuted = false
        ),
        VideoClip(
          id = "slow_clip",
          uri = "file:///talk_part2.mp4",
          name = "talk_part2.mp4",
          timelineStartMs = 15_000L,
          durationMs = 4_000L,
          sourceStartMs = 1_000L,
          sourceEndMs = 3_000L,
          speed = 0.5f,
          hasAudio = true,
          isMuted = false
        )
      )
    )

    val planned = TimelineCaptionPlanner.planSegments(timeline, CaptionAudioSourceMode.AUTO)
    assertEquals(2, planned.size)
    assertEquals(null, TimelineCaptionPlanner.mapFileSpanToTimeline(2_000L, 1_500L, planned[0]))

    val fastClipMapped = TimelineCaptionPlanner.mapFileSpanToTimeline(4_000L, 4_500L, planned[0])!!
    assertEquals(10_000L, fastClipMapped.first)
    assertEquals(3_000L, fastClipMapped.second)

    val sourceWordsFast = listOf(
      Triple("Every", 4_000L, 900L),
      Triple("single", 4_900L, 900L),
      Triple("word", 6_100L, 1_200L),
      Triple("syncs", 7_300L, 1_200L)
    )
    val projectedFastWords = sourceWordsFast.map { (w, srcStart, srcDur) ->
      val m = TimelineCaptionPlanner.mapFileSpanToTimeline(srcStart, srcDur, planned[0])!!
      WordTiming(word = w, startMs = m.first - fastClipMapped.first, durationMs = m.second)
    }

    val fastTextClip = TextClip(
      id = "cap_fast",
      text = "Every single word syncs",
      timelineStartMs = fastClipMapped.first,
      durationMs = fastClipMapped.second,
      subtitleStyle = "HighlightWord",
      words = projectedFastWords
    )

    assertEquals(0, CaptionRenderSyncPolicy.resolveActiveWordIndex(fastTextClip, 10_000L))
    assertEquals(0, CaptionRenderSyncPolicy.resolveActiveWordIndex(fastTextClip, 10_599L))
    assertEquals(1, CaptionRenderSyncPolicy.resolveActiveWordIndex(fastTextClip, 10_600L))
    assertEquals(1, CaptionRenderSyncPolicy.resolveActiveWordIndex(fastTextClip, 11_300L))
    assertEquals(2, CaptionRenderSyncPolicy.resolveActiveWordIndex(fastTextClip, 11_400L))
    assertEquals(3, CaptionRenderSyncPolicy.resolveActiveWordIndex(fastTextClip, 12_200L))

    val slowClipMapped = TimelineCaptionPlanner.mapFileSpanToTimeline(1_000L, 2_000L, planned[1])!!
    assertEquals(15_000L, slowClipMapped.first)
    assertEquals(4_000L, slowClipMapped.second)
    val slowTextClip = TextClip(
      id = "cap_slow",
      text = "Slow motion",
      timelineStartMs = slowClipMapped.first,
      durationMs = slowClipMapped.second,
      subtitleStyle = "SingleWord",
      words = listOf(
        WordTiming("Slow", 0L, 2_000L),
        WordTiming("motion", 2_000L, 2_000L)
      )
    )
    assertEquals("Slow", CaptionRenderSyncPolicy.evaluatePreviewFrame(slowTextClip, 16_999L).visibleText)
    assertEquals("motion", CaptionRenderSyncPolicy.evaluatePreviewFrame(slowTextClip, 17_000L).visibleText)

    for (clip in listOf(fastTextClip, slowTextClip)) {
      var prevIdx = -1
      var t = clip.timelineStartMs
      while (t < clip.timelineStartMs + clip.durationMs) {
        val idx = CaptionRenderSyncPolicy.resolveActiveWordIndex(clip, t)
        assertTrue("Active word index must never regress ($prevIdx -> $idx at ${t}ms)", idx >= prevIdx)
        prevIdx = idx
        t += 5L
      }
    }
  }

  // =========================================================================
  // 9. Caption Preview vs Export Policy Parity Test
  // =========================================================================
  @Test
  fun test09_captionPreviewVsExportComparison() {
    val baseWords = listOf(
      WordTiming("آج", 0L, 450L),
      WordTiming("کی", 450L, 350L),
      WordTiming("ویڈیو", 850L, 650L),
      WordTiming("بہترین", 1_500L, 700L),
      WordTiming("ہے", 2_200L, 500L)
    )

    for (preset in CaptionStyleCatalog.BUILT_IN_PRESETS) {
      val clip = preset.applyTo(
        TextClip(
          id = "parity_${preset.id}",
          text = "آج کی ویڈیو بہترین ہے",
          timelineStartMs = 1_000L,
          durationMs = 2_700L,
          words = baseWords
        )
      )

      for (stepMs in listOf(33L, 16L)) {
        var posMs = 500L
        while (posMs <= 4_200L) {
          val previewFrame = CaptionRenderSyncPolicy.evaluatePreviewFrame(clip, posMs, 1080, 1920)
          val exportFrame = CaptionRenderSyncPolicy.evaluateExportFrame(clip, posMs, 1080, 1920)

          assertEquals(previewFrame.isVisibleOnTimeline, exportFrame.isVisibleOnTimeline)
          assertEquals(previewFrame.visibleText, exportFrame.visibleText)
          assertEquals(previewFrame.activeWordIndex, exportFrame.activeWordIndex)
          assertEquals(previewFrame.wordRoles, exportFrame.wordRoles)
          assertEquals(previewFrame.singleWordScaleMultiplier, exportFrame.singleWordScaleMultiplier, 1e-6f)
          assertEquals(previewFrame.highlightColorArgb, exportFrame.highlightColorArgb)
          assertEquals(previewFrame.isRtlScript, exportFrame.isRtlScript)
          posMs += stepMs
        }
      }
    }

    val karaokePreset = checkNotNull(CaptionStyleCatalog.findById("preset_karaoke_fill"))
    val karaokeClip = karaokePreset.applyTo(
      TextClip(
        id = "k1",
        text = "One two three",
        timelineStartMs = 0L,
        durationMs = 1_500L,
        words = listOf(
          WordTiming("One", 0L, 500L),
          WordTiming("two", 500L, 500L),
          WordTiming("three", 1_000L, 500L)
        )
      )
    )
    val f0 = CaptionRenderSyncPolicy.evaluateExportFrame(karaokeClip, 100L)
    val f1 = CaptionRenderSyncPolicy.evaluateExportFrame(karaokeClip, 600L)
    val f2 = CaptionRenderSyncPolicy.evaluateExportFrame(karaokeClip, 1_100L)
    assertNotEquals(f0.gpuTextureCacheHash, f1.gpuTextureCacheHash)
    assertNotEquals(f1.gpuTextureCacheHash, f2.gpuTextureCacheHash)

    val noEffectsHash = CaptionRenderSyncPolicy.computeGpuTextureCacheHash(
      karaokeClip.copy(hasGlow = false, hasShadow = false), 100L, 1080, 1920
    )
    val bothEffectsHash = CaptionRenderSyncPolicy.computeGpuTextureCacheHash(
      karaokeClip.copy(hasGlow = true, hasShadow = true), 100L, 1080, 1920
    )
    assertNotEquals(noEffectsHash, bothEffectsHash)
  }

  // =========================================================================
  // 10. Cancel & Re-Generate Test (NEVER silently skips native C++ cancel!)
  // =========================================================================
  @Test
  fun test10_cancelAndRegenerateCaptions() {
    val cancelJob = Job()
    var chunksEmittedBeforeCancel = 0
    val cancellableExtractor = object : AudioExtractor {
      override fun probe(uri: Uri): AudioInfo =
        AudioInfo(hasAudioTrack = true, durationUs = 20_000_000L, sampleRateHint = 16_000)

      override fun extract(uri: Uri, targetSampleRate: Int): Flow<AudioChunk> =
        extractWindow(uri, targetSampleRate, 0L, Long.MAX_VALUE)

      override fun extractWindow(uri: Uri, targetSampleRate: Int, startUs: Long, endUs: Long): Flow<AudioChunk> = flow {
        for (i in 0 until 20) {
          chunksEmittedBeforeCancel++
          if (i == 3) cancelJob.cancel()
          emit(AudioChunk(FloatArray(16_000) { 0.2f }, i * 1_000_000L, 16_000))
        }
      }
    }

    val fastOfflineEngine = object : PcmSpeechRecognitionEngine {
      override val id: String = "offline-whisper"
      override val isOffline: Boolean = true
      private val avail = MutableStateFlow<ProviderAvailability>(ProviderAvailability.Available)
      override val availability: StateFlow<ProviderAvailability> get() = avail
      override fun supportedLanguages(): Set<String> = setOf("*")
      override suspend fun transcribe(
        source: SpeechSource,
        options: RecognitionOptions,
        onProgress: (RecognitionProgress) -> Unit
      ): SpeechRecognitionResult = error("unexpected")

      override suspend fun transcribePreloadedPcm(
        samples: FloatArray,
        sampleRateHz: Int,
        speechRegions: List<SpeechRegion>,
        options: RecognitionOptions,
        onProgress: (RecognitionProgress) -> Unit
      ): SpeechRecognitionResult = SpeechRecognitionResult(
        providerId = id,
        languageTag = "en",
        utterances = listOf(
          RecognizedUtterance(
            text = "Regenerated clean caption",
            startUs = 0L,
            endUs = 1_800_000L,
            words = listOf(
              RecognizedWord("Regenerated", 0L, 600_000L, 0.98f),
              RecognizedWord("clean", 600_000L, 1_200_000L, 0.98f),
              RecognizedWord("caption", 1_200_000L, 1_800_000L, 0.98f)
            )
          )
        )
      )
    }

    val cancelEngine = AutoCaptionEngine(
      registry = SpeechRecognitionProviderRegistry(listOf(fastOfflineEngine)),
      extractor = cancellableExtractor,
      diarizer = SingleSpeakerDiarizationEngine()
    )

    var caughtCancel = false
    val sawCompletedOnCancelledRun = AtomicBoolean(false)
    try {
      runSuspendBlocking(context = cancelJob) {
        cancelEngine.generate(
          mediaUri = Uri.parse("file:///cancellable.mp4"),
          options = AutoCaptionOptions(languageTag = "en")
        ) { state ->
          if (state is CaptionGenerationState.Completed) sawCompletedOnCancelledRun.set(true)
        }
      }
    } catch (_: CancellationException) {
      caughtCancel = true
    }
    assertTrue(caughtCancel)
    assertFalse(sawCompletedOnCancelledRun.get())
    assertTrue(chunksEmittedBeforeCancel <= 5)

    val manualUserTitle = TextClip(
      id = "user_title_1",
      text = "My Vlog Intro Title",
      timelineStartMs = 0L,
      durationMs = 3_000L,
      trackIndex = 2,
      autoCaptionRun = null
    )
    val initialTimeline = Timeline(textClips = listOf(manualUserTitle))
    val firstBatch = listOf(
      TextClip(id = "old_1", text = "Old caption 1", timelineStartMs = 0L, durationMs = 1_500L),
      TextClip(id = "old_2", text = "Old caption 2", timelineStartMs = 1_500L, durationMs = 1_500L)
    )
    val afterRun1 = TimelineCaptionPlanner.replaceAutoCaptionBatchOnTimeline(
      timeline = initialTimeline,
      clips = firstBatch,
      runId = "auto_run_1",
      speakers = listOf(TimelineSpeaker("spk_1", "Speaker 1", 0xFF4A90D9L))
    )
    val secondBatch = listOf(
      TextClip(id = "new_0", text = "Regenerated clean caption", timelineStartMs = 0L, durationMs = 1_800L)
    )
    val afterRun2 = TimelineCaptionPlanner.replaceAutoCaptionBatchOnTimeline(
      timeline = afterRun1,
      clips = secondBatch,
      runId = "auto_run_2"
    )
    assertEquals(0, afterRun2.textClips.count { it.autoCaptionRun == "auto_run_1" })
    assertEquals(1, afterRun2.textClips.count { it.autoCaptionRun == "auto_run_2" })
    assertEquals(listOf("My Vlog Intro Title"), afterRun2.textClips.filter { it.autoCaptionRun == null }.map { it.text })

    // Part B: Mandatory real native C++ mid-inference nativeCancel(ctx) + immediate Re-Generate!
    val modelFile = requireOrAssumeNativeWhisper()
    val ctx = WhisperNativeBridge.nativeInitFromFile(modelFile.absolutePath)
    assertTrue("Whisper context must initialize", ctx != 0L)
    try {
      val englishPcm = readWavMono16k(resolveRepoFile("app/src/test/resources/captions/english_sample.wav"))
      val startedLatch = CountDownLatch(1)
      val finishedLatch = CountDownLatch(1)
      val workerError = AtomicBoolean(false)

      val worker = Thread {
        try {
          WhisperNativeBridge.nativeTranscribe(
            handlePtr = ctx,
            samples = englishPcm,
            numThreads = 2,
            language = "en",
            translate = false,
            wordTimestamps = true,
            maxSegmentChars = 48,
            progressCallback = object : WhisperProgressCallback {
              override fun onProgress(percent: Int) {
                startedLatch.countDown()
                WhisperNativeBridge.nativeCancel(ctx)
              }
            }
          )
        } catch (_: Throwable) {
          workerError.set(true)
        } finally {
          startedLatch.countDown()
          finishedLatch.countDown()
        }
      }
      worker.start()
      assertTrue("Native Whisper inference must start promptly", startedLatch.await(10, TimeUnit.SECONDS))
      val cancelSentNs = System.nanoTime()
      WhisperNativeBridge.nativeCancel(ctx)
      assertTrue("Native Whisper must abort cleanly without hanging", finishedLatch.await(10, TimeUnit.SECONDS))
      val cancelLatencyMs = (System.nanoTime() - cancelSentNs) / 1_000_000.0
      assertTrue("Native abort latency must be < 500ms, got ${cancelLatencyMs}ms", cancelLatencyMs < 500.0)
      assertFalse("Native abort must not throw JNI crashes/exceptions", workerError.get())

      val regenRawJson = WhisperNativeBridge.nativeTranscribe(
        handlePtr = ctx,
        samples = englishPcm,
        numThreads = 2,
        language = "en",
        translate = false,
        wordTimestamps = true,
        maxSegmentChars = 48,
        progressCallback = null
      )
      val regenParsed = WhisperResultParser.parse(regenRawJson)
      val regenText = regenParsed.segments.joinToString(" ") { it.text }.lowercase()
      assertTrue(
        "Re-generation on same Whisper handle after nativeCancel must succeed cleanly, got: '$regenText'",
        regenText.contains("fellow") && regenText.contains("country")
      )
    } finally {
      WhisperNativeBridge.nativeFree(ctx)
    }
  }

  // =========================================================================
  // 11. Real Audio Prerequisite Guard Test (Never Silently Passes!)
  // =========================================================================
  @Test
  fun test11_missingModelOrNativeLibraryNeverSilentlyPasses() {
    // 1. Optional local mode (mandatoryMode = false): missing native lib MUST throw AssumptionViolatedException (SKIP)!
    var skippedWhenNativeMissing = false
    try {
      enforceNativeAndModelPrerequisite(nativeLoaded = false, modelFile = null, mandatoryMode = false)
      fail("Real audio test MUST NOT return normally when native library is missing!")
    } catch (_: AssumptionViolatedException) {
      skippedWhenNativeMissing = true
    }
    assertTrue("Missing native library in local mode must trigger Assume skip", skippedWhenNativeMissing)

    // 2. Optional local mode (mandatoryMode = false): missing model MUST throw AssumptionViolatedException (SKIP)!
    var skippedWhenModelMissing = false
    try {
      enforceNativeAndModelPrerequisite(
        nativeLoaded = true,
        modelFile = File("/nonexistent/ggml-tiny-q5_1.bin"),
        mandatoryMode = false
      )
      fail("Real audio test MUST NOT return normally when model file is missing!")
    } catch (_: AssumptionViolatedException) {
      skippedWhenModelMissing = true
    }
    assertTrue("Missing model file in local mode must trigger Assume skip", skippedWhenModelMissing)

    // 3. Mandatory CI mode (mandatoryMode = true): missing native lib or model MUST throw AssertionError (FAIL)!
    var failedInCiWhenModelMissing = false
    try {
      enforceNativeAndModelPrerequisite(
        nativeLoaded = true,
        modelFile = File("/nonexistent/ggml-tiny-q5_1.bin"),
        mandatoryMode = true
      )
    } catch (_: AssertionError) {
      failedInCiWhenModelMissing = true
    }
    assertTrue("Mandatory CI mode must hard-fail with AssertionError when model is missing", failedInCiWhenModelMissing)
  }

  // =========================================================================
  // 12. Urdu & Hindi Code-Switching Test (Preserves English Words!)
  // =========================================================================
  @Test
  fun test12_urduAndHindiCodeSwitchingPreservesEnglishWords() {
    val modelFile = requireOrAssumeNativeWhisper()
    val whisperEngine = NativeJniWhisperEngine(modelFile)

    // Case A: Single-speaker real Hindi-English code-switched recording ("Rahul Sharma ... meeting ... presentation ... project slides")
    val hiEnWav = resolveRepoFile("app/src/test/resources/captions/hindi_english_mixed.wav")
    val hiEnPcm = readWavMono16k(hiEnWav)
    for (langMode in listOf("hi", "auto")) {
      val hiEnProject = runSuspendBlocking {
        AutoCaptionEngine(
          registry = SpeechRecognitionProviderRegistry(listOf(whisperEngine)),
          extractor = WavFixtureAudioExtractor(hiEnPcm),
          diarizer = SingleSpeakerDiarizationEngine()
        ).generate(
          mediaUri = Uri.parse("file://${hiEnWav.absolutePath}?mode=$langMode"),
          options = AutoCaptionOptions(languageTag = langMode)
        ) {}
      }
      val hiEnTranscript = hiEnProject.tracks.first().clips.joinToString(" ") { it.displayText }.lowercase()
      val preservedEnglishCount = listOf("rahul", "sharma", "meeting", "presentation", "project", "slides", "ready")
        .count { hiEnTranscript.contains(it) }
      assertTrue(
        "Hindi-English code-switched speech (mode=$langMode) MUST preserve naturally spoken English words without global suppression (matched=$preservedEnglishCount in '$hiEnTranscript')",
        preservedEnglishCount >= 3
      )
    }

    // Case B: Intra-utterance Hindi + embedded English proper noun ("Namaste, मेरा नाम VoiceTrace ... सकते है")
    val hiSampleWav = resolveRepoFile("app/src/test/resources/captions/hindi_sample.wav")
    val hiSamplePcm = readWavMono16k(hiSampleWav)
    val hiIntraProject = runSuspendBlocking {
      AutoCaptionEngine(
        registry = SpeechRecognitionProviderRegistry(listOf(whisperEngine)),
        extractor = WavFixtureAudioExtractor(hiSamplePcm),
        diarizer = SingleSpeakerDiarizationEngine()
      ).generate(
        mediaUri = Uri.parse("file://${hiSampleWav.absolutePath}?intra=1"),
        options = AutoCaptionOptions(languageTag = "hi")
      ) {}
    }
    val hiIntraText = hiIntraProject.tracks.first().clips.joinToString(" ") { it.displayText }
    val hasDevanagari = hiIntraText.any { it.code in 0x0900..0x097F }
    val hasEmbeddedAsciiEnglish = hiIntraText.any { it in 'A'..'Z' || it in 'a'..'z' }
    assertTrue("Intra-utterance Hindi+English must retain Devanagari script in '$hiIntraText'", hasDevanagari)
    assertTrue("Intra-utterance Hindi+English must NOT suppress ASCII English words in '$hiIntraText'", hasEmbeddedAsciiEnglish)

    // Case C: Real Urdu-English code-switched recording (Urdu clause + English clause in BOTH "ur" and "auto" modes!)
    val urEnWav = resolveRepoFile("app/src/test/resources/captions/urdu_english_mixed.wav")
    val urEnPcm = readWavMono16k(urEnWav)
    for (langMode in listOf("ur", "auto")) {
      val urEnProject = runSuspendBlocking {
        AutoCaptionEngine(
          registry = SpeechRecognitionProviderRegistry(listOf(whisperEngine)),
          extractor = WavFixtureAudioExtractor(urEnPcm),
          diarizer = SingleSpeakerDiarizationEngine()
        ).generate(
          mediaUri = Uri.parse("file://${urEnWav.absolutePath}?mode=$langMode"),
          options = AutoCaptionOptions(languageTag = langMode)
        ) {}
      }
      val urEnTranscript = urEnProject.tracks.first().clips.joinToString(" ") { it.displayText }
      val urEnLower = urEnTranscript.lowercase()
      val hasUrduNastaliq = urEnTranscript.any { it.code in 0x0600..0x06FF }
      val matchedEnglishWords = listOf("day", "calm", "people", "going", "about", "daily", "routine")
        .count { urEnLower.contains(it) }
      assertTrue(
        "Urdu-English code-switched recording (mode=$langMode) must retain Urdu Nastaliq script in '$urEnTranscript'",
        hasUrduNastaliq
      )
      assertTrue(
        "Urdu-English code-switched recording (mode=$langMode) must preserve spoken English words (matched=$matchedEnglishWords in '$urEnTranscript')",
        matchedEnglishWords >= 2
      )
    }
  }

  // =========================================================================
  // 13. Real Multi-Speaker Diarization Test (Separation & Multi-Turn Consistency!)
  // =========================================================================
  @Test
  fun test13_realMultiSpeakerDiarizationSeparationAndConsistency() {
    val modelFile = requireOrAssumeNativeWhisper()
    val whisperEngine = NativeJniWhisperEngine(modelFile)

    // Part A: 4-turn alternating real human conversation (Speaker A [Amelia] -> Speaker B [Mike] -> A -> B)
    // Turn windows: Turn0 [0..3.1s], Turn1 [3.85..7.15s], Turn2 [7.90..11.30s], Turn3 [12.05..15.45s]
    val dialogueWav = resolveRepoFile("app/src/test/resources/captions/multi_speaker_dialogue.wav")
    val dialoguePcm = readWavMono16k(dialogueWav)
    val dialogueProject = runSuspendBlocking {
      AutoCaptionEngine(
        registry = SpeechRecognitionProviderRegistry(listOf(whisperEngine)),
        extractor = WavFixtureAudioExtractor(dialoguePcm),
        diarizer = MfccDiarizationEngine(maxSpeakers = 3)
      ).generate(
        mediaUri = Uri.parse("file://${dialogueWav.absolutePath}"),
        options = AutoCaptionOptions(languageTag = "en", detectSpeakers = true)
      ) {}
    }

    assertEquals(
      "Real 2-speaker human dialogue must identify 2 distinct speakers (found: ${dialogueProject.speakers.map { it.id }})",
      2,
      dialogueProject.speakers.size
    )
    val dialogueWords = dialogueProject.tracks.first().clips.flatMap { it.words }
    assertTrue("Expected >= 16 recognized words across 4 human dialogue turns, got ${dialogueWords.size}", dialogueWords.size >= 16)

    fun dominantSpeakerInWindow(startMs: Long, endMs: Long): String {
      val inWin = dialogueWords.filter {
        val midMs = (it.start.micros + it.end.micros) / 2000L
        midMs in startMs..endMs && !it.speakerId.isNullOrBlank()
      }
      assertTrue("Expected recognized words in turn window [$startMs..$endMs]ms", inWin.isNotEmpty())
      return inWin.groupingBy { it.speakerId!! }.eachCount().maxBy { it.value }.key
    }

    val turn0Spk = dominantSpeakerInWindow(0L, 3_100L)
    val turn1Spk = dominantSpeakerInWindow(3_850L, 7_150L)
    val turn2Spk = dominantSpeakerInWindow(7_900L, 11_300L)
    val turn3Spk = dominantSpeakerInWindow(12_050L, 15_450L)

    assertNotEquals("Speaker A (Turn 0) and Speaker B (Turn 1) MUST be separated!", turn0Spk, turn1Spk)
    assertEquals("Speaker A consistency: Turn 0 and Turn 2 MUST get the same speakerId!", turn0Spk, turn2Spk)
    assertEquals("Speaker B consistency: Turn 1 and Turn 3 MUST get the same speakerId!", turn1Spk, turn3Spk)

    // Part B: Real spontaneous overlapping 2-speaker interview (pyannote-audio Diane & Sheila)
    val interviewWav = resolveRepoFile("app/src/test/resources/captions/multi_speaker_interview.wav")
    val interviewPcm = readWavMono16k(interviewWav)
    val interviewProject = runSuspendBlocking {
      AutoCaptionEngine(
        registry = SpeechRecognitionProviderRegistry(listOf(whisperEngine)),
        extractor = WavFixtureAudioExtractor(interviewPcm),
        diarizer = MfccDiarizationEngine(maxSpeakers = 3)
      ).generate(
        mediaUri = Uri.parse("file://${interviewWav.absolutePath}"),
        options = AutoCaptionOptions(languageTag = "en", detectSpeakers = true)
      ) {}
    }
    assertEquals(
      "Real spontaneous 2-speaker interview must separate into 2 speakers",
      2,
      interviewProject.speakers.size
    )
    val distinctWordSpeakers = interviewProject.tracks.first().clips
      .flatMap { it.words }
      .mapNotNull { it.speakerId }
      .toSet()
    assertEquals("Words in spontaneous interview must span both spk_1 and spk_2", 2, distinctWordSpeakers.size)

    // Part C: Single-speaker control (real human Urdu monologue must remain 1 speaker!)
    val singleUrduWav = resolveRepoFile("app/src/test/resources/captions/urdu_sample.wav")
    val singleUrduProject = runSuspendBlocking {
      AutoCaptionEngine(
        registry = SpeechRecognitionProviderRegistry(listOf(whisperEngine)),
        extractor = WavFixtureAudioExtractor(readWavMono16k(singleUrduWav)),
        diarizer = MfccDiarizationEngine(maxSpeakers = 3)
      ).generate(
        mediaUri = Uri.parse("file://${singleUrduWav.absolutePath}?single_ctrl=1"),
        options = AutoCaptionOptions(languageTag = "ur", detectSpeakers = true)
      ) {}
    }
    assertEquals("Single human speaker recording must NOT be falsely split into multiple speakers", 1, singleUrduProject.speakers.size)
  }

  // =========================================================================
  // 14. Rendered Caption Bitmap Frame Comparison (Karaoke, SingleWord, Urdu RTL & Nastaliq!)
  // =========================================================================
  @Test
  fun test14_renderedCaptionBitmapsPreviewVsExportKaraokeUrduNastaliqRtl() {
    val nastaliqFontFile = resolveRepoFile("app/src/main/assets/fonts/urdu/NotoNastaliqUrdu-Regular.ttf")
    assertTrue("Bundled NotoNastaliqUrdu-Regular.ttf must exist at ${nastaliqFontFile.absolutePath}", nastaliqFontFile.isFile)
    val nastaliqBaseFont = AwtFont.createFont(AwtFont.TRUETYPE_FONT, nastaliqFontFile)
    val latinBaseFont = AwtFont("SansSerif", AwtFont.BOLD, 36)

    // Renders an ARGB_8888 caption frame from EvaluatedCaptionSyncFrame (mirroring TextLayerRenderer & GpuCompositionRenderer)
    fun rasterizeCaptionFrame(
      clip: TextClip,
      eval: CaptionRenderSyncPolicy.EvaluatedCaptionSyncFrame,
      width: Int = 720,
      height: Int = 400
    ): BufferedImage {
      val img = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
      val g = img.createGraphics()
      try {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON)
        g.color = AwtColor(0, 0, 0, 255)
        g.fillRect(0, 0, width, height)
        if (!eval.isVisibleOnTimeline || eval.visibleText.isBlank()) return img

        val text = Normalizer.normalize(eval.visibleText, Normalizer.Form.NFC)
        val scaleFactor = width.toFloat() / 360f
        val fontSizePx = clip.fontSizeSp * scaleFactor * clip.scale * eval.singleWordScaleMultiplier
        val font = if (eval.isRtlScript) {
          nastaliqBaseFont.deriveFont(AwtFont.PLAIN, fontSizePx)
        } else {
          latinBaseFont.deriveFont(AwtFont.BOLD, fontSizePx)
        }

        val attr = AttributedString(text)
        attr.addAttribute(TextAttribute.FONT, font)
        attr.addAttribute(
          TextAttribute.RUN_DIRECTION,
          if (eval.isRtlScript) TextAttribute.RUN_DIRECTION_RTL else TextAttribute.RUN_DIRECTION_LTR
        )

        val baseColor = AwtColor(eval.baseTextColorArgb.toInt(), true)
        val hiColor = AwtColor(eval.highlightColorArgb.toInt(), true)
        attr.addAttribute(TextAttribute.FOREGROUND, baseColor)

        // Apply per-word Karaoke / HighlightWord spans in logical character order (Bidi shapes RTL visually!)
        if (clip.subtitleStyle.lowercase() in setOf("karaoke", "highlightword") && eval.wordRoles.isNotEmpty()) {
          var cursor = 0
          var wordIdx = 0
          while (cursor < text.length && wordIdx < eval.wordRoles.size) {
            while (cursor < text.length && text[cursor].isWhitespace()) cursor++
            val wStart = cursor
            while (cursor < text.length && !text[cursor].isWhitespace()) cursor++
            if (cursor > wStart) {
              val role = eval.wordRoles[wordIdx]
              if (role == CaptionRenderSyncPolicy.WordVisualRole.KARAOKE_SPOKEN ||
                role == CaptionRenderSyncPolicy.WordVisualRole.ACTIVE_HIGHLIGHT
              ) {
                attr.addAttribute(TextAttribute.FOREGROUND, hiColor, wStart, cursor)
              }
              wordIdx++
            }
          }
        }

        val frc = FontRenderContext(null, true, true)
        val layout = TextLayout(attr.iterator, frc)
        val drawX = (width - layout.advance) / 2f
        val drawY = (height / 2f) + (layout.ascent - layout.descent) / 2f
        layout.draw(g, drawX, drawY)
      } finally {
        g.dispose()
      }
      return img
    }

    fun countYellowHighlightPixels(img: BufferedImage, xStartFrac: Float = 0f, xEndFrac: Float = 1f): Int {
      val x0 = (img.width * xStartFrac).roundToInt().coerceIn(0, img.width - 1)
      val x1 = (img.width * xEndFrac).roundToInt().coerceIn(x0 + 1, img.width)
      var count = 0
      for (y in 0 until img.height) {
        for (x in x0 until x1) {
          val argb = img.getRGB(x, y)
          val r = (argb ushr 16) and 0xFF
          val gr = (argb ushr 8) and 0xFF
          val b = argb and 0xFF
          if (r > 190 && gr > 160 && b < 90) count++
        }
      }
      return count
    }

    fun pixelDiffCount(a: BufferedImage, b: BufferedImage): Int {
      assertEquals(a.width, b.width)
      assertEquals(a.height, b.height)
      var diffs = 0
      for (y in 0 until a.height) {
        for (x in 0 until a.width) {
          if (a.getRGB(x, y) != b.getRGB(x, y)) diffs++
        }
      }
      return diffs
    }

    // 1. Urdu Nastaliq RTL Karaoke Caption Clip ("آج کی ویڈیو بہترین ہے")
    val urduText = "آج کی ویڈیو بہترین ہے"
    val bidi = Bidi(urduText, Bidi.DIRECTION_DEFAULT_RIGHT_TO_LEFT)
    assertTrue("Urdu caption text must resolve to RTL Bidi direction", bidi.isRightToLeft)

    val urduKaraokeClip = TextClip(
      id = "render_ur_karaoke",
      text = urduText,
      timelineStartMs = 1_000L,
      durationMs = 2_500L,
      fontSizeSp = 24f,
      fontFamily = "Noto Nastaliq Urdu",
      subtitleStyle = "Karaoke",
      textColor = 0xFFFFFFFFL,
      highlightColor = 0xFFFFD600L,
      words = listOf(
        WordTiming("آج", 0L, 500L),
        WordTiming("کی", 500L, 500L),
        WordTiming("ویڈیو", 1_000L, 500L),
        WordTiming("بہترین", 1_500L, 500L),
        WordTiming("ہے", 2_000L, 500L)
      )
    )

    val timestampsMs = listOf(1_150L, 1_650L, 2_150L, 2_650L, 3_150L)
    val totalYellowByWord = ArrayList<Int>()
    var firstWordImg: BufferedImage? = null
    var lastWordImg: BufferedImage? = null

    for ((idx, ts) in timestampsMs.withIndex()) {
      val previewEval = CaptionRenderSyncPolicy.evaluatePreviewFrame(urduKaraokeClip, ts, 720, 400)
      val exportEval = CaptionRenderSyncPolicy.evaluateExportFrame(urduKaraokeClip, ts, 720, 400)
      val previewImg = rasterizeCaptionFrame(urduKaraokeClip, previewEval)
      val exportImg = rasterizeCaptionFrame(urduKaraokeClip, exportEval)

      assertEquals(
        "Rendered Preview vs Export bitmap MUST have 0 differing pixels at ${ts}ms",
        0,
        pixelDiffCount(previewImg, exportImg)
      )
      val yellowPx = countYellowHighlightPixels(exportImg)
      totalYellowByWord += yellowPx
      if (idx == 0) firstWordImg = exportImg
      if (idx == timestampsMs.lastIndex) lastWordImg = exportImg
    }

    // Verify Karaoke active-word sweep fills progressively more Nastaliq glyph ink at each spoken word!
    for (i in 1 until totalYellowByWord.size) {
      assertTrue(
        "Karaoke yellow Nastaliq ink must grow monotonically across words ($totalYellowByWord)",
        totalYellowByWord[i] > totalYellowByWord[i - 1]
      )
    }

    // Verify RTL spatial ordering: at word 0 ("آج", t=1150ms), yellow Nastaliq glyphs MUST sit on the RIGHT half!
    val w0RightYellow = countYellowHighlightPixels(firstWordImg!!, 0.50f, 0.98f)
    val w0LeftYellow = countYellowHighlightPixels(firstWordImg!!, 0.02f, 0.50f)
    assertTrue(
      "Urdu Nastaliq RTL word 0 ('آج') must highlight on the RIGHT side first (right=$w0RightYellow, left=$w0LeftYellow)",
      w0RightYellow > w0LeftYellow && w0RightYellow > 50
    )
    // By the final word ("ہے", t=3150ms), the LEFT half is now highlighted too!
    val wLastLeftYellow = countYellowHighlightPixels(lastWordImg!!, 0.02f, 0.50f)
    assertTrue(
      "By the final RTL word ('ہے'), the LEFT half of the Urdu line must also be highlighted (left=$wLastLeftYellow)",
      wLastLeftYellow > w0LeftYellow + 50
    )

    // 2. SingleWord pop-bounce bitmap comparison at identical timestamps
    val singleWordClip = checkNotNull(CaptionStyleCatalog.findById("preset_single_word")).applyTo(
      TextClip(
        id = "render_sw",
        text = "Action now",
        timelineStartMs = 0L,
        durationMs = 1_000L,
        words = listOf(WordTiming("Action", 0L, 500L), WordTiming("now", 500L, 500L))
      )
    )
    for (ts in listOf(20L, 75L, 250L, 520L, 750L)) {
      val pImg = rasterizeCaptionFrame(singleWordClip, CaptionRenderSyncPolicy.evaluatePreviewFrame(singleWordClip, ts, 720, 400))
      val eImg = rasterizeCaptionFrame(singleWordClip, CaptionRenderSyncPolicy.evaluateExportFrame(singleWordClip, ts, 720, 400))
      assertEquals("SingleWord Preview vs Export bitmap mismatch at ${ts}ms", 0, pixelDiffCount(pImg, eImg))
    }
  }

  // =========================================================================
  // 15. 30-Minute Real-Speech Performance, Native RSS, CPU, Cancellation & Low-Memory Test
  // =========================================================================
  @Test
  fun test15_thirtyMinuteRealSpeechPerformanceNativeMemoryCpuAndLowMem() {
    val modelFile = requireOrAssumeNativeWhisper()
    // Release shared test handle before measuring single-engine native RSS lifecycle so two
    // simultaneous 220 MB whisper_context instances do not overlap in process memory.
    releaseSharedWhisperHandle()

    val realEn = readWavMono16k(resolveRepoFile("app/src/test/resources/captions/english_sample.wav"))
    val realUr = readWavMono16k(resolveRepoFile("app/src/test/resources/captions/urdu_sample.wav"))
    val realHiEn = readWavMono16k(resolveRepoFile("app/src/test/resources/captions/hindi_english_mixed.wav"))
    val real2Spk = readWavMono16k(resolveRepoFile("app/src/test/resources/captions/multi_speaker_dialogue.wav"))
    val realClips = listOf(
      real2Spk.copyOfRange(0, min(real2Spk.size, 16_000 * 7)), // Amelia + Mike 2-speaker real audio
      realEn.copyOfRange(0, min(realEn.size, 16_000 * 6)),     // JFK real English audio
      realUr.copyOfRange(0, min(realUr.size, 16_000 * 5)),     // Hamza real Urdu audio
      realHiEn.copyOfRange(0, min(realHiEn.size, 16_000 * 6))  // Rahul real Hindi-English audio
    )

    fun readProcVmKb(field: String): Long {
      val statusFile = File("/proc/self/status")
      if (!statusFile.isFile) return -1L
      val line = statusFile.useLines { lines -> lines.firstOrNull { it.startsWith("$field:") } } ?: return -1L
      return line.substringAfter(':').trim().substringBefore(' ').trim().toLongOrNull() ?: -1L
    }

    fun readProcessCpuTimeMs(): Long {
      val statFile = File("/proc/self/stat")
      if (statFile.isFile) {
        val raw = runCatching { statFile.readText() }.getOrNull()
        if (raw != null) {
          val afterComm = raw.substringAfterLast(") ").split(' ')
          // Fields after ") ": [0]=state, ..., [11]=utime, [12]=stime (100 Hz USER_HZ ticks = 10ms each)
          if (afterComm.size > 12) {
            val utime = afterComm[11].toLongOrNull() ?: 0L
            val stime = afterComm[12].toLongOrNull() ?: 0L
            return (utime + stime) * 10L
          }
        }
      }
      return 0L
    }

    val memBean = ManagementFactory.getMemoryMXBean()
    System.gc()
    val heapBeforeMb = memBean.heapMemoryUsage.used / (1024.0 * 1024.0)
    val rssBeforeModelKb = readProcVmKb("VmRSS")

    // Prewarm a single native whisper_context handle (matching OfflineWhisperSpeechEngine singleton!)
    val sharedHandle = WhisperNativeBridge.nativeInitFromFile(modelFile.absolutePath)
    assertTrue("Native Whisper handle must initialize for 30-min benchmark", sharedHandle != 0L)

    val rssAfterInitKb = readProcVmKb("VmRSS")
    val peakHeapUsedBytes = AtomicLong(memBean.heapMemoryUsage.used)
    val peakNativeRssKb = AtomicLong(rssAfterInitKb)

    val totalSeconds = 30 * 60 // 1,800s = 30 minutes = 28,800,000 samples @ 16 kHz
    val sampleRate = 16_000
    val totalDurationUs = totalSeconds * 1_000_000L

    // Streams 30 minutes (28,800,000 samples) with real human speech islands placed across the timeline
    // (epochs 0, 4, 8, 12, 14 carry real multi-speaker / English / Urdu / Hindi-English recordings!)
    val realThirtyMinExtractor = object : AudioExtractor {
      override fun probe(uri: Uri): AudioInfo = AudioInfo(
        hasAudioTrack = true,
        durationUs = totalDurationUs,
        sampleRateHint = sampleRate
      )

      override fun extract(uri: Uri, targetSampleRate: Int): Flow<AudioChunk> =
        extractWindow(uri, targetSampleRate, 0L, Long.MAX_VALUE)

      override fun extractWindow(uri: Uri, targetSampleRate: Int, startUs: Long, endUs: Long): Flow<AudioChunk> = flow {
        val stepSec = 10
        val silenceChunk = FloatArray(sampleRate * stepSec)
        for (sec in 0 until totalSeconds step stepSec) {
          val epochIdx = sec / 120 // 0..14
          val offsetInEpochSec = sec % 120
          val activeEpochs = mapOf(0 to 0, 4 to 1, 8 to 2, 12 to 3, 14 to 0)
          val clipIdx = activeEpochs[epochIdx]
          if (clipIdx != null && offsetInEpochSec == 10) {
            val realPcm = realClips[clipIdx]
            val padded = FloatArray(sampleRate * stepSec)
            System.arraycopy(realPcm, 0, padded, 0, min(realPcm.size, padded.size))
            emit(AudioChunk(padded, sec * 1_000_000L, sampleRate))
          } else {
            emit(AudioChunk(silenceChunk.copyOf(), sec * 1_000_000L, sampleRate))
          }
          peakHeapUsedBytes.accumulateAndGet(memBean.heapMemoryUsage.used, ::max)
          peakNativeRssKb.accumulateAndGet(readProcVmKb("VmRSS"), ::max)
        }
      }
    }

    val cpuBeforeMs = readProcessCpuTimeMs()
    val wallStartNs = System.nanoTime()
    val realProject = try {
      runSuspendBlocking {
        AutoCaptionEngine(
          registry = SpeechRecognitionProviderRegistry(
            listOf(NativeJniWhisperEngine(modelFile, prewarmedHandle = sharedHandle))
          ),
          extractor = realThirtyMinExtractor,
          diarizer = MfccDiarizationEngine(maxSpeakers = 3)
        ).generate(
          mediaUri = Uri.parse("file:///thirty_min_real_speech.wav"),
          options = AutoCaptionOptions(languageTag = "auto", detectSpeakers = true)
        ) {
          peakHeapUsedBytes.accumulateAndGet(memBean.heapMemoryUsage.used, ::max)
          peakNativeRssKb.accumulateAndGet(readProcVmKb("VmRSS"), ::max)
        }
      }
    } finally {
      WhisperNativeBridge.nativeFree(sharedHandle)
    }

    val wallElapsedMs = (System.nanoTime() - wallStartNs) / 1_000_000.0
    val cpuElapsedMs = (readProcessCpuTimeMs() - cpuBeforeMs).coerceAtLeast(0L)
    System.gc()
    val heapAfterMb = memBean.heapMemoryUsage.used / (1024.0 * 1024.0)
    val peakHeapMb = peakHeapUsedBytes.get() / (1024.0 * 1024.0)
    val rssAfterFreeKb = readProcVmKb("VmRSS")
    val vmHwmKb = readProcVmKb("VmHWM")

    println(
      "[PERF-30MIN-REAL] duration=1800s (28.8M samples) | wall=${"%.1f".format(wallElapsedMs)}ms | " +
        "cpu=${cpuElapsedMs}ms | heapBefore=${"%.1f".format(heapBeforeMb)}MB | " +
        "peakHeap=${"%.1f".format(peakHeapMb)}MB | heapAfterGc=${"%.1f".format(heapAfterMb)}MB | " +
        "rssBeforeModel=${rssBeforeModelKb / 1024}MB | rssAfterInit=${rssAfterInitKb / 1024}MB | " +
        "peakRss=${peakNativeRssKb.get() / 1024}MB | rssAfterFree=${rssAfterFreeKb / 1024}MB | " +
        "vmHwm=${vmHwmKb / 1024}MB | clips=${realProject.tracks.first().clips.size} | " +
        "speakers=${realProject.speakers.size}"
    )

    assertEquals(totalDurationUs, realProject.metadata.mediaDurationUs ?: 0L)
    val generatedClips = realProject.tracks.first().clips
    assertTrue("30-minute real-speech timeline must produce >= 8 caption clips, got ${generatedClips.size}", generatedClips.size >= 8)
    assertTrue(
      "Final caption on 30-minute real-speech stream must land in the 28:00..30:00 window (got ${generatedClips.last().timing.start.micros / 1_000_000}s)",
      generatedClips.last().timing.start.micros >= 28 * 60 * 1_000_000L
    )
    assertTrue(
      "Global 30-minute multi-speaker real-speech diarization must separate >= 2 speakers (got ${realProject.speakers.size})",
      realProject.speakers.size in 2..3
    )
    assertTrue("Retained JVM heap after GC must stay < 64 MB (got ${"%.1f".format(heapAfterMb)} MB)", heapAfterMb < 64.0)
    if (peakNativeRssKb.get() > 0L) {
      val peakRssMb = peakNativeRssKb.get() / 1024.0
      assertTrue("Peak process RSS (JVM + native Whisper q5_1) must stay < 650 MB (got ${"%.1f".format(peakRssMb)} MB)", peakRssMb < 650.0)
    }

    // Low-memory constraint verification: execute the 30-minute streaming pipeline inside a child JVM
    // capped strictly at -Xmx96m (96 MB max heap — tighter than Android Go 128 MB heap!) to prove
    // that raw 30-minute PCM (115.2 MB alone if buffered!) never accumulates in heap memory!
    val javaBin = File(System.getProperty("java.home"), "bin/java").absolutePath
    val classPath = System.getProperty("java.class.path")
    val lowMemProc = ProcessBuilder(
      javaBin,
      "-Xmx96m",
      "-Dfile.encoding=UTF-8",
      "-Djava.awt.headless=true",
      "-cp",
      classPath,
      "com.example.captions.LowMemoryThirtyMinuteProbe"
    ).redirectErrorStream(true).start()
    val lowMemOut = lowMemProc.inputStream.bufferedReader().readText()
    val finishedInTime = lowMemProc.waitFor(45, TimeUnit.SECONDS)
    assertTrue("Low-memory (-Xmx96m) 30-minute probe timed out: $lowMemOut", finishedInTime)
    assertEquals("Low-memory (-Xmx96m) 30-minute probe failed with OOM or error:\n$lowMemOut", 0, lowMemProc.exitValue())
    assertTrue("Low-memory probe must report LOWMEM_30MIN_OK, got: $lowMemOut", lowMemOut.contains("LOWMEM_30MIN_OK"))
  }
}

/**
 * Standalone `-Xmx96m` child-JVM probe executed by `test15` to prove the 30-minute (`28,800,000`
 * sample = `115.2 MB` raw PCM) `AutoCaptionEngine` + `MfccDiarizationEngine` streaming pipeline
 * completes cleanly inside a strict 96 MB mobile heap ceiling without `OutOfMemoryError`.
 */
object LowMemoryThirtyMinuteProbe {
  @JvmStatic
  fun main(args: Array<String>) {
    val maxHeapMb = Runtime.getRuntime().maxMemory() / (1024.0 * 1024.0)
    val totalSeconds = 30 * 60
    val rate = 16_000
    val extractor = object : AudioExtractor {
      override fun probe(uri: Uri): AudioInfo =
        AudioInfo(hasAudioTrack = true, durationUs = totalSeconds * 1_000_000L, sampleRateHint = rate)
      override fun extract(uri: Uri, targetSampleRate: Int): Flow<AudioChunk> =
        extractWindow(uri, targetSampleRate, 0L, Long.MAX_VALUE)
      override fun extractWindow(uri: Uri, targetSampleRate: Int, startUs: Long, endUs: Long): Flow<AudioChunk> = flow {
        val silence = FloatArray(rate * 5)
        for (sec in 0 until totalSeconds step 5) {
          val chunk = if (sec % 120 == 10) {
            FloatArray(rate * 5) { i -> (0.4 * sin(2.0 * PI * (if ((sec / 120) % 2 == 0) 120.0 else 260.0) * i / rate)).toFloat() }
          } else {
            silence.copyOf()
          }
          emit(AudioChunk(chunk, sec * 1_000_000L, rate))
        }
      }
    }
    val fastEngine = object : PcmSpeechRecognitionEngine {
      override val id: String = "offline-whisper"
      override val isOffline: Boolean = true
      private val avail = MutableStateFlow<ProviderAvailability>(ProviderAvailability.Available)
      override val availability: StateFlow<ProviderAvailability> get() = avail
      override fun supportedLanguages(): Set<String> = setOf("*")
      override suspend fun transcribe(
        source: SpeechSource,
        options: RecognitionOptions,
        onProgress: (RecognitionProgress) -> Unit
      ): SpeechRecognitionResult = error("unexpected")
      override suspend fun transcribePreloadedPcm(
        samples: FloatArray,
        sampleRateHz: Int,
        speechRegions: List<SpeechRegion>,
        options: RecognitionOptions,
        onProgress: (RecognitionProgress) -> Unit
      ): SpeechRecognitionResult {
        val slices = VadSpeechChunker.buildSlices(samples, sampleRateHz, speechRegions)
        return SpeechRecognitionResult(
          providerId = id,
          languageTag = "en",
          utterances = slices.map { s ->
            val endUs = s.startOffsetUs + (s.lengthSamples * 1_000_000L) / sampleRateHz
            RecognizedUtterance(
              text = "Low memory epoch word",
              startUs = s.startOffsetUs,
              endUs = endUs,
              words = listOf(RecognizedWord("Low", s.startOffsetUs, endUs, 0.95f))
            )
          }
        )
      }
    }

    var projectRes: Result<com.ahstudio.captions.core.model.CaptionProject>? = null
    val block: suspend () -> com.ahstudio.captions.core.model.CaptionProject = {
      AutoCaptionEngine(
        registry = SpeechRecognitionProviderRegistry(listOf(fastEngine)),
        extractor = extractor,
        diarizer = MfccDiarizationEngine(maxSpeakers = 2)
      ).generate(
        mediaUri = Uri.parse("file:///lowmem_30m.mp4"),
        options = AutoCaptionOptions(languageTag = "en", detectSpeakers = true)
      ) {}
    }
    block.startCoroutine(object : Continuation<com.ahstudio.captions.core.model.CaptionProject> {
      override val context: CoroutineContext = EmptyCoroutineContext
      override fun resumeWith(result: Result<com.ahstudio.captions.core.model.CaptionProject>) {
        projectRes = result
      }
    })
    val proj = projectRes!!.getOrThrow()
    val clips = proj.tracks.first().clips.size
    check(clips >= 15) { "Expected >= 15 clips under -Xmx96m, got $clips" }
    println("LOWMEM_30MIN_OK maxHeapMb=${"%.1f".format(maxHeapMb)} clips=$clips speakers=${proj.speakers.size}")
  }
}
