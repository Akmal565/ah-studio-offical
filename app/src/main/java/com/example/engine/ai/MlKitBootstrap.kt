package com.example.engine.ai

import android.content.Context

/**
 * Manual ML Kit component-registry initialization, shared by every ML Kit client builder in the app.
 *
 * ROOT CAUSE this closes (device report: `retouch: face-mesh detector (explicit FACE_MESH) failed to
 * initialize (NullPointerException)`): every ML Kit `getClient()` resolves its engine through the
 * process-wide component registry (MlKitContext -> ComponentRuntime). That registry is normally
 * built once by the manifest's `MlKitInitProvider` ContentProvider — whose component discovery
 * SILENTLY tolerates an unreadable manifest (it logs and returns an empty registrar list) and which
 * never re-runs after the process has started. When the registry is missing the vision components,
 * `AbstractComponentContainer.get()` returns null and `getClient()` dereferences it — a bare
 * NullPointerException with no message, from a constructor that cannot be retried because the
 * caller cached the failure forever.
 *
 * `MlKitContext.initializeIfNeeded(context)` is the DOCUMENTED, idempotent repair: it is a no-op
 * when the provider already succeeded, and it builds the registry when the provider silently
 * discovered nothing. The same repair already exists for the segmentation stack
 * (`SubjectMaskWorker.probe`); this object makes it available to every client builder before any
 * `getClient()` call, with the outcome recorded for honest diagnostics.
 *
 * NOT a failure-hiding mechanism: when initialization cannot run (no context) or fails, the
 * recorded [lastFailureReason] is surfaced by the callers' own honest failure logs — detection
 * reports "no face" with the real reason instead of crashing or pretending success.
 */
object MlKitBootstrap {

  private val lock = Any()

  /** True once initializeIfNeeded completed without throwing (idempotent afterwards). */
  @Volatile
  private var initialized = false

  /** Why the last initialization attempt did not complete; null after a success. Never a guess. */
  @Volatile
  var lastFailureReason: String? = null
    private set

  /**
   * Runs the documented manual initialization once per process. Safe to call from any thread, any
   * number of times; subsequent calls are no-ops after the first success.
   *
   * @param context optional explicit context; falls back to the registered application context.
   * @return true when the registry is usable (already initialized, or initialized by this call).
   */
  fun ensureInitialized(context: Context? = null): Boolean {
    if (initialized) return true
    synchronized(lock) {
      if (initialized) return true
      val appContext = context?.applicationContext ?: registeredAppContext()
      if (appContext == null) {
        // No context is available (pure JVM unit test, or a caller before Application.onCreate).
        // NOT a failure of ML Kit itself: report honestly and let the caller decide.
        lastFailureReason = "no application context available for MlKitContext initialization"
        return false
      }
      return try {
        com.google.mlkit.common.sdkinternal.MlKitContext.initializeIfNeeded(appContext)
        initialized = true
        lastFailureReason = null
        true
      } catch (t: Throwable) {
        lastFailureReason =
          "MlKitContext.initializeIfNeeded failed (${t.javaClass.simpleName}: ${t.message ?: "no message"})"
        android.util.Log.w("MlKitBootstrap", "Manual ML Kit initialization failed", t)
        false
      }
    }
  }

  /** Application context registered at app start; null in pure JVM tests (never crashes). */
  private fun registeredAppContext(): Context? =
    runCatching { com.example.StudioApplication.instance.applicationContext }.getOrNull()

  /** Test seam: clears the process-wide state so a test can exercise the first-run path. */
  fun resetForTest() {
    synchronized(lock) {
      initialized = false
      lastFailureReason = null
    }
  }
}

/**
 * Throttled retry decision for detector construction (pure, unit-tested).
 *
 * The old `by lazy { getClient(...) }` latched a construction failure for the WHOLE lifetime of the
 * instance: one transiently missing component registry (or a native model load that raced process
 * startup) permanently killed face detection for every clip, with no path back except restarting
 * the app. Retry must exist — but not per frame, because a genuinely broken device would otherwise
 * pay a full ML Kit construction attempt on every analyzed bitmap.
 *
 * Policy: after a failure, the next attempt is allowed no sooner than [minRetryIntervalMs] later;
 * a success resets everything; the failure count is kept so long outages can be distinguished from
 * a single blip in the honest diagnostics.
 */
class DetectorRetryGate(private val minRetryIntervalMs: Long) {

  var failureCount: Int = 0
    private set
  var lastFailureAtMs: Long = Long.MIN_VALUE
    private set

  /** True when a construction attempt should run NOW (first use, or the cooldown has elapsed). */
  fun shouldAttempt(nowMs: Long): Boolean =
    failureCount == 0 || nowMs - lastFailureAtMs >= minRetryIntervalMs

  /** Records a construction failure at [nowMs]. */
  fun recordFailure(nowMs: Long, reason: String) {
    failureCount++
    lastFailureAtMs = nowMs
  }

  /** Records a construction success: the gate opens fully again. */
  fun recordSuccess() {
    failureCount = 0
    lastFailureAtMs = Long.MIN_VALUE
  }
}
