package com.example.domain.model

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** How a cropped window is presented inside its target frame without changing pixel proportions. */
enum class CropCanvasMode {
  /** Keep the entire crop window visible; unused space shows the project canvas/underlying layer. */
  FIT,
  /** Cover the target frame; the excess of the crop window is clipped at its edges. */
  FILL
}

/**
 * Crop System 2.0 — the complete per-clip crop state: an aspect-ratio window plus the
 * rotation-ruler rotation. This replaces the old stub (a mislabeled "Crop" button that opened the
 * Trim panel) with a real, persisted, undoable crop.
 *
 * ## Coordinate convention (ONE rule, shared by every renderer)
 *
 * The four fractions are INSETS in the clip's DISPLAY frame — the contain-fitted picture exactly
 * as the crop panel shows it, with the clip's committed rotation applied:
 *
 * - [left]   — gap between the frame's LEFT edge and the window's left edge (0 = flush).
 * - [top]    — gap between the frame's TOP edge and the window's top edge.
 * - [right]  — gap between the window's right edge and the frame's RIGHT edge.
 * - [bottom] — gap between the window's bottom edge and the frame's BOTTOM edge.
 *
 * The window therefore spans `1 - left - right` of the width and `1 - top - bottom` of the
 * height; the full-frame identity is `CropSettings(0, 0, 0, 0)` ([isFullFrame]). This symmetric
 * inset convention makes the window-center / window-size maths identical in every renderer
 * (GPU compositor, canvas fallback, plain Compose preview — see [CropGeometry] and the call
 * sites), which is what guarantees preview == export.
 *
 * [rotationDegrees] is the rotation ruler's value: the picture rotates under the fixed window,
 * clamped to ±[MAX_ROTATION] (0 = upright, the ruler's rest position). It composes with the
 * clip's own `rotationDegrees` at render time.
 *
 * The panel always keeps the window inside the rotated picture (see [CropGeometry.clampWindow]),
 * so a rendered crop can never show black corners or spill outside the picture.
 *
 * Serialized with the project by Moshi reflection; `null` crop on a [VideoClip] = never cropped,
 * so every project saved before Crop System 2.0 loads unchanged.
 */
data class CropSettings(
  val left: Float = 0f,
  val top: Float = 0f,
  val right: Float = 0f,
  val bottom: Float = 0f,
  val rotationDegrees: Float = 0f,
  val presetId: String = CropPreset.CUSTOM.id,
  /** Crop-only mirrors, independent of the clip's existing Flip tool state. */
  val flipHorizontal: Boolean = false,
  val flipVertical: Boolean = false,
  /** Whether the selected crop window is contained in, or covers, its output canvas. */
  val canvasMode: CropCanvasMode = CropCanvasMode.FIT
) {

  /** Window width as a fraction of the frame width. */
  val widthFraction: Float get() = (1f - left - right).coerceIn(0.01f, 1f)

  /** Window height as a fraction of the frame height. */
  val heightFraction: Float get() = (1f - top - bottom).coerceIn(0.01f, 1f)

  /** True when this state crops nothing at all (full window, upright ruler). */
  val isFullFrame: Boolean
    get() = left <= FULL_EPS && top <= FULL_EPS && right <= FULL_EPS && bottom <= FULL_EPS &&
      abs(rotationDegrees) < 0.01f && !flipHorizontal && !flipVertical && canvasMode == CropCanvasMode.FIT

  /**
   * Sanitizes into the valid domain without ever throwing on persisted / garbage input:
   * each inset is clamped to [0, 0.98] and each edge pair to a sum of at most 0.99 (so the
   * window always keeps at least 1% of the frame on both axes).
   */
  fun normalized(): CropSettings {
    fun pair(a: Float, b: Float): Pair<Float, Float> {
      var x = a.coerceIn(0f, 0.98f)
      var y = b.coerceIn(0f, 0.98f)
      if (x + y > 0.99f) {
        val scale = 0.99f / (x + y)
        x *= scale
        y *= scale
      }
      return x to y
    }
    val (l, r) = pair(left, right)
    val (t, b) = pair(top, bottom)
    return copy(
      left = l,
      top = t,
      right = r,
      bottom = b,
      rotationDegrees = rotationDegrees.coerceIn(-MAX_ROTATION, MAX_ROTATION)
    )
  }

  companion object {
    /** Rotation ruler range in degrees (negative = counter-clockwise, positive = clockwise). */
    const val MAX_ROTATION = 45f

    /** Tightness threshold for [isFullFrame]. */
    const val FULL_EPS = 0.0005f
  }
}

