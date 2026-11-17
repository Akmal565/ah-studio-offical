package com.example.engine

import com.example.domain.model.*
import kotlin.math.*

data class InterpolatedClipTransform(
  val scaleX: Float,
  val scaleY: Float,
  val rotation: Float,
  val posX: Float,
  val posY: Float,
  val opacity: Float,
  val volume: Float = 1.0f,
  val blur: Float = 0.0f,
  val brightness: Float = 0.0f,
  val contrast: Float = 1.0f,
  val saturation: Float = 1.0f,
  val effectParam: Float = 0.0f,
  // ---- Real 3D state (perspective pipeline). All zero = exactly the legacy 2D transform. ----
  /** Rotation about the X axis in degrees (tilt toward/away from the viewer). */
  val rotationX: Float = 0f,
  /** Rotation about the Y axis in degrees (turn left/right in perspective). */
  val rotationY: Float = 0f,
  /** Translation along Z in NDC units (negative = deeper into the scene). */
  val depthZ: Float = 0f,
  /** Virtual camera distance for the perspective divide; 0 = disabled (orthographic). */
  val perspective: Float = 0f
) {
  // Legacy / convenience uniform scale
  val scale: Float get() = (scaleX + scaleY) / 2f

  val has3D: Boolean
    get() = rotationX != 0f || rotationY != 0f || depthZ != 0f || perspective != 0f

  constructor(
    scale: Float,
    rotation: Float,
    posX: Float,
    posY: Float,
    opacity: Float
  ) : this(
    scaleX = scale,
    scaleY = scale,
    rotation = rotation,
    posX = posX,
    posY = posY,
    opacity = opacity,
    volume = 1.0f,
    blur = 0.0f,
    brightness = 0.0f,
    contrast = 1.0f,
    saturation = 1.0f,
    effectParam = 0.0f,
    rotationX = 0f,
    rotationY = 0f,
    depthZ = 0f,
    perspective = 0f
  )
}

object KeyframeInterpolator {

  /** Virtual camera distance (NDC units) used by every 3D animation for the perspective divide. */
  const val DEFAULT_3D_CAMERA = 4f

  /**
   * Real 3D animation preset catalog for the Advanced Animation (3D Animations category).
   * Keys are stable strings serialized inside [com.example.domain.model.Clip3DAnimation];
   * the maths lives in [apply3DAnimation] so preview and export stay identical.
   */
  object Anim3DPresets {
    enum class Kind { IN, OUT, LOOP }

    data class Preset(
      val key: String,
      val label: String,
      val subCategory: String,
      val kind: Kind
    )

    const val SUB_ROTATION = "3D Rotation"
    const val SUB_ENTRANCE = "3D Entrance"
    const val SUB_EXIT = "3D Exit"
    const val SUB_MOTION = "3D Motion"
    const val SUB_PERSPECTIVE = "3D Perspective"
    const val SUB_CINEMATIC = "3D Cinematic"

    val ALL: List<Preset> = listOf(
      // 1. 3D Rotation (continuous)
      Preset("rot_x", "3D Rotate X", SUB_ROTATION, Kind.LOOP),
      Preset("rot_y", "3D Rotate Y", SUB_ROTATION, Kind.LOOP),
      Preset("rot_z", "3D Rotate Z", SUB_ROTATION, Kind.LOOP),
      Preset("full_spin", "Full 3D Spin", SUB_ROTATION, Kind.LOOP),
      Preset("rot_360", "360° Rotation", SUB_ROTATION, Kind.LOOP),
      Preset("multi_axis", "Multi-Axis Rotation", SUB_ROTATION, Kind.LOOP),
      Preset("barrel_roll", "3D Barrel Roll", SUB_ROTATION, Kind.LOOP),
      Preset("tilt_3d", "3D Tilt", SUB_ROTATION, Kind.LOOP),
      Preset("flip_3d", "3D Flip", SUB_ROTATION, Kind.LOOP),
      // 2. 3D Entrance
      Preset("in_flip", "3D Flip In", SUB_ENTRANCE, Kind.IN),
      Preset("in_cube_reveal", "Cube Reveal In", SUB_ENTRANCE, Kind.IN),
      Preset("in_card_flip", "Card Flip In", SUB_ENTRANCE, Kind.IN),
      Preset("in_zoom", "3D Zoom In", SUB_ENTRANCE, Kind.IN),
      Preset("in_persp_zoom", "Perspective Zoom In", SUB_ENTRANCE, Kind.IN),
      Preset("in_spin", "3D Spin In", SUB_ENTRANCE, Kind.IN),
      Preset("in_depth_reveal", "Depth Reveal", SUB_ENTRANCE, Kind.IN),
      Preset("in_pop", "3D Pop In", SUB_ENTRANCE, Kind.IN),
      Preset("in_fold", "Fold In", SUB_ENTRANCE, Kind.IN),
      Preset("in_unfold", "3D Unfold In", SUB_ENTRANCE, Kind.IN),
      // 3. 3D Exit
      Preset("out_flip", "3D Flip Out", SUB_EXIT, Kind.OUT),
      Preset("out_cube_collapse", "Cube Collapse", SUB_EXIT, Kind.OUT),
      Preset("out_zoom", "3D Zoom Out", SUB_EXIT, Kind.OUT),
      Preset("out_persp_zoom", "Perspective Zoom Out", SUB_EXIT, Kind.OUT),
      Preset("out_spin", "3D Spin Out", SUB_EXIT, Kind.OUT),
      Preset("out_depth_disappear", "Depth Disappear", SUB_EXIT, Kind.OUT),
      Preset("out_fold", "Fold Out", SUB_EXIT, Kind.OUT),
      Preset("out_shrink", "3D Shrink Away", SUB_EXIT, Kind.OUT),
      // 4. 3D Motion (continuous)
      Preset("m_float", "3D Floating", SUB_MOTION, Kind.LOOP),
      Preset("m_orbit", "3D Orbit", SUB_MOTION, Kind.LOOP),
      Preset("m_swing", "3D Swing", SUB_MOTION, Kind.LOOP),
      Preset("m_wave", "3D Wave", SUB_MOTION, Kind.LOOP),
      Preset("m_hover", "3D Hover", SUB_MOTION, Kind.LOOP),
      Preset("m_pendulum", "3D Pendulum", SUB_MOTION, Kind.LOOP),
      Preset("m_sway", "3D Sway", SUB_MOTION, Kind.LOOP),
      Preset("m_bounce", "3D Bouncing", SUB_MOTION, Kind.LOOP),
      Preset("m_cont_rot", "3D Continuous Rotation", SUB_MOTION, Kind.LOOP),
      // 5. 3D Perspective (continuous)
      Preset("p_flip", "Perspective Flip", SUB_PERSPECTIVE, Kind.LOOP),
      Preset("p_deep_zoom", "Deep Perspective Zoom", SUB_PERSPECTIVE, Kind.LOOP),
      Preset("p_vanishing", "Vanishing Point", SUB_PERSPECTIVE, Kind.LOOP),
      Preset("p_slide", "Perspective Slide", SUB_PERSPECTIVE, Kind.LOOP),
      Preset("p_push", "3D Push Forward", SUB_PERSPECTIVE, Kind.LOOP),
      Preset("p_pull", "3D Pull Back", SUB_PERSPECTIVE, Kind.LOOP),
      Preset("p_tilt", "Perspective Tilt", SUB_PERSPECTIVE, Kind.LOOP),
      Preset("p_depth_shift", "Depth Shift", SUB_PERSPECTIVE, Kind.LOOP),
      // 6. 3D Cinematic (continuous)
      Preset("c_reveal", "Cinematic 3D Reveal", SUB_CINEMATIC, Kind.LOOP),
      Preset("c_camera_push", "Dramatic Camera Push", SUB_CINEMATIC, Kind.LOOP),
      Preset("c_orbit", "3D Camera Orbit", SUB_CINEMATIC, Kind.LOOP),
      Preset("c_float_depth", "Floating Depth", SUB_CINEMATIC, Kind.LOOP),
      Preset("c_rotation", "Cinematic Rotation", SUB_CINEMATIC, Kind.LOOP),
      Preset("c_layer_sep", "3D Layer Separation", SUB_CINEMATIC, Kind.LOOP),
      Preset("c_parallax", "Parallax Reveal", SUB_CINEMATIC, Kind.LOOP),
      Preset("c_depth_trans", "Depth Transition", SUB_CINEMATIC, Kind.LOOP)
    )

