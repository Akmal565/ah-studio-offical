package com.example.engine.retouch.detection

import com.ahstudio.face.core.TrackedFace
import com.ahstudio.face.deformation.FaceWarpRegistry
import com.ahstudio.face.tracking.ClipFaceTracker
import com.example.engine.retouch.RetouchEngineHost
import com.example.engine.retouch.mesh.ClipMeshTracker
import com.example.engine.retouch.mesh.RetouchFallbackMesh
import com.example.engine.retouch.mesh.RetouchFaceMesh
import com.example.engine.retouch.mesh.RetouchFaceSource

/**
 * Detection facades for the retouch system. These are THIN adapters over the project's existing
 * detection engines (no duplicate detectors - rule 8):
 *
 *  - [FaceMeshEngine] -> [ClipMeshTracker]: 468-point ML Kit face mesh + region labels.
 *  - [FaceDetectionEngine] -> the existing FaceWarpFaceSource (ClipFaceTracker / motion fallback):
 *    box + 12 landmarks, used to build approximate region layouts when mesh detection is
 *    unavailable on the device.
 *  - [MultiFaceDetector] -> any source, multi-face with stable identity slots.
 *  - [FaceMaskGenerator] -> RetouchMaskBaker (region mask textures).
 */
/**
 * Honest per-clip face-detection status for the UI and diagnostics. NEVER fakes success: when
 * no valid face geometry exists at the requested frame the reason says exactly why, and the UI
 * shows the "No Face Detected" state instead of pretending an effect is running.
 */
data class RetouchDetectionStatus(
  val clipId: String,
  val sourceTimeUs: Long,
  val faces: Int,
  /** True when only the box-level fallback is available (coarser region boundaries). */
  val approximate: Boolean,
  /**
   * ok                  - real 468-point mesh(es) at this frame.
   * approximate_box     - detection-driven box fallback (no 468 mesh on this device).
   * no_result_yet       - sources exist; nothing cached at this exact frame yet (analysis running).
   * no_face_at_time     - detectors ran and found no face at this frame.
   * no_source           - no detection source installed for this session.
   */
  val reason: String,
  val atMs: Long,
)

object RetouchDetection {

  /** Preferred source: real 468-point mesh. */
  @Volatile var meshSource: RetouchFaceSource? = null

  /** Box-level fallback source (the face-warp stack's source). */
  @Volatile var boxSource: com.ahstudio.face.deformation.FaceWarpFaceSource? = null

  private val statuses = java.util.concurrent.ConcurrentHashMap<String, RetouchDetectionStatus>()

  /** Last honest detection status recorded for [clipId] (null = never queried). */
  fun statusFor(clipId: String): RetouchDetectionStatus? = statuses[clipId]

  private fun record(clipId: String, sourceTimeUs: Long, faces: Int, approximate: Boolean, reason: String) {
    statuses[clipId] = RetouchDetectionStatus(clipId, sourceTimeUs, faces, approximate, reason, System.currentTimeMillis())
  }

  /**
   * Returns meshes for the frame: real meshes when available, otherwise approximate layouts
   * built from the tracked boxes (still real detection-driven geometry, marked approximate).
   * Degenerate meshes (all-zero vertices, collapsed/inverted bounds - the point-less
   * BOUNDING_BOX_ONLY-style detection class) are rejected BEFORE the non-empty check, so a
   * garbage mesh result honestly falls through to the box-level fallback instead of blocking
   * it with geometry that bakes an empty mask.
   * When NOTHING is detected the returned list is empty and [statusFor] carries the exact
   * reason - callers must not synthesize a face at an arbitrary location.
   */
  fun meshesAt(clipId: String, sourceTimeUs: Long, blocking: Boolean): List<RetouchFaceMesh> {
    val mesh = meshSource
    // A mesh-source failure is NOT a "no face" answer. In the export (`blocking = true`) the failure
    // used to be swallowed here, the box fallback then found nothing, and the frame was rendered
    // UNRETOUCHED while the export reported success - the pipeline's own contract is the opposite
    // ("a decode failure is not a detection result; the export path fails loudly"). The exception is
    // therefore kept and rethrown when neither source produced real geometry.
    var meshFailure: Throwable? = null
    if (mesh != null) {
      // The export gets exactly one retry: the tracker deliberately does not cache a decode failure
      // ("the next request retries"), and a single transient `MediaMetadataRetriever` hiccup must
      // not cost the user a finished export. A second failure is real and is reported below.
      val attempts = if (blocking) 2 else 1
      for (attempt in 0 until attempts) {
        meshFailure = null
        val meshes = runCatching { mesh.meshAt(clipId, sourceTimeUs, blocking) }
          .onFailure { meshFailure = it }
          .getOrDefault(emptyList())
        val usable = com.example.engine.retouch.mesh.RetouchMeshSanitizer.usableOnly(meshes)
        if (usable.isNotEmpty()) {
          record(clipId, sourceTimeUs, usable.size, false, "ok")
          return usable
        }
        if (meshFailure == null) break
      }
    }
    val box = boxSource ?: FaceWarpRegistry.faceSource
    if (box == null) {
      record(clipId, sourceTimeUs, 0, false, "no_source")
      return emptyList()
    }
    val faces = runCatching { box.facesAt(clipId, sourceTimeUs, blocking) }.getOrDefault(emptyList())
    if (faces.isNotEmpty()) {
      record(clipId, sourceTimeUs, faces.size, true, "approximate_box")
      // Audit E2: the fallback keys by the tracker's STABLE track id (MultiFaceTracker assigns
      // one id per person and re-assigns it across frames), NOT by the per-frame list index.
      // The old face_${idx+1} keys swapped identities between two people whenever their
      // detection order changed, silently trading each other's retouch settings.
      return faces.map { f -> RetouchFallbackMesh.fromTrackedFace(f, "face_${f.trackId.value}") }
    }
    val failure = meshFailure
    if (blocking && failure != null) {
      record(clipId, sourceTimeUs, 0, false, "detection_failed")
      throw IllegalStateException(
        "Retouch detection failed for $clipId@$sourceTimeUs; the export must not write an " +
          "unretouched frame and call it a success",
        failure
      )
    }
    record(
      clipId, sourceTimeUs, 0, false,
      if (mesh == null) "no_face_at_time" else if (blocking) "no_face_at_time" else "no_result_yet",
    )
    return emptyList()
  }

