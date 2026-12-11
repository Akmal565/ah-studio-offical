package com.example.captions

import android.net.Uri
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import com.ahstudio.captions.audio.AudioChunk
import com.ahstudio.captions.audio.AudioExtractor
import com.ahstudio.captions.audio.AudioInfo
import com.ahstudio.captions.audio.EnergyVad
import com.ahstudio.captions.audio.SpeechRegion
import com.ahstudio.captions.audio.StreamingLinearResampler
import com.ahstudio.captions.cache.RecognitionCache
import com.ahstudio.captions.core.model.CaptionStyle
import com.ahstudio.captions.core.model.CaptionWord
import com.ahstudio.captions.core.model.ClipSource
import com.ahstudio.captions.core.time.TimelineUs
import com.ahstudio.captions.engine.AutoCaptionEngine
import com.ahstudio.captions.engine.AutoCaptionOptions
import com.ahstudio.captions.recognition.CaptionLanguages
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
import com.ahstudio.captions.recognition.providers.WhisperNativeBridge
import com.ahstudio.captions.recognition.providers.WhisperProgressCallback
import com.ahstudio.captions.recognition.providers.WhisperResultParser
import com.ahstudio.captions.segmentation.CaptionSegmentationEngine
import com.ahstudio.captions.segmentation.SegmentationOptions
import com.ahstudio.captions.speaker.MfccDiarizationEngine
import com.ahstudio.captions.speaker.SingleSpeakerDiarizationEngine
import com.ahstudio.captions.subtitle.SubtitleCue
import com.ahstudio.captions.translation.OfflineCaptionTranslator
import com.example.domain.model.AudioClip
import com.example.domain.model.TextClip
import com.example.domain.model.Timeline
import com.example.domain.model.VideoClip
import com.example.domain.model.WordTiming
import com.example.engine.captions.CaptionAudioSourceMode
import com.example.engine.captions.CaptionStyleCatalog
import com.example.engine.captions.TimelineCaptionPlanner
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
class OfflineAutoCaptionsLogicTest {

  private fun <T> runSuspendBlocking(block: suspend () -> T): T {
    var result: Result<T>? = null
    block.startCoroutine(
      object : Continuation<T> {
        override val context = EmptyCoroutineContext
        override fun resumeWith(value: Result<T>) {
          result = value
        }
      }
    )
    return checkNotNull(result) { "Suspend block did not complete synchronously" }.getOrThrow()
  }

  @Test
  fun cacheSeparatesProvidersAndTranslationRequests() {
    val dir = Files.createTempDirectory("caption-provider-cache").toFile()
    try {
      val cache = RecognitionCache(dir)
      val uri = Uri.parse("file:///recording.mp4")
      val result = SpeechRecognitionResult("whisper", "ur", listOf(
        RecognizedUtterance("سلام", 0L, 1_000_000L, null)
      ))
      cache.put(uri, "ur", result)
      assertEquals("سلام", cache.get(uri, "ur", "whisper")!!.utterances.single().text)
      assertEquals(null, cache.get(uri, "ur", "android"))
      assertEquals(null, cache.get(uri, "ur", "whisper", translateToEnglish = true))
    } finally {
      dir.deleteRecursively()
    }
  }

  @Test
  fun translationIsRejectedWhenProviderCannotTranslate() {
    val provider = object : SpeechRecognitionEngine {
      override val id = "recognition-only"
      override val availability: StateFlow<ProviderAvailability> = MutableStateFlow(ProviderAvailability.Available)
      override fun supportedLanguages(): Set<String> = setOf("*")
      override suspend fun transcribe(source: SpeechSource, options: RecognitionOptions,
        onProgress: (RecognitionProgress) -> Unit): SpeechRecognitionResult = error("must not transcribe")
    }
    val extractor = object : AudioExtractor {
      override fun probe(uri: Uri): AudioInfo = error("must reject before probing")
      override fun extract(uri: Uri, targetSampleRate: Int): Flow<AudioChunk> = error("must not decode")
    }
    val engine = AutoCaptionEngine(SpeechRecognitionProviderRegistry(listOf(provider)), extractor,
      SingleSpeakerDiarizationEngine())
    val failure = runCatching {
      runSuspendBlocking {
        engine.generate(Uri.parse("file:///clip.mp4"), AutoCaptionOptions(translateToEnglish = true)) { }
      }
    }.exceptionOrNull()
    assertNotNull(failure)
    assertTrue(failure!!.message!!.contains("does not support speech translation"))
  }

