package com.ahstudio.captions.recognition

import com.ahstudio.captions.audio.SpeechRegion
import com.ahstudio.captions.transcript.TranscriptEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract tests for [WhisperArtifactFilter] — the engine-level cleanup that stops Whisper
 * decoder junk (non-speech markers, silence hallucinations) from reaching the user's captions.
 *
 * Device-reported symptom: the Auto Captions panel showed "unnecessary words" written inside
 * the generated captions — Whisper Small's well-documented hallucinations over music/silence
 * ("Thank you.", "[Music]", "Subscribe to my channel", "Subtitles by the Amara.org community")
 * leaked through the C-side exact-match filter.
 */
class WhisperArtifactFilterTest {

  private fun utterance(text: String, startUs: Long = 0L, endUs: Long = 2_000_000L) =
    RecognizedUtterance(text = text, startUs = startUs, endUs = endUs, words = null)

  // ── 1. Non-speech markers: always dropped, whatever the audio ─────────────────────────

  @Test
  fun `bracketed sound event markers are dropped`() {
    val regions = listOf(SpeechRegion(0L, 10_000_000L))
    val out = WhisperArtifactFilter.filterUtterances(
      listOf(
        utterance("[Music]"),
        utterance("[music]"),
        utterance("(music)"),
        utterance("[Applause]"),
        utterance("[Laughter]"),
        utterance("[BLANK_AUDIO]"),
        utterance("[Inaudible]"),
        utterance("[भजन]"),
        utterance("(драматическая музыка)"),
      ),
      regions
    )
    assertTrue(out.isEmpty())
  }

  @Test
  fun `music note glyphs and punctuation-only segments are dropped`() {
    val regions = listOf(SpeechRegion(0L, 10_000_000L))
    val out = WhisperArtifactFilter.filterUtterances(
      listOf(
        utterance("♪"),
        utterance("♫ ♫"),
        utterance("♪ ♪ ♪"),
        utterance("..."),
        utterance("--"),
        utterance("؟؟"),
      ),
      regions
    )
    assertTrue(out.isEmpty())
  }

  @Test
  fun `blank text is dropped`() {
    val out = WhisperArtifactFilter.filterUtterances(
      listOf(utterance("   "), utterance("")),
      listOf(SpeechRegion(0L, 10_000_000L))
    )
    assertTrue(out.isEmpty())
  }

  @Test
  fun `mixed segment containing real words keeps the real words and strips the glued marker`() {
    // "[Music] تحریک" — CP-07: the marker token at the utterance edge is stripped while the real
    // word survives, and text/words stay consistent (the word list gets the same edge surgery).
    val regions = listOf(SpeechRegion(0L, 10_000_000L))
    val out = WhisperArtifactFilter.filterUtterances(
      listOf(utterance("[Music] تحریک", 0L, 3_000_000L)),
      regions
    )
    assertEquals(1, out.size)
    assertEquals("تحریک", out[0].text)
  }

  // ── 1b. CP-07: markers glued to real text at the utterance edges ─────────────────────────

  @Test
  fun `markers glued to real text are stripped from both edges`() {
    assertEquals("hey guys", WhisperArtifactFilter.stripEdgeMarkers("[Music] hey guys"))
    assertEquals("thanks for watching", WhisperArtifactFilter.stripEdgeMarkers("thanks for watching [Applause]"))
    assertEquals("hello", WhisperArtifactFilter.stripEdgeMarkers("♪ hello"))
    assertEquals("hello", WhisperArtifactFilter.stripEdgeMarkers("hello ♫"))
    assertEquals("speak now,", WhisperArtifactFilter.stripEdgeMarkers("[Applause]. speak now, (music)"))
    // Multiple stacked markers collapse to the real words.
    assertEquals("real words", WhisperArtifactFilter.stripEdgeMarkers("[Music] [Applause] real words ♪"))
    // Tolerates punctuation glued to the marker.
    assertEquals("next line", WhisperArtifactFilter.stripEdgeMarkers("(music), next line"))
    // Pure markers reduce to empty (and the utterance is dropped downstream).
    assertEquals("", WhisperArtifactFilter.stripEdgeMarkers("[Music]"))
    assertEquals("", WhisperArtifactFilter.stripEdgeMarkers("[Music] (applause) ♪"))
  }

