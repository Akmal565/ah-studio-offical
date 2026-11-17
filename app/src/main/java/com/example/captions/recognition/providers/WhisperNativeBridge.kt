package com.ahstudio.captions.recognition.providers

import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Callback invoked from native `whisper.cpp` inference as segments/frames progress (0..100).
 */
interface WhisperProgressCallback {
  fun onProgress(percent: Int)
}

/**
 * Thin JNI facade over `libah_whisper.so` (`app/src/main/cpp/whisper_jni.cpp`).
 *
 * Uses `Any?` for the Android `AssetManager` argument so the JNI signature
 * `(Ljava/lang/Object;Ljava/lang/String;)J` works identically on Android NDK
 * and in standalone host JVM unit tests without requiring `android.jar` on the classpath.
 */
object WhisperNativeBridge {
  private val loaded = AtomicBoolean(false)
  private val loadAttempted = AtomicBoolean(false)

  fun ensureLoaded(): Boolean {
    if (loaded.get()) return true
    if (loadAttempted.compareAndSet(false, true)) {
      try {
        System.loadLibrary("ah_whisper")
        loaded.set(true)
      } catch (_: UnsatisfiedLinkError) {
        loaded.set(false)
      } catch (_: SecurityException) {
        loaded.set(false)
      }
    }
    return loaded.get()
  }

  /**
   * Explicit `.so` loader used by host JVM / CI verification harnesses where
   * `java.library.path` is not set at JVM launch.
   */
  fun loadFromExplicitPath(soPath: String): Boolean {
    if (loaded.get()) return true
    val file = File(soPath)
    if (!file.isFile) return false
    return try {
      System.load(file.absolutePath)
      loaded.set(true)
      loadAttempted.set(true)
      true
    } catch (_: Throwable) {
      false
    }
  }

  fun isLoaded(): Boolean = loaded.get()

  @JvmStatic
  external fun nativeInitFromAsset(assetManager: Any?, assetPath: String): Long

  @JvmStatic
  external fun nativeInitFromFile(modelPath: String): Long

  @JvmStatic
  external fun nativeCancel(handlePtr: Long)

  @JvmStatic
  external fun nativeFree(handlePtr: Long)

  @JvmStatic
  external fun nativeIsMultilingual(handlePtr: Long): Boolean

  @JvmStatic
  external fun nativeSystemInfo(): String

  @JvmStatic
  external fun nativeDetectLanguage(
    handlePtr: Long,
    samples: FloatArray,
    numThreads: Int
  ): String

  @JvmStatic
  external fun nativeTranscribe(
    handlePtr: Long,
    samples: FloatArray,
    numThreads: Int,
    language: String,
    translate: Boolean,
    wordTimestamps: Boolean,
    maxSegmentChars: Int,
    progressCallback: WhisperProgressCallback?
  ): String

  /**
   * Explicit decode-parameter variant used by the accuracy benchmark to reproduce legacy or
   * alternative decoding configurations on the SAME model and audio:
   * - [beamSize] > 1 selects whisper.cpp beam search with that width; 1 = legacy greedy.
   * - [maxTokens] caps decoded tokens per slice; 0 = no limit (the production default).
   * All quality guards (entropy / logprob / no-speech thresholds, temperature fallback,
   * script filters, artifact filters) stay active in both modes.
   */
  @JvmStatic
  external fun nativeTranscribeEx(
    handlePtr: Long,
    samples: FloatArray,
    numThreads: Int,
    language: String,
    translate: Boolean,
    wordTimestamps: Boolean,
    maxSegmentChars: Int,
    beamSize: Int,
    maxTokens: Int,
    progressCallback: WhisperProgressCallback?
  ): String
}

data class WhisperParsedWord(
  val word: String,
  val startUs: Long,
  val endUs: Long,
  val confidence: Float
)

data class WhisperParsedSegment(
  val text: String,
  val startUs: Long,
  val endUs: Long,
  val confidence: Float,
  val words: List<WhisperParsedWord>
)

data class WhisperParsedResult(
  val language: String,
  val segments: List<WhisperParsedSegment>
)

