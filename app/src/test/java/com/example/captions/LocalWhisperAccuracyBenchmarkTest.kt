package com.example.captions

import com.ahstudio.captions.audio.AudioChunk
import com.ahstudio.captions.audio.AudioPreprocessor
import com.ahstudio.captions.recognition.providers.WhisperNativeBridge
import com.ahstudio.captions.recognition.providers.WhisperResultParser
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * HOST-JVM variant of the on-device accuracy benchmark (same fixtures, same decode configs,
 * same `nativeTranscribeEx` entry point) for fast local verification with a locally built
 * x86_64 `libah_whisper.so`. Skips silently when the native library or the models are absent;
 * the AUTHORITATIVE numbers come from the emulator instrumented run
 * (CaptionAccuracyBenchmarkInstrumentedTest).
 */
class LocalWhisperAccuracyBenchmarkTest {

  private val fixturesDir = File("app/src/androidTest/assets/captions_bench")

  private fun readWav(f: File): FloatArray {
    val bytes = f.readBytes()
    var pos = 12; var dataOff = -1; var dataLen = -1
    while (pos + 8 <= bytes.size) {
      val id = String(bytes, pos, 4)
      val len = (bytes[pos + 4].toInt() and 0xFF) or ((bytes[pos + 5].toInt() and 0xFF) shl 8) or
        ((bytes[pos + 6].toInt() and 0xFF) shl 16) or ((bytes[pos + 7].toInt() and 0xFF) shl 24)
      if (id == "data") { dataOff = pos + 8; dataLen = len; break }
      pos += 8 + len + (len and 1)
    }
    val n = dataLen / 2
    val out = FloatArray(n)
    for (i in 0 until n) {
      val lo = bytes[dataOff + 2 * i].toInt() and 0xFF
      val hi = bytes[dataOff + 2 * i + 1].toInt()
      out[i] = (((hi shl 8) or lo).toShort()).toInt() / 32768f
    }
    return out
  }

  private fun normalize(t: String): List<String> =
    com.ahstudio.captions.transcript.TranscriptEngine.normalizeText(t)
      .split(" ").filter { it.isNotBlank() }

  private fun wer(refText: String, hypText: String): Pair<Double, String> {
    val ref = normalize(refText); val hyp = normalize(hypText)
    val n = ref.size; val m = hyp.size
    val dp = Array(n + 1) { IntArray(m + 1) }
    for (i in 0..n) dp[i][0] = i
    for (j in 0..m) dp[0][j] = j
    for (i in 1..n) for (j in 1..m) {
      dp[i][j] = if (ref[i - 1] == hyp[j - 1]) dp[i - 1][j - 1]
      else 1 + minOf(dp[i - 1][j - 1], dp[i - 1][j], dp[i][j - 1])
    }
    var sub = 0; var del = 0; var ins = 0; var i = n; var j = m
    while (i > 0 || j > 0) {
      when {
        i > 0 && j > 0 && ref[i - 1] == hyp[j - 1] -> { i--; j-- }
        i > 0 && j > 0 && dp[i][j] == dp[i - 1][j - 1] + 1 -> { sub++; i--; j-- }
        i > 0 && dp[i][j] == dp[i - 1][j] + 1 -> { del++; i-- }
        else -> { ins++; j-- }
      }
    }
    return Pair(
      (sub + del + ins).toDouble() / ref.size.coerceAtLeast(1),
      "S=$sub D=$del I=$ins refWords=${ref.size}"
    )
  }

