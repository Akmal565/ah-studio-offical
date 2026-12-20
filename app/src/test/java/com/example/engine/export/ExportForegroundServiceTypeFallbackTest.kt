package com.example.engine.export

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import com.example.engine.media.NotificationChannels
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowService

/**
 * Simulates a device where the FIRST foreground promotion is rejected with the platform's
 * FGS-type exception (e.g. the flag-gated mediaProcessing type on some Android 15/16 builds)
 * while a retry with a different type succeeds. Robolectric's built-in ShadowService throws on
 * EVERY startForeground call, so it can only exercise the double-failure path.
 */
@Implements(Service::class)
class OneShotRejectionShadowService : ShadowService() {

  private var thrownOnce = false

  @Implementation(minSdk = Build.VERSION_CODES.Q)
  override fun startForeground(id: Int, notification: Notification, foregroundServiceType: Int) {
    requestedTypes.add(foregroundServiceType)
    if (rejectNextType != null && !thrownOnce) {
      thrownOnce = true
      throw rejectNextType!!
    }
    super.startForeground(id, notification, foregroundServiceType)
  }

  companion object {
    @JvmStatic
    var rejectNextType: RuntimeException? = null

    @JvmStatic
    var requestedTypes: MutableList<Int> = mutableListOf()

    @JvmStatic
    fun reset() {
      rejectNextType = null
      requestedTypes = mutableListOf()
    }
  }
}

/**
 * Regression tests for the mediaProcessing-rejection fallback: on Android 15/16 devices where
 * the mediaProcessing FGS type is not accepted (introduce_media_processing_type flag off), the
 * service must retry ONCE with the documented dataSync type and stay alive, instead of crashing
 * the export with InvalidForegroundServiceTypeException.
 */
abstract class ExportForegroundServiceTypeFallbackContract {

  private val context: Context = ApplicationProvider.getApplicationContext()

  @Before
  fun resetShadow() {
    OneShotRejectionShadowService.reset()
    ExportForegroundService.onCancelRequested = null
  }

  @After
  fun tearDown() {
    OneShotRejectionShadowService.reset()
    ExportForegroundService.onCancelRequested = null
  }

  @Test
  fun `mediaProcessing rejection falls back to a dataSync promotion and stays alive`() {
    OneShotRejectionShadowService.rejectNextType =
      android.app.InvalidForegroundServiceTypeException("Starting FGS with type none (simulated)")

    val service = Robolectric
      .buildService(ExportForegroundService::class.java, Intent(context, ExportForegroundService::class.java))
      .create()
      .startCommand(0, 1)
      .get()

    assertEquals(
      "first attempt must request mediaProcessing on API 35+",
      listOf(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC),
      OneShotRejectionShadowService.requestedTypes
    )
    assertEquals(
      "the successful promotion must be the dataSync fallback",
      ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
      service.getForegroundServiceType()
    )
    assertFalse("the service must survive via the fallback", shadowOf(service).isStoppedBySelf())
    assertEquals(4242, shadowOf(service).getLastForegroundNotificationId())
  }

  @Test
  fun `normal promotion keeps the mediaProcessing type when the device accepts it`() {
    assumeTrue(Build.VERSION.SDK_INT >= 35)
    val service = Robolectric
      .buildService(ExportForegroundService::class.java, Intent(context, ExportForegroundService::class.java))
      .create()
      .startCommand(0, 1)
      .get()
    assertEquals(
      listOf(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING),
      OneShotRejectionShadowService.requestedTypes
    )
    assertEquals(
      ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING,
      service.getForegroundServiceType()
    )
    assertFalse(shadowOf(service).isStoppedBySelf())
  }

}
