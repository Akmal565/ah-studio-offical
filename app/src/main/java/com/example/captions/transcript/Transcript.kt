package com.ahstudio.captions.transcript

import com.ahstudio.captions.core.language.TextMetrics
import com.ahstudio.captions.core.model.CaptionWord
import com.ahstudio.captions.core.model.WordTimestampSource
import com.ahstudio.captions.core.time.TimelineUs
import com.ahstudio.captions.core.time.TimelineUsSerializer
import com.ahstudio.captions.recognition.RecognizedUtterance
import com.ahstudio.captions.recognition.SpeechRecognitionResult
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers

@Serializable
data class TranscriptSegment(
    val words: List<CaptionWord>,
    @Serializable(with = TimelineUsSerializer::class) val start: TimelineUs,
    @Serializable(with = TimelineUsSerializer::class) val end: TimelineUs,
    val speakerId: String? = null,
    val rawText: String? = null,
) {
    val text: String get() = TextMetrics.joinWordsText(words.map { it.text })
}

@Serializable
data class TranscriptDocument(
    val languageTag: String,
    val segments: List<TranscriptSegment>,
    val wordTimestampSource: WordTimestampSource = WordTimestampSource.NONE,
    val providerId: String? = null,
) {
    fun flatWords(): List<CaptionWord> = segments.flatMap { it.words }
    fun displayText(): String = segments.joinToString("\n") { it.text }
}

object TranscriptEngine {

    fun fromRecognition(result: SpeechRecognitionResult): TranscriptDocument {
        val segments = result.utterances.map { u: RecognizedUtterance ->
            val start = TimelineUs(u.startUs)
            val end = TimelineUs(maxOf(u.endUs, u.startUs))
            // Utterance-level text must NEVER be lost: providers without word timestamps
            // (whisper.cpp builds without DTW token timestamps, on-device recognizers, test
            // fakes) return words = null. The previous code dropped u.text entirely, so the
            // segment ended up with zero words and the whole caption track came out empty.
            val words = u.words
                ?.map {
                    CaptionWord(it.text, TimelineUs(it.startUs), TimelineUs(it.endUs), it.confidence)
                }
                ?.takeIf { it.isNotEmpty() }
                // CaptionWord is also the existing renderer's timed text unit. Keep
                // the entire segment as ONE unit, not fabricated word-level precision.
                ?: normalizeText(u.text).takeIf { it.isNotBlank() }?.let {
                    listOf(CaptionWord(it, start, end, 0f))
                }.orEmpty()
            TranscriptSegment(
                words = words,
                start = start,
                end = end,
                rawText = u.text,
            )
        }
        val source = when {
            result.utterances.isEmpty() -> WordTimestampSource.NONE
            result.utterances.all { it.words != null && it.words.isNotEmpty() } -> WordTimestampSource.MEASURED
            else -> WordTimestampSource.NONE
        }
        return TranscriptDocument(result.languageTag, segments, source, result.providerId)
    }

    /** Legacy entry point retained for callers; ASR never invents intra-segment timing. */
    fun withEstimatedWords(doc: TranscriptDocument): TranscriptDocument = doc

    fun splitTokens(text: String): List<String> {
        val out = ArrayList<String>()
        val sb = StringBuilder()
        fun flush() { if (sb.isNotEmpty()) { out += sb.toString(); sb.clear() } }
        TextMetrics.forEachCodePoint(text) { cp ->
            when {
                Character.isWhitespace(cp) -> flush()
                TextMetrics.isCjk(cp) -> { flush(); out += String(Character.toChars(cp)) }
                else -> sb.appendCodePoint(cp)
            }
        }
        flush()
        return out
    }

    fun normalizeText(text: String): String {
        val normalized = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFC)
            .replace(Regex("[\\s\\p{Z}]+"), " ").trim()
        // CP-07: strip decoder annotation markers glued to the real words at the utterance edges
        // ("[Music] hey guys" -> "hey guys"). Same conservative shape rule as the recognition-side
        // filter: only fully bracketed tags / music-note glyph tokens at the START or END are
        // removed — real words in every language and script (Urdu, Roman Urdu, English) pass
        // through untouched, and mid-text tokens are never touched.
        return com.ahstudio.captions.recognition.WhisperArtifactFilter.stripEdgeMarkers(normalized)
    }
}
