package com.example.engine.ai

import com.ahstudio.face.core.FaceBounds
import com.ahstudio.face.core.FaceLandmarks
import com.ahstudio.face.core.FaceLandmarkType
import com.ahstudio.face.core.FaceRotation
import com.ahstudio.face.core.FaceTrackId
import com.ahstudio.face.core.FaceTrackState
import com.ahstudio.face.core.TrackedFace
import com.ahstudio.face.core.Vec2
import com.ahstudio.face.deformation.FaceWarpFaceSource
import com.example.domain.model.VideoClip
import kotlin.math.hypot
import kotlin.math.max

/**
 * Seeds a [TrackingResult] from a live ML detection so stickers / images / AR
 * can attach as soon as a face, body, or object is locked — without waiting
 * for the full-clip analyze pass.
 */
object MotionTrackingAttach {

    fun resultFromLive(
        clip: VideoClip,
        detections: List<LiveDetection>,
        selectedId: Int?,
        category: TrackingCategory,
        playheadSourceUs: Long,
        fallbackRegion: NormalizedRect? = null
    ): TrackingResult? {
        val det = detections.firstOrNull { it.id == selectedId }
            ?: detections.firstOrNull { it.category == category }
            ?: detections.firstOrNull()
        val box = det?.box ?: fallbackRegion ?: return null
        val clipStartUs = clip.sourceStartMs * 1000L
        val clipEndUs = (clip.sourceEndMs * 1000L).coerceAtLeast(clipStartUs + 100_000L)
        val detectedUs = playheadSourceUs.coerceIn(clipStartUs, clipEndUs)
        // Only persist the frame that was actually detected. The evaluator holds that
        // pose outside the key — do not invent motion at other timestamps.
        val kf = MotionKeyframe(
            timestampUs = detectedUs,
            centerX = box.centerX,
            centerY = box.centerY,
            scaleX = 1f,
            scaleY = 1f,
            confidence = det?.confidence?.coerceIn(0.2f, 1f) ?: 0.7f,
            landmarkPoints = det?.landmarks ?: emptyList()
        )
        return TrackingResult(
            targetId = "live_${clip.id}_${det?.id ?: 0}",
            clipId = clip.id,
            startTimestampUs = detectedUs,
            endTimestampUs = clipEndUs,
            keyframes = listOf(kf),
            targetCategory = det?.category ?: category
        )
    }

    fun pickLockRegion(state: MotionTrackingUiState): NormalizedRect {
        val selected = state.liveDetections.firstOrNull { it.id == state.selectedLiveId }
        return (selected?.box ?: state.liveDetections.firstOrNull()?.box ?: state.targetRegion).clamped()
    }

    fun liveToTrackedFace(detection: LiveDetection, timeUs: Long): TrackedFace {
        val points = linkedMapOf<FaceLandmarkType, Vec2>()
        val lms = detection.landmarks
        when (detection.category) {
            TrackingCategory.FACE -> {
                putLm(points, lms, 0, FaceLandmarkType.LEFT_EYE)
                putLm(points, lms, 1, FaceLandmarkType.RIGHT_EYE)
                putLm(points, lms, 2, FaceLandmarkType.NOSE_BASE)
                putLm(points, lms, 3, FaceLandmarkType.MOUTH_BOTTOM)
            }
            TrackingCategory.BODY -> {
                putLm(points, lms, 0, FaceLandmarkType.NOSE_BASE)
                putLm(points, lms, 2, FaceLandmarkType.LEFT_EYE)
                putLm(points, lms, 5, FaceLandmarkType.RIGHT_EYE)
            }
            else -> Unit
        }
        val bounds = headBounds(detection, points)
        val inter = interOcular(points) ?: (bounds.width * 0.28f).coerceAtLeast(0.02f)
        return TrackedFace(
            trackId = FaceTrackId((detection.trackingId ?: detection.id).toLong()),
            detectorTrackId = detection.trackingId,
            timestampUs = timeUs,
            bounds = bounds,
            rotation = FaceRotation(0f, 0f, 0f),
            landmarks = if (points.isEmpty()) null else FaceLandmarks(points),
            classification = null,
            confidence = detection.confidence.coerceIn(0.2f, 1f),
            state = FaceTrackState.DETECTED,
            interOcular = inter
        )
    }

