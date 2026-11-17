package com.example.engine.retouch.core

/**
 * The design grid every retouch thumbnail is drawn on, plus its pixel mapping.
 *
 * WHY THIS EXISTS: the grid was two literals inside `RetouchThumbs` (`x / 100f * size.width`,
 * `y / 64f * size.height`) while the CARD that hosts the canvas declared its own aspect ratio in
 * `RetouchPanel` as `1.5f`. Those disagreed: the grid is 100:64 = 1.5625:1, so a 1.5:1 canvas
 * stretched every thumbnail - the x axis was scaled 4% differently from the y axis, and because
 * circles/strokes use [unit] (derived from the height) they came out as ellipses.
 *
 * With the grid and the aspect ratio in one object, a card can no longer be sized with a ratio
 * the painter does not use. Pure Kotlin (no Android imports) so the mapping is assertable in JVM
 * tests: `RetouchThumbGridTest` pins the aspect ratio, the square-ness of [unit] and the fact that
 * the unity circle is round at the declared card size.
 */
object RetouchThumbGrid {

  /** Design width of a thumbnail, in grid units. */
  const val WIDTH = 100f

  /** Design height of a thumbnail, in grid units. */
  const val HEIGHT = 64f

  /** Width / height of a thumbnail canvas - the ONLY aspect ratio a card may declare. */
  const val ASPECT_RATIO = WIDTH / HEIGHT

  /** Horizontal pixels per grid unit for a canvas [widthPx] wide. */
  fun scaleX(widthPx: Float): Float = widthPx / WIDTH

  /** Vertical pixels per grid unit for a canvas [heightPx] high (also the stroke/radius unit). */
  fun scaleY(heightPx: Float): Float = heightPx / HEIGHT

  /** Pixels per grid unit used for RADII and stroke widths (uniform, from the height). */
  fun unit(heightPx: Float): Float = heightPx / HEIGHT

  /** Height a canvas of [widthPx] must have to keep the grid undistorted. */
  fun heightForWidth(widthPx: Float): Float = widthPx / ASPECT_RATIO

  /** True when a canvas of these pixel dimensions draws the grid without distortion. */
  fun isUndistorted(widthPx: Float, heightPx: Float, tolerance: Float = 0.02f): Boolean {
    if (widthPx <= 0f || heightPx <= 0f) return false
    val expected = heightForWidth(widthPx)
    return kotlin.math.abs(heightPx - expected) <= expected * tolerance
  }
}
