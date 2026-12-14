package com.example.captions

import com.ahstudio.captions.translation.OfflineCaptionTranslator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verification vectors ported from the web prototype's self-test (`scripts/selftest.ts`),
 * the reference implementation this feature was modelled on. Intentional spelling
 * divergences are documented inline: Roman Urdu spelling is not standardised, and this
 * engine keeps future-tense suffixes as separate words (`karoon ga`, not `karoonga`) so the
 * karaoke [com.example.domain.model.WordTiming] list stays 1:1 with the caption text.
 */
class UrduRomanZipVectorTest {

  @Test
  fun `spec example converts word for word`() {
    assertEquals(
      "Main aaj apne dost ke ghar ja raha hoon.",
      OfflineCaptionTranslator.toRomanUrdu("میں آج اپنے دوست کے گھر جا رہا ہوں۔")
    )
  }

  @Test
  fun `latin loan words pass through untouched`() {
    // Prototype expects "karoonga"; this engine deliberately keeps "karoon ga" as two words
    // so per-word karaoke highlighting does not desynchronize from the caption text.
    assertEquals(
      "Main kal office meeting attend karoon ga",
      OfflineCaptionTranslator.toRomanUrdu("میں کل office meeting attend کروں گا")
    )
  }

  @Test
  fun `proper noun cities keep their standard spellings`() {
    assertEquals(
      "Main kal Lahore ja raha hoon.",
      OfflineCaptionTranslator.toRomanUrdu("میں کل لاہور جا رہا ہوں۔")
    )
  }

  @Test
  fun `locative mein is chosen inside a noun phrase`() {
    // "میں" after a noun with no verb/particle neighbour is the locative postposition.
    assertEquals(
      "Woh ghar mein hai.",
      OfflineCaptionTranslator.toRomanUrdu("وہ گھر میں ہے۔")
    )
  }

  @Test
  fun `pronoun main is chosen at sentence start`() {
    assertTrue(OfflineCaptionTranslator.toRomanUrdu("میں گھر جا رہا ہوں۔").startsWith("Main "))
  }

  @Test
  fun `pronoun main is chosen after a connective`() {
    assertEquals(
      "aur main",
      OfflineCaptionTranslator.toRomanUrdu("اور میں", sentenceStart = false)
    )
  }

  @Test
  fun `eastern digits and punctuation map to latin`() {
    assertEquals("123 log?", OfflineCaptionTranslator.toRomanUrdu("۱۲۳ لوگ؟"))
  }

  @Test
  fun `no words are ever added or removed`() {
    val out = OfflineCaptionTranslator.toRomanUrdu("نہیں نہیں نہیں")
    assertEquals(3, out.trim().split(Regex("\\s+")).size)
  }

  @Test
  fun `karaoke words agree with the converted clip text`() {
    val words = listOf(com.example.domain.model.WordTiming("وہ", 0, 400),
      com.example.domain.model.WordTiming("گھر", 400, 400),
      com.example.domain.model.WordTiming("میں", 800, 400),
      com.example.domain.model.WordTiming("ہے", 1200, 300))
    val clip = com.example.domain.model.TextClip(
      id = "c1",
      text = "وہ گھر میں ہے",
      timelineStartMs = 0,
      durationMs = 1500,
      words = words
    )
    val converted = OfflineCaptionTranslator.toRomanUrduClips(listOf(clip)).first()
    val textTokens = converted.text.split(Regex("\\s+"))
    assertEquals(textTokens, converted.words.map { it.word })
    assertEquals(listOf("Woh", "ghar", "mein", "hai"), converted.words.map { it.word })
  }
}