/**
 * Zero-dependency pure-Kotlin parser for the compact JSON emitted by `whisper_jni.cpp`.
 * Avoids `org.json.JSONObject` so unit tests run identically on plain JVM without Robolectric.
 */
object WhisperResultParser {

  fun parse(json: String, chunkOffsetUs: Long = 0L): WhisperParsedResult {
    if (json.isBlank()) return WhisperParsedResult("en", emptyList())
    val cursor = JsonCursor(json)
    cursor.skipWs()
    if (!cursor.consumeIf('{')) return WhisperParsedResult("en", emptyList())

    var language = "en"
    val segments = mutableListOf<WhisperParsedSegment>()

    while (!cursor.eof()) {
      cursor.skipWs()
      if (cursor.consumeIf('}')) break
      val key = cursor.readString() ?: break
      cursor.skipWs()
      if (!cursor.consumeIf(':')) break
      cursor.skipWs()
      when (key) {
        "language" -> language = cursor.readString()?.ifBlank { "en" } ?: "en"
        "segments" -> {
          if (cursor.consumeIf('[')) {
            while (!cursor.eof()) {
              cursor.skipWs()
              if (cursor.consumeIf(']')) break
              parseSegment(cursor, chunkOffsetUs)?.let { segments += it }
              cursor.skipWs()
              cursor.consumeIf(',')
            }
          } else {
            cursor.skipValue()
          }
        }
        else -> cursor.skipValue()
      }
      cursor.skipWs()
      cursor.consumeIf(',')
    }

    return WhisperParsedResult(language = language, segments = segments)
  }

  private fun parseSegment(cursor: JsonCursor, offsetUs: Long): WhisperParsedSegment? {
    cursor.skipWs()
    if (!cursor.consumeIf('{')) {
      cursor.skipValue()
      return null
    }
    var text = ""
    var startUs = 0L
    var endUs = 0L
    var confidence = 0.85f
    val words = mutableListOf<WhisperParsedWord>()

    while (!cursor.eof()) {
      cursor.skipWs()
      if (cursor.consumeIf('}')) break
      val key = cursor.readString() ?: break
      cursor.skipWs()
      if (!cursor.consumeIf(':')) break
      cursor.skipWs()
      when (key) {
        "text" -> text = cursor.readString()?.trim().orEmpty()
        "startUs" -> startUs = (cursor.readLong() ?: 0L) + offsetUs
        "endUs" -> endUs = (cursor.readLong() ?: 0L) + offsetUs
        "confidence" -> confidence = (cursor.readDouble() ?: 0.85).toFloat().coerceIn(0f, 1f)
        "words" -> {
          if (cursor.consumeIf('[')) {
            while (!cursor.eof()) {
              cursor.skipWs()
              if (cursor.consumeIf(']')) break
              parseWord(cursor, offsetUs)?.let { words += it }
              cursor.skipWs()
              cursor.consumeIf(',')
            }
          } else {
            cursor.skipValue()
          }
        }
        else -> cursor.skipValue()
      }
      cursor.skipWs()
      cursor.consumeIf(',')
    }

    if (text.isBlank()) return null
    if (startUs < 0L || endUs <= startUs) return null
    val safeEndUs = endUs
    return WhisperParsedSegment(
      text = text,
      startUs = startUs.coerceAtLeast(0L),
      endUs = safeEndUs,
      confidence = confidence,
      words = words
    )
  }

  private fun parseWord(cursor: JsonCursor, offsetUs: Long): WhisperParsedWord? {
    cursor.skipWs()
    if (!cursor.consumeIf('{')) {
      cursor.skipValue()
      return null
    }
    var word = ""
    var startUs = 0L
    var endUs = 0L
    var confidence = 0.85f

    while (!cursor.eof()) {
      cursor.skipWs()
      if (cursor.consumeIf('}')) break
      val key = cursor.readString() ?: break
      cursor.skipWs()
      if (!cursor.consumeIf(':')) break
      cursor.skipWs()
      when (key) {
        "word", "text" -> word = cursor.readString()?.trim().orEmpty()
        "startUs" -> startUs = (cursor.readLong() ?: 0L) + offsetUs
        "endUs" -> endUs = (cursor.readLong() ?: 0L) + offsetUs
        "confidence" -> confidence = (cursor.readDouble() ?: 0.85).toFloat().coerceIn(0f, 1f)
        else -> cursor.skipValue()
      }
      cursor.skipWs()
      cursor.consumeIf(',')
    }

    if (word.isBlank()) return null
    val safeStart = startUs.coerceAtLeast(0L)
    if (startUs < 0L || endUs <= safeStart) return null
    val safeEnd = endUs
    return WhisperParsedWord(
      word = word,
      startUs = safeStart,
      endUs = safeEnd,
      confidence = confidence
    )
  }

