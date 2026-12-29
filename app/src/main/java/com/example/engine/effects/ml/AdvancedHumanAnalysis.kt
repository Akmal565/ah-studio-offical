package com.example.engine.effects.ml

import android.graphics.Bitmap
import android.graphics.RectF
import com.google.mlkit.vision.common.InputImage
import com.example.engine.ai.DetectorRetryGate
import com.google.mlkit.vision.facemesh.FaceMesh
import com.google.mlkit.vision.facemesh.FaceMeshPoint
import com.google.mlkit.vision.facemesh.FaceMeshDetection
import com.google.mlkit.vision.facemesh.FaceMeshDetectorOptions
import com.google.mlkit.vision.pose.Pose
import com.google.mlkit.vision.pose.PoseDetection
import com.google.mlkit.vision.pose.PoseLandmark
import com.google.mlkit.vision.pose.accurate.AccuratePoseDetectorOptions
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenter
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Shared per-frame human analysis. One pass feeds every deformation effect.
 * ML Kit supplies the real 468-point face topology and the subject confidence mask.
 *
 * [Mode.FULL] runs all three bundled detectors (face mesh + accurate pose + subject
 * segmentation) for body VFX. [Mode.FACES_ONLY] runs ONLY the face mesh detector -
 * this is what the Retouch mesh tracker consumes, and it matters on real devices:
 * the moment the Retouch panel opens, the first detection used to initialize THREE
 * TFLite clients at once (including accurate pose in STREAM mode, a documented native
 * crash on Tensor devices - see [poseDetector]) for results the mesh path then threw
 * away. The slim mode removes the extra native load and the extra crash surface from
 * the panel-open path.
 */
class AdvancedHumanAnalysis : AutoCloseable {
  enum class Mode { /** Face mesh only. */ FACES_ONLY, /** Face mesh + pose + subject mask. */ FULL }

  data class Vec3(val x: Float, val y: Float, val z: Float)
  data class MeshTriangle(val a: Int, val b: Int, val c: Int)
  enum class FaceRegion { FACE_BOUNDARY, FOREHEAD, EYEBROW, EYE, NOSE, CHEEK, MOUTH, JAW, CHIN, OTHER }

  data class FaceMeshState(
    val vertices: List<Vec3>,
    val triangles: List<MeshTriangle>,
    val regionIds: IntArray,
    val confidence: Float,
    val trackingId: Long,
    val bounds: RectF,
    val timestampMs: Long
  )

  data class BodyState(
    val landmarks: Map<Int, Vec3>,
    val confidence: Float,
    val trackingId: Long = 0L
  )

  data class SubjectMask(
    val width: Int,
    val height: Int,
    val confidence: FloatArray,
    val timestampMs: Long
  ) {
    fun sample(u: Float, v: Float): Float {
      if (width <= 0 || height <= 0 || confidence.isEmpty()) return 0f
      val x = (u.coerceIn(0f, 1f) * (width - 1)).toInt()
      val y = (v.coerceIn(0f, 1f) * (height - 1)).toInt()
      return confidence[y * width + x].coerceIn(0f, 1f)
    }
  }

  data class Frame(
    val width: Int,
    val height: Int,
    val timestampMs: Long,
    val faces: List<FaceMeshState>,
    val body: BodyState?,
    val mask: SubjectMask?,
    val analysisConfidence: Float
  )

  /**
   * Failed detector CREATION must never be silent: a null detector in FACES_ONLY mode means
   * planned==0 -> callback(null) -> the mesh tracker caches an empty result -> "no face" forever
   * while the panel still looks alive (the reported "face detect ni kr raha" class). The
   * once-per-instance flag keeps the log readable without hiding the failure.
   */
  @Volatile private var detectorFailureLogged = false

  private fun logDetectorFailure(what: String, t: Throwable) {
    if (detectorFailureLogged) return
    detectorFailureLogged = true
    android.util.Log.e(TAG, "FACE_DETECTOR_UNAVAILABLE $what - face detection will report NO FACE (honest), reason:", t)
    com.example.diagnostics.CrashReport.breadcrumb(
      "retouch: $what failed to initialize (${t.javaClass.simpleName}: ${t.message ?: "no message"})"
    )
  }

