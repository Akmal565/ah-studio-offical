package com.example.engine.media

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build

/**
 * XC-05: notification channel registry for foreground media processing. Channels are created
 * on first use (API 26+); pre-O devices use the legacy notification builder path.
 */
object NotificationChannels {
  const val EXPORT_CHANNEL_ID = "ah_studio_export"

  fun ensureExportChannel(context: Context) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
    val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    if (manager.getNotificationChannel(EXPORT_CHANNEL_ID) != null) return
    val channel = NotificationChannel(
      EXPORT_CHANNEL_ID,
      "Video exports",
      NotificationManager.IMPORTANCE_LOW
    ).apply {
      description = "Progress of video exports running in the background"
      setShowBadge(false)
    }
    manager.createNotificationChannel(channel)
  }
}
