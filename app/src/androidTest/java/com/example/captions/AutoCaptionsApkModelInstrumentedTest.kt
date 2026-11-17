package com.example.captions

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ahstudio.captions.android.CaptionsGraph
import com.ahstudio.captions.recognition.ProviderAvailability
import com.ahstudio.captions.recognition.providers.OfflineWhisperSpeechEngine
import com.ahstudio.captions.recognition.providers.WhisperModelPackageValidator
import com.ahstudio.captions.recognition.providers.WhisperNativeBridge
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Installed-APK model packaging & native GGML initialization instrumented verification:
 * 1. `libah_whisper.so` loads cleanly on the target Android ABI (`arm64-v8a` / `armeabi-v7a` / `x86_64`).
 * 2. `assets/captions/models/ggml-tiny-q5_1.bin` is packaged uncompressed (`ZipEntry.STORED`) so
 *    `AssetManager.openFd(...)` succeeds with exact byte size (`32,152,673`).
 * 3. SHA-256 checksum matches `798b1aa609b93763b7bcffec46b1ecad4fb87a0bcc2a4f0934554476b9207d9e`
 *    and the 48-byte GGML header parses `magic = 0x67676d6c`, `n_vocab = 51865` (99-language multilingual),
 *    `ftype = 2009` (`q5_1`).
 * 4. `WhisperNativeBridge.nativeInitFromAsset(...)` initializes a live native `whisper_context`
 *    directly from APK assets (`nativeIsMultilingual == true`) and `OfflineWhisperSpeechEngine.prewarm()` succeeds.
 */
@RunWith(AndroidJUnit4::class)
class AutoCaptionsApkModelInstrumentedTest {

  @Test
  fun bundledWhisperModelExistsUncompressedMatchesChecksumAndInitializesGgmlInInstalledApk() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    assertTrue("libah_whisper.so must load on target ABI", WhisperNativeBridge.ensureLoaded())

    val assets = context.assets
    val modelFiles = assets.list(OfflineWhisperSpeechEngine.ASSET_MODELS_DIR)?.toList().orEmpty()
    assertTrue(
      "Installed APK must bundle ${WhisperModelPackageValidator.DEFAULT_BUNDLED_MODEL_NAME} (found: $modelFiles)",
      WhisperModelPackageValidator.DEFAULT_BUNDLED_MODEL_NAME in modelFiles
    )

    val assetPath =
      "${OfflineWhisperSpeechEngine.ASSET_MODELS_DIR}/${WhisperModelPackageValidator.DEFAULT_BUNDLED_MODEL_NAME}"

    // openFd throws FileNotFoundException if the asset was compressed instead of ZipEntry.STORED!
    assets.openFd(assetPath).use { afd ->
      assertEquals(
        "Bundled ggml-tiny-q5_1.bin must have exact uncompressed byte size",
        WhisperModelPackageValidator.EXPECTED_BUNDLED_MODEL_BYTES,
        afd.length
      )
    }

    val headerBytes = ByteArray(48)
    val readHeader = assets.open(assetPath).use { it.read(headerBytes) }
    val header = WhisperModelPackageValidator.parseGgmlHeader(headerBytes, readHeader)
    assertNotNull("Bundled GGML 48-byte header must parse", header)
    assertTrue("GGML magic must be 0x67676d6c", header!!.isValidMagic)
    assertTrue("Bundled model must be 99-language multilingual (n_vocab >= 51865)", header.isMultilingual)
    assertEquals(WhisperModelPackageValidator.EXPECTED_MULTILINGUAL_VOCAB_SIZE, header.nVocab)
    assertEquals(WhisperModelPackageValidator.EXPECTED_Q5_1_FTYPE, header.ftype)

    val actualSha256 = assets.open(assetPath).buffered().use {
      WhisperModelPackageValidator.computeSha256Hex(it)
    }
    assertEquals(
      "Bundled ggml-tiny-q5_1.bin SHA-256 checksum mismatch",
      WhisperModelPackageValidator.EXPECTED_BUNDLED_MODEL_SHA256,
      actualSha256
    )

    // Verify native AAssetManager zero-copy GGML model initialization & multilingual flag
    val nativeHandle = WhisperNativeBridge.nativeInitFromAsset(assets, assetPath)
    assertTrue("nativeInitFromAsset must initialize a non-zero whisper_context handle", nativeHandle != 0L)
    try {
      assertTrue(
        "nativeIsMultilingual must return true for bundled ggml-tiny-q5_1.bin",
        WhisperNativeBridge.nativeIsMultilingual(nativeHandle)
      )
    } finally {
      WhisperNativeBridge.nativeFree(nativeHandle)
    }

    val graph = CaptionsGraph.get(context)
    assertTrue(
      "OfflineWhisperSpeechEngine must report Available on installed APK",
      graph.offlineWhisper.refreshAvailability() is ProviderAvailability.Available
    )
    val prewarmed = runBlocking { graph.offlineWhisper.prewarm() }
    assertTrue("OfflineWhisperSpeechEngine.prewarm() must succeed offline", prewarmed)
  }
}
