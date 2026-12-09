package com.example.engine.effects.master

import com.example.engine.effects.BodyPose

/**
 * Concrete visual mode executed by BodyMaskFxStage for the mask-based Body Effects. Every mode
 * is a distinct shader branch driven by the REAL on-device subject mask
 * (SubjectCutoutStage.ensureMask -> ML Kit foreground confidence) - never a fixed rectangle.
 */
enum class BodyMaskMode(val label: String) {
  /** Flat colour fill of the detected person region (adjustable colour + opacity). */
  SILHOUETTE("Silhouette"),
  /** Glowing outline extracted from the mask edge (dilate-erode) with a soft halo. */
  NEON_OUTLINE("Neon outline"),
  /** Soft luminous glow over / around the detected silhouette. */
  GLOW("Glow"),
  /** Pixelate only the person's region; the background keeps its detail. */
  PIXELATE("Pixelate"),
  /** Blur only the person's region; the background keeps its detail. */
  BLUR("Blur"),
  /** Highlight the person and dim the rest of the frame. */
  SPOTLIGHT("Spotlight"),

  // ---- The ACTIVE preset set (animated, deterministic in preview and export via uTimeMs) ----

  /** Glowing double: a luminous ghost copy of the person offset from the real silhouette. */
  GHOST_DOUBLE("Glowing double"),
  /** Animated ink sketch outline tracing the person's real mask edge. */
  HAND_DRAWN("Hand-drawn outline"),
  /** Animated electric arcs running along the person's mask edge. */
  ELECTRIC_BORDER("Electric border"),
  /** Burning ember edge eating into the person region from the mask boundary. */
  ELECTRIC_BURN("Electric burn"),
  /** Glass flash and shatter streaks laid over the person region. */
  FLASH_GLASSING("Flash glassing"),
}

/**
 * Concrete drawing executed by BodyPoseCanvasStage for the pose-based Body Effects. Every kind
 * renders from ACTUAL BlazePose landmarks/history - never from fixed screen coordinates.
 */
enum class BodyPoseOverlayKind(val label: String) {
  /** Pose landmarks + skeletal connections drawn from the detected joints. */
  SKELETON("Skeleton"),
  /** The same detected skeleton with a neon glow treatment. */
  NEON_SKELETON("Neon skeleton"),
  /** Fading trail of the tracked hand/nose movement over recent frames (timestamp-aware). */
  POSE_TRAIL("Pose trail"),
  /** Deterministic particles emitted along the tracked landmark motion. */
  PARTICLE_TRAIL("Particle trail"),

  // ---- The ACTIVE preset set (all deterministic functions of landmarks + timestamp) ----

  /** Animated flames anchored on the detected eye landmarks. */
  FLAME_EYES("Flame eyes"),
  /** Jagged lightning bolts flickering around the detected eye landmarks. */
  LIGHTNING_EYES("Lightning eyes"),
  /** Butterflies orbiting the tracked body centre, wings flapping on the clock. */
  BUTTERFLY_DREAMS("Butterfly dreams"),
  /** Ribbon streamer strokes drawn along the tracked movement trail. */
  STREAMER_STROKE("Streamer stroke"),
  /** Impact burst (ring + speed lines) pulsing at the tracked torso/head anchor. */
  STRUCK("Struck"),
}

/** One pending (not yet committed) Body Effect previewed from the panel tap. */
data class BodyEffectsDraft(
  val clipId: String,
  val definition: MasterEffectDefinition,
  val intensity: Float,
  /** ARGB tint for colour-capable mask effects; null = the definition's default colour. */
  val colorArgb: Long? = null,
)

/**
 * Preview-only bridge between the Effects panel and the GPU compositor for the clip-based
 * (EffectType-carrying) Body Effects. Tapping a card puts a draft here and the compositor renders
 * it on the next frame; the checkmark commits through [EffectsEngine] (which hydrates the timeline
 * and makes the effect a real EffectClip), the cross clears the draft so the committed look returns.
 *
 * Drafts NEVER reach export: the stage consumers only read the draft when `blocking == false`
 * (the live preview), so an export always renders committed effects.
 */
object BodyEffectsDraftRegistry {
  // One atomic state avoids observing a draft and a None selection simultaneously.
  private data class State(val clipId: String, val draft: BodyEffectsDraft?)
  @Volatile private var state: State? = null

  /** Remote lineage's draft-change hook: invoked on every set/suppress/clear. */
  @Volatile var onDraftChanged: (() -> Unit)? = null

