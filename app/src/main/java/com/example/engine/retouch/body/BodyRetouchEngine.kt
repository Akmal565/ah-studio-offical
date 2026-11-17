package com.example.engine.retouch.body

import com.ahstudio.face.core.Vec2
import com.ahstudio.face.deformation.WarpOp
import com.ahstudio.face.deformation.WarpType
import com.example.engine.effects.BodyReshapeParams

/**
 * Body Retouch engine.
 *
 * Reuses the project's existing body infrastructure per the no-duplicate-engines rule:
 *  - The five full-torso channels run through the existing [BodyWarpStage]
 *    (BodyWarpRegistry.paramsFor) - the same mesh-pull engine the Body Effects panel uses.
 *  - The pose-anchored tools (neck, hips, arms, legs, height, posture, shoulders) become additional
 *    warp ops computed from REAL BlazePose landmarks and executed by the same FaceWarpPass
 *    the face sculpt uses (it is a generic radial warp over the frame texture).
 *
 * Everything scales with pose confidence so a half-detected body cannot be squeezed hard.
 */
object BodyRetouchEngine {

  data class BodyPlan(val warpChannels: BodyReshapeParams?, val extraOps: List<WarpOp>)

  fun build(
    params: Map<String, Float>,
    pose: com.example.engine.effects.BodyPose?,
    customStrokes: List<com.example.engine.retouch.state.RetouchStroke> = emptyList(),
    customStrength: Float = 0f,
  ): BodyPlan {
    fun v(id: String): Float = params[id] ?: 0f

    // 1) Channels handled by the existing BodyWarpStage (positive = widen shoulders).
    val reshape = v("body_slim").coerceIn(0f, 1f)
    val waist = v("waist").coerceIn(0f, 1f)
    val legs = v("leg_length").coerceIn(0f, 1f)
    val shouldersRaw = v("shoulders")
    val proportions = v("body_proportion").coerceIn(0f, 1f)
    val channels = BodyReshapeParams(
      reshape = reshape,
      waist = waist,
      legs = legs,
      // The tool is signed: widen (+) rides the existing channel, narrow (-) becomes pushes.
      shoulders = shouldersRaw.coerceAtLeast(0f),
      proportions = proportions,
    ).takeIf {
      it.isActive() || v("curve") > 0.001f || shouldersRaw < -0.001f
    }

    // 2) Curve tool feeds the waist/hip differential through the same channels.
    val curve = v("curve")
    val curveChannels = if (curve > 0.001f && channels != null) {
      channels.copy(waist = (channels.waist + curve * 0.5f).coerceAtMost(1f))
    } else channels

    // 3) Pose-anchored ops (need a real pose; honestly skip when none is detected).
    val ops = ArrayList<WarpOp>()
    if (pose != null) {
      val conf = pose.confidence.coerceIn(0f, 1f)
      if (conf > 0.25f) {
        val ls = pose.leftShoulder; val rs = pose.rightShoulder
        val lh = pose.leftHip; val rh = pose.rightHip
        val le = pose.leftElbow; val re = pose.rightElbow
        val nose = pose.nose

        // Arm slim: lateral pushes toward the arm axis (shoulder->elbow).
        val armSlim = v("arm_slim")
        if (armSlim > 0.001f && ls != null && le != null) {
          armOps(ops, ls, le, armSlim * conf)
        }
        if (armSlim > 0.001f && rs != null && re != null) {
          armOps(ops, rs, re, armSlim * conf)
        }
        // Arm shape (signed): curvature along the arm segment.
        val armShape = v("arm_shape")
        if (abs(armShape) > 0.001f && ls != null && le != null) {
          val mid = Vec2((ls.x + le.x) * 0.5f, (ls.y + le.y) * 0.5f)
          ops += WarpOp(WarpType.PUSH, mid, segLen(ls, le) * 0.45f, abs(armShape) * 0.03f * conf,
            Vec2(if (armShape > 0) 1f else -1f, 0f))
        }
        // Neck: push at the jaw->shoulder midpoint.
        val neck = v("neck")
        if (abs(neck) > 0.001f && nose != null && ls != null && rs != null) {
          val shoulderMid = Vec2((ls.x + rs.x) * 0.5f, (ls.y + rs.y) * 0.5f)
          val neckMid = Vec2((nose.x + shoulderMid.x) * 0.5f, (nose.y + shoulderMid.y) * 0.5f)
          ops += WarpOp(WarpType.PUSH, neckMid, segLen(nose, shoulderMid) * 0.5f,
            abs(neck) * 0.03f * conf, Vec2(0f, if (neck > 0) 1f else -1f))
        }
        // Hips (signed): width at the hip line.
        val hip = v("hip")
        if (abs(hip) > 0.001f && lh != null && rh != null) {
          val dir = if (hip > 0) 1f else -1f // positive narrows
          ops += WarpOp(WarpType.SLIM_LATERAL, lh, segLen(lh, rh) * 0.7f, abs(hip) * 0.04f * conf, Vec2(-dir, 0f))
          ops += WarpOp(WarpType.SLIM_LATERAL, rh, segLen(lh, rh) * 0.7f, abs(hip) * 0.04f * conf, Vec2(dir, 0f))
        }
        // Leg shape: calf/thigh pushes along the hip->knee segments.
        val legShape = v("leg_shape")
        if (legShape > 0.001f && lh != null && pose.leftKnee != null) {
          val mid = Vec2((lh.x + pose.leftKnee.x) * 0.5f, (lh.y + pose.leftKnee.y) * 0.5f)
          ops += WarpOp(WarpType.SLIM_LATERAL, mid, segLen(lh, pose.leftKnee) * 0.4f, legShape * 0.035f * conf, Vec2(1f, 0f))
        }
        if (legShape > 0.001f && rh != null && pose.rightKnee != null) {
          val mid = Vec2((rh.x + pose.rightKnee.x) * 0.5f, (rh.y + pose.rightKnee.y) * 0.5f)
          ops += WarpOp(WarpType.SLIM_LATERAL, mid, segLen(rh, pose.rightKnee) * 0.4f, legShape * 0.035f * conf, Vec2(-1f, 0f))
        }
        // Height adjustment lengthens the visible leg line with small, pose-local downward
        // pulls at knees/ankles. It is only emitted for tracked joints; no screen-fixed guess.
        val height = v("height_adjust")
        if (height > 0.001f) {
          fun lengthen(knee: Vec2?, ankle: Vec2?) {
            if (knee == null || ankle == null) return
            val segment = segLen(knee, ankle).coerceAtLeast(0.01f)
            ops += WarpOp(WarpType.PUSH, knee, segment * 0.72f, height * 0.018f * conf, Vec2(0f, 1f))
            ops += WarpOp(WarpType.PUSH, ankle, segment * 0.55f, height * 0.025f * conf, Vec2(0f, 1f))
          }
          lengthen(pose.leftKnee, pose.leftAnkle)
          lengthen(pose.rightKnee, pose.rightAnkle)
        }
        // Posture: level the shoulder line by rotating pushes at the lower shoulder.
        val posture = v("posture")
        if (posture > 0.001f && ls != null && rs != null) {
          val dy = rs.y - ls.y
          val dx = rs.x - ls.x
          if (abs(dy) > 0.004f && abs(dx) > 0.004f) {
            val lower = if (dy > 0) rs else ls
            ops += WarpOp(WarpType.PUSH, lower, segLen(ls, rs) * 0.8f, posture * 0.03f * conf, Vec2(0f, if (dy > 0) -1f else 1f))
          }
        }
        // Shoulder slope (signed).
        val slope = v("shoulder_adjust")
        if (abs(slope) > 0.001f && ls != null && rs != null) {
          val dir = if (slope > 0) -1f else 1f
          ops += WarpOp(WarpType.PUSH, ls, segLen(ls, rs) * 0.55f, abs(slope) * 0.028f * conf, Vec2(0f, dir))
          ops += WarpOp(WarpType.PUSH, rs, segLen(ls, rs) * 0.55f, abs(slope) * 0.028f * conf, Vec2(0f, dir))
        }
        // Narrow shoulders (negative side of the signed tool): inward pushes at the shoulder points.
        if (shouldersRaw < -0.001f && ls != null && rs != null) {
          val s = -shouldersRaw
          ops += WarpOp(WarpType.SLIM_LATERAL, ls, segLen(ls, rs) * 0.6f, s * 0.04f * conf, Vec2(1f, 0f))
          ops += WarpOp(WarpType.SLIM_LATERAL, rs, segLen(ls, rs) * 0.6f, s * 0.04f * conf, Vec2(-1f, 0f))
        }
      }
    }
    // Custom reshape strokes: user-placed push handles. Each stroke polyline becomes a series of
    // PUSH ops along its drawing direction - a real directional warp handle. These are
    // user-drawn, NOT pose-anchored, so they apply regardless of pose confidence.
    if (customStrength > 0.001f) {
      customStrokesToOps(ops, customStrokes, customStrength)
    }
    return BodyPlan(curveChannels, ops)
  }

