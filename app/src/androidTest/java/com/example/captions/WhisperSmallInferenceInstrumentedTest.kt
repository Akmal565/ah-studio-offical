package com.example.captions

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ahstudio.captions.model.WhisperSmallModelManager
import com.ahstudio.captions.android.CaptionsGraph
import com.ahstudio.captions.recognition.RecognitionOptions
import com.ahstudio.captions.recognition.providers.WhisperModelPackageValidator
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Real native/device smoke test; synthetic fixtures do not establish human-speech accuracy. */
@RunWith(AndroidJUnit4::class)
class WhisperSmallInferenceInstrumentedTest {
  private fun readPcm(name: String): FloatArray {
    val bytes = InstrumentationRegistry.getInstrumentation().context.assets.open("captions_bench/$name.wav").use { it.readBytes() }
    var pos = 12
    while (pos + 8 <= bytes.size) {
      val size = (bytes[pos + 4].toInt() and 255) or ((bytes[pos + 5].toInt() and 255) shl 8) or
        ((bytes[pos + 6].toInt() and 255) shl 16) or ((bytes[pos + 7].toInt() and 255) shl 24)
      if (String(bytes, pos, 4, Charsets.US_ASCII) == "data") {
        val offset = pos + 8
        require(size > 0 && offset + size <= bytes.size)
        return FloatArray(size / 2) { i ->
          val lo = bytes[offset + i * 2].toInt() and 255
          val hi = bytes[offset + i * 2 + 1].toInt()
          ((hi shl 8) or lo).toShort().toFloat() / 32768f
        }
      }
      pos += 8 + size + (size and 1)
    }
    error("Missing PCM WAV data: $name")
  }

  @Test fun verifiedSmallRunsEnglishUrduAndMixedAudio() = runBlocking {
    val target = InstrumentationRegistry.getInstrumentation().targetContext
    val file = File(target.noBackupFilesDir, "captions/models/${WhisperSmallModelManager.MODEL_FILE_NAME}")
    // CI may provision the same pinned weights in external app storage. This does not test the
    // production downloader; it enables a real JNI/manager test without depending on the CDN.
    val fixture = target.getExternalFilesDir(null)?.let { File(it, "models/${WhisperSmallModelManager.MODEL_FILE_NAME}") }
    assumeTrue("Install Whisper Small or provision the real Small fixture before running this device test", file.isFile || fixture?.isFile == true)
    if (!file.isFile) {
      val fixtureCheck = WhisperModelPackageValidator.verifyProductionModelFile(
        fixture!!, WhisperSmallModelManager.MODEL_BYTES, WhisperSmallModelManager.MODEL_SHA256
      )
      assertTrue("Provisioned fixture must match the pinned Small model", fixtureCheck.isValidWhisperSmallQ51)
      check(file.parentFile?.let { it.isDirectory || it.mkdirs() } == true)
      val partial = File(file.parentFile, file.name + ".test-part")
      try {
        fixture.copyTo(partial, overwrite = true)
        check(partial.renameTo(file)) { "Could not install test fixture" }
      } finally { partial.delete() }
    }
    val verification = WhisperModelPackageValidator.verifyProductionModelFile(
      file, WhisperSmallModelManager.MODEL_BYTES, WhisperSmallModelManager.MODEL_SHA256
    )
    assertTrue("Device Small model must have the pinned SHA-256 and multilingual header", verification.isValidWhisperSmallQ51)
    val graph = CaptionsGraph.get(target)
    graph.awaitSmallReady() // Manager verifies, loads and runs real native silence inference before READY.
    val engine = graph.smallWhisper

    suspend fun transcribe(samples: FloatArray, language: String): String =
      engine.transcribePreloadedPcm(samples, 16_000, emptyList(), RecognitionOptions(languageTag = language)) { }
        .utterances.joinToString(" ") { it.text }

    val english = readPcm("en_normal")
    val urdu = readPcm("ur_normal")
    val enOutput = transcribe(english, "en")
    val urOutput = transcribe(urdu, "ur")
    // Concatenation checks multilingual handling, but is not a natural code-switched utterance.
    val mixedOutput = transcribe(urdu + FloatArray(8_000) + english, "ur")
    assertTrue("English fixture produced no Latin speech output: $enOutput", enOutput.any { it in 'a'..'z' || it in 'A'..'Z' })
    assertTrue("Urdu fixture produced no Urdu-script output: $urOutput", urOutput.any { it.code in 0x0600..0x06ff })
    assertTrue("Mixed Urdu/English fixture produced no speech output", mixedOutput.isNotBlank())
    val stages = mutableListOf<String>()
    val automatic = engine.transcribePreloadedPcm(english, 16_000, emptyList(), RecognitionOptions(languageTag = "auto")) {
      stages += it.stage
    }
    assertTrue("Auto-language stage must be reported", stages.any { it.contains("Detecting speech language") })
    assertTrue("Inference section stage must be reported", stages.any { it.contains("Transcribing section") })
    assertTrue("Auto-language inference produced no speech", automatic.utterances.isNotEmpty())
  }
}