/**
 * The eight constrained crop presets of the Crop panel, in display order. The separate `Original`
 * action restores the full source frame; [CUSTOM] is the unconstrained `Free` mode.
 *
 * ## The 5.8" preset is a SCREEN SIZE, not a mathematical ratio
 *
 * `5.8"` labels a phone screen (the iPhone-X class 5.8-inch panel), so its crop ratio is the
 * SHAPE OF A SCREEN, not a film ratio. No project specification pins it to a constant (audited:
 * the project's `AspectRatio` enum, strings and docs define no 5.8 value), so this preset
 * resolves the REAL aspect of the current device's display at runtime
 * ([CropPreset.resolvedAspect]) instead of inventing a number. When no display metrics are
 * available (headless / unit-test contexts) it falls back to the canonical 5.8-inch phone
 * screen: 375 × 812 points = 9:19.5 ([FALLBACK_5_8_ASPECT]).
 */
enum class CropPreset(
  val id: String,
  val label: String,
  /** Enforced width / height ratio; null for the non-mathematical presets. */
  val aspect: Float?,
  /** True for the screen-size preset whose ratio resolves from the device at runtime. */
  val usesDeviceScreen: Boolean = false
) {
  CUSTOM("custom", "Free", null),
  RATIO_9_16("9_16", "9:16", 9f / 16f),
  RATIO_16_9("16_9", "16:9", 16f / 9f),
  RATIO_1_1("1_1", "1:1", 1f),
  RATIO_4_3("4_3", "4:3", 4f / 3f),
  RATIO_2_1("2_1", "2:1", 2f),
  SCREEN_5_8("screen_5_8", "5.8\"", null, usesDeviceScreen = true),
  RATIO_2_35("2_35", "2.35:1", 2.35f),
  RATIO_3_4("3_4", "3:4", 3f / 4f);

  /**
   * The ratio this preset enforces, given the device's screen aspect (width / height, in the
   * current orientation). Mathematical presets ignore the device entirely; [CUSTOM] has none.
   */
  fun resolvedAspect(deviceScreenAspect: Float?): Float? = when {
    aspect != null -> aspect
    usesDeviceScreen -> deviceScreenAspect ?: FALLBACK_5_8_ASPECT
    else -> null
  }

  companion object {
    /**
     * Offline fallback for [SCREEN_5_8]: the canonical 5.8-inch phone screen (iPhone X class)
     * is 375 × 812 points, i.e. 9:19.5. Used ONLY when no real display metrics exist.
     */
    const val FALLBACK_5_8_ASPECT = 375f / 812f

    /** The panel's resting preset: no crop until the user picks one. */
    val DEFAULT = CUSTOM

    /** Display order of the panel's preset row — all nine presets in spec order. */
    val PANEL_ORDER: List<CropPreset> = values().toList()

    fun byId(id: String): CropPreset? = values().firstOrNull { it.id == id }
  }
}

/**
 * The ONE place that owns crop window maths, shared by the crop panel, the frame overlay and
 * every renderer (GPU compositor / canvas fallback / plain Compose preview), so the window the
 * user frames is byte-for-byte the region the export renders. Pure Kotlin — no Android types —
 * so the JVM tests and `toolchain/verify/run_crop_logic_tests.sh` execute the exact shipping
 * geometry.
 */
object CropGeometry {

  /** Screen-aligned bounding box (w, h) of a width×height rect rotated by [rotationDegrees]. */
  fun rotatedBounds(width: Float, height: Float, rotationDegrees: Float): Pair<Float, Float> {
    if (width <= 0f || height <= 0f) return 1f to 1f
    val rad = Math.toRadians(abs(rotationDegrees) % 180f.toDouble())
    val c = cos(rad).toFloat()
    val s = sin(rad).toFloat()
    return (width * c + height * s) to (width * s + height * c)
  }

  /**
   * The largest CENTERED window of [aspect] (width / height) that stays inside a
   * [frameWidth] × [frameHeight] frame rotated by [rotationDegrees]. Exact closed form: the
   * centered axis-aligned inner rect (w × h) fits inside the rotated frame iff
   * `w·cosθ + h·sinθ ≤ W` and `w·sinθ + h·cosθ ≤ H` (bbox of the inner rect rotated back into
   * the frame's own coordinates — corner containment). At 0° this is the classic
   * contain-to-ratio letterbox; at ±90° the frame effectively swaps axes.
   */
  fun maxWindowForAspect(
    frameWidth: Float,
    frameHeight: Float,
    rotationDegrees: Float,
    aspect: Float
  ): CropSettings {
    if (frameWidth <= 0f || frameHeight <= 0f || aspect <= 0f) return CropSettings()
    val quad = abs(rotationDegrees) % 180f
    val theta = if (quad > 90f) 180f - quad else quad
    val rad = Math.toRadians(theta.toDouble())
    val c = cos(rad).toFloat()
    val s = sin(rad).toFloat()
    val byWidth = frameWidth / (aspect * c + s)
    val byHeight = frameHeight / (aspect * s + c)
    val h = min(byWidth, byHeight).coerceAtLeast(1e-3f)
    val w = h * aspect
    val l = ((frameWidth - w) / 2f / frameWidth).coerceIn(0f, 1f)
    val t = ((frameHeight - h) / 2f / frameHeight).coerceIn(0f, 1f)
    return CropSettings(left = l, top = t, right = l, bottom = t)
  }