  /** Box faces for callers that need the classic result (identity chips, fallback). */
  fun boxesAt(clipId: String, sourceTimeUs: Long, blocking: Boolean): List<TrackedFace> {
    val box = boxSource ?: FaceWarpRegistry.faceSource ?: return emptyList()
    return runCatching { box.facesAt(clipId, sourceTimeUs, blocking) }.getOrDefault(emptyList())
  }

  /** Warms both sources for export. Returns samples warmed. */
  fun warmAll(clipId: String, timesUs: List<Long>, deadlineMs: Long): Int {
    var n = 0
    meshSource?.let { n += runCatching { it.warmAll(clipId, timesUs, deadlineMs) }.getOrDefault(0) }
    (boxSource ?: FaceWarpRegistry.faceSource)?.let {
      n += runCatching { it.warmAll(clipId, timesUs, deadlineMs) }.getOrDefault(0)
    }
    return n
  }

  fun requestAhead(clipId: String, timesUs: List<Long>) {
    meshSource?.let { runCatching { it.requestAhead(clipId, timesUs) } }
    (boxSource ?: FaceWarpRegistry.faceSource)?.let { runCatching { it.requestAhead(clipId, timesUs) } }
  }

  /**
   * Seek invalidation (2026-12-28, BUG-B mask-drift fix): forwarded to the mesh source so a
   * scrub never serves the pre-seek held mesh (the mask used to sit at the OLD position for up
   * to the hold window after a seek). 2026-12-29 (16-agent audit): also invalidates the BOX
   * face source (ClipFaceTracker) - the warp / beauty / AR stack reads it and used to render
   * at the pre-seek face position for up to its 800 ms hold window. Never throws.
   */
  fun onSeek(clipId: String) {
    meshSource?.let { runCatching { it.onSeek(clipId) } }
    (boxSource ?: FaceWarpRegistry.faceSource)?.let { runCatching { it.onSeek(clipId) } }
  }
}

/** Named facades required by the retouch architecture (each delegates to [RetouchDetection]). */
object FaceDetectionEngine {
  fun detect(clipId: String, sourceTimeUs: Long, blocking: Boolean): List<TrackedFace> =
    RetouchDetection.boxesAt(clipId, sourceTimeUs, blocking)
}

object FaceMeshEngine {
  fun meshAt(clipId: String, sourceTimeUs: Long, blocking: Boolean): List<RetouchFaceMesh> =
    RetouchDetection.meshesAt(clipId, sourceTimeUs, blocking)
}

object FaceLandmarkEngine {
  /** Landmark points of the primary face at the given time (mesh when available). */
  fun primaryMesh(clipId: String, sourceTimeUs: Long, blocking: Boolean): RetouchFaceMesh? =
    RetouchDetection.meshesAt(clipId, sourceTimeUs, blocking).maxByOrNull { it.width() * it.height() }
}

object MultiFaceDetector {
  fun detectAll(clipId: String, sourceTimeUs: Long, blocking: Boolean): List<RetouchFaceMesh> =
    RetouchDetection.meshesAt(clipId, sourceTimeUs, blocking)
}

object FaceIdentityTrackerFacade {
  /** Stable per-face keys for the detected faces (temporal tracking consistency). */
  fun faceKeys(meshes: List<RetouchFaceMesh>): List<String> = meshes.map { it.faceKey }
}