  @Test
  fun runLocalBenchmarkAcrossModelsAndConfigs() {
    // Host-JVM niceness: only run when the local native library exists.
    val so = File("/tmp/ahstudio-whisper-native/libah_whisper.so")
    val loadOk = so.isFile && WhisperNativeBridge.loadFromExplicitPath(so.absolutePath)
    println("BENCH-DIAG|soExists=${so.isFile}|libLoaded=${WhisperNativeBridge.isLoaded()}")
    assumeTrue("local libah_whisper.so not staged or not loadable", loadOk)

    assertTrue(fixturesDir.isDirectory || File("src/androidTest/assets/captions_bench").isDirectory)
    val benchDir = if (fixturesDir.isDirectory) fixturesDir else File("src/androidTest/assets/captions_bench")
    val gtFile = File(benchDir, "ground_truth.json")
    val arr = org.json.JSONArray(gtFile.readText())
    data class Fx(val id: String, val lang: String, val text: String, val pcm: FloatArray)
    val fixtures = (0 until arr.length()).map { i ->
      val o = arr.getJSONObject(i)
      Fx(o.getString("id"), o.getString("lang"), o.getString("text"), readWav(File(benchDir, o.getString("id") + ".wav")))
    }
    assertTrue(fixtures.size >= 10)

    data class Model(val name: String, val file: File)
    val assetRoot = sequenceOf(File("app/src/main/assets/captions/models"), File("src/main/assets/captions/models"))
      .first { it.isDirectory }
    val models = listOf("ggml-tiny-q5_1.bin", "ggml-base-q5_1.bin", "ggml-small-q5_1.bin")
      .map { n ->
        // prefer the bundled asset; fall back to /tmp/models (provisioned benchmark copies)
        File(assetRoot, n).takeIf { it.isFile } ?: File("/tmp/models/$n").takeIf { it.isFile }
      }
      .filterNotNull()
      .map { Model(it.name.removePrefix("ggml-").removeSuffix(".bin"), it) }
    assumeTrue("no GGML models staged", models.isNotEmpty())

    data class Cfg(val name: String, val beam: Int, val maxTokens: Int, val gain: Float)
    val configs = listOf(
      Cfg("legacy_pipeline", beam = 1, maxTokens = 96, gain = 8.0f),
      Cfg("new_pipeline", beam = 5, maxTokens = 0, gain = 2.0f),
    )

    val threads = Runtime.getRuntime().availableProcessors().coerceAtMost(6)
    println("BENCH-HEADER|host-jvm|fixtures=${fixtures.size}|threads=$threads")

    println("BENCH-DIAG|sysInfo=${WhisperNativeBridge.nativeSystemInfo()}")
    for (model in models) {
      println("BENCH-DIAG|init ${model.name} path=${model.file.absolutePath} bytes=${model.file.length()}")
      val ptr = WhisperNativeBridge.nativeInitFromFile(model.file.absolutePath)
      println("BENCH-DIAG|init ${model.name} -> ptr=$ptr")
      assumeTrue("model ${model.name} must initialize", ptr != 0L)
      try {
        for (cfg in configs) {
          val prep = AudioPreprocessor(maxGain = cfg.gain)
          var werSum = 0.0
          var infTotal = 0.0
          var audioTotal = 0.0
          for (fx in fixtures) {
            val feed = prep.process(AudioChunk(fx.pcm, 0L, 16_000)).samples
            val t0 = System.currentTimeMillis()
            val json = WhisperNativeBridge.nativeTranscribeEx(
              handlePtr = ptr, samples = feed, numThreads = threads,
              language = fx.lang, translate = false, wordTimestamps = true,
              maxSegmentChars = 0, beamSize = cfg.beam, maxTokens = cfg.maxTokens,
              progressCallback = null
            )
            val infMs = (System.currentTimeMillis() - t0).toDouble()
            val parsed = WhisperResultParser.parse(json, chunkOffsetUs = 0L)
            val hyp = parsed.segments.joinToString(" ") { it.text }
            val (w, detail) = wer(fx.text, hyp)
            werSum += w
            infTotal += infMs
            audioTotal += feed.size * 1000.0 / 16_000.0
            println(
              "BENCH|model=${model.name}|config=${cfg.name}|fixture=${fx.id}|lang=${fx.lang}" +
                "|wer=${"%.1f".format(w * 100)}|$detail|infMs=${infMs.toInt()}|hyp=${hyp.take(120)}"
            )
          }
          println(
            "BENCH-SUMMARY|model=${model.name}|config=${cfg.name}" +
              "|avgWer=${"%.1f".format(werSum / fixtures.size * 100)}" +
              "|avgRtf=${"%.2f".format(infTotal / audioTotal.coerceAtLeast(1.0))}|totalInfMs=${infTotal.toInt()}"
          )
        }
      } finally {
        WhisperNativeBridge.nativeFree(ptr)
      }
    }
  }
}
