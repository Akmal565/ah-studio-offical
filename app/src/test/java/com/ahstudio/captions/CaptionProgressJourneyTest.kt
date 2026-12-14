package com.ahstudio.captions.engine

import android.net.Uri
import com.ahstudio.captions.audio.AudioChunk
import com.ahstudio.captions.audio.AudioExtractor
import com.ahstudio.captions.audio.AudioInfo
import com.ahstudio.captions.core.model.CaptionProject
import com.ahstudio.captions.recognition.PcmSpeechRecognitionEngine
import com.ahstudio.captions.recognition.ProviderAvailability
import com.ahstudio.captions.recognition.RecognitionOptions
import com.ahstudio.captions.recognition.RecognitionProgress
import com.ahstudio.captions.recognition.RecognizedUtterance
import com.ahstudio.captions.recognition.RecognizedWord
import com.ahstudio.captions.recognition.SpeechRecognitionProviderRegistry
import com.ahstudio.captions.recognition.SpeechRecognitionResult
import com.ahstudio.captions.recognition.SpeechSource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * End-to-end progress-journey test for [AutoCaptionEngine]. The fake provider replays the exact
 * event pattern observed on a physical device (sparse native updates: 0 -> long silence -> 0.75 ->
 * long silence -> 1.0) and the test asserts the engine now emits a smooth, ordered, monotonic
 * 0→1 journey with no phase teleports and no silent dead zones.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CaptionProgressJourneyTest {

  /** Replays the device trace: sparse coarse progress with multi-second gaps between events. */
  private class SparseTraceProvider : PcmSpeechRecognitionEngine {
    override val id = "fake-whisper"
    override val isOffline = true
    override val availability = kotlinx.coroutines.flow.MutableStateFlow(ProviderAvailability.Available)
    override fun supportedLanguages(): Set<String> = setOf("*")

    val observedRequestSamples = ArrayList<Int>()

    override suspend fun transcribe(
      source: SpeechSource,
      options: RecognitionOptions,
      onProgress: (RecognitionProgress) -> Unit,
    ): SpeechRecognitionResult = result()

    override suspend fun transcribePreloadedPcm(
      samples: FloatArray,
      sampleRateHz: Int,
      speechRegions: List<com.ahstudio.captions.audio.SpeechRegion>,
      options: RecognitionOptions,
      onProgress: (RecognitionProgress) -> Unit,
    ): SpeechRecognitionResult {
      observedRequestSamples += samples.size
      onProgress(RecognitionProgress(0f, 0, "Transcribing section 1/1 on device (may take minutes)…"))
      Thread.sleep(300L)
      onProgress(RecognitionProgress(0.75f, 0, "Transcribing section 1/1 on device (may take minutes)…"))
      Thread.sleep(2_000L)
      onProgress(RecognitionProgress(1f, 1, "Transcribing section 1/1 on device (may take minutes)…"))
      Thread.sleep(3_000L)
      return result()
    }

    private fun result() = SpeechRecognitionResult(
      providerId = id,
      languageTag = "en",
      utterances = listOf(
        RecognizedUtterance(
          text = "hello world from the journey test",
          startUs = 1_000_000L,
          endUs = 4_000_000L,
          words = listOf(
            RecognizedWord("hello", 1_000_000L, 2_000_000L, 0.9f),
            RecognizedWord("world", 2_000_000L, 3_000_000L, 0.9f),
            RecognizedWord("from", 3_000_000L, 3_500_000L, 0.9f),
            RecognizedWord("the", 3_500_000L, 3_700_000L, 0.9f),
            RecognizedWord("journey", 3_700_000L, 3_900_000L, 0.9f),
            RecognizedWord("test", 3_900_000L, 4_000_000L, 0.9f),
          ),
        )
      ),
    )
  }

  /** Feeds 100 s of decoded PCM in ten 10 s chunks, like the hardware extractor. */
  private class SilentAudioExtractor : AudioExtractor {
    override fun probe(uri: Uri): AudioInfo = AudioInfo(hasAudioTrack = true, durationUs = 100_000_000L)

    override fun extract(uri: Uri, targetSampleRate: Int): Flow<AudioChunk> = flow {
      val chunkSamples = targetSampleRate * 10
      for (i in 0 until 10) {
        emit(AudioChunk(FloatArray(chunkSamples), i * 10_000_000L, targetSampleRate))
      }
    }
  }

  private data class Step(val kind: String, val fraction: Float, val order: Int)

  private fun runJourney(): Pair<List<Step>, CaptionProject> {
    val provider = SparseTraceProvider()
    val engine = AutoCaptionEngine(
      registry = SpeechRecognitionProviderRegistry(listOf(provider)),
      extractor = SilentAudioExtractor(),
      diarizer = com.ahstudio.captions.speaker.SingleSpeakerDiarizationEngine(),
      cache = null,
    )
    val steps = ArrayList<Step>()
    var order = 0
    val project = runBlocking {
      engine.generate(
        mediaUri = Uri.parse("content://fake/journey.mp4"),
        options = AutoCaptionOptions(languageTag = "en"),
      ) { state ->
        val step = when (state) {
          is CaptionGenerationState.ExtractingAudio -> Step("extract", state.progress, order++)
          is CaptionGenerationState.Transcribing -> Step("transcribe", state.progress, order++)
          is CaptionGenerationState.Diarizing -> Step("diarize", state.progress, order++)
          is CaptionGenerationState.Segmenting -> Step("segment", state.progress, order++)
          else -> null
        }
        if (step != null) steps += step
      }
    }
    return steps to project
  }

  @Test
  fun `journey phases run in order and complete`() {
    val (steps, project) = runJourney()
    val kinds = steps.map { it.kind }.distinct()
    assertEquals(
      "phase order must be extract -> transcribe -> segment",
      listOf("extract", "transcribe", "segment"),
      kinds,
    )
    assertTrue("run must complete with a project", project.tracks.first().clips.isNotEmpty())
  }

  @Test
  fun `every phase stays inside its unified journey band`() {
    val (steps, _) = runJourney()
    steps.filter { it.kind == "extract" }.forEach {
      assertTrue("extract fraction ${it.fraction} above band", it.fraction <= CaptionProgressRail.EXTRACTION_END + 0.001f)
    }
    steps.filter { it.kind == "transcribe" }.forEach {
      assertTrue("transcribe fraction ${it.fraction} above band", it.fraction <= CaptionProgressRail.TRANSCRIBE_END + 0.001f)
    }
    steps.filter { it.kind == "segment" }.forEach {
      assertTrue("segment fraction ${it.fraction} below tail band", it.fraction >= 0.88f)
      assertTrue("segment fraction ${it.fraction} above band", it.fraction <= 1f)
    }
  }

  @Test
  fun `journey never moves backwards`() {
    val (steps, _) = runJourney()
    val fractions = steps.map { it.fraction }
    assertTrue(
      "regression found: ${fractions.zipWithNext().filter { (a, b) -> b < a - 0.001f }}",
      fractions.zipWithNext().all { (a, b) -> b >= a - 0.001f },
    )
  }

  @Test
  fun `no single emission teleports the bar`() {
    val (steps, _) = runJourney()
    val jumps = steps.map { it.fraction }.zipWithNext().map { (a, b) -> b - a }
    val worst = jumps.maxOrNull() ?: 0f
    // Integration bound: the rail's own unit tests pin the exact math; here real scheduler jitter
    // is allowed, but nothing close to the 66-point device teleport may ever appear again.
    assertTrue(
      "largest displayed step $worst exceeds the anti-teleport bound",
      worst <= 0.25f,
    )
  }

  @Test
  fun `transcription keeps emitting while the provider is silent`() {
    val (steps, _) = runJourney()
    val transcribeCount = steps.count { it.kind == "transcribe" }
    assertTrue(
      "only $transcribeCount transcribe emissions for a sparse provider — the bar would look frozen",
      transcribeCount >= 5,
    )
    // The climb actually passes through intermediate values between the provider's 0 and 0.75.
    val transcribeFractions = steps.filter { it.kind == "transcribe" }.map { it.fraction }
    val distinct = transcribeFractions.distinct().size
    assertTrue("journey collapsed to $distinct distinct values", distinct >= 4)
  }

  @Test
  fun `provider receives the full decoded window for transcription`() {
    val provider = SparseTraceProvider()
    val engine = AutoCaptionEngine(
      registry = SpeechRecognitionProviderRegistry(listOf(provider)),
      extractor = SilentAudioExtractor(),
      diarizer = com.ahstudio.captions.speaker.SingleSpeakerDiarizationEngine(),
      cache = null,
    )
    runBlocking {
      engine.generate(
        mediaUri = Uri.parse("content://fake/journey.mp4"),
        options = AutoCaptionOptions(languageTag = "en"),
      ) { }
    }
    // 100 s at 16 kHz = 1,600,000 samples must reach recognition (no silent truncation).
    assertEquals(1, provider.observedRequestSamples.size)
    assertEquals(1_600_000, provider.observedRequestSamples[0])
  }

  @Test
  fun `full-window fallback restarts the rail honestly`() {
    // The requested window decodes 5 s of audio, then the source dies mid-stream. The engine must
    // retry the full media window ONCE, and the rail must show that single honest reset as a dip
    // instead of silently gliding backwards or getting stuck above the failed attempt.
    val provider = SparseTraceProvider()
    val dyingExtractor = object : AudioExtractor {
      override fun probe(uri: Uri): AudioInfo = AudioInfo(hasAudioTrack = true, durationUs = 100_000_000L)

      override fun extract(uri: Uri, targetSampleRate: Int): Flow<AudioChunk> = flow {
        emit(AudioChunk(FloatArray(targetSampleRate * 10), 0L, targetSampleRate))
      }

      override fun extractWindow(
        uri: Uri,
        targetSampleRate: Int,
        startUs: Long,
        endUs: Long,
      ): Flow<AudioChunk> =
        if (endUs == Long.MAX_VALUE) {
          // The engine's full-window retry: a healthy 10 s decode.
          flow { emit(AudioChunk(FloatArray(targetSampleRate * 10), 0L, targetSampleRate)) }
        } else {
          // First (partial-window) attempt: some audio, then a mid-stream source failure.
          flow {
            emit(AudioChunk(FloatArray(targetSampleRate * 5), 0L, targetSampleRate))
            kotlinx.coroutines.delay(500L)
            throw com.ahstudio.captions.core.errors.CaptionEngineException.AudioExtraction(
              "mid-stream decode failure"
            )
          }
        }
    }
    val engine = AutoCaptionEngine(
      registry = SpeechRecognitionProviderRegistry(listOf(provider)),
      extractor = dyingExtractor,
      diarizer = com.ahstudio.captions.speaker.SingleSpeakerDiarizationEngine(),
      cache = null,
    )
    val steps = ArrayList<Step>()
    var order = 0
    runBlocking {
      engine.generate(
        mediaUri = Uri.parse("content://fake/journey.mp4"),
        options = AutoCaptionOptions(languageTag = "en", startUs = 0L, endUs = 10_000_000L),
      ) { state ->
        when (state) {
          is CaptionGenerationState.ExtractingAudio -> steps += Step("extract", state.progress, order++)
          is CaptionGenerationState.Transcribing -> steps += Step("transcribe", state.progress, order++)
          is CaptionGenerationState.Diarizing -> steps += Step("diarize", state.progress, order++)
          is CaptionGenerationState.Segmenting -> steps += Step("segment", state.progress, order++)
          else -> Unit
        }
      }
    }
    val fractions = steps.map { it.fraction }
    // Exactly one honest reset (the documented full-window retry), then a clean monotonic climb.
    // The reset dip size depends on how far the failed attempt's chase had climbed (>= 1 point),
    // so 0.01 separates the restart from ordinary sub-0.1-point jitter of the rail.
    val regressions = fractions.zipWithNext().count { (a, b) -> b < a - 0.01f }
    assertEquals("the full-window retry must reset the journey exactly once", 1, regressions)
    assertTrue(fractions.zipWithNext().all { (a, b) -> b >= a - 0.001f || b < a - 0.01f })
  }
}
