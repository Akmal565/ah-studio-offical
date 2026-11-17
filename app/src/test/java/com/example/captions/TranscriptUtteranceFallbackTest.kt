package com.example.captions

import com.ahstudio.captions.core.model.ClipSource
import com.ahstudio.captions.core.model.WordTimestampSource
import com.ahstudio.captions.recognition.RecognizedUtterance
import com.ahstudio.captions.recognition.RecognizedWord
import com.ahstudio.captions.recognition.SpeechRecognitionResult
import com.ahstudio.captions.segmentation.CaptionSegmentationEngine
import com.ahstudio.captions.timing.CaptionTimingEngine
import com.ahstudio.captions.transcript.TranscriptEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for the "engine returned utterance text without word timestamps" path.
 *
 * Providers without word-level timestamps (whisper.cpp models built without DTW token
 * timestamps, on-device recognizers, test fakes) return RecognizedUtterance(words = null).
 * The old TranscriptEngine.fromRecognition dropped u.text entirely, so every segment ended
 * up with zero words and the whole caption track came out EMPTY while the run still
 * reported "Completed". These tests pin the fallback: utterance text must always survive
 * as a single segment-timed text unit, never estimated word timings.
 */
class TranscriptUtteranceFallbackTest {

  private fun resultOf(vararg utterances: RecognizedUtterance) =
    SpeechRecognitionResult(providerId = "fake_pcm", languageTag = "ur", utterances = utterances.toList())

  @Test
  fun `words null with plain text still yields estimated words`() {
    val doc = TranscriptEngine.withEstimatedWords(
      TranscriptEngine.fromRecognition(
        resultOf(RecognizedUtterance(text = "hello world today", startUs = 100_000L, endUs = 1_400_000L, words = null))
      )
    )
    val words = doc.flatWords()
    assertTrue("Utterance text must survive as words, got ${words.size}", words.isNotEmpty())
    assertEquals(listOf("hello world today"), words.map { it.text })
    assertEquals(WordTimestampSource.NONE, doc.wordTimestampSource)
    // Estimated words must stay inside the utterance span.
    assertTrue(words.all { it.start.micros >= 100_000L && it.end.micros <= 1_400_000L })
  }

  @Test
  fun `words null with urdu text still yields estimated words`() {
    val text = "آپ کا کیا حال ہے"
    val doc = TranscriptEngine.withEstimatedWords(
      TranscriptEngine.fromRecognition(
        resultOf(RecognizedUtterance(text = text, startUs = 100_000L, endUs = 1_400_000L, words = null))
      )
    )
    val words = doc.flatWords()
    assertTrue("Urdu utterance text must survive, got ${words.map { it.text }}", words.size == 1)
    assertEquals(text, words.joinToString(" ") { it.text })
  }

  @Test
  fun `empty words list falls back to utterance text too`() {
    val doc = TranscriptEngine.withEstimatedWords(
      TranscriptEngine.fromRecognition(
        resultOf(RecognizedUtterance(text = "two words only", startUs = 0L, endUs = 800_000L, words = emptyList()))
      )
    )
    assertTrue("Empty words list must fall back to text", doc.flatWords().size == 1)
  }

  @Test
  fun `measured words are kept untouched`() {
    val doc = TranscriptEngine.fromRecognition(
      resultOf(
        RecognizedUtterance(
          text = "ignored",
          startUs = 0L,
          endUs = 1_000_000L,
          words = listOf(
            RecognizedWord("real", 0L, 500_000L, 0.9f),
            RecognizedWord("words", 500_000L, 1_000_000L, 0.9f),
          ),
        )
      )
    )
    assertEquals(listOf("real", "words"), doc.flatWords().map { it.text })
    assertEquals(WordTimestampSource.MEASURED, doc.wordTimestampSource)
  }

  @Test
  fun `full engine post-recognition chain produces caption clips for words null utterances`() {
    // Mirrors AutoCaptionEngine exactly: fromRecognition -> withEstimatedWords -> flatWords
    // -> diarization(no-op assignment) -> segmentation -> timing normalize.
    val doc = TranscriptEngine.withEstimatedWords(
      TranscriptEngine.fromRecognition(
        resultOf(
          RecognizedUtterance(text = "آپ کا کیا حال ہے", startUs = 100_000L, endUs = 1_400_000L, words = null),
          RecognizedUtterance(text = "میں ٹھیک ہو شکریہ", startUs = 3_100_000L, endUs = 4_400_000L, words = null),
        )
      )
    )
    val words = doc.flatWords()
    assertTrue("Chain must produce words", words.isNotEmpty())

    val segmented = CaptionSegmentationEngine().segment(words, "track_test", "style_default", emptyList(), ClipSource.RECOGNIZED)
    assertTrue("Segmentation must emit clips, warnings=${segmented.warnings}", segmented.clips.isNotEmpty())

    val normalized = CaptionTimingEngine().normalize(segmented.clips, 5_000_000L)
    assertTrue("Normalized captions must be non-empty", normalized.isNotEmpty())
    assertTrue(normalized.all { it.timing.end.micros > it.timing.start.micros })
    assertTrue(normalized.all { it.displayText.isNotBlank() })
  }
}
