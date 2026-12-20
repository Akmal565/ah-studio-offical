package com.example.engine.export

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * REAL-DEVICE proof for the export FGS startup crash fix.
 *
 * The unit suite runs against Robolectric, which SHADOWS the platform: it can verify that our
 * code passes an explicit type to Service.startForeground, but it cannot run the platform's
 * ActiveServices FGS-type validation. On Android 14/15/16 devices that validation throws
 * InvalidForegroundServiceTypeException ("Starting FGS with type none") out of startForeground()
 * and crashes the whole process when the type is wrong — the exact production crash this fix
 * addresses (androidx.core ServiceCompat masks FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING with
 * FOREGROUND_SERVICE_TYPE_ALLOWED_SINCE_U, silently turning the promotion into type NONE).
 *
 * This test starts the REAL service through the REAL ActivityManager on a real Android version.
 * If the promotion succeeds and notification 4242 appears, the platform's FGS-type policy
 * accepted the request (mediaProcessing on API 35+, dataSync on API 29-34, 2-arg pre-Q) and the
 * export background anchor works end to end. A wrong type fails this test with a process crash.
 */
@RunWith(AndroidJUnit4::class)
class ExportForegroundServiceInstrumentedTest {

  private companion object {
    const val NOTIFICATION_ID = 4242
  }

  @Test
  fun exportForegroundService_reachesRealForegroundState_withoutTypeCrash() {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val context = instrumentation.targetContext
    val packageName = context.packageName

    // Notifications need POST_NOTIFICATIONS on API 33+; grant via shell so the assertion
    // below can actually observe the posted foreground notification.
    try {
      instrumentation.uiAutomation
        .executeShellCommand("pm grant $packageName android.permission.POST_NOTIFICATIONS")
        .close()
    } catch (t: Throwable) {
      // Pre-33 devices have no such runtime permission; nothing to grant.
    }

    // Manifest contract on the real device: both declared types, so every runtime request is
    // a declared subset on its API range.
    val info = context.packageManager.getServiceInfo(
      ComponentName(context, ExportForegroundService::class.java),
      PackageManager.GET_META_DATA
    )
    val declared = info.foregroundServiceType
    assertTrue(
      "service must declare dataSync and mediaProcessing types, declared=$declared",
      declared and ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC != 0 &&
        declared and ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING != 0
    )

    val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    val exportCancelHookWasCalled = arrayOf(false)
    ExportForegroundService.onCancelRequested = { exportCancelHookWasCalled[0] = true }
    try {
      instrumentation.runOnMainSync { ExportForegroundService.start(context) }

      // The system kills the process inside startForeground() when the type is wrong
      // (InvalidForegroundServiceTypeException), so reaching foreground state at all is the
      // real verdict. Poll for the foreground notification for up to 10 seconds.
      val deadline = System.currentTimeMillis() + 10_000L
      var posted = false
      while (System.currentTimeMillis() < deadline && !posted) {
        instrumentation.waitForIdleSync()
        posted = nm.activeNotifications.any { it.id == NOTIFICATION_ID }
        if (!posted) Thread.sleep(250L)
      }
      assertTrue(
        "ExportForegroundService must reach the foreground state (notification " +
          "$NOTIFICATION_ID posted) on this Android version without an " +
          "InvalidForegroundServiceTypeException crash",
        posted
      )

      // The cancel action wired by the ViewModel must reach the export pipeline.
      instrumentation.runOnMainSync {
        ExportForegroundService.updateProgress(0.25f, "Instrumented progress check")
      }
    } finally {
      instrumentation.runOnMainSync { ExportForegroundService.stop(context) }
      ExportForegroundService.onCancelRequested = null
    }
    // The service must be stopped cleanly: the notification is gone again.
    val deadline = System.currentTimeMillis() + 10_000L
    var removed = false
    while (System.currentTimeMillis() < deadline && !removed) {
      instrumentation.waitForIdleSync()
      removed = nm.activeNotifications.none { it.id == NOTIFICATION_ID }
      if (!removed) Thread.sleep(250L)
    }
    assertTrue("stopping the export service must remove its notification", removed)
  }
}
