package com.example.engine.ai

import kotlin.math.abs

/**
 * All Tracking Tools operations that share the single floating circular progress indicator.
 */
enum class TrackingOperationType(val displayTitle: String) {
    OBJECT_DETECTION("Object Detection"),
    OBJECT_TRACKING("Object Tracking"),
    FACE_DETECTION("Face Detection"),
    FACE_TRACKING("Face Tracking"),
    BODY_DETECTION("Body Detection"),
    BODY_TRACKING("Body Tracking"),
    MOTION_DETECTION("Motion Detection"),
    MOTION_TRACKING("Motion Tracking");

    companion object {
        fun forCategory(
            category: TrackingCategory,
            engineState: TrackingEngineState
        ): TrackingOperationType {
            val isDetecting = engineState == TrackingEngineState.DETECTING
            return when (category) {
                TrackingCategory.OBJECT -> if (isDetecting) OBJECT_DETECTION else OBJECT_TRACKING
                TrackingCategory.FACE -> if (isDetecting) FACE_DETECTION else FACE_TRACKING
                TrackingCategory.BODY -> if (isDetecting) BODY_DETECTION else BODY_TRACKING
                else -> if (isDetecting) MOTION_DETECTION else MOTION_TRACKING
            }
        }
    }
}

enum class TrackingProgressStatus {
    IDLE,
    RUNNING,
    COMPLETED,
    FAILED,
    CANCELLED
}

/**
 * Shared UI state for the single floating circular progress indicator in Tracking Tools.
 */
data class TrackingProgressState(
    val sessionId: Long = 0L,
    val operationType: TrackingOperationType = TrackingOperationType.OBJECT_DETECTION,
    val status: TrackingProgressStatus = TrackingProgressStatus.IDLE,
    val progress: Float = 0f,
    val isPaused: Boolean = false,
    val isVisible: Boolean = false
) {
    /**
     * Exact percentage [0..100] synchronized with [progress] and [status].
     * Never reports 100% until [status] transitions to [TrackingProgressStatus.COMPLETED].
     */
    val percentage: Int
        get() = when (status) {
            TrackingProgressStatus.COMPLETED -> 100
            TrackingProgressStatus.RUNNING,
            TrackingProgressStatus.IDLE,
            TrackingProgressStatus.FAILED,
            TrackingProgressStatus.CANCELLED -> (progress.coerceIn(0f, 0.99f) * 100f).toInt().coerceIn(0, 99)
        }
}

/**
 * Pure, deterministic state machine for [TrackingProgressState].
 *
 * Guarantees:
 * - Only one active session exists at a time.
 * - Stale progress/completion/dismissal events from older [sessionId]s are ignored.
 * - Progress never shows 100% until [complete] succeeds.
 * - Failure or cancellation dismisses immediately without false completion.
 * - Minor redundant deltas are filtered to avoid unnecessary UI recompositions.
 */
object TrackingProgressReducer {

    private const val MIN_PROGRESS_DELTA = 0.005f

    fun start(
        current: TrackingProgressState,
        newSessionId: Long,
        operationType: TrackingOperationType
    ): TrackingProgressState {
        return TrackingProgressState(
            sessionId = newSessionId,
            operationType = operationType,
            status = TrackingProgressStatus.RUNNING,
            progress = 0f,
            isPaused = false,
            isVisible = true
        )
    }

    fun update(
        current: TrackingProgressState,
        sessionId: Long,
        operationType: TrackingOperationType,
        rawProgress: Float,
        isPaused: Boolean = current.isPaused
    ): TrackingProgressState {
        if (current.sessionId != sessionId || current.status != TrackingProgressStatus.RUNNING) {
            return current
        }
        val clamped = if (rawProgress.isNaN()) 0f else rawProgress.coerceIn(0f, 0.99f)
        val monotonic = maxOf(current.progress.coerceIn(0f, 0.99f), clamped)
        val nextPct = (monotonic * 100f).toInt().coerceIn(0, 99)
        val unchangedOperation = operationType == current.operationType && isPaused == current.isPaused
        if (unchangedOperation &&
            nextPct == current.percentage &&
            abs(monotonic - current.progress) < MIN_PROGRESS_DELTA
        ) {
            return current
        }
        return current.copy(
            operationType = operationType,
            progress = monotonic,
            isPaused = isPaused,
            isVisible = true
        )
    }

    fun setPaused(
        current: TrackingProgressState,
        sessionId: Long,
        paused: Boolean
    ): TrackingProgressState {
        if (current.sessionId != sessionId || current.status != TrackingProgressStatus.RUNNING) {
            return current
        }
        if (current.isPaused == paused) return current
        return current.copy(isPaused = paused)
    }

    fun complete(
        current: TrackingProgressState,
        sessionId: Long
    ): TrackingProgressState {
        if (current.sessionId != sessionId || current.status != TrackingProgressStatus.RUNNING) {
            return current
        }
        return current.copy(
            status = TrackingProgressStatus.COMPLETED,
            progress = 1f,
            isPaused = false,
            isVisible = true
        )
    }

    fun dismissIfCompleted(
        current: TrackingProgressState,
        sessionId: Long
    ): TrackingProgressState {
        if (current.sessionId != sessionId || current.status != TrackingProgressStatus.COMPLETED) {
            return current
        }
        return current.copy(
            status = TrackingProgressStatus.IDLE,
            progress = 0f,
            isPaused = false,
            isVisible = false
        )
    }

    fun fail(
        current: TrackingProgressState,
        sessionId: Long
    ): TrackingProgressState {
        if (current.sessionId != sessionId) return current
        if (current.status == TrackingProgressStatus.FAILED && !current.isVisible) return current
        return current.copy(
            status = TrackingProgressStatus.FAILED,
            progress = current.progress.coerceIn(0f, 0.99f),
            isPaused = false,
            isVisible = false
        )
    }

    fun cancel(
        current: TrackingProgressState,
        sessionId: Long
    ): TrackingProgressState {
        if (current.sessionId != sessionId) return current
        if (current.status == TrackingProgressStatus.IDLE) return current
        if (current.status == TrackingProgressStatus.CANCELLED && !current.isVisible) return current
        return current.copy(
            status = TrackingProgressStatus.CANCELLED,
            progress = 0f,
            isPaused = false,
            isVisible = false
        )
    }
}