  private class JsonCursor(private val src: String) {
    private var idx = 0

    fun eof(): Boolean = idx >= src.length

    fun skipWs() {
      while (idx < src.length && src[idx].isWhitespace()) idx++
    }

    fun consumeIf(ch: Char): Boolean {
      if (idx < src.length && src[idx] == ch) {
        idx++
        return true
      }
      return false
    }

    fun readString(): String? {
      skipWs()
      if (idx >= src.length || src[idx] != '"') return null
      idx++
      val sb = StringBuilder()
      while (idx < src.length) {
        val c = src[idx++]
        if (c == '"') return sb.toString()
        if (c == '\\' && idx < src.length) {
          when (val esc = src[idx++]) {
            '"' -> sb.append('"')
            '\\' -> sb.append('\\')
            '/' -> sb.append('/')
            'b' -> sb.append('\b')
            'f' -> sb.append('\u000C')
            'n' -> sb.append('\n')
            'r' -> sb.append('\r')
            't' -> sb.append('\t')
            'u' -> {
              if (idx + 4 <= src.length) {
                val code = src.substring(idx, idx + 4).toIntOrNull(16)
                if (code != null) sb.append(code.toChar())
                idx += 4
              }
            }
            else -> sb.append(esc)
          }
        } else {
          sb.append(c)
        }
      }
      return sb.toString()
    }

    fun readLong(): Long? = readNumberToken()?.toDoubleOrNull()?.toLong()

    fun readDouble(): Double? = readNumberToken()?.toDoubleOrNull()

    private fun readNumberToken(): String? {
      skipWs()
      val start = idx
      while (idx < src.length) {
        val c = src[idx]
        if (c in '0'..'9' || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E') {
          idx++
        } else {
          break
        }
      }
      return if (idx > start) src.substring(start, idx) else null
    }

    fun skipValue() {
      skipWs()
      if (idx >= src.length) return
      when (src[idx]) {
        '"' -> { readString() }
        '{' -> {
          idx++
          var depth = 1
          while (idx < src.length && depth > 0) {
            when (src[idx]) {
              '"' -> { readString(); continue }
              '{' -> depth++
              '}' -> depth--
            }
            idx++
          }
        }
        '[' -> {
          idx++
          var depth = 1
          while (idx < src.length && depth > 0) {
            when (src[idx]) {
              '"' -> { readString(); continue }
              '[' -> depth++
              ']' -> depth--
            }
            idx++
          }
        }
        else -> {
          while (idx < src.length && src[idx] !in charArrayOf(',', '}', ']')) idx++
        }
      }
    }
  }
}

/**
 * Pure-Kotlin GGML model & APK uncompressed asset packaging verifier.
 *
 * Used by both `OfflineWhisperSpeechEngine` at runtime and CI/APK verification suites to guarantee:
 * 1. Bundled or imported `.bin` models start with a valid GGML magic header (`0x67676d6c` `"lmgg"`).
 * 2. Any built `.apk` archive packages `assets/captions/models/<model>.bin` as `ZipEntry.STORED`
 *    (`method == 0`, uncompressed) so Android `AAssetManager` can stream/mmap directly from the APK.
 */
object WhisperModelPackageValidator {