  /**
   * Re-arms the once-per-instance failure log when a RETRY attempt also fails, so a log reader can
   * tell "one transient blip" from "every construction attempt on this device failed". Never hides
   * a failure; only prevents one line per frame.
   */
  private fun logRetryFailure(what: String, t: Throwable, attempt: Int) {
    android.util.Log.e(TAG, "FACE_DETECTOR_UNAVAILABLE $what - construction attempt #$attempt failed, " +
      "next automatic attempt after ${DETECTOR_RETRY_INTERVAL_MS}ms, reason:", t)
    com.example.diagnostics.CrashReport.breadcrumb(
      "retouch: $what construction attempt #$attempt failed (${t.javaClass.simpleName}: ${t.message ?: "no message"})"
    )
  }

  /**
   * The FACE_MESH use case is PINNED explicitly (468 points + triangles). The library default
   * has drifted across the face-mesh betas and BOUNDING_BOX_ONLY builds return FaceMesh objects
   * with EMPTY allPoints - mapFaces then fabricated 468 zero vertices and the retouch masks
   * baked empty ("face detected, nothing changes"). Requesting the mesh use case removes the
   * ambiguity; on the (never observed) builder failure the no-options constructor is the
   * documented fallback.
   *
   * INITIALIZATION REPAIR (device report "FACE_MESH failed to initialize (NullPointerException)"):
   * the old `by lazy` had two fatal flaws. (1) It never ran the documented manual
   * MlKitContext.initializeIfNeeded repair, so on a process whose manifest provider silently
   * discovered nothing, getClient() dereferenced the missing component registry and threw a bare
   * NullPointerException. (2) lazy LATCHED the failure forever - the detector stayed null for the
   * whole process, so Retouch/AR face analysis never recovered without an app restart. The
   * detector is now constructed through a THROTTLED RETRY gate ([DetectorRetryGate]): the manual
   * repair runs before every attempt, a failure is logged honestly (breadcrumb + log, never
   * swallowed), and the next analyze() call retries after a cooldown instead of never.
   */
  @Volatile private var faceMeshDetectorInstance: com.google.mlkit.vision.facemesh.FaceMeshDetector? = null
  private val faceMeshRetryGate = DetectorRetryGate(DETECTOR_RETRY_INTERVAL_MS)
  private val faceMeshCreationLock = Any()

  private fun faceMeshDetectorOrNull(): com.google.mlkit.vision.facemesh.FaceMeshDetector? {
    faceMeshDetectorInstance?.let { return it }
    synchronized(faceMeshCreationLock) {
      faceMeshDetectorInstance?.let { return it }
      val nowMs = android.os.SystemClock.elapsedRealtime()
      if (!faceMeshRetryGate.shouldAttempt(nowMs)) return null
      val attempt = faceMeshRetryGate.failureCount + 1
      val initOk = com.example.engine.ai.MlKitBootstrap.ensureInitialized()
      if (!initOk) {
        val reason = com.example.engine.ai.MlKitBootstrap.lastFailureReason ?: "initialization returned no reason"
        val synthetic = IllegalStateException("ML Kit component registry not initialized: $reason")
        if (attempt == 1) logDetectorFailure("face-mesh detector (MlKitContext repair)", synthetic)
        else logRetryFailure("face-mesh detector (MlKitContext repair)", synthetic, attempt)
        faceMeshRetryGate.recordFailure(nowMs, reason)
        return null
      }
      val built = runCatching {
        FaceMeshDetection.getClient(
          FaceMeshDetectorOptions.Builder()
            .setUseCase(FaceMeshDetectorOptions.FACE_MESH)
            .build()
        )
      }.recoverCatching { t ->
        if (attempt == 1) logDetectorFailure("face-mesh detector (explicit FACE_MESH)", t)
        else logRetryFailure("face-mesh detector (explicit FACE_MESH)", t, attempt)
        runCatching { FaceMeshDetection.getClient() }.getOrElse { t2 ->
          logRetryFailure("face-mesh detector (no-options fallback)", t2, attempt)
          throw t2
        }
      }
      return built.getOrNull().also { detector ->
        if (detector != null) {
          faceMeshRetryGate.recordSuccess()
          android.util.Log.i(TAG, "Face mesh detector constructed on attempt #$attempt")
        } else {
          faceMeshRetryGate.recordFailure(nowMs, "both getClient attempts threw")
        }
      }
    }
  }

