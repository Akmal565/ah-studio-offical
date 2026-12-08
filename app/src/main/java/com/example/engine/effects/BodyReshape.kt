package com.example.engine.effects

import com.ahstudio.face.core.Vec2

/**
 * Body-reshape strengths stored on the clip. Every value is 0..1.
 * The compositor turns these into mesh pulls at the detected pose, not at fixed screen points.
 */
data class BodyReshapeParams(
  val reshape: Float = 0f,
  val waist: Float = 0f,
  val legs: Float = 0f,
  val shoulders: Float = 0f,
  val proportions: Float = 0f,
) {
  fun isActive(): Boolean =
    reshape > 0.001f || waist > 0.001f || legs > 0.001f || shoulders > 0.001f || proportions > 0.001f
}

object BodyReshapeCodec {
  fun encode(p: BodyReshapeParams): String? =
    if (!p.isActive()) null
    else listOf(p.reshape, p.waist, p.legs, p.shoulders, p.proportions).joinToString(",")

  fun decode(s: String?): BodyReshapeParams {
    if (s.isNullOrBlank()) return BodyReshapeParams()
    val v = s.split(',').map { it.trim().toFloatOrNull()?.coerceIn(0f, 1f) ?: 0f }
    fun at(i: Int) = v.getOrElse(i) { 0f }
    return BodyReshapeParams(at(0), at(1), at(2), at(3), at(4))
  }
}

/** One upright-normalized pose (0..1, origin top-left). Missing joints are null. */
data class BodyPose(
  val leftShoulder: Vec2?,
  val rightShoulder: Vec2?,
  val leftHip: Vec2?,
  val rightHip: Vec2?,
  val leftKnee: Vec2?,
  val rightKnee: Vec2?,
  val leftAnkle: Vec2?,
  val rightAnkle: Vec2?,
  /** Overall detection quality 0..1: the fraction of tracked joints that passed the likelihood
   *  gate. Warp strengths scale with it so a half-detected pose cannot squeeze the body hard. */
  val confidence: Float = 1f,
  /** Extended BlazePose joints (same detection, captured for the pose-overlay effects).
   *  Null when that joint did not pass the likelihood gate; the skeleton draws only real bones. */
  val leftElbow: Vec2? = null,
  val rightElbow: Vec2? = null,
  val leftWrist: Vec2? = null,
  val rightWrist: Vec2? = null,
  val nose: Vec2? = null,
  /** Detected eye landmarks (same BlazePose result) for the eye-anchored overlay effects
   *  (Flame Eyes / Lightning Eyes). Null when the eye did not pass the likelihood gate —
   *  eye effects honestly draw nothing rather than inventing a face position. */
  val leftEye: Vec2? = null,
  val rightEye: Vec2? = null,
) {
  /** The vertical torso axis (average of available shoulder/hip x) used to mirror one-sided ops. */
  fun bodyCenterX(): Float? {
    val xs = listOfNotNull(leftShoulder?.x, rightShoulder?.x, leftHip?.x, rightHip?.x)
    if (xs.size < 2) return xs.singleOrNull()
    return xs.average().toFloat()
  }
}

interface BodyPoseSource {
  fun poseAt(clipId: String, sourceTimeUs: Long, blocking: Boolean): BodyPose?

  /**
   * Timestamp-keyed pose history for [clipId], oldest first, newest within [maxAgeUs] of the
   * LATEST entry. Drives the trail/particle overlay effects; default empty so sources without
   * history support simply render no trail (honest, never a fake path).
   */
  fun poseHistory(clipId: String, maxAgeUs: Long): List<Pair<Long, BodyPose>> = emptyList()

  /**
   * Invoked off the GL thread with the clip id after a NEW detection landed in the cache. The
   * editor uses it to re-render a paused preview (the same contract as
   * [com.example.engine.ai.cutout.SubjectCutoutRegistry.onMaskReady]); without it a paused frame
   * that was rendered before the first detection would never pick the effect up.
   */
  var onPoseDetected: ((String) -> Unit)?

  /**
   * Bulk-warm the exact timestamps [timesUs] the export render loop will ask for, before the
   * encoder starts. The default warms sequentially with blocking lookups (the body tracker's
   * per-clip retriever lock serialises same-clip detection anyway); sources with real parallel
   * capacity can override. Returns the count warmed.
   */
  fun warmAll(clipId: String, timesUs: List<Long>, deadlineMs: Long): Int {
    var warmed = 0
    for (t in timesUs) {
      if (System.currentTimeMillis() >= deadlineMs) break
      if (runCatching { poseAt(clipId, t, true) }.isSuccess) warmed++
    }
    return warmed
  }

  /**
   * Fire-and-forget prefetch of upcoming timestamps WHILE the render loop runs. Must never block
   * and never throw; the default is a no-op for sources without async capacity.
   */
  fun requestAhead(clipId: String, timesUs: List<Long>) = Unit
}

object BodyWarpRegistry {
  /** Committed reshape params (hydrated from the timeline). */
  @Volatile private var params: Map<String, BodyReshapeParams> = emptyMap()

  /** Draft params set by the Effects panel BEFORE the checkmark commit (preview only). */
  @Volatile private var draft: Pair<String, BodyReshapeParams>? = null

  @Volatile var poseSource: BodyPoseSource? = null

  fun update(next: Map<String, BodyReshapeParams>) {
    params = next.filterValues { it.isActive() }
  }

  /**
   * Shows [clipId] with [draftParams] instead of its committed reshape (tap-preview). Committing
   * re-hydrates [params] from the timeline; [clearDraft] restores the committed look on X.
   */
  fun updateDraft(clipId: String, draftParams: BodyReshapeParams) {
    draft = clipId to draftParams
  }

  fun clearDraft() {
    draft = null
  }

  /**
   * True while a tap-preview reshape draft exists. The playback engine's compositor-activation
   * self-heal reads this (next to [com.example.engine.effects.master.BodyEffectsDraftRegistry.isActive])
   * to detect a draft FLAG that outlived its draft - a stale flag used to force the compositor on
   * forever after the draft was removed from outside the Effects panel.
   */
  val hasActiveDraft: Boolean get() = draft != null

  fun paramsFor(clipId: String?, includeDraft: Boolean = true): BodyReshapeParams? {
    if (clipId == null) return null
    val d = draft
    if (includeDraft && d != null && d.first == clipId) return d.second
    return params[clipId]
  }

  fun clear() {
    params = emptyMap()
    draft = null
    poseSource = null
  }
}
