import com.ahstudio.captions.audio.SpeechRegion
import com.ahstudio.captions.core.errors.CaptionEngineException
import com.ahstudio.captions.recognition.RecognitionOptions
import com.ahstudio.captions.recognition.RecognitionProgress
import com.ahstudio.captions.recognition.providers.OfflineWhisperSpeechEngine
import com.ahstudio.captions.recognition.providers.WhisperNativeBridge
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.io.File

fun main() = runBlocking {
  val file = File.createTempFile("fake-small", ".bin")
  try {
    val engine = OfflineWhisperSpeechEngine(file)
    engine.initializeVerifiedSmall()
    val samples = FloatArray(16_000 * 15)
    val regions = listOf(SpeechRegion(1_000_000, 2_000_000), SpeechRegion(10_000_000, 11_000_000))
    val progress = mutableListOf<RecognitionProgress>()
    val result = engine.transcribePreloadedPcm(samples, 16_000, regions, RecognitionOptions("auto")) { progress.add(it) }
    check(result.utterances.size == 2 && result.languageTag == "ur")
    check(progress.first().fraction == 0f && progress.first().stage.contains("Detecting"))
    check(progress.any { it.stage.contains("section 1/2") } && progress.any { it.stage.contains("section 2/2") })
    check(progress.zipWithNext().all { (a,b) -> a.fraction <= b.fraction })
    check(progress.last().fraction == 1f)
    WhisperNativeBridge.calls = 0
    WhisperNativeBridge.failOnCall = 2
    val failedProgress = mutableListOf<RecognitionProgress>()
    val failure = runCatching { engine.transcribePreloadedPcm(samples, 16_000, regions, RecognitionOptions("ur")) { failedProgress.add(it) } }.exceptionOrNull()
    check(failure is CaptionEngineException.RecognitionFailed && failure.message!!.contains("section 2/2"))
    check(failedProgress.none { it.fraction >= 1f })
    WhisperNativeBridge.failLanguage = true
    val langFailure = runCatching { engine.transcribePreloadedPcm(samples, 16_000, regions, RecognitionOptions("auto")) {} }.exceptionOrNull()
    check(langFailure is CaptionEngineException.RecognitionFailed && langFailure.message!!.contains("Language detection failed"))
    WhisperNativeBridge.failLanguage = false
    WhisperNativeBridge.failOnCall = 0
    WhisperNativeBridge.blockInference = true
    val job = async(Dispatchers.Default) {
      engine.transcribePreloadedPcm(samples, 16_000, regions, RecognitionOptions("ur")) {}
    }
    withTimeout(2_000) { while (!WhisperNativeBridge.enteredInference) delay(5) }
    job.cancel()
    engine.cancelActive() // Same combination used by the panel's explicit Cancel button.
    runCatching { job.await() }
    check(job.isCancelled && WhisperNativeBridge.cancelCalls > 0)
    println("Provider fake-native tests passed: progress, later-slice failure, language-probe failure, explicit cancellation")
  } finally { file.delete() }
}
