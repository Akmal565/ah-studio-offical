package com.example

import android.app.Application
import android.util.Log
import com.example.domain.StudioAccountManager
import com.example.engine.NativeEngineLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class StudioApplication : Application() {
  companion object {
    lateinit var instance: StudioApplication
      private set

    /** Path of the persisted crash log (filesDir/last_crash.txt), or null when none. */
    var lastCrashLogPath: String? = null
      private set
  }

  private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  override fun onCreate() {
    super.onCreate()
    instance = this
    // FK-01/02/03: load persisted settings (theme, auto-save, notifications, language, quality)
    // before any UI or engine reads them - the toggles previously reset on every restart.
    com.example.domain.StudioPreferencesManager.init(this)
    // Color engine: engine object creation is cheap and stays synchronous so early
    // engineOrNull() callers never see null; the six bundled LUT files are ~135 bytes
    // each, so their asset copy is negligible as well.
    com.example.engine.color.ColorEngineHost.init(this)
    // Bundled Shapes/Elements library: asset bitmap cache for the panel grid
    // and the canvas renderer (original assets, no Firebase).
    com.example.ui.components.elements.ElementAssetCache.init(this)

    // Global safety uncaught exception handler. Two jobs:
    //  1. Persist every crash to filesDir/last_crash.txt so a crash the user saw can be
    //     diagnosed afterwards (stack trace, thread, app version).
    //  2. Keep background-thread crashes from hard-killing the process (zombie-recovery),
    //     while main-thread crashes still delegate to the platform handler because a dead
    //     main thread cannot be recovered from.
    val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
    Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
      lastCrashLogPath = try {
        val file = java.io.File(filesDir, "last_crash.txt")
        file.appendText(
          buildString {
            appendLine("=== ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())} ===")
            appendLine("thread: ${thread.name} | sdk: ${android.os.Build.VERSION.SDK_INT}")
            appendLine(Log.getStackTraceString(throwable))
          }
        )
        // Keep only the most recent crash segment to bound the file size.
        if (file.length() > 512 * 1024) {
          val text = file.readText()
          val lastStart = text.lastIndexOf("=== ")
          if (lastStart > 0) file.writeText(text.substring(lastStart))
        }
        file.absolutePath
      } catch (_: Throwable) {
        null
      }
      Log.e("StudioApplication", "Handled uncaught exception on thread: ${thread.name}: ${throwable.message}", throwable)
      if (thread == android.os.Looper.getMainLooper().thread) {
        defaultHandler?.uncaughtException(thread, throwable)
      }
    }

    // 2. Native library load moved OFF the critical launch path: System.loadLibrary
    //    links the .so synchronously and on mid-range devices that cost tens of
    //    milliseconds of main-thread time before the first frame. The Kotlin GPU
    //    pipeline covers rendering until it is ready, and NativeRenderBridge loads
    //    the library on demand (synchronized + idempotent) if it gets there first.
    appScope.launch(Dispatchers.IO) {
      try {
        NativeEngineLoader.loadLibrary()
      } catch (t: Throwable) {
        Log.w("StudioApplication", "Native library loader skipped/failed", t)
      }
    }

    // 3. Safe Asynchronous Studio Account & Template Library Initialization (off main thread)
    appScope.launch {
      try {
        StudioAccountManager.init(applicationContext)
      } catch (t: Throwable) {
        Log.w("StudioApplication", "StudioAccountManager init skipped/failed", t)
      }
      try {
        com.example.data.firebase.FirebaseTemplateManager.init(applicationContext)
      } catch (t: Throwable) {
        Log.w("StudioApplication", "FirebaseTemplateManager init skipped/failed", t)
      }
      try {
        // Load the local text-template catalog at app launch (packaged assets + installed
        // plugins), so templates are ready when the user taps Add Text.
        com.example.engine.text.registry.TextTemplateCatalog.ensureLoaded(applicationContext)
      } catch (t: Throwable) {
        Log.w("StudioApplication", "TextTemplateCatalog load skipped/failed", t)
      }
      try {
        com.example.data.repository.NotificationRepository.init(applicationContext)
      } catch (t: Throwable) {
        Log.w("StudioApplication", "NotificationRepository init skipped/failed", t)
      }
    }
  }
}