  @Test
  fun autoAndExplicitSourcesKeepMutedAndUnmutedVideosInTimelineOrder() {
    val timeline = Timeline(videoClips = listOf(
      VideoClip(id = "later", uri = "file:///later.mp4", name = "later", timelineStartMs = 2000L,
        durationMs = 2000L, sourceStartMs = 0L, sourceEndMs = 2000L, hasAudio = true, isMuted = false),
      VideoClip(id = "earlier", uri = "file:///earlier.mp4", name = "earlier", timelineStartMs = 0L,
        durationMs = 2000L, sourceStartMs = 0L, sourceEndMs = 2000L, hasAudio = true, isMuted = true)
    ))
    for (mode in listOf(CaptionAudioSourceMode.AUTO, CaptionAudioSourceMode.VIDEO_TRACK)) {
      assertEquals(listOf("earlier", "later"), TimelineCaptionPlanner.planSegments(timeline, mode).map { it.clipId })
    }
  }

  @Test
  fun importedAndEditedWordEstimatesStayWithinOriginalCue() {
    val clips = TimelineCaptionPlanner.cuesToTextClips(listOf(
      SubtitleCue(1, 1_000_000L, 1_120_000L, listOf("one two three four five")),
      SubtitleCue(2, 2_000_000L, 2_000_000L, listOf("invalid"))
    ))
    assertEquals(1, clips.size)
    assertEquals(120L, clips.single().durationMs)
    val words = clips.single().words
    assertEquals(5, words.size)
    assertTrue(words.all { it.startMs >= 0 && it.durationMs > 0 && it.startMs + it.durationMs <= 120L })
    assertEquals(120L, words.last().startMs + words.last().durationMs)
    assertTrue(TimelineCaptionPlanner.estimatedWordTimings("one two three", 2L).isEmpty())
  }

  @Test
  fun streamingResamplerPreservesExact16kSampleCountWithout3xDrift() {
    val srcRate = 48_000
    val dstRate = 16_000
    val totalInputSamples = srcRate * 3 // 3.000 seconds = 144,000 samples @ 48 kHz
    val input = FloatArray(totalInputSamples) { i ->
      (0.8 * sin(2.0 * PI * 440.0 * i / srcRate)).toFloat()
    }

    val resampler = StreamingLinearResampler(srcRate, dstRate)
    val output = ArrayList<Float>(dstRate * 3 + 8)
    val irregularSizes = intArrayOf(1024, 1152, 513, 2048, 777)
    var cursor = 0
    var step = 0
    while (cursor < input.size) {
      val chunkLen = minOf(irregularSizes[step % irregularSizes.size], input.size - cursor)
      val slice = input.copyOfRange(cursor, cursor + chunkLen)
      resampler.push(slice, slice.size) { sample -> output.add(sample) }
      cursor += chunkLen
      step++
    }

    // 3.000s at 16 kHz must be ~48,000 samples (never 144,000 which caused the 3x drift bug).
    assertTrue(
      "Expected ~48000 samples, got ${output.size}",
      abs(output.size - 48_000) <= 2
    )
    val peak = output.maxOf { abs(it) }
    assertTrue("Sine wave amplitude must be preserved (peak=$peak)", peak > 0.75f)
  }

  @Test
  fun streamingResamplerProcessRetainsPhaseAcrossIrregularBlocks() {
    val rateIn = 48_000
    val rateOut = 16_000
    val input = FloatArray(rateIn * 4) { i ->
      (0.7 * sin(2.0 * PI * 330.0 * i / rateIn)).toFloat()
    }
    val resampler = StreamingLinearResampler(rateIn, rateOut)
    val blockSizes = intArrayOf(1_001, 2_047, 521, 3_333, 97)
    var cursor = 0
    var block = 0
    var count = 0
    while (cursor < input.size) {
      val end = (cursor + blockSizes[block++ % blockSizes.size]).coerceAtMost(input.size)
      count += resampler.process(input.copyOfRange(cursor, end)).size
      cursor = end
    }
    assertTrue("Chunked API must retain streaming phase (got $count samples)", abs(count - rateOut * 4) <= 2)
  }

