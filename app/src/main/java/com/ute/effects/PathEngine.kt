package com.ute.effects

/**
 * Text-on-path. Real arc-length parameterized path evaluation.
 * Path is specified in normalized layer space, scaled to px at render time.
 */
data class PathSpec(
    val type: PathType,
    /** Cubic bezier control points (normalized). For BEZIER and as segments for CUSTOM. */
    val segments: List<CubicSegment> = emptyList(),
    /** For ARC: radius in px; for CIRCLE: radius; sweep in degrees. */
    val radiusPx: Float = 300f,
    val startAngleDeg: Float = 180f,
    val sweepDeg: Float = 360f,
    val offsetPx: Float = 0f,          // perpendicular offset off the path
    val alignToPath: Boolean = true,   // rotate glyphs with path tangent
    /** Animation: glyph-position phase along the path, in px per second. */
    val flowPxPerSec: Float = 0f,
)

data class CubicSegment(val p0x: Float, val p0y: Float, val p1x: Float, val p1y: Float,
                        val p2x: Float, val p2y: Float, val p3x: Float, val p3y: Float)

enum class PathType { LINE, ARC, CIRCLE, BEZIER, CUSTOM }

// UD-04: the unused PathCursor arc-length evaluator was removed (zero external consumers;
// TextDocument carries the live PathSpec but nothing in production evaluated the cursor).
