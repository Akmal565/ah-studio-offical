package com.example.captions

import android.os.Debug
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ahstudio.captions.audio.AudioPreprocessor
import com.ahstudio.captions.recognition.providers.WhisperNativeBridge
import com.ahstudio.captions.recognition.providers.WhisperResultParser
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Synthetic-audio ASR smoke benchmark on the live device/emulator. NOT human Urdu acceptance.
 *
 * - Fixtures: synthetic speech (espeak-ng voices) packaged in the androidTest APK assets
 *   (Urdu / English / Hindi / Arabic, fast / slow / accented / noisy / quiet / long variants).
 *   Reference = synthesis input (not evidence a human read it correctly; no hardcoded model
 *   outputs anywhere - the hypothesis comes from the real whisper.cpp inference on device).
 * - Metrics per (model x decode-config x fixture): WER, CER, substitutions/deletions/insertions,
 *   repeated words, inference time, real-time factor; per model: native RAM for the context and
 *   process CPU time.
 * - Configs: LEGACY reproduces the previous production pipeline (greedy, max_tokens 96, 8x
 *   boosted feed); NEW is the fixed pipeline (5-beam, no token limit, natural-level feed).
 *   The same nativeTranscribeEx entry point and the same model file are used for both, so the
 *   delta is attributable to the decoding configuration alone.
 * - Models: tiny is bundled in the APK; base/small are provisioned onto the emulator's app
 *   external-files dir by the CI workflow (part of the local offline deployment, never an
 *   app-run download). Missing models are skipped with a printed note.
 *
 * Output: every row is printed as `BENCH|...` (captured by the CI log and JUnit XML) and the
 * full table is written to the app external files dir as captions_bench_report.txt.
 */
@RunWith(AndroidJUnit4::class)
class CaptionAccuracyBenchmarkInstrumentedTest {

  private data class Fixture(val id: String, val lang: String, val text: String, val pcm: FloatArray)
  private data class DecodeConfig(val name: String, val beamSize: Int, val maxTokens: Int, val feedMaxGain: Float)
  private data class ModelSpec(val name: String, val file: File)

  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private val targetContext = instrumentation.targetContext

  private fun loadFixtures(): List<Fixture> {
    val ctx = instrumentation.context
    val json = ctx.assets.open("captions_bench/ground_truth.json").bufferedReader().use { it.readText() }
    val arr = org.json.JSONArray(json)
    val out = ArrayList<Fixture>(arr.length())
    for (i in 0 until arr.length()) {
      val o = arr.getJSONObject(i)
      val id = o.getString("id")
      val pcm = readWavMono16k("captions_bench/$id.wav")
      out += Fixture(id, o.getString("lang"), o.getString("text"), pcm)
    }
    return out
  }

  /** Minimal RIFF reader for the 16 kHz mono 16-bit PCM fixtures produced by gen_fixtures.sh. */
  private fun readWavMono16k(assetPath: String): FloatArray {
    val bytes = instrumentation.context.assets.open(assetPath).use { input ->
      val buf = ByteArrayOutputStream()
      input.copyTo(buf, 64 * 1024)
      buf.toByteArray()
    }
    assertTrue("Not a RIFF file: $assetPath", bytes.size > 44 && String(bytes, 0, 4) == "RIFF")
    var pos = 12
    var dataOff = -1
    var dataLen = -1
    while (pos + 8 <= bytes.size) {
      val chunkId = String(bytes, pos, 4)
      val chunkLen = (bytes[pos + 4].toInt() and 0xFF) or ((bytes[pos + 5].toInt() and 0xFF) shl 8) or
        ((bytes[pos + 6].toInt() and 0xFF) shl 16) or ((bytes[pos + 7].toInt() and 0xFF) shl 24)
      if (chunkId == "data") { dataOff = pos + 8; dataLen = chunkLen; break }
      pos += 8 + chunkLen + (chunkLen and 1)
    }
    assertTrue("No data chunk in $assetPath", dataOff > 0 && dataLen > 0)
    val n = dataLen / 2
    val pcm = FloatArray(n)
    for (i in 0 until n) {
      val lo = bytes[dataOff + 2 * i].toInt() and 0xFF
      val hi = bytes[dataOff + 2 * i + 1].toInt()
      val s = (hi shl 8) or lo
      pcm[i] = ((s.toShort()).toInt()) / 32768f
    }
    return pcm
  }