    fun byKey(key: String): Preset? = ALL.firstOrNull { it.key == key }
    fun inCategory(subCategory: String): List<Preset> = ALL.filter { it.subCategory == subCategory }
  }

  /**
   * Applies a real 3D animation ([Clip3DAnimation]) on top of the interpolated transform.
   * Runs for EVERY clip type (video/overlay/text/sticker) in both preview and export because
   * all of them go through KeyframeInterpolator. The perspective component is consumed by the
   * GPU renderer (Perspective3D) which produces true foreshortening via the w-divide.
   */
  fun apply3DAnimation(
    base: InterpolatedClipTransform,
    anim: Clip3DAnimation,
    relTimeMs: Long,
    clipDurationMs: Long
  ): InterpolatedClipTransform {
    val preset = Anim3DPresets.byKey(anim.preset) ?: return base
    val dir = if (anim.direction < 0) -1f else 1f
    val k = anim.intensity.coerceIn(0.1f, 3f)
    val dur = anim.durationMs.coerceIn(200L, 60000L)

    var sx = base.scaleX
    var sy = base.scaleY
    var rot = base.rotation
    var px = base.posX
    var py = base.posY
    var op = base.opacity
    var blur = base.blur
    var rotX = 0f
    var rotY = 0f
    var depth = 0f

    fun easeOutCubic(t: Float): Float = 1f - (1f - t).pow(3)
    fun loopPhase(periodMs: Long): Float {
      val p = periodMs.coerceAtLeast(200L)
      return ((relTimeMs % p).toFloat() / p.toFloat()).coerceIn(0f, 1f)
    }

    when (preset.kind) {
      Anim3DPresets.Kind.IN -> {
        if (relTimeMs >= dur) return base
        val e = easeOutCubic((relTimeMs.toFloat() / dur.toFloat()).coerceIn(0f, 1f))
        when (preset.key) {
          "in_flip" -> { rotY += (1f - e) * 100f * dir * k; op *= min(1f, e * 2f) }
          "in_cube_reveal" -> {
            rotY += (1f - e) * 90f * dir * k
            px += (1f - e) * 0.55f * dir * k
            depth -= (1f - e) * 1.1f
            op *= min(1f, e * 1.8f)
          }
          "in_card_flip" -> { rotY += (1f - e) * 180f * dir * k; op *= min(1f, e * 3f) }
          "in_zoom" -> { depth -= (1f - e) * 2.2f * k; op *= min(1f, e * 1.6f) }
          "in_persp_zoom" -> {
            depth -= (1f - e) * 1.6f
            rotX += (1f - e) * 22f * dir * k
            op *= min(1f, e * 1.6f)
          }
          "in_spin" -> {
            rotY += (1f - e) * 360f * dir * k
            sx *= (0.5f + 0.5f * e); sy *= (0.5f + 0.5f * e)
            op *= min(1f, e * 2f)
          }
          "in_depth_reveal" -> { depth -= (1f - e) * 3.0f * k; blur = max(blur, (1f - e) * 0.4f); op *= e }
          "in_pop" -> {
            val s = 0.3f + 0.7f * e + sin(e * PI.toFloat() * 1.5f) * (1f - e) * 0.18f
            sx *= s; sy *= s
            depth -= (1f - e) * 0.8f
            op *= min(1f, e * 2.5f)
          }
          "in_fold" -> { rotX += (1f - e) * 85f * dir * k; py += (1f - e) * 0.25f; op *= min(1f, e * 2f) }
          "in_unfold" -> {
            rotX += (1f - e) * 85f * dir * k
            rot += (1f - e) * 12f * dir * k
            sx *= (0.6f + 0.4f * e); sy *= (0.6f + 0.4f * e)
            op *= min(1f, e * 2f)
          }
        }
      }
      Anim3DPresets.Kind.OUT -> {
        val start = (clipDurationMs - dur).coerceAtLeast(0L)
        if (relTimeMs <= start) return base
        val t = ((relTimeMs - start).toFloat() / (clipDurationMs - start).coerceAtLeast(1L).toFloat()).coerceIn(0f, 1f)
        val e = t * t // exits accelerate
        when (preset.key) {
          "out_flip" -> { rotY += e * 100f * dir * k; op *= (1f - t) }
          "out_cube_collapse" -> {
            rotY += e * 90f * dir * k
            px += e * 0.55f * dir * k
            depth -= e * 1.1f
            op *= (1f - t)
          }
          "out_zoom" -> { depth -= e * 2.2f * k; op *= (1f - t) }
          "out_persp_zoom" -> {
            depth -= e * 1.6f
            rotX += e * 22f * dir * k
            op *= (1f - t)
          }
          "out_spin" -> {
            rotY += e * 360f * dir * k
            sx *= (1f - 0.5f * t); sy *= (1f - 0.5f * t)
            op *= (1f - t)
          }
          "out_depth_disappear" -> { depth -= e * 3.0f * k; blur = max(blur, t * 0.4f); op *= (1f - t) }
          "out_fold" -> { rotX += e * 85f * dir * k; py += e * 0.25f; op *= (1f - t) }
          "out_shrink" -> {
            depth -= e * 1.4f
            sx *= (1f - 0.7f * t); sy *= (1f - 0.7f * t)
            op *= (1f - t)
          }
        }
      }
      Anim3DPresets.Kind.LOOP -> {
        val ms = relTimeMs.toFloat()
        when (preset.key) {
          // ---- 3D Rotation ----
          "rot_x" -> rotX += ms * 0.09f * dir * k
          "rot_y" -> rotY += ms * 0.09f * dir * k
          "rot_z" -> { rot += ms * 0.09f * dir * k; rotY += sin(ms * 0.001f) * 8f * k }
          "full_spin" -> { rotX += ms * 0.06f * dir * k; rotY += ms * 0.09f * dir * k }
          "rot_360" -> {
            val p = loopPhase(dur)
            rotY += p * 360f * dir * k
          }
          "multi_axis" -> {
            rotX += sin(ms * 0.0021f) * 40f * k
            rotY += cos(ms * 0.0017f) * 50f * dir * k
            rot += sin(ms * 0.0013f) * 10f * k
          }
          "barrel_roll" -> { rot += ms * 0.12f * dir * k; rotY += 20f * sin(ms * 0.001f) * k }
          "tilt_3d" -> {
            rotX += sin(ms * 0.0016f) * 14f * k
            rotY += cos(ms * 0.0011f) * 18f * dir * k
          }
          "flip_3d" -> rotX += ms * 0.08f * dir * k
          // ---- 3D Motion ----
          "m_float" -> { py += sin(ms * 0.0022f) * 0.05f * k; rotX += sin(ms * 0.0015f) * 6f * k }
          "m_orbit" -> {
            px += cos(ms * 0.0016f) * 0.28f * k
            py += sin(ms * 0.0016f) * 0.16f * k
            rotY += cos(ms * 0.0016f) * 35f * dir * k
            depth += sin(ms * 0.0016f) * 0.5f * k
          }
          "m_swing" -> { rot += sin(ms * 0.0022f) * 14f * dir * k; rotX += sin(ms * 0.0022f) * 8f * k }
          "m_wave" -> {
            py += sin(ms * 0.004f) * 0.06f * k
            rot += sin(ms * 0.003f) * 10f * dir * k
            sy *= (1f + sin(ms * 0.005f) * 0.06f * k)
          }
          "m_hover" -> { py += sin(ms * 0.0018f) * 0.03f * k; depth += sin(ms * 0.0012f) * 0.35f * k }
          "m_pendulum" -> { rot += sin(ms * 0.002f) * 18f * dir * k; px += sin(ms * 0.002f) * 0.08f * k }
          "m_sway" -> { rotY += sin(ms * 0.0019f) * 20f * dir * k; px += sin(ms * 0.0019f) * 0.10f * k }
          "m_bounce" -> {
            val bounce = abs(sin(ms * 0.0045f))
            py -= bounce * 0.18f * k
            val squash = abs(cos(ms * 0.0045f))
            sy *= (1f - 0.10f * (1f - bounce) * squash * k)
            sx *= (1f + 0.08f * (1f - bounce) * squash * k)
          }
          "m_cont_rot" -> rotY += ms * 0.09f * dir * k
          // ---- 3D Perspective ----
          "p_flip" -> rotY += sin(ms * 0.0015f) * 45f * dir * k
          "p_deep_zoom" -> { sx *= (1f + sin(ms * 0.0012f) * 0.18f * k); sy *= (1f + sin(ms * 0.0012f) * 0.18f * k); depth += sin(ms * 0.0012f) * 0.9f * k }
          "p_vanishing" -> {
            val p = loopPhase(3000L)
            depth -= p * 1.8f * k
            sx *= (1f - 0.15f * p); sy *= (1f - 0.15f * p)
          }
          "p_slide" -> { px += sin(ms * 0.0014f) * 0.22f * dir * k; rotY += sin(ms * 0.0014f) * 28f * dir * k }
          "p_push" -> {
            val p = loopPhase(2600L)
            depth -= p * 1.5f * k
            sx *= (1f + 0.10f * p); sy *= (1f + 0.10f * p)
          }
          "p_pull" -> {
            val p = loopPhase(2600L)
            depth -= (1f - p) * 1.5f * k
            sx *= (1f + 0.10f * (1f - p)); sy *= (1f + 0.10f * (1f - p))
          }
          "p_tilt" -> {
            rotX += sin(ms * 0.0017f) * 18f * k
            rotY += cos(ms * 0.0013f) * 24f * dir * k
          }
          "p_depth_shift" -> { depth += sin(ms * 0.0011f) * 1.2f * k; px += cos(ms * 0.0009f) * 0.12f * k }
          // ---- 3D Cinematic ----
          "c_reveal" -> {
            rotY += sin(ms * 0.0009f) * 30f * dir * k
            depth -= (1f - cos(ms * 0.0009f)) * 0.6f * k
          }
          "c_camera_push" -> {
            sx *= (1f + sin(ms * 0.0007f) * 0.12f * k); sy *= (1f + sin(ms * 0.0007f) * 0.12f * k)
            depth -= sin(ms * 0.0007f) * 0.8f * k
          }
          "c_orbit" -> {
            px += cos(ms * 0.0008f) * 0.20f * k
            rotY += cos(ms * 0.0008f) * 40f * dir * k
            depth += sin(ms * 0.0008f) * 0.6f * k
            py += sin(ms * 0.0016f) * 0.05f * k
          }
          "c_float_depth" -> {
            py += sin(ms * 0.0013f) * 0.04f * k
            depth += cos(ms * 0.0011f) * 0.7f * k
            rotX += sin(ms * 0.0009f) * 5f * k
          }
          "c_rotation" -> { rot += sin(ms * 0.001f) * 8f * dir * k; rotY += sin(ms * 0.0007f) * 25f * dir * k }
          "c_layer_sep" -> {
            depth += sin(ms * 0.0009f) * 1.0f * k
            sx *= (1f + cos(ms * 0.0009f) * 0.04f * k)
          }
          "c_parallax" -> {
            px += sin(ms * 0.0008f) * 0.15f * k
            rotY += sin(ms * 0.0008f) * 22f * dir * k
            depth += cos(ms * 0.0008f) * 0.5f * k
          }
          "c_depth_trans" -> {
            depth -= abs(sin(ms * 0.0006f)) * 1.4f * k
            blur = max(blur, (1f - cos(ms * 0.0006f)) * 0.08f * k)
          }
        }
      }
    }

    val has3D = rotX != 0f || rotY != 0f || depth != 0f
    return base.copy(
      scaleX = sx,
      scaleY = sy,
      rotation = rot,
      posX = px,
      posY = py,
      opacity = op.coerceIn(0f, 1f),
      blur = blur.coerceIn(0f, 1f),
      rotationX = base.rotationX + rotX,
      rotationY = base.rotationY + rotY,
      depthZ = base.depthZ + depth,
      perspective = if (has3D) DEFAULT_3D_CAMERA else base.perspective
    )
  }

