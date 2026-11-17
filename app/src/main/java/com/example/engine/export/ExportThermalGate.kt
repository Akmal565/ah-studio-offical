package com.example.engine.export

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicLong

/**
 * Thermal-status levels mirrored from `android.os.PowerManager.THERMAL_STATUS_*` (API 29) as plain
 * ints, so the export pipeline can reference them on every supported API level and JVM unit tests
 * can assert the policy without loading the framework class.
 */
object ThermalStatus {
  const val NONE = 0
  const val LIGHT = 1
  const val MODERATE = 2
  const val SEVERE = 3
  const val CRITICAL = 4
  const val EMERGENCY = 5
  const val SHUTDOWN = 6

  fun describe(status: Int): String = when (status) {
    NONE -> "nominal"
    LIGHT -> "light"
    MODERATE -> "moderate"
    SEVERE -> "severe"
    CRITICAL -> "critical"
    EMERGENCY -> "emergency"
    SHUTDOWN -> "shutdown"
    else -> "unknown($status)"
  }
}

/**
 * Pure thermal policy for the export pipeline (unit-tested; no Android types).
 *
 * The export must stay FAST - the policy therefore only sheds *background* work and adds a tiny
 * yield in the render loop once the device is already critically hot. It never changes the encoded
 * picture (no resolution / bitrate / effect changes), so an export's output is identical whether
 * the device is cool or throttling.
 */
object ExportThermalPolicy {
  /**
   * Background prefetch (tracking look-ahead between rendered frames) is a pure optimisation: the
   * prewarm pass and the cache still cover the common case. Skip it from SEVERE upwards so the
   * detection workers stop competing with the encoder for thermal headroom.
   */
  fun prefetchAllowed(status: Int): Boolean = status < ThermalStatus.SEVERE

  /**
   * Render-loop yield in milliseconds per frame, applied only from CRITICAL upwards. At 30 FPS a
   * 2 ms yield costs ~6% throughput but lets the SoC breathe; below CRITICAL the export keeps
   * running at full speed.
   */
  fun renderLoopYieldMs(status: Int): Long = if (status >= ThermalStatus.CRITICAL) 2L else 0L

  /** True once the device is measurably throttling (reported to the UI/diagnostics). */
  fun isThrottling(status: Int): Boolean = status >= ThermalStatus.MODERATE
}

/**
 * Polls the device thermal status for one export run and exposes the [ExportThermalPolicy]
 * decisions. Reads are cached for [POLL_MS] so the per-frame render loop never blocks on
 * PowerManager, and anything below API 29 (where thermal status does not exist) reports nominal.
 *
 * Attached once per export by [ProfessionalExportEngine]; every read without an attached context
 * is safely "nominal", so call sites need no null checks.
 */
object ExportThermalGate {
  private const val POLL_MS = 2_000L

  @Volatile private var appContext: Context? = null
  @Volatile private var cachedStatus: Int = ThermalStatus.NONE
  private val lastPollElapsedMs = AtomicLong(Long.MIN_VALUE)

  /** Called at export start; the application context (never an Activity) is kept. */
  fun attach(context: Context) {
    appContext = context.applicationContext
    cachedStatus = ThermalStatus.NONE
    lastPollElapsedMs.set(Long.MIN_VALUE)
  }

  /** Detaches after an export so a stale context is never retained by the engine singleton state. */
  fun detach() {
    appContext = null
    cachedStatus = ThermalStatus.NONE
    lastPollElapsedMs.set(Long.MIN_VALUE)
  }

  /** Current thermal status (one of [ThermalStatus]); cached for [POLL_MS]. */
  fun currentStatus(): Int {
    val context = appContext ?: return ThermalStatus.NONE
    if (Build.VERSION.SDK_INT < 29) return ThermalStatus.NONE
    val now = SystemClock.elapsedRealtime()
    val last = lastPollElapsedMs.get()
    if (last != Long.MIN_VALUE && now - last < POLL_MS) return cachedStatus
    synchronized(this) {
      val again = lastPollElapsedMs.get()
      if (again != Long.MIN_VALUE && SystemClock.elapsedRealtime() - again < POLL_MS) return cachedStatus
      val status = try {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        pm?.currentThermalStatus ?: ThermalStatus.NONE
      } catch (_: Throwable) {
        ThermalStatus.NONE
      }
      cachedStatus = status
      lastPollElapsedMs.set(SystemClock.elapsedRealtime())
      return status
    }
  }

  /** May the render loop still fire tracking prefetch work right now? */
  val prefetchAllowed: Boolean get() = ExportThermalPolicy.prefetchAllowed(currentStatus())

  /** Milliseconds the render loop should yield this frame (0 = no yield). */
  val renderLoopYieldMs: Long get() = ExportThermalPolicy.renderLoopYieldMs(currentStatus())

  /** Human-readable status for the diagnostics log / progress payload. */
  val describe: String get() = ThermalStatus.describe(currentStatus())
}
