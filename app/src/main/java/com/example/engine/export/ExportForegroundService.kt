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
 */
class ExportForegroundService : Service() {

  companion object {
    private const val CHANNEL_ID = "ah_studio_export"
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
      val intent = Intent(context, ExportForegroundService::class.java)
      try {
        context.startForegroundService(intent)
      } catch (t: Throwable) {
        // A foreground-service start from the UI flow must never break the export itself;
        // without the service the export still works, just without background protection.
        android.util.Log.w("ExportForegroundService", "startForegroundService failed", t)
      }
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
      stopForegroundCompat()
      stopSelf()
      return START_NOT_STICKY
    }
    runningService = java.lang.ref.WeakReference(this)
    val notification = buildNotification()
    val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
      ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
    } else 0
    ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
    return START_NOT_STICKY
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
    super.onDestroy()
  }

  /** API 35+ mediaProcessing FGS have a system timeout; stop cleanly instead of crashing. */
  override fun onTimeout(startId: Int, fgsType: Int) {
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
      NotificationCompat.Builder(this, CHANNEL_ID)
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
