package com.ahstudio.captions.recognition

import com.ahstudio.captions.audio.SpeechRegion
import kotlin.math.max
import kotlin.math.min

/**
 * Engine-level cleanup of Whisper decoder junk that must never reach the user's captions.
 *
 * Whisper Small decoders emit two classes of junk on real-world audio (silence, music beds,
 * background noise, long pauses):
 *
 *  1. **Non-speech markers** — bracketed/parenthesized sound-event tags (`[Music]`, `[Applause]`,
 *     `(music)`, `[BLANK_AUDIO]`), music-note glyphs (`♪`, `♫`) and punctuation-only segments
 *     (`...`, `--`). These are decoder annotations, never spoken words, so they are always
 *     removed. `suppress_non_speech_tokens` and the JNI's exact-match filter already catch the
 *     most common ones; this filter catches markers that arrive as sub-segments or in variants
 *     the C-side list misses.
 *
 *  2. **Silence hallucinations** — the well-documented Whisper behaviour of "transcribing"
 *     fluent English phrases over music/silence ("Thank you.", "Thanks for watching!",
 *     "Subscribe to my channel", "Subtitles by the Amara.org community"). These ARE real words,
 *     so they are removed only with evidence they were not actually spoken: an utterance that
 *     matches a known hallucination phrase AND does not overlap any VAD speech region (>=
 *     [SPEECH_OVERLAP_MIN_US]) is dropped. Genuine speech keeps such phrases — a video that
 *     really ends with "thank you" has VAD speech under the utterance and is never touched.
 *
 * Filtering happens at utterance granularity so `text` and `words` can never disagree. The
 * filter is deliberately conservative: anything not matching the rules above passes through
 * untouched, in every language and script.
 */
object WhisperArtifactFilter {

  /**
   * Minimum overlap (microseconds) between an utterance and a VAD speech region for the
   * utterance to count as real spoken audio. 150 ms is far above timestamp jitter and far
   * below any real spoken word.
   */
  const val SPEECH_OVERLAP_MIN_US = 150_000L

  /**
   * Phrases Whisper is known to hallucinate over silence/music (sentence-level, lowercase,
   * punctuation stripped by [normalize]). Kept short and specific so genuine speech never
   * matches: an utterance counts ONLY when EVERY sentence it contains is on this list.
   */
  private val HALLUCINATION_SENTENCES = setOf(
    "thank you",
    "thank you for watching",
    "thanks for watching",
    "thanks for watching my video",
    "please subscribe",
    "please subscribe to my channel",
    "subscribe to my channel",
    "subscribe to this channel",
    "subtitles by the amara org community",
    "subtitles by amara org",
    "amara org",
    "amara org community",
  )

  /** True when [text] is a decoder annotation rather than spoken words. Never throws. */
  fun isNonSpeechMarker(text: String): Boolean {
    val t = text.trim()
    if (t.isEmpty()) return true
    // Bracketed/parenthesized sound-event tags: [Music], (applause), [BLANK_AUDIO], [भजन]…
    if ((t.startsWith("[") && t.endsWith("]")) || (t.startsWith("(") && t.endsWith(")"))) return true
    // Pure music-note glyphs.
    if (t.all { it == '♪' || it == '♫' || it == '♬' || it == '♩' || it == '♭' || it == '♮' || it.isWhitespace() }) return true
    // Punctuation/symbol-only output ("...", "--", "؟؟") carries no words in any script.
    if (t.none { it.isLetterOrDigit() }) return true
    return false
  }

  /**
   * True when EVERY sentence of [text] is a known Whisper silence-hallucination phrase.
   * Sentence-level matching keeps real speech safe: "Thank you. Thank you." (the classic
   * silence hallucination) matches, while "thank you very much for coming" or
   * "I said thank you to him" never do.
   */
  fun looksLikeSilenceHallucination(text: String): Boolean {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return false
    // The Amara domain embeds a dot that is not a sentence boundary.
    val prepped = trimmed.replace("amara.org", "amara org", ignoreCase = true)
    val sentences = prepped
      .split('.', '!', '?', '؟', '।', '\n', '\r')
      .map { normalize(it) }
      .filter { it.isNotEmpty() }
    if (sentences.isEmpty()) return false
    return sentences.all { it in HALLUCINATION_SENTENCES }
  }

  /** True when [startUs, endUs) overlaps any VAD speech region by at least [SPEECH_OVERLAP_MIN_US]. */
  fun overlapsSpeech(startUs: Long, endUs: Long, speechRegions: List<SpeechRegion>): Boolean {
    if (speechRegions.isEmpty()) return false
    for (r in speechRegions) {
      val overlap = min(endUs, r.endMicros) - max(startUs, r.startMicros)
      if (overlap >= SPEECH_OVERLAP_MIN_US) return true
    }
    return false
  }

  /**
   * Removes junk utterances from a recognition result. [speechRegions] are the VAD regions for
   * the SAME coordinate space as the utterances' [RecognizedUtterance.startUs]/[endUs] (the
   * engine's PCM16k frame coordinates, including per-slice offsets). Regions are evidence of
   * real speech: empty regions mean no VAD speech was detected anywhere, so hallucination
   * phrases have nothing to protect them and are dropped.
   */
  fun filterUtterances(
    utterances: List<RecognizedUtterance>,
    speechRegions: List<SpeechRegion>,
  ): List<RecognizedUtterance> {
    if (utterances.isEmpty()) return utterances
    return utterances.filter { u ->
      val text = u.text.trim()
      if (isNonSpeechMarker(text)) return@filter false
      if (looksLikeSilenceHallucination(text) && !overlapsSpeech(u.startUs, u.endUs, speechRegions)) {
        return@filter false
      }
      true
    }
  }

  /** Lowercases, strips punctuation/symbols and collapses whitespace for robust matching. */
  private fun normalize(text: String): String {
    val sb = StringBuilder(text.length)
    for (c in text.lowercase()) {
      if (c.isLetterOrDigit()) sb.append(c) else sb.append(' ')
    }
    return sb.toString().trim().replace(Regex("\\s+"), " ")
  }
}
