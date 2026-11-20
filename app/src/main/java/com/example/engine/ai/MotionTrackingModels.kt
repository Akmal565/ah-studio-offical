package com.example.engine.ai

import android.graphics.RectF

data class NormalizedRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f
    val width: Float get() = (right - left).coerceAtLeast(0.01f)
    val height: Float get() = (bottom - top).coerceAtLeast(0.01f)

    fun toRectF(viewWidth: Float, viewHeight: Float): RectF {
        return RectF(
            left * viewWidth,
            top * viewHeight,
            right * viewWidth,
            bottom * viewHeight
        )
    }

    fun clamped(): NormalizedRect {
        val l = left.coerceIn(0f, 0.95f)
        val t = top.coerceIn(0f, 0.95f)
        val r = right.coerceIn(l + 0.02f, 1f)
        val b = bottom.coerceIn(t + 0.02f, 1f)
        return NormalizedRect(l, t, r, b)
    }

    companion object {
        val DEFAULT_CENTER = NormalizedRect(0.35f, 0.35f, 0.65f, 0.65f)
        val SMALL_CENTER = NormalizedRect(0.42f, 0.42f, 0.58f, 0.58f)
        val LARGE_CENTER = NormalizedRect(0.25f, 0.25f, 0.75f, 0.75f)
    }
}

data class MotionKeyframe(
    val timestampUs: Long,
    val centerX: Float,
    val centerY: Float,
    val scaleX: Float = 1.0f,
    val scaleY: Float = 1.0f,
    val rotationDeg: Float = 0.0f,
    val confidence: Float = 1.0f,
    val landmarkPoints: List<Pair<Float, Float>> = emptyList(),
    /** Planar-track corner pin (normalised TL, TR, BR, BL). Empty when not a planar track. */
    val cornerPin: List<Pair<Float, Float>> = emptyList(),
    /**
     * Rolling-shutter measurement: how far the picture content moved from the previous frame to this one,
     * measured separately in horizontal row bands (top -> bottom). Flat [dx0, dy0, dx1, dy1, ...] in NDC
     * (x right, y up). Because every band is read out at a different moment, the bands together sample the
     * camera path several times per frame, which is what makes fast vibration (jelly) measurable.
     * Empty when not measured.
     */
    val bandMotion: List<Float> = emptyList()
)

data class TrackingResult(
    val targetId: String,
    val clipId: String,
    val startTimestampUs: Long,
    val endTimestampUs: Long,
    val keyframes: List<MotionKeyframe>,
    val targetCategory: TrackingCategory = TrackingCategory.OBJECT
) {
    val isEmpty: Boolean get() = keyframes.isEmpty()
    val averageConfidence: Float
        get() = if (keyframes.isEmpty()) 0f else keyframes.map { it.confidence }.average().toFloat()
}

enum class TrackingCategory(val title: String, val iconEmoji: String) {
    OBJECT("Object", "🎯"),
    FACE("Face", "👤"),
    BODY("Body", "🧍"),
    MOTION("Motion", "📌"),
    ATTACH("Attach", "✨"),
    CONTROLS("Controls", "🛠️")
}

enum class FaceTrackingFeature(val title: String) {
    FACE_TRACK("Face Track"),
    FACE_POSITION("Face Position"),
    FACE_SCALE("Face Scale"),
    FACE_ROTATION("Face Rotation"),
    LANDMARKS("Face Landmarks"),
    FACE_BLUR("Face Blur"),
    FACE_MOSAIC("Face Mosaic"),
    FACE_STICKER("Face Sticker")
}

enum class BodyTrackingFeature(val title: String) {
    FULL_BODY("Full Body"),
    POSE_TRACKING("Pose Tracking"),
    UPPER_BODY("Upper Body"),
    ARMS("Arms & Hands"),
    LEGS("Legs & Feet"),
    BODY_BLUR("Body Blur")
}

enum class MotionFeatureType(val title: String) {
    POINT_TRACKING("Point Tracking"),
    MULTI_POINT("Multi-Point"),
    PLANAR("Planar Tracking"),
    POSITION_ONLY("Position Only"),
    ROTATION_SCALE("Rotation & Scale"),
    MOTION_PATH("Motion Path")
}

enum class AttachmentTarget(val title: String, val description: String) {
    TEXT("Text Layer", "Attach active or new text layer to tracked motion"),
    STICKER("Sticker", "Attach sticker or emoji to follow tracked motion"),
    OVERLAY("Overlay / PIP", "Attach video/photo overlay to tracked target"),
    EFFECT_BLUR("Blur Effect", "Attach dynamic blur box to tracked area"),
    EFFECT_MOSAIC("Mosaic Effect", "Attach pixelated mosaic to tracked area"),
    MASK("Clip Mask", "Anchor clip shape mask to tracked motion"),
    EFFECT("Effect", "Attach the selected effect, or a blur, to the tracked target"),
    TRANSFORM("Transform", "Drive the selected clip's position, scale and rotation")
}

enum class TrackingEngineState {
    IDLE,
    DETECTING,
    TRACKING,
    REDETECTING,
    RECOVERING,
    LOST,
    COMPLETED,
    CANCELLED,
    FAILED
}

enum class TrackRange(val title: String) {
    FORWARD("Forward"),
    BACKWARD("Backward"),
    FULL("Full clip")
}

data class LiveDetection(
    val id: Int,
    val category: TrackingCategory,
    val box: NormalizedRect,
    val label: String,
    val confidence: Float,
    val landmarks: List<Pair<Float, Float>> = emptyList(),
    val trackingId: Int? = null
)