  @Test
  fun `mid-text and real-word tokens are never stripped`() {
    // A marker-shaped token in the MIDDLE is left alone (conservative edge-only rule).
    assertEquals("hey [Music] guys", WhisperArtifactFilter.stripEdgeMarkers("hey [Music] guys"))
    // Real words in any script are not edge markers.
    assertFalse(WhisperArtifactFilter.isEdgeMarkerToken("تحریک"))
    assertFalse(WhisperArtifactFilter.isEdgeMarkerToken("Music"))
    assertFalse(WhisperArtifactFilter.isEdgeMarkerToken("[Music] playing"))
    assertFalse(WhisperArtifactFilter.isEdgeMarkerToken("..."))
    assertTrue(WhisperArtifactFilter.isEdgeMarkerToken("[भजन]"))
    assertTrue(WhisperArtifactFilter.isEdgeMarkerToken("(драматическая музыка)"))
    // Urdu/Roman Urdu/English real text passes through normalizeText untouched.
    assertEquals("Ye video bohat khoobsurat hai", TranscriptEngine.normalizeText("Ye video bohat khoobsurat hai"))
    assertEquals("آپ کے شہر میں کس چیز کی کمی ہے", TranscriptEngine.normalizeText("آپ کے شہر میں کس چیز کی کمی ہے"))
    assertEquals("hey guys", TranscriptEngine.normalizeText("[Music] hey guys"))
  }

  @Test
  fun `glued marker utterances keep word timestamps consistent`() {
    val regions = listOf(SpeechRegion(0L, 10_000_000L))
    val words = listOf(
      RecognizedWord("[Music]", 0L, 400_000L, 0.9f),
      RecognizedWord("hey", 500_000L, 800_000L, 0.9f),
      RecognizedWord("guys", 900_000L, 1_400_000L, 0.9f),
    )
    val out = WhisperArtifactFilter.filterUtterances(
      listOf(RecognizedUtterance(text = "[Music] hey guys", startUs = 0L, endUs = 1_400_000L, words = words)),
      regions
    )
    assertEquals(1, out.size)
    assertEquals("hey guys", out[0].text)
    assertEquals(2, out[0].words?.size)
    assertEquals("hey", out[0].words?.get(0)?.text)
    assertEquals(500_000L, out[0].words?.get(0)?.startUs)
  }

  // ── 2. Silence hallucinations: dropped ONLY without VAD speech evidence ────────────────

  @Test
  fun `hallucinated phrases over silence are dropped`() {
    val out = WhisperArtifactFilter.filterUtterances(
      listOf(
        utterance("Thank you."),
        utterance("Thank you. Thank you."),
        utterance("Thanks for watching!"),
        utterance("Thank you for watching."),
        utterance("Please subscribe to my channel"),
        utterance("Subscribe to this channel"),
        utterance("Subtitles by the Amara.org community"),
        utterance("amara.org"),
        // CP-07: the classic short hallucinations.
        utterance("Okay."),
        utterance("Okay, okay, okay, okay."),
        utterance("Bye."),
        utterance("See you next time"),
        utterance("I am sorry."),
        utterance("I'm sorry."),
      ),
      emptyList() // no VAD speech anywhere in this audio
    )
    assertTrue(out.isEmpty())
  }

  @Test
  fun `repeated single token over silence is dropped (decoder lock-in)`() {
    val out = WhisperArtifactFilter.filterUtterances(
      listOf(
        utterance("you you you you"),
        utterance("Okay, okay, okay"),
        utterance("He he he"),
      ),
      emptyList()
    )
    assertTrue(out.isEmpty())
    assertTrue(WhisperArtifactFilter.looksLikeRepetitionHallucination("the the the the"))
    assertFalse(WhisperArtifactFilter.looksLikeRepetitionHallucination("no no no please stop"))
    assertFalse(WhisperArtifactFilter.looksLikeRepetitionHallucination("one two three"))
    assertFalse(WhisperArtifactFilter.looksLikeRepetitionHallucination("آپ کے شہر میں کس چیز کی کمی ہے"))
  }