  /** Keyframes + built-in animation, then the clip's expressions / bone rig (ClipMotionEngine). */
  fun interpolate(clip: VideoClip, relTimeMs: Long): InterpolatedClipTransform {
    val raw = interpolateRaw(clip, relTimeMs)
    return if (clip.motion.isEmpty) raw
    else com.example.engine.motion.ClipMotionEngine.apply(com.example.engine.motion.ClipMotionEngine.refOf(clip), relTimeMs, raw)
  }

  /** Same as [interpolate] but WITHOUT expressions / rig (what expressions read as `value`). */
  fun interpolateRaw(clip: VideoClip, relTimeMs: Long): InterpolatedClipTransform {
    val bound = com.example.engine.ai.OverlayTrackCodec.toInterpolated(
      clip.trackBindJson, clip.timelineStartMs, relTimeMs,
      clip.cropOffsetX, clip.cropOffsetY, clip.cropScale, clip.rotationDegrees.toFloat(),
      clip.opacity, clip.volume
    )
    val base = bound ?: interpolateBaseKeyframes(clip, relTimeMs)
    val animated = if (clip.animation.hasAnimation) {
      applyAnimation(base, clip, relTimeMs)
    } else {
      base
    }
    return if (clip.anim3d.hasAnimation) {
      apply3DAnimation(animated, clip.anim3d, relTimeMs, clip.durationMs)
    } else animated
  }

  /** Keyframes + built-in animation, then the clip's expressions / bone rig (ClipMotionEngine). */
  fun interpolate(clip: StickerClip, relTimeMs: Long): InterpolatedClipTransform {
    val raw = interpolateRaw(clip, relTimeMs)
    return if (clip.motion.isEmpty) raw
    else com.example.engine.motion.ClipMotionEngine.apply(com.example.engine.motion.ClipMotionEngine.refOf(clip), relTimeMs, raw)
  }

  /** Same as [interpolate] but WITHOUT expressions / rig (what expressions read as `value`). */
  fun interpolateRaw(clip: StickerClip, relTimeMs: Long): InterpolatedClipTransform {
    val base = interpolateRawBase(clip, relTimeMs)
    // Settings-driven Normal animation (In/Out/Loop) - the SAME shared evaluator video/overlay
    // clips use, so a preset applies identically to every object type in preview and export.
    val animated = if (clip.animation.hasAnimation) {
      applyAnimation(base, clip.animation, relTimeMs, clip.durationMs)
    } else base
    return if (clip.anim3d.hasAnimation) {
      apply3DAnimation(animated, clip.anim3d, relTimeMs, clip.durationMs)
    } else animated
  }

  private fun interpolateRawBase(clip: StickerClip, relTimeMs: Long): InterpolatedClipTransform {
    com.example.engine.ai.OverlayTrackCodec.toInterpolated(
      clip.trackBindJson, clip.timelineStartMs, relTimeMs,
      clip.posX, clip.posY, clip.scale, clip.rotation, clip.opacity
    )?.let { return it }
    val keyframes = clip.keyframes.sortedBy { it.timeMs }
    if (keyframes.isEmpty()) {
      return InterpolatedClipTransform(
        scaleX = clip.scale,
        scaleY = clip.scale,
        rotation = clip.rotation,
        posX = clip.posX,
        posY = clip.posY,
        opacity = clip.opacity,
        volume = 1.0f,
        blur = 0.0f,
        brightness = 0.0f,
        contrast = 1.0f,
        saturation = 1.0f,
        effectParam = 0.0f
      )
    }

    if (relTimeMs <= keyframes.first().timeMs) {
      return keyframeToTransform(keyframes.first())
    }
    if (relTimeMs >= keyframes.last().timeMs) {
      return keyframeToTransform(keyframes.last())
    }

    var before = keyframes.first()
    var after = keyframes.last()
    var segIdx = 0
    for (i in 0 until keyframes.size - 1) {
      if (relTimeMs >= keyframes[i].timeMs && relTimeMs <= keyframes[i + 1].timeMs) {
        before = keyframes[i]
        after = keyframes[i + 1]
        segIdx = i
        break
      }
    }

    val range = (after.timeMs - before.timeMs).toFloat().coerceAtLeast(1f)
    val rawT = ((relTimeMs - before.timeMs) / range).coerceIn(0f, 1f)
    val factor = computeFactor(before.interpolation, before.customCurvePoints, rawT)
    val pathPos = smoothPathPosition(keyframes, segIdx, factor)

    return InterpolatedClipTransform(
      scaleX = lerp(before.scaleX, after.scaleX, factor),
      scaleY = lerp(before.scaleY, after.scaleY, factor),
      rotation = lerp(before.rotation, after.rotation, factor),
      posX = pathPos.first,
      posY = pathPos.second,
      opacity = lerp(before.opacity, after.opacity, factor).coerceIn(0f, 1f),
      volume = 1.0f,
      blur = 0.0f,
      brightness = 0.0f,
      contrast = 1.0f,
      saturation = 1.0f,
      effectParam = 0.0f
    )
  }