  @Test
  fun vadSpeechChunkerStripsDeadAirAndSplitsLongMonologuesCleanly() {
    val rate = 16_000
    val samples = FloatArray(40 * rate)
    fun fillTone(fromSec: Double, toSec: Double, amp: Float) {
      val s0 = (fromSec * rate).toInt()
      val s1 = (toSec * rate).toInt().coerceAtMost(samples.size)
      for (i in s0 until s1) {
        samples[i] = (amp * sin(2.0 * PI * 220.0 * i / rate)).toFloat()
      }
    }
    fillTone(3.0, 5.0, 0.5f)
    fillTone(5.3, 7.0, 0.5f)
    fillTone(12.0, 40.0, 0.5f)
    fillTone(29.8, 30.2, 0.001f)

    val vad = EnergyVad()
    val regions = vad.analyze(samples, rate)
    val slices = VadSpeechChunker.buildSlices(samples, rate, regions)

    assertTrue("Expected at least 3 compact slices, got ${slices.size}", slices.size >= 3)
    assertTrue("Leading dead air should be skipped", slices[0].startOffsetUs >= 2_500_000L)
    for (s in slices) {
      assertTrue(
        "Slice length ${s.lengthSamples} must be <= 25s (${25 * rate})",
        s.lengthSamples <= 25 * rate
      )
    }
  }

  @Test
  fun chunkerPacksNearbySpeechWithoutDroppingRegionsOrLongSilences() {
    val rate = 16_000
    val samples = FloatArray(40 * rate)
    val regions = listOf(
      SpeechRegion(1_000_000L, 2_000_000L),
      SpeechRegion(4_000_000L, 5_000_000L),
      SpeechRegion(10_000_000L, 11_000_000L),
      SpeechRegion(12_000_000L, 13_000_000L)
    )
    val slices = VadSpeechChunker.buildSlices(samples, rate, regions)
    assertEquals(2, slices.size)
    for (r in regions) {
      val start = r.startMicros * rate / 1_000_000L
      val end = r.endMicros * rate / 1_000_000L
      assertTrue("speech region must remain in a slice", slices.any { it.startSample <= start && it.endSample >= end })
    }
    assertTrue("long silence remains outside slices", slices[0].endSample < slices[1].startSample)
  }

  @Test
  fun whisperResultParserDecodesMultilingualUtf8WordsAndOffsets() {
    val rawJson = """
      {
        "language": "ur",
        "segments": [
          {
            "text": "السلام علیکم \"دوستو\"",
            "startUs": 100000,
            "endUs": 1400000,
            "words": [
              {"text": "السلام", "startUs": 100000, "endUs": 550000, "confidence": 0.94},
              {"text": "علیکم", "startUs": 560000, "endUs": 980000, "confidence": 0.91},
              {"text": "\"دوستو\"", "startUs": 990000, "endUs": 1400000, "confidence": 0.89}
            ]
          }
        ]
      }
    """.trimIndent()

    val offsetUs = 2_000_000L
    val parsed = WhisperResultParser.parse(rawJson, chunkOffsetUs = offsetUs)
    assertEquals("ur", parsed.language)
    assertEquals(1, parsed.segments.size)
    val seg = parsed.segments[0]
    assertEquals("السلام علیکم \"دوستو\"", seg.text)
    assertEquals(2_100_000L, seg.startUs)
    assertEquals(3_400_000L, seg.endUs)
    assertEquals(3, seg.words.size)
    assertEquals("السلام", seg.words[0].word)
    assertEquals(2_100_000L, seg.words[0].startUs)
    assertEquals("\"دوستو\"", seg.words[2].word)
  }

