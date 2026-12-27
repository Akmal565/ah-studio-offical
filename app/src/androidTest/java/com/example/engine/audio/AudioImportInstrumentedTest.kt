package com.example.engine.audio

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.engine.export.TestMp4Factory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * AUDIO IMPORT + WAVEFORM regression tests, run on a REAL device (real MediaExtractor/MediaCodec).
 * They cover the end-to-end "Audio Tools -> Upload Audio" contract the JVM suite cannot reach
 * (Robolectric has no media codecs):
 *
 *  - a valid PCM WAV measures to its true duration (fixture maths, not a magic number),
 *  - a valid AAC/M4A measures to its metadata duration,
 *  - broken/empty media fail with MEANINGFUL errors (never the misleading "no samples" diagnosis
 *    the original bug surfaced), and never leave temp files behind,
 *  - copyFromPicker produces a byte-exact filesDir copy whose name keeps/derives a usable
 *    extension,
 *  - extractWaveformFromFile returns exactly `sampleCount` REAL amplitudes in [0,1] that follow
 *    the signal (a ramped fixture is not a flat line).
 */
@RunWith(AndroidJUnit4::class)
class AudioImportInstrumentedTest {

  private lateinit var dir: File

  @Before
  fun setUp() {
    dir = File(
      InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
      "audio_import_${System.nanoTime()}"
    ).also { it.mkdirs() }
  }

  @After
  fun tearDown() {
    dir.deleteRecursively()
    // Importer copies land in the app's real filesDir; clean every one this class created.
    InstrumentationRegistry.getInstrumentation().targetContext.filesDir
      .listFiles { f -> f.name.startsWith("imported_audio_") && f.lastModified() >= testStartMs }
      ?.forEach { it.delete() }
  }

  private val testStartMs = System.currentTimeMillis()

  // ---------------------------------------------------------------------------------------------
  // measure(): valid media
  // ---------------------------------------------------------------------------------------------

  @Test
  fun measure_realPcmWav_durationMatchesFixtureMath() {
    val file = PcmWavFixture.write(File(dir, "one_second.wav"), frames = PcmWavFixture.SAMPLE_RATE)
    val imported = AudioMediaImporter.measure(context(), file)
    assertTrue("duration must be positive, got ${imported.durationMs}", imported.durationMs > 0L)
    assertEquals(
      "WAV duration must match the fixture's PCM maths (1.0 s, ±100 ms)",
      PcmWavFixture.durationMs(PcmWavFixture.SAMPLE_RATE).toDouble(),
      imported.durationMs.toDouble(),
      100.0
    )
    assertEquals("measure() returns the very file it measured", file.absolutePath, imported.file.absolutePath)
  }

  @Test
  fun measure_realPcmWav_longerFixtureMatchesMath() {
    val frames = PcmWavFixture.SAMPLE_RATE * 2 + 22_050 // 2.5 s
    val file = PcmWavFixture.write(File(dir, "two_and_a_half.wav"), frames = frames)
    val imported = AudioMediaImporter.measure(context(), file)
    assertEquals(
      "WAV duration must match the fixture's PCM maths (2.5 s, ±100 ms)",
      PcmWavFixture.durationMs(frames).toDouble(),
      imported.durationMs.toDouble(),
      100.0
    )
  }

  @Test
  fun measure_aacM4a_durationMatchesMetadata() {
    // An audio-only MP4 IS an M4A: real AAC encoded with MediaCodec, muxed with MediaMuxer
    // (reuses the export tests' fixture factory), so the compressed-format import path is
    // exercised with genuine device codecs.
    val file = TestMp4Factory.write(File(dir, "tone.m4a"), videoMs = null, audioMs = 2_000L)
    val imported = AudioMediaImporter.measure(context(), file)
    assertTrue("duration must be positive, got ${imported.durationMs}", imported.durationMs > 0L)
    assertTrue(
      "AAC duration should match the muxed metadata (2 s ± 300 ms), got ${imported.durationMs}",
      imported.durationMs in 1_700L..2_300L
    )
  }

  // ---------------------------------------------------------------------------------------------
  // measure(): invalid media must be diagnosed meaningfully
  // ---------------------------------------------------------------------------------------------

  @Test
  fun measure_zeroByteFile_rejectedWithEmptyError() {
    val empty = File(dir, "empty.wav").also { it.writeBytes(ByteArray(0)) }
    val thrown = runCatching { AudioMediaImporter.measure(context(), empty) }.exceptionOrNull()
    assertNotNull("a 0-byte file must be rejected", thrown)
    val failure = thrown!!
    val message = failure.message.orEmpty()
    assertTrue("expected an 'empty' explanation, got: '$message'", message.contains("empty", ignoreCase = true))
    assertTrue(
      "expected IllegalArgumentException or IllegalStateException, got ${failure::class.java.name}",
      failure is IllegalArgumentException || failure is IllegalStateException
    )
  }

  @Test
  fun measure_corruptedPayload_failsWithMeaningfulError() {
    // 50 KB of 0x55 is not any container the extractor can sniff: the user must get a real error,
    // NOT the old "The selected audio track has no samples" diagnosis of a valid-but-sampleless
    // track that masked this exact import bug.
    val garbage = File(dir, "corrupt.wav").also { it.writeBytes(ByteArray(50_000) { 0x55 }) }
    val thrown = runCatching { AudioMediaImporter.measure(context(), garbage) }.exceptionOrNull()
    assertNotNull("a corrupted payload must be rejected", thrown)
    val message = thrown!!.message.orEmpty()
    assertTrue("the error must say something, got: '$message'", message.isNotBlank())
    assertTrue(
      "a genuinely broken file must not be diagnosed as 'no samples': '$message'",
      !message.contains("no samples", ignoreCase = true)
    )
  }