  /** Keyframes + built-in animation, then the clip's expressions / bone rig (ClipMotionEngine). */
  fun interpolate(clip: TextClip, relTimeMs: Long): InterpolatedClipTransform {
    val raw = interpolateRaw(clip, relTimeMs)
    return if (clip.motion.isEmpty) raw
    else com.example.engine.motion.ClipMotionEngine.apply(com.example.engine.motion.ClipMotionEngine.refOf(clip), relTimeMs, raw)
  }

  /** Same as [interpolate] but WITHOUT expressions / rig (what expressions read as `value`). */
  fun interpolateRaw(clip: TextClip, relTimeMs: Long): InterpolatedClipTransform {
    val base = interpolateRawBase(clip, relTimeMs)
    // Settings-driven Normal animation (In/Out/Loop) - shared evaluator, preview == export.
    val animated = if (clip.animation.hasAnimation) {
      applyAnimation(base, clip.animation, relTimeMs, clip.durationMs)
    } else base
    return if (clip.anim3d.hasAnimation) {
      apply3DAnimation(animated, clip.anim3d, relTimeMs, clip.durationMs)
    } else animated
  }

  private fun interpolateRawBase(clip: TextClip, relTimeMs: Long): InterpolatedClipTransform {
    com.example.engine.ai.OverlayTrackCodec.toInterpolated(
      clip.trackBindJson, clip.timelineStartMs, relTimeMs,
      clip.posX, clip.posY, clip.scale, clip.rotation, clip.opacity
    )?.let { return it }
    val keyframes = clip.keyframes.sortedBy { it.timeMs }
    if (keyframes.isEmpty()) {
      return InterpolatedClipTransform(
        scaleX = clip.scale,
        scaleY = clip.scale,
        rotation = clip.rotation,
        posX = clip.posX,
        posY = clip.posY,
        opacity = clip.opacity,
        volume = 1.0f,
        blur = 0.0f,
        brightness = 0.0f,
        contrast = 1.0f,
        saturation = 1.0f,
        effectParam = 0.0f
      )
    }

    if (relTimeMs <= keyframes.first().timeMs) {
      return keyframeToTransform(keyframes.first())
    }
    if (relTimeMs >= keyframes.last().timeMs) {
      return keyframeToTransform(keyframes.last())
    }

    var before = keyframes.first()
    var after = keyframes.last()
    var segIdx = 0
    for (i in 0 until keyframes.size - 1) {
      if (relTimeMs >= keyframes[i].timeMs && relTimeMs <= keyframes[i + 1].timeMs) {
        before = keyframes[i]
        after = keyframes[i + 1]
        segIdx = i
        break
      }
    }

    val range = (after.timeMs - before.timeMs).toFloat().coerceAtLeast(1f)
    val rawT = ((relTimeMs - before.timeMs) / range).coerceIn(0f, 1f)
    val factor = computeFactor(before.interpolation, before.customCurvePoints, rawT)
    val pathPos = smoothPathPosition(keyframes, segIdx, factor)

    return InterpolatedClipTransform(
      scaleX = lerp(before.scaleX, after.scaleX, factor),
      scaleY = lerp(before.scaleY, after.scaleY, factor),
      rotation = lerp(before.rotation, after.rotation, factor),
      posX = pathPos.first,
      posY = pathPos.second,
      opacity = lerp(before.opacity, after.opacity, factor).coerceIn(0f, 1f),
      volume = 1.0f,
      blur = 0.0f,
      brightness = 0.0f,
      contrast = 1.0f,
      saturation = 1.0f,
      effectParam = 0.0f
    )
  }

  private fun interpolateBaseKeyframes(clip: VideoClip, relTimeMs: Long): InterpolatedClipTransform {
    val keyframes = clip.keyframes.sortedBy { it.timeMs }
    if (keyframes.isEmpty()) {
      return InterpolatedClipTransform(
        scaleX = clip.cropScale,
        scaleY = clip.cropScale,
        rotation = clip.rotationDegrees.toFloat(),
        posX = clip.cropOffsetX,
        posY = clip.cropOffsetY,
        opacity = clip.opacity,
        volume = clip.volume,
        blur = 0.0f,
        brightness = 0.0f,
        contrast = 1.0f,
        saturation = 1.0f,
        effectParam = 0.0f
      )
    }

    if (relTimeMs <= keyframes.first().timeMs) {
      val first = keyframes.first()
      return keyframeToTransform(first)
    }
    if (relTimeMs >= keyframes.last().timeMs) {
      val last = keyframes.last()
      return keyframeToTransform(last)
    }

    // Find bounding keyframes
    var before = keyframes.first()
    var after = keyframes.last()
    var segIdx = 0
    for (i in 0 until keyframes.size - 1) {
      if (relTimeMs >= keyframes[i].timeMs && relTimeMs <= keyframes[i + 1].timeMs) {
        before = keyframes[i]
        after = keyframes[i + 1]
        segIdx = i
        break
      }
    }

    val range = (after.timeMs - before.timeMs).toFloat().coerceAtLeast(1f)
    val rawT = ((relTimeMs - before.timeMs) / range).coerceIn(0f, 1f)
    val factor = computeFactor(before.interpolation, before.customCurvePoints, rawT)
    val pathPos = smoothPathPosition(keyframes, segIdx, factor)

    return InterpolatedClipTransform(
      scaleX = lerp(before.scaleX, after.scaleX, factor),
      scaleY = lerp(before.scaleY, after.scaleY, factor),
      rotation = lerp(before.rotation, after.rotation, factor),
      posX = pathPos.first,
      posY = pathPos.second,
      opacity = lerp(before.opacity, after.opacity, factor).coerceIn(0f, 1f),
      volume = lerp(before.volume, after.volume, factor).coerceAtLeast(0f),
      blur = lerp(before.blur, after.blur, factor).coerceIn(0f, 1f),
      brightness = lerp(before.brightness, after.brightness, factor).coerceIn(-1f, 1f),
      contrast = lerp(before.contrast, after.contrast, factor).coerceAtLeast(0f),
      saturation = lerp(before.saturation, after.saturation, factor).coerceAtLeast(0f),
      effectParam = lerp(before.effectParam, after.effectParam, factor).coerceIn(0f, 1f)
    )
  }

  private fun applyAnimation(
    base: InterpolatedClipTransform,
    clip: VideoClip,
    relTimeMs: Long
  ): InterpolatedClipTransform = applyAnimation(base, clip.animation, relTimeMs, clip.durationMs)

