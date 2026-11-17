package com.example.ui.components.tracking

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.example.engine.ai.TrackingOperationType
import com.example.engine.ai.TrackingProgressController
import com.example.engine.ai.TrackingProgressState
import com.example.engine.ai.TrackingProgressStatus
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TrackingFloatingProgressIndicatorTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun displaysLogoRingAndSynchronizedPercentageForAllSixOperations() {
        val controller = TrackingProgressController()
        var currentState by mutableStateOf(controller.state.value)

        // NB: the test drives visibility/progress mutations AFTER composition from the test
        // thread, so the frame clock must keep auto-advancing or the post-mutation
        // recomposition is never pumped under Robolectric (the nodes never appear).
        // TextAnimateGalleryLayoutTest can freeze the clock because its assertions do not
        // depend on post-setContent state changes.
        composeRule.setContent {
            MaterialTheme {
                Box(modifier = Modifier.width(390.dp).height(844.dp)) {
                    TrackingFloatingProgressIndicator(
                        state = currentState,
                        modifier = Modifier.align(Alignment.TopCenter).padding(top = 14.dp)
                    )
                }
            }
        }

        val operations = listOf(
            TrackingOperationType.OBJECT_DETECTION,
            TrackingOperationType.OBJECT_TRACKING,
            TrackingOperationType.FACE_DETECTION,
            TrackingOperationType.FACE_TRACKING,
            TrackingOperationType.BODY_DETECTION,
            TrackingOperationType.BODY_TRACKING
        )
        operations.forEach { op ->
            val sessionId = controller.startSession(op)
            currentState = controller.state.value
            composeRule.mainClock.advanceTimeBy(250)
            composeRule.waitForIdle()

            // Only one floating indicator exists at a time
            composeRule.onAllNodesWithTag("tracking_floating_progress_indicator").assertCountEquals(1)
            composeRule.onNodeWithTag("tracking_floating_progress_logo", useUnmergedTree = true).assertExists()
            composeRule.onNodeWithTag("tracking_floating_progress_ring", useUnmergedTree = true).assertExists()
            composeRule.onNodeWithTag("tracking_floating_progress_percent", useUnmergedTree = true).assertTextEquals("0%")
            composeRule.onNodeWithTag("tracking_floating_progress_label", useUnmergedTree = true).assertTextEquals(op.displayTitle)

            listOf(0.25f to "25%", 0.50f to "50%", 0.75f to "75%").forEach { (fraction, expected) ->
                controller.updateProgress(sessionId, op, fraction)
                currentState = controller.state.value
                composeRule.mainClock.advanceTimeBy(250)
                composeRule.waitForIdle()
                composeRule.onAllNodesWithTag("tracking_floating_progress_indicator").assertCountEquals(1)
                composeRule.onNodeWithTag("tracking_floating_progress_percent", useUnmergedTree = true)
                    .assertTextEquals(expected)
            }

            controller.completeSession(sessionId)
            currentState = controller.state.value
            composeRule.mainClock.advanceTimeBy(250)
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("tracking_floating_progress_percent", useUnmergedTree = true).assertTextEquals("100%")

            controller.dismissIfCompleted(sessionId)
            currentState = controller.state.value
            composeRule.mainClock.advanceTimeBy(300)
            composeRule.waitForIdle()
            composeRule.onAllNodesWithTag("tracking_floating_progress_indicator").assertCountEquals(0)
        }
    }

    @Test
    fun failedAndCancelledOperationsDismissWithoutFalseHundredPercent() {
        val controller = TrackingProgressController()
        var currentState by mutableStateOf(controller.state.value)

        // Auto-advancing clock: this test mutates progress/visibility after composition (see
        // the note in displaysLogoRingAndSynchronizedPercentageForAllSixOperations).
        composeRule.setContent {
            MaterialTheme {
                Box(modifier = Modifier.width(390.dp).height(844.dp)) {
                    TrackingFloatingProgressIndicator(
                        state = currentState,
                        modifier = Modifier.align(Alignment.TopCenter).padding(top = 14.dp)
                    )
                }
            }
        }

        // Failure case
        val failSession = controller.startSession(TrackingOperationType.FACE_DETECTION)
        controller.updateProgress(failSession, TrackingOperationType.FACE_DETECTION, 0.35f)
        currentState = controller.state.value
        composeRule.mainClock.advanceTimeBy(250)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("tracking_floating_progress_percent", useUnmergedTree = true).assertTextEquals("35%")

        controller.failSession(failSession)
        currentState = controller.state.value
        composeRule.mainClock.advanceTimeBy(300)
        composeRule.waitForIdle()
        composeRule.onAllNodesWithTag("tracking_floating_progress_indicator").assertCountEquals(0)

        // Cancellation case
        val cancelSession = controller.startSession(TrackingOperationType.BODY_TRACKING)
        controller.updateProgress(cancelSession, TrackingOperationType.BODY_TRACKING, 0.60f)
        currentState = controller.state.value
        composeRule.mainClock.advanceTimeBy(250)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("tracking_floating_progress_percent", useUnmergedTree = true).assertTextEquals("60%")

        controller.cancelSession(cancelSession)
        currentState = controller.state.value
        composeRule.mainClock.advanceTimeBy(300)
        composeRule.waitForIdle()
        composeRule.onAllNodesWithTag("tracking_floating_progress_indicator").assertCountEquals(0)
    }

    @Test
    fun staysWithinScreenBoundariesInPortrait() {
        val state = TrackingProgressState(
            sessionId = 1L,
            operationType = TrackingOperationType.OBJECT_TRACKING,
            status = TrackingProgressStatus.RUNNING,
            progress = 0.50f,
            isVisible = true
        )

        // Portrait 360x760. First composition only (no post-setContent mutation), so the frozen
        // frame clock is fine and deterministic here.
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            MaterialTheme {
                Box(modifier = Modifier.width(360.dp).height(760.dp)) {
                    TrackingFloatingProgressIndicator(
                        state = state,
                        compact = false,
                        modifier = Modifier.align(Alignment.TopCenter).padding(top = 14.dp, start = 14.dp, end = 14.dp)
                    )
                }
            }
        }
        composeRule.mainClock.advanceTimeBy(250)
        composeRule.waitForIdle()
        val portraitNode = composeRule.onNodeWithTag("tracking_floating_progress_indicator")
        portraitNode.assertIsDisplayed()
        val pBounds = portraitNode.getBoundsInRoot()
        assertTrue(pBounds.left >= 0.dp)
        assertTrue(pBounds.top >= 0.dp)
        assertTrue(pBounds.right <= 360.dp)
        assertTrue(pBounds.bottom <= 760.dp)
    }

    @Test
    fun staysWithinScreenBoundariesInLandscapeCompact() {
        val state = TrackingProgressState(
            sessionId = 1L,
            operationType = TrackingOperationType.OBJECT_TRACKING,
            status = TrackingProgressStatus.RUNNING,
            progress = 0.50f,
            isVisible = true
        )

        // Landscape compact 760x360 (separate test: Compose rules allow only one setContent per test).
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            MaterialTheme {
                Box(modifier = Modifier.width(760.dp).height(360.dp)) {
                    TrackingFloatingProgressIndicator(
                        state = state,
                        compact = true,
                        modifier = Modifier.align(Alignment.TopEnd).padding(top = 10.dp, start = 14.dp, end = 14.dp)
                    )
                }
            }
        }
        composeRule.mainClock.advanceTimeBy(250)
        composeRule.waitForIdle()
        val landscapeNode = composeRule.onNodeWithTag("tracking_floating_progress_indicator")
        landscapeNode.assertIsDisplayed()
        val lBounds = landscapeNode.getBoundsInRoot()
        assertTrue(lBounds.left >= 0.dp)
        assertTrue(lBounds.top >= 0.dp)
        assertTrue(lBounds.right <= 760.dp)
        // Compact indicator leaves bottom 40% tool panel region completely clear
        assertTrue(lBounds.bottom <= 216.dp)
    }
}
