package com.example.engine.composition.gpu

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import com.ahstudio.face.core.Vec2
import com.ahstudio.face.deformation.FaceWarpMapper
import com.example.engine.effects.BodyPose
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * PURE trail / particle math for the pose-overlay Body Effects. No Android or GL types beyond
 * the pose model, so the JVM test harness can prove preview/export determinism: the same
 * (history, time) inputs always produce the same points / particles.
 */
object BodyPoseCanvasMath {

  /** One trail sample: tracking timestamp + landmark position in upright normalized space. */
  data class TrailPoint(val tUs: Long, val x: Float, val y: Float)

  /**
   * Trail of [BodyPoseOverlaySpec]-anchored landmark movement over [windowUs], oldest first.
   * Points are only emitted for poses that actually carry an anchor (no invented positions),
   * and anything older than [nowUs] - [windowUs] is dropped (stale trails clear on seeks).
   */
  fun trailPoints(
    history: List<Pair<Long, BodyPose>>,
    windowUs: Long,
    nowUs: Long,
    anchor: (BodyPose) -> Vec2?,
  ): List<TrailPoint> {
    if (history.isEmpty()) return emptyList()
    val cutoff = nowUs - windowUs
    return history.asSequence()
      .filter { (t, _) -> t in cutoff..nowUs }
      .mapNotNull { (t, pose) ->
        val p = anchor(pose) ?: return@mapNotNull null
        TrailPoint(t, p.x, p.y)
      }
      .sortedBy { it.tUs }
      .toList()
  }

  /** One deterministic particle: position, velocity, birth time and visual size. */
  data class Particle(
    val x: Float,
    val y: Float,
    val vx: Float,
    val vy: Float,
    val bornUs: Long,
    val sizePx: Float,
    val phase: Float,
  ) {
    /** Position at [timeUs] — a pure function, so preview and export agree frame for frame. */
    fun positionAt(timeUs: Long): Pair<Float, Float> {
      val ageSec = ((timeUs - bornUs).coerceAtLeast(0L)) / 1_000_000f
      val swirl = phase + ageSec * SWIRL_RATE
      return (x + vx * ageSec + cos(swirl) * SWIRL_R) to (y + vy * ageSec + sin(swirl) * SWIRL_R)
    }

    /** 0..1 remaining life at [timeUs] (<= 0 means expired). */
    fun lifeAt(timeUs: Long, lifetimeUs: Long): Float =
      1f - (timeUs - bornUs).toFloat() / lifetimeUs.toFloat()
  }

  const val SWIRL_RATE = 5.2f
  const val SWIRL_R = 0.004f

  /**
   * Particles for [nowUs] emitted from the tracked landmark's movement: every history sample
   * within its lifetime emits ONE particle with a hash-seeded velocity. The function depends
   * ONLY on (history, nowUs) — no hidden mutable state — so the same timeline position renders
   * the same particles in preview and export.
   */
  fun particles(
    history: List<Pair<Long, BodyPose>>,
    nowUs: Long,
    lifetimeUs: Long,
    anchor: (BodyPose) -> Vec2?,
  ): List<Particle> {
    if (history.isEmpty()) return emptyList()
    val out = ArrayList<Particle>(history.size)
    for ((t, pose) in history) {
      val age = nowUs - t
      if (age < 0 || age > lifetimeUs) continue
      val p = anchor(pose) ?: continue
      val seed = (t.hashCode() xor pose.hashCode())
      val dir = hashUnit(seed)
      val speed = 0.05f + hashFraction(seed xor 0x9E3779B9.toInt()) * 0.08f
      out += Particle(
        x = p.x,
        y = p.y,
        vx = dir.first * speed,
        vy = dir.second * speed - 0.03f,
        bornUs = t,
        sizePx = 5f + hashFraction(seed xor 0x517CC1B7) * 9f,
        phase = hashFraction(seed xor 0x2545F491) * 6.2831855f,
      )
    }
    return out
  }

