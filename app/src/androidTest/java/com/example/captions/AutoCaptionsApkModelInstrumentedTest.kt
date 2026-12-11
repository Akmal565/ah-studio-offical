package com.example.captions

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ahstudio.captions.android.CaptionsGraph
import com.ahstudio.captions.recognition.providers.OfflineWhisperSpeechEngine
import com.ahstudio.captions.recognition.providers.WhisperNativeBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** APK ships native runtime but no caption weights; Small is installed separately. */
@RunWith(AndroidJUnit4::class)
class AutoCaptionsApkModelInstrumentedTest {
  @Test
  fun apkContainsNoCaptionModelAndRegistersOnlySmall() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    assertTrue("libah_whisper.so must load on target ABI", WhisperNativeBridge.ensureLoaded())
    val modelFiles = context.assets.list("captions/models")?.toList().orEmpty()
    assertTrue("Caption model weights should not be bundled: $modelFiles",
      modelFiles.none { it.endsWith(".bin", ignoreCase = true) || it.endsWith(".ggml", ignoreCase = true) })
    val providers = CaptionsGraph.get(context).registry.providers()
    assertEquals(listOf(OfflineWhisperSpeechEngine.SMALL_PROVIDER_ID), providers.map { it.id })
  }
}
