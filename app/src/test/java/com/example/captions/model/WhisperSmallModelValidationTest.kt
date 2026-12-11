package com.ahstudio.captions.model

import com.ahstudio.captions.recognition.providers.WhisperModelPackageValidator
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

/** Synthetic headers test the real production validator, not real model inference. */
class WhisperSmallModelValidationTest {
  private fun header(ftype: Int, vocab: Int = 51_865, layers: Int = 12): ByteArray =
    ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN).apply {
      listOf(0x67676d6c, vocab, 1500, 768, 12, layers, 448, 768, 12, layers, 80, ftype).forEach { putInt(it) }
    }.array()

  private fun validate(bytes: ByteArray, hashOverride: String? = null): Boolean {
    val file = Files.createTempFile("small-header", ".bin").toFile()
    try {
      file.writeBytes(bytes)
      val hash = hashOverride ?: WhisperModelPackageValidator.computeSha256Hex(file)
      return WhisperModelPackageValidator.verifyProductionModelFile(file, bytes.size.toLong(), hash).isValidWhisperSmallQ51
    } finally { file.delete() }
  }

  @Test fun acceptsQ51QuantizationVersionsOneAndTwo() {
    assertTrue(validate(header(1009)))
    assertTrue(validate(header(2009)))
  }

  @Test fun rejectsOtherTypesVersionsAndNonSmallModels() {
    assertFalse(validate(header(1008)))
    assertFalse(validate(header(3009)))
    assertFalse(validate(header(9)))
    assertFalse(validate(header(1009, vocab = 51_864)))
    assertFalse(validate(header(1009, layers = 4)))
  }

  @Test fun checksumRemainsMandatoryEvenForCorrectHeader() {
    assertFalse(validate(header(1009), "0".repeat(64)))
  }
}