  /**
   * THE shared Normal-Animation evaluator. One implementation drives the In/Out/Loop presets for
   * EVERY animatable object type (video, overlay, text, sticker) in preview, scrubbing, playback
   * and export - there is no second, per-type animation implementation.
   */
  fun applyAnimation(
    base: InterpolatedClipTransform,
    anim: ClipAnimationSettings,
    relTimeMs: Long,
    clipDurationMs: Long
  ): InterpolatedClipTransform {
    var curScaleX = base.scaleX
    var curScaleY = base.scaleY
    var curRotation = base.rotation
    var curPosX = base.posX
    var curPosY = base.posY
    var curOpacity = base.opacity
    var curBlur = base.blur
    var curEffectParam = base.effectParam
    var curRotX = base.rotationX
    var curRotY = base.rotationY
    var curDepthZ = base.depthZ
    var curPerspective = base.perspective
    val intensity = anim.intensity

    // 1. In-Animation (Entrance)
    if (anim.inType != InAnimationType.NONE && relTimeMs < anim.inDurationMs) {
      val rawT = (relTimeMs.toFloat() / anim.inDurationMs.coerceAtLeast(50L).toFloat()).coerceIn(0f, 1f)
      val t = evaluateEasing(rawT, anim.easing)

      when (anim.inType) {
        InAnimationType.NONE -> {}
        InAnimationType.FADE_IN -> {
          curOpacity *= t
        }
        InAnimationType.ZOOM_IN -> {
          val s = (0.15f + 0.85f * t)
          curScaleX *= s
          curScaleY *= s
          curOpacity *= min(1f, t * 1.5f)
        }
        InAnimationType.ZOOM_OUT -> {
          val s = (1.85f - 0.85f * t)
          curScaleX *= s
          curScaleY *= s
          curOpacity *= min(1f, t * 1.5f)
        }
        InAnimationType.SLIDE_UP -> {
          // "Slide Up" = the top-side slide: the object starts AT THE TOP and settles downward.
          curPosY -= (1f - t) * 0.8f * intensity
          curOpacity *= min(1f, t * 2f)
        }
        InAnimationType.SLIDE_DOWN -> {
          curPosY += (1f - t) * 0.8f * intensity
          curOpacity *= min(1f, t * 2f)
        }
        InAnimationType.SLIDE_LEFT -> {
          // "Slide Left" = the left-side slide: the object enters FROM THE LEFT.
          curPosX -= (1f - t) * 0.8f * intensity
          curOpacity *= min(1f, t * 2f)
        }
        InAnimationType.SLIDE_RIGHT -> {
          curPosX += (1f - t) * 0.8f * intensity
          curOpacity *= min(1f, t * 2f)
        }
        InAnimationType.SPIN_IN -> {
          curRotation += (1f - t) * 360f * intensity
          curScaleX *= t
          curScaleY *= t
          curOpacity *= t
        }
        InAnimationType.BOUNCE_IN -> {
          val b = 1f - cos(t * PI.toFloat() * 2.5f) * exp(-t * 3.5f)
          curScaleX *= b
          curScaleY *= b
          curOpacity *= min(1f, t * 2f)
        }
        InAnimationType.POP_IN -> {
          val pop = if (t < 0.7f) (t / 0.7f * 1.15f) else (1.15f - (t - 0.7f) / 0.3f * 0.15f)
          curScaleX *= pop
          curScaleY *= pop
          curOpacity *= min(1f, t * 2f)
        }
        InAnimationType.FLIP_X -> {
          curScaleX *= abs(cos((1f - t) * PI.toFloat() * 0.5f))
          curOpacity *= min(1f, t * 2f)
        }
        InAnimationType.FLIP_Y -> {
          curScaleY *= abs(cos((1f - t) * PI.toFloat() * 0.5f))
          curOpacity *= min(1f, t * 2f)
        }
        InAnimationType.SWING_IN -> {
          curRotation += sin((1f - t) * 6f) * 25f * (1f - t) * intensity
        }
        InAnimationType.ELASTIC_IN -> {
          val p = t - 1f
          val el = (p * p * (2.70158f * p + 1.70158f) + 1f).coerceAtLeast(0f)
          curScaleX *= el
          curScaleY *= el
        }
        InAnimationType.GLITCH_IN -> {
          curPosX += sin(relTimeMs * 0.08f) * 0.04f * (1f - t) * intensity
          curPosY += cos(relTimeMs * 0.09f) * 0.04f * (1f - t) * intensity
          curOpacity *= if ((relTimeMs / 50L) % 2L == 0L) 0.4f else 1.0f
        }
        InAnimationType.WIPE_IN -> {
          curScaleX *= t
          curOpacity *= min(1f, t * 2f)
        }
        InAnimationType.BLUR_IN -> {
          curBlur = max(curBlur, (1f - t) * 0.8f * intensity)
          curOpacity *= t
        }
        // ---- Advanced Master-Class entrances -------------------------------------------
        InAnimationType.WAVE_DISTORTION -> {
          // travelling wave through the layer: squash/stretch bands + vertical ripple
          val wave = sin(t * PI.toFloat() * 3f) * (1f - t)
          curScaleY *= (1f + wave * 0.22f * intensity)
          curScaleX *= (1f - wave * 0.10f * intensity)
          curPosY += sin(t * PI.toFloat() * 2f) * (1f - t) * 0.05f * intensity
          curOpacity *= min(1f, t * 2f)
        }
        InAnimationType.LIQUID_MOTION -> {
          // viscous liquid pour-in: out-of-phase axis breathing + settle drop
          curScaleX *= (1f + sin(t * PI.toFloat() * 2f) * (1f - t) * 0.20f * intensity)
          curScaleY *= (1f + sin(t * PI.toFloat() * 2f + PI.toFloat()) * (1f - t) * 0.20f * intensity)
          curPosY += (1f - t) * 0.14f * intensity
          curOpacity *= min(1f, t * 1.8f)
        }
        InAnimationType.MORPH_TRANSITION -> {
          // shape morph: X collapses while Y expands into the final rect, focus pulls in
          curScaleX *= (1.6f - 0.6f * t)
          curScaleY *= (0.2f + 0.8f * t)
          curBlur = max(curBlur, (1f - t) * 0.45f * intensity)
          curOpacity *= min(1f, t * 2f)
        }
        InAnimationType.PARTICLE_REVEAL -> {
          // particle-style shimmering materialisation
          val flick = if ((relTimeMs / 45L) % 2L == 0L) 1f else 0.55f
          curOpacity *= t.pow(0.6f) * flick
          curScaleX *= (1.28f - 0.28f * t)
          curScaleY *= (1.28f - 0.28f * t)
          curPosX += sin(relTimeMs * 0.05f) * 0.02f * (1f - t) * intensity
          curBlur = max(curBlur, (1f - t) * 0.55f * intensity)
        }
        InAnimationType.RGB_GLITCH -> {
          // REAL per-layer chromatic split via the GPU shader (uEffectParam) + slice jitter
          val gate = if ((relTimeMs / 55L) % 2L == 0L) 1f else 0.35f
          curEffectParam = max(curEffectParam, (1f - t) * 0.9f * gate * intensity)
          curPosX += sin(relTimeMs * 0.09f) * 0.045f * (1f - t) * intensity
          curOpacity *= min(1f, t * 2.2f)
        }
        InAnimationType.MOTION_TRAIL -> {
          // fast slide-in with motion smear: stretch + directional blur decaying to rest
          curPosX -= (1f - t) * 0.55f * intensity
          curScaleX *= (1f + (1f - t) * 0.45f)
          curBlur = max(curBlur, (1f - t) * 0.75f * intensity)
          curOpacity *= min(1f, t * 2.5f)
        }
        InAnimationType.FLIP_3D_IN -> {
          // genuine 3D Y-axis flip with perspective foreshortening
          curRotY += (1f - t) * 90f * intensity
          curPerspective = DEFAULT_3D_CAMERA
          curOpacity *= min(1f, t * 2f)
        }
        InAnimationType.CUBE_REVEAL_IN -> {
          // cube face swings in from the side while rising from depth
          curRotY += (1f - t) * 90f * intensity
          curPosX += (1f - t) * 0.55f * intensity
          curDepthZ -= (1f - t) * 1.1f
          curPerspective = DEFAULT_3D_CAMERA
          curOpacity *= min(1f, t * 1.8f)
        }
        InAnimationType.ZOOM_3D_IN -> {
          // true perspective dolly-in from deep z
          curDepthZ -= (1f - t) * 2.2f * intensity
          curPerspective = DEFAULT_3D_CAMERA
          curOpacity *= min(1f, t * 1.6f)
        }
        InAnimationType.ROTATE_3D_IN -> {
          // multi-axis 3D rotate-in: X tilt + Z settle + depth approach
          curRotX -= (1f - t) * 80f * intensity
          curRotation += (1f - t) * 20f * intensity
          curDepthZ -= (1f - t) * 1.0f
          curPerspective = DEFAULT_3D_CAMERA
          curOpacity *= min(1f, t * 2f)
        }
      }
    }

    // 2. Out-Animation (Exit)
    val outStartMs = (clipDurationMs - anim.outDurationMs).coerceAtLeast(0L)
    if (anim.outType != OutAnimationType.NONE && relTimeMs > outStartMs) {
      val rawT = ((relTimeMs - outStartMs).toFloat() / anim.outDurationMs.coerceAtLeast(50L).toFloat()).coerceIn(0f, 1f)
      val t = evaluateEasing(rawT, anim.easing)

      when (anim.outType) {
        OutAnimationType.NONE -> {}
        OutAnimationType.FADE_OUT -> {
          curOpacity *= (1f - t)
        }
        OutAnimationType.ZOOM_OUT -> {
          val s = (1f - 0.85f * t)
          curScaleX *= s
          curScaleY *= s
          curOpacity *= (1f - t)
        }
        OutAnimationType.ZOOM_IN_OUT -> {
          val s = (1f + 1.2f * t)
          curScaleX *= s
          curScaleY *= s
          curOpacity *= (1f - t)
        }
        OutAnimationType.SLIDE_UP_OUT -> {
          curPosY -= t * 0.8f * intensity
          curOpacity *= (1f - t)
        }
        OutAnimationType.SLIDE_DOWN_OUT -> {
          curPosY += t * 0.8f * intensity
          curOpacity *= (1f - t)
        }
        OutAnimationType.SLIDE_LEFT_OUT -> {
          curPosX -= t * 0.8f * intensity
          curOpacity *= (1f - t)
        }
        OutAnimationType.SLIDE_RIGHT_OUT -> {
          curPosX += t * 0.8f * intensity
          curOpacity *= (1f - t)
        }
        OutAnimationType.SPIN_OUT -> {
          curRotation += t * 360f * intensity
          curScaleX *= (1f - t)
          curScaleY *= (1f - t)
          curOpacity *= (1f - t)
        }
        OutAnimationType.BOUNCE_OUT -> {
          val b = (1f - t) * (1f + sin(t * 8f) * 0.15f)
          curScaleX *= b
          curScaleY *= b
          curOpacity *= (1f - t)
        }
        OutAnimationType.POP_OUT -> {
          val pop = (1f - t * 0.9f)
          curScaleX *= pop
          curScaleY *= pop
          curOpacity *= (1f - t)
        }
        OutAnimationType.FLIP_X_OUT -> {
          curScaleX *= abs(cos(t * PI.toFloat() * 0.5f))
          curOpacity *= (1f - t)
        }
        OutAnimationType.SWING_OUT -> {
          curRotation += sin(t * 6f) * 25f * t * intensity
          curOpacity *= (1f - t)
        }
        OutAnimationType.GLITCH_OUT -> {
          curPosX += sin(relTimeMs * 0.08f) * 0.04f * t * intensity
          curPosY += cos(relTimeMs * 0.09f) * 0.04f * t * intensity
          curOpacity *= (1f - t) * if ((relTimeMs / 50L) % 2L == 0L) 0.4f else 1.0f
        }
        OutAnimationType.WIPE_OUT -> {
          curScaleX *= (1f - t)
          curOpacity *= (1f - t)
        }
        OutAnimationType.BLUR_OUT -> {
          curBlur = max(curBlur, t * 0.8f * intensity)
          curOpacity *= (1f - t)
        }
        // ---- Advanced Master-Class exits ------------------------------------------------
        OutAnimationType.WAVE_DISINTEGRATION -> {
          // wave rips the layer apart: growing vertical ripple + dissolve
          val wave = sin(t * PI.toFloat() * 3f) * t
          curScaleY *= (1f + wave * 0.30f * intensity)
          curScaleX *= (1f - wave * 0.12f * intensity)
          curPosY += t * 0.06f * intensity
          curBlur = max(curBlur, t * 0.5f * intensity)
          curOpacity *= (1f - t)
        }
        OutAnimationType.LIQUID_DISAPPEAR -> {
          // molten collapse: Y melts down while X spreads, layer sinks away
          curScaleY *= (1f - t * 0.6f)
          curScaleX *= (1f + t * 0.35f)
          curPosY -= t * 0.18f * intensity
          curOpacity *= (1f - t)
        }
        OutAnimationType.PARTICLE_DISSOLVE -> {
          // shimmering disintegration into particles
          val flick = if ((relTimeMs / 45L) % 2L == 0L) 1f else 0.5f
          curOpacity *= (1f - t) * flick
          curScaleX *= (1f + t * 0.3f)
          curScaleY *= (1f + t * 0.3f)
          curBlur = max(curBlur, t * 0.7f * intensity)
        }
        OutAnimationType.RGB_GLITCH_OUT -> {
          // REAL chromatic split via the GPU shader + slice jitter as the layer breaks up
          val gate = if ((relTimeMs / 55L) % 2L == 0L) 1f else 0.35f
          curEffectParam = max(curEffectParam, t * 0.9f * gate * intensity)
          curPosX += sin(relTimeMs * 0.09f) * 0.045f * t * intensity
          curOpacity *= (1f - t)
        }
        OutAnimationType.MOTION_TRAIL_OUT -> {
          // rockets out with a motion smear: stretch + directional blur growing
          curPosX += t * 0.55f * intensity
          curScaleX *= (1f + t * 0.45f)
          curBlur = max(curBlur, t * 0.75f * intensity)
          curOpacity *= (1f - t)
        }
        OutAnimationType.FLIP_3D_OUT -> {
          curRotY += t * 90f * intensity
          curPerspective = DEFAULT_3D_CAMERA
          curOpacity *= (1f - t)
        }
        OutAnimationType.CUBE_EXIT -> {
          curRotY += t * 90f * intensity
          curPosX += t * 0.55f * intensity
          curDepthZ -= t * 1.1f
          curPerspective = DEFAULT_3D_CAMERA
          curOpacity *= (1f - t)
        }
        OutAnimationType.ZOOM_3D_OUT -> {
          curDepthZ -= t * 2.2f * intensity
          curPerspective = DEFAULT_3D_CAMERA
          curOpacity *= (1f - t)
        }
        OutAnimationType.ROTATE_3D_OUT -> {
          curRotX += t * 80f * intensity
          curRotation += t * 20f * intensity
          curDepthZ -= t * 1.0f
          curPerspective = DEFAULT_3D_CAMERA
          curOpacity *= (1f - t)
        }
      }
    }

    // 3. Combo / Loop Animation
    if (anim.comboType != ComboAnimationType.NONE) {
      val cycleMs = (relTimeMs * anim.speed).toLong()
      when (anim.comboType) {
        ComboAnimationType.NONE -> {}
        ComboAnimationType.PULSE -> {
          val pulse = 1.0f + 0.12f * sin(cycleMs * 0.006f) * intensity
          curScaleX *= pulse
          curScaleY *= pulse
        }
        ComboAnimationType.HEARTBEAT -> {
          val ph = (cycleMs % 1000L) / 1000f
          val beat = if (ph < 0.2f) sin(ph / 0.2f * PI.toFloat()) * 0.22f else if (ph in 0.25f..0.45f) sin((ph - 0.25f) / 0.2f * PI.toFloat()) * 0.14f else 0f
          val s = 1.0f + beat * intensity
          curScaleX *= s
          curScaleY *= s
        }
        ComboAnimationType.PENDULUM -> {
          curRotation += sin(cycleMs * 0.004f) * 14f * intensity
        }
        ComboAnimationType.FLOAT -> {
          curPosY += sin(cycleMs * 0.003f) * 0.04f * intensity
          curPosX += cos(cycleMs * 0.002f) * 0.025f * intensity
        }
        ComboAnimationType.SHAKE -> {
          curPosX += sin(cycleMs * 0.035f) * 0.02f * intensity
          curPosY += cos(cycleMs * 0.042f) * 0.02f * intensity
          curRotation += sin(cycleMs * 0.028f) * 3.5f * intensity
        }
        ComboAnimationType.JITTER -> {
          curPosX += (((cycleMs % 73L) / 73f) - 0.5f) * 0.04f * intensity
          curPosY += (((cycleMs % 59L) / 59f) - 0.5f) * 0.04f * intensity
        }
        ComboAnimationType.FLASH_PULSE -> {
          val flash = 0.6f + 0.4f * (0.5f + 0.5f * sin(cycleMs * 0.015f)) * intensity
          curOpacity *= flash.coerceIn(0f, 1f)
        }
        ComboAnimationType.WAVE -> {
          curRotation += sin(cycleMs * 0.005f) * 8f * intensity
          curScaleY *= (1.0f + sin(cycleMs * 0.008f) * 0.08f * intensity)
        }
        ComboAnimationType.SPIN_360 -> {
          curRotation += (cycleMs * 0.15f * intensity) % 360f
        }
        ComboAnimationType.BREATHE -> {
          val br = 1.0f + sin(cycleMs * 0.003f) * 0.08f * intensity
          curScaleX *= br
          curScaleY *= br
        }
        ComboAnimationType.ZOOM_PULSE -> {
          val zp = abs(sin(cycleMs * 0.005f))
          val s = 0.95f + 0.18f * zp * intensity
          curScaleX *= s
          curScaleY *= s
        }
        // ---- Advanced Master-Class loops ------------------------------------------------
        ComboAnimationType.SMOOTH_PULSE -> {
          val s = 1f + 0.08f * sin(cycleMs * 0.004f) * intensity
          curScaleX *= s
          curScaleY *= s
        }
        ComboAnimationType.FLOATING -> {
          curPosY += sin(cycleMs * 0.0022f) * 0.045f * intensity
          curRotation += sin(cycleMs * 0.0016f) * 2.5f * intensity
        }
        ComboAnimationType.BREATHING -> {
          val br = 1f + 0.06f * sin(cycleMs * 0.002f) * intensity
          curScaleX *= br
          curScaleY *= br
        }
        ComboAnimationType.CONTINUOUS_ROTATE -> {
          curRotation += (cycleMs * 0.09f * intensity) % 360f
        }
        ComboAnimationType.WOBBLE -> {
          curRotation += sin(cycleMs * 0.006f) * 6f * intensity
          curScaleX *= (1f + sin(cycleMs * 0.006f + PI.toFloat() * 0.5f) * 0.04f * intensity)
        }
        ComboAnimationType.SHAKE_LOOP -> {
          curPosX += sin(cycleMs * 0.031f) * 0.018f * intensity
          curPosY += cos(cycleMs * 0.037f) * 0.018f * intensity
          curRotation += sin(cycleMs * 0.026f) * 3f * intensity
        }
        ComboAnimationType.BOUNCE_LOOP -> {
          // real bounce: parabolic-ish arc via abs(sin), squash on ground contact
          val bounce = abs(sin(cycleMs * 0.0045f))
          curPosY -= bounce * 0.16f * intensity
          val squash = abs(cos(cycleMs * 0.0045f))
          curScaleY *= (1f - 0.10f * (1f - bounce) * squash * intensity)
          curScaleX *= (1f + 0.08f * (1f - bounce) * squash * intensity)
        }
        ComboAnimationType.ZOOM_LOOP -> {
          val s = 0.92f + 0.16f * abs(sin(cycleMs * 0.0035f)) * intensity
          curScaleX *= s
          curScaleY *= s
        }
        ComboAnimationType.WAVE_MOTION -> {
          curRotation += sin(cycleMs * 0.003f) * 10f * intensity
          curScaleY *= (1f + sin(cycleMs * 0.005f) * 0.07f * intensity)
          curPosY += sin(cycleMs * 0.004f) * 0.03f * intensity
        }
        ComboAnimationType.JELLY_MOTION -> {
          // jelly wobble: axes cross-phase so volume feels conserved
          val j = sin(cycleMs * 0.005f) * intensity
          curScaleX *= (1f + j * 0.14f)
          curScaleY *= (1f - j * 0.14f)
          curRotation += j * 4f
        }
        ComboAnimationType.NEON_FLICKER -> {
          // neon sign flicker: pseudo-random gate pattern
          val n = (cycleMs / 90L) % 7L
          val gate = when (n) {
            0L, 2L, 5L -> 1f
            3L -> 0.35f
            else -> 0.75f
          }
          curOpacity *= gate.coerceIn(0.3f, 1f)
        }
        ComboAnimationType.GLOWING_PULSE -> {
          val g = 0.5f + 0.5f * sin(cycleMs * 0.0035f)
          curOpacity *= (0.75f + 0.25f * g)
          val s = 1f + 0.05f * g * intensity
          curScaleX *= s
          curScaleY *= s
          curEffectParam = max(curEffectParam, 0.25f * g * intensity) // subtle chroma shimmer
        }
        ComboAnimationType.TYPEWRITER_LOOP -> {
          // stepped reveal loop: 5 typing steps per cycle, short blink between lines
          val cycle = 1600L
          val ph = (cycleMs % cycle).toFloat() / cycle.toFloat()
          val steps = 5f
          val step = floor(ph * steps) / steps
          curOpacity *= if (ph < 0.06f) 0.15f else (0.25f + 0.75f * step).coerceIn(0f, 1f)
          curScaleX *= (1f + (1f - step) * 0.04f * intensity)
        }
      }
    }

    return base.copy(
      scaleX = curScaleX,
      scaleY = curScaleY,
      rotation = curRotation,
      posX = curPosX,
      posY = curPosY,
      opacity = curOpacity.coerceIn(0f, 1f),
      blur = curBlur.coerceIn(0f, 1f),
      effectParam = curEffectParam.coerceIn(0f, 1f),
      rotationX = curRotX,
      rotationY = curRotY,
      depthZ = curDepthZ,
      perspective = curPerspective
    )
  }

