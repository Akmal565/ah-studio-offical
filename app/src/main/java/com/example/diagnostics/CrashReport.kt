package com.example.diagnostics

import com.example.StudioApplication
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionHandler
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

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

  /**
   * CP-12: breadcrumbs are reported from hot threads (render loops, native inference progress
   * callbacks, per-slice caption stages), so the historical synchronous `appendText` per marker —
   * and the 16 KB trim rewrite — ran disk I/O on the CALLER's thread and caused occasional jank.
   * Writes now run on one dedicated daemon worker behind a BOUNDED queue (fire-and-forget, never
   * blocks the caller). When the queue is full the oldest queued write is discarded and counted;
   * the next successful write appends an honest "N breadcrumb(s) dropped" line, so the file
   * never silently miscounts what was recorded.
   */
  private const val BREADCRUMB_QUEUE_CAPACITY = 64

  private val droppedBreadcrumbs = AtomicLong(0L)
  private val reportedDroppedBreadcrumbs = AtomicLong(0L)

  private val breadcrumbExecutor = ThreadPoolExecutor(
    1, 1,
    30L, TimeUnit.SECONDS,
    LinkedBlockingQueue(BREADCRUMB_QUEUE_CAPACITY),
    { runnable -> Thread(runnable, "crash-breadcrumbs").apply { isDaemon = true } },
    RejectedExecutionHandler { _, _ -> droppedBreadcrumbs.incrementAndGet() }
  )

  /** Appends a lifecycle marker. Safe to call from any thread, any state; never blocks on I/O. */
  fun breadcrumb(stage: String) {
    runCatching {
      breadcrumbExecutor.execute { appendBreadcrumbLine("${System.currentTimeMillis()} | $stage\n") }
    }.onFailure {
      // Enqueue refused for another reason — disclosed as a drop, never thrown.
      droppedBreadcrumbs.incrementAndGet()
    }
  }

  /** Worker-side append + size trim. All guarded: diagnostics must never crash the worker. */
  private fun appendBreadcrumbLine(line: String) {
    runCatching {
      val pendingDrops = droppedBreadcrumbs.get() - reportedDroppedBreadcrumbs.get()
      val file = File(filesDir(), "breadcrumbs.txt")
      if (pendingDrops > 0) {
        file.appendText("$pendingDrops breadcrumb(s) dropped (breadcrumb queue overflow)\n")
        reportedDroppedBreadcrumbs.addAndGet(pendingDrops)
      }
      file.appendText(line)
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