  /**
   * pose-detection-accurate (bundled) has a confirmed NATIVE crash on a small set of real
   * devices - JNI "fid == null in call to GetObjectField" abort (SIGABRT) inside
   * MediaPipeGraphRunner.load on Tensor (Pixel 6 / 6 Pro), googlesamples/mlkit#1039.
   * A native signal bypasses every Java handler, so the app just closes with NO crash log.
   * The documented workaround is to not use this detector on the affected hardware; the
   * FULL path then honestly reports body=null (callers already handle it).
   */
  private val accuratePoseSupported: Boolean by lazy {
    val hw = (android.os.Build.HARDWARE ?: "").lowercase(java.util.Locale.US)
    val model = (android.os.Build.MODEL ?: "").lowercase(java.util.Locale.US)
    val tensor = hw.contains("gs101") || hw.contains("gs201") || hw.contains("tensor")
    !(tensor || model.contains("pixel 6"))
  }
  private val poseDetector by lazy {
    if (!accuratePoseSupported) null else runCatching {
      PoseDetection.getClient(
        AccuratePoseDetectorOptions.Builder()
          .setDetectorMode(AccuratePoseDetectorOptions.STREAM_MODE)
          .build()
      )
    }.getOrNull()
  }
  private val segmenter: SubjectSegmenter? by lazy {
    runCatching {
      SubjectSegmentation.getClient(
        SubjectSegmenterOptions.Builder()
          .enableForegroundConfidenceMask()
          .enableMultipleSubjects(
            SubjectSegmenterOptions.SubjectResultOptions.Builder()
              .enableConfidenceMask()
              .build()
          )
          .build()
      )
    }.getOrNull()
  }

  private val faceTracks = mutableListOf<Track>()
  private val faceSmoothers = mutableMapOf<Long, TemporalLandmarkSmoother>()
  private val bodySmoothers = mutableMapOf<Int, TemporalLandmarkSmoother>()
  private var nextTrackId = 1L
  private data class Track(var id: Long, var x: Float, var y: Float, var lastSeenMs: Long)

  fun analyze(bitmap: Bitmap, timestampMs: Long, callback: (Frame?) -> Unit) =
    analyze(bitmap, timestampMs, Mode.FULL, callback)