  @Test
  fun whisperNativeBridgeLoadsAndExecutesRealNativeWhisperCpp() {
    // An explicit -Dah.tests.requireNative wins; only when unset does the CI env decide.
    val requireNative = System.getProperty("ah.tests.requireNative")
      ?.let { it.equals("true", ignoreCase = true) }
      ?: (System.getenv("CI")?.equals("true", ignoreCase = true) == true)

    val explicitSo = System.getProperty("ah.whisper.so")?.takeIf { it.isNotBlank() }?.let(::File)
    val soCandidates = if (explicitSo != null) {
      listOf(explicitSo)
    } else {
      listOf(
        File("/tmp/ahstudio-whisper-native/libah_whisper.so"),
        File("/tmp/whisper-verify/libah_whisper.so")
      )
    }
    val loaded = soCandidates.any { it.isFile && WhisperNativeBridge.loadFromExplicitPath(it.absolutePath) } ||
      (explicitSo == null && WhisperNativeBridge.ensureLoaded())
    if (!loaded) {
      val msg = "libah_whisper.so is not available on host JVM (checked ${soCandidates.map { it.absolutePath }})"
      if (requireNative) fail(msg) else assumeTrue(msg, false)
    }

    val sysInfo = WhisperNativeBridge.nativeSystemInfo()
    assertTrue("whisper_print_system_info must return CPU flags, got: $sysInfo", sysInfo.contains("AVX") || sysInfo.contains("NEON") || sysInfo.contains("THREADS"))

    assertEquals(0L, WhisperNativeBridge.nativeInitFromFile("/nonexistent/model.bin"))
    WhisperNativeBridge.nativeCancel(0L)
    WhisperNativeBridge.nativeFree(0L)

    val explicitModel = System.getProperty("ah.whisper.model")?.takeIf { it.isNotBlank() }?.let(::File)
    val modelCandidates = if (explicitModel != null) {
      listOf(explicitModel)
    } else {
      listOf(
        File("/tmp/models/ggml-small-q5_1.bin"),
        File(System.getProperty("user.home", ""), ".gradle/caches/ahstudio-whisper/ggml-small-q5_1.bin")
      )
    }
    val testModel = modelCandidates.firstOrNull { it.isFile && it.length() > 100_000L }
    if (testModel == null) {
      val msg = "No GGML Whisper model found on disk (checked ${modelCandidates.map { it.absolutePath }})"
      if (requireNative) fail(msg) else assumeTrue(msg, false)
    }

    val ctx = WhisperNativeBridge.nativeInitFromFile(testModel!!.absolutePath)
    assertTrue("Real whisper.cpp model must initialize non-zero handle", ctx != 0L)
    try {
      assertTrue("Bundled Whisper model must be multilingual", WhisperNativeBridge.nativeIsMultilingual(ctx))
      val pcm16k = FloatArray(16_000) { i -> (0.15 * sin(2.0 * PI * 300.0 * i / 16_000.0)).toFloat() }
      val lang = WhisperNativeBridge.nativeDetectLanguage(ctx, pcm16k, 2)
      assertTrue("Detected language code must be non-empty", lang.isNotBlank())

      var lastProgress = -1
      val json = WhisperNativeBridge.nativeTranscribe(
        handlePtr = ctx,
        samples = pcm16k,
        numThreads = 2,
        language = "en",
        translate = false,
        wordTimestamps = true,
        maxSegmentChars = 0,
        progressCallback = object : WhisperProgressCallback {
          override fun onProgress(percent: Int) {
            lastProgress = max(lastProgress, percent)
          }
        }
      )
      assertTrue("nativeTranscribe must return valid JSON object, got: $json", json.startsWith("{"))
      val parsed = WhisperResultParser.parse(json)
      assertEquals("en", parsed.language)
    } finally {
      WhisperNativeBridge.nativeFree(ctx)
    }
  }

  @Test
  fun offlineCaptionTranslatorConvertsUrduAndHindiToRomanUrduPreservingWordTimings() {
    assertEquals(
      OfflineCaptionTranslator.OutputMode.ORIGINAL,
      OfflineCaptionTranslator.classifyOutputMode("Auto Detect", "Same as Spoken")
    )
    assertEquals(
      OfflineCaptionTranslator.OutputMode.ROMAN_URDU_OFFLINE,
      OfflineCaptionTranslator.classifyOutputMode("Urdu", "Roman Urdu")
    )
    assertEquals(
      OfflineCaptionTranslator.OutputMode.ENGLISH_OFFLINE,
      OfflineCaptionTranslator.classifyOutputMode("Urdu", "English")
    )

    val urduClip = TextClip(
      id = "c1",
      text = "السلام علیکم دوستو کیا حال ہے",
      timelineStartMs = 1000L,
      durationMs = 2400L,
      words = listOf(
        WordTiming("السلام", 0L, 400L),
        WordTiming("علیکم", 400L, 400L),
        WordTiming("دوستو", 800L, 400L),
        WordTiming("کیا", 1200L, 400L),
        WordTiming("حال", 1600L, 400L),
        WordTiming("ہے", 2000L, 400L)
      )
    )

    val romanized = OfflineCaptionTranslator.toRomanUrduClips(listOf(urduClip))
    assertEquals(1, romanized.size)
    val out = romanized[0]
    assertEquals("Assalam o Alaikum dosto kya hal hai", out.text)
    assertEquals(6, out.words.size)
    assertEquals("Assalam", out.words[0].word)
    assertEquals(0L, out.words[0].startMs)
    assertEquals(400L, out.words[0].durationMs)
    assertEquals("Hai", out.words[5].word)
    assertEquals(2000L, out.words[5].startMs)

    val hindiRoman = OfflineCaptionTranslator.toRomanUrdu("नमस्ते दोस्तों कैसे हो")
    assertEquals("Namaste doston kaise ho", hindiRoman)
  }