  /** Deterministic unit vector from an int seed (splitmix-style avalanche). */
  fun hashUnit(seed: Int): Pair<Float, Float> {
    var z = seed
    z += 0x6D2B79F5.toInt()
    var x = z
    x = x xor (x ushr 16); x *= 0x7FEB352D; x = x xor (x ushr 15); x *= 0x846CA68B.toInt(); x = x xor (x ushr 16)
    var y = z * 0x9E3779B9.toInt()
    y = y xor (y ushr 16); y *= 0x7FEB352D; y = y xor (y ushr 15); y *= 0x846CA68B.toInt(); y = y xor (y ushr 16)
    val fx = (x and 0xFFFF) / 32768f - 1f
    val fy = (y and 0xFFFF) / 32768f - 1f
    val len = hypot(fx, fy).coerceAtLeast(1e-4f)
    return (fx / len) to (fy / len)
  }

  /** Deterministic 0..1 fraction from an int seed. */
  fun hashFraction(seed: Int): Float {
    var x = seed
    x = x xor (x ushr 16); x *= 0x7FEB352D; x = x xor (x ushr 15); x *= 0x846CA68B.toInt(); x = x xor (x ushr 16)
    return (x and 0xFFFF) / 65535f
  }
}

/**
 * Draws the pose-based Body Effects (Skeleton Overlay / Neon Skeleton / Pose Trails / Body
 * Particle Trail) onto the compositor's overlay canvas.
 *
 * Everything is drawn from ACTUAL BlazePose results supplied by the caller (the renderer pulls
 * the current pose + history from the tracking subsystem); landmarks that were not detected are
 * simply not drawn. Landmarks are mapped from upright source space through the clip placement,
 * so overlays follow rotation, crop, flips and keyframes exactly like the body warp does.
 */
class BodyPoseCanvasStage {

  private data class Mapped(val joints: List<Vec2?>, val px: Float, val torso: Float) {
    /** Detected eye landmarks mapped to viewport px (indices 13/14 of the joint list). */
    val leftEye: Vec2? get() = joints.getOrNull(13)
    val rightEye: Vec2? get() = joints.getOrNull(14)
  }

  private val bonePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
  private val jointPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
  private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
  private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
  private val particlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

  /** One draw request the renderer prepared from committed/draft state. */
  data class Draw(
    val kind: com.example.engine.effects.master.BodyPoseOverlayKind,
    val colorArgb: Long,
    val intensity: Float,
    val pose: BodyPose,
    val history: List<Pair<Long, BodyPose>>,
    val nowUs: Long,
    val placement: FaceWarpMapper.Placement,
    val confidenceGate: Float,
  )

  fun render(canvas: Canvas, draws: List<Draw>, width: Int, height: Int) {
    if (draws.isEmpty() || width <= 0 || height <= 0) return
    for (draw in draws) {
      if (draw.pose.confidence < draw.confidenceGate) continue
      val mapped = mapPose(draw) ?: continue
      when (draw.kind) {
        com.example.engine.effects.master.BodyPoseOverlayKind.SKELETON ->
          drawSkeleton(canvas, draw, mapped)
        com.example.engine.effects.master.BodyPoseOverlayKind.NEON_SKELETON -> {
          drawSkeleton(canvas, draw, mapped, neon = true)
        }
        com.example.engine.effects.master.BodyPoseOverlayKind.POSE_TRAIL ->
          drawTrail(canvas, draw, width, height)
        com.example.engine.effects.master.BodyPoseOverlayKind.PARTICLE_TRAIL ->
          drawParticles(canvas, draw, width, height)
        com.example.engine.effects.master.BodyPoseOverlayKind.FLAME_EYES ->
          drawFlameEyes(canvas, draw, mapped)
        com.example.engine.effects.master.BodyPoseOverlayKind.LIGHTNING_EYES ->
          drawLightningEyes(canvas, draw, mapped)
        com.example.engine.effects.master.BodyPoseOverlayKind.BUTTERFLY_DREAMS ->
          drawButterflyDreams(canvas, draw, mapped, width, height)
        com.example.engine.effects.master.BodyPoseOverlayKind.STREAMER_STROKE ->
          drawStreamerStroke(canvas, draw, width, height)
        com.example.engine.effects.master.BodyPoseOverlayKind.STRUCK ->
          drawStruck(canvas, draw, mapped, width, height)
      }
    }
  }

  // -------------------------------------------------------------------------------------------
  // Mapping (upright source 0..1 -> viewport px, same maths as the body warp)
  // -------------------------------------------------------------------------------------------

