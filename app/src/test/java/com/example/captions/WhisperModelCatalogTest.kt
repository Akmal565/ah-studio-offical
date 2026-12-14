package com.example.captions

import com.ahstudio.captions.model.WhisperModelCatalog
import com.ahstudio.captions.recognition.providers.WhisperModelPackageValidator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Catalogue + validator invariants: every downloadable variant must stay pinned to its exact
 * size and SHA-256, the official whisper.cpp Q5_1 provenance must never drift, and the
 * variant-aware GGML header validator must accept exactly the pinned quantization tags.
 */
class WhisperModelCatalogTest {

  private fun header(
    nVocab: Int = 51_865,
    nAudioLayer: Int = 12,
    nTextLayer: Int = 12,
    ftype: Int = 2002
  ): ByteBuffer {
    val buf = ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN)
    buf.putInt(0x67676d6c) // magic
    buf.putInt(nVocab)
    buf.putInt(1500) // nAudioCtx
    buf.putInt(768) // nAudioState
    buf.putInt(12) // nAudioHead
    buf.putInt(nAudioLayer)
    buf.putInt(448) // nTextCtx
    buf.putInt(768) // nTextState
    buf.putInt(12) // nTextHead
    buf.putInt(nTextLayer)
    buf.putInt(80) // nMels
    buf.putInt(ftype)
    buf.flip()
    return buf
  }

  private fun verification(
    nVocab: Int = 51_865,
    nAudioLayer: Int = 12,
    nTextLayer: Int = 12,
    ftype: Int = 2002
  ) =
    WhisperModelPackageValidator.ModelFileVerification(
      exists = true,
      sizeBytes = 1L,
      sha256Hex = "x",
      header = WhisperModelPackageValidator.parseGgmlHeader(header(nVocab, nAudioLayer, nTextLayer, ftype).array()),
      matchesExpectedSize = true,
      matchesExpectedSha256 = true
    )

  @Test
  fun `default is the light q4_0 variant for fresh installs`() {
    assertEquals("q4_0", WhisperModelCatalog.DEFAULT.quantTag)
    assertEquals(145_458_015L, WhisperModelCatalog.SMALL_Q4_0.bytes)
    assertEquals("f6099c17a4305c6d173ef90ab6f15150dcbb85332b7831313bf36a378d7c5a85", WhisperModelCatalog.SMALL_Q4_0.sha256)
  }

  @Test
  fun `official q5_1 pin must never drift`() {
    assertEquals(190_085_487L, WhisperModelCatalog.SMALL_Q5_1.bytes)
    assertEquals("ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb", WhisperModelCatalog.SMALL_Q5_1.sha256)
    assertTrue(WhisperModelCatalog.SMALL_Q5_1.url.startsWith("https://huggingface.co/ggerganov/whisper.cpp/"))
  }

  @Test
  fun `all variants are distinct and well formed`() {
    assertEquals(2, WhisperModelCatalog.ALL.size)
    assertEquals(WhisperModelCatalog.ALL.map { it.fileName }.distinct().size, WhisperModelCatalog.ALL.size)
    assertEquals(WhisperModelCatalog.ALL.map { it.sha256 }.distinct().size, WhisperModelCatalog.ALL.size)
    WhisperModelCatalog.ALL.forEach {
      assertTrue(it.url.startsWith("https://"))
      assertTrue(it.bytes > 100_000_000L)
      assertTrue(it.sha256.matches(Regex("[0-9a-f]{64}")))
    }
  }

  @Test
  fun `validator accepts the pinned q4_0 header`() {
    val v = verification(ftype = 2002)
    assertTrue(WhisperModelPackageValidator.isValidWhisperSmallVariant(v, "q4_0"))
    assertFalse(WhisperModelPackageValidator.isValidWhisperSmallVariant(v, "q5_1"))
  }

  @Test
  fun `validator accepts the pinned q5_1 header`() {
    val v = verification(ftype = 1009)
    assertTrue(WhisperModelPackageValidator.isValidWhisperSmallVariant(v, "q5_1"))
    assertFalse(WhisperModelPackageValidator.isValidWhisperSmallVariant(v, "q4_0"))
  }

  @Test
  fun `validator rejects english-only non-small and unknown quants`() {
    // n_vocab 51864 = English-only.
    val englishOnly = verification(nVocab = 51_864, ftype = 2002)
    assertFalse(WhisperModelPackageValidator.isValidWhisperSmallVariant(englishOnly, "q4_0"))
    // Wrong layer counts are not the Small architecture.
    val notSmall = verification(nAudioLayer = 4, nTextLayer = 4, ftype = 2002)
    assertFalse(WhisperModelPackageValidator.isValidWhisperSmallVariant(notSmall, "q4_0"))
    // Unknown catalogue tag is never accepted.
    assertFalse(WhisperModelPackageValidator.isValidWhisperSmallVariant(verification(ftype = 2002), "q8_0"))
  }

  @Test
  fun `resolver adopts the first acceptable installed variant`() {
    val variants = listOf(WhisperModelCatalog.SMALL_Q4_0, WhisperModelCatalog.SMALL_Q5_1)
    val adopted = WhisperModelCatalog.resolveInstalled(
      variants,
      fileFor = { it.takeIf { v -> v.quantTag == "q5_1" } },
      isAcceptable = { _, _ -> true }
    )
    assertEquals("q5_1", adopted?.quantTag)
    assertNull(
      WhisperModelCatalog.resolveInstalled(
        variants,
        fileFor = { null },
        isAcceptable = { _, _ -> true }
      )
    )
    assertNull(
      WhisperModelCatalog.resolveInstalled(
        variants,
        fileFor = { WhisperModelCatalog.SMALL_Q4_0 },
        isAcceptable = { _, _ -> false }
      )
    )
  }
}
