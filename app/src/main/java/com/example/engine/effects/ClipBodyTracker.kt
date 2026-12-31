package com.example.engine.effects

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import com.ahstudio.face.core.Vec2
import com.example.engine.ai.MlKitDetectorPool
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.pose.PoseLandmark
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pose source for body reshape. Detection runs off the caller thread.
 * Preview never blocks: it reuses a pose within [HOLD_US]. Export waits for this frame.
 *
 * Temporal stability (why the reshape used to look different in every scene):
 *  - Results live in a timestamp-keyed per-clip LRU (the old single-slot cache kept exactly ONE
 *    pose per clip, so the export prewarm overwrote itself down to the last frame and every
 *    rendered frame re-detected on the GL thread).
 *  - A failed / missing detection coasts to the last-good pose within [COAST_US] instead of
 *    dropping the warp to identity for individual frames (the mid-clip flicker).
 *  - Landmarks are EMA-smoothed per clip, so per-frame ML jitter cannot wobble the warp.
 *  - The [MediaMetadataRetriever] is reused per clip (the old code re-opened the container for
 *    every single frame), and detection samples at 640px for steadier landmarks.
 */
class ClipBodyTracker(
  private val context: Context,
  private val uriFor: (String) -> String?,
  /**
   * Optional compositor-rasterised source. The supplier returns an OWNED bitmap: the detection
   * task recycles it on completion. The default registry returns a fresh copy for each lookup.
   */
  private val bitmapFor: (String) -> Bitmap? = { id -> BodyLayerBitmapRegistry.get(id) },
  /** Distinguishes compositor raster layers from media whose URI is temporarily unavailable. */
  private val rasterSourceFor: (String) -> Boolean = { id -> uriFor(id) == null },
) : BodyPoseSource {

  /** Fired (off the GL thread) after a new detection lands, so a paused preview can re-render. */
  override var onPoseDetected: ((String) -> Unit)? = null

  // CapCut-style parallel tracking: 4 ML Kit detections in parallel saturates the big cores on
  // modern phones (Snapdragon / Exynos / Tensor all expose 4+). Each call still has to serialise
  // per-clip on `retrieverLocks` because `MediaMetadataRetriever` is not thread-safe, but
  // different clips run in parallel — which is the common multi-clip project case.
  private val executor = Executors.newFixedThreadPool(4) { r ->
    Thread(r, "body-track").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 }
  }
  private val inflight = ConcurrentHashMap.newKeySet<String>()

  /** Owned raster input whose cancellation and detector-completion recycling are idempotent. */
  private inner class OwnedRaster(val bitmap: Bitmap) {
    private val claimed = AtomicBoolean(false)
    private val recycled = AtomicBoolean(false)

    @Synchronized
    fun claim(): Boolean {
      if (recycled.get()) return false
      claimed.set(true)
      return true
    }

    /** Safe for timeout/teardown only while no detector has claimed the input. */
    @Synchronized
    fun recycleIfUnclaimed() {
      if (!claimed.get()) recycleLocked()
    }

    /** Detector completion may recycle a claimed input exactly once. */
    @Synchronized
    fun recycle() = recycleLocked()

    private fun recycleLocked() {
      if (!recycled.compareAndSet(false, true)) return
      bitmap.recycle()
      pendingRaster.remove(this)
    }
  }

  private val pendingRaster = ConcurrentHashMap.newKeySet<OwnedRaster>()

  /** Per-clip locks so parallel workers never touch one clip's MediaMetadataRetriever at once. */
  private val retrieverLocks = ConcurrentHashMap<String, Any>()

  /** Timestamp-keyed pose history per clip (access-ordered, oldest evicted beyond [MAX_HISTORY]). */
  private val histories = HashMap<String, LinkedHashMap<Long, BodyPose>>()

  /** Last successfully detected pose per clip: the coasting source when a frame fails. */
  private val lastGood = ConcurrentHashMap<String, Pair<Long, BodyPose>>()

  /** Reused retrievers per clip (bounded); each open() costs a container parse per frame otherwise. */
  private val retrievers = object : LinkedHashMap<String, MediaMetadataRetriever>(4, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, MediaMetadataRetriever>): Boolean {
      if (size <= MAX_RETRIEVERS) return false
      runCatching { eldest.value.release() }
      return true
    }
  }

  override fun poseAt(clipId: String, sourceTimeUs: Long, blocking: Boolean): BodyPose? {
    val cached = nearest(clipId, sourceTimeUs, if (blocking) BLOCK_TOLERANCE_US else HOLD_US)
    if (cached != null) return cached
    if (!blocking) {
      if (inflight.add(clipId)) {
        // Capture the compositor's owned snapshot BEFORE queuing work. The registry may replace
        // its entry on the next rendered layer/frame; a worker must never resolve the latest bitmap
        // later and cache those newer pixels under this request's older timestamp.
        val rasterised = captureRasterised(clipId)
        try {
          executor.execute {
            try {
              detectAndCache(clipId, sourceTimeUs, rasterised)
            } finally {
              inflight.remove(clipId)
            }
          }
        } catch (t: Throwable) {
          // RejectedExecutionException during teardown must not leave an owned copy behind or make
          // the preview's non-blocking lookup throw.
          rasterised?.recycle()
          inflight.remove(clipId)
          android.util.Log.w(TAG, "Could not queue body tracking for $clipId", t)
        }
      }
      // Coast: a RECENT cached pose is better than dropping the warp mid-gesture, but an
      // UNBOUNDED one rendered a pose from an arbitrarily old frame onto the current frame
      // after a seek (the mask pipeline already refuses cross-position masks; the pose
      // pipeline must too). A miss past the budget renders unwarped until the fresh
      // detection lands — the onPoseDetected hook repaints the paused preview then.
      return nearest(clipId, sourceTimeUs, PREVIEW_COAST_US)
    }
    // CapCut-style: the export / blocking path MUST NOT run ML Kit on the GL thread. The old
    // code called `detectAndCache(...)` directly here, which meant the GL thread (the only
    // thread that can keep the encoder fed) parked for 50–200 ms per cache miss inside
    // `MediaMetadataRetriever.getScaledFrameAtTime` + `Tasks.await(poseDetector().process(...))`.
    // For a 30 s tracked clip that is minutes of stalling — the dominant cause of "filter +
    // motion tracking = slow export".
    //
    // Submit to the dedicated single-thread executor: it serialises detections for this clip
    // (the retriever is not thread-safe) while leaving the GL thread free to drain the
    // encoder queue. We block the GL thread ONLY on the future, which the executor fulfils
    // off-thread. The prewarm (`ExportTrackingPrewarm`) saturates this executor before the
    // render loop starts, so most blocking lookups here are already cache hits and the
    // future is never even started.
    val rasterised = captureRasterised(clipId)
    val future = try {
      executor.submit<Pair<Long, BodyPose?>> {
        val detected = detectAndCache(clipId, sourceTimeUs, rasterised)
        sourceTimeUs to detected
      }
    } catch (t: Throwable) {
      rasterised?.recycle()
      android.util.Log.w(TAG, "Could not queue blocking body tracking for $clipId", t)
      return coast(clipId, sourceTimeUs, EXPORT_COAST_US)
    }
    return try {
      // The ML Kit client's own 8 s await (in `detect(...)`) is the upper bound on a single
      // detection; we bound the wait at 10 s so a wedged detector surfaces a clear error
      // instead of an indefinite stall that trips the export stall watchdog.
      val (_, pose) = future.get(10, TimeUnit.SECONDS)
      pose ?: coast(clipId, sourceTimeUs, EXPORT_COAST_US)
    } catch (_: java.util.concurrent.TimeoutException) {
      future.cancel(true)
      rasterised?.recycleIfUnclaimed()
      coast(clipId, sourceTimeUs, EXPORT_COAST_US)
    } catch (_: java.util.concurrent.ExecutionException) {
      rasterised?.recycleIfUnclaimed()
      coast(clipId, sourceTimeUs, EXPORT_COAST_US)
    } catch (_: InterruptedException) {
      future.cancel(true)
      rasterised?.recycleIfUnclaimed()
      Thread.currentThread().interrupt()
      coast(clipId, sourceTimeUs, EXPORT_COAST_US)
    }
  }

  /**
   * Fire-and-forget prefetch of upcoming export timestamps: detection runs on the tracker's own
   * executor (per-clip retriever locks keep it safe) so the render loop's blocking lookups hit
   * the history cache instead of paying ML Kit latency on the GL thread. Never blocks, never throws.
   */
  override fun requestAhead(clipId: String, timesUs: List<Long>) {
    // Media frames have a URI and can be decoded at future source times. A shape/sticker snapshot
    // instead represents ONE compositor frame; assigning that same image to future timestamps
    // would invent a track for animation that has not been rendered yet. Leave raster lookups to
    // the normal per-frame path, which captures the snapshot at request time.
    val hasMediaSource = !runCatching { rasterSourceFor(clipId) }.getOrDefault(true) &&
      runCatching { uriFor(clipId) }.getOrNull() != null
    if (!hasMediaSource || timesUs.isEmpty()) return
    for (t in timesUs) {
      try {
        executor.execute {
          runCatching {
            if (nearest(clipId, t, BLOCK_TOLERANCE_US) == null) detectAndCache(clipId, t, null)
          }
        }
      } catch (t: Throwable) {
        android.util.Log.w(TAG, "Could not queue body prefetch for $clipId", t)
        return
      }
    }
  }

  /** Raster layers are rendered frame-by-frame, so there is no honest bulk prewarm for them. */
  override fun warmAll(clipId: String, timesUs: List<Long>, deadlineMs: Long): Int {
    val hasMediaSource = !runCatching { rasterSourceFor(clipId) }.getOrDefault(true) &&
      runCatching { uriFor(clipId) }.getOrNull() != null
    if (!hasMediaSource) return 0
    return super<BodyPoseSource>.warmAll(clipId, timesUs, deadlineMs)
  }

  /** Returns an owned raster copy only for non-media layers; media always keeps its retriever path. */
  private fun captureRasterised(clipId: String): OwnedRaster? {
    val bitmap = runCatching {
      if (rasterSourceFor(clipId)) bitmapFor(clipId) else null
    }.getOrNull() ?: return null
    if (bitmap.isRecycled) return null
    return OwnedRaster(bitmap).also { pendingRaster += it }
  }

  /** Nearest cached pose for [clipId] within [maxDistanceUs]; null when none is close enough. */
  private fun nearest(clipId: String, sourceTimeUs: Long, maxDistanceUs: Long): BodyPose? {
    synchronized(histories) {
      val history = histories[clipId] ?: return null
      var best: BodyPose? = null
      var bestDistance = Long.MAX_VALUE
      for ((t, pose) in history) {
        val d = kotlin.math.abs(t - sourceTimeUs)
        if (d < bestDistance) {
          bestDistance = d
          best = pose
        }
      }
      return if (bestDistance <= maxDistanceUs) best else null
    }
  }

  /** Last-good pose within [maxAgeUs] of [sourceTimeUs], used when this frame cannot be detected. */
  private fun coast(clipId: String, sourceTimeUs: Long, maxAgeUs: Long): BodyPose? {
    val hit = lastGood[clipId] ?: return null
    return if (kotlin.math.abs(hit.first - sourceTimeUs) <= maxAgeUs) hit.second else null
  }

  private fun detectAndCache(
    clipId: String,
    sourceTimeUs: Long,
    rasterised: OwnedRaster?,
  ): BodyPose? {
    val raw = detect(clipId, sourceTimeUs, rasterised) ?: return null
    val smoothed = smoothInto(clipId, sourceTimeUs, raw)
    synchronized(histories) {
      val history = histories.getOrPut(clipId) {
        object : LinkedHashMap<Long, BodyPose>(64, 0.75f, true) {
          override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, BodyPose>) =
            size > MAX_HISTORY
        }
      }
      history[sourceTimeUs] = smoothed
    }
    lastGood[clipId] = sourceTimeUs to smoothed
    onPoseDetected?.invoke(clipId)
    return smoothed
  }

  /**
   * Snapshot of the clip's timestamp-keyed pose history, oldest first, limited to detections
   * no older than [maxAgeUs] before the NEWEST-TIME entry (the history map is access-ordered
   * for LRU eviction, so ordering is re-established here). Drives the trail/particle overlays.
   */
  override fun poseHistory(clipId: String, maxAgeUs: Long): List<Pair<Long, BodyPose>> {
    synchronized(histories) {
      val history = histories[clipId] ?: return emptyList()
      if (history.isEmpty()) return emptyList()
      val newest = history.keys.maxOrNull() ?: return emptyList()
      return history.entries
        .filter { it.key in (newest - maxAgeUs)..newest }
        .sortedBy { it.key }
        .map { it.key to it.value }
    }
  }

  /**
   * EMA on the raw landmarks. A small time delta blends heavily (jitter cancelled); a large gap
   * (the user scrubbed, or the subject genuinely moved) snaps to the fresh detection instead of
   * dragging the warp behind the body.
   */
  private fun smoothInto(clipId: String, sourceTimeUs: Long, raw: BodyPose): BodyPose {
    val previous = lastGood[clipId]?.takeIf { sourceTimeUs > it.first } ?: return raw
    val dtUs = (sourceTimeUs - previous.first).coerceAtLeast(0L)
    if (dtUs > SMOOTHING_BREAK_US) return raw
    val alpha = (dtUs.toFloat() / (dtUs + SMOOTHING_TAU_US)).coerceIn(0.15f, 1f)
    fun blend(a: Vec2?, b: Vec2?): Vec2? {
      if (a == null || b == null) return b ?: a
      return Vec2(a.x + (b.x - a.x) * alpha, a.y + (b.y - a.y) * alpha)
    }
    return BodyPose(
      leftShoulder = blend(previous.second.leftShoulder, raw.leftShoulder),
      rightShoulder = blend(previous.second.rightShoulder, raw.rightShoulder),
      leftHip = blend(previous.second.leftHip, raw.leftHip),
      rightHip = blend(previous.second.rightHip, raw.rightHip),
      leftKnee = blend(previous.second.leftKnee, raw.leftKnee),
      rightKnee = blend(previous.second.rightKnee, raw.rightKnee),
      leftAnkle = blend(previous.second.leftAnkle, raw.leftAnkle),
      rightAnkle = blend(previous.second.rightAnkle, raw.rightAnkle),
      confidence = previous.second.confidence + (raw.confidence - previous.second.confidence) * alpha,
      leftElbow = blend(previous.second.leftElbow, raw.leftElbow),
      rightElbow = blend(previous.second.rightElbow, raw.rightElbow),
      leftWrist = blend(previous.second.leftWrist, raw.leftWrist),
      rightWrist = blend(previous.second.rightWrist, raw.rightWrist),
      nose = blend(previous.second.nose, raw.nose),
      leftEye = blend(previous.second.leftEye, raw.leftEye),
      rightEye = blend(previous.second.rightEye, raw.rightEye),
    )
  }

  private fun retrieverFor(uri: String): MediaMetadataRetriever =
    synchronized(retrievers) {
      retrievers[uri]?.let { return it }
      val r = MediaMetadataRetriever()
      r.setDataSource(context, Uri.parse(uri))
      retrievers[uri] = r
      r
    }

  /**
   * Last-resort completion cleanup for a detector whose completion listener could not be
   * registered. The bitmap remains alive until the task actually finishes; recycling it here on
   * the caller's thread could invalidate ML Kit's still-running input.
   */
  private fun recycleWhenTaskCompletes(
    task: com.google.android.gms.tasks.Task<com.google.mlkit.vision.pose.Pose>,
    recycle: () -> Unit,
  ) {
    try {
      Thread({
        var completed = false
        try {
          Tasks.await(task)
          completed = true
        } catch (_: InterruptedException) {
          // Interruption is not proof that ML Kit stopped reading the input. Keep the bitmap
          // alive rather than recycling a possibly-running detector input.
          Thread.currentThread().interrupt()
        } catch (_: Throwable) {
          // A failed/cancelled task is complete too; its input can now be released.
          completed = task.isComplete
        }
        if (completed) recycle()
      }, "body-track-bitmap-cleanup").apply {
        isDaemon = true
        start()
      }
    } catch (t: Throwable) {
      // Thread creation is exceptional. Never recycle a possibly-running input as a fallback.
      android.util.Log.w(TAG, "Could not schedule body-tracker bitmap cleanup", t)
      if (task.isComplete) recycle()
    }
  }

  private fun detect(
    clipId: String,
    sourceTimeUs: Long,
    rasterised: OwnedRaster?,
  ): BodyPose? {
    // Claim before any work can be cancelled. A timeout may recycle an unclaimed queued input;
    // once claimed, only this function's finally block or the detector completion listener may do so.
    if (rasterised != null && !rasterised.claim()) return null
    var taskOwnsBitmap = false
    var mediaBitmap: Bitmap? = null
    val mediaRecycled = AtomicBoolean(false)
    fun recycleInput() {
      if (rasterised != null) {
        rasterised.recycle()
      } else if (mediaRecycled.compareAndSet(false, true)) {
        mediaBitmap?.recycle()
      }
    }
    return try {
      // The pool's documented gate for EVERY detector entry point: a detection started while the
      // panel's warm-up pass is still holding the pose detector would collide on the SAME ML Kit
      // client (inference-in-flight throws) - the "panel opens, body tracking silently dead" bug
      // class. MotionTrackerEngine already awaits; this path bypassed it. Cheap no-op once warm.
      runCatching { kotlinx.coroutines.runBlocking { MlKitDetectorPool.awaitWarmUp() } }
      // Per-clip lock: parallel prewarm workers (4 threads in ExportTrackingPrewarm) can run
      // detection for different clips at once, but the per-clip MediaMetadataRetriever is not
      // thread-safe so two threads must never enter `detect` for the same clip simultaneously.
      val lock = retrieverLocks.computeIfAbsent(clipId) { Any() }
      synchronized(lock) {
        // Stickers and shapes are rasterised by the compositor instead of stored as media URIs.
        // [rasterised] was captured by poseAt/request time; never look it up again here, because the
        // registry may already contain a newer frame. Ordinary media keeps its retriever path even
        // if a stale raster entry happens to use the same id.
        val uri = if (rasterised == null) uriFor(clipId) else null
        if (rasterised == null && uri == null) {
          // No source for this clip: the body reshape cannot be drawn for any frame. Recorded, because
          // a silently missing effect is exactly what makes an export look "fine" while the user sees
          // the slider do nothing.
          com.example.engine.export.TrackingHealth.record(clipId, sourceTimeUs, "no media uri or rasterised bitmap for clip $clipId")
          return null
        }
        val retriever = if (uri != null) {
          try {
            retrieverFor(uri)
          } catch (t: Throwable) {
            com.example.engine.export.TrackingHealth.record(
              clipId, sourceTimeUs, "could not open media for body tracking: ${t.message ?: t.javaClass.simpleName}"
            )
            return null
          }
        } else null
        // The raster handle owns a fresh copy; media retriever frames are newly allocated too.
        // Both are recycled exactly once, by the completion listener after inference or by the
        // outer finally when inference was never started.
        val bmp: Bitmap = if (rasterised != null) {
          rasterised.bitmap
        } else {
          val source = checkNotNull(retriever)
          val extracted = if (Build.VERSION.SDK_INT >= 27) {
            source.getScaledFrameAtTime(sourceTimeUs, MediaMetadataRetriever.OPTION_CLOSEST, 640, 640)
          } else {
            source.getFrameAtTime(sourceTimeUs, MediaMetadataRetriever.OPTION_CLOSEST)
          }
          if (extracted == null) {
            com.example.engine.export.TrackingHealth.record(
              clipId, sourceTimeUs, "no frame for body tracking at ${sourceTimeUs / 1000}ms"
            )
            return null
          }
          mediaBitmap = extracted
          extracted
        }
        val w = bmp.width.coerceAtLeast(1).toFloat()
        val h = bmp.height.coerceAtLeast(1).toFloat()
        // A timed-out Tasks.await does not cancel ML Kit inference. Recycle only when
        // the task actually completes, not while the detector may still read the bitmap.
        val task = MlKitDetectorPool.poseDetector().process(InputImage.fromBitmap(bmp, 0))
        // Once process() returns, the task (or its completion reaper) owns the input. This flag
        // is set before listener registration so a registration failure cannot make the outer
        // finally recycle a bitmap which ML Kit may still be reading.
        taskOwnsBitmap = true
        try {
          task.addOnCompleteListener { recycleInput() }
        } catch (listenerError: Throwable) {
          recycleWhenTaskCompletes(task) { recycleInput() }
          throw listenerError
        }
        val pose = Tasks.await(task, 8, TimeUnit.SECONDS)
        val joints = arrayOfNulls<Vec2>(15)
        fun joint(slot: Int, type: Int) {
          val lm = pose.getPoseLandmark(type) ?: return
          if (lm.inFrameLikelihood < MIN_JOINT_LIKELIHOOD) return
          joints[slot] = Vec2(lm.position.x / w, lm.position.y / h)
        }
        joint(0, PoseLandmark.LEFT_SHOULDER)
        joint(1, PoseLandmark.RIGHT_SHOULDER)
        joint(2, PoseLandmark.LEFT_HIP)
        joint(3, PoseLandmark.RIGHT_HIP)
        joint(4, PoseLandmark.LEFT_KNEE)
        joint(5, PoseLandmark.RIGHT_KNEE)
        joint(6, PoseLandmark.LEFT_ANKLE)
        joint(7, PoseLandmark.RIGHT_ANKLE)
        // Extended joints for the pose-overlay effects (same ML result, no extra inference).
        joint(8, PoseLandmark.LEFT_ELBOW)
        joint(9, PoseLandmark.RIGHT_ELBOW)
        joint(10, PoseLandmark.LEFT_WRIST)
        joint(11, PoseLandmark.RIGHT_WRIST)
        joint(12, PoseLandmark.NOSE)
        // Eye landmarks for the eye-anchored overlay effects (Flame Eyes / Lightning Eyes).
        joint(13, PoseLandmark.LEFT_EYE)
        joint(14, PoseLandmark.RIGHT_EYE)
        // Confidence stays the fraction of the 8 CORE joints: it scales the committed warp
        // strengths, so adding overlay-only joints must not change reshape behaviour.
        val present = joints.take(8).count { it != null }
        BodyPose(
          leftShoulder = joints[0],
          rightShoulder = joints[1],
          leftHip = joints[2],
          rightHip = joints[3],
          leftKnee = joints[4],
          rightKnee = joints[5],
          leftAnkle = joints[6],
          rightAnkle = joints[7],
          confidence = present / 8f,
          leftElbow = joints[8],
          rightElbow = joints[9],
          leftWrist = joints[10],
          rightWrist = joints[11],
          nose = joints[12],
          leftEye = joints[13],
          rightEye = joints[14],
        )
      }
    } catch (t: CancellationException) {
      // Cancellation belongs to the caller/future, not to a frame-level "no pose" result.
      throw t
    } catch (t: InterruptedException) {
      // Tasks.await/future cancellation interrupts this worker. Restore the flag so shutdown and
      // export teardown do not continue as if the thread were still running normally.
      Thread.currentThread().interrupt()
      com.example.engine.export.TrackingHealth.record(clipId, sourceTimeUs, "pose detection interrupted")
      null
    } catch (t: Exception) {
      // A failing pose detector must degrade to no pose, with a useful export diagnostic.
      com.example.engine.export.TrackingHealth.record(
        clipId, sourceTimeUs,
        "pose detection failed: ${t.javaClass.simpleName}: ${t.message ?: "unknown"}"
      )
      null
    } finally {
      if (!taskOwnsBitmap) recycleInput()
    }
  }

  fun shutdown() {
    // Queued inputs have not been claimed and can be released now. Running inputs stay owned by
    // their detector completion listener; recycling those here could invalidate ML Kit's input.
    pendingRaster.toList().forEach { it.recycleIfUnclaimed() }
    executor.shutdownNow()
    synchronized(retrievers) {
      retrievers.values.forEach { runCatching { it.release() } }
      retrievers.clear()
    }
    synchronized(histories) { histories.clear() }
    lastGood.clear()
  }

  private companion object {
    const val TAG = "ClipBodyTracker"
    const val HOLD_US = 280_000L
    /** A blocking (export) lookup accepts a pose from an adjacent frame bucket before re-detecting. */
    const val BLOCK_TOLERANCE_US = 33_333L
    /** How far a blocking lookup may coast to the last-good pose before giving up. */
    const val EXPORT_COAST_US = 150_000L
    /** How far a non-blocking (preview) lookup may coast to a cached pose before rendering
     *  unwarped — matched to the smoothing break distance so a seek never shows a pose that
     *  is temporally discontinuous with the frame on screen. */
    const val PREVIEW_COAST_US = 300_000L
    /** Landmark EMA time constant (~0.12 s): fast enough to follow motion, slow enough to de-jitter. */
    const val SMOOTHING_TAU_US = 120_000f
    /** Gaps larger than this are treated as a jump (no smoothing across it). */
    const val SMOOTHING_BREAK_US = 300_000L
    const val MIN_JOINT_LIKELIHOOD = 0.35f
    /** Per-clip pose history cap. Sized for export: a 60 s @ 30 fps clip = 1,800 frames, so
     *  8,000 holds ~266 s of dense detections before LRU eviction forces re-detect on the GL
     *  thread (the old 1,200 cap evicted at the 40 s mark, which is what made a tracked
     *  60 s export slow down past the 40 s mark). */
    const val MAX_HISTORY = 8_000
    const val MAX_RETRIEVERS = 3
  }
}