  /**
   * Monotonic counter of user selections. Bumped on every [set]; read by the render params so
   * the GPU stages can distinguish "the user tapped a preset again" (re-arm failure latches,
   * fresh retry) from "the same selection keeps rendering". Volatile: written from the UI
   * thread, read from the GL thread.
   */
  @Volatile var selectionEpoch: Long = 0
    private set

  fun set(d: BodyEffectsDraft) {
    selectionEpoch += 1
    state = State(d.clipId, d)
    onDraftChanged?.invoke()
  }

  /** Preview the original on this clip; committed state is unchanged until confirmation. */
  fun suppress(clipId: String) {
    state = State(clipId, null)
    onDraftChanged?.invoke()
  }

  fun suppressesFor(clipId: String?, blocking: Boolean): Boolean {
    val current = state ?: return false
    return !blocking && clipId != null && current.clipId == clipId && current.draft == null
  }

  /** Clip-based drafts replace the previous body preset, including an older reshape. */
  fun replacesFor(clipId: String?, blocking: Boolean): Boolean =
    !blocking && clipId != null && state?.clipId == clipId

  /** The draft for [clipId], or null. [blocking] = true (export) never sees a draft. */
  fun draftFor(clipId: String?, blocking: Boolean): BodyEffectsDraft? {
    if (blocking || clipId == null) return null
    val current = state ?: return null
    return current.draft?.takeIf { current.clipId == clipId && !it.definition.isRouteOnly }
  }

  fun clear() {
    if (state == null) return
    state = null
    onDraftChanged?.invoke()
  }

  /** Includes a None preview, which also requires the compositor. */
  val isActive: Boolean get() = state != null

}

/** Shared tuning for the pose-canvas overlays (also consumed by the deterministic-math tests). */
object BodyPoseOverlaySpec {
  /** How much pose history the trails keep visible, in microseconds. */
  const val TRAIL_WINDOW_US = 1_200_000L

  /** Particle lifetime in microseconds (deterministic function of history + current time). */
  const val PARTICLE_LIFETIME_US = 900_000L

  /** Eyes have their own ML likelihood gate; core-joint coverage is unrelated to a close-up. */
  fun confidenceGate(kind: BodyPoseOverlayKind, pose: BodyPose): Float? = when (kind) {
    BodyPoseOverlayKind.FLAME_EYES, BodyPoseOverlayKind.LIGHTNING_EYES ->
      if (pose.leftEye != null || pose.rightEye != null) 0f else null
    else -> when {
      // The torso anchor set is the ENTRY condition: without both shoulders there is no
      // credible frame of reference for any torso-drawn overlay, regardless of how high
      // BlazePose scores the frame — a legs-only close-up (no shoulders, confidence 0.5)
      // used to slip through the plain confidence branch and draw from knee/ankle guesses.
      pose.leftShoulder != null && pose.rightShoulder != null -> when {
        pose.confidence >= 0.35f -> 0.35f
        // CROPPED-FRAMING fallback: BlazePose reports knees/ankles with a conservative
        // inFrameLikelihood, so a torso/two-shoulder close-up (a very common talking-head or
        // half-body shot) scored 2/8 = 0.25 and EVERY torso-drawn overlay silently rendered
        // nothing while the panel showed the preset as selected. Accept the pose with a
        // lowered gate (0.25 = the confidence a shoulders-only pose carries): the canvas
        // draws only the joints that are actually present.
        else -> 0.25f
      }
      else -> null
    }
  }

  /**
   * The landmark whose motion drives trails/particles: tracked hands when detected, else the
   * nose, else the torso centre. Chosen per pose so a cropped body still produces a trail.
   */
  fun trailAnchor(pose: BodyPose): com.ahstudio.face.core.Vec2? {
    val wrists = listOfNotNull(pose.leftWrist, pose.rightWrist)
    if (wrists.isNotEmpty()) {
      return com.ahstudio.face.core.Vec2(
        wrists.map { it.x }.average().toFloat(),
        wrists.map { it.y }.average().toFloat()
      )
    }
    pose.nose?.let { return it }
    return pose.bodyCenterX()?.let { cx ->
      val ys = listOfNotNull(pose.leftShoulder?.y, pose.rightShoulder?.y)
      com.ahstudio.face.core.Vec2(cx, if (ys.isEmpty()) 0.5f else ys.average().toFloat())
    }
  }
}
