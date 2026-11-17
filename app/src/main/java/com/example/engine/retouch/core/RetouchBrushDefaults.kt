package com.example.engine.retouch.core

/**
 * The retouch panel's default brush values, in ONE place.
 *
 * WHY: the panel wrote the same three magic numbers inline at four call sites and each one meant
 * something different, which is exactly how a "brush does nothing" bug hides:
 *  - `0.7f`  - the intensity a tool is ARMED with when a style swatch is tapped on a tool that is
 *              still at neutral (otherwise picking "Smokey" changes nothing on screen),
 *  - `0.8f`  - the intensity a brush tool (cleanup / painted) is ARMED with when the paint canvas
 *              opens, i.e. the value that makes the first stroke visible,
 *  - `0.035f` - the STROKE RADIUS stored with every finished stroke, as a fraction of the frame
 *              width (`RetouchStage` multiplies it by the bitmap width, `ObjectCleanupEngine`
 *              re-scales it per cleanup mode).
 *
 * The three are separate on purpose - they are answers to three different questions - but they
 * must be *named* so a change to "how big is a brush stroke" is one edit, and so the values are
 * assertable in JVM tests instead of only visible in a device run.
 *
 * Pure Kotlin (no Android imports); consumed by `RetouchPanel` and pinned by
 * `RetouchBrushDefaultsTest`.
 */
object RetouchBrushDefaults {

  /** Intensity armed when a STYLE swatch is tapped on a tool still at neutral (0..1). */
  const val STYLE_ARM_INTENSITY = 0.7f

  /** Intensity armed when the paint canvas opens on a brush tool still at neutral (0..1). */
  const val BRUSH_ARM_INTENSITY = 0.8f

  /**
   * Default stroke radius as a FRACTION OF FRAME WIDTH. Engine readers:
   *  - `RetouchStage` -> `radius * bitmap.width`, floored at 2 px,
   *  - `ObjectCleanupEngine` -> scaled per cleanup mode (0.55x .. 1.5x),
   *  - `RetouchMaskKeys` -> quantized at 1/4096 for the mask cache key.
   * Must stay inside (0, 0.5]: a stroke wider than half the frame is not a brush.
   */
  const val STROKE_RADIUS = 0.035f

  /** True when [radius] is a legal stroke radius (finite and inside the brush domain). */
  fun isValidRadius(radius: Float): Boolean =
    radius.isFinite() && radius > 0f && radius <= MAX_STROKE_RADIUS

  const val MAX_STROKE_RADIUS = 0.5f
}
