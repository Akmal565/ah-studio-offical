package com.example.engine.export

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.example.MainActivity
import com.example.engine.media.NotificationChannels

/**
 * XC-05: keeps a long-running video export alive when the app goes to the background.
 *
 * Before this service, the export pipeline ran only inside the editor ViewModel's scope: the
 * moment the app was backgrounded, Android could freeze/kill the cached process (Doze on
 * targetSdk 36) and hours of encoding were lost. A foreground service promotes the whole
 * process to foreground priority for the duration of the export and shows REAL progress
 * (mirrored from the export pipeline's progress collector) with a cancel action.
 *
 * The service owns NO export pipeline of its own - it is the process-priority anchor and the
 * notification surface. This preserves the existing single-pipeline architecture (no duplicate
 * export jobs) while making the export survive backgrounding.
 *
 * ## Foreground service type (root cause of the Android 14/15/16 startup crash)
 *
 * The first version promoted itself with
 * `ServiceCompat.startForeground(..., FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING)`, which crashed
 * on EVERY Android 14+ device with
 * `InvalidForegroundServiceTypeException: Starting FGS with type none`.
 *
 * Root cause (verified against androidx.core and AOSP sources): androidx.core's
 * `ServiceCompat.Api34Impl` masks the requested type with `FOREGROUND_SERVICE_TYPE_ALLOWED_SINCE_U`,
 * a static mask of the types Android 14 (U) knows - and that mask does NOT include
 * `FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING` (introduced in Android 15, API 35). The masked type
 * becomes 0 (NONE) on every API >= 34 device, and for targetSdk >= 34 apps the platform
 * (`ActiveServices.validateForegroundServiceType`) hard-rejects a NONE type. On API 34 the
 * mediaProcessing bit is unknown to the OS anyway, so passing it through directly would crash
 * there too (unknown bit -> resolved against the NONE policy -> prohibited for targetSdk 34+).
 *
 * The fix promotes the service DIRECTLY via `Service.startForeground` with an explicit type that
 * is valid on the device OS level:
 *  - API 35+ (Android 15/16): [ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING] - the
 *    correct type for long-running video export/transcoding. If the device still rejects it
 *    (the type is behind the `introduce_media_processing_type` system flag on some Android
 *    15/16 builds), the documented pre-35 fallback [ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC]
 *    is retried once.
 *  - API 29-34: [ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC] - mediaProcessing does not exist
 *    below API 35; dataSync is Google's documented fallback for media processing workloads on
 *    Android 14. It is NOT used as a substitute on Android 15+.
 *  - API < 29: `startForeground(id, notification)` - FGS types do not exist there.
 *
 * The manifest declares `android:foregroundServiceType="dataSync|mediaProcessing"` plus the
 * matching FOREGROUND_SERVICE* permissions, so every type requested above is a declared subset
 * on its API range. `onTimeout` (both signatures) stops the service safely when the system
 * enforces the mediaProcessing/dataSync ~6h-per-24h window on Android 15+.
 */
class ExportForegroundService : Service() {

