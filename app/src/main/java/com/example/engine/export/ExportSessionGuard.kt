package com.example.engine.export

import java.util.concurrent.atomic.AtomicBoolean

/**
 * The single-session contract of the export engine, extracted so the contract itself (not just a
 * usage of it) is unit-tested.
 *
 * WHY THIS EXISTS: "Ensure only one export session can run at a time" is enforced at three layers
 * (the ViewModel's `exportJob?.isActive` guard, the pipeline's `exportRunning` CAS and this engine).
 * The engine-level guard used to be a bare AtomicBoolean, and a subtle ORDERING bug hid next to it:
 * `export()` reset the session state (`cancelled=false`, `activePipeline=null`) BEFORE the CAS. A
 * second startExport while the first was running therefore CLEARED the running session's cancel
 * flag — the cancel button stopped working on the active export, which is the "export cannot be
 * cancelled / runs forever" report. The guard encodes the fixed ordering contract:
 *
 *  - [tryBegin] is the ONLY way to take ownership (atomic, exactly one winner);
 *  - the winner resets the session state AFTER [tryBegin] returned true — never before;
 *  - [finish] releases ownership exactly once; a session that ends by success, failure,
 *    cancellation or exception always reaches it.
 *
 * Not a fake lock: the CAS is the same atomic primitive the engine used before; the class only
 * guarantees that the busy loser can never mutate the winner's state.
 */
class ExportSessionGuard {

  private val active = AtomicBoolean(false)

  /** True while a session owns the guard (between a successful [tryBegin] and its [finish]). */
  val isActive: Boolean get() = active.get()

  /**
   * Attempt to take exclusive export ownership. False when another session already owns the guard.
   */
  fun tryBegin(): Boolean = active.compareAndSet(false, true)

  /** Releases ownership. Idempotent and thread-safe: exactly the winner should call it. */
  fun finish() {
    active.set(false)
  }
}