  /**
   * Forces the window onto [aspect], keeping its CENTER and the larger of the two coverage
   * axes (so dragging outward along one edge feels stable). `aspect <= 0` passes through.
   */
  fun enforceAspect(
    crop: CropSettings,
    frameWidth: Float,
    frameHeight: Float,
    aspect: Float
  ): CropSettings {
    if (aspect <= 0f || frameWidth <= 0f || frameHeight <= 0f) return crop
    val cx = (1f - crop.left - crop.right) / 2f + crop.left
    val cy = (1f - crop.top - crop.bottom) / 2f + crop.top
    val w = crop.widthFraction * frameWidth
    val h = crop.heightFraction * frameHeight
    val byHeight = w / aspect
    val sizeW = if (byHeight <= h) w else h * aspect
    val sizeH = if (byHeight <= h) byHeight else h
    val halfW = sizeW / frameWidth / 2f
    val halfH = sizeH / frameHeight / 2f
    return crop.copy(
      left = (cx - halfW).coerceIn(0f, 1f),
      top = (cy - halfH).coerceIn(0f, 1f),
      right = (1f - cx - halfW).coerceIn(0f, 1f),
      bottom = (1f - cy - halfH).coerceIn(0f, 1f)
    )
  }

  /**
   * Shrinks the window toward its own center by [factor] (1 = unchanged, 0 = collapsed),
   * keeping its center position. Used by [clampWindow]'s bisection and by drag gestures.
   */
  fun shrinkAboutCenter(crop: CropSettings, factor: Float): CropSettings {
    val cx = (1f - crop.left - crop.right) / 2f + crop.left
    val cy = (1f - crop.top - crop.bottom) / 2f + crop.top
    val halfW = (1f - crop.left - crop.right) / 2f * factor
    val halfH = (1f - crop.top - crop.bottom) / 2f * factor
    return crop.copy(
      left = (cx - halfW).coerceIn(0f, 1f),
      top = (cy - halfH).coerceIn(0f, 1f),
      right = (1f - cx - halfW).coerceIn(0f, 1f),
      bottom = (1f - cy - halfH).coerceIn(0f, 1f)
    )
  }

  /**
   * True when every corner of the window — mapped back into the frame's own coordinates by
   * rotating −θ around the frame center — lies inside the frame. This is the exact
   * "no black corners" condition: the rotated picture must cover the whole window. Internal
   * visibility so the JVM tests can pin the contract directly.
   */
  internal fun windowFitsRotatedFrame(
    crop: CropSettings,
    frameWidth: Float,
    frameHeight: Float
  ): Boolean {
    if (frameWidth <= 0f || frameHeight <= 0f) return false
    val quad = abs(crop.rotationDegrees) % 180f
    val theta = if (quad > 90f) 180f - quad else quad
    val rad = Math.toRadians(theta.toDouble())
    val c = cos(rad).toFloat()
    val s = sin(rad).toFloat()
    val x0 = crop.left * frameWidth
    val x1 = frameWidth - crop.right * frameWidth
    val y0 = crop.top * frameHeight
    val y1 = frameHeight - crop.bottom * frameHeight
    val halfW = frameWidth / 2f
    val halfH = frameHeight / 2f
    val corners = listOf(x0 to y0, x1 to y0, x0 to y1, x1 to y1)
    for ((px, py) in corners) {
      val dx = px - halfW
      val dy = py - halfH
      val rx = dx * c + dy * s
      val ry = -dx * s + dy * c
      if (rx < -halfW - 1e-3f || rx > halfW + 1e-3f) return false
      if (ry < -halfH - 1e-3f || ry > halfH + 1e-3f) return false
    }
    return true
  }

  /**
   * Clamps [crop] so the window is guaranteed to stay covered by the picture even after the
   * ruler rotation: if any corner maps outside the frame, the window shrinks toward its own
   * center (aspect and center preserved) to the largest size that fits. 30 bisection steps give
   * ~1e-9 precision — allocation-free and safe at 60 fps drag rates.
   */
  fun clampWindow(crop: CropSettings, frameWidth: Float, frameHeight: Float): CropSettings {
    if (frameWidth <= 0f || frameHeight <= 0f) return crop
    if (windowFitsRotatedFrame(crop, frameWidth, frameHeight)) return crop
    var lo = 0f
    var hi = 1f
    repeat(30) {
      val mid = (lo + hi) / 2f
      if (windowFitsRotatedFrame(shrinkAboutCenter(crop, mid), frameWidth, frameHeight)) {
        lo = mid
      } else {
        hi = mid
      }
    }
    return shrinkAboutCenter(crop, lo)
  }

