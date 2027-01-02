package com.example.engine.effects.master

import android.content.Context
import com.example.domain.model.VideoClip
import com.example.engine.ai.MlKitDetectorPool
import com.example.engine.media.VideoThumbnailManager
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.pose.PoseLandmark
import java.util.concurrent.TimeUnit

/**
 * Honest person-presence check for Body Effect previews (spec: "agar person detect nahi hota to
 * suitable fallback ya clear message dikhayen — fake successful preview na dikhayen").
 *
 * A Body Effect (mask FX or pose overlay) draws NOTHING on a frame without a detectable person —
 * that is the correct, honest rendering behaviour. This probe makes that silence VISIBLE: when a
 * body draft activates, it checks the effect-window's anchor frame with the SAME detection stack
 * the effects themselves use ([VideoThumbnailManager] frame extraction + the pooled BlazePose
 * detector) and reports a decisive [Presence.ABSENT] so the panel can show a clear message
 * instead of a preview that quietly shows an unchanged frame.
 *
 * Honesty contract:
 *  - [Presence.PRESENT] / [Presence.ABSENT] are only returned from a REAL completed detection;
 *  - any failure (frame extraction, detector error) returns null = UNKNOWN, and the caller must
 *    show NO message — an inconclusive probe never claims a person is or is not there;
 *  - the person rule mirrors [com.example.engine.effects.ClipBodyTracker] exactly: at least one
 *    of the 8 core body joints with in-frame likelihood >= [MIN_JOINT_LIKELIHOOD]. The effects
 *    draw with that same rule, so "probe says absent" and "effect draws nothing" always agree.
 */
object BodyPersonPresenceProbe {

  enum class Presence { PRESENT, ABSENT }

  /** The core tracked joints: shoulders, hips, knees, ankles (ClipBodyTracker's set). */
  const val CORE_JOINT_COUNT = 8

  /** Same likelihood gate [com.example.engine.effects.ClipBodyTracker] applies to every landmark. */
  const val MIN_JOINT_LIKELIHOOD = 0.35f

  /**
   * Pure decision: a person counts as present when AT LEAST ONE core joint passes the likelihood
   * gate — the exact rule [com.example.engine.effects.ClipBodyTracker] uses to accept a detection.
   */
  fun decide(coreJointsPastGate: Int): Presence =
    if (coreJointsPastGate > 0) Presence.PRESENT else Presence.ABSENT

  /** Pure seam over landmark likelihoods (null = landmark missing entirely). */
  fun countCoreJoints(likelihoods: List<Float?>): Int =
    likelihoods.take(CORE_JOINT_COUNT).count { it != null && it >= MIN_JOINT_LIKELIHOOD }

  private val CORE_JOINT_TYPES = listOf(
    PoseLandmark.LEFT_SHOULDER, PoseLandmark.RIGHT_SHOULDER,
    PoseLandmark.LEFT_HIP, PoseLandmark.RIGHT_HIP,
    PoseLandmark.LEFT_KNEE, PoseLandmark.RIGHT_KNEE,
    PoseLandmark.LEFT_ANKLE, PoseLandmark.RIGHT_ANKLE,
  )

  /**
   * One-shot probe of [clip]'s frame at [atSourceMs] (media time). Suspending frame extraction +
   * blocking inference; call from a coroutine off the UI thread. Returns null when the probe
   * could not decide (no frame / detector failure).
   */
  suspend fun probe(context: Context, clip: VideoClip, atSourceMs: Long): Presence? {
    // PHOTO targets are probed too: VideoThumbnailManager decodes image URIs directly
    // (BitmapFactory path) and BlazePose detects on stills via InputImage.fromBitmap — the old
    // isVideo early-return made every photo-targeted body effect skip the honesty probe.
    // VideoThumbnailManager may return its CACHED bitmap instance — never recycle the result.
    val bmp = try {
      VideoThumbnailManager.getThumbnail(context, clip.uri, atSourceMs, 480, 480, true, clip.rotationDegrees)
    } catch (c: kotlin.coroutines.cancellation.CancellationException) {
      throw c
    } catch (t: Throwable) {
      null
    } ?: return null
    return try {
      val pose = Tasks.await(
        MlKitDetectorPool.poseDetector().process(InputImage.fromBitmap(bmp, 0)),
        8, TimeUnit.SECONDS
      )
      val likelihoods = CORE_JOINT_TYPES.map { type -> pose.getPoseLandmark(type)?.inFrameLikelihood }
      decide(countCoreJoints(likelihoods))
    } catch (c: kotlin.coroutines.cancellation.CancellationException) {
      throw c
    } catch (t: Throwable) {
      null
    }
  }
}
