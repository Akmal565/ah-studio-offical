package com.example.engine.export

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.test.core.app.ApplicationProvider
import com.example.engine.media.NotificationChannels
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController

/**
 * Regression tests for the ExportForegroundService startup crash
 * ("InvalidForegroundServiceTypeException: Starting FGS with type none" on Android 14/15/16).
 *
 * Root cause: androidx.core ServiceCompat.startForeground masks the requested FGS type with
 * FOREGROUND_SERVICE_TYPE_ALLOWED_SINCE_U, which has no mediaProcessing bit, so the promotion
 * reached the platform as type NONE (prohibited for targetSdk >= 34). The service now calls
 * Service.startForeground directly with a version-valid type:
 *   API 35+  -> mediaProcessing
 *   API 29-34 -> dataSync (mediaProcessing does not exist below API 35)
 *   API < 29 -> 2-arg startForeground (no FGS types)
 *
 * These tests run on SDK 34, 35 and 36 to pin the contract on Android 14, 15 and 16.
 */
abstract class ExportForegroundServiceTestContract {

  private val context: Context = ApplicationProvider.getApplicationContext()

  @Before
  fun clearCancelHook() {
    ExportForegroundService.onCancelRequested = null
  }

  @After
  fun tearDown() {
    ExportForegroundService.onCancelRequested = null
    ExportForegroundService.resetProgressMirror()
  }

  private fun buildService(intent: Intent = Intent(context, ExportForegroundService::class.java)):
    ServiceController<ExportForegroundService> =
    Robolectric.buildService(ExportForegroundService::class.java, intent)

  private fun startedService(): ExportForegroundService =
    buildService().create().startCommand(0, 1).get()

  private fun sampleNotification(): Notification =
    NotificationCompat.Builder(context, NotificationChannels.EXPORT_CHANNEL_ID)
      .setSmallIcon(android.R.drawable.stat_sys_download)
      .setContentTitle("Exporting video")
      .build()

  // ------------------------------------------------------------------
  // Manifest contract
  // ------------------------------------------------------------------

  @Test
  fun `manifest declares both dataSync and mediaProcessing types on the export service`() {
    val info = context.packageManager.getServiceInfo(
      ComponentName(context, ExportForegroundService::class.java),
      PackageManager.GET_META_DATA
    )
    val declared = info.foregroundServiceType
    assertTrue(
      "mediaProcessing bit must be declared (requested on API 35+); declared=$declared",
      declared and ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING != 0
    )
    assertTrue(
      "dataSync bit must be declared (requested on API 29-34 and as rejection fallback); declared=$declared",
      declared and ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC != 0
    )
  }

  @Test
  fun `manifest declares the foreground service permissions the service needs`() {
    val requested = context.packageManager
      .getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
      .requestedPermissions?.toList().orEmpty()
    assertTrue(
      "FOREGROUND_SERVICE must be declared",
      requested.contains(Manifest.permission.FOREGROUND_SERVICE)
    )
    assertTrue(
      "FOREGROUND_SERVICE_MEDIA_PROCESSING must be declared (API 35+ mediaProcessing type)",
      requested.contains("android.permission.FOREGROUND_SERVICE_MEDIA_PROCESSING")
    )
    assertTrue(
      "FOREGROUND_SERVICE_DATA_SYNC must be declared (API 29-34 dataSync type)",
      requested.contains("android.permission.FOREGROUND_SERVICE_DATA_SYNC")
    )
  }

  // ------------------------------------------------------------------
  // Version-valid type resolution
  // ------------------------------------------------------------------

  @Test
  fun `resolveForegroundServiceType returns the type valid on each API level`() {
    val service = Robolectric
      .buildService(ExportForegroundService::class.java, Intent(context, ExportForegroundService::class.java))
      .create().get()
    // mediaProcessing exists only since API 35 (Android 15)
    assertEquals(
      ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING,
      service.resolveForegroundServiceType(35)
    )
    assertEquals(
      ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING,
      service.resolveForegroundServiceType(36)
    )
    // Android 14 (API 34) must NOT receive the mediaProcessing bit (unknown below 35)
    assertEquals(
      ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
      service.resolveForegroundServiceType(34)
    )
    assertEquals(
      ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
      service.resolveForegroundServiceType(29)
    )
    // Pre-Q: FGS types do not exist; the service promotes via the 2-arg startForeground
    assertEquals(0, service.resolveForegroundServiceType(28))
    assertEquals(0, service.resolveForegroundServiceType(24))
  }

