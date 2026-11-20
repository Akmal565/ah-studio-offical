package com.example.engine.ai

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.Log
import com.example.domain.model.ClipKeyframe
import com.example.engine.ai.tracking.BodyPoseLandmarks
import com.example.engine.ai.tracking.FeatureDetector
import com.example.engine.ai.tracking.GrayImage
import com.example.engine.ai.tracking.Homography
import com.example.engine.ai.tracking.PlaneModel
import com.example.engine.ai.tracking.PlaneTrackFrame
import com.example.engine.ai.tracking.PlaneTracker
import com.example.engine.ai.tracking.Point2
import com.example.engine.ai.tracking.TrackFrameConverter
import com.example.engine.ai.tracking.TrackSmoother
import com.example.engine.ai.tracking.TrackingSampler
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceLandmark
import com.google.mlkit.vision.pose.PoseLandmark
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Production Motion Tracking Engine.
 *
 * Object: pyramidal LK + RANSAC similarity (SAD fallback).
 * Face: ML Kit FAST detector (lock) then LK between sparse re-detects.
 * Body: ML Kit pose detector then LK between sparse re-detects.
 *
 * Detection never runs on the main thread. Detectors are pooled. Initial lock
 * scans the playhead lookahead window first, then falls back to a sparse scan
 * across the WHOLE range before giving up. Intermediate frames are tracked,
 * not re-inferred, until confidence/drift demands a refresh.
 */
class MotionTrackerEngine {

    /**
     * Outcome of one detector pass on one frame. The engine reports WHY a lock failed
     * (frame decode failure vs detector error vs genuinely nothing found) instead of
     * collapsing every failure into "no face detected" — the swallowed-exception chain
     * was what made the device bug undiagnosable from the UI.
     */
    private sealed class DetectOutcome {
        data class Found(val target: DetectedTarget) : DetectOutcome()
        /** Detector ran fine and reported nothing on this frame. */
        object NoDetection : DetectOutcome()
        /** The video frame itself could not be decoded/scaled for this timestamp. */
        data class FrameUnavailable(val reason: String? = null) : DetectOutcome()
        /** The detector threw or timed out — a real failure, not "nothing there". */
        data class DetectorError(val message: String) : DetectOutcome()
    }

    companion object {
        private const val TAG = "MotionTrackerEngine"
        private const val MLKIT_TIMEOUT_MS = 1200L
        private const val LIVE_TIMEOUT_MS = 700L
        /** Live lock frames stay smaller than track-scan frames: the loop runs ~10x/s and
         *  decode+infer time dominates on mid-range phones. 480px keeps minFaceSize=0.05
         *  meaningfully above its floor (faces >= 24px) while halving the per-call work. */
        private const val LIVE_DETECT_WIDTH = 480
        private val BODY_LANDMARK_IDS = BodyPoseLandmarks.ALL

        suspend fun trackObjectMotion(
            context: Context? = null,
            clipId: String,
            startMs: Long,
            durationMs: Long,
            initialX: Float = 0f,
            initialY: Float = 0f,
            videoPath: String? = null,
            onProgress: (Float, String) -> Unit
        ): List<ClipKeyframe> {
            if (videoPath.isNullOrBlank()) {
                onProgress(0f, "No video source available for tracking")
                return emptyList()
            }
            val engine = MotionTrackerEngine()
            val startUs = startMs * 1000L
            val durationUs = durationMs * 1000L
            val initBox = NormalizedRect(
                left = (initialX / 2f + 0.5f - 0.1f).coerceIn(0f, 0.8f),
                top = (initialY / 2f + 0.5f - 0.1f).coerceIn(0f, 0.8f),
                right = (initialX / 2f + 0.5f + 0.1f).coerceIn(0.2f, 1.0f),
                bottom = (initialY / 2f + 0.5f + 0.1f).coerceIn(0.2f, 1.0f)
            )

            val result = engine.analyzeMotion(
                context = context,
                videoUri = videoPath,
                targetClipId = clipId,
                initialBox = initBox,
                startUs = startUs,
                durationUs = durationUs,
                category = TrackingCategory.OBJECT,
                onProgress = { p, msg, _ -> onProgress(p, msg) }
            )

            return com.example.engine.integration.KeyframeAnimationEngine.convertTrackingResultToClipKeyframes(result, startMs)
        }
    }

    private var argbScratch: IntArray = IntArray(0)

    /**
     * WHY the most recent detectLive pass produced nothing ("" when the last pass was
     * healthy). Real engine outcome — decode failure vs detector exception/timeout — so
     * the panel can show the actual reason instead of an empty overlay the user can only
     * read as "detection is broken". The device bug family this project keeps hitting
     * (registry NPE under R8, warm-up races) was invisible for weeks precisely because
     * every failure collapsed into an empty list.
     */
    @Volatile var lastLiveFailure: String = ""
        private set

    private fun recordLiveFailure(reason: String?) {
        lastLiveFailure = reason?.take(160) ?: "Unknown live-detection failure"
        Log.w(TAG, "Live detection failure: $lastLiveFailure")
    }

    private data class DetectedTarget(
        val box: NormalizedRect,
        val rotationDeg: Float,
        val confidence: Float,
        val landmarks: List<Pair<Float, Float>>,
        val trackingId: Int? = null,
        val anchorIndex: Int = 0
    )

    suspend fun analyzeMotion(
        context: Context?,
        videoUri: String,
        targetClipId: String,
        initialBox: NormalizedRect,
        startUs: Long,
        durationUs: Long,
        category: TrackingCategory = TrackingCategory.OBJECT,
        settings: MotionTrackingSettings = MotionTrackingSettings(),
        onProgress: (Float, String, TrackingEngineState) -> Unit,
        onPartial: ((List<MotionKeyframe>) -> Unit)? = null,
        /** Checked between frames; while true the analyze loop idles (Pause control). */
        isPaused: () -> Boolean = { false }
    ): TrackingResult = withContext(Dispatchers.Default) {
        val cacheKey = MotionTrackingCache.makeKey(
            clipId = targetClipId,
            videoUri = videoUri,
            category = category,
            region = initialBox,
            startUs = startUs,
            durationUs = durationUs,
            mode = settings.toString()
        )

        MotionTrackingCache.get(cacheKey)?.let { cached ->
            Log.d(TAG, "Cache hit for tracking result: $cacheKey")
            onProgress(1.0f, "Tracking loaded from cache", TrackingEngineState.COMPLETED)
            return@withContext cached
        }

        // Wait out any in-flight detector warm-up BEFORE the first ML Kit call: detectors
        // throw on overlapping process() calls, so the lock scan would otherwise race the
        // warm-up pass and every frame would report a detector error.
        if (category != TrackingCategory.MOTION) MlKitDetectorPool.awaitWarmUp()

        val progress = TrackingSampler.ProgressGate()
        val keyframes = mutableListOf<MotionKeyframe>()
        fun report(p: Float, msg: String, state: TrackingEngineState, force: Boolean = false) {
            val mapped = TrackingSampler.mapAnalyzeProgress(p, state)
            if (progress.shouldEmit(state, force)) {
                onProgress(mapped, msg, state)
                if (keyframes.size >= 2) onPartial?.invoke(keyframes.toList())
            }
        }

        val retriever = MediaMetadataRetriever()

        try {
            setDataSourceSafe(retriever, context, videoUri)
            coroutineContext.ensureActive()

            when (category) {
                TrackingCategory.FACE -> trackFaceInternal(retriever, initialBox, startUs, durationUs, settings, keyframes, ::report, isPaused)
                TrackingCategory.BODY -> trackBodyInternal(retriever, initialBox, startUs, durationUs, settings, keyframes, ::report, isPaused)
                TrackingCategory.MOTION -> trackMotionPointsInternal(retriever, initialBox, startUs, durationUs, settings, keyframes, ::report, isPaused)
                else -> trackObjectInternal(retriever, initialBox, startUs, durationUs, settings, keyframes, ::report, isPaused)
            }
        } catch (e: CancellationException) {
            report(0f, "Tracking cancelled", TrackingEngineState.CANCELLED, force = true)
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Tracking failed for category $category: ${e.message}", e)
            report(0f, "Tracking error: ${e.localizedMessage ?: "Unknown error"}", TrackingEngineState.FAILED, force = true)
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
            }
        }

        coroutineContext.ensureActive()

        val finalKeyframes = if (settings.smoothingFactor > 0.05f && keyframes.size > 2) {
            smoothKeyframes(keyframes, settings.smoothingFactor)
        } else {
            keyframes
        }

