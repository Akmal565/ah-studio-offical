package com.example.engine.composition.gpu

import com.ahstudio.face.core.TrackedFace
import com.ahstudio.face.core.Vec2
import com.ahstudio.face.deformation.FaceWarpMapper
import com.example.domain.model.VideoClip
import com.example.engine.InterpolatedClipTransform
import com.example.engine.KeyframeInterpolator
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** Timeline position -> source media time; honours speed, speed curves, reverse and freeze. */
internal fun faceSourceTimeUs(clip: VideoClip, timelinePosMs: Long): Long {
  clip.freezeFrameAtMs?.let { return it.coerceAtLeast(0L) * 1000L }
  return clip.timelineToSourceMs(timelinePosMs).coerceAtLeast(0L) * 1000L
}

/**
 * Where the clip's upright frame lands in the viewport. Same inputs as
 * GpuCompositionRenderer.processMainVideoTo2D, so anything mapped through it tracks keyframed
 * position / scale / rotation, user rotation, flips and crop exactly.
 */
internal fun faceClipPlacement(
  clip: VideoClip,
  timelinePosMs: Long,
  width: Int,
  height: Int,
  transform: InterpolatedClipTransform?
): FaceWarpMapper.Placement {
  val kf = transform ?: KeyframeInterpolator.interpolate(clip, timelinePosMs - clip.timelineStartMs)
  return FaceWarpMapper.Placement.forClip(
    viewportWidth = width, viewportHeight = height,
    rawWidth = if (clip.width > 0) clip.width else width,
    rawHeight = if (clip.height > 0) clip.height else height,
    naturalRotation = if (clip.isVideo) clip.naturalRotation else 0,
    userRotation = clip.rotationDegrees,
    flipHorizontal = clip.flipHorizontal, flipVertical = clip.flipVertical,
    cropScale = clip.cropScale, cropOffsetX = clip.cropOffsetX, cropOffsetY = clip.cropOffsetY,
    kfScaleX = kf.scaleX, kfScaleY = kf.scaleY, kfRotation = kf.rotation,
    kfPosX = kf.posX, kfPosY = kf.posY
  )
}

/**
 * Placement for an overlay texture that already fills its framebuffer edge to edge.
 * Landmarks stay in source 0..1, which lines up with that full-frame texture.
 */
internal fun fullBleedPlacement(width: Int, height: Int): FaceWarpMapper.Placement =
  FaceWarpMapper.Placement.forClip(
    viewportWidth = width,
    viewportHeight = height,
    rawWidth = width,
    rawHeight = height,
    naturalRotation = 0,
    userRotation = 0,
    flipHorizontal = false,
    flipVertical = false,
    cropScale = 1f,
    cropOffsetX = 0f,
    cropOffsetY = 0f,
  )

/** One face in viewport pixels: pivot, half extents along the face's own axes, and quad rotation. */
internal class FaceGeometry(
  val centerX: Float, val centerY: Float,
  val halfW: Float, val halfH: Float,
  val rotationDegCcw: Float,
)

/**
 * Mirrors ArFaceRenderer.draw: the face box scaled by [scale], the pivot shifted by [offsetX] of
 * the frame width and [offsetY] of the frame height, rotated by the face's roll plus the user's
 * clockwise [rotationDeg]. Instead of assuming an upright, unflipped video, the pivot and two face
 * axes are pushed through the clip placement. Neutral [offsetX] / [rotationDeg] (0f) reproduce the
 * legacy scale + offsetY + face-roll transform exactly.
 */
