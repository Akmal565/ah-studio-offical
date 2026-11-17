package com.example.captions

import android.net.Uri
import com.ahstudio.captions.audio.AudioChunk
import com.ahstudio.captions.audio.AudioExtractor
import com.ahstudio.captions.audio.AudioInfo
import com.ahstudio.captions.audio.AudioQualityValidator
import com.ahstudio.captions.core.errors.CaptionEngineException
import com.ahstudio.captions.engine.AutoCaptionEngine
import com.ahstudio.captions.engine.AutoCaptionOptions
import com.ahstudio.captions.engine.CaptionGenerationState
import com.ahstudio.captions.recognition.PcmSpeechRecognitionEngine
import com.ahstudio.captions.recognition.ProviderAvailability
import com.ahstudio.captions.recognition.RecognitionOptions
import com.ahstudio.captions.recognition.RecognitionProgress
import com.ahstudio.captions.recognition.RecognizedUtterance
import com.ahstudio.captions.recognition.RecognizedWord
import com.ahstudio.captions.recognition.SpeechRecognitionProviderRegistry
import com.ahstudio.captions.recognition.SpeechRecognitionResult
import com.ahstudio.captions.recognition.SpeechSource
import com.ahstudio.captions.speaker.SingleSpeakerDiarizationEngine
import com.example.domain.model.AudioClip
import com.example.domain.model.Timeline
import com.example.domain.model.VideoClip
import com.example.engine.captions.CaptionAudioSourceMode
import com.example.engine.captions.PlannedAudioSegment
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
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.math.PI
import kotlin.math.sin

/**
 * Root-cause regression tests for "Decoded audio: 0.0s / Speech regions: 0 / Words recognized: 0":
 *
 *  1. a decode that produces ZERO PCM samples must fail with a specific AudioExtraction error,
 *     never complete "successfully" as an empty no-speech run;
 *  2. degenerate/stale trim windows (sourceEnd <= sourceStart, a few ms wide) must fall back to
 *     the FULL media window instead of decoding a sliver;
 *  3. silent audio must surface a silence warning instead of a bare "no speech";
 *  4. the audio-source policies: a muted clip's ORIGINAL audio must never be rejected in favour
 *     of background music, explicit Video/Audio modes ignore mute, and the Mixed mode interleaves
 *     every audio-bearing clip in playback order.
 */
@RunWith(RobolectricTestRunner::class)
class AutoCaptionAudioValidationTest {

