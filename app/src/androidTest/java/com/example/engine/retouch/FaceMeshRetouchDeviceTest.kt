package com.example.engine.retouch

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.engine.effects.ml.AdvancedHumanAnalysis
import com.example.engine.retouch.mesh.RetouchFaceMesh
import com.example.engine.retouch.mesh.RetouchMeshSanitizer
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.facemesh.FaceMeshDetection
import com.google.mlkit.vision.facemesh.FaceMeshDetectorOptions
import com.google.mlkit.vision.facemesh.FaceMeshDetectorOptions.FACE_MESH
import com.google.android.gms.tasks.Tasks.await
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * DEVICE EVIDENCE for the "face detect ni kr raha" retouch defect class - the REAL ML Kit face
 * mesh model and the REAL production detection chain on a REAL face (the bundled person video).
 *
 * Three layers, so a CI failure names the broken stage instead of hiding behind a swallowed
 * exception (the exact failure mode this repair closed - detector-creation and per-frame
 * failures used to be silent and the result was cached as a valid "no face"):
 *
 *  1. FOUNDATION - the pinned explicit FACE_MESH use case (468 points) detects the face AND
 *     returns REAL mesh points. A bounding-box-only result (the version-drift / default-mode
 *     regression class: FaceMesh objects with EMPTY allPoints) fails here with the exact
 *     reason - this is the assertion that pins the AdvancedHumanAnalysis detector options.
 *  2. PRODUCTION ANALYSIS - [AdvancedHumanAnalysis] FACES_ONLY mode (the exact mode
 *     ClipMeshTracker runs) returns faces whose vertices are NOT degenerate.
 *  3. PRODUCTION TRACKER - [com.example.engine.retouch.mesh.ClipMeshTracker] (real decode +
 *     real inference + convert + sanitize) returns a usable, non-approximate mesh - the exact
 *     object the RetouchStage consumes to bake the skin mask.
 */
@RunWith(AndroidJUnit4::class)
class FaceMeshRetouchDeviceTest {

  private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
  private lateinit var faceVideo: File

  @Before
  fun setUp() {
    faceVideo = File(context.cacheDir, "person_face_mesh_retouch.mp4")
    if (!faceVideo.exists() || faceVideo.length() == 0L) {
      val instrumentation = InstrumentationRegistry.getInstrumentation()
      instrumentation.context.assets.open("person_body.mp4").use { input ->
        FileOutputStream(faceVideo).use { output -> input.copyTo(output) }
      }
    }
    check(faceVideo.length() > 10_000L) { "person test video asset packaging broken" }
  }

  private fun decodedFrameAt(timeUs: Long): Bitmap {
    val retriever = MediaMetadataRetriever()
    retriever.setDataSource(faceVideo.absolutePath)
    val frame = try {
      retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
        ?: retriever.getFrameAtTime(0L)
    } finally {
      runCatching { retriever.release() }
    }
    return frame ?: throw AssertionError("frame extraction returned null - the retriever path itself is broken")
  }

  /** Layer 1: the pinned FACE_MESH use case returns REAL mesh points on a real face. */
  @Test
  fun pinnedFaceMeshUseCaseReturnsRealPointsOnARealFace() {
    val frame = decodedFrameAt(1_000_000L)
    val detector = FaceMeshDetection.getClient(
      FaceMeshDetectorOptions.Builder().setUseCase(FACE_MESH).build()
    )
    val t0 = System.currentTimeMillis()
    val meshes = await(detector.process(InputImage.fromBitmap(frame, 0)), 30, TimeUnit.SECONDS)
    val ms = System.currentTimeMillis() - t0
    val points = meshes.firstOrNull()?.allPoints?.size ?: 0
    println(
      "FACE-MESH-DEVICE-TEST: frame=${frame.width}x${frame.height} meshes=${meshes.size} " +
        "points=$points minRequired=${AdvancedHumanAnalysis.MIN_REAL_MESH_POINTS} inferenceMs=$ms"
    )
    assertTrue(
      "ML Kit face mesh returned 0 faces on a frame with a clear frontal face - detector foundation broken",
      meshes.isNotEmpty()
    )
    assertTrue(
      "THE ROOT-CAUSE CONTRACT: the FACE_MESH use case must return real mesh points " +
        "(got $points points; a bounding-box-only result returns 0 and every retouch mask bakes empty)",
      points >= AdvancedHumanAnalysis.MIN_REAL_MESH_POINTS
    )
    assertTrue(
      "the mesh model must return the triangle topology the region classifier consumes",
      (meshes.firstOrNull()?.allTriangles?.size ?: 0) > 0
    )
  }