  private fun mapPose(draw: Draw): Mapped? {
    val p = draw.pose
    val joints = listOf(
      p.nose, p.leftShoulder, p.rightShoulder, p.leftElbow, p.rightElbow, p.leftWrist, p.rightWrist,
      p.leftHip, p.rightHip, p.leftKnee, p.rightKnee, p.leftAnkle, p.rightAnkle,
      // Eyes ride at the END of the list so every bone index above stays stable.
      p.leftEye, p.rightEye
    )
    val mapped = joints.map { it?.let { lm -> FaceWarpMapper.pointToViewportPx(draw.placement, lm) } }
    if (mapped.all { it == null }) return null
    val hips = listOfNotNull(mapped[7], mapped[8])
    val shoulders = listOfNotNull(mapped[1], mapped[2])
    val torso = if (hips.size == 2 && shoulders.size == 2) {
      hypot(
        ((hips[0].x + hips[1].x) - (shoulders[0].x + shoulders[1].x)) / 2f,
        ((hips[0].y + hips[1].y) - (shoulders[0].y + shoulders[1].y)) / 2f
      ).coerceAtLeast(24f)
    } else {
      0f
    }
    // A stable per-draw scale for stroke widths: torso height when measurable, else 12% of the
    // frame diagonal distance between shoulders, else 6% of the frame height.
    val px = when {
      torso > 0f -> torso
      shoulders.size == 2 -> (hypot(shoulders[0].x - shoulders[1].x, shoulders[0].y - shoulders[1].y) * 1.6f).coerceAtLeast(32f)
      else -> 0f
    }
    return Mapped(mapped, px, torso)
  }

  // -------------------------------------------------------------------------------------------
  // Skeleton / Neon Skeleton
  // -------------------------------------------------------------------------------------------

  /** Bone connections by joint index (see [mapPose] order). Only fully detected bones are drawn. */
  private val bones = listOf(
    1 to 2,   // shoulders
    1 to 7,   // left shoulder -> left hip
    2 to 8,   // right shoulder -> right hip
    7 to 8,   // hips
    1 to 3, 3 to 5,   // left arm
    2 to 4, 4 to 6,   // right arm
    7 to 9, 9 to 10,  // left leg
    8 to 11, 11 to 12, // right leg
  )

  private fun drawSkeleton(canvas: Canvas, draw: Draw, mapped: Mapped, neon: Boolean = false) {
    val color = draw.colorArgb.toInt()
    val alpha = (draw.intensity.coerceIn(0f, 1f) * 255f).toInt().coerceIn(0, 255)
    val j = mapped.joints
    val stroke = (if (mapped.px > 0f) mapped.px * 0.055f else mapped.torso * 0.05f).coerceIn(2.5f, 14f)
    val spineMid = mid(j[1], j[2]) ?: mid(j[7], j[8])

    // Neck bone: shoulders mid -> nose (head indicator) — real landmarks only.
    val bonesToDraw = if (spineMid != null && j[0] != null) bones + Pair(-1, 0) else bones

    fun at(index: Int): Vec2? = if (index == -1) spineMid else j.getOrNull(index)

    if (neon) {
      // Neon treatment: wide soft glow stroke under a bright core stroke.
      glowPaint.color = color
      glowPaint.alpha = (alpha * 0.32f).toInt().coerceIn(0, 255)
      glowPaint.strokeWidth = stroke * 3.4f
      glowPaint.maskFilter = android.graphics.BlurMaskFilter(stroke * 1.2f, android.graphics.BlurMaskFilter.Blur.NORMAL)
      bonePaint.maskFilter = null
    } else {
      bonePaint.maskFilter = null
    }
    bonePaint.color = color
    bonePaint.alpha = alpha
    bonePaint.strokeWidth = stroke
    bonePaint.strokeCap = Paint.Cap.ROUND

    for ((a, b) in bonesToDraw) {
      val pa = at(a) ?: continue
      val pb = at(b) ?: continue
      if (neon) canvas.drawLine(pa.x, pa.y, pb.x, pb.y, glowPaint)
      canvas.drawLine(pa.x, pa.y, pb.x, pb.y, bonePaint)
    }

    // Joints: dots on every detected landmark.
    val dotR = stroke * 0.9f
    jointPaint.color = color
    jointPaint.alpha = alpha
    if (neon) {
      jointPaint.maskFilter = android.graphics.BlurMaskFilter(stroke * 0.8f, android.graphics.BlurMaskFilter.Blur.NORMAL)
    } else {
      jointPaint.maskFilter = null
    }
    for (pt in j) {
      pt ?: continue
      canvas.drawCircle(pt.x, pt.y, dotR, jointPaint)
    }
    jointPaint.maskFilter = null
  }