  fun analyze(bitmap: Bitmap, timestampMs: Long, mode: Mode, callback: (Frame?) -> Unit) {
    if (bitmap.isRecycled || bitmap.width < 64 || bitmap.height < 64) {
      callback(null); return
    }
    val image = InputImage.fromBitmap(bitmap, 0)
    val lock = Any()
    var faces: List<FaceMeshState>? = null
    var body: BodyState? = null
    var mask: SubjectMask? = null
    var done = 0
    var failed = false

    // Plan the detectors FIRST (plain locals, no in-flight mutation): the completion count
    // must be fixed before any callback thread can run, otherwise a fast callback could
    // observe a half-initialized counter. The face-mesh accessor runs the throttled retry
    // gate, so a transient construction failure no longer latches for the process lifetime.
    val fDetector = faceMeshDetectorOrNull()
    val pDetector = if (mode == Mode.FULL) poseDetector else null
    val sDetector = if (mode == Mode.FULL) segmenter else null
    val planned = listOfNotNull(fDetector, pDetector, sDetector).size
    if (planned == 0) {
      // No detector available at all: honestly report nothing (callers fall back), with the
      // exact reason logged once - a silent null here poisoned every downstream cache as
      // "no face" and made the whole retouch stack look dead.
      logDetectorFailure("no face detector for FACES_ONLY analysis", IllegalStateException(
        "faceMeshDetector==null (mode=$mode); detector creation failed earlier - see FACE_DETECTOR_UNAVAILABLE"
      ))
      callback(null); return
    }

    fun finishOne() {
      synchronized(lock) {
        done++
        if (done < planned) return
        if (failed) { callback(null); return }
        val f = faces ?: emptyList()
        val conf = listOf(
          if (f.isEmpty()) 0f else f.map { it.confidence }.average().toFloat(),
          body?.confidence ?: 0f,
          mask?.let { if (it.confidence.isEmpty()) 0f else it.confidence.average().toFloat() } ?: 0f
        ).maxOrNull() ?: 0f
        callback(Frame(bitmap.width, bitmap.height, timestampMs, f, body, mask, conf.coerceIn(0f, 1f)))
      }
    }

    if (fDetector != null) {
      try {
        fDetector.process(image)
          .addOnSuccessListener { result ->
            // Listener bodies run on ML Kit's executor threads — the try/catch around
            // process() does NOT cover them. A detector whose native init half-failed can
            // hand back degenerate results (e.g. a null boundingBox -> NPE inside
            // RectF(Rect), the reported "NullPointerException on a null object reference"
            // after "face-mesh detector failed to initialize"), and an uncaught exception
            // there would kill the whole editor from a background thread. Mapping failures
            // degrade the frame honestly (faces stays null) instead; finishOne() still runs
            // exactly once so the callback contract holds.
            try {
              faces = mapFaces(result, timestampMs)
            } catch (t: Throwable) {
              android.util.Log.w(TAG, "FACE_MESH_RESULT_MAP_FAILED frame=$timestampMs reason: ${t.javaClass.simpleName}: ${t.message ?: "no message"}", t)
              com.example.diagnostics.CrashReport.breadcrumb("retouch: face-mesh result mapping failed (${t.javaClass.simpleName}: ${t.message ?: "no message"})")
            }
            finishOne()
          }
          .addOnFailureListener { t ->
            // The exact per-frame failure (model IO, bitmap format, native OOM) used to be
            // swallowed: finishOne() alone made every failed frame indistinguishable from a
            // genuine "no face in frame" - the honest-reporting contract requires the reason.
            android.util.Log.w(TAG, "FACE_MESH_FRAME_FAILED frame=$timestampMs reason: ${t.message}", t)
            finishOne()
          }
      } catch (t: Throwable) {
        android.util.Log.w(TAG, "Face mesh processing skipped", t)
        finishOne()
      }
    }

    if (pDetector != null) {
      try {
        pDetector.process(image)
          .addOnSuccessListener { result ->
            // Same contract as the face-mesh listener: mapping runs on ML Kit's thread and
            // must never crash the process; a failed mapping degrades to body=null.
            try {
              body = mapBody(result, timestampMs)
            } catch (t: Throwable) {
              android.util.Log.w(TAG, "POSE_RESULT_MAP_FAILED frame=$timestampMs reason: ${t.javaClass.simpleName}: ${t.message ?: "no message"}", t)
            }
            finishOne()
          }
          .addOnFailureListener { finishOne() }
      } catch (t: Throwable) {
        android.util.Log.w("AdvancedHumanAnalysis", "Pose detection processing skipped", t)
        finishOne()
      }
    }

    if (sDetector != null) {
      try {
        sDetector.process(image)
          .addOnSuccessListener { result ->
            try {
              val data = result.foregroundConfidenceMask
              mask = if (data != null && data.remaining() == bitmap.width * bitmap.height) {
                SubjectMask(bitmap.width, bitmap.height, FloatArray(bitmap.width * bitmap.height) { data.get() }, timestampMs)
              } else {
                // Mask resolution differs from the input frame (module version drift): skip it
                // honestly instead of throwing BufferUnderflowException on the callback thread.
                null
              }
            } catch (t: Throwable) {
              android.util.Log.w(TAG, "SEGMENTATION_RESULT_MAP_FAILED frame=$timestampMs reason: ${t.javaClass.simpleName}: ${t.message ?: "no message"}", t)
              mask = null
            }
            finishOne()
          }
          .addOnFailureListener { finishOne() }
      } catch (t: Throwable) {
        android.util.Log.w("AdvancedHumanAnalysis", "Subject segmentation processing skipped", t)
        finishOne()
      }
    }
  }