data class TrackingSession(
    val sessionId: String,
    val targetCategory: TrackingCategory,
    val targetId: String,
    val startTimestampUs: Long,
    val endTimestampUs: Long,
    val currentTimeUs: Long,
    val confidence: Float,
    val boundingBox: NormalizedRect,
    val centerX: Float,
    val centerY: Float,
    val width: Float,
    val height: Float,
    val rotation: Float,
    val scale: Float,
    val landmarks: List<Pair<Float, Float>> = emptyList(),
    val state: TrackingEngineState = TrackingEngineState.IDLE,
    val keyframes: List<MotionKeyframe> = emptyList()
)

/**
 * Tracking accuracy preset. FAST samples fewer frames (faster analyze, still fully
 * tracked); ACCURATE samples more frames for tighter paths on fast motion. Both feed
 * the real engine through [MotionTrackingSettings.accuracyFps].
 */
enum class TrackingAccuracyMode(val title: String, val fps: Int) {
    FAST("Fast", 12),
    ACCURATE("Accurate", 24)
}

data class MotionTrackingSettings(
    val searchWindowFactor: Float = 2.0f,
    val accuracyFps: Int = TrackingAccuracyMode.ACCURATE.fps,
    /** Which preset the settings sheet shows; kept in sync with [accuracyFps]. */
    val accuracyMode: TrackingAccuracyMode = TrackingAccuracyMode.ACCURATE,
    val smoothingFactor: Float = 0.35f,
    /** When false the engine stops as soon as the target is unrecoverable instead of
     *  scanning the rest of the clip (Lost Target Recovery off = fail fast). */
    val lostTargetRecovery: Boolean = true,
    /** When true a completed track is also baked as position/scale/rotation keyframes onto
     *  the overlay layers BOUND to that track (sticker / text / image overlay) so the path is
     *  visible/editable in the keyframe system. The video clip itself is never touched — its
     *  transform must stay independent of tracking (only the explicit Layer attach may bind it). */
    val saveKeyframesToTimeline: Boolean = true,
    val followPosition: Boolean = true,
    val followScale: Boolean = true,
    val followRotation: Boolean = true,
    val offsetX: Float = 0f,
    val offsetY: Float = 0f,
    val trackForward: Boolean = true,
    val trackBackward: Boolean = false,
    val featureMode: MotionFeatureType = MotionFeatureType.ROTATION_SCALE,
    val bodyRegion: BodyTrackingFeature = BodyTrackingFeature.FULL_BODY,
    val clipSourceStartUs: Long = 0L,
    /** Planar stabilizer only: sample at the nominal source cadence instead of the adaptive tracking budget. */
    val stabilizationFps: Float? = null
)

data class MotionTrackingUiState(
    val isTracking: Boolean = false,
    /** True while the tracking job is suspended by the user (Pause control). */
    val isPaused: Boolean = false,
    val engineState: TrackingEngineState = TrackingEngineState.IDLE,
    val progress: Float = 0f,
    val statusMessage: String = "",
    val activeCategory: TrackingCategory = TrackingCategory.OBJECT,
    val activeResult: TrackingResult? = null,
    val activeSession: TrackingSession? = null,
    val targetRegion: NormalizedRect = NormalizedRect.DEFAULT_CENTER,
    val isRegionSelectorActive: Boolean = true,
    val showMotionPath: Boolean = true,
    val selectedAttachment: AttachmentTarget = AttachmentTarget.TEXT,
    val settings: MotionTrackingSettings = MotionTrackingSettings(),
    val errorMessage: String? = null,
    val detectedFaceCount: Int = 0,
    val detectedBodyCount: Int = 0,
    val detectedPointsCount: Int = 0,
    val liveDetections: List<LiveDetection> = emptyList(),
    val selectedLiveId: Int? = null,
    /** Real engine reason the last live pass produced nothing ("" when healthy). */
    val liveFailureMessage: String = "",
    val lockWidth: Float = 0.30f,
    val lockHeight: Float = 0.30f,
    /**
     * Completed tracks kept aside so several targets can be tracked in one session.
     * Each entry is a full [TrackingResult]; tapping one in the settings sheet makes it
     * the active track (re-persisted to the clip) so its layers keep following it.
     */
    val targets: List<TrackingResult> = emptyList(),
    /** Lineage id of the ACTIVE track. Re-tracking reuses it so bound layers refresh;
     *  a fresh Start clears it and the completed track gets a new id. */
    val activeTargetId: String? = null,
    /** Session-scoped undo/redo availability for tracking edits (track/correct/delete/smooth). */
    val canUndoTracking: Boolean = false,
    val canRedoTracking: Boolean = false,
    /** When set, Overlay opens the gallery picker and Sticker opens the sticker library. */
    val pendingAttachment: AttachmentTarget? = null,
    /** How many bound overlay layers received the tracked path as keyframes after the last
     *  completed analyze with [MotionTrackingSettings.saveKeyframesToTimeline] on. 0 = none. */
    val keyframesSavedToLayers: Int = 0
) {
    val hasPreviewTrack: Boolean
        get() = (activeResult != null && !activeResult.isEmpty) || liveDetections.isNotEmpty()

    val canAttachLayer: Boolean
        get() = (activeResult != null && !activeResult.isEmpty) || liveDetections.isNotEmpty()

    /**
     * Diagnostic trails, boxes, and markers. Closing the panel hides them without
     * clearing [activeResult] so tracked overlays keep following the saved path.
     */
    fun shouldShowDiagnostics(panelOpen: Boolean): Boolean = panelOpen
}
