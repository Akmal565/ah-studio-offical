package com.ahstudio.captions.recognition

import com.ahstudio.captions.audio.SpeechRegion
import kotlin.math.max
import kotlin.math.min

/**
 * Engine-level cleanup of Whisper decoder junk that must never reach the user's captions.
 *
 * Whisper Small decoders emit three classes of junk on real-world audio (silence, music beds,
 * background noise, long pauses):
 *
 *  1. **Non-speech markers** — bracketed/parenthesized sound-event tags (`[Music]`, `[Applause]`,
 *     `(music)`, `[BLANK_AUDIO]`), music-note glyphs (`♪`, `♫`) and punctuation-only segments
 *     (`...`, `--`). These are decoder annotations, never spoken words, so they are always
 *     removed. `suppress_non_speech_tokens` and the JNI's exact-match filter already catch the
 *     most common ones; this filter catches markers that arrive as sub-segments or in variants
 *     the C-side list misses. CP-07: markers can also arrive GLUED to real text
 *     (`"[Music] hey guys"`, `"thanks for watching [Applause]"`) — [stripEdgeMarkers] removes
 *     marker-shaped tokens at the utterance edges while preserving the real words (and the
 *     matching word-timestamp entries, so text and words stay consistent).
 *
 *  2. **Silence hallucinations** — the well-documented Whisper behaviour of "transcribing"
 *     fluent phrases over music/silence ("Thank you.", "Thanks for watching!",
 *     "Subscribe to my channel", "Subtitles by the Amara.org community", plus the classic short
 *     set "Okay.", "Bye.", "See you next time", "I am sorry"). These ARE real words, so they are
 *     removed only with evidence they were not actually spoken: an utterance that matches a
 *     known hallucination phrase (or is a single token echoed over and over — decoder lock-in)
 *     AND does not overlap any VAD speech region (>= [SPEECH_OVERLAP_MIN_US]) is dropped.
 *     Genuine speech keeps such phrases — a video that really ends with "thank you" has VAD
 *     speech under the utterance and is never touched.
 *
 * Filtering happens at utterance granularity so `text` and `words` can never disagree. The
 * filter is deliberately conservative: anything not matching the rules above passes through
 * untouched, in every language and script (Urdu, Roman Urdu and English real words are never
 * removed by the marker/edge rules — they contain no bracketed tags and no glyph tokens).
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
   * All entries are VAD-gated at the call site — with speech evidence under the utterance
   * they are kept, because a real speaker can genuinely say any of them.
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
    // CP-07: the classic short silence hallucinations Whisper Small emits on music beds
    // and trailing silence. Kept behind the same VAD gate as the longer phrases.
    "okay",
    "ok",
    "bye",
    "bye bye",
    "see you next time",
    "i am sorry",
    "i m sorry", // normalize() strips the apostrophe of "I'm sorry" into a space
  )

  /** Music-note glyphs Whisper decorates silence/music with. */
  private const val MUSIC_GLYPHS = "♪♫♬♩♭♮"

  /** Punctuation tolerated AROUND an edge marker token ("[Applause].", "(music),"). */
  private const val EDGE_TOKEN_PUNCTUATION = " \t.,!?;:…·\"'“”‘’«»，。、！？؛،"

  /**
   * True when [text] is a decoder annotation rather than spoken words. Never throws.
   */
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
   * CP-07: true when [token] is a standalone non-speech annotation at the START/END of an
   * utterance: a fully bracketed/parenthesized sound-event tag (`[Music]`, `(applause)`,
   * `[भजन]`, tolerating surrounding punctuation) or a music-note glyph run. This is the
   * edge-token counterpart of [isNonSpeechMarker]'s full-string bracket rule — a token that
   * is entirely a bracketed tag or entirely glyphs is decoder annotation, never a spoken word,
   * so real text glued next to it survives while the marker is removed.
   */
  fun isEdgeMarkerToken(token: String): Boolean {
    val t = token.trim { EDGE_TOKEN_PUNCTUATION.contains(it) }
    if (t.isEmpty()) return false
    if (t.all { MUSIC_GLYPHS.contains(it) }) return true
    return (t.startsWith("[") && t.endsWith("]")) ||
      (t.startsWith("(") && t.endsWith(")")) ||
      (t.startsWith("（") && t.endsWith("）"))
  }

  /**
   * CP-07: removes known non-speech marker tokens from the START and END of [text]
   * (`"[Music] hey guys"` → `"hey guys"`, `"thanks for watching [Applause]"` → `"thanks for
   * watching"`, `"♪ hey"` → `"hey"`). Mid-text tokens are never touched, and real words in any
   * language/script never match the marker shapes, so nothing else changes. Returns `""` when
   * the whole string was markers.
   */
  fun stripEdgeMarkers(text: String): String {
    val tokens = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (tokens.isEmpty()) return ""
    var start = 0
    var end = tokens.size
    while (start < end && isEdgeMarkerToken(tokens[start])) start++
    while (end > start && isEdgeMarkerToken(tokens[end - 1])) end--
    return tokens.subList(start, end).joinToString(" ")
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

  /**
   * CP-07: true when [text] is a single token echoed over and over (>= 3 times) — the classic
   * Whisper decoder lock-in over silence/music ("Okay, okay, okay, okay.", "you you you you").
   * Sentence-split hallucinations ("Thank you. Thank you.") are covered by
   * [looksLikeSilenceHallucination]; this catches the comma/space-glued variants. Always
   * VAD-gated at the call site: real speech overlapping a speech region ("no no no" chant,
   * stuttering) is never dropped.
   */
  fun looksLikeRepetitionHallucination(text: String): Boolean {
    val t = normalize(text)
    if (t.isEmpty()) return false
    val tokens = t.split(' ')
    if (tokens.size < 3) return false
    return tokens.all { it == tokens[0] }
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
   *
   * CP-07: before the drop rules, known marker tokens are stripped from the utterance edges —
   * from `text` AND from `words` (word timestamps of surviving words are preserved untouched,
   * so karaoke highlighting stays exact) — keeping text and words consistent. An utterance
   * whose content is entirely markers is dropped.
   */
  fun filterUtterances(
    utterances: List<RecognizedUtterance>,
    speechRegions: List<SpeechRegion>,
  ): List<RecognizedUtterance> {
    if (utterances.isEmpty()) return utterances
    val out = ArrayList<RecognizedUtterance>(utterances.size)
    for (u in utterances) {
      val cleaned = stripEdgeMarkerUtterance(u)
      val text = cleaned.text.trim()
      if (text.isEmpty() || isNonSpeechMarker(text)) continue
      if (overlapsSpeech(cleaned.startUs, cleaned.endUs, speechRegions)) {
        out += cleaned
        continue
      }
      // No VAD speech evidence under this utterance: known hallucination shapes are dropped.
      if (looksLikeSilenceHallucination(text)) continue
      if (looksLikeRepetitionHallucination(text)) continue
      out += cleaned
    }
    return out
  }

  /** Strips edge marker tokens from an utterance's text and (when present) word list. */
  private fun stripEdgeMarkerUtterance(u: RecognizedUtterance): RecognizedUtterance {
    val cleanedText = stripEdgeMarkers(u.text)
    val words = u.words
      ?: return u.copy(text = cleanedText)
    var start = 0
    var end = words.size
    while (start < end && isEdgeMarkerToken(words[start].text)) start++
    while (end > start && isEdgeMarkerToken(words[end - 1].text)) end--
    val cleanedWords = if (start == 0 && end == words.size) words else words.subList(start, end).toList()
    return u.copy(text = cleanedText, words = cleanedWords)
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