  @Test
  fun timelineCaptionPlannerPrioritizesSpokenVideoMapsSpeedAndPreventsOverlap() {
    val timeline = Timeline(
      videoClips = listOf(
        VideoClip(
          id = "v1",
          uri = "file:///spoken_intro.mp4",
          name = "spoken_intro.mp4",
          timelineStartMs = 0L,
          durationMs = 4000L,
          sourceStartMs = 1000L,
          sourceEndMs = 9000L,
          speed = 2.0f,
          hasAudio = true,
          isMuted = false
        )
      ),
      audioClips = listOf(
        AudioClip(
          id = "bgm1",
          uri = "file:///background_music.mp3",
          title = "BGM",
          timelineStartMs = 0L,
          durationMs = 10_000L
        )
      )
    )

    // AUTO must choose spoken video v1, NOT background music bgm1!
    val autoSegs = TimelineCaptionPlanner.planSegments(timeline, CaptionAudioSourceMode.AUTO)
    assertEquals(1, autoSegs.size)
    assertEquals("v1", autoSegs[0].clipId)
    assertEquals(1_000_000L, autoSegs[0].sourceStartUs)
    assertEquals(9_000_000L, autoSegs[0].sourceEndUs)

    // At 2.0x speed, a 2000ms source span [3000ms..5000ms] maps to [1000ms..2000ms] on timeline!
    val mapped = TimelineCaptionPlanner.mapFileSpanToTimeline(
      fileStartMs = 3000L,
      fileDurationMs = 2000L,
      segment = autoSegs[0]
    )
    assertNotNull(mapped)
    assertEquals(1000L, mapped!!.first)
    assertEquals(1000L, mapped.second)

    val overlapping = listOf(
      TextClip(id = "a", text = "First", timelineStartMs = 1000L, durationMs = 2000L),
      TextClip(id = "b", text = "Second", timelineStartMs = 2200L, durationMs = 1500L)
    )
    val resolved = TimelineCaptionPlanner.resolveNonOverlappingTimelineClips(overlapping)
    assertEquals(2, resolved.size)
    assertTrue(resolved[0].timelineStartMs + resolved[0].durationMs <= resolved[1].timelineStartMs)
  }

  @Test
  fun captionStyleCatalogAppliesUrduNastaliqRtlAndAllSevenBuiltInPresets() {
    assertEquals(7, CaptionStyleCatalog.BUILT_IN_PRESETS.size)
    assertTrue(CaptionLanguages.isRtlLanguage("ur"))
    assertFalse(CaptionLanguages.isRtlLanguage("ur-Latn"))
    assertEquals("auto", CaptionLanguages.tag("Auto Detect"))
    assertEquals("ur-Latn", CaptionLanguages.tag("Roman Urdu"))

    val karaoke = CaptionStyleCatalog.findById("preset_karaoke_glow")
    assertNotNull(karaoke)
    val urduClip = TextClip(id = "u1", text = "اردو کیپشن ٹیسٹ", timelineStartMs = 0L, durationMs = 1500L)
    val styled = karaoke!!.applyTo(urduClip)
    assertEquals("HighlightWord", styled.subtitleStyle)
    assertEquals("Noto Nastaliq Urdu", styled.fontFamily)

    val karaokeFill = CaptionStyleCatalog.findById("preset_karaoke_fill")
    assertNotNull(karaokeFill)
    assertEquals("Karaoke", karaokeFill!!.subtitleStyle)

    val cues = listOf(SubtitleCue(1, 500_000L, 2_500_000L, listOf("Imported SRT line")))
    val importedClips = TimelineCaptionPlanner.cuesToTextClips(cues, preset = karaoke)
    assertEquals(1, importedClips.size)
    assertEquals(500L, importedClips[0].timelineStartMs)
    assertEquals(2000L, importedClips[0].durationMs)
    assertEquals(3, importedClips[0].words.size)
  }

