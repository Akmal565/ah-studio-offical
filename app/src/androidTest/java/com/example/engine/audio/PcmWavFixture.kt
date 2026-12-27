package com.example.engine.audio

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Builds REAL 16-bit little-endian PCM WAV files on the device for the audio-import instrumentation
 * tests: a proper 44-byte RIFF/WAVE header, a fmt chunk and a genuine PCM data chunk whose samples
 * are real sine material (optionally amplitude-ramped so every waveform window differs).
 *
 * The expected duration is exact fixture maths, so [AudioImportInstrumentedTest] can compare what
 * [AudioMediaImporter.measure] reports against what the bytes actually contain instead of trusting
 * a magic number.
 */
object PcmWavFixture {
  const val SAMPLE_RATE = 44_100

  /**
   * @param frames number of PCM frames (mono int16); durationMs = frames * 1000 / sampleRate
   * @param amplitudeStart/End linear amplitude ramp endpoints (int16 units), so a fixture can be
   *   uniformly quiet/loud or sweep from quiet to loud.
   */
  fun write(
    file: File,
    frames: Int,
    freqHz: Double = 440.0,
    amplitudeStart: Double = 12_000.0,
    amplitudeEnd: Double = amplitudeStart
  ): File {
    val channels = 1
    val bitsPerSample = 16
    val blockAlign = channels * bitsPerSample / 8
    val byteRate = SAMPLE_RATE * blockAlign
    val dataBytes = frames * blockAlign
    val total = 44 + dataBytes

    val out = ByteArray(total)
    writeTag(out, 0, "RIFF"); writeU32(out, 4, (total - 8).toLong()); writeTag(out, 8, "WAVE")
    writeTag(out, 12, "fmt "); writeU32(out, 16, 16L); writeU16(out, 20, 1)
    writeU16(out, 22, channels); writeU32(out, 24, SAMPLE_RATE.toLong())
    writeU32(out, 28, byteRate.toLong()); writeU16(out, 32, blockAlign); writeU16(out, 34, bitsPerSample)
    writeTag(out, 36, "data"); writeU32(out, 40, dataBytes.toLong())

    val pcm = ByteBuffer.wrap(out, 44, dataBytes).order(ByteOrder.LITTLE_ENDIAN)
    for (i in 0 until frames) {
      val t = if (frames > 1) i.toDouble() / (frames - 1) else 0.0
      val amplitude = amplitudeStart + (amplitudeEnd - amplitudeStart) * t
      pcm.putShort((amplitude * sin(2.0 * PI * freqHz * i / SAMPLE_RATE)).roundToInt().toShort())
    }
    file.writeBytes(out)
    return file
  }

  /** The duration in ms the fixture's PCM actually represents. */
  fun durationMs(frames: Int): Long = frames * 1000L / SAMPLE_RATE

  private fun writeTag(dst: ByteArray, at: Int, tag: String) {
    tag.toByteArray(Charsets.US_ASCII).copyInto(dst, at)
  }

  private fun writeU16(dst: ByteArray, at: Int, value: Int) {
    dst[at] = (value and 0xff).toByte()
    dst[at + 1] = ((value shr 8) and 0xff).toByte()
  }

  private fun writeU32(dst: ByteArray, at: Int, value: Long) {
    dst[at] = (value and 0xff).toByte()
    dst[at + 1] = ((value shr 8) and 0xff).toByte()
    dst[at + 2] = ((value shr 16) and 0xff).toByte()
    dst[at + 3] = ((value shr 24) and 0xff).toByte()
  }
}
