package com.example.captions

import com.ahstudio.captions.accuracy.TranscriptMetrics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Accuracy-metric vectors ported from the web prototype's self-test (`scripts/selftest.ts`)
 * so every layer measures WER/CER/loan-word recall with identical normalization.
 */
class TranscriptMetricsZipVectorTest {

  @Test
  fun `identical transcripts have zero wer`() {
    val r = TranscriptMetrics.wer("میں گھر جا رہا ہوں", "میں گھر جا رہا ہوں")
    assertEquals(0, r.errors)
    assertEquals(0.0, r.rate, 1e-9)
  }

  @Test
  fun `one dropped word is one fifth wer`() {
    val r = TranscriptMetrics.wer("میں گھر جا رہا ہوں", "میں گھر جا رہا ہو")
    assertEquals(5, r.total)
    assertEquals(1, r.errors)
    assertEquals(0.2, r.rate, 1e-9)
  }

  @Test
  fun `cer counts single character edits`() {
    assertEquals(1, TranscriptMetrics.cer("abc", "abd").errors)
    assertEquals(0, TranscriptMetrics.cer("abc", "abc").errors)
  }

  @Test
  fun `english recall matches loan words as a bag`() {
    val r = TranscriptMetrics.englishRecall("میں office میں meeting", "میں office میں")
    assertEquals(2, r.total)
    assertEquals(1, r.errors)
    assertEquals(0.5, r.rate, 1e-9)
  }

  @Test
  fun `normalization unifies arabic letter variants`() {
    // ي (arabic yeh) and ك (arabic kaf) must fold to the Pakistani Urdu forms ی and ک,
    // and Arabic heh folds to the Urdu gol heh.
    assertEquals(
      TranscriptMetrics.normalizeForScoring("کیا حال ہے"),
      TranscriptMetrics.normalizeForScoring("كيا حال هے")
    )
  }

  @Test
  fun `punctuation never affects scoring`() {
    assertEquals(0.0, TranscriptMetrics.wer("یہ اچھا ہے۔", "یہ اچھا ہے").rate, 1e-9)
  }

  @Test
  fun `empty reference rate is defined as NaN without crashing`() {
    val r = TranscriptMetrics.wer("", "کuch bhi")
    assertEquals(0, r.total)
    assertTrue(r.rate.isNaN())
  }
}