  // mapFaces / mapBody run on ML Kit callback threads and mutate shared trackers
  // (faceTracks, smoothers) - callers may overlap (FULL mode runs detectors in parallel),
  // so the mutation is instance-synchronized.
  @Synchronized
  private fun mapFaces(meshes: List<FaceMesh>, timestampMs: Long): List<FaceMeshState> {
    // A mesh without real points (BOUNDING_BOX_ONLY-style result, partial model output, or a
    // version where the mesh pass silently degraded) would map to 468 zero vertices -> inverted
    // zero bounds -> an empty mask -> pass-through, AND because the list stayed non-empty the
    // box-level fallback in RetouchDetection.meshesAt never engaged. Dropping point-less meshes
    // makes the result honestly empty so the fallback chain (real detection geometry) runs.
    val usable = meshes.filter { it.allPoints.size >= MIN_REAL_MESH_POINTS }
    if (usable.size != meshes.size) {
      android.util.Log.w(TAG, "FACE_MESH_DEGENERATE dropped ${meshes.size - usable.size} point-less mesh(es) frame=$timestampMs (points < $MIN_REAL_MESH_POINTS)")
    }
    val raw = usable.map { mesh ->
      val points = mesh.allPoints
      val vertices = MutableList(468) { Vec3(0f, 0f, 0f) }
      points.forEach { point ->
        val index = point.index
        if (index in 0 until 468) {
          vertices[index] = Vec3(point.position.x, point.position.y, point.position.z)
        }
      }
      @Suppress("UNCHECKED_CAST")
      val mlTriangles = mesh.allTriangles as List<com.google.mlkit.vision.common.Triangle<FaceMeshPoint>>
      val triangles = mlTriangles.mapNotNull { t ->
        val p: List<FaceMeshPoint> = t.getAllPoints()
        if (p.size != 3) null else MeshTriangle(p[0].index, p[1].index, p[2].index)
      }
      val bounds = RectF(mesh.boundingBox)
      val regionIds = classifyRegions(mesh)
      val confidence = if (vertices.isEmpty()) 0f else 1f
      Triple(bounds, vertices, Triple(triangles, regionIds, confidence))
    }

    return raw.map { item ->
      val centerX = item.first.centerX()
      val centerY = item.first.centerY()
      val id = assignTrack(
        centerX, centerY, timestampMs,
        faceSpan = maxOf(item.first.width(), item.first.height()),
      )
      val smoother = faceSmoothers.getOrPut(id) { TemporalLandmarkSmoother() }
      val state = smoother.update(id, centerX, centerY, item.third.third, timestampMs)
      val shiftX = state.x - centerX
      val shiftY = state.y - centerY
      val smoothedVertices = item.second.map { v ->
        Vec3(v.x + shiftX, v.y + shiftY, v.z)
      }
      FaceMeshState(smoothedVertices, item.third.first, item.third.second, item.third.third, id, item.first, timestampMs)
    }
  }

