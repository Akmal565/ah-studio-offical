package com.ahstudio.captions.model

import android.content.Context
import com.ahstudio.captions.recognition.providers.OfflineWhisperSpeechEngine
import com.ahstudio.captions.recognition.providers.WhisperModelPackageValidator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files

/** Exercises the real manager state machine with explicitly fake platform/inference dependencies. */
class WhisperSmallManagerHostTest {
  private suspend fun await(manager: WhisperSmallModelManager, phase: WhisperSmallModelManager.Phase) {
    withTimeout(5_000) { while (manager.state.value.phase != phase) delay(10) }
  }
  private fun modelFile(): File = File(Files.createTempDirectory("small-manager").toFile(), "model.bin")
  private fun createSparseModel(file: File) {
    RandomAccessFile(file, "rw").use { it.setLength(WhisperSmallModelManager.MODEL_BYTES) }
  }

  @Test fun installedModelInitializesOnceAndRestartRechecksWithoutNetwork() = runBlocking {
    val file = modelFile(); createSparseModel(file)
    try {
      WhisperModelPackageValidator.valid = true
      val context = Context()
      val firstEngine = OfflineWhisperSpeechEngine()
      val first = WhisperSmallModelManager(context, firstEngine, file)
      first.ensureStarted(); await(first, WhisperSmallModelManager.Phase.READY)
      first.ensureStarted(); delay(50)
      assertEquals(1, firstEngine.calls.get())
      val secondEngine = OfflineWhisperSpeechEngine()
      val restarted = WhisperSmallModelManager(context, secondEngine, file)
      restarted.ensureStarted(); await(restarted, WhisperSmallModelManager.Phase.READY)
      assertEquals(1, secondEngine.calls.get())
      assertTrue(file.isFile)
    } finally { file.parentFile.deleteRecursively() }
  }

  @Test fun duplicateStartsAreCoalescedUntilInitializationCompletes() = runBlocking {
    val file = modelFile(); createSparseModel(file)
    try {
      WhisperModelPackageValidator.valid = true
      val engine = OfflineWhisperSpeechEngine().apply { gate = CompletableDeferred() }
      val manager = WhisperSmallModelManager(Context(), engine, file)
      repeat(10) { manager.ensureStarted() }
      await(manager, WhisperSmallModelManager.Phase.INITIALIZING)
      withTimeout(5_000) { while (engine.calls.get() == 0) delay(10) }
      repeat(10) { manager.ensureStarted() }
      assertEquals(1, engine.calls.get())
      engine.gate!!.complete(Unit)
      await(manager, WhisperSmallModelManager.Phase.READY)
    } finally { file.parentFile.deleteRecursively() }
  }

  @Test fun offlineAndCorruptModelFailWithoutPretendingReady() = runBlocking {
    val file = modelFile(); createSparseModel(file)
    try {
      WhisperModelPackageValidator.valid = false
      val engine = OfflineWhisperSpeechEngine()
      val manager = WhisperSmallModelManager(Context(), engine, file)
      manager.ensureStarted(); await(manager, WhisperSmallModelManager.Phase.FAILED)
      assertTrue(manager.state.value.message.contains("internet"))
      assertEquals(0, engine.calls.get()); assertFalse(file.exists())
    } finally { WhisperModelPackageValidator.valid = true; file.parentFile.deleteRecursively() }
  }

  @Test fun failedNativeInitializationIsNotReady() = runBlocking {
    val file = modelFile(); createSparseModel(file)
    try {
      WhisperModelPackageValidator.valid = true
      val engine = OfflineWhisperSpeechEngine().apply { fail = true }
      val manager = WhisperSmallModelManager(Context(), engine, file)
      manager.ensureStarted(); await(manager, WhisperSmallModelManager.Phase.FAILED)
      assertTrue(manager.state.value.message.contains("initialization failed"))
      assertEquals(1, engine.calls.get())
    } finally { file.parentFile.deleteRecursively() }
  }
  @Test fun cancellingInitializationDoesNotSetReady() = runBlocking {
    val file = modelFile(); createSparseModel(file)
    try {
      WhisperModelPackageValidator.valid = true
      val engine = OfflineWhisperSpeechEngine().apply { gate = CompletableDeferred() }
      val manager = WhisperSmallModelManager(Context(), engine, file)
      manager.ensureStarted(); await(manager, WhisperSmallModelManager.Phase.INITIALIZING)
      withTimeout(5_000) { while (engine.calls.get() == 0) delay(10) }
      manager.cancel(); await(manager, WhisperSmallModelManager.Phase.CANCELLED)
      assertTrue(engine.deactivated)
      assertTrue(file.isFile)
    } finally { file.parentFile.deleteRecursively() }
  }

  @Test fun unvalidatedMobileNetworkMayAttemptRealConnection() {
    assertTrue(mayAttemptModelDownload(android.net.NetworkCapabilities(internet = true, validated = false)))
    assertFalse(mayAttemptModelDownload(android.net.NetworkCapabilities(internet = false)))
    assertFalse(mayAttemptModelDownload(null))
  }

}