  private fun mid(a: Vec2?, b: Vec2?): Vec2? {
    if (a == null || b == null) return null
    return Vec2((a.x + b.x) / 2f, (a.y + b.y) / 2f)
  }

  // -------------------------------------------------------------------------------------------
  // Pose Trails
  // -------------------------------------------------------------------------------------------

  private fun drawTrail(canvas: Canvas, draw: Draw, width: Int, height: Int) {
    val spec = com.example.engine.effects.master.BodyPoseOverlaySpec
    val points = BodyPoseCanvasMath.trailPoints(
      draw.history, spec.TRAIL_WINDOW_US, draw.nowUs
    ) { pose -> com.example.engine.effects.master.BodyPoseOverlaySpec.trailAnchor(pose) }
    if (points.size < 2) return
    val mapped = points.map {
      FaceWarpMapper.pointToViewportPx(draw.placement, Vec2(it.x, it.y))
    }
    val color = draw.colorArgb.toInt()
    val maxR = (width.coerceAtLeast(height) * 0.012f).coerceIn(3f, 14f)
    for (i in 1 until mapped.size) {
      val t = i.toFloat() / (mapped.size - 1)
      val fade = (t * draw.intensity).coerceIn(0f, 1f)
      dotPaint.color = color
      dotPaint.alpha = (fade * fade * 230f).toInt().coerceIn(0, 255)
      val r = maxR * (0.25f + 0.75f * t)
      canvas.drawCircle(mapped[i].x, mapped[i].y, r, dotPaint)
      if (i > 0) {
        dotPaint.alpha = (fade * 90f).toInt().coerceIn(0, 255)
        dotPaint.strokeWidth = r * 0.8f
        dotPaint.style = Paint.Style.STROKE
        canvas.drawLine(mapped[i - 1].x, mapped[i - 1].y, mapped[i].x, mapped[i].y, dotPaint)
        dotPaint.style = Paint.Style.FILL
      }
    }
  }

  // -------------------------------------------------------------------------------------------
  // Body Particle Trail
  // -------------------------------------------------------------------------------------------

  private fun drawParticles(canvas: Canvas, draw: Draw, width: Int, height: Int) {
    val spec = com.example.engine.effects.master.BodyPoseOverlaySpec
    val particles = BodyPoseCanvasMath.particles(
      draw.history, draw.nowUs, spec.PARTICLE_LIFETIME_US
    ) { pose -> com.example.engine.effects.master.BodyPoseOverlaySpec.trailAnchor(pose) }
    if (particles.isEmpty()) return
    val color = draw.colorArgb.toInt()
    for (particle in particles) {
      val life = particle.lifeAt(draw.nowUs, spec.PARTICLE_LIFETIME_US)
      if (life <= 0f) continue
      val (nx, ny) = particle.positionAt(draw.nowUs)
      val vpx = FaceWarpMapper.pointToViewportPx(draw.placement, Vec2(nx.coerceIn(0f, 1f), ny.coerceIn(0f, 1f)))
      val alpha = (life * draw.intensity * 220f).toInt().coerceIn(0, 255)
      particlePaint.shader = RadialGradient(
        vpx.x, vpx.y, particle.sizePx * 2f,
        fade(color, alpha), transparent(color), Shader.TileMode.CLAMP
      )
      canvas.drawCircle(vpx.x, vpx.y, particle.sizePx * 2f, particlePaint)
      particlePaint.shader = null
    }
  }

  private fun fade(color: Int, alpha: Int): Int =
    (alpha.coerceIn(0, 255) shl 24) or (color and 0x00FFFFFF)

  private fun transparent(color: Int): Int = color and 0x00FFFFFF

