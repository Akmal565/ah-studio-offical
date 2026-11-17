package com.example.ui.components.animation

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.unit.dp
import com.example.engine.KeyframeInterpolator
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Real 3D projection for animated thumbnails.
 *
 * The four corners of a unit quad are rotated about X/Y/Z, translated in Z and projected with the
 * SAME perspective divide the video renderer uses (w = 1 - z/camera, camera = KeyframeInterpolator.DEFAULT_3D_CAMERA).
 * So a thumbnail that says "Cube Flip" genuinely rotates a face in 3D perspective - it is the same
 * maths the object will follow on the canvas, not a fake 2D wiggle.
 */
object Projection3D {

  private const val CAM = KeyframeInterpolatorCam.CAM

  /** Rotates + projects a unit-quad corner; returns normalized screen offsets in [-1..1]. */
  fun project(x: Float, y: Float, z: Float, rotX: Float, rotY: Float, rotZ: Float): Pair<Float, Float> {
    val ax = Math.toRadians(rotX.toDouble())
    val ay = Math.toRadians(rotY.toDouble())
    val az = Math.toRadians(rotZ.toDouble())
    val cax = cos(ax).toFloat(); val sax = sin(ax).toFloat()
    val cay = cos(ay).toFloat(); val say = sin(ay).toFloat()
    val caz = cos(az).toFloat(); val saz = sin(az).toFloat()
    // Ry * Rx * Rz (same order the renderer applies: Z first, then X, then Y)
    var x1 = x * caz - y * saz
    var y1 = x * saz + y * caz
    val z1 = z
    var y2 = y1 * cax - z1 * sax
    val z2 = y1 * sax + z1 * cax
    var x3 = x1 * cay + z2 * say
    val z3 = -x1 * say + z2 * cay
    val w = 1f - z3 / CAM
    if (abs(w) < 0.05f) return x3 to y2
    return (x3 / w) to (y2 / w)
  }
}

private object KeyframeInterpolatorCam {
  const val CAM = 4f
}

/**
 * Draws one animated 3D thumbnail frame for [presetKey] at loop [progress] 0..1.
 * The quad is drawn with a front face (accent) and a back face (dim) so flips read as real 3D.
 */
