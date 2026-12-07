package com.ahstudio.face.overlay

/** AR face filter attached to one clip; rendered by the GL compositor in preview and export alike. */
data class ArOverlayParams(
    val filterId: String,
    val scale: Float = 1f,
    val offsetY: Float = 0f,
    val opacity: Float = 1f,
    val offsetX: Float = 0f,
    val rotationDeg: Float = 0f,
)

/**
 * Compact text form stored on the clip so the filter saves, loads, undoes and exports with the timeline.
 *
 * Wire format: `filterId|scale|offsetY|opacity[|offsetX|rotationDeg]`.
 * The first four fields keep their original positions, so older saved projects decode with
 * `offsetX = 0` / `rotationDeg = 0`, and older app builds reading a 6-field string still read the
 * first four fields. Neutral X/rotation encode to the exact legacy 4-field string so existing
 * projects do not churn on re-save.
 */
object ArOverlayCodec {
    fun encode(p: ArOverlayParams?): String? {
        if (p == null || p.filterId.isBlank()) return null
        val base = "${p.filterId}|${p.scale}|${p.offsetY}|${p.opacity}"
        return if (p.offsetX == 0f && p.rotationDeg == 0f) base else "$base|${p.offsetX}|${p.rotationDeg}"
    }

    fun decode(s: String?): ArOverlayParams? {
        if (s.isNullOrBlank()) return null
        val v = s.split('|')
        val id = v.getOrNull(0)?.takeIf { it.isNotBlank() } ?: return null
        return ArOverlayParams(
            filterId = id,
            scale = v.getOrNull(1)?.toFloatOrNull()?.coerceIn(0.2f, 4f) ?: 1f,
            offsetY = v.getOrNull(2)?.toFloatOrNull()?.coerceIn(-2f, 2f) ?: 0f,
            opacity = v.getOrNull(3)?.toFloatOrNull()?.coerceIn(0.1f, 1f) ?: 1f,
            offsetX = v.getOrNull(4)?.toFloatOrNull()?.coerceIn(-2f, 2f) ?: 0f,
            rotationDeg = v.getOrNull(5)?.toFloatOrNull()?.let(::wrapSignedDegrees) ?: 0f,
        )
    }

    /**
     * Folds degrees into [-180, 180]. Unlike a 0..360 fold, -180 stays -180 so the slider endpoint
     * round-trips through save / undo instead of flipping to +180.
     */
    internal fun wrapSignedDegrees(raw: Float): Float {
        if (raw.isNaN() || raw.isInfinite()) return 0f
        var wrapped = raw % 360f
        if (wrapped > 180f) wrapped -= 360f
        if (wrapped < -180f) wrapped += 360f
        return if (wrapped == 0f) 0f else wrapped
    }
}

/**
 * Process-wide bridge between the editor UI and the GL compositor (same idea as FaceWarpRegistry).
 * Faces come from [com.ahstudio.face.deformation.FaceWarpRegistry.faceSource].
 */
object ArOverlayRegistry {
    @Volatile private var params: Map<String, ArOverlayParams> = emptyMap()

    fun update(newParams: Map<String, ArOverlayParams>) { params = newParams }
    fun paramsFor(clipId: String?): ArOverlayParams? = clipId?.let { params[it] }
    fun clear() { params = emptyMap() }
}
