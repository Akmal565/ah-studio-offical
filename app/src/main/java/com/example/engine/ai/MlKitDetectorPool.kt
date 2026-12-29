package com.example.engine.ai

import android.graphics.Bitmap
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.objects.ObjectDetection
import com.google.mlkit.vision.objects.ObjectDetector
import com.google.mlkit.vision.objects.defaults.ObjectDetectorOptions
import com.google.mlkit.vision.pose.PoseDetection
import com.google.mlkit.vision.pose.PoseDetector
import com.google.mlkit.vision.pose.accurate.AccuratePoseDetectorOptions
import com.google.mlkit.vision.pose.defaults.PoseDetectorOptions
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.TimeUnit

object MlKitDetectorPool {

    private val lock = Any()

    /**
     * Runs the documented manual ML Kit component-registry repair before any getClient() call
     * (see [MlKitBootstrap] for the bare-NullPointerException root cause). Idempotent; the
     * returned verdict is logged by the caller only when construction actually failed.
     */
    private fun ensureMlKitInitialized() {
        com.example.engine.ai.MlKitBootstrap.ensureInitialized()
    }

    /**
     * Serializes the one-time model warm-up against every detector call. ML Kit detector
     * instances throw when process() is invoked while an earlier inference is still in
     * flight on the SAME instance — so a warm-up pass running concurrently with the live
     * loop or the analyze lock scan silently poisoned every detection (the device bug:
     * "no face detected / no object detected" from the moment the panel opened). Every
     * engine entry point now waits on [awaitWarmUp] before its first detector call, and
     * warm-up itself runs families scoped to what the user actually selected.
     */
    private val warmMutex = Mutex()

    @Volatile private var warmedFace = false
    @Volatile private var warmedBody = false
    @Volatile private var warmedObjects = false

    @Volatile private var faceLock: FaceDetector? = null
    @Volatile private var faceLandmarks: FaceDetector? = null
    @Volatile private var faceLive: FaceDetector? = null
    @Volatile private var poseAccurate: PoseDetector? = null
    @Volatile private var poseLive: PoseDetector? = null
    @Volatile private var objectSingle: ObjectDetector? = null
    @Volatile private var objectLive: ObjectDetector? = null

    fun faceLockDetector(): FaceDetector = synchronized(lock) {
        ensureMlKitInitialized()
        faceLock ?: FaceDetection.getClient(
            FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_NONE)
                .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_NONE)
                .setMinFaceSize(0.05f)
                .enableTracking()
                .build()
        ).also { faceLock = it }
    }

    fun faceLandmarkDetector(): FaceDetector = synchronized(lock) {
        ensureMlKitInitialized()
        faceLandmarks ?: FaceDetection.getClient(
            FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
                .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_NONE)
                .setMinFaceSize(0.05f)
                .enableTracking()
                .build()
        ).also { faceLandmarks = it }
    }

    fun faceLiveDetector(): FaceDetector = synchronized(lock) {
        ensureMlKitInitialized()
        faceLive ?: FaceDetection.getClient(
            FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
                .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_NONE)
                .setMinFaceSize(0.05f)
                .enableTracking()
                .build()
        ).also { faceLive = it }
    }

    fun poseDetector(): PoseDetector = synchronized(lock) {
        ensureMlKitInitialized()
        poseAccurate ?: PoseDetection.getClient(
            AccuratePoseDetectorOptions.Builder()
                .setDetectorMode(AccuratePoseDetectorOptions.SINGLE_IMAGE_MODE)
                .build()
        ).also { poseAccurate = it }
    }

    fun poseLiveDetector(): PoseDetector = synchronized(lock) {
        ensureMlKitInitialized()
        poseLive ?: PoseDetection.getClient(
            PoseDetectorOptions.Builder()
                .setDetectorMode(PoseDetectorOptions.STREAM_MODE)
                .build()
        ).also { poseLive = it }
    }

    fun objectDetector(): ObjectDetector = synchronized(lock) {
        ensureMlKitInitialized()
        objectSingle ?: ObjectDetection.getClient(
            ObjectDetectorOptions.Builder()
                .setDetectorMode(ObjectDetectorOptions.SINGLE_IMAGE_MODE)
                .enableMultipleObjects()
                .enableClassification()
                .build()
        ).also { objectSingle = it }
    }

    fun objectLiveDetector(): ObjectDetector = synchronized(lock) {
        ensureMlKitInitialized()
        objectLive ?: ObjectDetection.getClient(
            ObjectDetectorOptions.Builder()
                .setDetectorMode(ObjectDetectorOptions.STREAM_MODE)
                .enableMultipleObjects()
                .enableClassification()
                .build()
        ).also { objectLive = it }
    }

    private const val WARM_UP_TIMEOUT_SECONDS = 8L

    /**
     * Loads on-device models so the first real detection does not hit the await timeout.
     * Scoped to the requested families (already-warmed families are skipped) and held
     * under [warmMutex]; concurrent warm-up requests queue and then no-op.
     */
    suspend fun warmUp(face: Boolean, body: Boolean, objects: Boolean = false) {
        if (warmedFace && warmedBody && warmedObjects) return
        warmMutex.withLock {
            val bmp = Bitmap.createBitmap(160, 160, Bitmap.Config.ARGB_8888)
            try {
                val img = InputImage.fromBitmap(bmp, 0)
                if (face && !warmedFace) {
                    runCatching { Tasks.await(faceLockDetector().process(img), WARM_UP_TIMEOUT_SECONDS, TimeUnit.SECONDS) }
                    runCatching { Tasks.await(faceLiveDetector().process(img), WARM_UP_TIMEOUT_SECONDS, TimeUnit.SECONDS) }
                    warmedFace = true
                }
                if (body && !warmedBody) {
                    runCatching { Tasks.await(poseLiveDetector().process(img), WARM_UP_TIMEOUT_SECONDS, TimeUnit.SECONDS) }
                    runCatching { Tasks.await(poseDetector().process(img), WARM_UP_TIMEOUT_SECONDS, TimeUnit.SECONDS) }
                    warmedBody = true
                }
                if (objects && !warmedObjects) {
                    runCatching { Tasks.await(objectLiveDetector().process(img), WARM_UP_TIMEOUT_SECONDS, TimeUnit.SECONDS) }
                    runCatching { Tasks.await(objectDetector().process(img), WARM_UP_TIMEOUT_SECONDS, TimeUnit.SECONDS) }
                    warmedObjects = true
                }
            } finally {
                bmp.recycle()
            }
        }
    }

    /**
     * Gate for every detector entry point (live loop, analyze lock scans, smart analysis):
     * while a warm-up pass is in flight, WAIT for it instead of racing the same detector
     * instances. Once warm-up completed (or was never started) this is a no-op fast path.
     */
    suspend fun awaitWarmUp() {
        if (warmedFace && warmedBody && warmedObjects) return
        warmMutex.withLock { /* warm-up finished releasing the lock; detectors are usable */ }
    }
}