  private fun classifyRegions(mesh: FaceMesh): IntArray {
    val points = mesh.allPoints.associateBy { it.index }
    val bounds = RectF(mesh.boundingBox)
    val w = max(1f, bounds.width())
    val h = max(1f, bounds.height())
    val eyePtsL = mesh.getPoints(com.google.mlkit.vision.facemesh.FaceMesh.LEFT_EYE)
    val eyePtsR = mesh.getPoints(com.google.mlkit.vision.facemesh.FaceMesh.RIGHT_EYE)
    val eye = eyePtsL.map { it.index }.toSet()
    val eyeR = eyePtsR.map { it.index }.toSet()
    val brow = (mesh.getPoints(com.google.mlkit.vision.facemesh.FaceMesh.LEFT_EYEBROW_TOP) +
      mesh.getPoints(com.google.mlkit.vision.facemesh.FaceMesh.LEFT_EYEBROW_BOTTOM) +
      mesh.getPoints(com.google.mlkit.vision.facemesh.FaceMesh.RIGHT_EYEBROW_TOP) +
      mesh.getPoints(com.google.mlkit.vision.facemesh.FaceMesh.RIGHT_EYEBROW_BOTTOM)).map { it.index }.toSet()
    val mouth = (mesh.getPoints(com.google.mlkit.vision.facemesh.FaceMesh.UPPER_LIP_TOP) +
      mesh.getPoints(com.google.mlkit.vision.facemesh.FaceMesh.UPPER_LIP_BOTTOM) +
      mesh.getPoints(com.google.mlkit.vision.facemesh.FaceMesh.LOWER_LIP_TOP) +
      mesh.getPoints(com.google.mlkit.vision.facemesh.FaceMesh.LOWER_LIP_BOTTOM)).map { it.index }.toSet()
    val nose = mesh.getPoints(com.google.mlkit.vision.facemesh.FaceMesh.NOSE_BRIDGE).map { it.index }.toSet()
    val oval = mesh.getPoints(com.google.mlkit.vision.facemesh.FaceMesh.FACE_OVAL).map { it.index }.toSet()

    // Oriented face axes from eye centroids so tilted heads classify forehead/cheek/jaw/chin cleanly.
    var ux = 1f; var uy = 0f
    if (eyePtsL.isNotEmpty() && eyePtsR.isNotEmpty()) {
      val lx = eyePtsL.map { it.position.x }.average().toFloat()
      val ly = eyePtsL.map { it.position.y }.average().toFloat()
      val rx = eyePtsR.map { it.position.x }.average().toFloat()
      val ry = eyePtsR.map { it.position.y }.average().toFloat()
      val dx = rx - lx; val dy = ry - ly
      val len = sqrt(dx * dx + dy * dy)
      if (len > 1e-3f) {
        ux = dx / len; uy = dy / len
        if (ux < 0f) { ux = -ux; uy = -uy }
      }
    }
    val vx = -uy; val vy = ux
    val cx = bounds.centerX(); val cy = bounds.centerY()
    var uMin = Float.MAX_VALUE; var uMax = -Float.MAX_VALUE
    var vMin = Float.MAX_VALUE; var vMax = -Float.MAX_VALUE
    for (pt in mesh.allPoints) {
      val dx = pt.position.x - cx; val dy = pt.position.y - cy
      val u = dx * ux + dy * uy
      val v = dx * vx + dy * vy
      if (u < uMin) uMin = u; if (u > uMax) uMax = u
      if (v < vMin) vMin = v; if (v > vMax) vMax = v
    }
    val uSpan = max(1f, uMax - uMin)
    val vSpan = max(1f, vMax - vMin)

    return IntArray(468) { index ->
      val p = points[index]?.position
      when {
        index in oval -> FaceRegion.FACE_BOUNDARY.ordinal
        index in eye || index in eyeR -> FaceRegion.EYE.ordinal
        index in brow -> FaceRegion.EYEBROW.ordinal
        index in mouth -> FaceRegion.MOUTH.ordinal
        index in nose -> FaceRegion.NOSE.ordinal
        p == null -> FaceRegion.OTHER.ordinal
        else -> {
          val dx = p.x - cx; val dy = p.y - cy
          val nx = (((dx * ux + dy * uy) - uMin) / uSpan).coerceIn(0f, 1f)
          val ny = (((dx * vx + dy * vy) - vMin) / vSpan).coerceIn(0f, 1f)
          when {
            ny < .22f -> FaceRegion.FOREHEAD.ordinal
            ny > .82f -> if (nx in .28f.. .72f) FaceRegion.CHIN.ordinal else FaceRegion.JAW.ordinal
            nx < .25f || nx > .75f -> FaceRegion.CHEEK.ordinal
            ny > .68f -> FaceRegion.JAW.ordinal
            else -> FaceRegion.OTHER.ordinal
          }
        }
      }
    }
  }