  private fun models(): List<ModelSpec> {
    val out = ArrayList<ModelSpec>()
    // Tiny is bundled in the installed APK.
    val tinyFile = File(targetContext.cacheDir, "bench_ggml-tiny-q5_1.bin")
    targetContext.assets.open("captions/models/ggml-tiny-q5_1.bin").use { input ->
      tinyFile.outputStream().use { output -> input.copyTo(output) }
    }
    out += ModelSpec("tiny-q5_1", tinyFile)
    // base / small are provisioned onto the device by the CI workflow (local deployment).
    val ext = targetContext.getExternalFilesDir(null)
    for (name in listOf("ggml-base-q5_1.bin", "ggml-small-q5_1.bin")) {
      val f = File(ext, "models/$name")
      if (f.isFile && f.length() > 5_000_000L) {
        out += ModelSpec(name.removePrefix("ggml-").removeSuffix(".bin"), f)
      } else {
        println("BENCH-NOTE|model $name not provisioned on device (${f.absolutePath}) - skipped")
      }
    }
    return out
  }

  // Preserve all lexical distinctions (including Urdu/Arabic letters and diacritics).
  private fun normalizeForWer(text: String): List<String> =
    com.ahstudio.captions.transcript.TranscriptEngine.normalizeText(text)
      .split(" ").filter { it.isNotBlank() }

  private data class ErStats(val wer: Double, val cer: Double, val sub: Int, val del: Int, val ins: Int, val repeated: Int)

  private fun levenshteinOps(ref: List<String>, hyp: List<String>): Triple<Int, Int, Int> {
    val n = ref.size
    val m = hyp.size
    val dp = Array(n + 1) { IntArray(m + 1) }
    for (i in 0..n) dp[i][0] = i
    for (j in 0..m) dp[0][j] = j
    for (i in 1..n) for (j in 1..m) {
      dp[i][j] = if (ref[i - 1] == hyp[j - 1]) dp[i - 1][j - 1]
      else 1 + minOf(dp[i - 1][j - 1], dp[i - 1][j], dp[i][j - 1])
    }
    var sub = 0; var del = 0; var ins = 0
    var i = n; var j = m
    while (i > 0 || j > 0) {
      when {
        i > 0 && j > 0 && ref[i - 1] == hyp[j - 1] -> { i--; j-- }
        i > 0 && j > 0 && dp[i][j] == dp[i - 1][j - 1] + 1 -> { sub++; i--; j-- }
        i > 0 && dp[i][j] == dp[i - 1][j] + 1 -> { del++; i-- }
        else -> { ins++; j-- }
      }
    }
    return Triple(sub, del, ins)
  }

  private fun erStats(refText: String, hypText: String): ErStats {
    val ref = normalizeForWer(refText)
    val hyp = normalizeForWer(hypText)
    val (sub, del, ins) = levenshteinOps(ref, hyp)
    val wer = (sub + del + ins).toDouble() / ref.size.coerceAtLeast(1).toDouble()
    val cer = charErrorRate(refText, hypText)
    // Repeated words: consecutive duplicate tokens in the hypothesis beyond those in the reference.
    val hypDups = hyp.zipWithNext().count { it.first == it.second }
    val refDups = ref.zipWithNext().count { it.first == it.second }
    return ErStats(wer, cer, sub, del, ins, (hypDups - refDups).coerceAtLeast(0))
  }

  private fun charErrorRate(refText: String, hypText: String): Double {
    val ref = normalizeForWer(refText).joinToString(" ")
    val hyp = normalizeForWer(hypText).joinToString(" ")
    val n = ref.length; val m = hyp.length
    val dp = Array(n + 1) { IntArray(m + 1) }
    for (i in 0..n) dp[i][0] = i
    for (j in 0..m) dp[0][j] = j
    for (i in 1..n) for (j in 1..m) {
      dp[i][j] = if (ref[i - 1] == hyp[j - 1]) dp[i - 1][j - 1] else 1 + minOf(dp[i - 1][j - 1], dp[i - 1][j], dp[i][j - 1])
    }
    return dp[n][m].toDouble() / n.coerceAtLeast(1).toDouble()
  }

  private val legacyConfig = DecodeConfig("legacy_pipeline", beamSize = 1, maxTokens = 96, feedMaxGain = 8.0f)
  private val newConfig = DecodeConfig("new_pipeline", beamSize = 5, maxTokens = 0, feedMaxGain = 2.0f)

