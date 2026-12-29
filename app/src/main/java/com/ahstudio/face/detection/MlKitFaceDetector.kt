package com.ahstudio.face.detection

import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import com.ahstudio.face.core.FaceLandmarkType
import com.ahstudio.face.core.FaceTrackingConfig
import com.ahstudio.face.core.Vec2
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await

/** The ONLY file allowed to import ML Kit types. */
class MlKitFaceDetector(private val cfg: FaceTrackingConfig) : FaceDetector {

    private val options = FaceDetectorOptions.Builder()
        .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
        .setLandmarkMode(if (cfg.useLandmarks) FaceDetectorOptions.LANDMARK_MODE_ALL else FaceDetectorOptions.LANDMARK_MODE_NONE)
        .setContourMode(if (cfg.useContours) FaceDetectorOptions.CONTOUR_MODE_ALL else FaceDetectorOptions.CONTOUR_MODE_NONE)
        .setClassificationMode(if (cfg.useClassification) FaceDetectorOptions.CLASSIFICATION_MODE_ALL else FaceDetectorOptions.CLASSIFICATION_MODE_NONE)
        .setMinFaceSize(cfg.minFaceFraction)
        .apply {
            if (cfg.mlKitTracking) enableTracking()
        }
        .build()

    private val client by lazy { FaceDetection.getClient(options) }

    /**
     * ONE inference at a time per client instance (16-agent audit fix): ML Kit detector
     * instances throw when `process()` is invoked while an earlier inference is still in flight
     * on the SAME instance — the pool documents that contract, but `FaceTrackingEngine`'s 4
     * parallel detect workers all called this one client concurrently, producing intermittent
     * empty detections (filter flicker, "no face" bursts). Serializing here fixes the race at
     * the root without reworking every caller.
     */
    private val inferenceMutex = kotlinx.coroutines.sync.Mutex()

    /** Failure telemetry: a persistent detector failure must not be indistinguishable from "no face".
     *  Atomic because detect() callers may still be on different threads (serialized per inference). */
    private val consecutiveFailures = java.util.concurrent.atomic.AtomicLong()

    override suspend fun detect(frame: DetectionFrame, maxFaces: Int): List<RawFaceDetection> {
        val image = when (frame) {
            is DetectionFrame.BitmapFrame -> InputImage.fromBitmap(frame.bitmap, 0)
            is DetectionFrame.YuvImageFrame -> InputImage.fromMediaImage(frame.image, frame.rotationDegrees)
        }
        return try {
            val faces = inferenceMutex.withLock {
                client.process(image).await()
            }.take(maxFaces).map { f ->
                val r = f.boundingBox
                RawFaceDetection(
                    boundsPx = BoundsPx(r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.bottom.toFloat()),
                    eulerX = f.headEulerAngleX,
                    eulerY = f.headEulerAngleY,
                    eulerZ = f.headEulerAngleZ,
                    landmarksPx = f.allLandmarks.mapNotNull { lm ->
                        mlType(lm.landmarkType)?.let { t ->
                            t to Vec2(lm.position.x.toFloat(), lm.position.y.toFloat())
                        }
                    }.toMap(),
                    smiling = f.smilingProbability?.takeUnless { p -> p.isNaN() },
                    leftEyeOpen = f.leftEyeOpenProbability?.takeUnless { p -> p.isNaN() },
                    rightEyeOpen = f.rightEyeOpenProbability?.takeUnless { p -> p.isNaN() },
                    trackingId = if (cfg.mlKitTracking) f.trackingId else null,
                )
            }
            consecutiveFailures.set(0)
            faces
        } catch (t: Throwable) {
            val failures = consecutiveFailures.incrementAndGet()
            // Log the first failure of a burst and then every 30th, so a persistently broken
            // detector (model not downloaded yet, decode error) shows up in logcat without spam.
            if (failures == 1L || failures % 30L == 0L) {
                android.util.Log.w(
                    TAG,
                    "Face detection failed (x$failures): " +
                        "${t.javaClass.simpleName}: ${t.message ?: "unknown error"}"
                )
            }
            emptyList()
        }
    }

    override fun close() {
        runCatching { client.close() }
    }

    private fun mlType(t: Int): FaceLandmarkType? = when (t) {
        FaceLandmark.LEFT_EYE -> FaceLandmarkType.LEFT_EYE
        FaceLandmark.RIGHT_EYE -> FaceLandmarkType.RIGHT_EYE
        FaceLandmark.NOSE_BASE -> FaceLandmarkType.NOSE_BASE
        FaceLandmark.MOUTH_LEFT -> FaceLandmarkType.MOUTH_LEFT
        FaceLandmark.MOUTH_BOTTOM -> FaceLandmarkType.MOUTH_BOTTOM
        FaceLandmark.MOUTH_RIGHT -> FaceLandmarkType.MOUTH_RIGHT
        FaceLandmark.LEFT_CHEEK -> FaceLandmarkType.LEFT_CHEEK
        FaceLandmark.RIGHT_CHEEK -> FaceLandmarkType.RIGHT_CHEEK
        FaceLandmark.LEFT_EAR -> FaceLandmarkType.LEFT_EAR_TIP
        FaceLandmark.RIGHT_EAR -> FaceLandmarkType.RIGHT_EAR_TIP
        else -> null
    }

    private companion object {
        const val TAG = "MlKitFaceDetector"
    }
}
