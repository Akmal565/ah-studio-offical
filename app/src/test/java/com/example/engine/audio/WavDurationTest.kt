package com.example.engine.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class WavDurationTest {

  @Test
  fun pcmStereoOneSecondIsOneThousandMs() {
    val bytes = wav(sampleRate = 44100, channels = 2, bits = 16, dataBytes = 176400)
    assertEquals(1000L, WavDuration.durationMs(bytes))
  }

  @Test
  fun oddSizedChunkBeforeDataIsSkipped() {
    val bytes = wav(sampleRate = 16000, channels = 1, bits = 16, dataBytes = 32000, factSize = 1)
    assertEquals(1000L, WavDuration.durationMs(bytes))
  }

  @Test
  fun nonWaveReturnsNull() {
    assertNull(WavDuration.durationMs(ByteArray(64) { 'x'.code.toByte() }))
  }

  @Test
  fun fileRoundTripMatchesDeclaredDataSize() {
    // The fixture must be a REAL file: the data chunk's declared size and the PCM payload that
    // actually follows it agree, so the declared duration is the honest answer.
    val bytes = wav(sampleRate = 48000, channels = 1, bits = 16, dataBytes = 96000, includeDataPayload = true)
    val file = File.createTempFile("speech", ".wav")
    file.writeBytes(bytes)
    try {
      assertEquals(1000L, WavDuration.durationMs(file))
    } finally {
      file.delete()
    }
  }

  @Test
  fun fileWithDeclaredDataLargerThanTheFileIsClampedToRealBytes() {
    // A streamed/truncated WAV declares a data chunk bigger than the bytes that exist. The old
    // code trusted the declaration and reported multi-hour phantom durations (dataBytes was
    // e.g. the 0xFFFFFFFF "unknown size" marker scaled by byteRate). The file variant now
    // measures the data bytes that REALLY exist — never an invented length. A header-only file
    // has zero real data bytes, so it is honestly unmeasurable (null), not 0 ms or hours.
    val bytes = wav(sampleRate = 48000, channels = 1, bits = 16, dataBytes = 96000, includeDataPayload = false)
    val file = File.createTempFile("truncated", ".wav")
    file.writeBytes(bytes) // header only: the data chunk header exists, but no PCM follows it
    try {
      assertNull(WavDuration.durationMs(file))
    } finally {
      file.delete()
    }
  }

  @Test
  fun fileWithTrailingTruncatedDataMeasuresRealBytes() {
    // Declared 1000 ms of audio, but the file was cut 10% into the payload: the duration must
    // come from the bytes that actually exist (~100 ms), never the full declaration.
    val bytes = wav(sampleRate = 48000, channels = 1, bits = 16, dataBytes = 96000, includeDataPayload = true)
    val file = File.createTempFile("cut", ".wav")
    file.writeBytes(bytes.copyOf(bytes.size - 86_400)) // drop 90% of the 96_000-byte payload
    try {
      assertEquals(100L, WavDuration.durationMs(file))
    } finally {
      file.delete()
    }
  }

  private fun wav(
    sampleRate: Int,
    channels: Int,
    bits: Int,
    dataBytes: Int,
    factSize: Int = 0,
    includeDataPayload: Boolean = false,
  ): ByteArray {
    val blockAlign = channels * bits / 8
    val byteRate = sampleRate * blockAlign
    val fact = if (factSize > 0) {
      val padded = factSize + (factSize and 1)
      ByteArray(8 + padded).also { chunk ->
        writeTag(chunk, 0, "fact")
        writeU32(chunk, 4, factSize.toLong())
        chunk[8] = 7
      }
    } else {
      ByteArray(0)
    }
    val total = 12 + 24 + fact.size + 8
    val out = ByteArray(total)
    writeTag(out, 0, "RIFF")
    writeU32(out, 4, (total - 8).toLong())
    writeTag(out, 8, "WAVE")
    writeTag(out, 12, "fmt ")
    writeU32(out, 16, 16)
    writeU16(out, 20, 1)
    writeU16(out, 22, channels)
    writeU32(out, 24, sampleRate.toLong())
    writeU32(out, 28, byteRate.toLong())
    writeU16(out, 32, blockAlign)
    writeU16(out, 34, bits)
    var o = 36
    fact.copyInto(out, o)
    o += fact.size
    writeTag(out, o, "data")
    writeU32(out, o + 4, dataBytes.toLong())
    if (includeDataPayload) {
      // Append the REAL PCM payload the declaration promises (silence here — the duration maths
      // under test reads the header, but the file on disk must match the declaration).
      val withPayload = ByteArray(total + dataBytes)
      out.copyInto(withPayload)
      return withPayload
    }
    return out
  }

  private fun writeTag(dst: ByteArray, offset: Int, tag: String) {
    tag.toByteArray(Charsets.US_ASCII).copyInto(dst, offset)
  }

  private fun writeU16(dst: ByteArray, offset: Int, value: Int) {
    dst[offset] = (value and 0xff).toByte()
    dst[offset + 1] = ((value shr 8) and 0xff).toByte()
  }

  private fun writeU32(dst: ByteArray, offset: Int, value: Long) {
    dst[offset] = (value and 0xff).toByte()
    dst[offset + 1] = ((value shr 8) and 0xff).toByte()
    dst[offset + 2] = ((value shr 16) and 0xff).toByte()
    dst[offset + 3] = ((value shr 24) and 0xff).toByte()
  }
}