        val result = TrackingResult(
            targetId = "track_${System.currentTimeMillis()}",
            clipId = targetClipId,
            startTimestampUs = startUs,
            endTimestampUs = startUs + durationUs,
            keyframes = finalKeyframes,
            targetCategory = category
        )

        if (finalKeyframes.isNotEmpty()) {
            MotionTrackingCache.put(cacheKey, result)
            report(1.0f, "Tracking complete (${finalKeyframes.size} frames)", TrackingEngineState.COMPLETED, force = true)
        } else {
            report(0f, "No tracking target detected", TrackingEngineState.FAILED, force = true)
        }

        result
    }

    /**
     * Fast playhead detection for the Motion Tracking overlay. STREAM/FAST detectors,
     * scaled frame, short timeout — never dummy boxes.
     */
    suspend fun detectLive(
        context: Context?,
        videoUri: String,
        timeUs: Long,
        category: TrackingCategory,
        region: NormalizedRect = NormalizedRect.DEFAULT_CENTER,
        settings: MotionTrackingSettings = MotionTrackingSettings(),
        onProgress: ((Float) -> Unit)? = null
    ): List<LiveDetection> = withContext(Dispatchers.Default) {
        try {
            onProgress?.invoke(0.15f)
            // Same rule as analyzeMotion: never race an in-flight warm-up on the shared
            // detector instances — queued calls succeed the moment models are ready.
            MlKitDetectorPool.awaitWarmUp()
            onProgress?.invoke(0.35f)
            val retriever = liveRetriever(context, videoUri)
            val (w, h) = frameSize(retriever, LIVE_DETECT_WIDTH)
            val bmp = extractScaledFrame(retriever, timeUs, w, h, closestSync = true)
                ?: extractScaledFrame(retriever, timeUs, w, h, closestSync = false)
                ?: run {
                    recordLiveFailure("Video frame could not be decoded at ${timeUs / 1000}ms")
                    return@withContext emptyList()
                }
            onProgress?.invoke(0.60f)
            try {
                fun detectOnce(): List<LiveDetection> = when (category) {
                    TrackingCategory.FACE -> detectLiveFaces(bmp)
                    TrackingCategory.BODY -> detectLiveBodies(bmp, settings)
                    TrackingCategory.OBJECT -> detectLiveObjects(bmp)
                    TrackingCategory.MOTION -> detectLiveMotionPoints(bmp, region)
                    else -> emptyList()
                }
                // One retry: the first inference after a model load can exceed the live timeout
                // and read as "nothing there" — the overlay would then never show a box.
                val first = detectOnce()
                val detections = if (first.isNotEmpty()) first else detectOnce()
                if (detections.isNotEmpty()) lastLiveFailure = ""
                onProgress?.invoke(1.0f)
                detections
            } finally {
                if (!bmp.isRecycled) bmp.recycle()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "Live detect failed: ${t.message}")
            recordLiveFailure("${t.javaClass.simpleName}: ${t.message ?: "live detection failed"}")
            emptyList()
        }
    }

    /** Retriever reuse for the ~10x/second live loop: opening a fresh MediaMetadataRetriever
     *  per call spends most of its time on setDataSource, which starves detection time on
     *  mid-range phones and makes the overlay feel dead. Bounded to 2 entries. */
    private val liveRetrieverCache = LinkedHashMap<String, MediaMetadataRetriever>(4, 0.75f, true)

    @Synchronized
    private fun liveRetriever(context: Context?, videoUri: String): MediaMetadataRetriever {
        liveRetrieverCache[videoUri]?.let { return it }
        while (liveRetrieverCache.size >= 2) {
            val eldestKey = liveRetrieverCache.keys.firstOrNull() ?: break
            val evicted = liveRetrieverCache.remove(eldestKey)
            runCatching { evicted?.release() }
        }
        val retriever = MediaMetadataRetriever()
        setDataSourceSafe(retriever, context, videoUri)
        liveRetrieverCache[videoUri] = retriever
        return retriever
    }

    /** Called when live detection stops so cached retrievers do not pin the media file. */
    @Synchronized
    fun releaseLiveRetrievers() {
        liveRetrieverCache.values.forEach { runCatching { it.release() } }
        liveRetrieverCache.clear()
    }

    /**
     * Pause gate for the analyze loops. While [isPaused] reports true the loop idles
     * (cancellably) instead of decoding frames; entering/exiting emits one forced status
     * each so the panel shows exactly when tracking is paused.
     */
    private suspend fun awaitResume(
        isPaused: () -> Boolean,
        progress: Float,
        label: String,
        report: (Float, String, TrackingEngineState, Boolean) -> Unit
    ) {
        if (!isPaused()) return
        report(progress, "$label tracking paused", TrackingEngineState.TRACKING, true)
        while (isPaused() && coroutineContext.isActive) {
            delay(120)
        }
        if (coroutineContext.isActive) {
            report(progress, "Tracking $label...", TrackingEngineState.TRACKING, true)
        }
    }

    private suspend fun trackObjectInternal(
        retriever: MediaMetadataRetriever,
        initialBox: NormalizedRect,
        startUs: Long,
        durationUs: Long,
        settings: MotionTrackingSettings,
        keyframes: MutableList<MotionKeyframe>,
        report: (Float, String, TrackingEngineState, Boolean) -> Unit,
        isPaused: () -> Boolean = { false }
    ) {
        report(0f, "Detecting object...", TrackingEngineState.DETECTING, true)
        val lockBox = lockObjectBox(retriever, startUs, initialBox) { fraction ->
            report(
                fraction.coerceIn(0f, 1f) * TrackingSampler.LOCK_PROGRESS,
                "Detecting object...",
                TrackingEngineState.DETECTING,
                fraction >= 1f
            )
        }
        val planar = settings.featureMode == MotionFeatureType.PLANAR
        val model = if (planar) PlaneModel.HOMOGRAPHY else PlaneModel.SIMILARITY
        if (trackWithPlaneModel(
                retriever, lockBox, startUs, durationUs, settings,
                model, planar, keyframes, report, "object", isPaused
            )
        ) return

        val safeDurationUs = durationUs.coerceAtLeast(1L)
        val timeStepUs = TrackingSampler.trackTimeStepUs(safeDurationUs, settings.accuracyFps)
        val endUs = startUs + safeDurationUs
        val totalFrames = (((endUs - startUs) / timeStepUs).coerceAtLeast(1L) + 1L).toInt()
        var currentUs = startUs

        val initialBitmap = extractScaledFrame(retriever, startUs, TrackingSampler.TRACK_WIDTH, closestSync = true)
        if (initialBitmap == null) {
            report(0f, "Failed to read video frame at start time", TrackingEngineState.FAILED, true)
            return
        }

        val initFrame: Bitmap = initialBitmap
        var refFrame: Bitmap = initFrame
        val w = refFrame.width
        val h = refFrame.height

        var currentBox = lockBox
        val initialW = lockBox.width.coerceAtLeast(0.01f)
        val initialH = lockBox.height.coerceAtLeast(0.01f)
        var lastGoodBox = lockBox

        keyframes.add(
            MotionKeyframe(
                timestampUs = startUs,
                centerX = lockBox.centerX,
                centerY = lockBox.centerY,
                scaleX = 1.0f,
                scaleY = 1.0f,
                rotationDeg = 0.0f,
                confidence = 1.0f
            )
        )

        currentUs += timeStepUs
        var consecutiveLosses = 0
        var frameIndex = 1
        var processedFrames = 1
        report((processedFrames.toFloat() / totalFrames.toFloat()).coerceIn(0f, 1f), "Tracking object...", TrackingEngineState.TRACKING, true)

        while (currentUs <= endUs && coroutineContext.isActive) {
            coroutineContext.ensureActive()
            awaitResume(isPaused, (processedFrames.toFloat() / totalFrames.toFloat()).coerceIn(0f, 1f), "object", report)
            val currFrame = extractScaledFrame(retriever, currentUs, w, h, closestSync = false)
            if (currFrame != null) {
                val matched = matchTemplateSAD(
                    refFrame = refFrame,
                    currFrame = currFrame,
                    lastBox = currentBox,
                    searchFactor = if (consecutiveLosses > 0) settings.searchWindowFactor * 1.5f else settings.searchWindowFactor
                )
                val jump = TrackingSampler.jumpDistance(matched.first, currentBox)
                val accepted = matched.second >= TrackingSampler.CONFIDENCE_LOST && jump <= TrackingSampler.JUMP_REJECT

                if (accepted) {
                    consecutiveLosses = 0
                    val scaleX = (matched.first.width / initialW).coerceIn(0.1f, 5.0f)
                    val scaleY = (matched.first.height / initialH).coerceIn(0.1f, 5.0f)
                    keyframes.add(
                        MotionKeyframe(
                            timestampUs = currentUs,
                            centerX = matched.first.centerX.coerceIn(0f, 1f),
                            centerY = matched.first.centerY.coerceIn(0f, 1f),
                            scaleX = scaleX,
                            scaleY = scaleY,
                            rotationDeg = 0.0f,
                            confidence = matched.second
                        )
                    )
                    lastGoodBox = currentBox
                    currentBox = matched.first
                    if (frameIndex % 10 == 0) {
                        if (refFrame != initFrame && !refFrame.isRecycled) refFrame.recycle()
                        refFrame = currFrame
                    } else if (currFrame != refFrame && !currFrame.isRecycled) {
                        currFrame.recycle()
                    }
                } else {
                    consecutiveLosses++
                    if (!settings.lostTargetRecovery && TrackingSampler.isUnrecoverableYet(consecutiveLosses)) {
                        if (currFrame != refFrame && !currFrame.isRecycled) currFrame.recycle()
                        if (refFrame != initFrame && !refFrame.isRecycled) refFrame.recycle()
                        if (!initFrame.isRecycled) initFrame.recycle()
                        val pLost = (processedFrames.toFloat() / totalFrames.toFloat()).coerceIn(0f, 0.99f)
                        report(pLost, "Object target lost — Lost Target Recovery is off", TrackingEngineState.FAILED, true)
                        return
                    }
                    if (consecutiveLosses <= TrackingSampler.PREDICT_FRAMES && keyframes.size >= 2) {
                        val predicted = TrackingSampler.predictBox(currentBox, lastGoodBox)
                        keyframes.add(
                            MotionKeyframe(
                                timestampUs = currentUs,
                                centerX = predicted.centerX,
                                centerY = predicted.centerY,
                                scaleX = (predicted.width / initialW).coerceIn(0.1f, 5.0f),
                                scaleY = (predicted.height / initialH).coerceIn(0.1f, 5.0f),
                                confidence = 0.25f
                            )
                        )
                        currentBox = predicted
                    } else if (keyframes.isNotEmpty()) {
                        keyframes.add(keyframes.last().copy(timestampUs = currentUs, confidence = 0.12f))
                    }
                    if (currFrame != refFrame && !currFrame.isRecycled) currFrame.recycle()
                    if (TrackingSampler.isUnrecoverableYet(consecutiveLosses) &&
                        consecutiveLosses == TrackingSampler.RECOVERY_WINDOW_FRAMES
                    ) {
                        val p = (processedFrames.toFloat() / totalFrames.toFloat()).coerceIn(0f, 1f)
                        report(p, "Object target lost — still scanning", TrackingEngineState.LOST, true)
                    }
                }
            }

            frameIndex++
            processedFrames++
            val p = (processedFrames.toFloat() / totalFrames.toFloat()).coerceIn(0f, 1f)
            val state = when {
                TrackingSampler.isUnrecoverableYet(consecutiveLosses) -> TrackingEngineState.LOST
                TrackingSampler.isRecovering(consecutiveLosses) -> TrackingEngineState.RECOVERING
                else -> TrackingEngineState.TRACKING
            }
            report(p, "Tracking object...", state, false)
            currentUs += timeStepUs
        }

        if (refFrame != initFrame && !refFrame.isRecycled) refFrame.recycle()
        if (!initFrame.isRecycled) initFrame.recycle()
    }

    private suspend fun trackFaceInternal(
        retriever: MediaMetadataRetriever,
        initialBox: NormalizedRect,
        startUs: Long,
        durationUs: Long,
        settings: MotionTrackingSettings,
        keyframes: MutableList<MotionKeyframe>,
        report: (Float, String, TrackingEngineState, Boolean) -> Unit,
        isPaused: () -> Boolean = { false }
    ) {
        report(0f, "Detecting face...", TrackingEngineState.DETECTING, true)
        // Detector creation stays inside runCatching so an unavailable engine (registry
        // failure under shrinking, model load failure) surfaces as the honest scan
        // diagnostic "detector error on N of M scan frames" instead of escaping as a bare
        // exception that analyzeMotion reports as "Tracking error: Unknown error".
        val lockDetector = runCatching { MlKitDetectorPool.faceLockDetector() }
            .onFailure { recordLiveFailure("Face detector unavailable: ${it.message ?: it.javaClass.simpleName}") }
            .getOrNull()
        val landmarkDetector = runCatching { MlKitDetectorPool.faceLandmarkDetector() }.getOrNull()

        trackDetectThenLk(
            retriever = retriever,
            startUs = startUs,
            durationUs = durationUs,
            settings = settings,
            keyframes = keyframes,
            report = report,
            isPaused = isPaused,
            label = "face",
            lostMessage = "Face not detected in video",
            detect = { bitmap, preferLandmarks, last ->
                val chosen = if (preferLandmarks) landmarkDetector ?: lockDetector else lockDetector
                if (chosen == null) {
                    DetectOutcome.DetectorError("Face detector unavailable")
                } else {
                    detectFace(bitmap, chosen, last, initialBox)
                }
            }
        )
    }

    private suspend fun trackBodyInternal(
        retriever: MediaMetadataRetriever,
        initialBox: NormalizedRect,
        startUs: Long,
        durationUs: Long,
        settings: MotionTrackingSettings,
        keyframes: MutableList<MotionKeyframe>,
        report: (Float, String, TrackingEngineState, Boolean) -> Unit,
        isPaused: () -> Boolean = { false }
    ) {
        report(0f, "Detecting body pose...", TrackingEngineState.DETECTING, true)
        // Same detector-availability guard as the face path: a broken pose engine must
        // report WHY through the scan diagnostics, not crash the analyze.
        val detector = runCatching { MlKitDetectorPool.poseDetector() }
            .onFailure { recordLiveFailure("Pose detector unavailable: ${it.message ?: it.javaClass.simpleName}") }
            .getOrNull()
        trackDetectThenLk(
            retriever = retriever,
            startUs = startUs,
            durationUs = durationUs,
            settings = settings,
            keyframes = keyframes,
            report = report,
            isPaused = isPaused,
            label = "body",
            lostMessage = "Body pose not detected in video",
            detect = { bitmap, _, last ->
                if (detector == null) {
                    DetectOutcome.DetectorError("Pose detector unavailable")
                } else {
                    when (val outcome = detectBody(bitmap, detector, last, initialBox)) {
                        is DetectOutcome.Found -> outcome.copy(
                            target = outcome.target.copy(
                                landmarks = BodyPoseLandmarks.filterLandmarks(
                                    outcome.target.landmarks, settings.bodyRegion
                                )
                            )
                        )
                        else -> outcome
                    }
                }
            }
        )
    }

    /** Why the last lock scan failed: per-frame counters that turn "no face detected"
     *  into an actionable message (decode failures vs detector errors vs clean miss). */
    private class ScanDiagnostics {
        var attempts = 0
        var frameFailures = 0
        var detectorErrors = 0
        var noDetections = 0
        var lastDetectorError: String? = null

        fun failureMessage(lostMessage: String): String = when {
            attempts == 0 -> lostMessage
            frameFailures == attempts ->
                "$lostMessage — frame decode failed on all $attempts scan frames"
            detectorErrors > 0 ->
                "$lostMessage — detector error on $detectorErrors of $attempts scan frames" +
                    (lastDetectorError?.let { " ($it)" } ?: "")
            else -> "$lostMessage — scanned $attempts frames, no target found"
        }
    }

    /**
     * Shared Face/Body pipeline: sparse ML Kit lock → pyramidal LK → adaptive re-detect.
     * Lock failure reports WHY (frames undecodable / detector error / nothing found) and
     * only after a sparse fallback scan across the WHOLE range — a face that appears mid-clip
     * or a glance-away moment at the playhead no longer reads as "no face in the video".
     */
    private suspend fun trackDetectThenLk(
        retriever: MediaMetadataRetriever,
        startUs: Long,
        durationUs: Long,
        settings: MotionTrackingSettings,
        keyframes: MutableList<MotionKeyframe>,
        report: (Float, String, TrackingEngineState, Boolean) -> Unit,
        label: String,
        lostMessage: String,
        detect: (Bitmap, Boolean, DetectedTarget?) -> DetectOutcome,
        isPaused: () -> Boolean = { false }
    ) {
        val safeDurationUs = durationUs.coerceAtLeast(1L)
        val timeStepUs = TrackingSampler.trackTimeStepUs(safeDurationUs, settings.accuracyFps)
        val endUs = startUs + safeDurationUs
        val (detectW, detectH) = frameSize(retriever, TrackingSampler.DETECT_WIDTH)
        val primaryScanTimes = TrackingSampler.initialScanTimes(startUs, endUs)
        val fallbackScanTimes = TrackingSampler.fallbackScanTimes(startUs, endUs)
        val totalScanBudget = (primaryScanTimes.size + fallbackScanTimes.size).coerceAtLeast(1)

        var lock: DetectedTarget? = null
        var lockTime = startUs
        var lockGray: GrayImage? = null
        val scanDiag = ScanDiagnostics()

        suspend fun scanAt(scanUs: Long): Boolean {
            coroutineContext.ensureActive()
            scanDiag.attempts++
            val frame = extractScaledFrame(retriever, scanUs, detectW, detectH, closestSync = true)
            if (frame == null) {
                scanDiag.frameFailures++
                val scanFrac = (scanDiag.attempts.toFloat() / totalScanBudget.toFloat()).coerceIn(0f, 1f)
                report(scanFrac * TrackingSampler.LOCK_PROGRESS, "Detecting $label...", TrackingEngineState.DETECTING, false)
                return false
            }
            try {
                when (val outcome = detect(frame, false, null)) {
                    is DetectOutcome.Found -> {
                        lock = outcome.target
                        lockTime = scanUs
                        lockGray = bitmapToGray(frame)
                        report(TrackingSampler.LOCK_PROGRESS, "Detecting $label...", TrackingEngineState.DETECTING, true)
                        return true
                    }
                    DetectOutcome.NoDetection -> scanDiag.noDetections++
                    is DetectOutcome.DetectorError -> {
                        scanDiag.detectorErrors++
                        scanDiag.lastDetectorError = outcome.message
                    }
                    is DetectOutcome.FrameUnavailable -> scanDiag.frameFailures++
                }
            } finally {
                if (!frame.isRecycled) frame.recycle()
            }
            val scanFrac = (scanDiag.attempts.toFloat() / totalScanBudget.toFloat()).coerceIn(0f, 1f)
            report(scanFrac * TrackingSampler.LOCK_PROGRESS, "Detecting $label...", TrackingEngineState.DETECTING, false)
            return false
        }

        // Primary lock window: the playhead lookahead (current frame first, 250ms steps).
        for (scanUs in primaryScanTimes) {
            if (scanAt(scanUs)) break
        }
        if (lock == null) {
            // Sparse fallback across the WHOLE range before declaring failure: the subject
            // can enter the clip later, or the playhead can sit on a glance-away moment.
            val scanFrac = (scanDiag.attempts.toFloat() / totalScanBudget.toFloat()).coerceIn(0f, 1f)
            report(
                scanFrac * TrackingSampler.LOCK_PROGRESS,
                "No ${label} near the playhead — scanning the full range...",
                TrackingEngineState.DETECTING,
                true
            )
            for (scanUs in fallbackScanTimes) {
                if (scanAt(scanUs)) break
            }
        }

        if (lock == null || lockGray == null) {
            report(0f, scanDiag.failureMessage(lostMessage), TrackingEngineState.FAILED, true)
            return
        }

        val initialBox = lock!!.box
        val initialW = initialBox.width.coerceAtLeast(0.01f)
        val initialH = initialBox.height.coerceAtLeast(0.01f)
        keyframes.add(
            MotionKeyframe(
                timestampUs = lockTime,
                centerX = initialBox.centerX,
                centerY = initialBox.centerY,
                scaleX = 1f,
                scaleY = 1f,
                rotationDeg = lock!!.rotationDeg,
                confidence = lock!!.confidence,
                landmarkPoints = lock!!.landmarks
            )
        )
        val trackSpanUs = (endUs - lockTime).coerceAtLeast(1L)
        val totalTrackFrames = (((trackSpanUs / timeStepUs).coerceAtLeast(1L)) + 1L).toInt()
        var processedTrackFrames = 1
        report(
            (processedTrackFrames.toFloat() / totalTrackFrames.toFloat()).coerceIn(0f, 1f),
            "${label.replaceFirstChar { it.uppercase() }} locked. Tracking...",
            TrackingEngineState.TRACKING,
            true
        )

        var currentBox = initialBox
        var lastGoodBox = initialBox
        var lastTarget = lock
        var lastRotation = lock!!.rotationDeg
        var lastLandmarks = lock!!.landmarks
        var lastConfidence = lock!!.confidence
        var consecutiveLosses = 0
        var frameIndex = 1
        var currentUs = (lockTime + timeStepUs).coerceAtMost(endUs)

        var tracker = planeTrackerFor(lockGray!!, currentBox, settings)
        var converter = TrackFrameConverter(
            boxCorners(currentBox, lockGray!!.width, lockGray!!.height),
            lockGray!!.width,
            lockGray!!.height,
            settings.followPosition,
            settings.followScale,
            settings.followRotation
        )
        var seedW = lockGray!!.width
        var seedH = lockGray!!.height
        var scaleRefX = 1f
        var scaleRefY = 1f

        while (currentUs <= endUs && coroutineContext.isActive) {
            coroutineContext.ensureActive()
            awaitResume(
                isPaused,
                (processedTrackFrames.toFloat() / totalTrackFrames.toFloat()).coerceIn(0f, 1f),
                label,
                report
            )
            val jumpHint = TrackingSampler.jumpDistance(currentBox, lastGoodBox)
            val redetect = TrackingSampler.shouldRedetect(frameIndex, consecutiveLosses, lastConfidence, jumpHint)
            val state = when {
                TrackingSampler.isUnrecoverableYet(consecutiveLosses) -> TrackingEngineState.LOST
                TrackingSampler.isRecovering(consecutiveLosses) -> TrackingEngineState.RECOVERING
                redetect -> TrackingEngineState.REDETECTING
                else -> TrackingEngineState.TRACKING
            }

            val gray = frameGray(retriever, currentUs, detectW, detectH, closestSync = false)
            var emitted = false

            if (redetect) {
                val detectBmp = extractScaledFrame(retriever, currentUs, detectW, detectH, closestSync = true)
                if (detectBmp != null) {
                    try {
                        val found = (detect(detectBmp, true, lastTarget) as? DetectOutcome.Found)?.target
                        val accept = found != null && (
                            consecutiveLosses > 0 ||
                                TrackingSampler.jumpDistance(found.box, currentBox) <= TrackingSampler.JUMP_REJECT * 1.4f
                            )
                        if (accept && found != null) {
                            val scaleX = (found.box.width / initialW).coerceIn(0.2f, 5f)
                            val scaleY = (found.box.height / initialH).coerceIn(0.2f, 5f)
                            keyframes.add(
                                MotionKeyframe(
                                    timestampUs = currentUs,
                                    centerX = found.box.centerX,
                                    centerY = found.box.centerY,
                                    scaleX = scaleX,
                                    scaleY = scaleY,
                                    rotationDeg = found.rotationDeg,
                                    confidence = found.confidence,
                                    landmarkPoints = found.landmarks
                                )
                            )
                            lastGoodBox = currentBox
                            currentBox = found.box
                            lastTarget = found
                            lastRotation = found.rotationDeg
                            lastLandmarks = found.landmarks
                            lastConfidence = found.confidence
                            consecutiveLosses = 0
                            emitted = true
                            val seedGray = bitmapToGray(detectBmp)
                            val reseeded = planeTrackerFor(seedGray, found.box, settings)
                            if (reseeded != null) {
                                tracker = reseeded
                                seedW = seedGray.width
                                seedH = seedGray.height
                                converter = TrackFrameConverter(
                                    boxCorners(found.box, seedW, seedH),
                                    seedW, seedH,
                                    settings.followPosition, settings.followScale, settings.followRotation
                                )
                                scaleRefX = scaleX
                                scaleRefY = scaleY
                            }
                        }
                    } finally {
                        if (!detectBmp.isRecycled) detectBmp.recycle()
                    }
                }
            }

            if (!emitted && gray != null && tracker != null && gray.width == seedW && gray.height == seedH) {
                val frame = tracker.process(gray)
                if (!frame.lost && frame.confidence >= TrackingSampler.CONFIDENCE_LOST) {
                    val kf = converter.toKeyframe(currentUs, frame, false)
                    val scaleX = (kf.scaleX * scaleRefX).coerceIn(0.2f, 5f)
                    val scaleY = (kf.scaleY * scaleRefY).coerceIn(0.2f, 5f)
                    val mapped = TrackingSampler.boxFromCenter(
                        kf.centerX, kf.centerY,
                        (initialW * scaleX).coerceIn(0.02f, 0.95f),
                        (initialH * scaleY).coerceIn(0.02f, 0.95f)
                    )
                    val jump = TrackingSampler.jumpDistance(mapped, currentBox)
                    if (jump <= TrackingSampler.JUMP_REJECT) {
                        keyframes.add(
                            kf.copy(
                                scaleX = scaleX,
                                scaleY = scaleY,
                                rotationDeg = if (settings.followRotation) kf.rotationDeg else lastRotation,
                                landmarkPoints = lastLandmarks,
                                confidence = frame.confidence
                            )
                        )
                        lastGoodBox = currentBox
                        currentBox = mapped
                        lastConfidence = frame.confidence
                        consecutiveLosses = 0
                        emitted = true
                    }
                }
            }

            if (!emitted) {
                consecutiveLosses++
                if (!settings.lostTargetRecovery && TrackingSampler.isUnrecoverableYet(consecutiveLosses)) {
                    val pLost = (processedTrackFrames.toFloat() / totalTrackFrames.toFloat()).coerceIn(0f, 0.99f)
                    report(pLost, "$label target lost — Lost Target Recovery is off", TrackingEngineState.FAILED, true)
                    return
                }
                if (consecutiveLosses <= TrackingSampler.PREDICT_FRAMES && keyframes.size >= 2) {
                    val predicted = TrackingSampler.predictBox(currentBox, lastGoodBox)
                    keyframes.add(
                        MotionKeyframe(
                            timestampUs = currentUs,
                            centerX = predicted.centerX,
                            centerY = predicted.centerY,
                            scaleX = (predicted.width / initialW).coerceIn(0.2f, 5f),
                            scaleY = (predicted.height / initialH).coerceIn(0.2f, 5f),
                            rotationDeg = lastRotation,
                            confidence = 0.22f,
                            landmarkPoints = lastLandmarks
                        )
                    )
                    currentBox = predicted
                    lastConfidence = 0.22f
                } else if (keyframes.isNotEmpty()) {
                    val held = keyframes.last()
                    keyframes.add(held.copy(timestampUs = currentUs, confidence = 0.12f))
                    lastConfidence = 0.12f
                }
                if (TrackingSampler.isUnrecoverableYet(consecutiveLosses) &&
                    consecutiveLosses == TrackingSampler.RECOVERY_WINDOW_FRAMES
                ) {
                    val p = (processedTrackFrames.toFloat() / totalTrackFrames.toFloat()).coerceIn(0f, 1f)
                    report(p, "${label.replaceFirstChar { it.uppercase() }} target lost — still scanning", TrackingEngineState.LOST, true)
                }
            }

            processedTrackFrames++
            val p = (processedTrackFrames.toFloat() / totalTrackFrames.toFloat()).coerceIn(0f, 1f)
            report(p, "Tracking $label...", state, false)
            frameIndex++
            currentUs += timeStepUs
        }
    }

    private fun planeTrackerFor(
        gray: GrayImage,
        box: NormalizedRect,
        settings: MotionTrackingSettings = MotionTrackingSettings()
    ): PlaneTracker? {
        val (maxFeat, minIn) = planeFeatureBudget(settings)
        val tracker = PlaneTracker(
            gray,
            boxCorners(box, gray.width, gray.height),
            PlaneModel.SIMILARITY,
            maxFeatures = maxFeat,
            minInliers = minIn
        )
        return if (tracker.isReady) tracker else null
    }

    private fun planeFeatureBudget(settings: MotionTrackingSettings): Pair<Int, Int> = when (settings.featureMode) {
        MotionFeatureType.POINT_TRACKING -> 16 to 3
        MotionFeatureType.POSITION_ONLY -> 24 to 4
        MotionFeatureType.MULTI_POINT, MotionFeatureType.MOTION_PATH -> 96 to 6
        MotionFeatureType.PLANAR -> 140 to 8
        else -> 80 to 5
    }

    private fun boxCorners(box: NormalizedRect, w: Int, h: Int): List<Point2> = listOf(
        Point2(box.left * w, box.top * h),
        Point2(box.right * w, box.top * h),
        Point2(box.right * w, box.bottom * h),
        Point2(box.left * w, box.bottom * h)
    )

    private fun detectFace(
        frame: Bitmap,
        detector: com.google.mlkit.vision.face.FaceDetector,
        last: DetectedTarget?,
        hintBox: NormalizedRect?
    ): DetectOutcome {
        val faces = runDetector { detector.process(InputImage.fromBitmap(frame, 0)) }
            ?: return DetectOutcome.DetectorError("ML Kit call failed or timed out")
        if (faces.isEmpty()) return DetectOutcome.NoDetection
        val fw = frame.width.toFloat().coerceAtLeast(1f)
        val fh = frame.height.toFloat().coerceAtLeast(1f)
        fun faceBox(f: Face): NormalizedRect {
            val box = f.boundingBox
            val cx = (box.centerX().toFloat() / fw).coerceIn(0f, 1f)
            val cy = (box.centerY().toFloat() / fh).coerceIn(0f, 1f)
            val fWidth = (box.width().toFloat() / fw).coerceAtLeast(0.01f)
            val fHeight = (box.height().toFloat() / fh).coerceAtLeast(0.01f)
            return TrackingSampler.boxFromCenter(cx, cy, fWidth, fHeight)
        }
        val primary: Face = if (last != null) {
            val byId = last.trackingId?.let { id -> faces.firstOrNull { it.trackingId == id } }
            byId ?: faces.minByOrNull { f ->
                val fb = faceBox(f)
                TrackingSampler.jumpDistance(fb, last.box) + abs(fb.width - last.box.width)
            }!!
        } else if (hintBox != null) {
            val nearest = faces.minByOrNull { TrackingSampler.jumpDistance(faceBox(it), hintBox) }!!
            val nearBox = faceBox(nearest)
            val overlap = TrackingSampler.overlapRatio(nearBox, hintBox)
            if (overlap > 0.05f || TrackingSampler.jumpDistance(nearBox, hintBox) < 0.45f) {
                nearest
            } else {
                faces.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }!!
            }
        } else {
            faces.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }!!
        }
        val box = primary.boundingBox
        val cx = (box.centerX().toFloat() / fw).coerceIn(0f, 1f)
        val cy = (box.centerY().toFloat() / fh).coerceIn(0f, 1f)
        val fWidth = (box.width().toFloat() / fw).coerceAtLeast(0.01f)
        val fHeight = (box.height().toFloat() / fh).coerceAtLeast(0.01f)
        val lms = mutableListOf<Pair<Float, Float>>()
        primary.getLandmark(FaceLandmark.LEFT_EYE)?.position?.let { lms.add(it.x / fw to it.y / fh) }
        primary.getLandmark(FaceLandmark.RIGHT_EYE)?.position?.let { lms.add(it.x / fw to it.y / fh) }
        primary.getLandmark(FaceLandmark.NOSE_BASE)?.position?.let { lms.add(it.x / fw to it.y / fh) }
        primary.getLandmark(FaceLandmark.MOUTH_BOTTOM)?.position?.let { lms.add(it.x / fw to it.y / fh) }
        val trackingId = try {
            val id = primary.trackingId
            if (id != null && id >= 0) id else null
        } catch (_: Throwable) {
            null
        }
        val area = (fWidth * fHeight).coerceIn(0.01f, 0.6f)
        val confidence = (
            0.55f +
                0.30f * (area / 0.25f).coerceIn(0f, 1f) +
                (if (trackingId != null) 0.12f else 0f) +
                (if (lms.size >= 3) 0.08f else 0f)
            ).coerceIn(0.45f, 0.99f)
        return DetectOutcome.Found(
            DetectedTarget(
                box = TrackingSampler.boxFromCenter(cx, cy, fWidth, fHeight),
                rotationDeg = primary.headEulerAngleZ,
                confidence = confidence,
                landmarks = lms,
                trackingId = trackingId
            )
        )
    }

    private fun detectBody(
        frame: Bitmap,
        detector: com.google.mlkit.vision.pose.PoseDetector,
        last: DetectedTarget?,
        hintBox: NormalizedRect?,
        timeoutMs: Long = MLKIT_TIMEOUT_MS
    ): DetectOutcome {
        val pose = runDetector(timeoutMs) { detector.process(InputImage.fromBitmap(frame, 0)) }
            ?: return DetectOutcome.DetectorError("ML Kit call failed or timed out")
        val fw = frame.width.toFloat().coerceAtLeast(1f)
        val fh = frame.height.toFloat().coerceAtLeast(1f)
        val ordered = BODY_LANDMARK_IDS.map { id -> pose.getPoseLandmark(id) }
        val visiblePairs = ordered.map { lm ->
            if (lm != null && lm.inFrameLikelihood > 0.4f) {
                (lm.position.x / fw) to (lm.position.y / fh)
            } else null
        }
        val visibleCount = visiblePairs.count { it != null }
        if (visibleCount < 4) return DetectOutcome.NoDetection

        val leftShoulder = pose.getPoseLandmark(PoseLandmark.LEFT_SHOULDER)
        val rightShoulder = pose.getPoseLandmark(PoseLandmark.RIGHT_SHOULDER)
        val leftHip = pose.getPoseLandmark(PoseLandmark.LEFT_HIP)
        val rightHip = pose.getPoseLandmark(PoseLandmark.RIGHT_HIP)
        var rotDeg = last?.rotationDeg ?: 0f
        var span = last?.box?.width ?: 0.2f
        if (leftShoulder != null && rightShoulder != null) {
            val dx = (rightShoulder.position.x - leftShoulder.position.x) / fw
            val dy = (rightShoulder.position.y - leftShoulder.position.y) / fh
            span = sqrt(dx * dx + dy * dy).coerceAtLeast(0.02f)
            rotDeg = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
        }

        val torsoX = listOfNotNull(
            leftShoulder?.position?.x, rightShoulder?.position?.x,
            leftHip?.position?.x, rightHip?.position?.x
        ).average().toFloat() / fw
        val torsoY = listOfNotNull(
            leftShoulder?.position?.y, rightShoulder?.position?.y,
            leftHip?.position?.y, rightHip?.position?.y
        ).average().toFloat() / fh

        val hint = last?.box ?: hintBox
        val anchorIndex = last?.anchorIndex ?: run {
            if (hint == null) 0
            else {
                var bestIdx = 0
                var bestDist = Float.MAX_VALUE
                visiblePairs.forEachIndexed { i, p ->
                    if (p == null) return@forEachIndexed
                    val d = hypot(p.first - hint.centerX, p.second - hint.centerY)
                    if (d < bestDist) {
                        bestDist = d
                        bestIdx = i
                    }
                }
                if (bestDist < 0.22f) bestIdx else 0
            }
        }
        val anchor = visiblePairs.getOrNull(anchorIndex)
        val cx = when {
            anchor != null -> anchor.first
            hint != null && last != null -> last.box.centerX
            else -> torsoX.takeIf { it.isFinite() } ?: 0.5f
        }
        val cy = when {
            anchor != null -> anchor.second
            hint != null && last != null -> last.box.centerY
            else -> torsoY.takeIf { it.isFinite() } ?: 0.5f
        }
        val half = (span * 1.2f).coerceIn(0.08f, 0.45f)
        val box = TrackingSampler.boxFromCenter(cx, cy, half * 2f, half * 2f)
        if (last != null && TrackingSampler.jumpDistance(box, last.box) > 0.55f && last.confidence > 0.5f) {
            return DetectOutcome.NoDetection
        }
        val rawLandmarks = visiblePairs.map { it ?: (-1f to -1f) }
        val confidence = (visibleCount / BodyPoseLandmarks.COUNT.toFloat()).coerceIn(0.4f, 0.99f)
        return DetectOutcome.Found(
            DetectedTarget(
                box = box,
                rotationDeg = rotDeg,
                confidence = confidence,
                landmarks = rawLandmarks,
                anchorIndex = anchorIndex
            )
        )
    }

    private fun <T> runDetector(
        timeoutMs: Long = MLKIT_TIMEOUT_MS,
        block: () -> com.google.android.gms.tasks.Task<T>
    ): T? {
        return try {
            Tasks.await(block(), timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "Detector inference failed: ${t.message}")
            // The decisive device-diagnosis hook: an R8 registry NPE, a model-load timeout
            // and a genuinely empty frame all used to collapse into "null". Record the real
            // cause so detectLive's caller (and the panel) can surface it verbatim.
            recordLiveFailure("Detector: ${t.javaClass.simpleName}: ${t.message ?: "call failed"}")
            null
        }
    }

    private fun lockObjectBox(
        retriever: MediaMetadataRetriever,
        startUs: Long,
        hint: NormalizedRect,
        onDetectProgress: ((Float) -> Unit)? = null
    ): NormalizedRect {
        val (w, h) = frameSize(retriever, TrackingSampler.DETECT_WIDTH)
        val bmp = extractScaledFrame(retriever, startUs, w, h, closestSync = true) ?: run {
            onDetectProgress?.invoke(1f)
            return hint
        }
        onDetectProgress?.invoke(0.35f)
        return try {
            // The ML Kit object detector only REFINES the lock box; the object engine itself
            // is pure LK/SAD. A detector failure (registry, model, timeout) must degrade to
            // the user's hint box, never kill the whole analyze — the old path let a
            // detectLiveObjects throw bubble into analyzeMotion's catch and turn Start
            // Tracking into "Tracking error" even though tracking needs no ML Kit at all.
            val detections = runCatching { detectLiveObjects(bmp, live = false) }
                .onFailure { recordLiveFailure("Object detector unavailable: ${it.message ?: it.javaClass.simpleName}") }
                .getOrDefault(emptyList())
            onDetectProgress?.invoke(0.85f)
            if (detections.isEmpty()) {
                onDetectProgress?.invoke(1f)
                return hint
            }
            val overlapping = detections.maxByOrNull { TrackingSampler.overlapRatio(it.box, hint) }
            val bestOverlap = overlapping?.let { TrackingSampler.overlapRatio(it.box, hint) } ?: 0f
            val chosen = when {
                overlapping != null && bestOverlap > 0.08f -> overlapping.box
                detections.size == 1 -> detections.first().box
                else -> detections.maxByOrNull { it.box.width * it.box.height }?.box ?: hint
            }
            onDetectProgress?.invoke(1f)
            chosen
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
        }
    }

    private fun detectLiveFaces(frame: Bitmap): List<LiveDetection> {
        val faces = runDetector(LIVE_TIMEOUT_MS) {
            MlKitDetectorPool.faceLiveDetector().process(InputImage.fromBitmap(frame, 0))
        } ?: return emptyList()
        val fw = frame.width.toFloat().coerceAtLeast(1f)
        val fh = frame.height.toFloat().coerceAtLeast(1f)
        return faces.mapIndexed { index, face ->
            val box = face.boundingBox
            val region = TrackingSampler.boxFromCenter(
                (box.centerX().toFloat() / fw).coerceIn(0f, 1f),
                (box.centerY().toFloat() / fh).coerceIn(0f, 1f),
                (box.width().toFloat() / fw).coerceAtLeast(0.04f),
                (box.height().toFloat() / fh).coerceAtLeast(0.04f)
            )
            val lms = mutableListOf<Pair<Float, Float>>()
            face.getLandmark(FaceLandmark.LEFT_EYE)?.position?.let { lms.add(it.x / fw to it.y / fh) }
            face.getLandmark(FaceLandmark.RIGHT_EYE)?.position?.let { lms.add(it.x / fw to it.y / fh) }
            face.getLandmark(FaceLandmark.NOSE_BASE)?.position?.let { lms.add(it.x / fw to it.y / fh) }
            face.getLandmark(FaceLandmark.MOUTH_BOTTOM)?.position?.let { lms.add(it.x / fw to it.y / fh) }
            val trackingId = runCatching { face.trackingId }.getOrNull()?.takeIf { it >= 0 }
            val area = region.width * region.height
            LiveDetection(
                id = trackingId ?: index,
                category = TrackingCategory.FACE,
                box = region,
                label = "Face ${index + 1}",
                confidence = (0.55f + 0.45f * (area / 0.25f).coerceIn(0f, 1f)).coerceIn(0.4f, 0.99f),
                landmarks = lms,
                trackingId = trackingId
            )
        }
    }

    private fun detectLiveBodies(frame: Bitmap, settings: MotionTrackingSettings): List<LiveDetection> {
        val found = (detectBody(
            frame, MlKitDetectorPool.poseLiveDetector(), null, null, LIVE_TIMEOUT_MS
        ) as? DetectOutcome.Found)?.target ?: return emptyList()
        val landmarks = BodyPoseLandmarks.filterLandmarks(found.landmarks, settings.bodyRegion)
        val visible = BodyPoseLandmarks.visibleCount(landmarks)
        if (visible < 4) return emptyList()
        return listOf(
            LiveDetection(
                id = 0,
                category = TrackingCategory.BODY,
                box = found.box,
                label = "${settings.bodyRegion.title} · $visible pts",
                confidence = found.confidence,
                landmarks = landmarks
            )
        )
    }

    private fun detectLiveObjects(frame: Bitmap, live: Boolean = true): List<LiveDetection> {
        val detector = if (live) MlKitDetectorPool.objectLiveDetector() else MlKitDetectorPool.objectDetector()
        val objects = runDetector(if (live) LIVE_TIMEOUT_MS else MLKIT_TIMEOUT_MS) {
            detector.process(InputImage.fromBitmap(frame, 0))
        } ?: return emptyList()
        val fw = frame.width.toFloat().coerceAtLeast(1f)
        val fh = frame.height.toFloat().coerceAtLeast(1f)
        return objects.mapIndexed { index, obj ->
            val box = obj.boundingBox
            val region = TrackingSampler.boxFromCenter(
                (box.centerX().toFloat() / fw).coerceIn(0f, 1f),
                (box.centerY().toFloat() / fh).coerceIn(0f, 1f),
                (box.width().toFloat() / fw).coerceAtLeast(0.04f),
                (box.height().toFloat() / fh).coerceAtLeast(0.04f)
            )
            val top = obj.labels.maxByOrNull { it.confidence }
            val label = top?.text?.takeIf { it.isNotBlank() }?.replaceFirstChar { it.uppercase() }
                ?: "Object ${index + 1}"
            val trackingId = runCatching { obj.trackingId }.getOrNull()?.takeIf { it >= 0 }
            LiveDetection(
                id = trackingId ?: index,
                category = TrackingCategory.OBJECT,
                box = region,
                label = label,
                confidence = (top?.confidence ?: 0.6f).coerceIn(0.2f, 1f),
                trackingId = trackingId
            )
        }
    }

    private fun detectLiveMotionPoints(frame: Bitmap, region: NormalizedRect): List<LiveDetection> {
        val gray = bitmapToGray(frame)
        val corners = boxCorners(region, gray.width, gray.height)
        val points = FeatureDetector.detect(
            gray,
            maxCorners = 48,
            mask = { x, y -> pointInPolygon(x, y, corners) }
        )
        if (points.size < 3) return emptyList()
        val w = gray.width.toFloat().coerceAtLeast(1f)
        val h = gray.height.toFloat().coerceAtLeast(1f)
        val landmarks = points.map { (it.x / w).coerceIn(0f, 1f) to (it.y / h).coerceIn(0f, 1f) }
        return listOf(
            LiveDetection(
                id = 0,
                category = TrackingCategory.MOTION,
                box = region,
                label = "${points.size} feature points",
                confidence = (points.size / 48f).coerceIn(0.25f, 0.99f),
                landmarks = landmarks
            )
        )
    }

    private fun pointInPolygon(x: Float, y: Float, poly: List<Point2>): Boolean {
        if (poly.size < 3) return false
        var inside = false
        var j = poly.lastIndex
        for (i in poly.indices) {
            val pi = poly[i]
            val pj = poly[j]
            val intersect = ((pi.y > y) != (pj.y > y)) &&
                (x < (pj.x - pi.x) * (y - pi.y) / (pj.y - pi.y + 1e-6f) + pi.x)
            if (intersect) inside = !inside
            j = i
        }
        return inside
    }

    private suspend fun trackMotionPointsInternal(
        retriever: MediaMetadataRetriever,
        initialBox: NormalizedRect,
        startUs: Long,
        durationUs: Long,
        settings: MotionTrackingSettings,
        keyframes: MutableList<MotionKeyframe>,
        report: (Float, String, TrackingEngineState, Boolean) -> Unit,
        isPaused: () -> Boolean = { false }
    ) {
        val planar = settings.featureMode == MotionFeatureType.PLANAR
        val effective = when (settings.featureMode) {
            MotionFeatureType.POSITION_ONLY, MotionFeatureType.POINT_TRACKING ->
                settings.copy(followScale = false, followRotation = false)
            else -> settings
        }
        val ok = trackWithPlaneModel(
            retriever, initialBox, startUs, durationUs, effective,
            if (planar) PlaneModel.HOMOGRAPHY else PlaneModel.SIMILARITY,
            planar, keyframes, report,
            if (planar) "planar surface" else "motion points",
            isPaused
        )
        if (!ok && keyframes.isEmpty()) {
            report(0f, "Not enough trackable detail in the selected area", TrackingEngineState.FAILED, true)
        }
    }

    private suspend fun trackWithPlaneModel(
        retriever: MediaMetadataRetriever,
        initialBox: NormalizedRect,
        startUs: Long,
        durationUs: Long,
        settings: MotionTrackingSettings,
        model: PlaneModel,
        emitCornerPin: Boolean,
        keyframes: MutableList<MotionKeyframe>,
        report: (Float, String, TrackingEngineState, Boolean) -> Unit,
        label: String,
        isPaused: () -> Boolean = { false }
    ): Boolean {
        val safeDurationUs = durationUs.coerceAtLeast(1L)
        val timeStepUs = TrackingSampler.trackTimeStepUs(safeDurationUs, settings.accuracyFps, settings.stabilizationFps)
        val endUs = startUs + safeDurationUs
        val totalFrames = (((endUs - startUs) / timeStepUs).coerceAtLeast(1L) + 1L).toInt()

        val (reqW, reqH) = frameSize(retriever, TrackingSampler.FEATURE_WIDTH)
        val ref = frameGray(retriever, startUs, reqW, reqH, closestSync = settings.stabilizationFps == null)
        if (ref == null) {
            report(0f, "Failed to read video frame at start time", TrackingEngineState.FAILED, true)
            return true
        }
        val w = ref.width
        val h = ref.height
        val corners = boxCorners(initialBox, w, h)
        val (maxFeat, minIn) = planeFeatureBudget(settings)
        var tracker = PlaneTracker(ref, corners, model, maxFeatures = maxFeat, minInliers = minIn)
        if (!tracker.isReady) return false

        var converter = TrackFrameConverter(
            corners, w, h, settings.followPosition, settings.followScale, settings.followRotation
        )
        keyframes.add(
            converter.toKeyframe(
                startUs,
                PlaneTrackFrame(Homography.identity(), 1f, tracker.initialFeatureCount, false),
                emitCornerPin
            )
        )
        var processedFrames = 1
        report(
            (processedFrames.toFloat() / totalFrames.toFloat()).coerceIn(0f, 1f),
            "${label.replaceFirstChar { it.uppercase() }} locked. Tracking...",
            TrackingEngineState.TRACKING,
            true
        )

        var currentUs = startUs + timeStepUs
        var consecutiveLosses = 0
        var lastGood: MotionKeyframe? = keyframes.lastOrNull()
        var beforeGood: MotionKeyframe? = null
        while (currentUs <= endUs && coroutineContext.isActive) {
            coroutineContext.ensureActive()
            awaitResume(
                isPaused,
                (processedFrames.toFloat() / totalFrames.toFloat()).coerceIn(0f, 1f),
                label,
                report
            )
            val gray = frameGray(retriever, currentUs, w, h, closestSync = false)
            if (gray != null && gray.width == w && gray.height == h) {
                val frame = tracker.process(gray)
                if (frame.lost || frame.confidence < TrackingSampler.CONFIDENCE_LOST) {
                    consecutiveLosses++
                    if (!settings.lostTargetRecovery && TrackingSampler.isUnrecoverableYet(consecutiveLosses)) {
                        val pLost = (processedFrames.toFloat() / totalFrames.toFloat()).coerceIn(0f, 0.99f)
                        report(pLost, "$label lost — Lost Target Recovery is off", TrackingEngineState.FAILED, true)
                        return true
                    }
                    if (consecutiveLosses <= TrackingSampler.PREDICT_FRAMES && lastGood != null && beforeGood != null) {
                        val predicted = TrackingSampler.predictBox(
                            TrackingSampler.boxFromCenter(lastGood.centerX, lastGood.centerY, initialBox.width * lastGood.scaleX, initialBox.height * lastGood.scaleY),
                            TrackingSampler.boxFromCenter(beforeGood.centerX, beforeGood.centerY, initialBox.width * beforeGood.scaleX, initialBox.height * beforeGood.scaleY)
                        )
                        keyframes.add(
                            lastGood.copy(
                                timestampUs = currentUs,
                                centerX = predicted.centerX,
                                centerY = predicted.centerY,
                                confidence = 0.22f,
                                bandMotion = emptyList()
                            )
                        )
                    } else if (lastGood != null) {
                        keyframes.add(lastGood.copy(timestampUs = currentUs, confidence = 0.12f, bandMotion = emptyList()))
                    }
                    if (TrackingSampler.isUnrecoverableYet(consecutiveLosses) &&
                        consecutiveLosses == TrackingSampler.RECOVERY_WINDOW_FRAMES
                    ) {
                        val p = (processedFrames.toFloat() / totalFrames.toFloat()).coerceIn(0f, 1f)
                        report(p, "Tracking lost ($label) — still scanning", TrackingEngineState.LOST, true)
                    }
                    val seedBox = lastGood?.let {
                        TrackingSampler.boxFromCenter(it.centerX, it.centerY, initialBox.width * it.scaleX, initialBox.height * it.scaleY)
                    } ?: initialBox
                    if (TrackingSampler.shouldRedetect(0, consecutiveLosses, 0.1f) && gray != null) {
                        val reseeded = PlaneTracker(
                            gray, boxCorners(seedBox, w, h), model,
                            maxFeatures = maxFeat, minInliers = minIn
                        )
                        if (reseeded.isReady) {
                            tracker = reseeded
                            converter = TrackFrameConverter(
                                boxCorners(seedBox, w, h), w, h,
                                settings.followPosition, settings.followScale, settings.followRotation
                            )
                        }
                    }
                } else {
                    consecutiveLosses = 0
                    val kf = converter.toKeyframe(currentUs, frame, emitCornerPin)
                    keyframes.add(kf)
                    beforeGood = lastGood
                    lastGood = kf
                }
            }
            processedFrames++
            val p = (processedFrames.toFloat() / totalFrames.toFloat()).coerceIn(0f, 1f)
            val state = when {
                TrackingSampler.isUnrecoverableYet(consecutiveLosses) -> TrackingEngineState.LOST
                TrackingSampler.isRecovering(consecutiveLosses) -> TrackingEngineState.RECOVERING
                else -> TrackingEngineState.TRACKING
            }
            report(p, "Tracking $label...", state, false)
            currentUs += timeStepUs
        }
        return true
    }

    private fun frameSize(retriever: MediaMetadataRetriever, targetWidth: Int): Pair<Int, Int> {
        val vw = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
        val vh = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
        val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        val dw = if (rot == 90 || rot == 270) vh else vw
        val dh = if (rot == 90 || rot == 270) vw else vh
        if (dw <= 0 || dh <= 0) return Pair(targetWidth, targetWidth * 16 / 9)
        return Pair(targetWidth, (targetWidth * dh.toFloat() / dw.toFloat()).toInt().coerceAtLeast(32))
    }

    private fun frameGray(
        retriever: MediaMetadataRetriever,
        timeUs: Long,
        w: Int,
        h: Int,
        closestSync: Boolean
    ): GrayImage? {
        val bmp = extractScaledFrame(retriever, timeUs, w, h, closestSync) ?: return null
        return try {
            bitmapToGray(bmp)
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
        }
    }

    private fun bitmapToGray(bmp: Bitmap): GrayImage {
        val bw = bmp.width
        val bh = bmp.height
        val n = bw * bh
        if (argbScratch.size < n) argbScratch = IntArray(n)
        bmp.getPixels(argbScratch, 0, bw, 0, 0, bw, bh)
        return GrayImage.fromArgb(argbScratch, bw, bh)
    }

    /**
     * @param closestSync true for detector lock frames (keyframe-aligned, faster decode).
     *                    false (OPTION_CLOSEST) for tracking frames so timestamps stay accurate.
     */
    private fun extractScaledFrame(
        retriever: MediaMetadataRetriever,
        timeUs: Long,
        targetWidth: Int,
        targetHeight: Int = -1,
        closestSync: Boolean = false
    ): Bitmap? {
        val effectiveHeight = if (targetHeight > 0) targetHeight else (targetWidth * 16 / 9)
        val option = if (closestSync) MediaMetadataRetriever.OPTION_CLOSEST_SYNC else MediaMetadataRetriever.OPTION_CLOSEST
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                try {
                    retriever.getScaledFrameAtTime(timeUs, option, targetWidth, effectiveHeight)
                } catch (_: Throwable) {
                    fallbackScaledFrame(retriever, timeUs, targetWidth, option)
                }
            } else {
                fallbackScaledFrame(retriever, timeUs, targetWidth, option)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Frame extraction error at ${timeUs}us: ${t.message}")
            null
        }
    }

    private fun fallbackScaledFrame(
        retriever: MediaMetadataRetriever,
        timeUs: Long,
        targetWidth: Int,
        option: Int
    ): Bitmap? {
        val original = retriever.getFrameAtTime(timeUs, option) ?: return null
        val aspect = (original.height.toFloat() / original.width.toFloat().coerceAtLeast(1f)).coerceIn(0.1f, 10f)
        val targetHeight = (targetWidth * aspect).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(original, targetWidth, targetHeight, false)
        if (original != scaled && !original.isRecycled) original.recycle()
        return scaled
    }

    private fun setDataSourceSafe(retriever: MediaMetadataRetriever, context: Context?, videoUri: String) {
        val uri = Uri.parse(videoUri)
        if (context != null && (uri.scheme == "content" || uri.scheme == "android.resource")) {
            retriever.setDataSource(context, uri)
        } else {
            val file = File(videoUri)
            if (file.exists()) {
                retriever.setDataSource(videoUri)
            } else if (context != null) {
                retriever.setDataSource(context, uri)
            } else {
                retriever.setDataSource(videoUri)
            }
        }
    }

    private fun hypot(a: Float, b: Float): Float = sqrt(a * a + b * b)

    private fun matchTemplateSAD(
        refFrame: Bitmap,
        currFrame: Bitmap,
        lastBox: NormalizedRect,
        searchFactor: Float
    ): Pair<NormalizedRect, Float> {
        val w = refFrame.width
        val h = refFrame.height

        val patchLeft = (lastBox.left * w).toInt().coerceIn(0, (w - 4).coerceAtLeast(0))
        val patchTop = (lastBox.top * h).toInt().coerceIn(0, (h - 4).coerceAtLeast(0))
        val patchRight = (lastBox.right * w).toInt().coerceIn(patchLeft + 4, w)
        val patchBottom = (lastBox.bottom * h).toInt().coerceIn(patchTop + 4, h)

        val patchW = patchRight - patchLeft
        val patchH = patchBottom - patchTop

        val searchRadiusX = (patchW * searchFactor).toInt().coerceAtLeast(8)
        val searchRadiusY = (patchH * searchFactor).toInt().coerceAtLeast(8)

        val searchMinX = max(0, patchLeft - searchRadiusX)
        val searchMaxX = min(w - patchW, patchLeft + searchRadiusX)
        val searchMinY = max(0, patchTop - searchRadiusY)
        val searchMaxY = min(h - patchH, patchTop + searchRadiusY)

        val patchPixels = IntArray(patchW * patchH)
        refFrame.getPixels(patchPixels, 0, patchW, patchLeft, patchTop, patchW, patchH)

        var bestDiff = Long.MAX_VALUE
        var bestX = patchLeft
        var bestY = patchTop

        val step = 2
        val candidatePixels = IntArray(patchW * patchH)

        for (y in searchMinY until searchMaxY step step) {
            for (x in searchMinX until searchMaxX step step) {
                currFrame.getPixels(candidatePixels, 0, patchW, x, y, patchW, patchH)
                var currentDiff = 0L

                for (i in patchPixels.indices step 4) {
                    val p1 = patchPixels[i]
                    val p2 = candidatePixels[i]
                    val rDiff = abs(((p1 shr 16) and 0xFF) - ((p2 shr 16) and 0xFF))
                    val gDiff = abs(((p1 shr 8) and 0xFF) - ((p2 shr 8) and 0xFF))
                    val bDiff = abs((p1 and 0xFF) - (p2 and 0xFF))
                    currentDiff += (rDiff + gDiff + bDiff)
                    if (currentDiff > bestDiff) break
                }

                if (currentDiff < bestDiff) {
                    bestDiff = currentDiff
                    bestX = x
                    bestY = y
                }
            }
        }

        val totalPixelsSampled = (patchW * patchH) / 4
        val maxPossibleDiff = (totalPixelsSampled * 255 * 3).coerceAtLeast(1)
        val confidence = (1.0f - (bestDiff.toFloat() / maxPossibleDiff.toFloat())).coerceIn(0.1f, 1.0f)

        val matchedRect = NormalizedRect(
            left = bestX.toFloat() / w.toFloat(),
            top = bestY.toFloat() / h.toFloat(),
            right = (bestX + patchW).toFloat() / w.toFloat(),
            bottom = (bestY + patchH).toFloat() / h.toFloat()
        )
        return Pair(matchedRect, confidence)
    }

    fun smoothKeyframes(raw: List<MotionKeyframe>, smoothing: Float): List<MotionKeyframe> =
        TrackSmoother.smooth(raw, smoothing)
}
