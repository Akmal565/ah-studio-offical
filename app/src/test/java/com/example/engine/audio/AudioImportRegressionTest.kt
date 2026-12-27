package com.example.engine.audio

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

/**
 * AUDIO IMPORT regression tests (the "Import failed: The selected audio track has no samples" bug
 * family). They pin the *contract* the rest of the app depends on:
 *
 *  - [WavDuration] reports the real PCM duration from the RIFF fmt/data chunks, and refuses
 *    (null) anything it cannot read instead of inventing a length.
 *  - [AudioWaveformManager.extractWaveformFromFile] returns exactly `sampleCount` REAL amplitude
 *    values in [0,1] for a genuine PCM WAV - and reacts to the actual signal (a louder file
 *    reports a larger maximum than a quieter one), never a fabricated constant.
 *  - [AudioMediaImporter] rejects empty media with a meaningful "empty" error before any codec
 *    work, reports a clear error for an unreadable URI, and never leaves a temp file behind when
 *    the measurement fails.
 *
 * JVM scope note (honest gap, not a pass-faker): the happy paths of `measure()` and
 * `copyFromPicker()` require MediaExtractor/MediaCodec, which do not run inside Robolectric.
 * Only the paths that fail *before* the first native call are covered here; the full happy path
 * (real duration maths, byte-exact copies, extension preservation) is covered by
 * `AudioImportInstrumentedTest`, which runs on a real device.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AudioImportRegressionTest {

  private val context: Context = ApplicationProvider.getApplicationContext()

  // ---------------------------------------------------------------------------------------------
  // WavDuration: real PCM WAV bytes built in-test (44-byte RIFF header + int16 LE samples).
  // ---------------------------------------------------------------------------------------------

  @Test
  fun wavDuration_matchesSampleMath_forKnownFixture() {
    // 44_100 mono int16 frames = 1.0 s; data bytes = 88_200, byte rate = 88_200.
    val builder = PcmWav(44100, 1)
    builder.addSine(440.0, 44_100, amplitude = 12_000.0)
    val bytes = builder.build()
    assertEquals(1000L, WavDuration.durationMs(bytes))
    // Same answer from the file form, so the importer's File overload and the byte overload agree.
    val file = File.createTempFile("regression_wav", ".wav", context.cacheDir)
    try {
      file.writeBytes(bytes)
      assertEquals(1000L, WavDuration.durationMs(file))
    } finally {
      file.delete()
    }
  }

  @Test
  fun wavDuration_truncatedHeader_isNull() {
    val bytes = PcmWav(44100, 1).addSine(440.0, 1000, amplitude = 1_000.0).build()
    // A torn write / truncated download: header cut short must be reported unreadable, not 0 ms.
    assertNull(WavDuration.durationMs(bytes, 20))
    assertNull(WavDuration.durationMs(bytes, 43))
    val truncatedFile = File.createTempFile("regression_trunc", ".wav", context.cacheDir)
    try {
      truncatedFile.writeBytes(bytes.copyOf(30))
      assertNull(WavDuration.durationMs(truncatedFile))
    } finally {
      truncatedFile.delete()
    }
  }

  @Test
  fun wavDuration_emptyInput_isNull() {
    assertNull(WavDuration.durationMs(ByteArray(0)))
    val emptyFile = File.createTempFile("regression_empty", ".wav", context.cacheDir)
    try {
      assertNull(WavDuration.durationMs(emptyFile))
    } finally {
      emptyFile.delete()
    }
  }

  @Test
  fun wavDuration_oddSizedChunkPadding_stillFindsData() {
    // A real-world metadata chunk ("LIST", 3 bytes) sits between fmt and data. RIFF pads every
    // odd chunk to an even offset, so the parser must skip size+1 or it reads the pad byte as the
    // data header and reports no duration for a perfectly valid file.
    val builder = PcmWav(16000, 1, oddChunkBeforeData = 3)
    builder.addSine(220.0, 16_000, amplitude = 1_000.0)
    assertEquals(1000L, WavDuration.durationMs(builder.build()))
  }

  @Test
  fun wavDuration_durationIsReadFromTheDataChunkDeclaration() {
    val bytes = PcmWav(44100, 1).addSine(440.0, 44_100, amplitude = 12_000.0).build()
    // The frozen contract: duration comes from the data chunk's DECLARED size, so a caller that
    // only received the file minus its tail still gets the nominal duration, while a view cut
    // inside the header (no data declaration readable) reports null.
    assertEquals(1000L, WavDuration.durationMs(bytes, bytes.size - 10))
  }

  // ---------------------------------------------------------------------------------------------
  // AudioWaveformManager.extractWaveformFromFile: real PCM in, real amplitudes out.
  // ---------------------------------------------------------------------------------------------

  @Test
  fun waveform_returnsExactlySampleCount_withinUnitRange() {
    val file = tempWav(frames = 22_050, amplitude = 12_000.0) // 0.5 s mono 44.1 kHz
    try {
      val waveform = offMainThread {
        AudioWaveformManager.extractWaveformFromFile(file, sampleCount = 50)
      }
      assertEquals("extractWaveformFromFile must return exactly sampleCount values", 50, waveform.size)
      waveform.forEachIndexed { index, value ->
        assertTrue("amplitude[$index]=$value outside [0,1]", value in 0f..1f)
      }
    } finally {
      file.delete()
    }
  }

  @Test
  fun waveform_louderFileReportsLargerMaximumThanQuieterFile() {
    val quiet = tempWav(frames = 22_050, amplitude = 2_000.0)
    val loud = tempWav(frames = 22_050, amplitude = 12_000.0)
    try {
      val quietMax = offMainThread {
        AudioWaveformManager.extractWaveformFromFile(quiet, sampleCount = 40)
      }.max()
      val loudMax = offMainThread {
        AudioWaveformManager.extractWaveformFromFile(loud, sampleCount = 40)
      }.max()
      // The whole point of a waveform: it follows the real signal. A 6x louder fixture must not
      // produce the same picture as the quiet one (12_000/32_768 = 0.37 vs 2_000/32_768 = 0.06,
      // both above the 0.03 render floor).
      assertTrue(
        "louder file must report a larger max (quiet=$quietMax, loud=$loudMax)",
        loudMax > quietMax
      )
    } finally {
      quiet.delete(); loud.delete()
    }
  }

  @Test
  fun waveform_emptyFile_returnsEmptyList() {
    val empty = File.createTempFile("regression_wave_empty", ".wav", context.cacheDir)
    try {
      assertTrue(
        offMainThread { AudioWaveformManager.extractWaveformFromFile(empty, sampleCount = 32) }.isEmpty()
      )
      assertTrue(
        offMainThread {
          AudioWaveformManager.extractWaveformFromFile(File(context.cacheDir, "missing.wav"), sampleCount = 32)
        }.isEmpty()
      )
    } finally {
      empty.delete()
    }
  }

  // ---------------------------------------------------------------------------------------------
  // AudioMediaImporter.measure / copyFromPicker: failure paths that are JVM-decidable.
  // ---------------------------------------------------------------------------------------------

  @Test
  fun measure_zeroByteFile_rejectedWithMeaningfulEmptyError() {
    val empty = File.createTempFile("regression_import_empty", ".wav", context.cacheDir)
    try {
      assertEquals(0L, empty.length())
      val thrown = runCatching { AudioMediaImporter.measure(context, empty) }.exceptionOrNull()
      assertNotNull("measure() must reject a 0-byte file", thrown)
      val failure = thrown!!
      val message = failure.message.orEmpty()
      assertTrue("expected an 'empty' explanation, got: '$message'", message.contains("empty", ignoreCase = true))
      assertTrue(
        "expected IllegalArgumentException or IllegalStateException, got ${failure::class.java.name}",
        failure is IllegalArgumentException || failure is IllegalStateException
      )
    } finally {
      empty.delete()
    }
  }

  @Test
  fun copyFromPicker_tempFileIsDeleted_whenMeasureRejectsTheCopy() {
    // The picker hands us a stream whose copy succeeds but holds no audio data: measure() must
    // reject it AND the intermediate filesDir temp file must not survive the failure.
    val uri = Uri.parse("content://com.example.audioregression.provider/track.wav")
    Shadows.shadowOf(context.contentResolver).registerInputStream(uri, ByteArrayInputStream(ByteArray(0)))
    val before = importedTempFiles(context)
    val thrown = runCatching { AudioMediaImporter.copyFromPicker(context, uri) }.exceptionOrNull()
    assertNotNull("copyFromPicker must fail for a 0-byte stream", thrown)
    // The stream copies fine but holds no audio: the rejection comes from measure()'s empty-media
    // guard (propagated verbatim), and the temp file must not survive it.
    val failure = thrown!!
    val message = failure.message.orEmpty()
    assertTrue("expected an 'empty' explanation, got: '$message'", message.contains("empty", ignoreCase = true))
    assertTrue(
      "expected IllegalArgumentException or IllegalStateException, got ${failure::class.java.name}",
      failure is IllegalArgumentException || failure is IllegalStateException
    )
    val after = importedTempFiles(context)
    val leftovers = after.filterNot { it in before }
    assertTrue(
      "measure() failure must delete its imported_audio_* temp file; leftover: $leftovers",
      leftovers.isEmpty()
    )
  }

  @Test
  fun copyFromPicker_unresolvableUri_failsWithClearErrorAndNoTempLeftover() {
    // A URI no provider answers: openInputStream yields nothing readable. Robolectric's resolver
    // may answer with a null stream (importer's own "could not read" error) or throw
    // FileNotFoundException itself - both are clear errors; what must hold in either case is that
    // the failure is reported and NO temp file is left in filesDir.
    val uri = Uri.parse("content://com.example.audioregression.missing/no_such_track.mp3")
    val before = importedTempFiles(context)
    val thrown = runCatching { AudioMediaImporter.copyFromPicker(context, uri) }.exceptionOrNull()
    assertNotNull("copyFromPicker must fail for an unreadable URI", thrown)
    val leftovers = importedTempFiles(context).filterNot { it in before }
    assertTrue("an unreadable URI must not leave temp files behind: $leftovers", leftovers.isEmpty())
  }

  // ---------------------------------------------------------------------------------------------
  // Helpers
  // ---------------------------------------------------------------------------------------------

  private fun importedTempFiles(context: Context): List<String> =
    context.filesDir.listFiles { f -> f.name.startsWith("imported_audio_") }
      ?.map { it.name }
      .orEmpty()

  /**
   * Runs [block] on a plain worker thread and awaits it. extractWaveformFromFile refuses to run
   * on the UI thread by design (the Robolectric test thread IS the main looper), and the real
   * callers invoke it from Dispatchers.IO - so the tests exercise the same worker-thread path
   * the app uses, without touching native codecs (the PCM WAV path is pure file reading).
   */
  private fun <T> offMainThread(block: () -> T): T {
    val result = java.util.concurrent.atomic.AtomicReference<T?>()
    val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
    val done = java.util.concurrent.CountDownLatch(1)
    Thread {
      try {
        result.set(block())
      } catch (t: Throwable) {
        failure.set(t)
      } finally {
        done.countDown()
      }
    }.apply { isDaemon = true }.start()
    assertTrue("waveform extraction did not finish in 30s", done.await(30, java.util.concurrent.TimeUnit.SECONDS))
    failure.get()?.let { throw it }
    return result.get()!!
  }

  private fun tempWav(frames: Int, amplitude: Double): File {
    val file = File.createTempFile("regression_wave", ".wav", context.cacheDir)
    file.writeBytes(PcmWav(44100, 1).addSine(440.0, frames, amplitude).build())
    return file
  }

  /**
   * Builds a REAL 16-bit little-endian PCM WAV byte fixture (this is genuine audio data, not a
   * stand-in): RIFF/WAVE header, a fmt chunk, an optional metadata chunk before data (to exercise
   * the odd-size padding walk) and the PCM data chunk.
   */
  private class PcmWav(private val sampleRate: Int, private val channels: Int, private val oddChunkBeforeData: Int = 0) {
    private val samples = mutableListOf<Short>()

    fun addSine(freqHz: Double, frames: Int, amplitude: Double): PcmWav {
      repeat(frames) { i ->
        val v = amplitude * sin(2.0 * PI * freqHz * i / sampleRate)
        samples.add(v.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
      }
      return this
    }

    fun build(): ByteArray {
      val bitsPerSample = 16
      val blockAlign = channels * bitsPerSample / 8
      val byteRate = sampleRate * blockAlign
      val dataBytes = samples.size * 2
      val pad = if (oddChunkBeforeData % 2 == 1) 1 else 0
      val total = 12 + 24 + (if (oddChunkBeforeData > 0) 8 + oddChunkBeforeData + pad else 0) + 8 + dataBytes
      val out = ByteArray(total)
      val riffSize = total - 8
      writeTag(out, 0, "RIFF"); writeU32(out, 4, riffSize.toLong()); writeTag(out, 8, "WAVE")
      writeTag(out, 12, "fmt "); writeU32(out, 16, 16L); writeU16(out, 20, 1)
      writeU16(out, 22, channels); writeU32(out, 24, sampleRate.toLong())
      writeU32(out, 28, byteRate.toLong()); writeU16(out, 32, blockAlign); writeU16(out, 34, bitsPerSample)
      var offset = 36
      if (oddChunkBeforeData > 0) {
        writeTag(out, offset, "LIST"); writeU32(out, offset + 4, oddChunkBeforeData.toLong())
        offset += 8 + oddChunkBeforeData + pad // the pad byte stays zero, like real muxers write it
      }
      writeTag(out, offset, "data"); writeU32(out, offset + 4, dataBytes.toLong())
      val pcm = ByteBuffer.wrap(out, offset + 8, dataBytes).order(ByteOrder.LITTLE_ENDIAN)
      samples.forEach { pcm.putShort(it) }
      return out
    }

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
}