  /** Layer 2: the production FACES_ONLY analysis produces non-degenerate face geometry. */
  @Test
  fun productionFacesOnlyAnalysisProducesRealFaceGeometry() {
    val frame = decodedFrameAt(1_000_000L)
    val analysis = AdvancedHumanAnalysis()
    try {
      val result = kotlinx.coroutines.runBlocking {
        analysis.analyzeSuspending(frame, 1000L, AdvancedHumanAnalysis.Mode.FACES_ONLY)
      }
      assertTrue("FACES_ONLY analysis returned null - every detector failed (see FACE_DETECTOR_UNAVAILABLE log)", result != null)
      assertTrue(
        "FACES_ONLY analysis found no face on a real frontal face (faces=${result?.faces?.size ?: 0})",
        result!!.faces.isNotEmpty()
      )
      val face = result.faces.first()
      val nonZero = face.vertices.count { it.x != 0f || it.y != 0f }
      assertTrue(
        "mesh vertices are degenerate (nonZero=$nonZero of ${face.vertices.size}) - " +
          "the point-less-mesh regression the sanitizer guards against",
        nonZero >= AdvancedHumanAnalysis.MIN_REAL_MESH_POINTS
      )
      assertTrue("face bounds must be a real region", face.bounds.width() > 1f && face.bounds.height() > 1f)
    } finally {
      analysis.close()
    }
  }

  /** Layer 3: the production tracker end-to-end (decode -> infer -> convert -> sanitize). */
  @Test
  fun productionMeshTrackerReturnsUsableMeshForTheRetouchStage() {
    val tracker = com.example.engine.retouch.mesh.ClipMeshTracker(
      context, uriFor = { faceVideo.absolutePath },
    )
    try {
      val clipId = "device_test_clip"
      val meshes: List<RetouchFaceMesh> = tracker.meshAt(clipId, 1_000_000L, blocking = true)
      println(
        "FACE-MESH-DEVICE-TEST: tracker meshes=${meshes.size} " +
          "approx=${meshes.any { it.isApproximate }} usable=${meshes.all { RetouchMeshSanitizer.isUsable(it) }}"
      )
      assertTrue(
        "the production tracker returned NO mesh for a real frontal face - " +
          "retouch would honestly report NO_FACE and the user sees no skin change",
        meshes.isNotEmpty()
      )
      assertTrue(
        "every mesh the tracker returns must pass the sanitizer (the RetouchStage consumes them verbatim)",
        meshes.all { RetouchMeshSanitizer.isUsable(it) }
      )
      assertTrue(
        "the mesh-tracker path must produce REAL mesh geometry, not the approximate fallback",
        meshes.none { it.isApproximate }
      )
      val m = meshes.first()
      val regions = (0 until m.vertexCount).map { m.regionOf(it) }.toSet()
      assertTrue(
        "the real mesh must carry the eye/mouth FEATURE regions the skin-mask exclusions need",
        regions.contains(RetouchFaceMesh.REGION_EYE) && regions.contains(RetouchFaceMesh.REGION_MOUTH)
      )
    } finally {
      tracker.shutdown()
    }
  }
}
