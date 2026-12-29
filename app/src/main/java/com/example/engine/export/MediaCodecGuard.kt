package com.example.engine.export

import android.media.MediaCodec
import java.util.Collections
import java.util.WeakHashMap

/**
 * Safe MediaCodec identity tracking, null-safe error diagnostics and a lifecycle guard for release.
 *
 * ROOT CAUSE this closes (device crash `MediaCodec$CodecException: Fatal error: name is not set`):
 * a MediaCodec whose native initialization never completed — `configure()` / `createInputSurface()`
 * failed fatally, the codec service died, or the instance was wedged and torn down cross-thread —
 * has NO codec name assigned. Calling `getName()` on such an instance throws a SECOND
 * `MediaCodec.CodecException` whose detail message is literally "name is not set". The app used to
 * generate exactly that exception in its own error/teardown paths: `ExportDiagnostics.configureError(
 * codec.name, ...)` inside the configure catch block, and `Log.w("... (${codec.name})")` on the
 * abandoned-stage reaper threads BEFORE `codec.release()`. Consequences:
 *
 *  1. The reaper's log call threw before `release()` ran, so the abandoned codec was NEVER released
 *     (its codec-service slot stayed occupied until process exit) and the abandonment stayed counted
 *     — enough timed-out exports made every later export fail fast with "restart the editor".
 *  2. The configure catch block died before the relaxed retry could run, killing the encoder
 *     fallback ladder on precisely the devices that need it.
 *
 * The rules here:
 *  - IDENTITY IS TRACKED AT CREATION. Every codec created through a candidate ladder is registered
 *    with the name it was selected by ([track]); logs and diagnostics use that recorded identity and
 *    never trust a live call on a codec that just failed.
 *  - DIAGNOSTICS NEVER THROW. [safeName] / [describe] resolve a printable identity/reason with every
 *    live access behind runCatching — a broken codec degrades to "unresolved-codec", never a crash.
 *  - RELEASE IS GUARDED. [release] is idempotent (a codec already released by the reaper is not
 *    released twice by the worker's own catch — the documented IllegalStateException path), never
 *    throws, and logs honestly when the slot could not be freed.
 */
object MediaCodecGuard {

  /** Identity the codec was selected by (from MediaCodecList at creation time). Weak, never leaks. */
  private val trackedNames: MutableMap<MediaCodec, String> =
    Collections.synchronizedMap(WeakHashMap<MediaCodec, String>())

  /** Codecs this guard has released (by any path); a second release must be refused, not thrown on. */
  private val releasedCodecs: MutableSet<MediaCodec> =
    Collections.newSetFromMap(Collections.synchronizedMap(WeakHashMap<MediaCodec, Boolean>()))

  /** Registers the selection-time identity of a codec. Null/blank names are ignored. */
  fun track(codec: MediaCodec, name: String?) {
    if (codec == null || name.isNullOrBlank()) return
    trackedNames[codec] = name
  }

  /**
   * Pure resolution (unit-tested): tracked identity wins; the live `getName()` — when there is no
   * tracked identity — is only ever read through [live] and through a runCatching inside
   * [resolveIdentity]'s caller ([safeName]); a failed/blank live read degrades to a stable marker.
   */
  fun resolveIdentity(tracked: String?, live: (() -> String?)?): String {
    tracked?.takeIf { it.isNotBlank() }?.let { return it }
    val liveName = if (live == null) null else runCatching { live() }.getOrNull()
    return liveName?.takeIf { it.isNotBlank() } ?: "unresolved-codec"
  }

  /** The tracked identity for [codec], or null when it was never registered. */
  fun trackedName(codec: MediaCodec?): String? = codec?.let { trackedNames[it] }

  /**
   * Printable codec identity for logs and user-facing diagnostics. NEVER throws: the live call is
   * protected, so a fatally-failed codec (the "name is not set" class) cannot crash the logger that
   * is reporting its failure.
   */
  fun safeName(codec: MediaCodec?): String = when (codec) {
    null -> "no-codec"
    else -> resolveIdentity(trackedNames[codec]) { codec.name }
  }

  /** True once [release] released this instance on any path (or found it already released). */
  fun isReleased(codec: MediaCodec): Boolean = releasedCodecs.contains(codec)

  /**
   * Lifecycle-guarded release. Idempotent (no double release across the reaper/worker race), never
   * throws, and every outcome is logged so a leaked codec-service slot is named in the device log.
   *
   * @return true when THIS call actually released the codec.
   */
  fun release(codec: MediaCodec?, what: String, logTag: String): Boolean {
    if (codec == null) return false
    val alreadyReleased = synchronized(codec) {
      if (releasedCodecs.contains(codec)) true else {
        releasedCodecs.add(codec)
        false
      }
    }
    if (alreadyReleased) {
      android.util.Log.w(logTag, "$what: codec was already released by another path; refusing the double release")
      return false
    }
    var stopped = false
    try {
      codec.stop()
      stopped = true
    } catch (t: Throwable) {
      // stop() legitimately throws on a codec that was never started or that fatally failed
      // before start. release() is still mandatory below - skipping it leaks the slot.
      android.util.Log.w(logTag, "$what: codec.stop() skipped (${describe(t)})")
    }
    return try {
      codec.release()
      android.util.Log.i(logTag, "$what released (stop=$stopped)")
      true
    } catch (t: Throwable) {
      android.util.Log.e(
        logTag,
        "$what: MediaCodec.release() failed (${describe(t)}); the codec-service slot may stay " +
          "occupied until this process exits",
        t
      )
      false
    }
  }

  /**
   * Null-safe diagnostics for a codec failure. Enriches `MediaCodec.CodecException` fields through
   * runCatching (an OEM exception object can itself be half-constructed) and never dereferences a
   * live codec. Output shape matches the pre-existing [ExportDiagnostics] convention.
   */
  fun describe(t: Throwable?): String {
    if (t == null) return "<no error>"
    val detail = runCatching {
      val codecError = t as? MediaCodec.CodecException
      if (codecError == null) "" else {
        " (errorCode=${codecError.errorCode} recoverable=${codecError.isRecoverable} " +
          "transient=${codecError.isTransient} diagnostic=${codecError.diagnosticInfo})"
      }
    }.getOrDefault(" (codec diagnostics unavailable)")
    val message = runCatching { t.message }.getOrNull() ?: "<no message>"
    return "${t.javaClass.name}: $message$detail"
  }
}
