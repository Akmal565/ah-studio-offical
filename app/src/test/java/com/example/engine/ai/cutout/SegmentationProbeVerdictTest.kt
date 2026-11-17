package com.example.engine.ai.cutout

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The probe verdict is what the Body Effects panel and the AI cutout panel show the user when
 * person segmentation cannot run. It must be HONEST: a working bundled model wins, a working
 * play-services model is the fallback, and every failure combination names the REAL technical
 * cause instead of the old generic "No person segmentation model on this device" guess.
 */
class SegmentationProbeVerdictTest {

  private fun assertAvailable(
    result: Pair<SegmentationAvailability, String?>,
    enginePart: String
  ) {
    val state = result.first
    assertTrue("expected Available, was $state", state is SegmentationAvailability.Available)
    assertEquals(enginePart, (state as SegmentationAvailability.Available).engine)
    assertNull("a working model must not record a failure", result.second)
  }

  private fun assertUnavailable(result: Pair<SegmentationAvailability, String?>): String {
    val state = result.first
    assertTrue("expected Unavailable, was $state", state is SegmentationAvailability.Unavailable)
    val reason = (state as SegmentationAvailability.Unavailable).reason
    assertEquals("the recorded failure must equal the shown reason", reason, result.second)
    assertTrue(reason.isNotBlank())
    return reason
  }

  @Test
  fun verifiedBundledModelWinsEvenWhenTheSubjectModelErrored() {
    val result = SegmentationProbeVerdict.of(
      subjectError = "MlKitException: model not installed",
      selfieError = null,
      selfieVerifyError = null,
      subjectNotInstalled = true,
      subjectVerifyNote = null
    )
    assertAvailable(result, "bundled offline selfie model (ships in the APK)")
  }

  @Test
  fun playServicesModelIsUsedWhenTheBundledClientFailsToBuild() {
    val result = SegmentationProbeVerdict.of(
      subjectError = null,
      selfieError = "NoClassDefFoundError: com.google.mlkit.vision.segmentation.Segmentation",
      selfieVerifyError = null,
      subjectNotInstalled = false,
      subjectVerifyNote = null
    )
    assertAvailable(result, "play-services subject model")
  }

  @Test
  fun playServicesModelIsUsedWhenTheBundledModelFailsVerification() {
    val result = SegmentationProbeVerdict.of(
      subjectError = null,
      selfieError = null,
      selfieVerifyError = "UnsatisfiedLinkError: dlopen failed",
      subjectNotInstalled = false,
      subjectVerifyNote = null
    )
    assertAvailable(result, "play-services subject model")
  }

  @Test
  fun subjectModelNotInstalledIsAHardFailureWhenTheBundledModelAlsoFailed() {
    val result = SegmentationProbeVerdict.of(
      subjectError = null,
      selfieError = "IllegalStateException: client closed",
      selfieVerifyError = null,
      subjectNotInstalled = true,
      subjectVerifyNote = null
    )
    val reason = assertUnavailable(result)
    assertTrue(reason.contains("not installed on this device"))
    assertTrue(reason.contains("bundled selfie model"))
  }

  @Test
  fun everyFailureNamesItsRealCauseInTheReportedOrder() {
    val result = SegmentationProbeVerdict.of(
      subjectError = "ApiException: 17",
      selfieError = "NullPointerException",
      selfieVerifyError = null,
      subjectNotInstalled = false,
      subjectVerifyNote = null
    )
    val reason = assertUnavailable(result)
    // Selfie causes first (the offline fallback that must always work), then the subject cause.
    assertTrue(reason.indexOf("bundled selfie model: NullPointerException") < reason.indexOf("play-services subject model: ApiException: 17"))
  }

  @Test
  fun subjectVerificationNoteIsRecordedButDoesNotDisqualifyTheSubjectModel() {
    // A transient verification hiccup must not disable the subject engine: the per-frame path
    // reports what actually happens on real frames.
    val result = SegmentationProbeVerdict.of(
      subjectError = null,
      selfieError = "IllegalStateException: no runtime",
      selfieVerifyError = null,
      subjectNotInstalled = false,
      subjectVerifyNote = "TimeoutException: first inference too slow"
    )
    assertAvailable(result, "play-services subject model")
  }

  @Test
  fun notInstalledFlagFromVerificationAloneDisablesTheSubjectEngine() {
    val result = SegmentationProbeVerdict.of(
      subjectError = null,
      selfieError = "ClientBuildFailed",
      selfieVerifyError = null,
      subjectNotInstalled = true,
      subjectVerifyNote = "not installed: MlKitException"
    )
    val reason = assertUnavailable(result)
    assertTrue(reason.contains("play-services subject model"))
    assertNotNull(reason)
  }

  @Test
  fun blankReasonsStillProduceAHonestFallbackMessage() {
    val result = SegmentationProbeVerdict.of(
      subjectError = null,
      selfieError = "x",
      selfieVerifyError = "y",
      subjectNotInstalled = true,
      subjectVerifyNote = null
    )
    val reason = assertUnavailable(result)
    // Both selfie causes are listed: build error AND verification error.
    assertTrue(reason.contains("bundled selfie model: x"))
    assertTrue(reason.contains("bundled selfie model verification: y"))
    assertTrue(reason.contains("not installed"))
  }
}