  const val ASSET_MODELS_REL_PATH = "captions/models"
  const val APK_MODELS_PREFIX = "assets/captions/models/"
  const val AAB_MODELS_PREFIX = "base/assets/captions/models/"
  const val DEFAULT_BUNDLED_MODEL_NAME = "ggml-tiny-q5_1.bin"
  const val EXPECTED_BUNDLED_MODEL_BYTES = 32_152_673L
  const val EXPECTED_BUNDLED_MODEL_SHA256 =
    "798b1aa609b93763b7bcffec46b1ecad4fb87a0bcc2a4f0934554476b9207d9e"
  const val EXPECTED_MULTILINGUAL_VOCAB_SIZE = 51_865
  const val EXPECTED_Q5_1_FTYPE = 2009
  const val GGML_MAGIC_LE = 0x67676d6c

  /**
   * Exactly ONE model ships in the app — the original multilingual `ggml-tiny-q5_1.bin`
   * (31 MB, q5_1). Earlier builds bundled base/small copies and accepted user-imported
   * `.bin` files, which pushed the APK to ~350 MB; per product decision the app now
   * always boots this single lightweight model and no other candidate is recognized.
   */
  val BUNDLED_MODEL_CANDIDATES = listOf(DEFAULT_BUNDLED_MODEL_NAME)

  data class GgmlWhisperHeader(
    val magic: Int,
    val nVocab: Int,
    val nAudioCtx: Int,
    val nAudioState: Int,
    val nAudioHead: Int,
    val nAudioLayer: Int,
    val nTextCtx: Int,
    val nTextState: Int,
    val nTextHead: Int,
    val nTextLayer: Int,
    val nMels: Int,
    val ftype: Int
  ) {
    val isValidMagic: Boolean get() = magic == GGML_MAGIC_LE
    // English-only .en models have n_vocab == 51864; 99-language multilingual models have >= 51865!
    val isMultilingual: Boolean get() = nVocab >= EXPECTED_MULTILINGUAL_VOCAB_SIZE
  }

  data class ModelFileVerification(
    val exists: Boolean,
    val sizeBytes: Long,
    val sha256Hex: String,
    val header: GgmlWhisperHeader?,
    val matchesExpectedSize: Boolean,
    val matchesExpectedSha256: Boolean
  ) {
    val isValidProductionMultilingualModel: Boolean
      get() = exists &&
        header != null &&
        header.isValidMagic &&
        header.isMultilingual &&
        matchesExpectedSize &&
        matchesExpectedSha256
  }

  data class ApkModelInspection(
    val found: Boolean,
    val entryName: String?,
    val uncompressedBytes: Long,
    val isStoredUncompressed: Boolean,
    val hasValidGgmlMagic: Boolean,
    val isMultilingualHeader: Boolean = false,
    val nVocab: Int = 0,
    val ftype: Int = 0,
    val sha256Hex: String = ""
  )