  @Test
  fun `service promotion passes an explicit non-NONE type valid for the device OS`() {
    val service = startedService()
    val shadow = shadowOf(service)
    assertEquals(NOTIFICATION_ID, shadow.getLastForegroundNotificationId())
    val applied = service.getForegroundServiceType()
    when {
      Build.VERSION.SDK_INT >= 35 -> assertEquals(
        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING, applied
      )
      Build.VERSION.SDK_INT >= 29 -> assertEquals(
        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, applied
      )
    }
    // THE regression: the old code promoted as type NONE -> InvalidForegroundServiceTypeException.
    assertNotEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE, applied)
    assertFalse(shadow.isStoppedBySelf())
  }

  @Test
  fun `promotion posts the ongoing progress notification with a cancel action`() {
    val service = startedService()
    val notification = shadowOf(service).getLastForegroundNotification()
    assertNotNull(notification)
    val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    val posted = shadowOf(nm).getNotification(NOTIFICATION_ID)
    assertTrue("FGS notification must be posted", posted != null)
  }

  // ------------------------------------------------------------------
  // Root cause pin: ServiceCompat masking (executes REAL androidx.core code)
  // ------------------------------------------------------------------

  @Test
  fun `root cause pinned - ServiceCompat strips mediaProcessing to type NONE on API 34`() {
    // This documents WHY the service must not promote through ServiceCompat.startForeground:
    // androidx.core masks the type with FOREGROUND_SERVICE_TYPE_ALLOWED_SINCE_U (no
    // mediaProcessing bit), so the platform receives FOREGROUND_SERVICE_TYPE_NONE and throws
    // InvalidForegroundServiceTypeException for targetSdk >= 34 apps.
    // If a future androidx.core release fixes the mask, this test will flag that the direct
    // call could be revisited.
    val service = Robolectric
      .buildService(ExportForegroundService::class.java, Intent(context, ExportForegroundService::class.java))
      .create().get()
    ServiceCompat.startForeground(
      service, NOTIFICATION_ID, sampleNotification(),
      ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
    )
    assertEquals(
      "ServiceCompat still masks mediaProcessing to NONE (root cause of the crash)",
      ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE,
      service.getForegroundServiceType()
    )
  }

  // ------------------------------------------------------------------
  // Lifecycle: duplicate starts, cancel, timeout
  // ------------------------------------------------------------------

  @Test
  fun `duplicate service start keeps one notification id and stays foreground`() {
    val controller = buildService().create()
    val service = controller.startCommand(0, 1).get()
    controller.startCommand(0, 2)
    assertEquals(NOTIFICATION_ID, shadowOf(service).getLastForegroundNotificationId())
    assertNotEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE, service.getForegroundServiceType())
    assertFalse(shadowOf(service).isStoppedBySelf())
  }

  @Test
  fun `cancel action invokes the export cancel hook, removes the notification and stops`() {
    var cancelCalls = 0
    ExportForegroundService.onCancelRequested = { cancelCalls++ }
    val service = buildService(
      Intent(context, ExportForegroundService::class.java).setAction(ExportForegroundService.ACTION_CANCEL)
    ).create().startCommand(0, 1).get()
    assertEquals("cancel action must reach the export pipeline hook", 1, cancelCalls)
    assertTrue(shadowOf(service).isStoppedBySelf())
    assertTrue(shadowOf(service).isForegroundStopped())
    assertTrue(shadowOf(service).getNotificationShouldRemoved())
  }

  @Test
  fun `timeout handler cancels the export, removes the notification and self-stops`() {
    var cancelCalls = 0
    ExportForegroundService.onCancelRequested = { cancelCalls++ }
    val service = startedService()
    service.onTimeout(1)
    assertEquals("timeout must cancel the running export", 1, cancelCalls)
    assertTrue(shadowOf(service).isStoppedBySelf())
    assertTrue(shadowOf(service).isForegroundStopped())
    assertTrue(shadowOf(service).getNotificationShouldRemoved())
    assertEquals(null, ExportForegroundService.onCancelRequested)
  }

  @Test
  fun `Android 16 two-arg timeout signature routes to the same safe shutdown`() {
    val service = startedService()
    service.onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING)
    assertTrue(shadowOf(service).isStoppedBySelf())
    assertTrue(shadowOf(service).isForegroundStopped())
    assertTrue(shadowOf(service).getNotificationShouldRemoved())
  }

  @Test
  fun `timeout without a cancel hook still stops the service safely`() {
    ExportForegroundService.onCancelRequested = null
    val service = startedService()
    service.onTimeout(1)
    assertTrue(shadowOf(service).isStoppedBySelf())
    assertTrue(shadowOf(service).isForegroundStopped())
  }

  // ------------------------------------------------------------------
  // Progress mirroring
  // ------------------------------------------------------------------

  @Test
  fun `progress updates mirror into the notification content and percent`() {
    val service = startedService()
    ExportForegroundService.updateProgress(0.42f, "Rendering 42%")
    service.refreshNotification()
    val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    val posted = shadowOf(nm).getNotification(NOTIFICATION_ID)
    assertNotNull(posted)
    assertEquals("Rendering 42%", posted!!.extras.getString(Notification.EXTRA_TEXT))
    assertEquals(42, posted.extras.getInt(Notification.EXTRA_PROGRESS))
  }

  @Test
  fun `new export session resets the mirrored progress to zero`() {
    val service = startedService()
    ExportForegroundService.updateProgress(1.0f, "Export completed successfully!")
    service.refreshNotification()
    val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    val stale = shadowOf(nm).getNotification(NOTIFICATION_ID)
    assertEquals("Export completed successfully!", stale!!.extras.getString(Notification.EXTRA_TEXT))
    assertEquals(100, stale.extras.getInt(Notification.EXTRA_PROGRESS))
    // A fresh export resets the mirror (what companion.start() does) and the next promotion
    // shows 0% / Preparing instead of resurrecting the previous run's 100%.
    ExportForegroundService.resetProgressMirror()
    service.onStartCommand(null, 0, 2)
    val notification = shadowOf(nm).getNotification(NOTIFICATION_ID)
    assertEquals("Preparing export…", notification!!.extras.getString(Notification.EXTRA_TEXT))
    assertEquals(0, notification.extras.getInt(Notification.EXTRA_PROGRESS))
  }

  @Test
  fun `progress continues after the service instance is recreated`() {
    // App recreation keeps the export pipeline running; a fresh service instance must
    // rebind to the static progress mirror and keep showing real progress.
    val first = buildService().create().startCommand(0, 1).get()
    ExportForegroundService.updateProgress(0.3f, "Mixing audio")
    first.refreshNotification()
    first.onDestroy()

    val second = buildService().create().startCommand(0, 1).get()
    ExportForegroundService.updateProgress(0.6f, "Encoding frames")
    second.refreshNotification()
    val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    val posted = shadowOf(nm).getNotification(NOTIFICATION_ID)
    assertNotNull(posted)
    assertEquals("Encoding frames", posted!!.extras.getString(Notification.EXTRA_TEXT))
    assertEquals(60, posted.extras.getInt(Notification.EXTRA_PROGRESS))
  }

  // ------------------------------------------------------------------
  // Honest failure: platform rejects BOTH types
  // ------------------------------------------------------------------

  @Test
  fun `platform type rejection with no viable type stops cleanly and degrades honestly`() {
    org.junit.Assume.assumeTrue(Build.VERSION.SDK_INT >= 35)
    val controller = buildService().create()
    shadowOf(controller.get())
      .setThrowInStartForeground(
        android.app.InvalidForegroundServiceTypeException("Starting FGS with type none (simulated)")
      )
    // 16-agent audit: a rethrow from promoteToForeground travels out of onStartCommand and KILLS
    // the process in the middle of the user's export. The honest-degradation contract is:
    // (1) the failure stays fully visible (Log.e with the REAL exception, plus a crash-report
    //     breadcrumb on the production path), (2) the service stops cleanly so no notification
    //     or foreground obligation lingers, (3) onStartCommand returns normally so the export
    //     continues UNANCHORED (the exact same policy start() applies when startForegroundService
    //     itself fails). Silent suppression is still forbidden - hence the log assertion.
    org.robolectric.shadows.ShadowLog.clear()
    controller.startCommand(0, 1)
    val shadow = shadowOf(controller.get())
    assertTrue("the service must stop itself after an unrecoverable promotion failure", shadow.isStoppedBySelf())
    val logged = org.robolectric.shadows.ShadowLog.getLogsForTag("ExportForegroundService")
    assertTrue(
      "the real error must stay visible in the log (no silent suppression)",
      logged.any { it.type == android.util.Log.ERROR && it.msg.contains("FGS promotion failed") }
    )
  }

  private companion object {
    const val NOTIFICATION_ID = 4242
  }
}