  @Test
  fun mfccFftDiarizerSeparatesDistinctPitchVoicesDirectlyFromPcm() {
    val rate = 16_000
    // 8 seconds with >500ms gaps across 4 turns: Speaker A (low pitch) -> Speaker B (high pitch) -> A -> B
    val pcm = FloatArray(8 * rate)
    fun fillVoice(fromSec: Double, toSec: Double, lowVoice: Boolean) {
      val s0 = (fromSec * rate).toInt()
      val s1 = (toSec * rate).toInt()
      for (i in s0 until s1) {
        val t = i.toDouble() / rate
        pcm[i] = if (lowVoice) {
          (0.6 * sin(2 * PI * 115.0 * t) + 0.3 * sin(2 * PI * 230.0 * t)).toFloat()
        } else {
          (0.5 * sin(2 * PI * 1900.0 * t) + 0.4 * sin(2 * PI * 3400.0 * t)).toFloat()
        }
      }
    }
    fillVoice(0.0, 1.4, lowVoice = true)
    fillVoice(2.0, 3.4, lowVoice = false)
    fillVoice(4.0, 5.4, lowVoice = true)
    fillVoice(6.0, 7.4, lowVoice = false)

    val regions = listOf(
      SpeechRegion(0L, 1_400_000L),
      SpeechRegion(2_000_000L, 3_400_000L),
      SpeechRegion(4_000_000L, 5_400_000L),
      SpeechRegion(6_000_000L, 7_400_000L)
    )
    val words = listOf(
      CaptionWord("Hello", TimelineUs(200_000L), TimelineUs(1_200_000L)),
      CaptionWord("Hi", TimelineUs(2_200_000L), TimelineUs(3_200_000L)),
      CaptionWord("Welcome", TimelineUs(4_200_000L), TimelineUs(5_200_000L)),
      CaptionWord("Thanks", TimelineUs(6_200_000L), TimelineUs(7_200_000L))
    )

    val diarizer = MfccDiarizationEngine()
    val (assigned, speakers) = runSuspendBlocking {
      diarizer.assignSpeakersFromPcm(words, pcm, rate, regions)
    }

    assertEquals(4, assigned.size)
    assertTrue("Expected 2 distinct speakers, got ${speakers.size}", speakers.size == 2)
    assertEquals(assigned[0].speakerId, assigned[2].speakerId)
    assertEquals(assigned[1].speakerId, assigned[3].speakerId)
    assertTrue(assigned[0].speakerId != assigned[1].speakerId)
  }

  @Test
  fun urduFullStopPunctuationTriggersCleanSentenceSegmentation() {
    val engine = CaptionSegmentationEngine(
      SegmentationOptions(maxCharsPerLine = 42, maxLines = 2)
    )
    val words = listOf(
      CaptionWord("یہ", TimelineUs(0L), TimelineUs(300_000L)),
      CaptionWord("پہلا", TimelineUs(320_000L), TimelineUs(650_000L)),
      CaptionWord("جملہ۔", TimelineUs(670_000L), TimelineUs(1_050_000L)),
      CaptionWord("اور", TimelineUs(1_100_000L), TimelineUs(1_400_000L)),
      CaptionWord("دوسرا", TimelineUs(1_420_000L), TimelineUs(1_850_000L))
    )

    val res = engine.segment(
      words = words,
      trackId = "t1",
      styleId = CaptionStyle.DEFAULT_ID,
      silences = emptyList(),
      source = ClipSource.RECOGNIZED
    )
    assertEquals("Urdu full stop ۔ must split into 2 clips", 2, res.clips.size)
    assertEquals("یہ پہلا جملہ۔", res.clips[0].displayText)
    assertEquals("اور دوسرا", res.clips[1].displayText)
  }