    fun keyframeToTrackedFace(
        kf: MotionKeyframe,
        category: TrackingCategory,
        lockWidth: Float = 0.30f,
        lockHeight: Float = 0.30f
    ): TrackedFace {
        val w = (lockWidth * kf.scaleX).coerceIn(0.04f, 0.95f)
        val h = (lockHeight * kf.scaleY).coerceIn(0.04f, 0.95f)
        val box = NormalizedRect(
            left = (kf.centerX - w / 2f).coerceIn(0f, 1f),
            top = (kf.centerY - h / 2f).coerceIn(0f, 1f),
            right = (kf.centerX + w / 2f).coerceIn(0f, 1f),
            bottom = (kf.centerY + h / 2f).coerceIn(0f, 1f)
        )
        val synthetic = LiveDetection(
            id = 0,
            category = category,
            box = box,
            label = category.title,
            confidence = kf.confidence,
            landmarks = kf.landmarkPoints
        )
        return liveToTrackedFace(synthetic, kf.timestampUs)
    }

    fun facesFromState(
        state: MotionTrackingUiState,
        clipId: String,
        sourceTimeUs: Long
    ): List<TrackedFace> {
        val live = state.liveDetections.filter {
            it.category == TrackingCategory.FACE || it.category == TrackingCategory.BODY
        }
        if (live.isNotEmpty()) {
            val selected = live.firstOrNull { it.id == state.selectedLiveId }
            val ordered = if (selected != null) listOf(selected) + live.filter { it.id != selected.id } else live
            return ordered.map { liveToTrackedFace(it, sourceTimeUs) }
        }
        val result = state.activeResult ?: return emptyList()
        if (result.clipId != clipId && result.clipId.isNotBlank()) return emptyList()
        if (result.keyframes.isEmpty()) return emptyList()
        if (result.targetCategory != TrackingCategory.FACE &&
            result.targetCategory != TrackingCategory.BODY
        ) {
            return emptyList()
        }
        val kf = MotionTrackingEvaluator(result).evaluate(sourceTimeUs)
        return listOf(
            keyframeToTrackedFace(
                kf,
                result.targetCategory,
                state.lockWidth.coerceAtLeast(0.08f),
                state.lockHeight.coerceAtLeast(0.08f)
            )
        )
    }

    private fun putLm(
        dest: MutableMap<FaceLandmarkType, Vec2>,
        lms: List<Pair<Float, Float>>,
        index: Int,
        type: FaceLandmarkType
    ) {
        val p = lms.getOrNull(index) ?: return
        if (p.first < 0f || p.second < 0f) return
        dest[type] = Vec2(p.first.coerceIn(0f, 1f), p.second.coerceIn(0f, 1f))
    }

    private fun headBounds(
        detection: LiveDetection,
        points: Map<FaceLandmarkType, Vec2>
    ): FaceBounds {
        val box = detection.box
        val nose = points[FaceLandmarkType.NOSE_BASE]
        if (detection.category == TrackingCategory.BODY && nose != null) {
            val headW = max(box.width * 0.42f, 0.10f)
            val headH = max(box.height * 0.22f, 0.12f)
            return FaceBounds(
                left = (nose.x - headW / 2f).coerceIn(0f, 1f),
                top = (nose.y - headH * 0.65f).coerceIn(0f, 1f),
                right = (nose.x + headW / 2f).coerceIn(0f, 1f),
                bottom = (nose.y + headH * 0.45f).coerceIn(0f, 1f)
            )
        }
        return FaceBounds(box.left, box.top, box.right, box.bottom)
    }

