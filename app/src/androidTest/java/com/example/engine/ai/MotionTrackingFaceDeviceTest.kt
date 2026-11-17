package com.example.engine.ai

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.example.engine.ai.tracking.TrackingSampler
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * DEVICE reproduction of the user-reported "Face detect ni kr Raha — face to samny show ho Raha ha"
 * Motion Tracking bug (screenshot 2026-10-28: large clear frontal face, panel still says
 * "No face detected in video").
 *
 * Three layers, so a CI failure names the broken stage instead of hiding behind the
 * swallowed-exception chain that made the device failure silent:
 *
 *  1. FOUNDATION — real ML Kit face detection (bundled model, real native inference) on a frame
 *     of the bundled real-person video. If this fails, the ML Kit wiring itself is broken on the
 *     device build (component registry, native lib, model assets) and NOTHING downstream can work.
 *  2. PRODUCTION LIVE — [MotionTrackerEngine.detectLive] with category FACE, the exact call the
 *     Motion Tracking panel's live loop makes ~10x/second. Asserts at least one LiveDetection.
 *  3. PRODUCTION TRACK — [MotionTrackerEngine.analyzeMotion] with category FACE, the exact call
 *     "Forward/Back/Full/Re-track" run. Asserts real keyframes come back (the device bug was this
 *     path completing with ZERO keyframes and only the message "No face detected in video").
 *
 * The bundled person_body.mp4 (portrait 480x840, clear frontal face) is the same asset the Body
 * Effects device test uses — a real face, real H.264, real retriever decode path.
 */
@RunWith(AndroidJUnit4::class)
class MotionTrackingFaceDeviceTest {

  private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
  private lateinit var faceVideo: File

  @Before
  fun setUp() {
    faceVideo = File(context.cacheDir, "person_face_tracking.mp4")
    if (!faceVideo.exists() || faceVideo.length() == 0L) {
      val instrumentation = InstrumentationRegistry.getInstrumentation()
      instrumentation.context.assets.open("person_body.mp4").use { input ->
        FileOutputStream(faceVideo).use { output -> input.copyTo(output) }
      }
    }
    check(faceVideo.length() > 10_000L) { "person test video asset packaging broken" }
  }

  /** Layer 1: the detector foundation works on this device build. */
  @Test
  fun mlKitFaceDetectorFindsTheFaceOnARealDecodedFrame() {
    val retriever = MediaMetadataRetriever()
    retriever.setDataSource(faceVideo.absolutePath)
    val frame = try {
      // Same decode call shape as production: aspect-correct 640-wide detection frame.
      val vw = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
        ?.toIntOrNull() ?: 0
      val vh = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
        ?.toIntOrNull() ?: 0
      val w = TrackingSampler.DETECT_WIDTH
      val h = if (vw > 0) (w * vh.toFloat() / vw.toFloat()).roundToInt() else w
      retriever.getScaledFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST, w, h)
        ?: retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST)
    } finally {
      runCatching { retriever.release() }
    }
    assertTrue("Frame extraction returned null — the retriever path itself is broken", frame != null)

    val options = FaceDetectorOptions.Builder()
      .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
      .setMinFaceSize(0.05f)
      .build()
    val t0 = System.currentTimeMillis()
    val faces = Tasks.await(
      FaceDetection.getClient(options).process(InputImage.fromBitmap(frame!!, 0)), 30, TimeUnit.SECONDS
    )
    val ms = System.currentTimeMillis() - t0
    val box = faces.firstOrNull()?.boundingBox
    println("FACE-DEVICE-TEST: frame=${frame.width}x${frame.height} faces=${faces.size} inferenceMs=$ms box=$box")
    assertTrue(
      "ML Kit face detection returned 0 faces on a frame with a clear frontal face " +
        "(faces=${faces.size}, frame=${frame.width}x${frame.height}) — detector foundation broken",
      faces.isNotEmpty()
    )
  }

  /** Layer 2: the production live-detection path finds the face. */
  @Test
  fun productionDetectLiveFindsTheFace() {
    val engine = MotionTrackerEngine()
    val t0 = System.currentTimeMillis()
    val detections = kotlinx.coroutines.runBlocking {
      engine.detectLive(
        context = context,
        videoUri = faceVideo.absolutePath,
        timeUs = 1_000_000L,
        category = TrackingCategory.FACE
      )
    }
    println(
      "FACE-DEVICE-TEST: detectLive took ${System.currentTimeMillis() - t0}ms -> " +
        detections.joinToString { "${it.label} conf=${it.confidence} box=${it.box}" }
    )
    assertTrue(
      "MotionTrackerEngine.detectLive returned no faces on a clear face video — " +
        "the panel's live overlay can never show a box (got ${detections.size})",
      detections.isNotEmpty()
    )
  }

  /** Layer 3: the production Forward/Full tracking path produces real keyframes. */
  @Test
  fun productionAnalyzeMotionTracksTheFace() {
    val retriever = MediaMetadataRetriever()
    retriever.setDataSource(faceVideo.absolutePath)
    val durationUs = try {
      val ms = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
        ?.toLongOrNull() ?: 2_000L
      ms * 1000L
    } finally {
      runCatching { retriever.release() }
    }
    val engine = MotionTrackerEngine()
    val t0 = System.currentTimeMillis()
    val result = kotlinx.coroutines.runBlocking {
      engine.analyzeMotion(
        context = context,
        videoUri = faceVideo.absolutePath,
        targetClipId = "device_face_test",
        initialBox = NormalizedRect.DEFAULT_CENTER,
        startUs = 0L,
        durationUs = durationUs,
        category = TrackingCategory.FACE,
        onProgress = { p, msg, _ -> println("FACE-DEVICE-TEST: progress=${"%.2f".format(p)} $msg") }
      )
    }
    println(
      "FACE-DEVICE-TEST: analyzeMotion took ${System.currentTimeMillis() - t0}ms -> " +
        "${result.keyframes.size} keyframes, avgConf=${result.averageConfidence}"
    )
    assertTrue(
      "MotionTrackerEngine.analyzeMotion(FACE) completed with ZERO keyframes on a clear face video " +
        "— this is exactly the device bug 'No face detected in video'",
      result.keyframes.isNotEmpty()
    )
    assertTrue(
      "Face track impossibly short: ${result.keyframes.size} keyframes for a ${durationUs / 1000}ms clip",
      result.keyframes.size >= 2
    )
  }
}