  @Test
  fun benchmarkWhisperAccuracyAcrossModelsAndConfigs() {
    val fixtures = loadFixtures()
    assertTrue("Benchmark fixtures must load", fixtures.isNotEmpty() && fixtures.size >= 10)
    assertTrue("libah_whisper.so must load", WhisperNativeBridge.ensureLoaded())

    val report = StringBuilder()
    fun emit(line: String) {
      println(line)
      report.appendLine(line)
    }
    emit("BENCH-HEADER|fixtures=${fixtures.size}|threads=${Runtime.getRuntime().availableProcessors().coerceAtMost(6)}")

    for (model in models()) {
      val heapBefore = Debug.getNativeHeapAllocatedSize()
      val ptr = WhisperNativeBridge.nativeInitFromFile(model.file.absolutePath)
      assertTrue("Model ${model.name} must initialize", ptr != 0L)
      val modelRamMb = ((Debug.getNativeHeapAllocatedSize() - heapBefore) / (1024.0 * 1024.0))
      try {
        for (config in listOf(legacyConfig, newConfig)) {
          val prep = AudioPreprocessor(maxGain = config.feedMaxGain)
          val cpuBefore = Process.getElapsedCpuTime()
          var totalInferenceMs = 0.0
          var totalAudioMs = 0.0
          var werSum = 0.0
          var cerSum = 0.0
          var subSum = 0; var delSum = 0; var insSum = 0; var repSum = 0
          val threads = Runtime.getRuntime().availableProcessors().coerceAtMost(6)
          for (fixture in fixtures) {
            val feed = prep.process(com.ahstudio.captions.audio.AudioChunk(fixture.pcm, 0L, 16_000)).samples
            val audioMs = feed.size * 1000.0 / 16_000.0
            val t0 = System.currentTimeMillis()
            val json = WhisperNativeBridge.nativeTranscribeEx(
              handlePtr = ptr,
              samples = feed,
              numThreads = threads,
              language = fixture.lang,
              translate = false,
              wordTimestamps = true,
              maxSegmentChars = 0,
              beamSize = config.beamSize,
              maxTokens = config.maxTokens,
              progressCallback = null
            )
            val infMs = (System.currentTimeMillis() - t0).toDouble()
            val parsed = WhisperResultParser.parse(json, chunkOffsetUs = 0L)
            val hypothesis = parsed.segments.joinToString(" ") { it.text }
            val st = erStats(fixture.text, hypothesis)
            val rtf = infMs / audioMs.coerceAtLeast(1.0)
            emit(
              "BENCH|model=${model.name}|config=${config.name}|fixture=${fixture.id}|lang=${fixture.lang}" +
                "|wer=${"%.1f".format(st.wer * 100)}|cer=${"%.1f".format(st.cer * 100)}" +
                "|sub=${st.sub}|del=${st.del}|ins=${st.ins}|rep=${st.repeated}" +
                "|infMs=${infMs.toInt()}|rtf=${"%.2f".format(rtf)}|hyp=${hypothesis}"
            )
            totalInferenceMs += infMs
            totalAudioMs += audioMs
            werSum += st.wer
            cerSum += st.cer
            subSum += st.sub; delSum += st.del; insSum += st.ins; repSum += st.repeated
          }
          val cpuMs = (Process.getElapsedCpuTime() - cpuBefore).toDouble()
          emit(
            "BENCH-SUMMARY|model=${model.name}|config=${config.name}" +
              "|avgWer=${"%.1f".format(werSum / fixtures.size * 100)}" +
              "|avgCer=${"%.1f".format(cerSum / fixtures.size * 100)}" +
              "|totalInfMs=${totalInferenceMs.toInt()}|avgRtf=${"%.2f".format(totalInferenceMs / totalAudioMs.coerceAtLeast(1.0))}" +
              "|cpuMs=${cpuMs.toInt()}|modelRamMb=${"%.0f".format(modelRamMb)}|modelBytes=${model.file.length()}"
          )
        }
      } finally {
        WhisperNativeBridge.nativeFree(ptr)
      }
    }

    // Persist the full table on-device as evidence the CI workflow uploads.
    val outDir = targetContext.getExternalFilesDir(null) ?: targetContext.filesDir
    File(outDir, "captions_bench_report.txt").writeText(report.toString())
  }
}
