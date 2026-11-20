package com.example.engine.retouch.lighting

import com.example.engine.retouch.video.PositionalLight

/**
 * Fallback face geometry (vUv space) used to place FACE-anchored lights on frames where no
 * face is detected (preview warm gaps, occluded/profile faces, faceless stretches). Without it,
 * a relighting preset would vanish on exactly those frames. y-up, like everything else here.
 */
data class FaceAnchorFallback(
  val faceCenterX: Float,
  val faceCenterY: Float,
  val faceWidthUv: Float,
  val faceHeightUv: Float,
)

/**
 * Volatile bridge from the GL thread (RetouchStage) to the UI thread (the relight handle
 * overlay): the RESOLVED light layout of the last rendered frame.
 *
 * The stage is the only place that knows the per-frame face geometry, so it publishes the
 * resolved centers/extents here after every light pass; the overlay draws handles exactly
 * where the GPU placed the lights and converts drag deltas back into the same coordinate
 * contract. Same pattern as RetouchRenderFeedback: cheap volatile writes, no locks, no
 * allocation on the render path beyond the published list.
 *
 * Coordinates: normalized frame space, y up (vUv space) - identical to the shader inputs.
 *
 * When a frame carries NO detected face, [Layout] reports the fallback anchor
 * ([faceFallbackFor]) instead of the real face geometry - the handles must appear exactly
 * where the fallback-anchored lights render.
 */
object RelightLayoutCache {

  /** Default fallback anchor: frame-horizontal center, upper-middle (typical portrait face). */
  const val FALLBACK_FACE_CENTER_X = 0.5f
  const val FALLBACK_FACE_CENTER_Y = 0.60f
  const val FALLBACK_FACE_WIDTH_UV = 0.35f
  const val FALLBACK_FACE_HEIGHT_UV = 0.44f

  /**
   * The anchor face-anchored lights resolve against when the frame carries NO detected face.
   * Prefers the last clip-matched layout (where the face was last seen - the same hold semantics
   * the mesh cache uses for short detection gaps); falls back to the fixed default anchor so a
   * relighting preset ALWAYS renders somewhere sane for the whole clip.
   */
  fun faceFallbackFor(clipId: String?): FaceAnchorFallback {
    val last = layout
    if (last != null && clipId != null &&
      (last.clipId == clipId || last.clipId.isEmpty()) &&
      last.faceWidthUv > 1e-4f && last.faceHeightUv > 1e-4f
    ) {
      return FaceAnchorFallback(last.faceCenterX, last.faceCenterY, last.faceWidthUv, last.faceHeightUv)
    }
    return FaceAnchorFallback(
      FALLBACK_FACE_CENTER_X, FALLBACK_FACE_CENTER_Y,
      FALLBACK_FACE_WIDTH_UV, FALLBACK_FACE_HEIGHT_UV,
    )
  }


  /** One resolved light as the UI overlay needs it (shape + look for the handle sizes). */
  data class Resolved(
    val id: String,
    /** Resolved center (vUv space). */
    val x: Float,
    val y: Float,
    /** Half extents in vUv units (already aspect-corrected). */
    val halfX: Float,
    val halfY: Float,
    /** Ellipse rotation in degrees, screen space. */
    val rotationDeg: Float,
    val intensity: Float,
    val enabled: Boolean,
    val bindFace: Boolean,
    /** Argb int of the light color (alpha 255) for the handle tint. */
    val colorArgb: Int,
  )

  data class Layout(
    val lights: List<Resolved>,
    /** Face geometry the face-anchored lights were resolved against (vUv space). */
    val faceCenterX: Float,
    val faceCenterY: Float,
    val faceWidthUv: Float,
    val faceHeightUv: Float,
    /** Rendered frame aspect (width / height) for the UI's coordinate conversion. */
    val frameWidth: Int,
    val frameHeight: Int,
    /** Clip id that produced this layout (prevents stale handles across clip switches). */
    val clipId: String = "",
  )

  @Volatile private var layout: Layout? = null
  @Volatile private var gen: Long = 0L

  fun publish(l: Layout) {
    layout = l
    gen++
  }

  fun current(): Layout? = layout

  fun generation(): Long = gen

  fun clear() {
    if (layout != null) {
      layout = null
      gen++
    }
  }

  fun clearForClip(clipId: String?) {
    if (clipId == null) return
    val cur = layout
    if (cur != null && (cur.clipId.isEmpty() || cur.clipId == clipId)) {
      layout = null
      gen++
    }
  }

  /** Resolve one plan light's center exactly the way the shader consumes it. */
  fun resolveCenter(
    l: PositionalLight,
    faceCenterX: Float, faceCenterY: Float,
    faceWidthUv: Float, faceHeightUv: Float,
  ): Pair<Float, Float> = if (l.bindFace) {
    (faceCenterX + l.offsetX * faceWidthUv.coerceAtLeast(1e-5f)) to
      (faceCenterY + l.offsetY * faceHeightUv.coerceAtLeast(1e-5f))
  } else {
    l.x to l.y
  }

  /** Aspect-corrected half extents in vUv units (radius is a fraction of the SHORTER side). */
  fun halfExtents(l: PositionalLight, width: Int, height: Int): Pair<Float, Float> {
    val minDim = minOf(width, height).coerceAtLeast(1)
    val hx = l.radius * l.spreadX * minDim / width.coerceAtLeast(1)
    val hy = l.radius * l.spreadY * minDim / height.coerceAtLeast(1)
    return hx to hy
  }
}