  // ---------------------------------------------------------------------------------------------
  // Suspend test harness
  // ---------------------------------------------------------------------------------------------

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
    return checkNotNull(result) { "Suspend block did not complete" }.getOrThrow()
  }

  // ---------------------------------------------------------------------------------------------
  // AudioQualityValidator math
  // ---------------------------------------------------------------------------------------------

  @Test
  fun audioQualityValidatorComputesPeakRmsAndSilence() {
    val silent = AudioQualityValidator.analyze(FloatArray(16_000), 16_000)
    assertTrue("All-zero PCM must be silent", silent.isSilent)
    assertEquals(0f, silent.peak, 1e-9f)
    assertEquals(1_000_000L, silent.durationUs)

    // Dither noise at 1e-4 (~-80 dBFS) stays under the -60 dBFS silence threshold.
    val dither = FloatArray(16_000) { if (it % 2 == 0) 1e-4f else -1e-4f }
    assertTrue("1e-4 peak must count as silence", AudioQualityValidator.analyze(dither, 16_000).isSilent)

    val tone = FloatArray(16_000) { i -> (0.5 * sin(2.0 * PI * 220.0 * i / 16_000.0)).toFloat() }
    val toneReport = AudioQualityValidator.analyze(tone, 16_000)
    assertFalse("A 0.5-amplitude tone is not silent", toneReport.isSilent)
    assertEquals(0.5f, toneReport.peak, 1e-3f)
    assertEquals(0.3536f, toneReport.rms, 0.01f) // sine RMS = A/sqrt(2)
  }

  // ---------------------------------------------------------------------------------------------
  // Fakes: extractor + PCM recognition engine
  // ---------------------------------------------------------------------------------------------

  private class FakeExtractor(
    private val durationUs: Long,
    /** Window key (startUs to endUs) -> chunks emitted for that request. */
    val windows: MutableMap<Pair<Long, Long>, List<AudioChunk>> = LinkedHashMap(),
    private val defaultChunks: List<AudioChunk> = emptyList(),
  ) : AudioExtractor {
    val requestedWindows = ArrayList<Pair<Long, Long>>()

    fun audioInfo() = AudioInfo(
      hasAudioTrack = true,
      durationUs = durationUs,
      sampleRateHint = 16_000,
      mimeType = "audio/mp4a-latm",
      channelCount = 2,
    )

    override fun probe(uri: Uri): AudioInfo = audioInfo()

    override fun extract(uri: Uri, targetSampleRate: Int): Flow<AudioChunk> =
      extractWindow(uri, targetSampleRate, 0L, Long.MAX_VALUE)

    override fun extractWindow(
      uri: Uri,
      targetSampleRate: Int,
      startUs: Long,
      endUs: Long,
    ): Flow<AudioChunk> = flow {
      requestedWindows += (startUs to endUs)
      val chunks = windows[(startUs to endUs)] ?: defaultChunks
      for (c in chunks) emit(c)
    }
  }

  private class FakePcmEngine : PcmSpeechRecognitionEngine {
    override val id: String = "fake_pcm"
    override val isOffline: Boolean = true
    override val availability: StateFlow<ProviderAvailability> =
      MutableStateFlow(ProviderAvailability.Available)

    val pcmSamples = ArrayList<FloatArray>()
    val regionsSeen = ArrayList<Int>()

    override fun supportedLanguages(): Set<String> = setOf("*")

    override suspend fun transcribePreloadedPcm(
      samples: FloatArray,
      sampleRateHz: Int,
      speechRegions: List<com.ahstudio.captions.audio.SpeechRegion>,
      options: RecognitionOptions,
      onProgress: (RecognitionProgress) -> Unit
    ): SpeechRecognitionResult {
      pcmSamples += samples
      regionsSeen += speechRegions.size
      onProgress(RecognitionProgress(1f, 1))
      return SpeechRecognitionResult(
        providerId = id,
        languageTag = "ur",
        utterances = if (samples.isEmpty()) {
          emptyList()
        } else {
          listOf(
            RecognizedUtterance(
              text = "سلام دوستو",
              startUs = 100_000L,
              endUs = 1_500_000L,
              words = listOf(
                RecognizedWord("سلام", 100_000L, 700_000L, 0.9f),
                RecognizedWord("دوستو", 800_000L, 1_500_000L, 0.9f)
              )
            )
          )
        }
      )
    }

    override suspend fun transcribe(
      source: SpeechSource,
      options: RecognitionOptions,
      onProgress: (RecognitionProgress) -> Unit
    ): SpeechRecognitionResult = error("PcmSpeechRecognitionEngine fast path must be used")
  }

  private fun toneChunk(durationSec: Int, rate: Int = 16_000, amplitude: Float = 0.5f): AudioChunk {
    val samples = FloatArray(durationSec * rate) { i ->
      (amplitude * sin(2.0 * PI * 220.0 * i / rate)).toFloat()
    }
    return AudioChunk(samples, 0L, rate)
  }

  private fun silentChunk(durationSec: Int, rate: Int = 16_000, amplitude: Float = 1e-5f): AudioChunk {
    val samples = FloatArray(durationSec * rate) { i ->
      if (i % 2 == 0) amplitude else -amplitude
    }
    return AudioChunk(samples, 0L, rate)
  }

  private fun engineFor(extractor: AudioExtractor, fake: FakePcmEngine): AutoCaptionEngine =
    AutoCaptionEngine(
      registry = SpeechRecognitionProviderRegistry(listOf(fake)),
      extractor = extractor,
      diarizer = SingleSpeakerDiarizationEngine(),
      cache = null,
    )

  // ---------------------------------------------------------------------------------------------
  // 1. Zero-sample decode: specific error, never a silent "success"
  // ---------------------------------------------------------------------------------------------

  @Test
  fun zeroSampleExtractionFailsWithSpecificErrorInsteadOfSilentSuccess() {
    val fake = FakePcmEngine()
    val extractor = FakeExtractor(durationUs = 4_000_000L)
    val engine = engineFor(extractor, fake)
    val uri = Uri.parse("file:///clip.mp4")

    val states = ArrayList<CaptionGenerationState>()
    try {
      runSuspendBlocking {
        engine.generate(uri, AutoCaptionOptions(languageTag = "auto")) { states += it }
      }
      fail("A zero-sample decode must throw, not complete as an empty no-speech run")
    } catch (e: CaptionEngineException.AudioExtraction) {
      assertTrue(
        "Error must name the zero-sample cause, got: ${e.message}",
        e.message.orEmpty().contains("zero samples")
      )
    }
    // And it must never have reached a Completed state nor the recognizer.
    assertTrue(states.none { it is CaptionGenerationState.Completed })
    assertTrue("Recognition must not run without PCM", fake.pcmSamples.isEmpty())
  }

  @Test
  fun zeroSampleDecodeRetriesFullWindowBeforeFailing() {
    val fake = FakePcmEngine()
    val extractor = FakeExtractor(durationUs = 4_000_000L)
    val engine = engineFor(extractor, fake)
    val uri = Uri.parse("file:///clip.mp4")

    try {
      runSuspendBlocking { engine.generate(uri, AutoCaptionOptions(startUs = 2_000_000L, endUs = 3_000_000L)) {} }
      fail("Expected AudioExtraction")
    } catch (e: CaptionEngineException.AudioExtraction) {
      assertTrue(e.message.orEmpty().contains("zero samples"))
    }
    // First the requested [2s..3s] window, then the full [0..MAX] fallback.
    assertEquals(listOf(2_000_000L to 3_000_000L, 0L to Long.MAX_VALUE), extractor.requestedWindows)
  }

  // ---------------------------------------------------------------------------------------------
  // 2. Degenerate / stale trim windows decode the full media window
  // ---------------------------------------------------------------------------------------------

  @Test
  fun degenerateTrimWindowIsDecodedAsFullMediaWindow() {
    val fake = FakePcmEngine()
    val chunk = toneChunk(durationSec = 4)
    // Media is 40s; the stale restore left a ~0.1ms window at 30s. The engine must skip the
    // sliver and decode the full remaining media [30s..EOF] directly.
    val extractor = FakeExtractor(durationUs = 40_000_000L)
    extractor.windows[30_000_000L to Long.MAX_VALUE] = listOf(chunk)
    val engine = engineFor(extractor, fake)
    val uri = Uri.parse("file:///stale_trim.mp4")

    val project = runSuspendBlocking {
      engine.generate(
        uri,
        AutoCaptionOptions(startUs = 30_000_000L, endUs = 30_000_100L),
        onState = {}
      )
    }
    assertFalse(project.tracks.first().clips.isEmpty())
    assertEquals(listOf(30_000_000L to Long.MAX_VALUE), extractor.requestedWindows)
  }

  @Test
  fun plannerFallsBackToFullWindowForDegenerateTrim() {
    // Stale restore where durationMs still supplies a sane span: the planner derives the end
    // from duration (sourceStart + durationMs*speed), so this is NOT degenerate.
    val durationDerived = PlannedAudioSegment(
      clipId = "v1",
      uri = "file:///clip.mp4",
      timelineStartMs = 0L,
      durationMs = 4000L,
      sourceStartMs = 5000L,
      sourceEndMs = 4000L, // end BEFORE start, but duration-derived end is sane
      speed = 1f
    )
    assertEquals(9_000_000L, durationDerived.sourceEndUs)

    // Truly degenerate: no usable duration either -> the computed window is ~1ms -> FULL media.
    val staleNoDuration = durationDerived.copy(durationMs = 0L)
    assertEquals(Long.MAX_VALUE, staleNoDuration.sourceEndUs)

    val zeroDuration = durationDerived.copy(sourceStartMs = 0L, sourceEndMs = 0L, durationMs = 0L)
    assertEquals(Long.MAX_VALUE, zeroDuration.sourceEndUs)

    val sane = durationDerived.copy(sourceStartMs = 1000L, sourceEndMs = 9000L)
    assertEquals(9_000_000L, sane.sourceEndUs)
  }

  // ---------------------------------------------------------------------------------------------
  // 3. Silent audio completes with an explicit silence warning
  // ---------------------------------------------------------------------------------------------

  @Test
  fun silentAudioDecodesAndReportsSilenceInsteadOfBareNoSpeech() {
    val fake = FakePcmEngine()
    val extractor = FakeExtractor(durationUs = 3_000_000L)
    extractor.windows[0L to Long.MAX_VALUE] = listOf(silentChunk(3))
    val engine = engineFor(extractor, fake)
    val uri = Uri.parse("file:///silent.mp4")

    val states = ArrayList<CaptionGenerationState>()
    val project = runSuspendBlocking {
      engine.generate(uri, AutoCaptionOptions(languageTag = "auto")) { states += it }
    }
    assertNotNull(project)
    val diag = engine.lastRunDiagnostics.value
    assertNotNull(diag)
    assertTrue("PCM decoded (3s) even though it is silent", diag!!.decodedSamples >= 2 * 16_000)
    assertTrue("Silent PCM must be flagged", diag.isSilent)
    assertEquals(3_000_000L, diag.decodedDurationUs)
    assertTrue("Diagnostics must carry the raw peak", diag.peak < 1e-4f)
    val completed = states.filterIsInstance<CaptionGenerationState.Completed>().first()
    assertTrue(
      "Completed warnings must mention silence, got: ${completed.warnings}",
      completed.warnings.any { it.contains("silent", ignoreCase = true) }
    )
  }

  @Test
  fun diagnosticsCarryQualityMetricsForNonSilentAudio() {
    val fake = FakePcmEngine()
    val extractor = FakeExtractor(durationUs = 2_000_000L)
    extractor.windows[0L to Long.MAX_VALUE] = listOf(toneChunk(2, amplitude = 0.6f))
    val engine = engineFor(extractor, fake)
    val uri = Uri.parse("file:///tone.mp4")

    runSuspendBlocking { engine.generate(uri, AutoCaptionOptions(languageTag = "auto")) {} }
    val diag = engine.lastRunDiagnostics.value!!
    assertEquals(2_000_000L, diag.decodedDurationUs)
    assertTrue("Peak must reflect the raw tone amplitude", diag.peak > 0.5f)
    assertTrue("RMS must be positive", diag.rms > 0.1f)
    assertFalse(diag.isSilent)
    assertEquals("audio/mp4a-latm", diag.sourceMimeType)
    // The recognizer really received the decoded PCM, not a placeholder.
    assertTrue(fake.pcmSamples.first().size >= 2 * 16_000 - 8)
  }

  // ---------------------------------------------------------------------------------------------
  // 4. Audio source policies (muted clips, explicit modes, mixed)
  // ---------------------------------------------------------------------------------------------

  private fun timelineWithMutedVideoAndMusic(): Timeline = Timeline(
    videoClips = listOf(
      VideoClip(
        id = "muted_speech",
        uri = "file:///muted_speech.mp4",
        name = "muted_speech.mp4",
        timelineStartMs = 0L,
        durationMs = 6000L,
        sourceStartMs = 0L,
        sourceEndMs = 6000L,
        hasAudio = true,
        isMuted = true // muted in the preview UI, original audio still has speech
      )
    ),
    audioClips = listOf(
      AudioClip(
        id = "bgm",
        uri = "file:///background_music.mp3",
        title = "BGM",
        timelineStartMs = 0L,
        durationMs = 10_000L
      )
    )
  )

  @Test
  fun autoModeUsesMutedVideoOriginalAudioInsteadOfBackgroundMusic() {
    val segments = TimelineCaptionPlanner.planSegments(
      timelineWithMutedVideoAndMusic(),
      CaptionAudioSourceMode.AUTO
    )
    assertEquals(1, segments.size)
    assertEquals(
      "The muted clip's ORIGINAL audio is the caption content — background music must not hijack it",
      "muted_speech", segments[0].clipId
    )
    assertEquals("file:///muted_speech.mp4", segments[0].uri)
  }

  @Test
  fun explicitVideoAndAudioModesIgnoreMuteFlag() {
    val tl = timelineWithMutedVideoAndMusic()

    val videoSegs = TimelineCaptionPlanner.planSegments(tl, CaptionAudioSourceMode.VIDEO_TRACK)
    assertEquals(listOf("muted_speech"), videoSegs.map { it.clipId })

    val audioSegs = TimelineCaptionPlanner.planSegments(tl, CaptionAudioSourceMode.AUDIO_TRACK)
    assertEquals(listOf("bgm"), audioSegs.map { it.clipId })
  }

  @Test
  fun mixedModeInterleavesAllAudioSourcesInPlaybackOrder() {
    val tl = Timeline(
      videoClips = listOf(
        VideoClip(
          id = "v_late", uri = "file:///late.mp4", name = "late",
          timelineStartMs = 4000L, durationMs = 2000L,
          sourceStartMs = 0L, sourceEndMs = 2000L, hasAudio = true, isMuted = true
        )
      ),
      audioClips = listOf(
        AudioClip(id = "a_early", uri = "file:///early.mp3", title = "VO", timelineStartMs = 0L, durationMs = 2000L)
      )
    )

    val mixed = TimelineCaptionPlanner.planSegments(tl, CaptionAudioSourceMode.MIXED)
    assertEquals("Mixed mode interleaves video original audio AND audio tracks", listOf("a_early", "v_late"), mixed.map { it.clipId })

    val auto = TimelineCaptionPlanner.planSegments(tl, CaptionAudioSourceMode.AUTO)
    assertEquals(
      "AUTO still prefers the muted video's original audio over a plain music clip",
      listOf("v_late"), auto.map { it.clipId }
    )
  }

  @Test
  fun saneWindowsKeepExactTrimSemantics() {
    val seg = PlannedAudioSegment(
      clipId = "v1", uri = "file:///clip.mp4",
      timelineStartMs = 0L, durationMs = 4000L,
      sourceStartMs = 1000L, sourceEndMs = 9000L, speed = 1f
    )
    assertEquals(1_000_000L, seg.sourceStartUs)
    assertEquals(9_000_000L, seg.sourceEndUs)
    val tinyRealTrim = seg.copy(sourceEndMs = 1250L)
    assertEquals("A 250ms+ user trim is real and must be respected", 1_250_000L, tinyRealTrim.sourceEndUs)
  }

  @Test
  fun unmutedVideoStillWinsOverVoiceoverInAutoMode() {
    val tl = Timeline(
      videoClips = listOf(
        VideoClip(
          id = "v_speech", uri = "file:///speech.mp4", name = "speech",
          timelineStartMs = 0L, durationMs = 5000L,
          sourceStartMs = 0L, sourceEndMs = 5000L, hasAudio = true, isMuted = false
        )
      ),
      audioClips = listOf(
        AudioClip(id = "vo", uri = "file:///vo.m4a", title = "VO", timelineStartMs = 0L, durationMs = 5000L, isVoiceOver = true)
      )
    )
    val segs = TimelineCaptionPlanner.planSegments(tl, CaptionAudioSourceMode.AUTO)
    assertEquals(listOf("v_speech"), segs.map { it.clipId })
  }

  @Test
  fun mixedModeIsDeclaredInEnumForPanelChips() {
    // AutoCaptionsPanel renders CaptionAudioSourceMode.entries as chips — Mixed must exist.
    assertTrue(CaptionAudioSourceMode.entries.any { it == CaptionAudioSourceMode.MIXED })
    assertEquals("Mixed", CaptionAudioSourceMode.MIXED.displayName)
  }
}
