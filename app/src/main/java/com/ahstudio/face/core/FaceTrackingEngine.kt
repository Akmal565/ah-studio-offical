package com.ahstudio.face.core

import com.ahstudio.face.detection.DetectionFrame
import com.ahstudio.face.detection.FaceDetector
import com.ahstudio.face.detection.FrameProvider
import com.ahstudio.face.performance.TrackingCache
import com.ahstudio.face.tracking.MultiFaceTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

class FaceTrackingEngine(
    private val detector: FaceDetector,
    private val frames: FrameProvider,
    private val cfg: FaceTrackingConfig,
) {
    /**
     * PARALLEL detect pool. The expensive part of a tracking lookup is the retriever frame
     * extraction + ML Kit inference (~100-250 ms); it is parallel-safe because every call gets
     * its own InputImage and its own MediaMetadataRetriever checkout. The old single-thread
     * dispatcher silently serialised the export prewarm's 4 workers and put every render-loop
     * cache miss on the GL thread - the dominant cause of the "1-minute video exports in
     * 30 minutes" report on tracked projects.
     */
    private val detectDispatcher: ExecutorCoroutineDispatcher =
        Executors.newFixedThreadPool(cfg.parallelDetectionWorkers.coerceIn(1, 8)) { r ->
            Thread(r, "face-detect").apply { isDaemon = true }
        }.asCoroutineDispatcher()

    /**
     * Single APPLY thread. [MultiFaceTracker] is stateful (temporal smoothing / coasting), so
     * tracker updates stay thread-confined exactly as before - only now the (cheap) update runs
     * after the (expensive) parallel detection instead of being fused with it on one thread.
     */
    private val applyDispatcher: ExecutorCoroutineDispatcher =
        Executors.newSingleThreadExecutor { r -> Thread(r, "face-apply").apply { isDaemon = true } }
            .asCoroutineDispatcher()

    private val scope = CoroutineScope(SupervisorJob() + detectDispatcher)
    private val tracker = MultiFaceTracker(cfg)
    val cache = TrackingCache()

    /** One parallel-safe detection: frame extraction + ML Kit, no tracker state touched. */
    private class RawDetection(val frameW: Int, val frameH: Int, val detections: List<com.ahstudio.face.detection.RawFaceDetection>)

    /**
     * Latest-wins pending request slot for the non-blocking render path. Playback asks for a new
     * timestamp on every compositor frame / preview poll tick; only the newest request matters, so
     * it replaces whatever was queued instead of stacking a backlog of stale detections on the
     * detect threads (which used to make results arrive seconds late and the filter flicker).
     */
    private class Pending(
        val clipId: String,
        val sourceTimeUs: Long,
        val transformHash: Int,
        val mirrored: Boolean,
    )

    private val pending = AtomicReference<Pending?>()
    private val workerLock = Any()
    private var workerRunning = false

    /**
     * Fire-and-forget prefetch of upcoming export timestamps (render loop, long projects).
     * Detection runs sequentially inside one coroutine on the detect pool - by the time the GL
     * thread asks for those frames, they are cache hits. Overlapping batches are harmless: a
     * cache check skips already-warmed times, and the tracker tolerates slightly out-of-order
     * applies (dt is clamped, big gaps snap). Never blocks the caller and never throws.
     */
    fun requestAhead(clipId: String, timesUs: List<Long>, transformHash: Int, mirrored: Boolean) {
        if (timesUs.isEmpty()) return
        scope.launch {
            for (t in timesUs) {
                if (cache.get(clipId, transformHash, t) != null) continue
                runCatching {
                    detectRaw(clipId, t)?.let { applyTracked(clipId, t, transformHash, mirrored, it) }
                }
            }
        }
    }

    /**
     * Full pipeline: cache -> parallel detect -> ordered tracker apply -> cache. Deterministic per
     * timestamp. Detection hops to the parallel pool; the tracker update hops to the single apply
     * thread, so preview, prewarm and the blocking export path all share the tracker, the frame
     * provider and the ML Kit client safely, never corrupting tracker state.
     */
    suspend fun resultAt(clipId: String, sourceTimeUs: Long, transformHash: Int, mirrored: Boolean): FaceTrackingResult =
        withContext(detectDispatcher) {
            cache.get(clipId, transformHash, sourceTimeUs)?.let { return@withContext it }
            val raw = detectRaw(clipId, sourceTimeUs)
                ?: return@withContext FaceTrackingResult.EMPTY
            applyTracked(clipId, sourceTimeUs, transformHash, mirrored, raw)
        }

    /** Parallel-safe half of the pipeline: fetch + detect, no tracker state. Null = no frame at all. */
    private suspend fun detectRaw(clipId: String, sourceTimeUs: Long): RawDetection? {
        val dims = frames.dimensionsOf(clipId) ?: return null
        val frame = frames.frame(clipId, sourceTimeUs) ?: return null
        // ML Kit reports pixel coordinates in the frame it actually received - the downscaled
        // detection bitmap - not in the raw video dimensions. getScaledFrameAtTime preserves
        // aspect (a 1920x1080 video yields a 640x360 bitmap), so normalizing against the raw
        // dims put every face a scale factor too small and off toward the top-left. Normalize
        // against the size of the frame that was really measured.
        var detW = 0
        var detH = 0
        when (frame) {
            is DetectionFrame.BitmapFrame -> { detW = frame.bitmap.width; detH = frame.bitmap.height }
            is DetectionFrame.YuvImageFrame -> { detW = frame.image.width; detH = frame.image.height }
        }
        val frameW = if (detW > 0) detW else dims.first
        val frameH = if (detH > 0) detH else dims.second
        val raw = try { detector.detect(frame, cfg.maxFaces) } catch (t: Throwable) { emptyList() }
        return RawDetection(frameW, frameH, raw)
    }

    /** Tracker half of the pipeline: runs on the single apply thread, in caller-chosen order. */
    private suspend fun applyTracked(
        clipId: String,
        sourceTimeUs: Long,
        transformHash: Int,
        mirrored: Boolean,
        raw: RawDetection,
    ): FaceTrackingResult = withContext(applyDispatcher) {
        val faces = tracker.update(raw.detections, raw.frameW, raw.frameH, sourceTimeUs, mirrored)
        val result = FaceTrackingResult(sourceTimeUs, raw.frameW, raw.frameH, mirrored, faces, DetectionSource.DETECTOR)
        cache.put(clipId, transformHash, result)
        result
    }

    /**
     * Bulk-warm [timesUs] for one clip: detection runs in parallel on the detect pool, while the
     * tracker updates are applied strictly in [timesUs] order (ascending by construction) so the
     * temporal smoothing sees exactly the sequence the render loop would have produced.
     * Already-cached times are skipped. Returns the number of detections applied.
     */
    suspend fun warmBatch(
        clipId: String,
        timesUs: List<Long>,
        transformHash: Int,
        mirrored: Boolean,
        deadlineMs: Long,
    ): Int {
        if (timesUs.isEmpty()) return 0
        val pendingTimes = ArrayList<Long>(timesUs.size)
        for (t in timesUs) if (cache.get(clipId, transformHash, t) == null) pendingTimes.add(t)
        if (pendingTimes.isEmpty()) return 0

        val detected = ConcurrentHashMap<Long, RawDetection>()
        coroutineScope {
            for (t in pendingTimes) {
                // The detect pool has cfg.parallelDetectionWorkers threads; extra tasks simply
                // queue, so launching one task per sample is fine and naturally load-balances.
                async(detectDispatcher) {
                    if (System.currentTimeMillis() >= deadlineMs) return@async
                    // ConcurrentHashMap rejects null values, so a missing frame is recorded by
                    // absence rather than a null entry (the apply loop skips both the same way).
                    val raw = detectRaw(clipId, t) ?: return@async
                    detected[t] = raw
                }
            }
        }
        // Apply in sample order: a deadline overrun only skips DETECTION, never an apply of
        // work already paid for (an apply is O(faces), microseconds).
        var warmed = 0
        for (t in pendingTimes) {
            val raw = detected[t] ?: continue
            applyTracked(clipId, t, transformHash, mirrored, raw)
            warmed++
        }
        return warmed
    }

    /**
     * Non-suspending path for the render thread: cache hit, else queue the newest request and let
     * the detect threads pick it up. Never blocks the caller and never returns a fake result.
     */
    fun resultAtRenderTime(clipId: String, sourceTimeUs: Long, transformHash: Int, mirrored: Boolean): FaceTrackingResult {
        // Snap to the detection-interval grid (one slot per video frame at the default 33ms) so
        // render ticks that land inside the same interval reuse one cached detection instead of
        // decoding a fresh frame every tick.
        val t = quantizeToInterval(sourceTimeUs, cfg.detectionIntervalUs)
        cache.get(clipId, transformHash, t)?.let { return it }
        pending.set(Pending(clipId, t, transformHash, mirrored))
        ensureWorker()
        return FaceTrackingResult.EMPTY
    }

    /** Nearest cached face result within [toleranceUs] (for smooth non-blocking preview hold). */
    fun nearestCachedResult(
        clipId: String,
        sourceTimeUs: Long,
        transformHash: Int,
        toleranceUs: Long,
    ): FaceTrackingResult? = cache.get(clipId, transformHash, sourceTimeUs, toleranceUs)

    /** One persistent worker on the detect pool; processes only the newest queued request. */
    private fun ensureWorker() {
        synchronized(workerLock) {
            if (workerRunning) return
            workerRunning = true
        }
        scope.launch {
            try {
                while (true) {
                    val req = pending.getAndSet(null) ?: break
                    runCatching { resultAt(req.clipId, req.sourceTimeUs, req.transformHash, req.mirrored) }
                }
            } finally {
                synchronized(workerLock) { workerRunning = false }
                // A request may have arrived between the last getAndSet and the flag reset.
                if (pending.get() != null) ensureWorker()
            }
        }
    }

    /** Blocking path for scrubbing / frame-stepping. */
    fun resultAtBlocking(clipId: String, sourceTimeUs: Long, transformHash: Int,
                         mirrored: Boolean, timeoutMs: Long = 80): FaceTrackingResult = runBlocking {
        withTimeoutOrNull(timeoutMs) { resultAt(clipId, sourceTimeUs, transformHash, mirrored) }
            ?: cache.get(clipId, transformHash, sourceTimeUs, toleranceUs = Long.MAX_VALUE / 2)
            ?: FaceTrackingResult.EMPTY
    }

    /**
     * Export path: waits until the real tracking result for exactly this timestamp exists. Never substitutes
     * a stale/nearest result (that would put the overlay on a wrong position) and never returns a fake one;
     * if tracking cannot deliver in [timeoutMs] it throws so the export fails clearly instead of stalling
     * or drifting.
     */
    fun resultAtStrict(clipId: String, sourceTimeUs: Long, transformHash: Int,
                       mirrored: Boolean, timeoutMs: Long): FaceTrackingResult = runBlocking {
        withTimeoutOrNull(timeoutMs) { resultAt(clipId, sourceTimeUs, transformHash, mirrored) }
            ?: throw IllegalStateException("Face tracking timed out after ${timeoutMs}ms at ${sourceTimeUs / 1000}ms of clip $clipId")
    }

    /** Pre-warm a range. */
    fun prewarm(clipId: String, fromUs: Long, toUs: Long, stepUs: Long, transformHash: Int, mirrored: Boolean) {
        scope.launch {
            var t = fromUs
            while (t <= toUs) { resultAt(clipId, t, transformHash, mirrored); t += stepUs }
        }
    }

    fun onConfigChanged() { tracker.reset(); cache.bumpGeneration() }
    fun onSeek() { tracker.reset() }
    fun shutdown() {
        pending.set(null)
        scope.cancel()
        detectDispatcher.close()
        applyDispatcher.close()
        frames.close()
        // The ML Kit client was never closed here - every session leaked one native detector
        // (MlKitFaceDetector.close() existed but had no caller). Guarded: shutdown may race a
        // lazy client init.
        runCatching { detector.close() }
    }

    companion object {
        /**
         * Floors [timeUs] onto the [intervalUs] grid. Preview positions move continuously while
         * video frames are discrete; snapping requests to the frame grid makes consecutive ticks
         * inside one interval collapse onto the same cache entry. An interval <= 1 us disables it.
         */
        fun quantizeToInterval(timeUs: Long, intervalUs: Long): Long =
            if (intervalUs <= 1L || timeUs <= 0L) timeUs else (timeUs / intervalUs) * intervalUs
    }
}