  private fun evaluateEasing(t: Float, easing: AnimationEasing): Float {
    val clamped = t.coerceIn(0f, 1f)
    return when (easing) {
      AnimationEasing.LINEAR -> clamped
      AnimationEasing.EASE_IN -> clamped * clamped
      AnimationEasing.EASE_OUT -> 1f - (1f - clamped) * (1f - clamped)
      AnimationEasing.EASE_IN_OUT -> {
        if (clamped < 0.5f) 2f * clamped * clamped
        else 1f - (-2f * clamped + 2f) * (-2f * clamped + 2f) / 2f
      }
      AnimationEasing.OVERSHOOT -> {
        val s = 1.70158f
        val p = clamped - 1f
        (p * p * ((s + 1f) * p + s) + 1f).coerceIn(0f, 1.5f)
      }
      AnimationEasing.BOUNCE -> {
        (1f - cos(clamped * PI.toFloat() * 2.5f) * exp(-clamped * 3.5f)).coerceIn(0f, 1.3f)
      }
      AnimationEasing.ELASTIC -> {
        val p = clamped - 1f
        (-2.0.pow(10.0 * p) * sin((p - 0.075f) * (2f * PI.toFloat()) / 0.3f)).toFloat().coerceIn(0f, 1.4f)
      }
    }
  }

