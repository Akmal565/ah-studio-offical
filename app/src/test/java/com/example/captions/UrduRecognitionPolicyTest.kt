package com.example.captions

import com.ahstudio.captions.audio.AudioChunk
import com.ahstudio.captions.audio.AudioPreprocessor
import com.ahstudio.captions.recognition.CaptionLanguages
import com.ahstudio.captions.recognition.RecognizedUtterance
import com.ahstudio.captions.recognition.SpeechRecognitionResult
import com.ahstudio.captions.transcript.TranscriptEngine
import com.ahstudio.captions.core.model.WordTimestampSource
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

/** Policy/DSP tests, not speech accuracy evidence. */
class UrduRecognitionPolicyTest {
    @Test fun explicitLanguagesRemainDistinct() {
        for (tag in listOf("ur", "en", "hi", "zh", "ar")) assertEquals(tag, CaptionLanguages.tag(tag))
        assertEquals("ur", CaptionLanguages.tag("اردو"))
        assertEquals("hi", CaptionLanguages.tag("Hindi"))
    }

    @Test fun normalizationDoesNotEraseUrduOrEnglishOrCharacterDistinctions() {
        val text = "آج ہم AH Studio میں ویڈیو ایڈٹ کریں گے۔ ي ی ك ک ۱۲ 12"
        assertEquals(text, TranscriptEngine.normalizeText("  $text\n"))
        assertEquals("اردو English", TranscriptEngine.normalizeText("اردو\u00a0  English"))
        assertNotEquals(TranscriptEngine.normalizeText("حال"), TranscriptEngine.normalizeText("خال"))
    }

    @Test fun missingWordAlignmentRetainsRawTextAndOnlySegmentTiming() {
        val raw = "  آج ہم AH Studio میں ہیں۔  "
        val doc = TranscriptEngine.fromRecognition(SpeechRecognitionResult("offline-whisper", "ur",
            listOf(RecognizedUtterance(raw, 1_000_000, 4_000_000, null))))
        assertEquals(raw, doc.segments.single().rawText)
        assertEquals(WordTimestampSource.NONE, doc.wordTimestampSource)
        assertEquals(1, doc.flatWords().size)
        assertEquals(1_000_000L, doc.flatWords().single().start.micros)
        assertEquals(4_000_000L, doc.flatWords().single().end.micros)
    }

    @Test fun highPassAttenuatesRumbleButPreservesSpeechBand() {
        fun rmsAfter(hz: Double): Double {
            val rate = 16_000
            val input = FloatArray(rate * 2) { (0.2 * sin(2 * PI * hz * it / rate)).toFloat() }
            val output = AudioPreprocessor(normalizePeak = false).process(AudioChunk(input, 0, rate)).samples
            return sqrt(output.drop(rate).sumOf { it.toDouble() * it } / rate)
        }
        assertTrue("80Hz high-pass must reject 10Hz rumble", rmsAfter(10.0) < rmsAfter(1000.0) * 0.2)
        assertTrue("speech-band energy must remain", rmsAfter(1000.0) > 0.12)
    }
}