  // -------------------------------------------------------------------------------------------
  // Flame Eyes — flames anchored on the DETECTED eye landmarks (nothing drawn without them)
  // -------------------------------------------------------------------------------------------

  private fun drawFlameEyes(canvas: Canvas, draw: Draw, mapped: Mapped) {
    val color = draw.colorArgb.toInt()
    val eyes = listOfNotNull(mapped.leftEye, mapped.rightEye)
    if (eyes.isEmpty()) return
    val span = if (mapped.leftEye != null && mapped.rightEye != null) {
      hypot(mapped.leftEye!!.x - mapped.rightEye!!.x, mapped.leftEye!!.y - mapped.rightEye!!.y)
    } else {
      mapped.px.coerceAtLeast(48f) * 0.22f
    }
    val flameW = (span * 0.42f).coerceIn(4f, 46f)
    val flameH = (span * 1.5f).coerceIn(12f, 150f)
    val tSec = draw.nowUs / 1_000_000f
    val alpha = (draw.intensity.coerceIn(0f, 1f) * 235f).toInt().coerceIn(0, 255)
    for ((eyeIndex, eye) in eyes.withIndex()) {
      // 3 tongue layers per eye; each layer is a column of shrinking circles with a lateral
      // wobble that is a deterministic function of (layer, eye, time).
      for (layer in 0 until 3) {
        val layerScale = 1f - layer * 0.3f
        val seed = (eyeIndex * 31 + layer * 7)
        val steps = 7
        for (s in 0 until steps) {
          val up = s.toFloat() / (steps - 1)
          val wobble = sin(tSec * (9f + layer * 2.3f) + seed + up * 5.2f) * flameW * 0.22f * up
          val r = flameW * 0.5f * layerScale * (1f - up * 0.75f)
          val cx = eye.x + wobble
          val cy = eye.y - up * flameH * layerScale
          val heat = up * 0.75f + 0.25f
          val a = (alpha * (1f - up * 0.55f) * (1f - layer * 0.28f)).toInt().coerceIn(0, 255)
          particlePaint.shader = RadialGradient(
            cx, cy, r * 2.2f,
            fade(heatColor(color, heat), a),
            transparent(color),
            Shader.TileMode.CLAMP
          )
          canvas.drawCircle(cx, cy, r * 2.2f, particlePaint)
          particlePaint.shader = null
        }
      }
      // Bright core right at the eye.
      dotPaint.color = fade(heatColor(color, 1f), (alpha * 0.9f).toInt())
      canvas.drawCircle(eye.x, eye.y, flameW * 0.28f, dotPaint)
    }
  }

