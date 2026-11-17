package com.example.captions

import com.ahstudio.captions.recognition.RecognizedUtterance
import com.ahstudio.captions.recognition.SpeechRecognitionResult
import com.ahstudio.captions.transcript.TranscriptEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host-side regression lock for the instrumented failures in CI run 42600104578:
 * `longVideoMultipleSpeechSegmentsDecode` and `endToEndCaptionsCarryCorrectTimestamps` both
 * died on `clips.isNotEmpty()` because `TranscriptEngine.fromRecognition` DROPPED the
 * utterance text whenever a provider emitted no word timings, so word estimation received
 * an empty string and the whole pipeline produced ZERO caption clips.
 *
 * Unavailable native word alignment must also fall back to segment-level timing.
 */
class TranscriptUtteranceTextPreservationTest {

  @Test
  fun utteranceWithoutWordTimingsStillYieldsEstimatedWords() {
    val result = SpeechRecognitionResult(
      providerId = "fake_pcm",
      languageTag = "ur",
      utterances = listOf(
        RecognizedUtterance(
          text = "آپ کا کیا حال ہے",
          startUs = 100_000L,
          endUs = 1_400_000L,
          words = null
        )
      )
    )

    val doc = TranscriptEngine.withEstimatedWords(TranscriptEngine.fromRecognition(result))
    val words = doc.flatWords()

    assertTrue(
      "No-word utterance must be reconstructed from its raw text, got ${words.size} words",
      words.isNotEmpty()
    )
    assertEquals("One segment-timed text unit expected", 1, words.size)
    assertTrue(
      "Estimated words must be non-degenerate spans",
      words.all { it.end.micros > it.start.micros }
    )
    assertTrue(
      "Estimated words must stay inside the utterance span",
      words.all { it.start.micros >= 100_000L && it.end.micros <= 1_400_000L }
    )
  }

  @Test
  fun utteranceWithWordTimingsKeepsMeasuredWordsAndIgnoresRawText() {
    val result = SpeechRecognitionResult(
      providerId = "offline-whisper",
      languageTag = "en",
      utterances = listOf(
        RecognizedUtterance(
          text = "hello world",
          startUs = 0L,
          endUs = 1_000_000L,
          words = listOf(
            com.ahstudio.captions.recognition.RecognizedWord("hello", 0L, 500_000L, 0.9f),
            com.ahstudio.captions.recognition.RecognizedWord("world", 500_000L, 1_000_000L, 0.9f),
          )
        )
      )
    )

    val doc = TranscriptEngine.withEstimatedWords(TranscriptEngine.fromRecognition(result))
    val words = doc.flatWords()

    assertEquals(2, words.size)
    assertEquals("hello", words[0].text)
    assertEquals("world", words[1].text)
    assertEquals("Measured word timestamps must be preserved verbatim", 500_000L, words[1].start.micros)
  }
}
