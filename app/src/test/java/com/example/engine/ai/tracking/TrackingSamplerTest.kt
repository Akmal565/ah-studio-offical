package com.example.engine.ai.tracking

import com.example.engine.ai.NormalizedRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackingSamplerTest {

    @Test
    fun stabilizerUsesSourceCadenceEvenOnLongClips() {
        assertEquals(16_667L, TrackingSampler.trackTimeStepUs(90_000_000L, 24, 60f))
        assertEquals(41_708L, TrackingSampler.trackTimeStepUs(90_000_000L, 24, 23.976f))
        assertEquals(33_333L, TrackingSampler.trackTimeStepUs(90_000_000L, 24, Float.NaN))
    }

    @Test
    fun initialScanIsSparseAndStartsAtPlayhead() {
        val times = TrackingSampler.initialScanTimes(
            startUs = 1_000_000L,
            endUs = 5_000_000L,
            maxLookaheadUs = 800_000L,
            stepUs = 250_000L
        )
        assertEquals(listOf(1_000_000L, 1_250_000L, 1_500_000L, 1_750_000L, 1_800_000L), times)
        assertTrue(times.size <= 5)
        assertEquals(1_000_000L, times.first())
    }

    @Test
    fun initialScanDoesNotWalkPastClipEnd() {
        val times = TrackingSampler.initialScanTimes(0L, 400_000L, 800_000L, 250_000L)
        assertEquals(listOf(0L, 250_000L, 400_000L), times)
        assertTrue(times.last() <= 400_000L)
    }

    @Test
    fun fallbackScanIsBoundedStrictlyInsideTheRange() {
        val times = TrackingSampler.fallbackScanTimes(0L, 10_000_000L, maxSamples = 10)
        assertEquals(10, times.size)
        assertTrue(times.first() > 0L)
        assertTrue(times.last() < 10_000_000L)
        // Evenly spaced, strictly ascending interior samples.
        for (i in 1 until times.size) {
            assertTrue(times[i] > times[i - 1])
        }
        assertEquals(times[1] - times[0], times[0] - 0L)
    }

    @Test
    fun fallbackScanSkipsUltraShortRangesAlreadyCoveredByTheInitialScan() {
        assertTrue(TrackingSampler.fallbackScanTimes(1_000_000L, 1_100_000L).isEmpty())
        assertTrue(TrackingSampler.fallbackScanTimes(0L, 0L).isEmpty())
    }

    @Test
    fun fallbackScanClampsSampleCount() {
        val times = TrackingSampler.fallbackScanTimes(0L, 60_000_000L, maxSamples = 500)
        assertTrue(times.isNotEmpty())
        assertTrue(times.size <= 32)
    }

    @Test
    fun shouldRedetectOnlyOnIntervalConfidenceJumpOrLoss() {
        assertFalse(TrackingSampler.shouldRedetect(1, 0, 0.9f, 0f, 16))
        assertTrue(TrackingSampler.shouldRedetect(16, 0, 0.9f, 0f, 16))
        assertTrue(TrackingSampler.shouldRedetect(3, 1, 0.9f, 0f, 16))
        assertFalse(TrackingSampler.shouldRedetect(3, 2, 0.9f, 0f, 16, 3))
        assertTrue(TrackingSampler.shouldRedetect(3, 3, 0.9f, 0f, 16, 3))
        assertTrue(TrackingSampler.shouldRedetect(3, 0, 0.20f, 0f, 16))
        assertTrue(TrackingSampler.shouldRedetect(3, 0, 0.9f, 0.25f, 16))
    }

    @Test
    fun lostLockDoesNotAbortRemainingDuration() {
        assertTrue(TrackingSampler.isRecovering(TrackingSampler.LOST_FRAMES))
        assertFalse(TrackingSampler.isUnrecoverableYet(TrackingSampler.LOST_FRAMES))
        assertTrue(TrackingSampler.isUnrecoverableYet(TrackingSampler.RECOVERY_WINDOW_FRAMES))
        assertTrue(TrackingSampler.RECOVERY_WINDOW_FRAMES > TrackingSampler.LOST_FRAMES)
    }

    @Test
    fun predictBoxUsesConstantVelocity() {
        val a = NormalizedRect(0.20f, 0.20f, 0.40f, 0.40f)
        val b = NormalizedRect(0.30f, 0.20f, 0.50f, 0.40f)
        val p = TrackingSampler.predictBox(b, a)
        assertEquals(0.50f, p.centerX, 0.001f)
        assertEquals(0.30f, p.centerY, 0.001f)
        assertEquals(0.20f, p.width, 0.001f)
    }

    @Test
    fun progressGateThrottlesSameState() {
        var t = 0L
        val gate = TrackingSampler.ProgressGate(minIntervalMs = 80L, nowMs = { t })
        assertTrue(gate.shouldEmit("TRACKING"))
        t = 40L
        assertFalse(gate.shouldEmit("TRACKING"))
        t = 90L
        assertTrue(gate.shouldEmit("TRACKING"))
        assertTrue(gate.shouldEmit("LOST"))
        t = 91L
        assertTrue(gate.shouldEmit("TRACKING", force = true))
    }

    @Test
    fun analyzeProgressNeverRewindsAfterLock() {
        val lock = TrackingSampler.mapAnalyzeProgress(0.12f, com.example.engine.ai.TrackingEngineState.DETECTING)
        val justLocked = TrackingSampler.mapAnalyzeProgress(0f, com.example.engine.ai.TrackingEngineState.TRACKING)
        val mid = TrackingSampler.mapAnalyzeProgress(0.5f, com.example.engine.ai.TrackingEngineState.TRACKING)
        val done = TrackingSampler.mapAnalyzeProgress(1f, com.example.engine.ai.TrackingEngineState.COMPLETED)
        assertEquals(0.12f, lock, 0.001f)
        assertEquals(0.15f, justLocked, 0.001f)
        assertTrue("track start must stay at or above lock", justLocked + 1e-4f >= lock)
        assertEquals(0.15f + 0.5f * 0.85f, mid, 0.001f)
        assertEquals(1f, done, 0.001f)
        assertTrue(mid > justLocked)
    }

    @Test
    fun adaptiveFpsDropsOnLongClips() {
        assertEquals(24, TrackingSampler.adaptiveAccuracyFps(4_000_000L, 24))
        assertEquals(16, TrackingSampler.adaptiveAccuracyFps(12_000_000L, 24))
        assertEquals(12, TrackingSampler.adaptiveAccuracyFps(25_000_000L, 24))
        assertEquals(10, TrackingSampler.adaptiveAccuracyFps(60_000_000L, 24))
        assertTrue(TrackingSampler.trackTimeStepUs(60_000_000L, 24) > TrackingSampler.trackTimeStepUs(3_000_000L, 24))
    }

    @Test
    fun detectionBudgetBeatsNaive24FpsScan() {
        val naive24Fps = 1_000_000L / 41_666L
        val sparse = TrackingSampler.initialScanTimes(0L, 10_000_000L).size
        assertTrue("sparse lock=$sparse should be far below a 1s 24fps scan ($naive24Fps)", sparse <= 5)
        assertTrue(sparse < naive24Fps)
    }
}