  @Test
  fun `hallucinated phrases over non-speech audio are dropped`() {
    // VAD found speech ONLY at 0-2s; the hallucination sits at 20-24s inside the music bed.
    val regions = listOf(SpeechRegion(0L, 2_000_000L))
    val out = WhisperArtifactFilter.filterUtterances(
      listOf(
        utterance("Thank you.", 20_000_000L, 24_000_000L),
        utterance("Thanks for watching!", 25_000_000L, 27_000_000L),
      ),
      regions
    )
    assertTrue(out.isEmpty())
  }

  @Test
  fun `genuine spoken thank-you over real speech is kept`() {
    // The video REALLY ends with "thank you" spoken at 12-14s and VAD saw speech there.
    val regions = listOf(
      SpeechRegion(0L, 2_000_000L),
      SpeechRegion(12_000_000L, 14_000_000L),
    )
    val out = WhisperArtifactFilter.filterUtterances(
      listOf(utterance("Thank you.", 12_000_000L, 14_000_000L)),
      regions
    )
    assertEquals(1, out.size)
    assertEquals("Thank you.", out[0].text)
  }

  @Test
  fun `real speech in any language always survives`() {
    val regions = listOf(SpeechRegion(0L, 10_000_000L))
    val out = WhisperArtifactFilter.filterUtterances(
      listOf(
        utterance("آپ کے شہر میں کس چیز کی کمی ہے", 0L, 8_000_000L),
        utterance("Ye video bohat khoobsurat hai", 0L, 8_000_000L),
        utterance("This is a normal English sentence", 0L, 8_000_000L),
        utterance("यह एक सामान्य वाक्य है", 0L, 8_000_000L),
      ),
      regions
    )
    assertEquals(4, out.size)
  }

  @Test
  fun `normal speech utterances pass through untouched`() {
    val regions = listOf(SpeechRegion(500_000L, 9_000_000L))
    val out = WhisperArtifactFilter.filterUtterances(
      listOf(utterance("Hello world", 1_000_000L, 2_000_000L)),
      regions
    )
    assertEquals(1, out.size)
  }

  // ── 3. Overlap evidence rules ───────────────────────────────────────────────────────

  @Test
  fun `tiny numerical overlap is not speech evidence`() {
    // 50 ms of accidental overlap — below the 150 ms evidence threshold.
    val regions = listOf(SpeechRegion(0L, 10_050_000L))
    val utter = utterance("Thank you.", 10_000_000L, 12_000_000L)
    assertFalse(WhisperArtifactFilter.overlapsSpeech(utter.startUs, utter.endUs, regions))
  }

  @Test
  fun `real overlap above threshold is speech evidence`() {
    val regions = listOf(SpeechRegion(0L, 11_000_000L))
    val utter = utterance("Thank you.", 10_000_000L, 12_000_000L)
    assertTrue(WhisperArtifactFilter.overlapsSpeech(utter.startUs, utter.endUs, regions))
  }

  @Test
  fun `empty regions mean no speech evidence`() {
    assertFalse(WhisperArtifactFilter.overlapsSpeech(0L, 5_000_000L, emptyList()))
  }

  // ── 4. Marker/hallucination predicates are reusable in isolation ──────────────────────

  @Test
  fun `non-speech marker predicate`() {
    assertTrue(WhisperArtifactFilter.isNonSpeechMarker("[Music]"))
    assertTrue(WhisperArtifactFilter.isNonSpeechMarker(" (music) "))
    assertTrue(WhisperArtifactFilter.isNonSpeechMarker("♪"))
    assertTrue(WhisperArtifactFilter.isNonSpeechMarker("..."))
    assertTrue(WhisperArtifactFilter.isNonSpeechMarker(""))
    // Real words are never markers, in any script.
    assertFalse(WhisperArtifactFilter.isNonSpeechMarker("شکریہ"))
    assertFalse(WhisperArtifactFilter.isNonSpeechMarker("Thank you"))
    assertFalse(WhisperArtifactFilter.isNonSpeechMarker("[Music] playing"))
  }

