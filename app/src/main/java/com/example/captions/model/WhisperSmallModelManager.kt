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

/**
 * App-process scoped, foreground-initiated download; after process death partial bytes resume on next open.
 *
 * The manager owns a model directory holding any [WhisperModelCatalog] variant. On every start it
 * first tries to adopt an already-installed, fully verified variant (size + SHA-256 + GGML header);
 * only when none is present does it download the catalogue default. An existing verified install
 * is therefore never re-downloaded, and the engine always loads exactly the verified file.
 */
class WhisperSmallModelManager(
  private val context: Context,
  private val engine: OfflineWhisperSpeechEngine,
  private val modelDir: File
) {
  enum class Phase { IDLE, CHECKING, DOWNLOADING, VERIFYING, INITIALIZING, READY, FAILED, CANCELLED }
  data class State(
    val phase: Phase = Phase.IDLE,
    val downloaded: Long = 0,
    val total: Long = WhisperModelCatalog.DEFAULT.bytes,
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
  @Volatile private var activeVariant: WhisperModelVariant = WhisperModelCatalog.DEFAULT

  private fun publish(state: State) {
    _state.value = state
    // Durable terminal status; actual bytes are recovered from the partial file after process death.
    if (state.phase in setOf(Phase.READY, Phase.FAILED, Phase.CANCELLED)) {
      prefs.edit().putString("last_phase", state.phase.name).putString("last_message", state.message).apply()
    }
  }

  /** Variant-specific integrity check: expected size, SHA-256, GGML magic, multilingual vocab, Small layer counts. */
  private fun verifyVariant(file: File, variant: WhisperModelVariant): Boolean {
    val result = WhisperModelPackageValidator.verifyProductionModelFile(file, variant.bytes, variant.sha256)
    return WhisperModelPackageValidator.isValidWhisperSmallVariant(result, variant.quantTag)
  }

  private fun fileFor(variant: WhisperModelVariant): File = File(modelDir, variant.fileName)

  private fun partialBytes(): Long {
    val variant = activeVariant
    return File(modelDir, variant.fileName + ".part").length().coerceAtMost(variant.bytes)
  }

  @Synchronized fun ensureStarted() {
    if (_state.value.phase == Phase.READY) return
    val currentJob = job
    if (currentJob != null && !currentJob.isCompleted) {
      if (_state.value.phase == Phase.FAILED || _state.value.phase == Phase.CANCELLED) {
        publish(State(phase = Phase.CHECKING, downloaded = partialBytes(), total = activeVariant.bytes))
        currentJob.invokeOnCompletion { ensureStarted() }
      }
      return
    }
    publish(State(phase = Phase.CHECKING, downloaded = partialBytes(), total = activeVariant.bytes))
    job = scope.launch {
      try {
        check(modelDir.isDirectory || modelDir.mkdirs()) { "Cannot create model storage directory." }
        // Adopt any already-installed, fully verified catalogue variant before touching the network.
        val installed = WhisperModelCatalog.resolveInstalled(
          WhisperModelCatalog.ALL,
          fileFor = { variant -> fileFor(variant).takeIf { it.isFile } },
          isAcceptable = { file, variant -> verifyVariant(file, variant) }
        )
        val variant = installed ?: WhisperModelCatalog.DEFAULT
        activeVariant = variant
        val modelFile = fileFor(variant)
        engine.attachModel(variant, modelFile)

        if (installed == null) {
          publish(State(phase = Phase.CHECKING, downloaded = 0, total = variant.bytes,
            message = "Preparing ${variant.displayName}…"))
          val checker: (File) -> Boolean = { file ->
            publish(
              State(
                phase = Phase.VERIFYING,
                downloaded = file.length().coerceAtMost(variant.bytes),
                total = variant.bytes,
                message = "Verifying model integrity (SHA-256)…"
              )
            )
            verifyVariant(file, variant)
          }
          val partial = File(modelDir, variant.fileName + ".part")
          // Validate a partial download left behind by a previous run before requesting network.
          var verifiedPartial = false
          if (partial.length() == variant.bytes) {
            if (checker(partial)) {
              check(partial.renameTo(modelFile)) { "Unable to install verified model." }
              verifiedPartial = true
            } else {
              check(partial.delete()) { "Cannot remove corrupt partial model." }
            }
          }
          if (!verifiedPartial) {
            // A corrupt full file must never survive into inference.
            if (modelFile.exists()) check(modelFile.delete()) { "Cannot remove corrupt Whisper Small model." }
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val capabilities = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
            check(mayAttemptModelDownload(capabilities)) {
              "No internet connection. Connect to Wi-Fi or mobile data and retry."
            }
            val metered = cm.isActiveNetworkMetered
            val downloader = WhisperModelDownload(variant.url, variant.bytes, checker,
              { modelDir.usableSpace })
            transfer = downloader
            downloader.install(modelFile, onRetry = { attempt, totalAttempts ->
              publish(State(Phase.DOWNLOADING, partialBytes(), variant.bytes, metered = metered,
                message = "Connection interrupted. Retrying ($attempt/$totalAttempts)…"))
            }) { done, total, speed ->
              publish(State(Phase.DOWNLOADING, done, total, speed, metered))
            }
            transfer = null
          }
        }

        currentCoroutineContext().ensureActive()
        publish(
          State(
            Phase.INITIALIZING,
            variant.bytes,
            variant.bytes,
            message = "Loading Whisper Small model…"
          )
        )
        engine.initializeVerifiedSmall { step ->
          // Sub-phase updates (memory load -> warmup inference) keep the install screen honest
          // during the multi-second native init; the panel already renders state.message.
          publish(_state.value.copy(phase = Phase.INITIALIZING, message = step))
        }
        currentCoroutineContext().ensureActive()
        publish(State(Phase.READY, variant.bytes, variant.bytes, message = "${variant.displayName} is ready."))
      } catch (e: CancellationException) {
        engine.deactivateSmall()
        publish(State(Phase.CANCELLED, partialBytes(), activeVariant.bytes, message = "Download cancelled. Partial data is kept for retry."))
      } catch (e: OutOfMemoryError) {
        engine.deactivateSmall()
        publish(State(Phase.FAILED, partialBytes(), activeVariant.bytes, message = "Not enough memory to initialize Whisper Small. Close other apps and retry."))
      } catch (e: Exception) {
        if (currentCoroutineContext()[Job]?.isCancelled == true) {
          engine.deactivateSmall()
          publish(State(Phase.CANCELLED, partialBytes(), activeVariant.bytes, message = "Download cancelled. Partial data is kept for retry."))
        } else {
          publish(State(Phase.FAILED, partialBytes(), activeVariant.bytes, message = e.message ?: "Whisper Small setup failed."))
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

  companion object {
    /** Variant-neutral display label (the panel shows the actual quantization via engine state messages). */
    const val MODEL_NAME = "Whisper Small (multilingual)"
  }
}
