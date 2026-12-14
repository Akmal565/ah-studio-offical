package com.example.captions

import com.ahstudio.captions.recognition.WhisperLoopDetector
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ports the web prototype's `looksLooped` guard behaviour (asrWorker.ts). */
class WhisperLoopDetectorTest {

  @Test
  fun `six identical repeats mark a loop`() {
    assertTrue(WhisperLoopDetector.looksLooped("the the the the the the"))
  }

  @Test
  fun `five identical repeats stay below the threshold`() {
    assertFalse(WhisperLoopDetector.looksLooped("the the the the the"))
  }

  @Test
  fun `normal sentences never loop`() {
    assertFalse(WhisperLoopDetector.looksLooped("یہ ایک دن کی بات ہے کہ ایک بادشاہ نے اپنے وزیر کو بلا بھیجا"))
  }

  @Test
  fun `natural repeated speech stays below the bound`() {
    assertFalse(WhisperLoopDetector.looksLooped("no no no no no please listen to me"))
  }

  @Test
  fun `urdu repetition is detected`() {
    assertTrue(WhisperLoopDetector.looksLooped("نہیں نہیں نہیں نہیں نہیں نہیں نہیں"))
  }

  @Test
  fun `blank and short inputs are safe`() {
    assertFalse(WhisperLoopDetector.looksLooped(""))
    assertFalse(WhisperLoopDetector.looksLooped("   "))
    assertFalse(WhisperLoopDetector.looksLooped("word"))
  }

  @Test
  fun `loop inside longer transcript is detected`() {
    assertTrue(
      WhisperLoopDetector.looksLooped("intro text then loop loop loop loop loop loop loop tail")
    )
  }
}
