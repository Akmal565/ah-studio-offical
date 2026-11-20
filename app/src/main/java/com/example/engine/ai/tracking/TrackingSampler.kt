package com.example.engine.ai.tracking

import com.example.engine.ai.NormalizedRect
import com.example.engine.ai.TrackingEngineState
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Pure scheduling / quality helpers for Object, Face and Body tracking.
 * Kept Android-free so the detect-then-track policy is unit-tested on the JVM.
 */
object TrackingSampler {

    const val DETECT_LOOKAHEAD_US = 800_000L
    const val DETECT_STEP_US = 250_000L
    const val REDETECT_INTERVAL = 16
    const val CONFIDENCE_REDETECT = 0.35f
    const val CONFIDENCE_LOST = 0.18f
    const val JUMP_REDETECT = 0.18f
    const val JUMP_REJECT = 0.28f
    const val LOST_FRAMES = 6
    const val PREDICT_FRAMES = 2
    /** Keep scanning / re-detecting this many frames after lock is lost before reporting LOST. */
    const val RECOVERY_WINDOW_FRAMES = 24
    /** While recovering, run the expensive detector every N lost frames instead of every frame. */
    const val LOST_REDETECT_INTERVAL = 3
    const val DETECT_WIDTH = 640
    const val TRACK_WIDTH = 320
    const val FEATURE_WIDTH = 480
    const val PROGRESS_MIN_MS = 80L
    const val LOCK_PROGRESS = 0.12f
    const val TRACK_PROGRESS_START = 0.15f

    /**
     * Sparse initial-detection timestamps: current frame first, then 250 ms steps
     * up to [maxLookaheadUs] (capped by [endUs]). Never denser than the step, so
     * Face/Body lock does not run a full-rate detector for a whole second.
     */
    fun initialScanTimes(
        startUs: Long,
        endUs: Long,
        maxLookaheadUs: Long = DETECT_LOOKAHEAD_US,
        stepUs: Long = DETECT_STEP_US
    ): List<Long> {
        val safeStart = startUs.coerceAtLeast(0L)
        val limit = min(endUs.coerceAtLeast(safeStart), safeStart + maxLookaheadUs.coerceAtLeast(0L))
        val step = stepUs.coerceAtLeast(1L)
        val times = ArrayList<Long>(6)
        var t = safeStart
        while (t <= limit) {
            times.add(t)
            val next = t + step
            if (next <= t) break
            t = next
        }
        if (times.isEmpty()) times.add(safeStart)
        if (times.last() < limit) times.add(limit)
        return times
    }

    /**
     * Sparse full-range fallback scan used when the playhead lookahead window found no target.
     * Evenly spaced interior samples (never the endpoints - the initial scan already tried the
     * start, and the end rarely adds information a mid-range sample missed). Pure function so
     * the fallback schedule is JVM-unit-tested like the rest of the detect-then-track policy.
     */
    fun fallbackScanTimes(startUs: Long, endUs: Long, maxSamples: Int = 10): List<Long> {
        val s = startUs.coerceAtLeast(0L)
        val e = endUs.coerceAtLeast(s)
        val span = e - s
        if (span <= 250_000L) return emptyList()
        val n = maxSamples.coerceIn(1, 32)
        val step = span / (n + 1L)
        if (step <= 0L) return emptyList()
        val times = ArrayList<Long>(n)
        for (i in 1..n) {
            val t = s + step * i
            if (t > s && t < e) times.add(t)
        }
        return times
    }

    /**
     * Adaptive re-detect: periodic refresh, confidence drop, spatial jump, or lost lock.
     * Intermediate frames must be tracked (LK / SAD), not re-inferred.
     */
    fun shouldRedetect(
        frameIndex: Int,
        consecutiveLosses: Int,
        lastConfidence: Float,
        jumpDistance: Float = 0f,
        baseInterval: Int = REDETECT_INTERVAL,
        lostRedetectInterval: Int = LOST_REDETECT_INTERVAL
    ): Boolean {
        if (consecutiveLosses > 0) {
            val step = lostRedetectInterval.coerceAtLeast(1)
            return consecutiveLosses == 1 || consecutiveLosses % step == 0
        }
        if (lastConfidence < CONFIDENCE_REDETECT) return true
        if (jumpDistance > JUMP_REDETECT) return true
        val interval = baseInterval.coerceAtLeast(2)
        return frameIndex > 0 && frameIndex % interval == 0
    }

    /**
     * Temporary lock loss: enter RECOVERING and keep the clip running.
     * Never used to abort the remaining duration.
     */
    fun isRecovering(consecutiveLosses: Int): Boolean =
        consecutiveLosses >= LOST_FRAMES

    /**
     * Target has been unavailable for the full recovery window. Report LOST but
     * keep scanning so a re-entering target can be acquired again.
     */
    fun isUnrecoverableYet(consecutiveLosses: Int): Boolean =
        consecutiveLosses >= RECOVERY_WINDOW_FRAMES