fun DrawScope.draw3DPresetFrame(presetKey: String, progress: Float, accent: Color, label2D: Boolean = false) {
  val cx = size.width / 2f
  val cy = size.height / 2f
  val half = size.minDimension * 0.34f
  val t = progress.coerceIn(0f, 1f)
  val kind = KeyframeInterpolator.Anim3DPresets.byKey(presetKey)?.kind
  val dir = if (kind == KeyframeInterpolator.Anim3DPresets.Kind.OUT) 1f else -1f

  var rx = 0f; var ry = 0f; var rz = 0f; var depth = 0f; var alpha = 1f; var scale = 1f
  val ease = 1f - (1f - t) * (1f - t) * (1f - t)
  when (presetKey) {
    "rot_x" -> rx = t * 360f
    "rot_y" -> ry = t * 360f
    "rot_z" -> { rz = t * 360f; ry = sin(t * 6.28f) * 14f }
    "full_spin" -> { rx = t * 240f; ry = t * 360f }
    "rot_360" -> ry = t * 360f
    "multi_axis" -> { rx = sin(t * 6.28f) * 38f; ry = cos(t * 6.28f) * 48f; rz = sin(t * 3.14f) * 10f }
    "barrel_roll" -> { rz = t * 360f; ry = sin(t * 6.28f) * 20f }
    "tilt_3d" -> { rx = sin(t * 6.28f) * 16f; ry = cos(t * 6.28f) * 20f }
    "flip_3d" -> rx = t * 360f
    "in_flip" -> { ry = (1f - ease) * 100f * dir; alpha = 0.25f + 0.75f * ease }
    "in_cube_reveal" -> { ry = (1f - ease) * 90f * dir; depth = -(1f - ease) * 1.1f; alpha = 0.25f + 0.75f * ease }
    "in_card_flip" -> { ry = (1f - ease) * 180f * dir; alpha = 0.2f + 0.8f * ease }
    "in_zoom" -> { depth = -(1f - ease) * 2.2f; alpha = 0.25f + 0.75f * ease }
    "in_persp_zoom" -> { depth = -(1f - ease) * 1.6f; rx = (1f - ease) * 22f; alpha = 0.25f + 0.75f * ease }
    "in_spin" -> { ry = (1f - ease) * 360f * dir; scale = 0.5f + 0.5f * ease; alpha = 0.25f + 0.75f * ease }
    "in_depth_reveal" -> { depth = -(1f - ease) * 3f; alpha = ease }
    "in_pop" -> { scale = 0.3f + 0.7f * ease + sin(ease * 3.14f * 1.5f) * (1f - ease) * 0.18f; depth = -(1f - ease) * 0.8f; alpha = ease }
    "in_fold" -> { rx = (1f - ease) * 85f * dir; alpha = 0.25f + 0.75f * ease }
    "in_unfold" -> { rx = (1f - ease) * 85f * dir; rz = (1f - ease) * 12f; scale = 0.6f + 0.4f * ease; alpha = 0.25f + 0.75f * ease }
    "out_flip" -> { ry = ease * 100f; alpha = 1f - ease }
    "out_cube_collapse" -> { ry = ease * 90f; depth = -ease * 1.1f; alpha = 1f - ease }
    "out_zoom" -> { depth = -ease * 2.2f; alpha = 1f - ease }
    "out_persp_zoom" -> { depth = -ease * 1.6f; rx = ease * 22f; alpha = 1f - ease }
    "out_spin" -> { ry = ease * 360f; scale = 1f - 0.5f * ease; alpha = 1f - ease }
    "out_depth_disappear" -> { depth = -ease * 3f; alpha = 1f - ease }
    "out_fold" -> { rx = ease * 85f; alpha = 1f - ease }
    "out_shrink" -> { depth = -ease * 1.4f; scale = 1f - 0.7f * ease; alpha = 1f - ease }
    "m_float" -> { depth = sin(t * 6.28f) * 0.5f; rx = sin(t * 6.28f) * 7f }
    "m_orbit" -> { ry = cos(t * 6.28f) * 35f; depth = sin(t * 6.28f) * 0.5f }
    "m_swing" -> { rz = sin(t * 6.28f) * 16f; rx = sin(t * 6.28f) * 8f }
    "m_wave" -> { rz = sin(t * 6.28f) * 11f; ry = sin(t * 6.28f) * 8f }
    "m_hover" -> depth = sin(t * 6.28f) * 0.4f
    "m_pendulum" -> rz = sin(t * 6.28f) * 20f
    "m_sway" -> ry = sin(t * 6.28f) * 22f
    "m_bounce" -> { depth = -abs(sin(t * 6.28f)) * 0.6f; rx = abs(sin(t * 6.28f)) * 10f }
    "m_cont_rot" -> ry = t * 360f
    "p_flip" -> ry = sin(t * 6.28f) * 48f
    "p_deep_zoom" -> { depth = sin(t * 6.28f) * 0.9f; scale = 1f + sin(t * 6.28f) * 0.16f }
    "p_vanishing" -> { depth = -t * 1.7f; scale = 1f - 0.16f * t }
    "p_slide" -> { ry = sin(t * 6.28f) * 28f; rz = sin(t * 6.28f) * 6f }
    "p_push" -> { depth = -t * 1.4f; scale = 1f + 0.1f * t }
    "p_pull" -> { depth = -(1f - t) * 1.4f; scale = 1f + 0.1f * (1f - t) }
    "p_tilt" -> { rx = sin(t * 6.28f) * 19f; ry = cos(t * 6.28f) * 25f }
    "p_depth_shift" -> depth = sin(t * 6.28f) * 1.1f
    "c_reveal" -> { ry = sin(t * 6.28f) * 32f; depth = -(1f - cos(t * 6.28f)) * 0.6f }
    "c_camera_push" -> { depth = -sin(t * 6.28f) * 0.8f; scale = 1f + sin(t * 6.28f) * 0.12f }
    "c_orbit" -> { ry = cos(t * 6.28f) * 40f; depth = sin(t * 6.28f) * 0.6f; rz = sin(t * 6.28f) * 6f }
    "c_float_depth" -> { depth = cos(t * 6.28f) * 0.7f; rx = sin(t * 6.28f) * 6f }
    "c_rotation" -> { ry = sin(t * 6.28f) * 26f; rz = sin(t * 6.28f) * 8f }
    "c_layer_sep" -> { depth = sin(t * 6.28f); scale = 1f + cos(t * 6.28f) * 0.05f }
    "c_parallax" -> { ry = sin(t * 6.28f) * 24f; depth = cos(t * 6.28f) * 0.5f }
    "c_depth_trans" -> { depth = -abs(sin(t * 3.14f)) * 1.3f }
  }

  // Project the four corners of the quad (front face z=+0.15, back face z=-0.15 for depth hint).
  val corners = listOf(-1f to -1f, 1f to -1f, 1f to 1f, -1f to 1f)
  val pts = corners.map { (x, y) ->
    val (px, py) = Projection3D.project(x * scale, y * scale, depth, rx, ry, rz)
    Offset(cx + px * half, cy - py * half)
  }
  val backPts = corners.map { (x, y) ->
    val (px, py) = Projection3D.project(x * scale * 0.86f, y * scale * 0.86f, depth - 0.45f, rx, ry, rz)
    Offset(cx + px * half, cy - py * half)
  }

  // Back face (dim) - visible during flips, sells the 3D.
  val backPath = Path().apply {
    moveTo(backPts[0].x, backPts[0].y)
    for (i in 1..3) lineTo(backPts[i].x, backPts[i].y)
    close()
  }
  drawPath(backPath, accent.copy(alpha = 0.18f * alpha))

  // Connecting edges for genuine cube feel when rotated.
  for (i in 0..3) {
    drawLine(
      accent.copy(alpha = 0.25f * alpha),
      pts[i], backPts[i],
      strokeWidth = 1.dp.toPx()
    )
  }

  // Front face.
  val frontPath = Path().apply {
    moveTo(pts[0].x, pts[0].y)
    for (i in 1..3) lineTo(pts[i].x, pts[i].y)
    close()
  }
  drawPath(frontPath, accent.copy(alpha = 0.32f * alpha))
  drawPath(frontPath, accent.copy(alpha = 0.95f * alpha), style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round))
}

/** Composable animated 3D preset thumbnail (real projected quad, continuously animating). */
@Composable
fun ThreeDAnimThumbnail(presetKey: String, accent: Color, modifier: Modifier = Modifier) {
  val infinite = rememberInfiniteTransition(label = "thumb3d")
  val p by infinite.animateFloat(
    initialValue = 0f,
    targetValue = 1f,
    animationSpec = androidx.compose.animation.core.infiniteRepeatable(
      animation = androidx.compose.animation.core.tween(1600, easing = androidx.compose.animation.core.LinearEasing),
      repeatMode = androidx.compose.animation.core.RepeatMode.Restart
    ),
    label = "p3d"
  )
  Canvas(modifier = modifier) {
    draw3DPresetFrame(presetKey, p, accent)
  }
}
