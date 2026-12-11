package com.ahstudio.captions.model

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.ahstudio.captions.recognition.providers.OfflineWhisperSpeechEngine
import com.ahstudio.captions.recognition.providers.WhisperModelPackageValidator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File

// VALIDATED relies on Android's separate network-probe service, which some working
// mobile/VPN networks block. Attempt the real HTTPS request when INTERNET is present;
// its result, not the probe, determines whether the download succeeds.
internal fun mayAttemptModelDownload(capabilities: NetworkCapabilities?): Boolean =
  capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true

/** App-process scoped, foreground-initiated download; after process death partial bytes resume on next open. */
class WhisperSmallModelManager(
  private val context: Context,
  private val engine: OfflineWhisperSpeechEngine,
  private val modelFile: File
) {
  enum class Phase { IDLE, CHECKING, DOWNLOADING, VERIFYING, INITIALIZING, READY, FAILED, CANCELLED }
  data class State(
    val phase: Phase = Phase.IDLE,
    val downloaded: Long = 0,
    val total: Long = MODEL_BYTES,
    val bytesPerSecond: Double = 0.0,
    val metered: Boolean = false,
    val message: String = ""
  )

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val prefs = context.getSharedPreferences("whisper_small_install", Context.MODE_PRIVATE)
  private val _state = MutableStateFlow(State(message = prefs.getString("last_message", "") ?: ""))
  val state: StateFlow<State> = _state
  private var job: Job? = null
  @Volatile private var transfer: WhisperModelDownload? = null
  private fun publish(state: State) {
    _state.value = state
    // Durable terminal status; actual bytes are recovered from the partial file after process death.
    if (state.phase in setOf(Phase.READY, Phase.FAILED, Phase.CANCELLED)) {
      prefs.edit().putString("last_phase", state.phase.name).putString("last_message", state.message).apply()
    }
  }

  @Synchronized fun ensureStarted() {
    if (_state.value.phase == Phase.READY) return
    val currentJob = job
    if (currentJob != null && !currentJob.isCompleted) {
      if (_state.value.phase == Phase.FAILED || _state.value.phase == Phase.CANCELLED) {
        publish(State(phase = Phase.CHECKING, downloaded = partialBytes()))
        currentJob.invokeOnCompletion { ensureStarted() }
      }
      return
    }
    publish(State(phase = Phase.CHECKING, downloaded = partialBytes()))
    job = scope.launch {
      try {
        check(modelFile.parentFile?.let { it.isDirectory || it.mkdirs() } == true) { "Cannot create model storage directory." }
        val checker: (File) -> Boolean = { file ->
          publish(_state.value.copy(phase = Phase.VERIFYING, bytesPerSecond = 0.0))
          val result = WhisperModelPackageValidator.verifyProductionModelFile(file, MODEL_BYTES, MODEL_SHA256)
          result.isValidWhisperSmallQ51
        }
        // Validate an installed model before requesting network or storage.
        var installed = modelFile.isFile && checker(modelFile)
        if (!installed && modelFile.exists()) check(modelFile.delete()) { "Cannot remove corrupt Whisper Small model." }
        val partial = File(modelFile.parentFile, modelFile.name + ".part")
        // Recover a complete verified download after process death, even while offline.
        if (!installed && partial.length() == MODEL_BYTES) {
          if (checker(partial)) {
            check(partial.renameTo(modelFile)) { "Unable to install verified model." }
            installed = true
          } else {
            check(partial.delete()) { "Cannot remove corrupt partial model." }
          }
        }
        if (!installed) {
          val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
          val capabilities = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
          check(mayAttemptModelDownload(capabilities)) {
            "No internet connection. Connect to Wi-Fi or mobile data and retry."
          }
          val metered = cm.isActiveNetworkMetered
          val downloader = WhisperModelDownload(MODEL_URL, MODEL_BYTES, checker, { modelFile.parentFile?.usableSpace ?: 0L })
          transfer = downloader
          downloader.install(modelFile, onRetry = { attempt, totalAttempts ->
            publish(State(Phase.DOWNLOADING, partialBytes(), MODEL_BYTES, metered = metered,
              message = "Connection interrupted. Retrying ($attempt/$totalAttempts)…"))
          }) { done, total, speed ->
            publish(State(Phase.DOWNLOADING, done, total, speed, metered))
          }
          transfer = null
        }
        currentCoroutineContext().ensureActive()
        publish(State(Phase.INITIALIZING, MODEL_BYTES, MODEL_BYTES, message = "Loading model and checking native inference…"))
        engine.initializeVerifiedSmall()
        currentCoroutineContext().ensureActive()
        publish(State(Phase.READY, MODEL_BYTES, MODEL_BYTES, message = "Whisper Small is ready."))
      } catch (e: CancellationException) {
        engine.deactivateSmall()
        publish(State(Phase.CANCELLED, partialBytes(), message = "Download cancelled. Partial data is kept for retry."))
      } catch (e: OutOfMemoryError) {
        engine.deactivateSmall()
        publish(State(Phase.FAILED, partialBytes(), message = "Not enough memory to initialize Whisper Small. Close other apps and retry."))
      } catch (e: Exception) {
        if (currentCoroutineContext()[Job]?.isCancelled == true) {
          engine.deactivateSmall()
          publish(State(Phase.CANCELLED, partialBytes(), message = "Download cancelled. Partial data is kept for retry."))
        } else {
          publish(State(Phase.FAILED, partialBytes(), message = e.message ?: "Whisper Small setup failed."))
        }
      } finally { transfer = null }
    }
  }

  @Synchronized fun cancel() {
    val activeTransfer = transfer
    job?.cancel()
    if (_state.value.phase == Phase.INITIALIZING) engine.cancelActive()
    // HttpURLConnection.disconnect may wait for a blocked read; never do that on the UI thread.
    if (activeTransfer != null) scope.launch { activeTransfer.interrupt() }
  }

  private fun partialBytes() = File(modelFile.parentFile, modelFile.name + ".part").length().coerceAtMost(MODEL_BYTES)

  companion object {
    const val MODEL_NAME = "Whisper Small Q5_1 (multilingual)"
    const val MODEL_BYTES = 190_085_487L
    const val MODEL_SHA256 = "ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb"
    const val MODEL_URL = "https://huggingface.co/ggerganov/whisper.cpp/resolve/5359861c739e955e79d9a303bcbc70fb988958b1/ggml-small-q5_1.bin"
    const val MODEL_FILE_NAME = "ggml-small-q5_1.bin"
  }
}