  // ---------------------------------------------------------------------------------------------
  // copyFromPicker(): byte-exact copy, usable extension, cleanup on failure
  // ---------------------------------------------------------------------------------------------

  @Test
  fun copyFromPicker_fileUri_keepsExtensionAndCopiesExactBytes() {
    val source = PcmWavFixture.write(File(dir, "clip.wav"), frames = PcmWavFixture.SAMPLE_RATE / 2)
    val imported = AudioMediaImporter.copyFromPicker(context(), Uri.fromFile(source))
    try {
      assertTrue("the imported copy must exist in filesDir", imported.file.exists())
      assertTrue(
        "the display name's extension must be preserved, got ${imported.file.name}",
        imported.file.name.endsWith(".wav")
      )
      assertEquals(
        "the copy must be byte-identical to the picked file",
        source.length(),
        imported.file.length()
      )
      assertTrue(source.readBytes().contentEquals(imported.file.readBytes()))
      assertTrue("the copy must measure to a real duration", imported.durationMs > 0L)
    } finally {
      imported.file.delete()
    }
  }

  @Test
  fun copyFromPicker_nameWithoutExtension_fallsBackToResolverMimeExtension() {
    // Same real audio, under a name with NO extension: the picker cannot name it, so the
    // importer must derive an extension from the resolver's MIME (file:// URIs carry no MIME,
    // so the generic ".media" fallback applies) - the import still succeeds with exact bytes.
    val source = PcmWavFixture.write(File(dir, "podcast_episode"), frames = PcmWavFixture.SAMPLE_RATE / 2)
    val imported = AudioMediaImporter.copyFromPicker(context(), Uri.fromFile(source))
    try {
      assertTrue("the imported copy must exist", imported.file.exists())
      assertTrue(source.readBytes().contentEquals(imported.file.readBytes()))
      assertTrue(
        "a name without extension must still yield a usable extension, got ${imported.file.name}",
        imported.file.name.substringAfterLast('.', "").matches(Regex("[A-Za-z0-9]{1,8}"))
      )
      assertTrue(imported.durationMs > 0L)
    } finally {
      imported.file.delete()
    }
  }

  @Test
  fun copyFromPicker_emptyStream_leavesNoTempFileBehind() {
    // A picker stream that yields nothing: measure() must reject the copy and the intermediate
    // imported_audio_* temp file must be gone afterwards.
    val before = importedTempFiles().map { it.name }
    val source = File(dir, "empty_stream.wav").also { it.writeBytes(ByteArray(0)) }
    val thrown = runCatching {
      AudioMediaImporter.copyFromPicker(context(), Uri.fromFile(source))
    }.exceptionOrNull()
    assertNotNull("an empty pick must fail", thrown)
    val leftovers = importedTempFiles().map { it.name }.filterNot { it in before }
    assertTrue("temp files must be cleaned up on failure: $leftovers", leftovers.isEmpty())
  }

  // ---------------------------------------------------------------------------------------------
  // AudioWaveformManager.extractWaveformFromFile(): real signal in, real amplitudes out
  // ---------------------------------------------------------------------------------------------

  @Test
  fun waveform_realPcmWav_exactCountInRangeAndSignalSensitive() {
    // A quiet-to-loud ramp: every window has a different real amplitude, so the returned list
    // must not be a constant line, must stay in [0,1] and must have exactly sampleCount values.
    val file = PcmWavFixture.write(
      File(dir, "ramp.wav"),
      frames = PcmWavFixture.SAMPLE_RATE,
      amplitudeStart = 2_000.0,
      amplitudeEnd = 20_000.0
    )
    val waveform = AudioWaveformManager.extractWaveformFromFile(file, sampleCount = 80)
    assertEquals("must return exactly sampleCount values", 80, waveform.size)
    waveform.forEachIndexed { index, value ->
      assertTrue("amplitude[$index]=$value outside [0,1]", value in 0f..1f)
    }
    assertTrue(
      "a ramped signal must produce varying amplitudes, got ${waveform.distinct().size} distinct of 80",
      waveform.distinct().size > 1
    )
    // The tail of the ramp is ~10x louder than its head: the back of the drawn waveform must be
    // stronger than the front (the defensible core of "the waveform follows the signal").
    val head = waveform.take(10).max()
    val tail = waveform.takeLast(10).max()
    assertTrue("tail of the ramp (max=$tail) must exceed its head (max=$head)", tail > head)
  }

  @Test
  fun waveform_emptyFile_returnsEmptyList() {
    val empty = File(dir, "empty.wav").also { it.writeBytes(ByteArray(0)) }
    assertTrue(AudioWaveformManager.extractWaveformFromFile(empty, sampleCount = 40).isEmpty())
    assertTrue(AudioWaveformManager.extractWaveformFromFile(File(dir, "missing.wav"), sampleCount = 40).isEmpty())
  }

  // ---------------------------------------------------------------------------------------------

  private fun context() = InstrumentationRegistry.getInstrumentation().targetContext

  private fun importedTempFiles(): List<File> =
    context().filesDir.listFiles { f -> f.name.startsWith("imported_audio_") }.orEmpty().toList()
}
