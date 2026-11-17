package com.example.diagnostics

import com.example.StudioApplication
import java.io.File

/**
 * Persisted "analysis in flight" marker for the retouch ML detection stack.
 *
 * The retouch panel's first detection initializes bundled ML Kit models (face mesh /
 * accurate pose / subject segmentation). On a small set of REAL devices one of those
 * natives dies with an abort SIGNAL (SIGSEGV / SIGABRT - e.g. pose-detection-accurate's
 * MediaPipeGraphRunner JNI abort on Tensor, googlesamples/mlkit#1039) instead of a Java
 * exception. A signal bypasses the Java UncaughtExceptionHandler entirely: the process
 * is gone before it can write last_crash.txt, which is exactly the user report
 * "app crash when open retouch panel but crash log report not show".
 *
 * Java cannot catch a native signal, so the app survives the failure class by
 * REMEMBERING it:
 *
 *  1. a marker file is written while any retouch analysis runs and deleted when the
 *     analysis completes (a plain Java exception still produces last_crash.txt, so a
 *     crashed-but-logged run does NOT leave the marker);
 *  2. the next launch reads the marker ([consumePreviousDeath]) and runs that session
 *     on the box-level face fallback (RetouchDetection.boxSource / RetouchFallbackMesh)
 *     instead of the mesh stack - the Retouch panel WORKS, with honestly approximate
 *     face geometry;
 *  3. the marker is consumed on read, so the following launch re-probes the real stack
 *     automatically. A device that only crashed once (transient memory pressure) heals
 *     itself; a device with a broken native model degrades gracefully every other
 *     session instead of crash-looping.
 *
 * Every file operation is guarded - diagnostics must never cause a second crash.
 */
object RetouchDetectionCanary {

  private const val MARKER = "retouch_analysis_inflight"

  @Volatile private var overrideDir: File? = null

  /** Called before the first (and every) real mesh analysis starts. */
  fun markStart() {
    runCatching {
      val file = markerFile()
      file.parentFile?.mkdirs()
      file.writeText(System.currentTimeMillis().toString())
    }
  }

  /** Called when an analysis completes (any outcome) - only a process DEATH leaves the marker. */
  fun markDone() {
    runCatching { markerFile().delete() }
  }

  /**
   * True when the PREVIOUS process died inside detection. Consumes (clears) the marker so
   * the session after this one re-probes the real stack.
   */
  fun consumePreviousDeath(): Boolean = runCatching {
    val file = markerFile()
    if (file.exists()) {
      file.delete()
      true
    } else {
      false
    }
  }.getOrDefault(false)

  private fun markerFile(): File = File(overrideDir ?: StudioApplication.instance.filesDir, MARKER)

  /** Test seam: redirect the marker to a temp directory (pass null to restore the default). */
  fun useDirectoryForTest(dir: File?) {
    overrideDir = dir
  }
}