  fun interpolateVolume(keyframes: List<ClipKeyframe>, relTimeMs: Long, defaultVolume: Float = 1.0f): Float {
    if (keyframes.isEmpty()) return defaultVolume
    val sorted = keyframes.sortedBy { it.timeMs }
    if (relTimeMs <= sorted.first().timeMs) return sorted.first().volume
    if (relTimeMs >= sorted.last().timeMs) return sorted.last().volume
    var before = sorted.first()
    var after = sorted.last()
    for (i in 0 until sorted.size - 1) {
      if (relTimeMs >= sorted[i].timeMs && relTimeMs <= sorted[i + 1].timeMs) {
        before = sorted[i]
        after = sorted[i + 1]
        break
      }
    }
    val range = (after.timeMs - before.timeMs).toFloat().coerceAtLeast(1f)
    val rawT = ((relTimeMs - before.timeMs) / range).coerceIn(0f, 1f)
    val factor = computeFactor(before.interpolation, before.customCurvePoints, rawT)
    return lerp(before.volume, after.volume, factor).coerceAtLeast(0f)
  }

  fun interpolateVolume(clip: AudioClip, relTimeMs: Long): Float {
    var vol = if (clip.keyframes.isNotEmpty()) {
      interpolateVolume(clip.keyframes, relTimeMs, clip.volume)
    } else {
      clip.volume
    }
    if (clip.fadeInMs > 0L && relTimeMs < clip.fadeInMs) {
      vol *= (relTimeMs.toFloat() / clip.fadeInMs.toFloat()).coerceIn(0f, 1f)
    }
    if (clip.fadeOutMs > 0L && (clip.durationMs - relTimeMs) < clip.fadeOutMs) {
      vol *= ((clip.durationMs - relTimeMs).toFloat() / clip.fadeOutMs.toFloat()).coerceIn(0f, 1f)
    }
    return vol.coerceAtLeast(0f)
  }

  fun computeFactor(
    interpolation: KeyframeInterpolation,
    customCurvePoints: List<Float>?,
    t: Float
  ): Float {
    val clampedT = t.coerceIn(0f, 1f)
    return when (interpolation) {
      KeyframeInterpolation.LINEAR -> clampedT
      KeyframeInterpolation.EASE_IN -> clampedT * clampedT * clampedT
      KeyframeInterpolation.EASE_OUT -> 1f - (1f - clampedT) * (1f - clampedT) * (1f - clampedT)
      KeyframeInterpolation.EASE_IN_OUT -> {
        if (clampedT < 0.5f) {
          4f * clampedT * clampedT * clampedT
        } else {
          (1.0 - Math.pow((-2.0 * clampedT + 2.0), 3.0) / 2.0).toFloat()
        }
      }
      KeyframeInterpolation.HOLD -> {
        if (clampedT >= 1f) 1f else 0f
      }
      KeyframeInterpolation.CUBIC_BEZIER,
      KeyframeInterpolation.CUSTOM_CURVE -> {
        val pts = if (customCurvePoints != null && customCurvePoints.size >= 4) {
          customCurvePoints
        } else {
          listOf(0.42f, 0.0f, 0.58f, 1.0f)
        }
        solveCubicBezier(pts[0], pts[1], pts[2], pts[3], clampedT)
      }
    }
  }