object FaceMaskGenerator {
  fun generate(mesh: RetouchFaceMesh, edge: Int, fingerprint: Long) =
    com.example.engine.retouch.core.RetouchMaskBaker.bake(mesh, edge, fingerprint)
}

/** Wires the system-wide sources (called once from the ViewModel when retouch activates). */
object RetouchSourceInstaller {
  @Volatile private var meshTracker: ClipMeshTracker? = null

  /**
   * True once this session decided to skip the mesh stack because the PREVIOUS process died
   * inside detection (native signal, no Java crash log - see
   * com.example.diagnostics.RetouchDetectionCanary). The panel then runs on the box-level
   * fallback (RetouchFallbackMesh) instead of crash-looping on the same native model; the
   * flag resets with the process so the real stack is re-probed next launch.
   */
  @Volatile var meshDisabledThisSession: Boolean = false
    private set

  /**
   * CRASH-CLASS FIX (duplicate initialization): the Retouch panel arms this from TWO threads at
   * once - the overlay's detection coroutine (retouchPreviewFaces -> ensureRetouchSources) and the
   * main thread's first retouch commit. Two racing callers could both pass the outer null check
   * and build TWO ClipMeshTrackers (duplicate ML detector pools + duplicate retriever pools that
   * nothing ever releases). Double-checked locking makes the install idempotent.
   *
   * @param onMeshReady invoked on a worker thread when a PREVIEW mesh analysis for a clip
   *   finishes (fresh computation, not a cache hit). The ViewModel repaints the paused frame
   *   with it - without that hook the first preset tap stayed invisible until the next
   *   interaction (async result never refreshed the paused preview).
   */
  fun ensure(
    context: android.content.Context,
    uriFor: (String) -> String?,
    onMeshReady: ((String) -> Unit)? = null,
  ) {
    if (RetouchDetection.meshSource == null) {
      synchronized(this) {
        if (RetouchDetection.meshSource == null && !meshDisabledThisSession) {
          if (com.example.diagnostics.RetouchDetectionCanary.consumePreviousDeath()) {
            // NATIVE-DEATH CANARY: the previous process died inside the ML analysis (an
            // abort signal - no last_crash.txt, which is the user's "crash but no report"
            // case). Run this session on the honest box-level fallback; the marker is
            // consumed, so the NEXT launch re-probes the real mesh stack and self-heals
            // a transient death instead of crash-looping on the same native model.
            meshDisabledThisSession = true
            com.example.diagnostics.CrashReport.breadcrumb(
              "retouch: previous session died inside detection - mesh stack disabled this session, box fallback active"
            )
            android.util.Log.w(TAG, "RetouchDetectionCanary fired: mesh stack disabled for this session (previous native death during analysis)")
          } else {
            // CRASH-CLASS FIX: construction itself is a panel-open crash vector (thread-pool /
            // allocation failures on low-memory devices - test scenario 8). A failed mesh stack
            // must degrade to "no mesh source" (the panel falls back to FACE_PRIMARY and the
            // box-level source), logged and recoverable - the tracker is re-attempted on the
            // next ensure() call. It must never take the panel down.
            try {
              val tracker = ClipMeshTracker(context, uriFor)
              meshTracker = tracker
              RetouchDetection.meshSource = tracker
              RetouchEngineHost.meshSource = tracker
            } catch (t: Throwable) {
              meshTracker = null
              RetouchDetection.meshSource = null
              RetouchEngineHost.meshSource = null
              android.util.Log.e(TAG, "face-mesh stack init failed - retouch continues with the box-level fallback source", t)
            }
          }
        }
      }
    }
    if (onMeshReady != null) meshTracker?.onMeshReady = onMeshReady
    RetouchDetection.boxSource = FaceWarpRegistry.faceSource
  }

  fun currentTracker(): ClipMeshTracker? = meshTracker

  /**
   * Session teardown (16-agent memory audit): the mesh tracker is a process-wide singleton whose
   * per-clip caches, analyzer pools and per-clip MediaMetadataRetriever pools survived project
   * close for the whole process lifetime. Shutting down + clearing the references here lets the
   * next `ensure()` lazily rebuild a clean tracker (it is idempotent and crash-guarded), so a
   * long multi-project session no longer accumulates every analyzed clip's native resources.
   */
  fun shutdown() {
    synchronized(this) {
      runCatching { meshTracker?.shutdown() }
      meshTracker = null
      RetouchDetection.meshSource = null
      RetouchEngineHost.meshSource = null
    }
  }

  fun release(clipId: String) {
    meshTracker?.release(clipId)
    RetouchEngineHost.onStateChanged?.invoke(clipId)
  }

  private const val TAG = "RetouchSourceInstaller"
}
