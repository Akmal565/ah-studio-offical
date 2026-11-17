package com.example.engine.ai.cutout

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * DIAGNOSTIC (device NPE investigation): reproduces the EXACT initialization sequence
 * SubjectMaskWorker's probe performs, on the JVM under Robolectric with the REAL ML Kit
 * classes and the REAL merged manifest (testOptions.unitTests.isIncludeAndroidResources).
 *
 * On the user's device both getClient calls throw a bare NullPointerException. This test
 * prints every step's outcome so the failing stage (metadata retrieval, registrar loading,
 * component registration, client construction) is identified with a full stack trace.
 *
 * Each stage is recorded, never asserted hard: the goal is the failure signature, and the
 * test must not mask a partial-environment limitation as a pass or a fail.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SegmentationInitDiagnosticTest {

  private fun record(stage: String, block: () -> String): String? =
    try {
      val detail = block()
      println("STAGE OK   | $stage | $detail")
      detail
    } catch (t: Throwable) {
      println("STAGE FAIL | $stage | ${t.javaClass.name}: ${t.message}")
      t.printStackTrace()
      null
    }

  @Test
  fun `diagnose segmentation initialization stage by stage`() {
    val context = ApplicationProvider.getApplicationContext<Context>()

    // Stage 1: can PackageManager serve the discovery service and its registrar metadata?
    record("metadata via getServiceInfo(GET_META_DATA)") {
      val pm = context.packageManager
      val cn = ComponentName(
        context.packageName,
        "com.google.mlkit.common.internal.MlKitComponentDiscoveryService",
      )
      val si = pm.getServiceInfo(cn, PackageManager.GET_META_DATA)
      val keys = si.metaData?.keySet()?.filter { it.startsWith("com.google.firebase.components:") }
      "service=${si.name} componentMetaKeys=${keys?.size} $keys"
    }

    // Stage 2: run the component discovery exactly like MlKitContext does and load registrars.
    record("ComponentDiscovery.discover() loads registrars") {
      val discovery = com.google.firebase.components.ComponentDiscovery.forContext(
        context,
        com.google.mlkit.common.internal.MlKitComponentDiscoveryService::class.java,
      )
      val registrars = discovery.discover()
      "${registrars.size} registrars loaded: " +
        registrars.joinToString { it.javaClass.name.substringAfterLast('.') }
    }

    // Stage 3: MlKitContext initialization (what MlKitInitProvider.onCreate does).
    record("MlKitContext.initializeIfNeeded") {
      com.google.mlkit.common.sdkinternal.MlKitContext.initializeIfNeeded(context)
      "initialized (instance present)"
    }

    // Stage 4: the subject segmenter getClient — the first device NPE site.
    record("SubjectSegmentation.getClient") {
      val seg = SubjectSegmentation.getClient(
        SubjectSegmenterOptions.Builder().enableForegroundConfidenceMask().build()
      )
      "subject client built: ${seg.javaClass.name}"
    }

    // Stage 5: the bundled selfie segmenter getClient — the second device NPE site.
    record("Segmentation.getClient (bundled selfie)") {
      val seg = Segmentation.getClient(
        SelfieSegmenterOptions.Builder().enableRawSizeMask().build()
      )
      "selfie client built: ${seg.javaClass.name}"
    }

    // Stage 6: the app's own probe — the REAL entry point the panel triggers.
    record("SubjectMaskWorker.ensureProbed + availability") {
      SubjectMaskWorker.ensureProbed()
      var state = SubjectMaskWorker.availability.value
      val deadline = System.currentTimeMillis() + 60_000
      while (state is SegmentationAvailability.Checking && System.currentTimeMillis() < deadline) {
        Thread.sleep(250)
        state = SubjectMaskWorker.availability.value
      }
      "final availability=$state lastFailure=${SubjectMaskWorker.lastFailure}"
    }
  }
}