  @Synchronized
  private fun mapBody(pose: Pose, timestampMs: Long): BodyState? {
    val ls = pose.getPoseLandmark(PoseLandmark.LEFT_SHOULDER)
    val rs = pose.getPoseLandmark(PoseLandmark.RIGHT_SHOULDER)
    val confidence = pose.allPoseLandmarks.map { it.inFrameLikelihood }.average().toFloat()
    if (ls == null && rs == null) return null
    val map = pose.allPoseLandmarks.associate { landmark ->
      val rawX = landmark.position3D.x
      val rawY = landmark.position3D.y
      val smoother = bodySmoothers.getOrPut(landmark.landmarkType) { TemporalLandmarkSmoother() }
      val state = smoother.update(landmark.landmarkType.toLong(), rawX, rawY, landmark.inFrameLikelihood, timestampMs)
      landmark.landmarkType to Vec3(state.x, state.y, landmark.position3D.z)
    }
    return BodyState(map, confidence.coerceIn(0f, 1f))
  }

  suspend fun analyzeSuspending(bitmap: Bitmap, timestampMs: Long): Frame? =
    analyzeSuspending(bitmap, timestampMs, Mode.FULL)

  suspend fun analyzeSuspending(bitmap: Bitmap, timestampMs: Long, mode: Mode): Frame? =
    suspendCancellableCoroutine { continuation ->
      analyze(bitmap, timestampMs, mode) { frame ->
        if (continuation.isActive) continuation.resume(frame)
      }
      continuation.invokeOnCancellation { }
    }

  private fun assignTrack(x: Float, y: Float, now: Long, faceSpan: Float): Long {
    // Normalized gate (2026-12-28, 20-agent audit - BUG-B root cause #2): the gate used to be a
    // raw 0.35 PIXELS compared against pixel-space bounding-box centers - smaller than ML Kit's
    // own frame-to-frame jitter - so virtually every frame spawned a fresh track id and the
    // per-track TemporalLandmarkSmoother never accumulated more than one sample: the
    // detector-level landmark smoothing was effectively DEAD (masks jittered frame to frame).
    // The gate is now face-relative (25% of the face span): normal head motion and detector
    // jitter stay on one track (smoothing finally accumulates), a genuinely new or crossing
    // face still re-keys, and stale smoothers are pruned with the tracks.
    val maxDistance = 0.25f * maxOf(1f, faceSpan)
    val existing = faceTracks.minByOrNull { distance(it.x, it.y, x, y) }
    if (existing != null && distance(existing.x, existing.y, x, y) <= maxDistance) {
      existing.x = x; existing.y = y; existing.lastSeenMs = now
      faceTracks.removeAll { now - it.lastSeenMs > 500L }
      faceSmoothers.keys.retainAll(faceTracks.map { it.id }.toSet())
      return existing.id
    }
    val track = Track(nextTrackId++, x, y, now)
    faceTracks.add(track)
    faceTracks.removeAll { now - it.lastSeenMs > 500L }
    faceSmoothers.keys.retainAll(faceTracks.map { it.id }.toSet())
    return track.id
  }

  private fun distance(ax: Float, ay: Float, bx: Float, by: Float): Float {
    val dx = ax - bx
    val dy = ay - by
    return sqrt(dx * dx + dy * dy)
  }

  override fun close() {
    // Close only what was ACTUALLY constructed. The old `faceMeshDetector?.close()` evaluated
    // the lazy delegate, which CONSTRUCTED a detector (a full native model load) just to close
    // it - on a device where construction fails it also fired the failure path during teardown.
    val mesh = faceMeshDetectorInstance
    faceMeshDetectorInstance = null
    if (mesh != null) runCatching { mesh.close() }
    runCatching { poseDetector?.close() }
    runCatching { segmenter?.close() }
  }

  companion object {
    private const val TAG = "AdvancedHumanAnalysis"

    /**
     * Minimum real mesh points for a detection to count as a mesh. The ML Kit face mesh in
     * FACE_MESH mode returns 468 points; BOUNDING_BOX_ONLY-style results return 0. The margin
     * (100) keeps honestly partial detections usable while rejecting degenerate ones.
     */
    const val MIN_REAL_MESH_POINTS = 100

    /**
     * Cooldown between detector construction attempts after a failure (see [DetectorRetryGate]).
     * Chosen so a transient registry failure recovers within a few preview frames' worth of
     * analysis while a permanently broken device does not pay a native model load per frame.
     */
    const val DETECTOR_RETRY_INTERVAL_MS = 4_000L
  }
}