internal fun arFaceGeometry(
  face: TrackedFace,
  scale: Float,
  offsetY: Float,
  placement: FaceWarpMapper.Placement,
  uprightW: Float,
  uprightH: Float,
  offsetX: Float = 0f,
  rotationDeg: Float = 0f,
): FaceGeometry? {
  val b = face.bounds
  val hw = b.width * uprightW * scale / 2f
  val hh = b.height * uprightH * scale / 2f
  if (hw <= 0f || hh <= 0f) return null
  val pivotX = b.centerX * uprightW + offsetX * uprightW
  val pivotY = b.centerY * uprightH + offsetY * uprightH
  // ML Kit roll is CCW in the upright y-down frame; UI rotation is clockwise, so subtract it.
  val z = Math.toRadians((face.rotation.eulerZ - rotationDeg).toDouble())
  val sinZ = sin(z).toFloat(); val cosZ = cos(z).toFloat()

  fun map(x: Float, y: Float) =
    FaceWarpMapper.pointToViewportPx(placement, Vec2(x / uprightW, y / uprightH))

  val c = map(pivotX, pivotY)
  // Face roll is counter-clockwise in the upright frame (y down): right = (cos, -sin), down = (sin, cos).
  val r = map(pivotX + cosZ * hw, pivotY - sinZ * hw)
  val d = map(pivotX + sinZ * hh, pivotY + cosZ * hh)
  val vx = Vec2(r.x - c.x, r.y - c.y)
  val vy = Vec2(d.x - c.x, d.y - c.y)
  val halfW = hypot(vx.x, vx.y)
  val halfH = hypot(vy.x, vy.y)
  if (halfW < 1f || halfH < 1f) return null

  // The art is never mirrored (like in the preview): only its "down" axis decides the rotation, so
  // flips change positions and roll direction but not the drawing itself.
  val cwRad = atan2(-vy.x, vy.y)
  val ccwDeg = -Math.toDegrees(cwRad.toDouble()).toFloat()
  return FaceGeometry(c.x, c.y, halfW, halfH, ccwDeg)
}

/**
 * Inverse affine of the viewport -> MASK-TEXTURE mapping for the retouch shaders, valid under
 * crop / zoom / rotation / flips.
 *
 * COORDINATE CONTRACT (this is the exact root cause of the "chest mask" bug): retouch masks are
 * CPU-rasterized by RetouchMaskBaker in frame-normalized y-down space, then uploaded ROW-FLIPPED
 * by RetouchRenderEngine (CPU top row lands at GL v=1) "so they sample at vUv". The shaders'
 * maskUv() therefore must produce MASK V-UP coordinates. Earlier this affine mapped vUv to
 * frame Y-DOWN instead, so every mask-driven pass sampled the mirrored rows: a face near the
 * top of a portrait video had its skin/makeup/lighting rendered mid-torso while the detection
 * overlay (which maps the same box through the placement correctly) stayed on the face.
 *
 * [frameToVUv] maps an upright-frame normalized point (y down) to the texture's vUv (v up) -
 * i.e. FaceWarpMapper.pointToViewportPx + the v flip. For an identity full-bleed placement that
 * is (fx, 1-fy), and this affine comes out as the IDENTITY: maskUv == vUv, exactly the
 * "sample at vUv" convention the flipped uploads were built for.
 *
 * Returns [a, b, c, d, ox, oy]: maskUv.x = a*dx + b*dy; maskUv.y = c*dx + d*dy; d = vUv - o.
 */
internal fun retouchMaskAffine(
  frameToVUv: (fx: Float, fy: Float) -> Pair<Float, Float>,
): FloatArray {
  // A mask texture coordinate (mx, my) in v-up space holds the frame point (mx, 1 - my).
  fun toUv(mx: Float, my: Float): Pair<Float, Float> = frameToVUv(mx, 1f - my)
  val o = toUv(0f, 0f)
  val bx = toUv(1f, 0f)
  val cy = toUv(0f, 1f)
  val b0 = bx.first - o.first; val b1 = bx.second - o.second
  val c0 = cy.first - o.first; val c1 = cy.second - o.second
  val det = b0 * c1 - b1 * c0
  if (kotlin.math.abs(det) < 1e-9f) return floatArrayOf(1f, 0f, 0f, 1f, 0f, 0f)
  val invDet = 1f / det
  // Inverse of [B C]: [ (c1, -c0), (-b1, b0) ] / det
  return floatArrayOf(c1 * invDet, -c0 * invDet, -b1 * invDet, b0 * invDet, o.first, o.second)
}

/** Upright (container-rotated) frame size of [clip] in source pixels; falls back to the viewport. */
internal fun faceUprightSize(clip: VideoClip, width: Int, height: Int): Pair<Float, Float> {
  val nat = ((if (clip.isVideo) clip.naturalRotation else 0) % 360 + 360) % 360
  val rawW = (if (clip.width > 0) clip.width else width).toFloat()
  val rawH = (if (clip.height > 0) clip.height else height).toFloat()
  return if (nat == 90 || nat == 270) rawH to rawW else rawW to rawH
}