  @Test
  fun autoCaptionEngineRunsSinglePassOfflinePcmFastPathAndWindowedCache() {
    val extractCalls = AtomicInteger(0)
    val fakeExtractor = object : AudioExtractor {
      override fun probe(uri: Uri): AudioInfo = AudioInfo(hasAudioTrack = true, durationUs = 4_000_000L)
      override fun extract(uri: Uri, targetSampleRate: Int): Flow<AudioChunk> = flow {
        extractCalls.incrementAndGet()
        val pcm = FloatArray(targetSampleRate * 2) { i ->
          if (i in (targetSampleRate / 2)..(targetSampleRate)) 0f // 0.5s silence gap in the middle!
          else (0.4 * sin(2 * PI * 250.0 * i / targetSampleRate)).toFloat()
        }
        emit(AudioChunk(pcm, 0L, targetSampleRate))
      }
    }

    val unconfiguredOnline = object : SpeechRecognitionEngine {
      override val id: String = "gemini_cloud"
      override val isOffline: Boolean = false
      override val availability: StateFlow<ProviderAvailability> =
        MutableStateFlow(ProviderAvailability.Unavailable("No API key"))
      override fun supportedLanguages(): Set<String> = setOf("*")
      override suspend fun transcribe(
        source: SpeechSource,
        options: RecognitionOptions,
        onProgress: (RecognitionProgress) -> Unit
      ): SpeechRecognitionResult = error("Online engine must NOT be called when offline engine is available")
    }

    val fastOffline = object : PcmSpeechRecognitionEngine {
      override val id: String = "offline_whisper"
      override val isOffline: Boolean = true
      override val supportsEnglishTranslation: Boolean = true
      override val availability: StateFlow<ProviderAvailability> =
        MutableStateFlow(ProviderAvailability.Available)
      override fun supportedLanguages(): Set<String> = setOf("*")
      override suspend fun transcribePreloadedPcm(
        samples: FloatArray,
        sampleRateHz: Int,
        speechRegions: List<SpeechRegion>,
        options: RecognitionOptions,
        onProgress: (RecognitionProgress) -> Unit
      ): SpeechRecognitionResult {
        onProgress(RecognitionProgress(1f, 1))
        return SpeechRecognitionResult(
          providerId = id,
          languageTag = if (options.translateToEnglish) "en" else "ur",
          utterances = listOf(
            RecognizedUtterance(
              text = if (options.translateToEnglish) "Hello friends" else "ہیلو دوستو",
              startUs = 50_000L,
              endUs = 1_800_000L,
              words = listOf(
                RecognizedWord(if (options.translateToEnglish) "Hello" else "ہیلو", 50_000L, 450_000L, 0.95f),
                RecognizedWord(if (options.translateToEnglish) "friends" else "دوستو", 1_100_000L, 1_800_000L, 0.95f)
              )
            )
          )
        )
      }
      override suspend fun transcribe(
        source: SpeechSource,
        options: RecognitionOptions,
        onProgress: (RecognitionProgress) -> Unit
      ): SpeechRecognitionResult = error("Flow path should be bypassed by PcmSpeechRecognitionEngine fast-path")
    }

    val tempCacheDir = Files.createTempDirectory("ah_caption_cache_test").toFile()
    try {
      val cache = RecognitionCache(tempCacheDir)
      val registry = SpeechRecognitionProviderRegistry(listOf(unconfiguredOnline, fastOffline))
      val engine = AutoCaptionEngine(
        registry = registry,
        extractor = fakeExtractor,
        diarizer = SingleSpeakerDiarizationEngine(),
        cache = cache
      )
      val uri = Uri.parse("file:///clip.mp4")

      val projectUr = runSuspendBlocking {
        engine.generate(uri, AutoCaptionOptions(languageTag = "auto"), onState = {})
      }
      assertEquals("Audio must be extracted only once in single-pass pipeline", 1, extractCalls.get())
      assertEquals(2, projectUr.tracks.first().clips.size)

      val cachedProject = runSuspendBlocking {
        engine.generate(uri, AutoCaptionOptions(languageTag = "auto"), onState = {})
      }
      assertEquals("Cached run must skip audio decode when detectSpeakers=false", 1, extractCalls.get())
      assertEquals("ہیلو", cachedProject.tracks.first().clips[0].displayText)

      val translatedProject = runSuspendBlocking {
        engine.generate(
          uri,
          AutoCaptionOptions(languageTag = "auto", translateToEnglish = true),
          onState = {}
        )
      }
      assertEquals(2, extractCalls.get())
      assertEquals("Hello", translatedProject.tracks.first().clips[0].displayText)
    } finally {
      tempCacheDir.deleteRecursively()
    }
  }
}