    /** Overlap of two normalized boxes in [0, 1]. */
    fun overlapRatio(a: NormalizedRect, b: NormalizedRect): Float {
        val left = maxOf(a.left, b.left)
        val top = maxOf(a.top, b.top)
        val right = minOf(a.right, b.right)
        val bottom = minOf(a.bottom, b.bottom)
        val w = (right - left).coerceAtLeast(0f)
        val h = (bottom - top).coerceAtLeast(0f)
        val inter = w * h
        val union = a.width * a.height + b.width * b.height - inter
        return if (union <= 1e-6f) 0f else (inter / union).coerceIn(0f, 1f)
    }

    fun jumpDistance(a: NormalizedRect, b: NormalizedRect): Float {
        val dx = a.centerX - b.centerX
        val dy = a.centerY - b.centerY
        return sqrt(dx * dx + dy * dy)
    }

    /** Constant-velocity prediction of the next box from the last two observations. */
    fun predictBox(previous: NormalizedRect, beforePrevious: NormalizedRect): NormalizedRect {
        val dx = previous.centerX - beforePrevious.centerX
        val dy = previous.centerY - beforePrevious.centerY
        val dw = previous.width - beforePrevious.width
        val dh = previous.height - beforePrevious.height
        val cx = (previous.centerX + dx).coerceIn(0f, 1f)
        val cy = (previous.centerY + dy).coerceIn(0f, 1f)
        val w = (previous.width + dw).coerceIn(0.02f, 0.95f)
        val h = (previous.height + dh).coerceIn(0.02f, 0.95f)
        return NormalizedRect(
            left = (cx - w / 2f).coerceIn(0f, 1f),
            top = (cy - h / 2f).coerceIn(0f, 1f),
            right = (cx + w / 2f).coerceIn(0f, 1f),
            bottom = (cy + h / 2f).coerceIn(0f, 1f)
        ).clamped()
    }

    fun boxFromCenter(
        cx: Float,
        cy: Float,
        width: Float,
        height: Float
    ): NormalizedRect {
        val w = width.coerceIn(0.02f, 0.95f)
        val h = height.coerceIn(0.02f, 0.95f)
        return NormalizedRect(
            left = (cx - w / 2f).coerceIn(0f, 1f),
            top = (cy - h / 2f).coerceIn(0f, 1f),
            right = (cx + w / 2f).coerceIn(0f, 1f),
            bottom = (cy + h / 2f).coerceIn(0f, 1f)
        ).clamped()
    }

    /**
     * Maps engine-internal progress onto a single 0→100 bar that never rewinds:
     * lock/detect occupies 5–14%, the track loop occupies 15–100%.
     * The track loop reports a time fraction that starts near 0 after lock (~12%),
     * so callers must remap it instead of showing the raw fraction.
     */
    fun mapAnalyzeProgress(raw: Float, state: TrackingEngineState): Float {
        val p = raw.coerceIn(0f, 1f)
        return when (state) {
            TrackingEngineState.DETECTING -> {
                if (p <= 0f) 0.05f else p.coerceIn(0.05f, LOCK_PROGRESS)
            }
            TrackingEngineState.TRACKING,
            TrackingEngineState.REDETECTING,
            TrackingEngineState.RECOVERING,
            TrackingEngineState.LOST -> TRACK_PROGRESS_START + p * (1f - TRACK_PROGRESS_START)
            TrackingEngineState.COMPLETED -> 1f
            TrackingEngineState.FAILED,
            TrackingEngineState.CANCELLED,
            TrackingEngineState.IDLE -> p
        }
    }

    /**
     * Long clips at a fixed 24 fps decode every frame through MediaMetadataRetriever
     * and feel stuck after lock. Cap the sample rate so analyze stays responsive.
     */
    fun adaptiveAccuracyFps(durationUs: Long, requested: Int): Int {
        val seconds = durationUs / 1_000_000f
        val cap = when {
            seconds <= 6f -> 24
            seconds <= 15f -> 16
            seconds <= 30f -> 12
            else -> 10
        }
        return requested.coerceIn(8, 60).coerceAtMost(cap)
    }

    fun trackTimeStepUs(durationUs: Long, requestedFps: Int, stabilizationFps: Float? = null): Long {
        if (stabilizationFps != null) {
            val fps = stabilizationFps.takeIf { it.isFinite() && it > 0f } ?: 30f
            return Math.round(1_000_000.0 / fps.coerceIn(1f, 240f))
        }
        val fps = adaptiveAccuracyFps(durationUs, requestedFps)
        return (1_000_000L / fps.toLong()).coerceAtLeast(1L)
    }

    /**
     * Throttles progress callbacks so the UI thread is not flooded once per decoded frame.
     * State changes and forced completions always pass through.
     */
    class ProgressGate(
        private val minIntervalMs: Long = PROGRESS_MIN_MS,
        private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L }
    ) {
        private var lastEmitMs: Long = 0L
        private var lastState: Any? = null

        fun shouldEmit(state: Any?, force: Boolean = false): Boolean {
            if (force) {
                lastEmitMs = nowMs()
                lastState = state
                return true
            }
            val now = nowMs()
            if (state != lastState || now - lastEmitMs >= minIntervalMs) {
                lastEmitMs = now
                lastState = state
                return true
            }
            return false
        }
    }
}
