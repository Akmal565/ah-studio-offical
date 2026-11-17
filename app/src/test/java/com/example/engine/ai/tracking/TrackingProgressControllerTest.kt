package com.example.engine.ai.tracking

import com.example.engine.ai.TrackingCategory
import com.example.engine.ai.TrackingEngineState
import com.example.engine.ai.TrackingOperationType
import com.example.engine.ai.TrackingProgressController
import com.example.engine.ai.TrackingProgressReducer
import com.example.engine.ai.TrackingProgressState
import com.example.engine.ai.TrackingProgressStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackingProgressControllerTest {

    @Test
    fun allSixOperationsStartFromZeroAndShowRealPercentages() {
        val controller = TrackingProgressController()
        val sixOps = listOf(
            TrackingOperationType.OBJECT_DETECTION,
            TrackingOperationType.OBJECT_TRACKING,
            TrackingOperationType.FACE_DETECTION,
            TrackingOperationType.FACE_TRACKING,
            TrackingOperationType.BODY_DETECTION,
            TrackingOperationType.BODY_TRACKING
        )

        sixOps.forEach { op ->
            val sessionId = controller.startSession(op)
            val startState = controller.state.value
            assertTrue(startState.isVisible)
            assertEquals(TrackingProgressStatus.RUNNING, startState.status)
            assertEquals(op, startState.operationType)
            assertEquals(0, startState.percentage)

            controller.updateProgress(sessionId, op, 0.25f)
            assertEquals(25, controller.state.value.percentage)

            controller.updateProgress(sessionId, op, 0.50f)
            assertEquals(50, controller.state.value.percentage)

            controller.updateProgress(sessionId, op, 0.75f)
            assertEquals(75, controller.state.value.percentage)

            // Running never displays 100% even if raw value reaches 1.0f before completion
            controller.updateProgress(sessionId, op, 1.0f)
            assertEquals(99, controller.state.value.percentage)
            assertEquals(TrackingProgressStatus.RUNNING, controller.state.value.status)

            assertTrue(controller.completeSession(sessionId))
            assertEquals(TrackingProgressStatus.COMPLETED, controller.state.value.status)
            assertEquals(100, controller.state.value.percentage)
            assertTrue(controller.state.value.isVisible)

            assertTrue(controller.dismissIfCompleted(sessionId))
            assertFalse(controller.state.value.isVisible)
            assertEquals(TrackingProgressStatus.IDLE, controller.state.value.status)
        }
    }

    @Test
    fun categoryAndEngineStateMapToCorrectDetectionAndTrackingOperations() {
        assertEquals(
            TrackingOperationType.OBJECT_DETECTION,
            TrackingOperationType.forCategory(TrackingCategory.OBJECT, TrackingEngineState.DETECTING)
        )
        assertEquals(
            TrackingOperationType.OBJECT_TRACKING,
            TrackingOperationType.forCategory(TrackingCategory.OBJECT, TrackingEngineState.TRACKING)
        )
        assertEquals(
            TrackingOperationType.FACE_DETECTION,
            TrackingOperationType.forCategory(TrackingCategory.FACE, TrackingEngineState.DETECTING)
        )
        assertEquals(
            TrackingOperationType.FACE_TRACKING,
            TrackingOperationType.forCategory(TrackingCategory.FACE, TrackingEngineState.TRACKING)
        )
        assertEquals(
            TrackingOperationType.BODY_DETECTION,
            TrackingOperationType.forCategory(TrackingCategory.BODY, TrackingEngineState.DETECTING)
        )
        assertEquals(
            TrackingOperationType.BODY_TRACKING,
            TrackingOperationType.forCategory(TrackingCategory.BODY, TrackingEngineState.TRACKING)
        )
    }

    @Test
    fun failedOperationNeverShowsHundredPercentAndDismissesImmediately() {
        val controller = TrackingProgressController()
        val sessionId = controller.startSession(TrackingOperationType.FACE_DETECTION)
        controller.updateProgress(sessionId, TrackingOperationType.FACE_DETECTION, 0.40f)
        assertEquals(40, controller.state.value.percentage)

        controller.failSession(sessionId)
        val failed = controller.state.value
        assertEquals(TrackingProgressStatus.FAILED, failed.status)
        assertFalse(failed.isVisible)
        assertTrue(failed.percentage < 100)
        assertEquals(40, failed.percentage)

        // Subsequent complete or dismiss on failed session is ignored
        assertFalse(controller.completeSession(sessionId))
        assertFalse(controller.dismissIfCompleted(sessionId))
    }

    @Test
    fun cancelledOperationDismissesSafelyAndIgnoresLateUpdates() {
        val controller = TrackingProgressController()
        val sessionId = controller.startSession(TrackingOperationType.BODY_TRACKING)
        controller.updateProgress(sessionId, TrackingOperationType.BODY_TRACKING, 0.62f)
        assertEquals(62, controller.state.value.percentage)

        controller.cancelSession(sessionId)
        val cancelled = controller.state.value
        assertEquals(TrackingProgressStatus.CANCELLED, cancelled.status)
        assertFalse(cancelled.isVisible)
        assertEquals(0, cancelled.percentage)

        // Late frame progress after cancellation is ignored
        controller.updateProgress(sessionId, TrackingOperationType.BODY_TRACKING, 0.90f)
        assertEquals(TrackingProgressStatus.CANCELLED, controller.state.value.status)
        assertFalse(controller.state.value.isVisible)
    }

    @Test
    fun olderOperationCannotUpdateCompleteOrDismissNewerOperation() {
        val controller = TrackingProgressController()
        val oldId = controller.startSession(TrackingOperationType.OBJECT_DETECTION)
        controller.updateProgress(oldId, TrackingOperationType.OBJECT_DETECTION, 0.55f)

        // Start newer operation before older finishes or dismisses
        val newId = controller.startSession(TrackingOperationType.FACE_TRACKING)
        assertEquals(newId, controller.currentSessionId)
        assertEquals(0, controller.state.value.percentage)
        assertEquals(TrackingOperationType.FACE_TRACKING, controller.state.value.operationType)
        assertTrue(controller.state.value.isVisible)

        // Stale callbacks from oldId are completely ignored
        controller.updateProgress(oldId, TrackingOperationType.OBJECT_TRACKING, 0.85f)
        assertEquals(0, controller.state.value.percentage)
        assertEquals(TrackingOperationType.FACE_TRACKING, controller.state.value.operationType)

        assertFalse(controller.completeSession(oldId))
        assertEquals(TrackingProgressStatus.RUNNING, controller.state.value.status)

        assertFalse(controller.dismissIfCompleted(oldId))
        assertTrue(controller.state.value.isVisible)

        controller.failSession(oldId)
        assertTrue(controller.state.value.isVisible)
        assertEquals(TrackingProgressStatus.RUNNING, controller.state.value.status)

        controller.cancelSession(oldId)
        assertTrue(controller.state.value.isVisible)
        assertEquals(TrackingProgressStatus.RUNNING, controller.state.value.status)
    }

    @Test
    fun completedSessionAutoDismissDoesNotDismissNewSessionStartedDuringDelay() {
        val controller = TrackingProgressController()
        val firstId = controller.startSession(TrackingOperationType.OBJECT_TRACKING)
        controller.updateProgress(firstId, TrackingOperationType.OBJECT_TRACKING, 0.80f)
        assertTrue(controller.completeSession(firstId))
        assertEquals(100, controller.state.value.percentage)

        // User immediately triggers a second operation while first is in its brief 100% hold
        val secondId = controller.startSession(TrackingOperationType.BODY_DETECTION)
        assertTrue(controller.state.value.isVisible)
        assertEquals(0, controller.state.value.percentage)

        // First operation's auto-dismiss fires late -> must NOT dismiss second operation
        assertFalse(controller.dismissIfCompleted(firstId))
        assertTrue(controller.state.value.isVisible)
        assertEquals(secondId, controller.state.value.sessionId)
        assertEquals(TrackingProgressStatus.RUNNING, controller.state.value.status)
    }

    @Test
    fun pauseAndResumePreserveExactProgressAndDoNotRewind() {
        val controller = TrackingProgressController()
        val sessionId = controller.startSession(TrackingOperationType.FACE_TRACKING)
        controller.updateProgress(sessionId, TrackingOperationType.FACE_TRACKING, 0.44f)
        controller.setPaused(sessionId, true)
        assertTrue(controller.state.value.isPaused)
        assertEquals(44, controller.state.value.percentage)

        // Attempting a backward progress value never rewinds monotonic state
        controller.updateProgress(sessionId, TrackingOperationType.FACE_TRACKING, 0.20f)
        assertEquals(44, controller.state.value.percentage)

        controller.setPaused(sessionId, false)
        assertFalse(controller.state.value.isPaused)
        assertEquals(44, controller.state.value.percentage)
    }

    @Test
    fun reducerFiltersMicroUpdatesToPreventExcessiveRecompositions() {
        val s0 = TrackingProgressReducer.start(
            TrackingProgressState(),
            newSessionId = 1L,
            operationType = TrackingOperationType.OBJECT_TRACKING
        )
        val s1 = TrackingProgressReducer.update(s0, 1L, TrackingOperationType.OBJECT_TRACKING, 0.251f)
        val s2 = TrackingProgressReducer.update(s1, 1L, TrackingOperationType.OBJECT_TRACKING, 0.252f)
        // Same integer percent and delta < 0.005f returns exact same instance
        assertTrue(s1 === s2)
    }
}