    private fun interOcular(points: Map<FaceLandmarkType, Vec2>): Float? {
        val l = points[FaceLandmarkType.LEFT_EYE] ?: return null
        val r = points[FaceLandmarkType.RIGHT_EYE] ?: return null
        return hypot(l.x - r.x, l.y - r.y).takeIf { it > 1e-4f }
    }
}

/**
 * Uses the ML Kit clip tracker first, then the motion-tracking lock (live box or
 * completed path) so AR filters stay on the face / body instead of floating.
 */
class MotionFaceFallbackSource(
    private val primary: FaceWarpFaceSource,
    private val fallback: (clipId: String, sourceTimeUs: Long) -> List<TrackedFace>
) : FaceWarpFaceSource {
    override fun facesAt(clipId: String, sourceTimeUs: Long, blocking: Boolean): List<TrackedFace> {
        val attempt = runCatching { primary.facesAt(clipId, sourceTimeUs, blocking) }
        val primaryFaces = attempt.getOrDefault(emptyList())
        if (primaryFaces.isNotEmpty()) return primaryFaces
        attempt.exceptionOrNull()?.let { failure ->
            // This used to be swallowed without a trace, so a tracker that could not deliver (a
            // stale retriever, a detection that timed out) made the face/AR effect disappear from
            // the exported video with nothing in logcat to explain it. Record it, report it once
            // per clip, and fall through to the motion-tracking pose.
            com.example.engine.export.TrackingHealth.record(
                clipId, sourceTimeUs,
                "${failure.javaClass.simpleName}: ${failure.message ?: "face tracking failed"}"
            )
            if (reportedClips.add(clipId)) {
                android.util.Log.w(
                    TAG,
                    "Face tracking could not deliver a result for clip $clipId at " +
                        "${sourceTimeUs / 1000}ms (${failure.message}); using the motion-tracking pose " +
                        "instead. Further failures for this clip are counted, not logged.",
                    failure
                )
            }
        }
        return runCatching { fallback(clipId, sourceTimeUs) }
            .onFailure { logFallbackFailure(clipId, sourceTimeUs, it) }
            .getOrDefault(emptyList())
    }

    /**
     * Export prewarm: delegate the bulk warming to the primary (the ML Kit tracker bakes the
     * whole clip's track in parallel there). The motion-tracking fallback itself is a pure
     * state lookup - it needs no warming - and `facesAt` consults it per frame exactly as
     * before, so this override changes when the work happens, never the result.
     */
    override fun warmAll(clipId: String, timesUs: List<Long>, deadlineMs: Long): Int =
        runCatching { primary.warmAll(clipId, timesUs, deadlineMs) }.getOrDefault(0)

    /** Fire-and-forget prefetch while the render loop runs; the motion state needs no warming. */
    override fun requestAhead(clipId: String, timesUs: List<Long>) {
        runCatching { primary.requestAhead(clipId, timesUs) }
    }

    /**
     * Seek invalidation + serve-age MUST be forwarded to the primary (16-agent QA finding): the
     * registry is installed with THIS wrapper, so the interface defaults would make the
     * warp/beauty/AR serve-decay and the seek reset dead code in the live stack. The
     * motion-tracking fallback itself is a pure state lookup with its own lifetime, so forwarding
     * the primary's answers is exactly right.
     */
    override fun onSeek(clipId: String) {
        runCatching { primary.onSeek(clipId) }
    }

    override fun servedFaceAgeUs(clipId: String): Long? = primary.servedFaceAgeUs(clipId)

    private fun logFallbackFailure(clipId: String, sourceTimeUs: Long, failure: Throwable) {
        com.example.engine.export.TrackingHealth.record(
            clipId, sourceTimeUs,
            "motion fallback: ${failure.javaClass.simpleName}: ${failure.message ?: "failed"}"
        )
        if (reportedClips.add(clipId)) {
            android.util.Log.w(TAG, "Motion-tracking fallback failed for clip $clipId", failure)
        }
    }

    private val reportedClips = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private companion object {
        const val TAG = "MotionFaceFallback"
    }
}