  /** Converts painted reshape strokes into directional PUSH warp ops (frame-normalized space). */
  private fun customStrokesToOps(ops: MutableList<WarpOp>, strokes: List<com.example.engine.retouch.state.RetouchStroke>, strength: Float) {
    for (stroke in strokes) {
      if (!stroke.isValid()) continue
      val pts = stroke.points
      var i = 0
      while (i + 3 < pts.size) {
        val x0 = pts[i]; val y0 = pts[i + 1]
        val x1 = pts[i + 2]; val y1 = pts[i + 3]
        val dx = x1 - x0; val dy = y1 - y0
        val len = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
        if (len > 1e-4f) {
          val cx = (x0 + x1) * 0.5f
          val cy = (y0 + y1) * 0.5f
          val r = (stroke.radius * 1.8f).coerceAtLeast(0.02f)
          ops += WarpOp(
            WarpType.PUSH, Vec2(cx, cy), r,
            strength * 0.03f,
            Vec2(dx / len, dy / len),
          )
        }
        i += 2
      }
    }
  }

  /** 3 push pairs along the upper-arm segment, pulling content toward the axis. */
  private fun armOps(ops: MutableList<WarpOp>, shoulder: Vec2, elbow: Vec2, strength: Float) {
    val len = segLen(shoulder, elbow).coerceAtLeast(0.01f)
    val dirX = ((elbow.x - shoulder.x) / len)
    val normal = Vec2(-dirX, ((elbow.y - shoulder.y) / len))
    // Pull both sides of the arm toward its axis.
    for (t in listOf(0.3f, 0.55f, 0.8f)) {
      val px = shoulder.x + (elbow.x - shoulder.x) * t
      val py = shoulder.y + (elbow.y - shoulder.y) * t
      val r = len * 0.32f
      ops += WarpOp(WarpType.SLIM_LATERAL, Vec2(px + normal.x * r * 0.6f, py + normal.y * r * 0.6f), r, strength * 0.035f, Vec2(-normal.x, -normal.y))
      ops += WarpOp(WarpType.SLIM_LATERAL, Vec2(px - normal.x * r * 0.6f, py - normal.y * r * 0.6f), r, strength * 0.035f, Vec2(normal.x, normal.y))
    }
  }

  private fun segLen(a: Vec2, b: Vec2): Float = kotlin.math.hypot(a.x - b.x, a.y - b.y)
  private fun abs(v: Float): Float = kotlin.math.abs(v)
}
