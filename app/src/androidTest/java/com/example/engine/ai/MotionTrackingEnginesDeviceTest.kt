package com.example.engine.ai

import android.media.MediaMetadataRetriever
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.FileOutputStream
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * DEVICE verification for the BODY and OBJECT Motion Tracking engines — the two the user
 * reported dead alongside faces ("koi face detect ni kr Raha or na ho body"). Runs the EXACT
 * production calls the panel makes, against the bundled real-person video:
 *
 *  1. BODY LIVE   — [MotionTrackerEngine.detectLive] with category BODY (the ~10x/s loop).
 *  2. BODY TRACK  — [MotionTrackerEngine.analyzeMotion] with category BODY (Start/Full path).
 *  3. OBJECT TRACK— [MotionTrackerEngine.analyzeMotion] with category OBJECT: ML Kit's default
 *                   object detector does not label people, so the panel's contract is
 *                   lock-from-hint-box + real LK/SAD tracking. The assertion is therefore a
 *                   REAL multi-keyframe track, not a detection count.
 *
 * NOTE: the release-variant run of this class is the R8 verdict for the Motion Tracking
 * engines — see motion-tracking-diag.yml. Debug passing + release failing means shrinking
 * is still breaking the detectors, whatever the keep rules claim.
 */
@RunWith(AndroidJUnit4::class)
class MotionTrackingEnginesDeviceTest {

  private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
  private lateinit var personVideo: File

  @Before
  fun setUp() {
    personVideo = File(context.cacheDir, "person_engines_tracking.mp4")
    if (!personVideo.exists() || personVideo.length() == 0L) {
      val instrumentation = InstrumentationRegistry.getInstrumentation()
      instrumentation.context.assets.open("person_body.mp4").use { input ->
        FileOutputStream(personVideo).use { output -> input.copyTo(output) }
      }
    }
    check(personVideo.length() > 10_000L) { "person test video asset packaging broken" }
  }

  private fun videoDurationUs(): Long {
    val retriever = MediaMetadataRetriever()
    retriever.setDataSource(personVideo.absolutePath)
    return try {
      (retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
        ?.toLongOrNull() ?: 2_000L) * 1000L
    } finally {
      runCatching { retriever.release() }
    }
  }

  /** Layer 1: the production live loop finds a body on the real video. */
  @Test
  fun productionDetectLiveFindsTheBody() {
    val engine = MotionTrackerEngine()
    val detections = kotlinx.coroutines.runBlocking {
      engine.detectLive(
        context = context,
        videoUri = personVideo.absolutePath,
        timeUs = 1_000_000L,
        category = TrackingCategory.BODY
      )
    }
    println(
      "ENGINES-DEVICE-TEST: detectLive(BODY) -> " +
        detections.joinToString { "${it.label} conf=${it.confidence} box=${it.box}" }
    )
    assertTrue(
      "MotionTrackerEngine.detectLive(BODY) found no pose on a real person video " +
        "(got ${detections.size}) — the Body chip's live overlay can never show a box" +
        (if (engine.lastLiveFailure.isNotBlank()) "; engine failure: ${engine.lastLiveFailure}" else ""),
      detections.isNotEmpty()
    )
  }

  /** Layer 2: the production Start(Full) path produces a real body track. */
  @Test
  fun productionAnalyzeMotionTracksTheBody() {
    val durationUs = videoDurationUs()
    val engine = MotionTrackerEngine()
    val result = kotlinx.coroutines.runBlocking {
      engine.analyzeMotion(
        context = context,
        videoUri = personVideo.absolutePath,
        targetClipId = "device_body_test",
        initialBox = NormalizedRect.DEFAULT_CENTER,
        startUs = 0L,
        durationUs = durationUs,
        category = TrackingCategory.BODY,
        onProgress = { _, msg, _ -> println("ENGINES-DEVICE-TEST: body $msg") }
      )
    }
    println("ENGINES-DEVICE-TEST: body track -> ${result.keyframes.size} keyframes")
    assertTrue(
      "analyzeMotion(BODY) completed with ZERO keyframes on a real person video " +
        "— exactly the reported 'body detect ni kr Raha' failure",
      result.keyframes.isNotEmpty()
    )
    assertTrue(
      "Body track impossibly short: ${result.keyframes.size} keyframes for a ${durationUs / 1000}ms clip",
      result.keyframes.size >= 2
    )
  }

  /** Layer 3: the object engine locks the hint box and LK/SAD-tracks it across frames. */
  @Test
  fun productionAnalyzeMotionTracksTheObjectFromHintBox() {
    val durationUs = videoDurationUs()
    val engine = MotionTrackerEngine()
    val result = kotlinx.coroutines.runBlocking {
      engine.analyzeMotion(
        context = context,
        videoUri = personVideo.absolutePath,
        targetClipId = "device_object_test",
        // The panel's contract: user-placed box (here a centered region over the person).
        initialBox = NormalizedRect(0.30f, 0.25f, 0.70f, 0.75f),
        startUs = 0L,
        durationUs = durationUs,
        category = TrackingCategory.OBJECT,
        onProgress = { _, msg, _ -> println("ENGINES-DEVICE-TEST: object $msg") }
      )
    }
    println(
      "ENGINES-DEVICE-TEST: object track -> ${result.keyframes.size} keyframes, " +
        "avgConf=${result.averageConfidence}"
    )
    assertTrue(
      "analyzeMotion(OBJECT) produced no keyframes — Start Tracking on the Object chip " +
        "would always report 'no target' on a decodable video",
      result.keyframes.isNotEmpty()
    )
    assertTrue(
      "Object track impossibly short: ${result.keyframes.size} keyframes for a ${durationUs / 1000}ms clip",
      result.keyframes.size >= 2
    )
  }

  /** Guard for the diagnostics hook the panel surfaces: decode failure must be named. */
  @Test
  fun detectLiveNamesTheFailureWhenTheSourceIsBroken() {
    val engine = MotionTrackerEngine()
    val missing = File(context.cacheDir, "does_not_exist_${System.nanoTime()}.mp4")
    kotlinx.coroutines.runBlocking {
      engine.detectLive(
        context = context,
        videoUri = missing.absolutePath,
        timeUs = 0L,
        category = TrackingCategory.FACE
      )
    }
    assertTrue(
      "detectLive on a missing file must record the real failure reason for the panel " +
        "(lastLiveFailure='${engine.lastLiveFailure}')",
      engine.lastLiveFailure.isNotBlank()
    )
  }
}
