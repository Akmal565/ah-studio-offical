package com.ahstudio.face.detection

import android.media.MediaMetadataRetriever
import android.os.Build
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Reliable default provider — detection frames downscaled to <=640px.
 *
 * THREAD SAFETY (parallel export detection): `MediaMetadataRetriever` is not thread-safe, so a
 * single instance per clip cannot serve parallel workers. This provider keeps a small POOL of
 * retrievers per clip and checks one out per call, so up to [instancesPerClip] detections for the
 * same clip run truly in parallel - which is what the export prewarm needs to bake a whole
 * project's face track in seconds instead of minutes. The dimension cache is a ConcurrentHashMap.
 */
class RetrieverFrameProvider(
    private val retrieverFor: (String) -> MediaMetadataRetriever,
    /** Retriever instances per clip; sized to match the detection pool (>= parallel workers). */
    private val instancesPerClip: Int = 4,
) : FrameProvider {

    private val dims = ConcurrentHashMap<String, Pair<Int, Int>>()
    private val pools = ConcurrentHashMap<String, LinkedBlockingDeque<MediaMetadataRetriever>>()

    private fun poolFor(clipId: String): LinkedBlockingDeque<MediaMetadataRetriever> {
        pools[clipId]?.let { return it }
        val n = instancesPerClip.coerceAtLeast(1)
        val deque = LinkedBlockingDeque<MediaMetadataRetriever>(n)
        var created = 0
        try {
            while (created < n) {
                deque.addLast(retrieverFor(clipId))
                created++
            }
        } catch (t: Throwable) {
            // A failed data source must not leak the retrievers opened before the throw.
            while (created > 0) {
                created--
                runCatching { deque.removeLast().release() }
            }
            throw t
        }
        val winner = pools.putIfAbsent(clipId, deque)
        if (winner != null) {
            // Lost the pool-creation race: release our instances and use the winner's pool.
            deque.forEach { runCatching { it.release() } }
            deque.clear()
            return winner
        }
        return deque
    }

    /**
     * Takes one retriever out of the clip's pool, waiting up to a second when all instances are
     * in use (only possible when a caller misconfigures the pool below its worker count).
     */
    private fun checkout(clipId: String): MediaMetadataRetriever? =
        runCatching { poolFor(clipId).pollFirst(1, TimeUnit.SECONDS) }.getOrNull()

    private fun checkin(clipId: String, retriever: MediaMetadataRetriever) {
        poolFor(clipId).offerLast(retriever)
    }

    override suspend fun frame(clipId: String, sourceTimeUs: Long): DetectionFrame? {
        val r = checkout(clipId) ?: return null
        try {
            val bmp = if (Build.VERSION.SDK_INT >= 27) {
                // Aspect-correct 640-wide frame: a fixed 640x640 target squashes a portrait
                // (9:16) frame into a square and the horizontally distorted face then drops
                // below the detector's shape envelope - on exactly the social-media clips the
                // AR engine is used with. dimensionsOf() is rotation-corrected and cached.
                val (vw, vh) = dimensionsOf(clipId)
                val (dw, dh) = if (vw > 0 && vh > 0) {
                    640 to ((640f * vh / vw).roundToInt().coerceAtLeast(32))
                } else {
                    640 to 640
                }
                r.getScaledFrameAtTime(sourceTimeUs, MediaMetadataRetriever.OPTION_CLOSEST, dw, dh)
                    ?: r.getFrameAtTime(sourceTimeUs, MediaMetadataRetriever.OPTION_CLOSEST)
            } else {
                r.getFrameAtTime(sourceTimeUs, MediaMetadataRetriever.OPTION_CLOSEST)
            }
            return bmp?.let { DetectionFrame.BitmapFrame(it, sourceTimeUs) }
        } finally {
            checkin(clipId, r)
        }
    }

    override fun dimensionsOf(clipId: String): Pair<Int, Int> = dims.computeIfAbsent(clipId) {
        val r = checkout(clipId)
        if (r == null) Pair(0, 0) else try {
            val (rw, rh) = rawDims(r)
            val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (rot == 90 || rot == 270) Pair(rh, rw) else Pair(rw, rh)
        } finally {
            checkin(clipId, r)
        }
    }

    private fun rawDims(r: MediaMetadataRetriever) = Pair(
        r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0,
        r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0,
    )

    override fun close() {
        pools.values.forEach { pool ->
            pool.forEach { runCatching { it.release() } }
            pool.clear()
        }
        pools.clear()
        dims.clear()
    }
}
