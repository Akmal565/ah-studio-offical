package com.ahstudio.face.tracking

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.ahstudio.face.core.FaceTrackingConfig
import com.ahstudio.face.core.FaceTrackingEngine
import com.ahstudio.face.core.TrackedFace
import com.ahstudio.face.deformation.FaceWarpFaceSource
import com.ahstudio.face.detection.MlKitFaceDetector
import com.ahstudio.face.detection.RetrieverFrameProvider
import kotlinx.coroutines.runBlocking

/**
 * Production [FaceWarpFaceSource]: ML Kit detection on retriever frames, tracked + smoothed by
 * [FaceTrackingEngine]. Faces are reported in the upright source frame (container rotation applied,
 * user rotation/mirror NOT applied - the compositor maps those).
 */
class ClipFaceTracker(
    private val context: Context,
    private val uriFor: (clipId: String) -> String?,
    cfg: FaceTrackingConfig = FaceTrackingConfig(maxFaces = 4, useContours = false),
) : FaceWarpFaceSource {

    private val engine = FaceTrackingEngine(
        detector = MlKitFaceDetector(cfg),
        frames = RetrieverFrameProvider(::openRetriever),
        cfg = cfg,
    )

    private fun openRetriever(clipId: String): MediaMetadataRetriever {
        val uri = uriFor(clipId) ?: error("No media uri for clip $clipId")
        return MediaMetadataRetriever().apply { setDataSource(context, Uri.parse(uri)) }
    }

    override fun facesAt(clipId: String, sourceTimeUs: Long, blocking: Boolean): List<TrackedFace> {
        if (blocking) {
            // Export: wait for the real result of exactly this frame (no stale fallback); throws on timeout.
            lastServedAgeUs[clipId] = 0L
            return engine.resultAtStrict(clipId, sourceTimeUs, HASH, false, EXPORT_TIMEOUT_MS).faces
        }
        // Preview: never stall the GL thread. Use the exact result if cached, otherwise kick off
        // detection and reuse the nearest cached result within hold range so the warp/retouch
        // tracks smoothly across every point on the timeline instead of flickering off.
        val exact = engine.resultAtRenderTime(clipId, sourceTimeUs, HASH, false)
        if (exact.faces.isNotEmpty()) {
            lastSeen[clipId] = sourceTimeUs to exact.faces
            lastServedAgeUs[clipId] = 0L
            return exact.faces
        }
        val nearest = engine.nearestCachedResult(clipId, sourceTimeUs, HASH, PREVIEW_NEAREST_HOLD_US)
        if (nearest != null && nearest.faces.isNotEmpty()) {
            lastSeen[clipId] = nearest.timestampUs to nearest.faces
            // BUG-B serve-policy (face-stack twin of the retouch mask decay): a stale nearest
            // result must not render at FULL strength. Record the served age; the warp / beauty
            // / AR stages scale their strengths by RetouchServePolicy.strengthScale(ageUs).
            lastServedAgeUs[clipId] = kotlin.math.abs(nearest.timestampUs - sourceTimeUs)
            return nearest.faces
        }
        val held = lastSeen[clipId]
        if (held == null) {
            lastServedAgeUs.remove(clipId)
            return emptyList()
        }
        val ageUs = kotlin.math.abs(held.first - sourceTimeUs)
        val maxHold = if (held.second.isNotEmpty()) PREVIEW_NEAREST_HOLD_US else PREVIEW_HOLD_US
        return if (ageUs <= maxHold) {
            lastServedAgeUs[clipId] = ageUs
            held.second
        } else {
            lastServedAgeUs.remove(clipId)
            emptyList()
        }
    }

    /**
     * CapCut-style track baking: detect the WHOLE list of export timestamps in parallel on the
     * engine's detect pool before the render loop starts, with tracker updates applied in
     * timestamp order so smoothing is identical to the sequential path. A fully warmed project
     * makes every per-frame `facesAt(blocking = true)` in the render loop a cache hit - which is
     * what turns the old minutes-of-stalling export into a GPU-bound one.
     */
    override fun warmAll(clipId: String, timesUs: List<Long>, deadlineMs: Long): Int {
        if (timesUs.isEmpty()) return 0
        val warmed = runBlocking {
            engine.warmBatch(clipId, timesUs, HASH, false, deadlineMs)
        }
        // Mirror the preview hold with the last warmed result so a post-deadline miss still
        // has a sane nearest result to fall back to.
        runCatching {
            engine.resultAtBlocking(clipId, timesUs.last(), HASH, false, timeoutMs = 0)
        }.getOrNull()?.let { result ->
            if (result.faces.isNotEmpty()) lastSeen[clipId] = timesUs.last() to result.faces
        }
        return warmed
    }

    /** Fire-and-forget prefetch while the render loop runs (long projects). Never blocks. */
    override fun requestAhead(clipId: String, timesUs: List<Long>) {
        engine.requestAhead(clipId, timesUs, HASH, false)
    }

    private val lastSeen = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<TrackedFace>>>()

    /** Age (us) of the result the last [facesAt] served, consumed by the stage serve-decay. */
    private val lastServedAgeUs = java.util.concurrent.ConcurrentHashMap<String, Long>()

    override fun servedFaceAgeUs(clipId: String): Long? = lastServedAgeUs[clipId]

    /**
     * Seek invalidation (BUG-B face-stack twin of the mesh-source fix): drop the held face so a
     * scrub never serves the PRE-seek position, and reset the identity tracker so the next
     * detections re-associate cleanly instead of gluing to the pre-seek tracks.
     */
    override fun onSeek(clipId: String) {
        lastSeen.remove(clipId)
        lastServedAgeUs.remove(clipId)
        engine.onSeek()
    }

    /** Call when a clip is trimmed/replaced so stale tracks are dropped. */
    fun invalidate() { lastSeen.clear(); lastServedAgeUs.clear(); engine.onConfigChanged() }

    fun shutdown() = engine.shutdown()

    private companion object {
        const val HASH = 0
        const val EXPORT_TIMEOUT_MS = 20_000L
        const val PREVIEW_HOLD_US = 250_000L
        const val PREVIEW_NEAREST_HOLD_US = 800_000L
    }
}