  companion object {
    private const val NOTIFICATION_ID = 4242
    const val ACTION_CANCEL = "com.example.export.ACTION_CANCEL"

    /** Set by StudioViewModel when the export starts, cleared in onCleared()/finally. */
    @Volatile
    var onCancelRequested: (() -> Unit)? = null

    /** Latest real progress mirrored from the export pipeline (Int percent, status text). */
    @Volatile
    private var lastPercent: Int = 0
    @Volatile
    private var lastStatus: String = "Preparing export…"

    /** XC-05: WeakReference to the running service instance so progress pushes never retain a
     *  dead service; set in onStartCommand, cleared in onDestroy. */
    private var runningService: java.lang.ref.WeakReference<ExportForegroundService>? = null
    @Volatile
    private var lastNotifyElapsedMs: Long = 0L

    fun start(context: Context) {
      // Reset the mirrored progress BEFORE starting: a new export must never resurrect the
      // previous run's "100% / finished" state in its first notification.
      resetProgressMirror()
      val intent = Intent(context, ExportForegroundService::class.java)
      try {
        context.startForegroundService(intent)
      } catch (t: Throwable) {
        // A foreground-service start from the UI flow must never break the export itself;
        // without the service the export still works, just without background protection.
        android.util.Log.w("ExportForegroundService", "startForegroundService failed", t)
      }
    }

    /** Clears the mirrored progress so a NEW export session starts from 0% / "Preparing". */
    internal fun resetProgressMirror() {
      lastPercent = 0
      lastStatus = "Preparing export…"
      lastNotifyElapsedMs = 0L
    }

    fun stop(context: Context) {
      context.stopService(Intent(context, ExportForegroundService::class.java))
      onCancelRequested = null
      runningService = null
    }

    /** Called by the export progress collector with the REAL pipeline progress (throttled). */
    fun updateProgress(percent: Float, status: String) {
      lastPercent = (percent * 100f).toInt().coerceIn(0, 100)
      lastStatus = status
      val service = runningService?.get() ?: return
      val now = android.os.SystemClock.elapsedRealtime()
      if (now - lastNotifyElapsedMs >= 500L) {
        lastNotifyElapsedMs = now
        service.refreshNotification()
      }
    }
  }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    if (intent?.action == ACTION_CANCEL) {
      onCancelRequested?.invoke()
      runningService = null
      stopForegroundCompat()
      stopSelf()
      return START_NOT_STICKY
    }
    runningService = java.lang.ref.WeakReference(this)
    promoteToForeground(buildNotification())
    return START_NOT_STICKY
  }

  /**
   * Resolves the FGS type that is VALID on the given device API level.
   *
   * - SDK >= 35: mediaProcessing (correct type for video export; exists since API 35).
   * - SDK 29-34: dataSync (mediaProcessing does not exist below 35; dataSync is the documented
   *   fallback for media processing on Android 14 and is declared in the manifest).
   * - SDK < 29: 0 (unused on that path - pre-Q devices promote via the 2-arg startForeground,
   *   FGS types do not exist there).
   */
  internal fun resolveForegroundServiceType(sdkInt: Int): Int = when {
    sdkInt >= 35 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
    sdkInt >= Build.VERSION_CODES.Q -> ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
    else -> 0
  }

  /**
   * Promotes the service to foreground state.
   *
   * Calls [Service.startForeground] DIRECTLY. It must NOT go through
   * `ServiceCompat.startForeground`: androidx.core masks the type with
   * FOREGROUND_SERVICE_TYPE_ALLOWED_SINCE_U, which has no mediaProcessing bit, silently turning
   * the promotion into type NONE -> InvalidForegroundServiceTypeException on Android 14+.
   */
  private fun promoteToForeground(notification: Notification) {
    try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        startForeground(
          NOTIFICATION_ID,
          notification,
          resolveForegroundServiceType(Build.VERSION.SDK_INT)
        )
      } else {
        startForeground(NOTIFICATION_ID, notification)
      }
    } catch (t: Throwable) {
      if (isForegroundServiceTypeRejection(t) &&
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM
      ) {
        // The device refuses the primary type even though this OS version knows it: the
        // mediaProcessing type is behind the introduce_media_processing_type system flag and
        // that flag is off on some Android 15/16 builds. Retry ONCE with the documented
        // pre-35 type (dataSync), which is declared in the manifest, so the export keeps its
        // background anchor instead of crashing the whole process.
        try {
          startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
          android.util.Log.w(
            "ExportForegroundService",
            "mediaProcessing type rejected by this device; promoted as dataSync instead",
            t
          )
        } catch (retryFailure: Throwable) {
          // Neither type works: this device cannot host the service at all. The failure stays
          // fully visible (Log.e + crash-report breadcrumb), the service stops cleanly, and the
          // export continues UNANCHORED - the exact same policy start() already applies when
          // startForegroundService itself fails ("without the service the export still works,
          // just without background protection"). Throwing here would kill the process from
          // onStartCommand in the middle of the user's export, which is strictly worse than
          // continuing without the notification anchor.
          android.util.Log.e(
            "ExportForegroundService",
            "FGS promotion failed with both mediaProcessing and dataSync types; export continues unanchored",
            retryFailure
          )
          com.example.diagnostics.CrashReport.breadcrumb(
            "FGS promotion failed on both types: ${retryFailure.javaClass.simpleName}: ${retryFailure.message ?: ""}"
          )
          runningService = null
          stopForegroundCompat()
          stopSelf()
        }
      } else {
        // Non-type-rejection promotion failure (notification/channel/OEM SecurityException).
        // Same policy: report loudly, stop the service, keep the export alive unanchored.
        android.util.Log.e(
          "ExportForegroundService",
          "FGS promotion failed; export continues unanchored",
          t
        )
        com.example.diagnostics.CrashReport.breadcrumb(
          "FGS promotion failed: ${t.javaClass.simpleName}: ${t.message ?: ""}"
        )
        runningService = null
        stopForegroundCompat()
        stopSelf()
      }
    }
  }

  /**
   * True for the android.app.ForegroundServiceTypeException family thrown by the platform's
   * FGS type validation (InvalidForegroundServiceTypeException,
   * MissingForegroundServiceTypeException, and OEM variants). Matched by class-name so the
   * check also works on API levels where the public class does not exist.
   */
  private fun isForegroundServiceTypeRejection(t: Throwable): Boolean {
    var c: Class<*>? = t.javaClass
    while (c != null) {
      if (c.name == "android.app.ForegroundServiceTypeException") return true
      c = c.superclass
    }
    return false
  }

  /** Re-posts the notification with the latest REAL pipeline progress. */
  fun refreshNotification() {
    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager ?: return
    try {
      nm.notify(NOTIFICATION_ID, buildNotification())
    } catch (t: Throwable) {
      android.util.Log.w("ExportForegroundService", "notify failed", t)
    }
  }

  override fun onDestroy() {
    runningService = null
    // Belt and braces: make sure the notification never outlives the service, no matter which
    // path stopped it (cancel action, ViewModel stop(), system stop, timeout).
    stopForegroundCompat()
    super.onDestroy()
  }

  /**
   * API 35+ system timeout for dataSync/mediaProcessing FGS (~6h per 24h window). Android 15
   * calls the single-arg version; Android 16 calls the two-arg version. Both must stop the
   * service within the grace period or the platform crashes the app with
   * ForegroundServiceDidNotStopInTimeException.
   */
  override fun onTimeout(startId: Int) {
    handleFgsTimeout()
  }

  /** Android 16 signature; both timeout routes share one handler. */
  override fun onTimeout(startId: Int, fgsType: Int) {
    handleFgsTimeout()
  }

  private fun handleFgsTimeout() {
    android.util.Log.w(
      "ExportForegroundService",
      "FGS timeout reached: cancelling the export and stopping the service"
    )
    try {
      onCancelRequested?.invoke()
    } catch (t: Throwable) {
      // The cancel hook must not prevent the mandatory service stop; the failure is logged.
      android.util.Log.w("ExportForegroundService", "export cancel during FGS timeout failed", t)
    }
    onCancelRequested = null
    runningService = null
    stopForegroundCompat()
    stopSelf()
  }

  private fun stopForegroundCompat() {
    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
  }

  private fun buildNotification(): Notification {
    val contentIntent = PendingIntent.getActivity(
      this, 0,
      Intent(this, MainActivity::class.java),
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )
    val cancelIntent = PendingIntent.getService(
      this, 1,
      Intent(this, ExportForegroundService::class.java).setAction(ACTION_CANCEL),
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )
    val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      NotificationChannels.ensureExportChannel(this)
      NotificationCompat.Builder(this, NotificationChannels.EXPORT_CHANNEL_ID)
    } else {
      @Suppress("DEPRECATION")
      NotificationCompat.Builder(this)
    }
    return builder
      .setContentTitle("Exporting video")
      .setContentText(lastStatus)
      .setProgress(100, lastPercent, false)
      .setSmallIcon(android.R.drawable.stat_sys_download)
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .setContentIntent(contentIntent)
      .addAction(0, "Cancel", cancelIntent)
      .setCategory(NotificationCompat.CATEGORY_PROGRESS)
      .build()
  }
}
