package com.example.engine.composition

import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * The PROJECT canvas colour as a real, independent composition layer.
 *
 * ## Why this object exists
 *
 * The canvas colour used to exist only as the Compose container behind the compositor's
 * `TextureView`. That is invisible to the renderer: `GpuCompositionRenderer` draws every pixel of
 * the destination itself (it clears its target and then blits into framebuffer 0), so the moment the
 * GPU compositor took over the preview the canvas colour was replaced by the compositor's clear
 * colour — opaque black.
 *
 * That is exactly the reported defect. Background removal forces the compositor on
 * (`PreviewCompositionPolicy.requiresCompositor` → `ChromaKeyResolver.requiresComposition` is true
 * for any clip with `isBackgroundRemoved`), so applying it to a photo on a White canvas turned the
 * whole preview black: the letterbox around the aspect-fitted photo *and* the pixels the matte made
 * transparent both fell through to the clear colour instead of the canvas.
 *
 * The fix is architectural, not cosmetic: the canvas colour is composited FIRST, as the bottom-most
 * layer of the frame, in the same pass the export runs. It is therefore
 *
 *  - never touched by the cutout stage (it is not the clip's texture, and it is not a parameter of
 *    `SubjectCutoutStage.apply`),
 *  - identical in the preview and the exported file (both go through
 *    `CompositionRenderGraph.present` → `GpuCompositionRenderer.render`),
 *  - independent of the selected image's background-removal settings, which is the acceptance
 *    criterion: applying or removing a cutout can never change the project background.
 *
 * Pure Kotlin (no `android.*`), so the JVM tests and the Python verifier can execute it.
 */
object ProjectBackground {

  /** Stable layer id. Negative so it can never collide with a clip id hash. */
  const val LAYER_ID: Long = -4_516_902_331L

  /**
   * Drawn before every other layer. Both compositors sort ascending by `zOrder` (the Kotlin path
   * with `sortedBy`, the native engine with `std::stable_sort`), so the minimum integer is the one
   * value that can never be overtaken by a clip, an overlay, a sticker or a text layer.
   */
  const val Z_ORDER: Int = Int.MIN_VALUE

  /** ARGB of the canvas colour, or 0 when the caller did not supply one. */
  const val NONE: Long = 0L

  fun alpha(argb: Long): Int = ((argb ushr 24) and 0xFFL).toInt()
  fun red(argb: Long): Int = ((argb ushr 16) and 0xFFL).toInt()
  fun green(argb: Long): Int = ((argb ushr 8) and 0xFFL).toInt()
  fun blue(argb: Long): Int = (argb and 0xFFL).toInt()

  /** A canvas with no alpha at all must not be painted: an alpha export stays transparent there. */
  fun isTransparent(argb: Long): Boolean = alpha(argb) == 0

  fun isOpaque(argb: Long): Boolean = alpha(argb) == 255

  /** Straight (non-premultiplied) RGBA in 0..1. */
  fun rgba(argb: Long): FloatArray = floatArrayOf(
    red(argb) / 255f, green(argb) / 255f, blue(argb) / 255f, alpha(argb) / 255f
  )

  /**
   * The colour as four bytes in the order GL uploads (`R, G, B, A`), **premultiplied**, which is the
   * representation the layer is blended with (`GL_ONE, GL_ONE_MINUS_SRC_ALPHA`).
   *
   * Premultiplying here means the 1x1 texture already carries the exact contribution the blend adds,
   * so a half-transparent canvas contributes exactly half of its colour and half of whatever is
   * behind it — never a black halo, and never a second multiplication by the blend.
   */
  fun premultipliedRgbaBytes(argb: Long): ByteArray {
    val a = alpha(argb)
    return byteArrayOf(
      premultiply(red(argb), a).toByte(),
      premultiply(green(argb), a).toByte(),
      premultiply(blue(argb), a).toByte(),
      a.toByte(),
    )
  }

  private fun premultiply(channel: Int, alpha: Int): Int =
    ((channel * alpha + 127) / 255).coerceIn(0, 255)

  /**
   * What the frame shows at one pixel: the layer on top (`src`, straight alpha) over the canvas.
   *
   * `out.rgb = src.rgb * src.a + canvas.rgb * (1 - src.a)` — the premultiplied form the compositor
   * evaluates. This is the reference the verifier executes to prove that a fully transparent cutout
   * pixel reveals the canvas colour exactly, and that an opaque one leaves the subject untouched.
   */
  fun compositeOver(
    srcR: Float, srcG: Float, srcB: Float, srcA: Float,
    canvasArgb: Long,
  ): FloatArray {
    val a = srcA.coerceIn(0f, 1f)
    val bg = rgba(canvasArgb)
    // The canvas is itself composited over nothing: its own alpha multiplies what it contributes.
    val ba = bg[3] * (1f - a)
    return floatArrayOf(
      srcR * a + bg[0] * ba,
      srcG * a + bg[1] * ba,
      srcB * a + bg[2] * ba,
      a + ba,
    )
  }

  /**
   * Perceptual distance between two colours (0 = identical, 1 = opposite corners of the cube).
   *
   * A plain RGB Euclidean distance treats a dark grey as "very far" from white while treating two
   * clearly different hues as "close" whenever their luminance matches. Weighting the channels and
   * normalising to the cube's diagonal gives a distance that behaves the way a background-removal
   * tolerance should: near-white paper is near the white key colour, and a saturated subject is far
   * from it.
   */
  fun colourDistance(
    r0: Float, g0: Float, b0: Float,
    r1: Float, g1: Float, b1: Float,
  ): Float {
    val dr = (r0 - r1) * 0.90f
    val dg = (g0 - g1) * 1.20f
    val db = (b0 - b1) * 0.75f
    return (sqrt(dr * dr + dg * dg + db * db) / 1.56f).coerceIn(0f, 1f)
  }

  /** Distance of an ARGB pixel from an ARGB key colour, in 0..1. */
  fun colourDistance(argb: Int, keyArgb: Int): Float = colourDistance(
    ((argb ushr 16) and 0xFF) / 255f,
    ((argb ushr 8) and 0xFF) / 255f,
    (argb and 0xFF) / 255f,
    ((keyArgb ushr 16) and 0xFF) / 255f,
    ((keyArgb ushr 8) and 0xFF) / 255f,
    (keyArgb and 0xFF) / 255f,
  )

  /** 0..255 alpha of the byte a colour-key matte would give this pixel. */
  fun keyAlpha(argb: Int, keyArgb: Int, tolerance: Float, softness: Float): Int {
    val d = colourDistance(argb, keyArgb)
    val t = tolerance.coerceIn(0f, 1f)
    val half = (softness.coerceIn(0f, 1f) * 0.5f) * 0.45f
    val lo = (t - half).coerceAtLeast(0f)
    val hi = (t + half).coerceAtMost(1f)
    if (hi <= lo) return if (d >= t) 255 else 0
    return (smoothstep(lo, hi, d) * 255f).roundToInt().coerceIn(0, 255)
  }

  private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
    val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
  }
}