  fun computeSha256Hex(stream: java.io.InputStream): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    while (true) {
      val read = stream.read(buffer)
      if (read <= 0) break
      digest.update(buffer, 0, read)
    }
    return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
  }

  fun computeSha256Hex(file: java.io.File): String {
    if (!file.isFile) return ""
    return file.inputStream().buffered().use { computeSha256Hex(it) }
  }

  fun parseGgmlHeader(bytes: ByteArray, length: Int = bytes.size): GgmlWhisperHeader? {
    if (length < 48 || bytes.size < 48) return null
    val buf = java.nio.ByteBuffer.wrap(bytes, 0, 48).order(java.nio.ByteOrder.LITTLE_ENDIAN)
    return GgmlWhisperHeader(
      magic = buf.int,
      nVocab = buf.int,
      nAudioCtx = buf.int,
      nAudioState = buf.int,
      nAudioHead = buf.int,
      nAudioLayer = buf.int,
      nTextCtx = buf.int,
      nTextState = buf.int,
      nTextHead = buf.int,
      nTextLayer = buf.int,
      nMels = buf.int,
      ftype = buf.int
    )
  }

  fun verifyProductionModelFile(
    file: java.io.File,
    expectedBytes: Long = EXPECTED_BUNDLED_MODEL_BYTES,
    expectedSha256: String = EXPECTED_BUNDLED_MODEL_SHA256
  ): ModelFileVerification {
    if (!file.isFile) {
      return ModelFileVerification(
        exists = false,
        sizeBytes = 0L,
        sha256Hex = "",
        header = null,
        matchesExpectedSize = false,
        matchesExpectedSha256 = false
      )
    }
    val headerBytes = ByteArray(48)
    val read = file.inputStream().use { it.read(headerBytes) }
    val header = parseGgmlHeader(headerBytes, read)
    val sha = computeSha256Hex(file)
    val sz = file.length()
    return ModelFileVerification(
      exists = true,
      sizeBytes = sz,
      sha256Hex = sha,
      header = header,
      matchesExpectedSize = (sz == expectedBytes),
      matchesExpectedSha256 = sha.equals(expectedSha256, ignoreCase = true)
    )
  }

  fun isValidGgmlHeader(header: ByteArray, length: Int = header.size): Boolean {
    if (length < 4 || header.size < 4) return false
    val b0 = header[0].toInt() and 0xFF
    val b1 = header[1].toInt() and 0xFF
    val b2 = header[2].toInt() and 0xFF
    val b3 = header[3].toInt() and 0xFF
    // Little-endian 0x67676d6c ('l','m','g','g') or big-endian 'g','g','m'/'j'/'f'
    return (b0 == 0x6C && b1 == 0x6D && b2 == 0x67 && b3 == 0x67) ||
      (b0 == 0x67 && b1 == 0x67 && (b2 == 0x6D || b2 == 0x6A || b2 == 0x66))
  }

  fun hasValidGgmlMagic(file: java.io.File): Boolean {
    if (!file.isFile || file.length() < 8L) return false
    return runCatching {
      val header = ByteArray(4)
      val n = file.inputStream().use { it.read(header) }
      isValidGgmlHeader(header, n)
    }.getOrDefault(false)
  }

  fun inspectApkArchive(apkFile: java.io.File, computeChecksum: Boolean = false): ApkModelInspection =
    inspectZipModelArchive(apkFile, APK_MODELS_PREFIX, computeChecksum)

  fun inspectAabArchive(aabFile: java.io.File, computeChecksum: Boolean = false): ApkModelInspection =
    inspectZipModelArchive(aabFile, AAB_MODELS_PREFIX, computeChecksum)

  private fun inspectZipModelArchive(
    archiveFile: java.io.File,
    prefix: String,
    computeChecksum: Boolean
  ): ApkModelInspection {
    if (!archiveFile.isFile) {
      return ApkModelInspection(
        found = false,
        entryName = null,
        uncompressedBytes = 0L,
        isStoredUncompressed = false,
        hasValidGgmlMagic = false
      )
    }
    java.util.zip.ZipFile(archiveFile).use { zip ->
      val candidatePaths = BUNDLED_MODEL_CANDIDATES.map { "$prefix$it" }
      val entry = candidatePaths.firstNotNullOfOrNull { zip.getEntry(it) }
        ?: zip.entries().asSequence().firstOrNull { e ->
          !e.isDirectory &&
            e.name.startsWith(prefix) &&
            (e.name.endsWith(".bin", ignoreCase = true) || e.name.endsWith(".ggml", ignoreCase = true))
        }
        ?: return ApkModelInspection(
          found = false,
          entryName = null,
          uncompressedBytes = 0L,
          isStoredUncompressed = false,
          hasValidGgmlMagic = false
        )

      val headerBytes = ByteArray(48)
      val read = zip.getInputStream(entry).use { it.read(headerBytes) }
      val parsed = parseGgmlHeader(headerBytes, read)
      val sha = if (computeChecksum) {
        zip.getInputStream(entry).buffered().use { computeSha256Hex(it) }
      } else {
        ""
      }
      return ApkModelInspection(
        found = true,
        entryName = entry.name,
        uncompressedBytes = entry.size,
        isStoredUncompressed = (entry.method == java.util.zip.ZipEntry.STORED),
        hasValidGgmlMagic = isValidGgmlHeader(headerBytes, read),
        isMultilingualHeader = parsed?.isMultilingual == true,
        nVocab = parsed?.nVocab ?: 0,
        ftype = parsed?.ftype ?: 0,
        sha256Hex = sha
      )
    }
  }
}