  /** Shifts [color] toward yellow/white as [heat] rises — keeps the preset colour as the base. */
  private fun heatColor(color: Int, heat: Float): Int {
    val r = (color shr 16 and 0xFF)
    val g = (color shr 8 and 0xFF)
    val b = (color and 0xFF)
    val h = heat.coerceIn(0f, 1f)
    val nr = (r + (255 - r) * h * 0.85f).toInt().coerceIn(0, 255)
    val ng = (g + (255 - g) * h * 0.65f).toInt().coerceIn(0, 255)
    val nb = (b * (1f - h * 0.8f)).toInt().coerceIn(0, 255)
    return (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
  }

  // -------------------------------------------------------------------------------------------
  // Lightning Eyes — jagged bolts flickering around the detected eye landmarks
  // -------------------------------------------------------------------------------------------

  private fun drawLightningEyes(canvas: Canvas, draw: Draw, mapped: Mapped) {
    val color = draw.colorArgb.toInt()
    val eyes = listOfNotNull(mapped.leftEye, mapped.rightEye)
    if (eyes.isEmpty()) return
    val span = if (mapped.leftEye != null && mapped.rightEye != null) {
      hypot(mapped.leftEye!!.x - mapped.rightEye!!.x, mapped.leftEye!!.y - mapped.rightEye!!.y)
    } else {
      mapped.px.coerceAtLeast(48f) * 0.22f
    }
    val boltLen = (span * 1.15f).coerceIn(10f, 130f)
    val alpha = (draw.intensity.coerceIn(0f, 1f) * 240f).toInt().coerceIn(0, 255)
    // Flicker bucket: ~11 bolts per second, each bucket a DIFFERENT deterministic bolt.
    val bucket = draw.nowUs / 90_000L
    for ((eyeIndex, eye) in eyes.withIndex()) {
      val bolts = 2
      for (b in 0 until bolts) {
        val seed = (bucket.toInt() * 7919 + eyeIndex * 131 + b * 17)
        val baseAngle = -1.5707964f + // roughly upward
          (BodyPoseCanvasMath.hashFraction(seed) - 0.5f) * 2.4f
        val pts = lightningPath(eye, baseAngle, boltLen * (0.75f + 0.5f * BodyPoseCanvasMath.hashFraction(seed xor 99)), segments = 6, seed = seed)
        if (pts.size < 2) continue
        val a = (alpha * (0.45f + 0.55f * BodyPoseCanvasMath.hashFraction(seed xor 7))).toInt().coerceIn(0, 255)
        glowPaint.color = fade(color, (a * 0.4f).toInt().coerceIn(0, 255))
        glowPaint.strokeWidth = (span * 0.14f).coerceIn(3f, 12f)
        glowPaint.maskFilter = android.graphics.BlurMaskFilter(glowPaint.strokeWidth, android.graphics.BlurMaskFilter.Blur.NORMAL)
        bonePaint.color = fade(0xFFFFFFFF.toInt(), a)
        bonePaint.strokeWidth = (span * 0.055f).coerceIn(1.5f, 4.5f)
        bonePaint.strokeCap = Paint.Cap.ROUND
        bonePaint.maskFilter = null
        for (i in 1 until pts.size) {
          canvas.drawLine(pts[i - 1].x, pts[i - 1].y, pts[i].x, pts[i].y, glowPaint)
          canvas.drawLine(pts[i - 1].x, pts[i - 1].y, pts[i].x, pts[i].y, bonePaint)
        }
        glowPaint.maskFilter = null
      }
    }
  }

  /** Deterministic jagged polyline: midpoint jitter from the splitmix hash, no hidden state. */
  private fun lightningPath(start: Vec2, angle: Float, length: Float, segments: Int, seed: Int): List<Vec2> {
    val pts = ArrayList<Vec2>(segments + 1)
    var x = start.x
    var y = start.y
    pts.add(Vec2(x, y))
    val step = length / segments
    for (i in 0 until segments) {
      val jitter = (BodyPoseCanvasMath.hashFraction(seed + i * 977) - 0.5f) * step * 1.15f
      val ang = angle + jitter * 0.55f
      x += cos(ang) * step
      y += sin(ang) * step
      pts.add(Vec2(x, y))
    }
    return pts
  }

  // -------------------------------------------------------------------------------------------
  // Butterfly Dreams — butterflies orbiting the tracked body, deterministic on the clock
  // -------------------------------------------------------------------------------------------

  private fun drawButterflyDreams(canvas: Canvas, draw: Draw, mapped: Mapped, width: Int, height: Int) {
    val color = draw.colorArgb.toInt()
    // Orbit centre: torso mid (shoulders+hips average), else the DETECTED nose — never a fixed
    // screen point (render() already gated on confidence, so a real pose exists here).
    val centre = mid(mid(mapped.joints[1], mapped.joints[2]), mid(mapped.joints[7], mapped.joints[8]))
      ?: mapped.joints[0]
      ?: return
    val orbit = (if (mapped.px > 0f) mapped.px else height * 0.18f).coerceIn(40f, height * 0.5f)
    val tSec = draw.nowUs / 1_000_000f
    val alpha = (draw.intensity.coerceIn(0f, 1f) * 235f).toInt().coerceIn(0, 255)
    val count = 6
    for (i in 0 until count) {
      val seed = i * 1201 + 7
      val dir = BodyPoseCanvasMath.hashUnit(seed)
      val radius = orbit * (0.55f + 0.75f * BodyPoseCanvasMath.hashFraction(seed xor 21))
      val speed = (0.5f + 0.65f * BodyPoseCanvasMath.hashFraction(seed xor 43)) * (if (dir.first >= 0f) 1f else -1f)
      val phase = BodyPoseCanvasMath.hashFraction(seed xor 77) * 6.2831855f
      val ang = phase + tSec * speed
      val rx = radius
      val ry = radius * 0.55f
      val bx = centre.x + cos(ang) * rx + dir.second * orbit * 0.12f
      val by = centre.y + sin(ang) * ry
      if (bx < -40 || bx > width + 40 || by < -40 || by > height + 40) continue
      val size = (orbit * 0.16f * (0.7f + 0.6f * BodyPoseCanvasMath.hashFraction(seed xor 5))).coerceIn(7f, 34f)
      // Wing flap: horizontal squash oscillating on the clock.
      val flap = kotlin.math.abs(cos(tSec * (7f + i) + phase))
      val wingW = size * (0.35f + 0.65f * flap)
      val tint = BodyPoseCanvasMath.hashFraction(seed xor 13)
      val wingColor = heatColor(color, 0.25f + 0.5f * tint)
      val a = (alpha * (0.75f + 0.25f * sin(tSec * 2f + phase))).toInt().coerceIn(0, 255)
      // Left + right wing as ellipses, body as a rounded line.
      bodyPaint.color = fade(wingColor, a)
      canvas.save()
      canvas.translate(bx, by)
      canvas.rotate(kotlin.math.sin(ang) * 18f)
      canvas.drawOval(-wingW, -size * 0.62f, 0f, size * 0.62f, bodyPaint)
      canvas.drawOval(0f, -size * 0.62f, wingW, size * 0.62f, bodyPaint)
      bodyPaint.color = fade(0xFF2B2B2B.toInt(), a)
      canvas.drawRoundRect(-size * 0.06f, -size * 0.8f, size * 0.06f, size * 0.8f, size * 0.06f, size * 0.06f, bodyPaint)
      canvas.restore()
    }
  }

  // -------------------------------------------------------------------------------------------
  // Streamer Stroke — ribbon strokes following the tracked movement trail
  // -------------------------------------------------------------------------------------------

  private fun drawStreamerStroke(canvas: Canvas, draw: Draw, width: Int, height: Int) {
    val spec = com.example.engine.effects.master.BodyPoseOverlaySpec
    val points = BodyPoseCanvasMath.trailPoints(
      draw.history, spec.TRAIL_WINDOW_US, draw.nowUs
    ) { pose -> com.example.engine.effects.master.BodyPoseOverlaySpec.trailAnchor(pose) }
    if (points.size < 2) return
    val color = draw.colorArgb.toInt()
    val alpha = (draw.intensity.coerceIn(0f, 1f) * 240f).toInt().coerceIn(0, 255)
    val mapped = points.map { FaceWarpMapper.pointToViewportPx(draw.placement, Vec2(it.x, it.y)) }
    val baseW = (width.coerceAtLeast(height) * 0.018f).coerceIn(4f, 20f)
    // Three ribbons with phase-offset sinusoidal bows around the trail — like streamers in wind.
    for (ribbon in 0 until 3) {
      val ribbonPhase = ribbon * 2.0944f
      val path = android.graphics.Path()
      var started = false
      for ((i, p) in mapped.withIndex()) {
        val t = i.toFloat() / (mapped.size - 1).coerceAtLeast(1)
        val nx = (if (i + 1 < mapped.size) mapped[i + 1].x - p.x else p.x - mapped[i - 1].x)
        val ny = (if (i + 1 < mapped.size) mapped[i + 1].y - p.y else p.y - mapped[i - 1].y)
        val len = hypot(nx, ny).coerceAtLeast(0.001f)
        val off = sin(t * 9f + draw.nowUs / 180_000_000f + ribbonPhase) * baseW * (0.5f + t * 0.9f)
        val px = p.x + (-ny / len) * off
        val py = p.y + (nx / len) * off
        if (!started) { path.moveTo(px, py); started = true } else path.lineTo(px, py)
      }
      streamerPaint.color = fade(color, (alpha * (1f - ribbon * 0.3f)).toInt().coerceIn(0, 255))
      streamerPaint.strokeWidth = baseW * (1.5f - ribbon * 0.4f)
      streamerPaint.maskFilter = if (ribbon == 0) {
        android.graphics.BlurMaskFilter(streamerPaint.strokeWidth * 0.9f, android.graphics.BlurMaskFilter.Blur.NORMAL)
      } else null
      canvas.drawPath(path, streamerPaint)
      streamerPaint.maskFilter = null
    }
    // Leading dot at the newest point so the stroke reads as anchored to the subject.
    dotPaint.color = fade(0xFFFFFFFF.toInt(), (alpha * 0.8f).toInt().coerceIn(0, 255))
    canvas.drawCircle(mapped.last().x, mapped.last().y, baseW * 0.7f, dotPaint)
  }

  // -------------------------------------------------------------------------------------------
  // Struck — impact burst pulsing at the tracked torso/head anchor
  // -------------------------------------------------------------------------------------------

  private fun drawStruck(canvas: Canvas, draw: Draw, mapped: Mapped, width: Int, height: Int) {
    val color = draw.colorArgb.toInt()
    val anchor = mid(mapped.joints[1], mapped.joints[2]) // chest: shoulder mid
      ?: mapped.joints[0]
      ?: return
    val reach = (if (mapped.px > 0f) mapped.px else height * 0.2f).coerceIn(50f, height * 0.6f)
    val alpha = (draw.intensity.coerceIn(0f, 1f) * 245f).toInt().coerceIn(0, 255)
    // ~1.1s impact cycle, deterministic on the frame timestamp.
    val periodUs = 1_100_000L
    val phase = ((draw.nowUs % periodUs).toFloat() / periodUs.toFloat()).coerceIn(0f, 1f)
    // Ring: expands and fades within the cycle.
    val ringR = reach * (0.25f + 1.15f * phase)
    val ringA = (alpha * (1f - phase) * (1f - phase)).toInt().coerceIn(0, 255)
    glowPaint.color = fade(color, ringA)
    glowPaint.strokeWidth = (reach * 0.09f * (1.4f - phase)).coerceIn(3f, 18f)
    glowPaint.maskFilter = android.graphics.BlurMaskFilter(glowPaint.strokeWidth, android.graphics.BlurMaskFilter.Blur.NORMAL)
    canvas.drawCircle(anchor.x, anchor.y, ringR, glowPaint)
    bonePaint.color = fade(0xFFFFFFFF.toInt(), (ringA * 0.75f).toInt().coerceIn(0, 255))
    bonePaint.strokeWidth = (reach * 0.035f).coerceIn(2f, 6f)
    bonePaint.maskFilter = null
    canvas.drawCircle(anchor.x, anchor.y, ringR, bonePaint)
    glowPaint.maskFilter = null
    // Speed lines: 10 radial strokes punching outward, strongest early in the cycle.
    val lines = 10
    val lineA = (alpha * (1f - phase) * 0.9f).toInt().coerceIn(0, 255)
    for (i in 0 until lines) {
      val seed = i * 3571 + 13
      val ang = 6.2831855f * i / lines + BodyPoseCanvasMath.hashFraction(seed) * 0.5f + phase * 0.35f
      val r0 = ringR * 0.92f
      val r1 = ringR * (1.12f + 0.30f * BodyPoseCanvasMath.hashFraction(seed xor 3))
      bonePaint.color = fade(color, lineA)
      canvas.drawLine(
        anchor.x + cos(ang) * r0, anchor.y + sin(ang) * r0,
        anchor.x + cos(ang) * r1, anchor.y + sin(ang) * r1,
        bonePaint
      )
    }
    // First-instant white impact flash.
    if (phase < 0.18f) {
      val flashA = (alpha * (1f - phase / 0.18f) * 0.85f).toInt().coerceIn(0, 255)
      particlePaint.shader = RadialGradient(
        anchor.x, anchor.y, reach * 0.5f,
        fade(0xFFFFFFFF.toInt(), flashA), transparent(0xFFFFFFFF.toInt()), Shader.TileMode.CLAMP
      )
      canvas.drawCircle(anchor.x, anchor.y, reach * 0.5f, particlePaint)
      particlePaint.shader = null
    }
  }

  /** Wide soft stroke for ribbons/bursts (round caps, no join spikes). */
  private val streamerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    style = Paint.Style.STROKE
    strokeCap = Paint.Cap.ROUND
    strokeJoin = Paint.Join.ROUND
  }

  /** Filled ellipse/brush paint for the butterflies. */
  private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
}