class BodyPoseLandmarksTest {

    @Test
    fun fullBodyKeepsAllThirtyThreePoints() {
        assertEquals(33, BodyPoseLandmarks.COUNT)
        assertEquals(33, BodyPoseLandmarks.ALL.size)
        val raw = List(33) { i -> i / 33f to i / 40f }
        val filtered = BodyPoseLandmarks.filterLandmarks(raw, com.example.engine.ai.BodyTrackingFeature.FULL_BODY)
        assertEquals(33, filtered.size)
        assertEquals(33, BodyPoseLandmarks.visibleCount(filtered))
    }

    @Test
    fun armFilterHidesLegsAndKeepsWrists() {
        val raw = List(33) { i -> i.toFloat() to i.toFloat() }
        val arms = BodyPoseLandmarks.filterLandmarks(raw, com.example.engine.ai.BodyTrackingFeature.ARMS)
        assertEquals(33, arms.size)
        assertEquals(-1f, arms[0].first, 0f)
        assertTrue(arms[15].first >= 0f)
        assertTrue(arms[16].first >= 0f)
        assertEquals(-1f, arms[27].first, 0f)
        assertEquals(BodyPoseLandmarks.ARMS.size, BodyPoseLandmarks.visibleCount(arms))
    }

    @Test
    fun idsForMatchesLimbSets() {
        assertEquals(BodyPoseLandmarks.LEGS.toList(), BodyPoseLandmarks.idsFor(com.example.engine.ai.BodyTrackingFeature.LEGS).toList())
        assertEquals(BodyPoseLandmarks.UPPER.toList(), BodyPoseLandmarks.idsFor(com.example.engine.ai.BodyTrackingFeature.UPPER_BODY).toList())
    }
}