  @Test
  fun `hallucination predicate normalizes punctuation and case`() {
    assertTrue(WhisperArtifactFilter.looksLikeSilenceHallucination("THANK YOU!"))
    assertTrue(WhisperArtifactFilter.looksLikeSilenceHallucination("thank you."))
    assertTrue(WhisperArtifactFilter.looksLikeSilenceHallucination("Please subscribe..."))
    assertTrue(WhisperArtifactFilter.looksLikeSilenceHallucination("Subtitles by the Amara.org community"))
    // CP-07: the classic short hallucination set.
    assertTrue(WhisperArtifactFilter.looksLikeSilenceHallucination("Okay."))
    assertTrue(WhisperArtifactFilter.looksLikeSilenceHallucination("Bye."))
    assertTrue(WhisperArtifactFilter.looksLikeSilenceHallucination("See you next time."))
    assertTrue(WhisperArtifactFilter.looksLikeSilenceHallucination("I am sorry."))
    assertTrue(WhisperArtifactFilter.looksLikeSilenceHallucination("Okay. Okay. Bye."))
    // Sub-phrases that are real sentences must not match:
    assertFalse(WhisperArtifactFilter.looksLikeSilenceHallucination("thank you very much for coming"))
    assertFalse(WhisperArtifactFilter.looksLikeSilenceHallucination("I said thank you to him"))
    assertFalse(WhisperArtifactFilter.looksLikeSilenceHallucination("شکریہ"))
    assertFalse(WhisperArtifactFilter.looksLikeSilenceHallucination(""))
    // "Okay" inside a longer real sentence never matches (every-sentence rule).
    assertFalse(WhisperArtifactFilter.looksLikeSilenceHallucination("Okay so today we start the project"))
  }

  @Test
  fun `short hallucinations over real speech are kept (VAD gate)`() {
    val regions = listOf(SpeechRegion(0L, 10_000_000L))
    val out = WhisperArtifactFilter.filterUtterances(
      listOf(utterance("Okay, listen to this", 1_000_000L, 9_000_000L)),
      regions
    )
    assertEquals(1, out.size)
    assertEquals("Okay, listen to this", out[0].text)
  }

  // ── 5. End-to-end device trace ────────────────────────────────────────────────────────

  @Test
  fun `device trace - music video with hallucinated outro keeps only real captions`() {
    // Mirrors the physical-device report: real Urdu speech 0-10s, music bed 10-30s where
    // Whisper hallucinated English outro phrases.
    val regions = listOf(SpeechRegion(0L, 10_000_000L))
    val out = WhisperArtifactFilter.filterUtterances(
      listOf(
        utterance("یہ میری نئی ویڈیو ہے", 500_000L, 4_000_000L),
        utterance("پسند آئے تو شیئر کریں", 4_500_000L, 9_500_000L),
        utterance("[Music]", 10_000_000L, 12_000_000L),
        utterance("♪ ♪ ♪", 12_000_000L, 13_000_000L),
        utterance("Thank you.", 20_000_000L, 21_000_000L),
        utterance("Thanks for watching!", 21_500_000L, 23_000_000L),
        utterance("Subscribe to my channel", 24_000_000L, 25_500_000L),
        utterance("Subtitles by the Amara.org community", 26_000_000L, 28_000_000L),
      ),
      regions
    )
    assertEquals(2, out.size)
    assertEquals("یہ میری نئی ویڈیو ہے", out[0].text)
    assertEquals("پسند آئے تو شیئر کریں", out[1].text)
  }

  @Test
  fun `filter is a no-op on an empty list`() {
    val out = WhisperArtifactFilter.filterUtterances(emptyList(), listOf(SpeechRegion(0L, 1L)))
    assertTrue(out.isEmpty())
  }
}
