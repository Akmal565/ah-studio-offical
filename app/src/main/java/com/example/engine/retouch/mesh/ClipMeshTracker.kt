package com.example.engine.retouch.mesh

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import com.ahstudio.face.detection.RetrieverFrameProvider
import com.example.diagnostics.CrashReport
import com.example.diagnostics.RetouchDetectionCanary
import com.example.engine.effects.ml.AdvancedHumanAnalysis
import com.example.engine.retouch.core.RetouchConfig
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Production [RetouchFaceSource]: 468-point ML Kit face-mesh analysis on pooled retriever frames,
 * with per-clip [AdvancedHumanAnalysis] instances (so clips warm in parallel without polluting
 * each other's temporal smoothing), timestamp-keyed caches, preview hold-last and export
 * blocking - the same contract as the existing `ClipFaceTracker`, extended to full meshes.
 *
 * Faces are reported in the upright analysis frame (normalized), which is the same space the
 * face-warp stack uses; the compositor maps rotation/flips/crop via FaceWarpMapper.
 */
class ClipMeshTracker(
  context: Context,
  private val uriFor: (clipId: String) -> String?,
  private val maxFaces: Int = 4,
) : RetouchFaceSource {

  private val appContext = context.applicationContext
  private val pool = Executors.newFixedThreadPool(PARALLEL_CLIPS) { r ->
    Thread(r, "retouch-mesh").apply { isDaemon = true }
  }
  private val warmPool = Executors.newSingleThreadExecutor { r ->
    Thread(r, "retouch-mesh-warm").apply {
      isDaemon = true
      priority = (Thread.MIN_PRIORITY + 1).coerceAtMost(Thread.NORM_PRIORITY)
    }
  }
  private val analyzers = ConcurrentHashMap<String, AdvancedHumanAnalysis>()
  private val clipLocks = ConcurrentHashMap<String, ReentrantLock>()
  private val caches = ConcurrentHashMap<String, LinkedHashMap<Long, List<RetouchFaceMesh>>>()
  private val lastSeen = ConcurrentHashMap<String, Pair<Long, List<RetouchFaceMesh>>>()
  /** Latest-wins live preview request timestamp per clip (avoids unbounded decode backlogs). */
  private val pendingLiveUs = ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong>()
  private val liveWorkers = ConcurrentHashMap.newKeySet<String>()
  /** Newest preview timestamp requested per clip - the staleness reference for queued work. */
  private val latestRequestedUs = ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong>()
  /** Active/completed preview timeline warm signature (`startUs:endUs`) per clip. */
  private val warmSignatures = ConcurrentHashMap<String, String>()
  private val identity = FaceIdentityTracker()

  /** First-analysis breadcrumbs: once per process, so playback never spams the log. */
  private val firstAnalysisLogged = java.util.concurrent.atomic.AtomicBoolean(false)
  private val firstAnalysisDoneLogged = java.util.concurrent.atomic.AtomicBoolean(false)

  private val frames = RetrieverFrameProvider(::openRetriever)

  /**
   * Invoked on a pool thread when a PREVIEW-requested mesh analysis finished as a FRESH
   * computation (not a cache hit, not dropped by the staleness gate). The ViewModel repaints
   * the paused preview with it: without this hook the async result landed silently and the
   * frame that asked for it kept showing the ORIGINAL (unretouched) picture.
   */
  @Volatile var onMeshReady: ((clipId: String) -> Unit)? = null

  private fun openRetriever(clipId: String): MediaMetadataRetriever {
    val uri = uriFor(clipId) ?: error("No media uri for clip $clipId")
    return MediaMetadataRetriever().apply { setDataSource(appContext, Uri.parse(uri)) }
  }

  private fun analyzerFor(clipId: String): AdvancedHumanAnalysis =
    analyzers.getOrPut(clipId) { AdvancedHumanAnalysis() }

  private fun lockFor(clipId: String): ReentrantLock =
    clipLocks.getOrPut(clipId) { ReentrantLock() }

  private fun cacheFor(clipId: String): LinkedHashMap<Long, List<RetouchFaceMesh>> =
    caches.getOrPut(clipId) {
      object : LinkedHashMap<Long, List<RetouchFaceMesh>>(64, 0.75f, true) {
        // An export at 30 fps analyses ~30 timestamps per second of footage; the old 4000-entry
        // cap therefore evicted the START of a clip while its end was still rendering, so a retry
        // (or the seek back to the clip's first frame) re-paid the whole detection cost.
        override fun removeEldestEntry(eldest: Map.Entry<Long, List<RetouchFaceMesh>>): Boolean =
          size > MAX_CACHE_ENTRIES
      }
    }

  /**
   * Export lookups: one probe per rendered frame, and the render loop returns a MISS as "no face on
   * this frame". `EffectChainStream`-style analysis of the export path shows why that is not good
   * enough on its own: the prewarm thins its samples (`TrackingPrewarmPlan`), so between two warmed
   * timestamps the per-frame probe is a real `MediaMetadataRetriever` decode plus an ML Kit
   * inference on the GL thread that also has to keep the encoder fed - 40-200 ms per frame, i.e. an
   * export that is minutes of detection rather than minutes of encoding.
   *
   * For export the sampled mesh is therefore *held* between analyses within
   * [ClipMeshLookup.EXPORT_NEAREST_FACE_HOLD_US] (the same rule the preview uses for its nearest
   * cached mesh), so the masks keep tracking a moving face across a thinned track instead of
   * flickering out for three frames in four. It never invents a mesh: a frame further than the hold
   * distance from any analysed mesh is still analysed exactly (and an empty analysis is still
   * cached as empty, so a cut to a faceless shot stays faceless).
   */
  override fun meshAt(clipId: String, sourceTimeUs: Long, blocking: Boolean): List<RetouchFaceMesh> {
    val cache = cacheFor(clipId)
    if (blocking) {
      synchronized(cache) { cache[sourceTimeUs] }?.let { cached ->
        lastSeen[clipId] = sourceTimeUs to cached
        return cached
      }
      // A thinned prewarm leaves gaps between analysed timestamps; hold the nearest analysis inside
      // the export hold window instead of paying a decode + inference for every frame in the gap.
      val nearestHeld = synchronized(cache) {
        ClipMeshLookup.pickCachedPreview(
          cache, sourceTimeUs, ClipMeshLookup.quantizePreviewTimeUs(sourceTimeUs),
          nearestFaceHoldUs = ClipMeshLookup.EXPORT_NEAREST_FACE_HOLD_US
        )
      }
      if (nearestHeld != null) {
        lastSeen[clipId] = nearestHeld
        return nearestHeld.second
      }
      // Export: compute the exact frame's result (throws on failure so the export fails loudly
      // instead of silently exporting an unretouched segment).
      //
      // Taken under the clip's lock, exactly like the preview kick and `warmAll`: the analysis shares
      // the retriever, the ML Kit analyzer and the temporal IDENTITY tracker with every other caller.
      // Running it unlocked let the export's blocking detection race the background prewarm on the
      // same clip - two decodes and two inferences for one timestamp, and `identity.assign` called
      // concurrently so a face could be handed another person's track id (each person then baked
      // with the other's retouch settings).
      return lockFor(clipId).withLock { analyzeBlocking(clipId, sourceTimeUs, blocking = true) }
    }

    val bucketUs = ClipMeshLookup.quantizePreviewTimeUs(sourceTimeUs)
    val exact = synchronized(cache) { cache[sourceTimeUs] ?: cache[bucketUs] }
    if (exact != null) {
      lastSeen[clipId] = bucketUs to exact
      return exact
    }

    // Preview: never stall the GL thread. Coalesce async detection for the current quantized
    // bucket while serving the nearest cached mesh so skin retouch tracks smoothly across
    // every point on the timeline instead of dropping out between analyzed keyframes.
    kickAsync(clipId, bucketUs)
    val nearest = synchronized(cache) {
      ClipMeshLookup.pickCachedPreview(cache, sourceTimeUs, bucketUs)
    }
    if (nearest != null) {
      lastSeen[clipId] = nearest
      return nearest.second
    }
    val held = lastSeen[clipId] ?: return emptyList()
    val dist = kotlin.math.abs(held.first - sourceTimeUs)
    val maxHold = if (held.second.isNotEmpty()) ClipMeshLookup.PREVIEW_NEAREST_FACE_HOLD_US else PREVIEW_HOLD_US
    return if (dist <= maxHold) held.second else emptyList()
  }

  private fun kickAsync(clipId: String, bucketUs: Long) {
    latestRequestedUs.getOrPut(clipId) { java.util.concurrent.atomic.AtomicLong(0L) }.set(bucketUs)
    pendingLiveUs.getOrPut(clipId) { java.util.concurrent.atomic.AtomicLong(Long.MIN_VALUE) }.set(bucketUs)
    if (!liveWorkers.add(clipId)) return
    pool.execute {
      try {
        while (true) {
          val target = pendingLiveUs[clipId]?.getAndSet(Long.MIN_VALUE) ?: break
          if (target == Long.MIN_VALUE) break
          val latest = latestRequestedUs[clipId]?.get() ?: target
          if (kotlin.math.abs(latest - target) > PREVIEW_STALE_SKIP_US) continue
          val cache = cacheFor(clipId)
          val alreadyCached = synchronized(cache) { cache.containsKey(target) }
          if (!alreadyCached) {
            lockFor(clipId).withLock { analyzeBlocking(clipId, target, blocking = false) }
            onMeshReady?.invoke(clipId)
          }
        }
      } catch (t: Throwable) {
        Log.w(TAG, "Mesh analysis failed (preview path) for $clipId@$bucketUs", t)
      } finally {
        liveWorkers.remove(clipId)
        val remaining = pendingLiveUs[clipId]?.get() ?: Long.MIN_VALUE
        if (remaining != Long.MIN_VALUE) kickAsync(clipId, remaining)
      }
    }
  }

  private fun analyzeBlocking(
    clipId: String,
    sourceTimeUs: Long,
    blocking: Boolean,
  ): List<RetouchFaceMesh> {
    val cache = cacheFor(clipId)
    synchronized(cache) { cache[sourceTimeUs] }?.let { return it }
    // Breadcrumb the very first analysis of the process: a report whose last line is this
    // breadcrumb pins a silent (native) death to the detection stack itself.
    if (!firstAnalysisLogged.getAndSet(true)) {
      CrashReport.breadcrumb("retouch: first mesh analysis start $clipId@$sourceTimeUs")
    }
    // Native-crash canary: written while the analysis runs, deleted when it completes.
    // Only a process death inside the ML stack leaves it behind - the next launch then
    // runs the box-level fallback for one session instead of crash-looping
    // (RetouchSourceInstaller.ensure -> RetouchDetectionCanary).
    // WIRING FIX: markStart() was never called in production (only markDone() in the finally
    // below) - the marker could never exist, consumePreviousDeath() could never fire, and the
    // documented "crash when open retouch panel but no log" protection was dead code. The
    // marker now covers the decode + ML inference window on EVERY path (preview kick, warmAll,
    // requestAhead, export blocking) because they all funnel through this method.
    RetouchDetectionCanary.markStart()
    try {
      val converted = kotlinx.coroutines.runBlocking<List<RetouchFaceMesh>> {
        val frame = frames.frame(clipId, sourceTimeUs) as? com.ahstudio.face.detection.DetectionFrame.BitmapFrame
        // DECODE-FAILURE HONESTY: a failed retriever decode used to be converted to
        // emptyList() and CACHED as a valid "no face" answer - a transient decoder hiccup
        // permanently marked that timestamp as faceless (preview showed NO_FACE forever;
        // export silently rendered the segment unretouched). A decode failure is NOT a
        // detection result: it is retried on the next request, and the export path fails
        // loudly per the blocking contract.
        if (frame == null) {
          throw DecodeFailedException("no decodable frame for $clipId@$sourceTimeUs (retriever returned null / wrong frame type)")
        }
        val bitmap = frame.bitmap
        try {
          // FACES_ONLY: the mesh path consumes ONLY the face result. Running the accurate
          // pose + subject segmentation models here too tripled the native load at panel
          // open and added a documented real-device native crash surface for nothing.
          val analysis = analyzerFor(clipId).analyzeSuspending(
            bitmap, sourceTimeUs / 1000L, AdvancedHumanAnalysis.Mode.FACES_ONLY)
          if (firstAnalysisDoneLogged.getAndSet(true)) {
            Log.d(TAG, "mesh analysis ready faces=${analysis?.faces?.size ?: 0}")
          } else {
            CrashReport.breadcrumb("retouch: first mesh analysis done, faces=${analysis?.faces?.size ?: 0}")
          }
          convert(clipId, analysis?.faces.orEmpty(), bitmap.width.toFloat(), bitmap.height.toFloat(), sourceTimeUs)
        } finally {
          // analyzeSuspending resumes only after the ML Kit callback fired, so the detector
          // is finished with the bitmap here. On cancellation (no resume) the bitmap is
          // intentionally left for GC - recycling it under an in-flight native inference
          // would be a use-after-free. Without this recycle every scrubbed frame leaked
          // its analysis bitmap until GC, memory-pressuring low-RAM devices.
          if (!bitmap.isRecycled) runCatching { bitmap.recycle() }
        }
      }
      // Sanitize BEFORE caching: a degenerate mesh (all-zero vertices from a point-less
      // detection, inverted bounds) used to be cached and returned as a "real" face - the
      // non-empty list blocked the box-level fallback while every mask it baked was empty.
      val usable = RetouchMeshSanitizer.usableOnly(converted)
      if (usable.size != converted.size) {
        Log.w(TAG, "SKIN_MESH_DEGENERATE clip=$clipId tUs=$sourceTimeUs dropped=${converted.size - usable.size} kept=${usable.size}")
      }
      synchronized(cache) { cache[sourceTimeUs] = usable }
      lastSeen[clipId] = sourceTimeUs to usable
      return usable
    } catch (e: DecodeFailedException) {
      // NOT cached: the next request retries the decode. Preview: logged + empty (honest
      // NO_FACE for this frame); the stage's throttled reporting surfaces the reason.
      Log.w(TAG, "SKIN_DECODE_FAILED clip=$clipId tUs=$sourceTimeUs - result not cached, will retry", e)
      CrashReport.breadcrumb("retouch: decode failed $clipId@$sourceTimeUs (${e.message})")
      if (blocking) throw IllegalStateException("Retouch detection could not decode $clipId@$sourceTimeUs", e)
      return emptyList<RetouchFaceMesh>()
    } finally {
      // ALWAYS clear, even on a Java exception (that class is logged + recoverable);
      // a left-behind marker must mean exactly one thing: the process died in here.
      RetouchDetectionCanary.markDone()
    }
  }

  /** A retriever decode failure - distinct from a genuine "no face in frame" result. */
  private class DecodeFailedException(message: String) : RuntimeException(message)

  private fun convert(
    clipId: String,
    meshes: List<AdvancedHumanAnalysis.FaceMeshState>,
    frameW: Float,
    frameH: Float,
    sourceTimeUs: Long,
  ): List<RetouchFaceMesh> {
    if (meshes.isEmpty()) return emptyList()
    val limited = meshes.sortedByDescending { it.bounds.width() * it.bounds.height() }.take(maxFaces)
    val centroids = limited.map { m ->
      com.ahstudio.face.core.Vec2(
        ((m.bounds.left + m.bounds.right) * 0.5f) / frameW,
        ((m.bounds.top + m.bounds.bottom) * 0.5f) / frameH
      )
    }
    val keys = identity.assign(clipId, centroids, sourceTimeUs)
    val converted = limited.mapIndexed { idx, m ->
      val n = m.vertices.size
      val verts = FloatArray(n * 3)
      var l = 1f; var t = 1f; var r = 0f; var b = 0f
      for (i in 0 until n) {
        val v = m.vertices[i]
        val x = (v.x / frameW).coerceIn(0f, 1f)
        val y = (v.y / frameH).coerceIn(0f, 1f)
        verts[i * 3] = x; verts[i * 3 + 1] = y; verts[i * 3 + 2] = v.z
        if (x < l) l = x; if (y < t) t = y; if (x > r) r = x; if (y > b) b = y
      }
      val tris = IntArray(m.triangles.size * 3)
      for ((ti, tri) in m.triangles.withIndex()) {
        tris[ti * 3] = tri.a; tris[ti * 3 + 1] = tri.b; tris[ti * 3 + 2] = tri.c
      }
      RetouchFaceMesh(
        faceKey = keys[idx],
        meshTrackId = m.trackingId,
        vertices = verts,
        regionIds = m.regionIds,
        triangles = tris,
        bounds = floatArrayOf(l, t, r, b),
        confidence = m.confidence,
        timestampUs = sourceTimeUs,
        isApproximate = false,
      )
    }
    // Degraded-ML-Kit-output gate (2026-12-28, 20-agent audit - BUG-A #4): a real mesh whose
    // EYE or MOUTH label set came back empty cannot have its feature carve-outs baked (the
    // baker carves holes FROM those labels) - it would produce a hole-less skin mask and every
    // skin preset would flood the whole face with colour. Such meshes are dropped HERE, at the
    // real-detector boundary, so the honest ring-carrying box fallback engages instead.
    val filtered = RetouchMeshSanitizer.usableForRealMlOutput(converted)
    val dropped = converted.size - filtered.size
    if (dropped > 0) {
      Log.w(TAG, "Dropped $dropped degraded face mesh(es) with missing eye/mouth feature labels " +
        "(clip $clipId @${sourceTimeUs}us) - the fallback mesh carries the feature rings instead")
    }
    return filtered
  }

  /**
   * Bakes the whole export timeline for [clipId] IN TIME ORDER (identity association is
   * temporal) on this clip's lock; different clips warm in parallel on the pool.
   */
  override fun warmAll(clipId: String, timesUs: List<Long>, deadlineMs: Long): Int {
    if (timesUs.isEmpty()) return 0
    val sorted = timesUs.distinct().sorted()
    val lock = lockFor(clipId)
    // Atomic: the tasks below complete on different pool threads, and a plain Int increment lost
    // updates (the export log then under-reported how much of the track was actually warmed).
    val warmed = java.util.concurrent.atomic.AtomicInteger(0)
    val futures = sorted.map { t ->
      pool.submit<Any?> {
        if (System.currentTimeMillis() >= deadlineMs) return@submit null
        try {
          lock.withLock { analyzeBlocking(clipId, t, blocking = true) }
          warmed.incrementAndGet()
        } catch (t2: Throwable) {
          Log.w(TAG, "warmAll failed for $clipId@$t", t2)
        }
        null
      }
    }
    futures.forEach { runCatching { it.get() } }
    return warmed.get()
  }

  override fun requestAhead(clipId: String, timesUs: List<Long>) {
    val upcoming = timesUs.take(12)
    pool.execute {
      val lock = lockFor(clipId)
      val cache = cacheFor(clipId)
      for (t in upcoming) {
        val already = synchronized(cache) { cache.containsKey(t) }
        if (already) continue
        try {
          lock.withLock { analyzeBlocking(clipId, t, blocking = false) }
        } catch (t2: Throwable) {
          Log.w(TAG, "requestAhead failed $clipId@$t", t2)
          break
        }
      }
    }
  }

  /**
   * Low-priority background pre-warm across `[startUs, endUs]` for editor preview/scrubbing.
   * Ensures every point along the clip's timeline has real tracked face meshes ready instead of
   * only the single timestamp where the user happened to tap a Skin tool/preset. Yields whenever
   * a live playhead request is pending so scrubbing remains instantaneous.
   */
  fun warmPreviewTimeline(clipId: String, startUs: Long, endUs: Long) {
    val lo = minOf(startUs, endUs).coerceAtLeast(0L)
    val hi = maxOf(startUs, endUs).coerceAtLeast(lo)
    val sig = "${ClipMeshLookup.quantizePreviewTimeUs(lo)}:${ClipMeshLookup.quantizePreviewTimeUs(hi)}"
    if (warmSignatures.put(clipId, sig) == sig) return
    val schedule = ClipMeshLookup.buildWarmScheduleUs(lo, hi)
    warmPool.execute {
      val lock = lockFor(clipId)
      val cache = cacheFor(clipId)
      var notified = false
      for ((idx, t) in schedule.withIndex()) {
        if (warmSignatures[clipId] != sig) return@execute
        // Yield briefly to live playhead scrubs so interactive scrubbing never lags behind warming.
        var yields = 0
        while ((pendingLiveUs[clipId]?.get() ?: Long.MIN_VALUE) != Long.MIN_VALUE && yields < 6) {
          if (warmSignatures[clipId] != sig) return@execute
          runCatching { Thread.sleep(40L) }
          yields++
        }
        val already = synchronized(cache) {
          cache.containsKey(t) || ClipMeshLookup.pickCachedPreview(
            cache, t, bucketUs = t,
            nearestFaceHoldUs = ClipMeshLookup.PREVIEW_QUANTIZE_US,
            emptyHoldUs = ClipMeshLookup.PREVIEW_QUANTIZE_US,
          ) != null
        }
        if (already) continue
        try {
          lock.withLock { analyzeBlocking(clipId, t, blocking = false) }
          if (!notified || idx % 4 == 0) {
            notified = true
            onMeshReady?.invoke(clipId)
          }
        } catch (t2: Throwable) {
          Log.w(TAG, "warmPreviewTimeline failed $clipId@$t", t2)
          // Stop warming if the clip was released or media cannot be opened.
          if (uriFor(clipId) == null) {
            warmSignatures.remove(clipId, sig)
            break
          }
        }
      }
      if (warmSignatures[clipId] == sig) {
        onMeshReady?.invoke(clipId)
      }
    }
  }

  /** Releases per-clip analyzers and caches (call on clip delete / tracker shutdown). */
  fun release(clipId: String) {
    warmSignatures.remove(clipId)
    pendingLiveUs.remove(clipId)
    liveWorkers.remove(clipId)
    analyzers.remove(clipId)?.close()
    caches.remove(clipId)
    lastSeen.remove(clipId)
    latestRequestedUs.remove(clipId)
    identity.reset(clipId)
  }

  /**
   * Seek invalidation (2026-12-28, BUG-B mask-drift fix): a scrub to a distant position used to
   * serve the PRE-seek nearest/lastSeen mesh for up to the hold window, so the mask sat at the
   * old position right after a seek. Clears the last-seen hold and any pending live request for
   * the clip and re-seeds the identity slots. Exact per-timestamp cache entries stay - they are
   * keyed by their own time and remain valid; the next frame at the new position either hits a
   * cached bucket or kicks a fresh analysis (whose result is exact, never held).
   */
  override fun onSeek(clipId: String) {
    lastSeen.remove(clipId)
    pendingLiveUs[clipId]?.set(Long.MIN_VALUE)
    identity.reset(clipId)
  }

  fun shutdown() {
    warmSignatures.clear()
    pendingLiveUs.clear()
    liveWorkers.clear()
    warmPool.shutdownNow()
    pool.shutdownNow()
    analyzers.values.forEach { runCatching { it.close() } }
    analyzers.clear()
    caches.clear()
    lastSeen.clear()
    latestRequestedUs.clear()
    // The per-clip MediaMetadataRetriever pools (up to 4 retrievers per analyzed clip) were
    // never released - shutdown() listed every map except `frames`. Native fds + retriever
    // memory accumulated across projects for the whole process lifetime.
    runCatching { frames.close() }
  }

  companion object {
    private const val TAG = "ClipMeshTracker"
    private const val PARALLEL_CLIPS = 3
    private const val MAX_CACHE_ENTRIES = 20_000
    private const val PREVIEW_HOLD_US = RetouchConfig.PREVIEW_HOLD_MS * 1000L

    /**
     * How far behind/ahead of the newest preview request a queued analysis may be before it is
     * dropped (bidirectional so backward scrubs drop stale forward work too).
     */
    private const val PREVIEW_STALE_SKIP_US = 1_200_000L
  }
}
