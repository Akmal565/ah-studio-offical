package com.example.diagnostics

import com.example.StudioApplication
import java.io.File

/**
 * Tiny on-device crash-diagnosis store for builds that have no crash-reporting backend
 * (Firebase/Crashlytics was deliberately removed). It serves two jobs when a user reports
 * "the app crashes" and cannot run adb/logcat:
 *
 *  1. Crash text: the global UncaughtExceptionHandler in [StudioApplication] already
 *     appends every Java crash to filesDir/last_crash.txt. [readCrashReport] surfaces it
 *     for the in-app "Crash Report" dialog (Home screen) with Share/Copy actions.
 *  2. Breadcrumbs: short ordered lifecycle markers ("editor_open", "engine_timeline_ok", ...)
 *     written as the user navigates. If a crash is NOT caught by the Java handler (native
 *     SIGSEGV in the GPU/native engine, or the process being killed), the last surviving
 *     breadcrumb still shows how far the app got, which pins the failing subsystem.
 *
 * Every file operation is guarded — diagnostics must never cause a second crash.
 */
object CrashReport {

  private const val MAX_BREADCRUMB_BYTES = 16 * 1024
  private const val MAX_BREADCRUMB_LINES = 60

  /** Appends a lifecycle marker. Safe to call from any thread, any state. */
  fun breadcrumb(stage: String) {
    runCatching {
      val file = File(filesDir(), "breadcrumbs.txt")
      file.appendText("${System.currentTimeMillis()} | $stage\n")
      if (file.length() > MAX_BREADCRUMB_BYTES) {
        val lines = file.readLines()
        file.writeText(lines.takeLast(MAX_BREADCRUMB_LINES).joinToString("\n") + "\n")
      }
    }
  }

  /** Full breadcrumb text ("" when none). */
  fun readBreadcrumbs(): String = runCatching {
    val file = File(filesDir(), "breadcrumbs.txt")
    if (file.exists()) file.readText() else ""
  }.getOrDefault("")

  /** Persisted crash text (null when there is none / it is blank). Does NOT delete the file. */
  fun readCrashReport(): String? = runCatching {
    val file = File(filesDir(), "last_crash.txt")
    if (file.exists() && file.length() > 0) {
      file.readText().takeIf { it.isNotBlank() }
    } else null
  }.getOrNull()

  /** Deletes both artifacts (user tapped "Clear" in the dialog). */
  fun clearAll() {
    runCatching { File(filesDir(), "last_crash.txt").delete() }
    runCatching { File(filesDir(), "breadcrumbs.txt").delete() }
  }

  private fun filesDir(): File = StudioApplication.instance.filesDir
}
