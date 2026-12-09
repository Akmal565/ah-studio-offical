package com.ahstudio.captions.recognition.providers

import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred

/** Host-only fake; never included in the APK and never used as inference evidence. */
class OfflineWhisperSpeechEngine {
  val calls = AtomicInteger()
  var gate: CompletableDeferred<Unit>? = null
  var fail = false
  var deactivated = false
  suspend fun initializeVerifiedSmall() {
    calls.incrementAndGet()
    gate?.await()
    check(!fail) { "Native initialization failed" }
  }
  fun deactivateSmall() { deactivated = true }
  fun cancelActive() {}
}
object WhisperModelPackageValidator {
  const val EXPECTED_Q5_1_FTYPE = 2009
  @Volatile var valid = true
  data class Header(val nAudioLayer: Int, val nTextLayer: Int, val ftype: Int)
  data class Result(val isValidProductionMultilingualModel: Boolean, val header: Header?)
  fun verifyProductionModelFile(file: File, size: Long, sha: String): Result =
    Result(valid && file.length() == size, Header(12, 12, 2009))
}
