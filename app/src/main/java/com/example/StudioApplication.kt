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
    //  2. Surface EVERY uncaught exception through the platform handler. XC-08: the old handler
    //     swallowed background-thread crashes ("zombie-recovery"): the process survived with
    //     half-torn engines (an export dying mid-mux, a GPU render thread gone) and the
    //     watchdogs then hung or misreported - silent corruption instead of a visible failure.
    //     Main-thread crashes always delegated (a dead main thread cannot be recovered from);
    //     background-thread crashes now do too, so the user gets the standard crash flow and
    //     the process restarts cleanly. The persistence above still carries the full stack for
    //     diagnosis. The one known recoverable case has its own dedicated, honest mechanism:
    //     RetouchDetectionCanary (previous native death during ML analysis -> box fallback).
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
      Log.e("StudioApplication", "Uncaught exception on thread: ${thread.name}: ${throwable.message}", throwable)
      // XC-08: propagate on every thread - background crashes must surface, not be swallowed.
      defaultHandler?.uncaughtException(thread, throwable)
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

    // 3. XC-09 relink-on-load for the exported-videos library. Records written by earlier builds
    //    are backed by purgeable cacheDir files, so a storage-pressure purge silently emptied the
    //    library (row kept, media gone). At launch: every record whose backing file no longer
    //    exists is relinked to its surviving copy in the public gallery folder (Movies/VideoStudio,
    //    matched by the recorded file size and verified on copy), and the repaired path is
    //    persisted. Unreferenced backing-store files older than a day (deleted rows, or files a
    //    failed run left behind) are garbage-collected - a file written seconds ago belongs to a
    //    save in progress and is never touched.
    appScope.launch(Dispatchers.IO) {
      try {
        val dao = com.example.data.local.AppDatabase.getDatabase(applicationContext).exportedVideoDao()
        val records = dao.getExportedVideosOnce()
        var relinked = 0
        for (record in records) {
          val repaired = com.example.engine.media.GalleryMediaSaver.relinkExportedVideo(
            applicationContext, record.filePath, record.fileSizeBytes, record.timestamp
          )
          if (repaired != null) {
            dao.updateExportedVideoPath(record.id, repaired.absolutePath)
            relinked++
          }
        }
        if (relinked > 0) {
          Log.i("StudioApplication", "Relinked $relinked exported video(s) to their gallery copies")
        }
        val referencedPaths = dao.getExportedVideosOnce()
          .map { java.io.File(it.filePath).canonicalPath }
          .toHashSet()
        val orphanAgeMs = 24 * 60 * 60 * 1000L
        val removed = com.example.engine.media.GalleryMediaSaver.libraryBackingDir(applicationContext)
          .listFiles()
          ?.count { file ->
            file.isFile &&
              file.canonicalPath !in referencedPaths &&
              System.currentTimeMillis() - file.lastModified() > orphanAgeMs &&
              file.delete()
          } ?: 0
        if (removed > 0) {
          Log.i("StudioApplication", "Removed $removed unreferenced export backing file(s)")
        }
      } catch (t: Throwable) {
        Log.w("StudioApplication", "Exported-library relink pass skipped", t)
      }
    }

    // 4. Safe Asynchronous Studio Account & Template Library Initialization (off main thread)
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
