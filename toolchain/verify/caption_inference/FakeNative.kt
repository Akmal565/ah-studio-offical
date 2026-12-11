// Host-only fake: exercises production Kotlin control flow, not real Whisper inference.
package com.ahstudio.captions.recognition.providers
import java.io.File
interface WhisperProgressCallback { fun onProgress(percent: Int) }
object WhisperNativeBridge {
  var calls = 0
  var failOnCall = 0
  var failLanguage = false
  @Volatile var cancelCalls = 0
  @Volatile var blockInference = false
  @Volatile var enteredInference = false
  fun isLoaded() = true
  fun ensureLoaded() = true
  fun nativeInitFromFile(modelPath: String) = 1L
  fun nativeCancel(handlePtr: Long) { cancelCalls++ }
  fun nativeFree(handlePtr: Long) {}
  fun nativeIsMultilingual(handlePtr: Long) = true
  fun nativeDetectLanguage(handlePtr: Long, samples: FloatArray, numThreads: Int): String {
    if (failLanguage) error("fake language detection error")
    return "ur"
  }
  fun nativeTranscribeEx(handlePtr: Long, samples: FloatArray, numThreads: Int, language: String, translate: Boolean, wordTimestamps: Boolean, maxSegmentChars: Int, beamSize: Int, maxTokens: Int, progressCallback: WhisperProgressCallback?) = "{}"
  fun nativeTranscribe(handlePtr: Long, samples: FloatArray, numThreads: Int, language: String, translate: Boolean, wordTimestamps: Boolean, maxSegmentChars: Int, progressCallback: WhisperProgressCallback?): String {
    calls++
    if (blockInference) {
      enteredInference = true
      while (cancelCalls == 0) Thread.sleep(5)
      error("fake native cancelled")
    }
    if (calls == failOnCall) error("fake native failure")
    progressCallback?.onProgress(50)
    return "{}"
  }
}
data class ParsedWord(val word: String, val startUs: Long, val endUs: Long, val confidence: Float)
data class ParsedSegment(val text: String, val startUs: Long, val endUs: Long, val words: List<ParsedWord>)
data class ParsedResult(val language: String, val segments: List<ParsedSegment>)
object WhisperResultParser {
  fun parse(rawJson: String, chunkOffsetUs: Long) = ParsedResult("ur", listOf(ParsedSegment("test", chunkOffsetUs, chunkOffsetUs + 1000, emptyList())))
}
object WhisperModelPackageValidator {
  fun isValidGgmlHeader(header: ByteArray, length: Int) = true
  fun hasValidGgmlMagic(file: File) = true
}
