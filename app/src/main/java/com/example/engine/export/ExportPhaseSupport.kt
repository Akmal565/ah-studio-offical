package com.example.engine.export

import android.util.Log

/**
 * The one-shot export diagnostics the muxer handshake reports, split out of
 * [ExportDiagnostics] (which needs `android.media.MediaFormat`/`Build` and therefore cannot be
 * executed off-device).
 *
 * Keeping this in its own tiny file is what lets `MuxerCoordinatorHandshakeTest` run the REAL
 * [MuxerCoordinator] on a plain JVM: the coordinator's only "device" call is this log line.
 */
internal object ExportPhaseSupport {
  private const val TAG = "ExportDiagnostics"

  fun muxerStarted(videoTrack: Int, audioTrack: Int) {
    Log.i(TAG, "EXPORT_MUXER_STARTED videoTrack=$videoTrack audioTrack=$audioTrack")
  }

  /** Emitted by the drain thread at a fixed cadence and on failure; see [ExportPipelineClock.Counters]. */
  fun counters(sessionId: String, counters: ExportPipelineClock.Counters) {
    Log.i(TAG, "EXPORT_COUNTERS session=$sessionId ${counters.describe()}")
  }

  /** A component stopped responding: name it, so a timeout is diagnosable, never a silent freeze. */
  fun stalledStage(sessionId: String, component: String, waitedMs: Long, detail: String) {
    Log.e(TAG, "EXPORT_STALLED session=$sessionId component=$component waitedMs=$waitedMs $detail")
  }
}