  /**
   * Refits the window for a NEW ruler rotation. With a preset [aspect] the window keeps its
   * center and relative coverage while being re-projected onto the largest window of the same
   * ratio at the new rotation; `aspect == null` (Custom) keeps the window's own size and only
   * clamps. The result is always fully covered — no black corners at any angle.
   */
  fun refitForRotation(
    crop: CropSettings,
    frameWidth: Float,
    frameHeight: Float,
    newRotationDegrees: Float,
    aspect: Float?,
    presetId: String
  ): CropSettings {
    val rotated = crop.copy(
      rotationDegrees = newRotationDegrees.coerceIn(-CropSettings.MAX_ROTATION, CropSettings.MAX_ROTATION),
      presetId = presetId
    )
    if (frameWidth <= 0f || frameHeight <= 0f) return rotated
    if (aspect == null) return clampWindow(rotated, frameWidth, frameHeight)

    val centerX = (1f - rotated.left - rotated.right) / 2f + rotated.left
    val centerY = (1f - rotated.top - rotated.bottom) / 2f + rotated.top
    val maxWin = maxWindowForAspect(frameWidth, frameHeight, newRotationDegrees, aspect)
    val maxHalfW = (1f - maxWin.left - maxWin.right) / 2f
    val maxHalfH = (1f - maxWin.top - maxWin.bottom) / 2f
    val maxCx = maxWin.left + maxHalfW
    val maxCy = maxWin.top + maxHalfH
    val keep = min(
      rotated.widthFraction / (2f * maxHalfW).coerceAtLeast(1e-3f),
      rotated.heightFraction / (2f * maxHalfH).coerceAtLeast(1e-3f)
    ).coerceIn(0.05f, 1f)
    val halfW = maxHalfW * keep
    val halfH = maxHalfH * keep
    val cx = (maxCx + (centerX - maxCx)).coerceIn(maxWin.left + halfW, 1f - maxWin.right - halfW)
    val cy = (maxCy + (centerY - maxCy)).coerceIn(maxWin.top + halfH, 1f - maxWin.bottom - halfH)
    return clampWindow(
      CropSettings(
        left = (cx - halfW).coerceIn(0f, 1f),
        top = (cy - halfH).coerceIn(0f, 1f),
        right = (1f - cx - halfW).coerceIn(0f, 1f),
        bottom = (1f - cy - halfH).coerceIn(0f, 1f),
        rotationDegrees = rotated.rotationDegrees,
        presetId = presetId,
        flipHorizontal = rotated.flipHorizontal,
        flipVertical = rotated.flipVertical,
        canvasMode = rotated.canvasMode
      ),
      frameWidth,
      frameHeight
    )
  }

  /**
   * Applies [preset] to the current crop state: the window becomes the largest centered window
   * of the preset's ratio that fits the frame at the CURRENT ruler rotation. Selecting a preset
   * NEVER resets the rotation (spec requirement); [CropPreset.CUSTOM] keeps the window untouched.
   */
  fun applyPreset(
    crop: CropSettings,
    frameWidth: Float,
    frameHeight: Float,
    preset: CropPreset,
    deviceScreenAspect: Float?
  ): CropSettings {
    val aspect = preset.resolvedAspect(deviceScreenAspect) ?: return crop.copy(presetId = preset.id)
    val next = maxWindowForAspect(frameWidth, frameHeight, crop.rotationDegrees, aspect)
    return next.copy(
      rotationDegrees = crop.rotationDegrees,
      presetId = preset.id,
      flipHorizontal = crop.flipHorizontal,
      flipVertical = crop.flipVertical,
      canvasMode = crop.canvasMode
    )
  }

  /**
   * Uniform contain-zoom that maps a windowWidth×windowHeight window into a
   * canvasWidth×canvasHeight canvas (the renderer's window→canvas mapping; ≤ 1 letterboxes).
   */
  fun containZoom(
    windowWidth: Float,
    windowHeight: Float,
    canvasWidth: Float,
    canvasHeight: Float
  ): Float {
    if (windowWidth <= 0f || windowHeight <= 0f || canvasWidth <= 0f || canvasHeight <= 0f) return 1f
    return min(canvasWidth / windowWidth, canvasHeight / windowHeight)
  }

  /** Window center offset from the frame center, in frame-width fraction units (x, right +). */
  fun windowCenterOffsetXFrac(crop: CropSettings): Float = (crop.left - crop.right) / 2f

  /** Window center offset from the frame center, in frame-height fraction units (y, down +). */
  fun windowCenterOffsetYFrac(crop: CropSettings): Float = (crop.top - crop.bottom) / 2f
}
