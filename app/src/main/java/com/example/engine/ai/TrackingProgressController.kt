package com.example.engine.ai

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicLong

/**
 * Thread-safe shared controller backing the single floating circular progress indicator
 * for all Tracking Tools operations.
 */
class TrackingProgressController {
    private val sessionSequence = AtomicLong(0L)
    private val _state = MutableStateFlow(TrackingProgressState())
    val state: StateFlow<TrackingProgressState> = _state.asStateFlow()

    val currentSessionId: Long
        get() = _state.value.sessionId

    fun isCurrentSession(sessionId: Long): Boolean = _state.value.sessionId == sessionId

    fun startSession(operationType: TrackingOperationType): Long {
        val newId = sessionSequence.incrementAndGet()
        _state.update { current ->
            TrackingProgressReducer.start(current, newId, operationType)
        }
        return newId
    }

    fun updateProgress(
        sessionId: Long,
        operationType: TrackingOperationType,
        rawProgress: Float,
        isPaused: Boolean? = null
    ) {
        _state.update { current ->
            TrackingProgressReducer.update(
                current = current,
                sessionId = sessionId,
                operationType = operationType,
                rawProgress = rawProgress,
                isPaused = isPaused ?: current.isPaused
            )
        }
    }

    fun setPaused(sessionId: Long, paused: Boolean) {
        _state.update { current ->
            TrackingProgressReducer.setPaused(current, sessionId, paused)
        }
    }

    fun completeSession(sessionId: Long): Boolean {
        var transitioned = false
        _state.update { current ->
            val next = TrackingProgressReducer.complete(current, sessionId)
            transitioned = next !== current && next.status == TrackingProgressStatus.COMPLETED
            next
        }
        return transitioned
    }

    fun dismissIfCompleted(sessionId: Long): Boolean {
        var dismissed = false
        _state.update { current ->
            val next = TrackingProgressReducer.dismissIfCompleted(current, sessionId)
            dismissed = next !== current && !next.isVisible
            next
        }
        return dismissed
    }

    fun failSession(sessionId: Long) {
        _state.update { current ->
            TrackingProgressReducer.fail(current, sessionId)
        }
    }

    fun cancelSession(sessionId: Long) {
        _state.update { current ->
            TrackingProgressReducer.cancel(current, sessionId)
        }
    }

    fun cancelActiveSession() {
        val activeId = _state.value.sessionId
        if (activeId > 0L) {
            cancelSession(activeId)
        }
    }

    fun reset() {
        val newId = sessionSequence.incrementAndGet()
        _state.value = TrackingProgressState(sessionId = newId)
    }
}