  /**
   * Evaluates cubic bezier Y for a given target X in range [0, 1].
   * P0=(0,0), P1=(p1x, p1y), P2=(p2x, p2y), P3=(1,1).
   */
  fun solveCubicBezier(p1x: Float, p1y: Float, p2x: Float, p2y: Float, targetX: Float): Float {
    if (targetX <= 0f) return 0f
    if (targetX >= 1f) return 1f
    // Shared engine solver (Newton + bisection, exact to ~1e-9) instead of 14 coarse bisections.
    // x control points are clamped to [0,1] as in CSS so x(t) stays monotone; y may overshoot.
    val b = com.ahstudio.animation.curves.CubicBezierTiming(
      p1x.toDouble().coerceIn(0.0, 1.0), p1y.toDouble(), p2x.toDouble().coerceIn(0.0, 1.0), p2y.toDouble()
    )
    return b.progress(targetX.toDouble()).toFloat().coerceIn(0f, 1f)
  }

  // -----------------------------------------------------------------------------------------
  // Motion-path smoothing (finite-difference Catmull-Rom / cubic Hermite).
  //
  // POSITION follows a C1-continuous curve that passes exactly through every keyframe point,
  // so a track drawn on the motion-path editor is the track the renderer actually traces —
  // no sharp polyline corners, no zig-zag between nodes. Every other property (scale,
  // rotation, opacity, ...) keeps the exact per-segment interpolation. Preview and export
  // share this code, so what the panel draws is what the video shows.
  // -----------------------------------------------------------------------------------------

  /** Smooth position on segment [segmentIndex] (between sorted[segmentIndex] and +1) at eased factor [u]. */
  private fun smoothPathPosition(
    sorted: List<ClipKeyframe>,
    segmentIndex: Int,
    u: Float
  ): Pair<Float, Float> {
    val p1 = sorted[segmentIndex]
    val p2 = sorted[segmentIndex + 1]
    // HOLD keeps the object frozen at the segment start (no path travel).
    if (p1.interpolation == KeyframeInterpolation.HOLD) return p1.posX to p1.posY

    val p0 = if (segmentIndex > 0) sorted[segmentIndex - 1] else p1
    val p3 = if (segmentIndex + 2 < sorted.size) sorted[segmentIndex + 2] else p2
    val dt1 = (p2.timeMs - p1.timeMs).toFloat().coerceAtLeast(1f)
    // Finite-difference tangents (Barry-Goldman); one-sided where a neighbour is missing so a
    // 2-keyframe path degenerates to EXACT linear motion (back-compat with pinned behaviour).
    val m1x = if (segmentIndex > 0) (p2.posX - p0.posX) / ((p1.timeMs - p0.timeMs).toFloat().coerceAtLeast(1f) + dt1) else (p2.posX - p1.posX) / dt1
    val m1y = if (segmentIndex > 0) (p2.posY - p0.posY) / ((p1.timeMs - p0.timeMs).toFloat().coerceAtLeast(1f) + dt1) else (p2.posY - p1.posY) / dt1
    val m2x = if (segmentIndex + 2 < sorted.size) (p3.posX - p1.posX) / (dt1 + (p3.timeMs - p2.timeMs).toFloat().coerceAtLeast(1f)) else (p2.posX - p1.posX) / dt1
    val m2y = if (segmentIndex + 2 < sorted.size) (p3.posY - p1.posY) / (dt1 + (p3.timeMs - p2.timeMs).toFloat().coerceAtLeast(1f)) else (p2.posY - p1.posY) / dt1

    val clamped = u.coerceIn(0f, 1f)
    val u2 = clamped * clamped
    val u3 = u2 * clamped
    val h00 = 2f * u3 - 3f * u2 + 1f
    val h10 = u3 - 2f * u2 + clamped
    val h01 = -2f * u3 + 3f * u2
    val h11 = u3 - u2
    val x = h00 * p1.posX + h10 * dt1 * m1x + h01 * p2.posX + h11 * dt1 * m2x
    val y = h00 * p1.posY + h10 * dt1 * m1y + h01 * p2.posY + h11 * dt1 * m2y
    return x to y
  }

  /**
   * Engine-accurate position on a clip's motion path at [relTimeMs] (easing respected).
   * The motion-path editor uses this to place the playhead marker EXACTLY where the object is.
   */
  fun evaluatePathPosition(keyframes: List<ClipKeyframe>, relTimeMs: Long): Pair<Float, Float> {
    val sorted = keyframes.sortedBy { it.timeMs }
    if (sorted.isEmpty()) return 0f to 0f
    if (relTimeMs <= sorted.first().timeMs) return sorted.first().posX to sorted.first().posY
    if (relTimeMs >= sorted.last().timeMs) return sorted.last().posX to sorted.last().posY
    var segIdx = 0
    for (i in 0 until sorted.size - 1) {
      if (relTimeMs >= sorted[i].timeMs && relTimeMs <= sorted[i + 1].timeMs) {
        segIdx = i
        break
      }
    }
    val before = sorted[segIdx]
    val after = sorted[segIdx + 1]
    val range = (after.timeMs - before.timeMs).toFloat().coerceAtLeast(1f)
    val rawT = ((relTimeMs - before.timeMs) / range).coerceIn(0f, 1f)
    val factor = computeFactor(before.interpolation, before.customCurvePoints, rawT)
    return smoothPathPosition(sorted, segIdx, factor)
  }

  /**
   * Samples the REAL spatial path the object follows (same maths as the runtime, easing-independent
   * because easing only changes speed along the curve, not its shape). The motion-path editor draws
   * this so the panel always shows the true path, fully and at true shape.
   */
  fun sampleMotionPath(keyframes: List<ClipKeyframe>, samplesPerSegment: Int = 24): List<Pair<Float, Float>> {
    val sorted = keyframes.sortedBy { it.timeMs }
    if (sorted.isEmpty()) return emptyList()
    if (sorted.size == 1) return listOf(sorted[0].posX to sorted[0].posY)
    val n = samplesPerSegment.coerceIn(2, 128)
    val out = ArrayList<Pair<Float, Float>>(n * (sorted.size - 1) + 1)
    for (seg in 0 until sorted.size - 1) {
      for (s in 0 until n) {
        val u = s.toFloat() / n.toFloat()
        out.add(smoothPathPosition(sorted, seg, u))
      }
    }
    val last = sorted.last()
    out.add(last.posX to last.posY)
    return out
  }

  private fun keyframeToTransform(kf: ClipKeyframe): InterpolatedClipTransform {
    return InterpolatedClipTransform(
      scaleX = kf.scaleX,
      scaleY = kf.scaleY,
      rotation = kf.rotation,
      posX = kf.posX,
      posY = kf.posY,
      opacity = kf.opacity,
      volume = kf.volume,
      blur = kf.blur,
      brightness = kf.brightness,
      contrast = kf.contrast,
      saturation = kf.saturation,
      effectParam = kf.effectParam
    )
  }

  fun lerp(start: Float, end: Float, fraction: Float): Float {
    return start + (end - start) * fraction
  }

  private fun getEffectKeyframeVal(kf: ClipKeyframe): Float {
    return when {
      kf.opacity < 1.0f -> kf.opacity
      kf.effectParam > 0.0f -> kf.effectParam
      else -> kf.opacity
    }
  }

  fun interpolateEffectIntensity(clip: EffectClip, relTimeMs: Long): Float {
    if (clip.keyframes.isEmpty()) return clip.intensity
    val keyframes = clip.keyframes.sortedBy { it.timeMs }
    if (relTimeMs <= keyframes.first().timeMs) {
      val first = keyframes.first()
      return (getEffectKeyframeVal(first) * clip.intensity).coerceIn(0f, 1f)
    }
    if (relTimeMs >= keyframes.last().timeMs) {
      val last = keyframes.last()
      return (getEffectKeyframeVal(last) * clip.intensity).coerceIn(0f, 1f)
    }
    var before = keyframes.first()
    var after = keyframes.last()
    for (i in 0 until keyframes.size - 1) {
      if (relTimeMs >= keyframes[i].timeMs && relTimeMs <= keyframes[i + 1].timeMs) {
        before = keyframes[i]
        after = keyframes[i + 1]
        break
      }
    }
    val range = (after.timeMs - before.timeMs).toFloat().coerceAtLeast(1f)
    val rawT = ((relTimeMs - before.timeMs) / range).coerceIn(0f, 1f)
    val factor = computeFactor(before.interpolation, before.customCurvePoints, rawT)
    val vBefore = getEffectKeyframeVal(before)
    val vAfter = getEffectKeyframeVal(after)
    val interpolatedVal = lerp(vBefore, vAfter, factor)
    return (interpolatedVal * clip.intensity).coerceIn(0f, 1f)
  }
}

