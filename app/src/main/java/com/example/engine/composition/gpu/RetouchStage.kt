package com.example.engine.composition.gpu

import android.opengl.GLES20
import android.util.Log
import com.ahstudio.face.deformation.FaceWarpMapper
import com.ahstudio.face.rendering.FaceWarpPass
import com.example.domain.model.VideoClip
import com.example.engine.InterpolatedClipTransform
import com.example.engine.effects.BodyWarpRegistry
import com.example.engine.retouch.RetouchEngineHost
import com.example.engine.retouch.core.RetouchConfig
import com.example.engine.retouch.core.RetouchManager
import com.example.engine.retouch.detection.RetouchDetection
import com.example.engine.retouch.render.RetouchRenderEngine
import com.example.engine.retouch.cleanup.ObjectCleanupEngine
import com.example.engine.retouch.video.RetouchFrameProcessor
import com.example.engine.retouch.video.FaceRetouchPlan
import com.example.engine.retouch.video.FrameRetouchPlan

/**
 * The Master Retouch compositor stage. Runs the ENTIRE retouch stack (cleanup -> per-face
 * skin/sculpt/eyes-lips/makeup/hair/lighting -> body channels) for one clip on the frame
 * chain shared by PREVIEW and EXPORT - the same single shared evaluation, so what the user
 * sees is what is exported.
 *
 * Pass-through when the clip has no retouch state, when Before/After compare is on, or when
 * no face/pose geometry is available in preview (never stalls the GL thread; the export path
 * blocks on deterministic tracking exactly like FaceWarpStage/ClipFaceTracker).
 */
class RetouchStage {

  private val renderEngine = RetouchRenderEngine()
  private val warpPass = FaceWarpPass()
  private val bodyWarpStage = BodyWarpStage()
  private val fboCleanup = GlFramebuffer()
  private val fboFill = GlFramebuffer()

  /**
   * Preview kill-switch. LATCHING IS BOUNDED, not one-strike: a single transient preview error
   * (a framebuffer that failed during a surface resize, a decoder texture that was not ready for
   * one frame, an OOM-ish GL error) used to disable the WHOLE retouch stage for the rest of the
   * session while the panel kept reporting the tools as applied - the reported "retouch sliders
   * stop having any effect" bug. The stage now passes frames through on failure and only latches
   * after repeated consecutive failures; one rendered frame resets the counter and
   * [onContextLost] (new GL context) fully re-arms the stage.
   */
  private var disabled = false
  private var consecutivePreviewFailures = 0
  /**
   * Wall-clock (SystemClock.elapsedRealtime) when the stage was last latched OFF by the
   * 5-strike guard. Used by the time-bounded auto-rearm in [apply]: after [DISABLED_AUTO_REARM_MS]
   * has elapsed, the latch is cleared and the next frame gets to retry. Without this, a
   * transient 5-frame streak (e.g. a surface resize, a one-frame decoder unavailability)
   * would keep retouch off for the entire GL context's lifetime — exactly the "presets do
   * nothing for the rest of the session" report. The re-arm only runs once per streak: if
   * the next render fails again, the latch sets `disabledAtMs` to the new time and the
   * window restarts. A successful render resets `consecutivePreviewFailures` to 0 AND
   * clears `disabledAtMs` (so a future streak starts a fresh window).
   */
  private var disabledAtMs: Long = 0L

  /** Last time the preview took a real input/output pixel diff (throttles the readback). */
  private var lastDiffAtMs: Long = 0L

  /** Per-face smoothed-vertex history for the Temporal Smooth tool (per GL context). */
  private val meshHistory = HashMap<String, Pair<Long, FloatArray>>()

  /** Hair seed sampling: strokes fingerprint the seed was last sampled for, per clip. */
  private var hairSeedStrokesFp: Long = 0L

  // Positional relight uniform staging (MAX_LIGHTS = 6, reused every frame - the light pass
  // must not allocate on the GL thread; sliders move at 60Hz).
  private val lightPosArr = FloatArray(6 * 3)
  private val lightShapeArr = FloatArray(6 * 4)
  private val lightLookArr = FloatArray(6 * 4)
  private val lightColorArr = FloatArray(6 * 3)

  fun apply(
    clip: VideoClip?,
    timelinePosMs: Long,
    srcTex: Int,
    width: Int,
    height: Int,
    blocking: Boolean,
    transform: InterpolatedClipTransform? = null,
    placementOverride: FaceWarpMapper.Placement? = null,
    maskStage: SubjectCutoutStage? = null,
  ): Int {
    if (disabled) {
      // Time-bounded auto-rearm (skin-presets audit B6, LOW follow-up): instead of staying
      // latched OFF for the entire GL context's lifetime, the stage re-arms itself after
      // DISABLED_AUTO_REARM_MS so a transient 5-failure streak (e.g. a surface resize) does
      // not silently kill retouch for the rest of the session. The next frame re-attempts
      // the full render; if it succeeds, `consecutivePreviewFailures` resets to 0 and the
      // latch stays cleared; if it fails again the catch-block below re-latches and starts a
      // new window. This bounds the silenced window instead of leaving it unbounded.
      if (disabledAtMs != 0L && android.os.SystemClock.elapsedRealtime() - disabledAtMs >= DISABLED_AUTO_REARM_MS) {
        disabled = false
        consecutivePreviewFailures = 0
        disabledAtMs = 0L
        com.example.diagnostics.CrashReport.breadcrumb("retouch: stage auto-rearmed after DISABLED_AUTO_REARM_MS cooldown")
        Log.i(TAG, "Retouch stage auto-rearmed after ${DISABLED_AUTO_REARM_MS}ms cooldown; retrying next frame")
      } else {
        return srcTex
      }
    }
    if (clip == null || srcTex <= 0 || width <= 0 || height <= 0) return srcTex
    val state = RetouchEngineHost.stateOf(clip.id) ?: run {
      // No retouch state at all is a legitimate pass-through, and the UI must say so instead of
      // showing a "Live preview" pill for a clip with nothing applied.
      if (!blocking) com.example.engine.retouch.lighting.RelightLayoutCache.clearForClip(clip.id)
      com.example.engine.retouch.RetouchRenderFeedback.noteBlocked("No retouch applied to this clip")
      return srcTex
    }
    if (!state.enabled) {
      if (!blocking) com.example.engine.retouch.lighting.RelightLayoutCache.clearForClip(clip.id)
      com.example.engine.retouch.RetouchRenderFeedback.noteBlocked("Retouch is switched off for this clip")
      return srcTex
    }
    if (state.isIdentity()) {
      if (!blocking) com.example.engine.retouch.lighting.RelightLayoutCache.clearForClip(clip.id)
      com.example.engine.retouch.RetouchRenderFeedback.noteBlocked("All retouch values are at zero")
      return srcTex
    }
    if (RetouchEngineHost.isBypassed(clip.id)) {
      // Hold-to-compare is a render-only bypass: the pill must not claim a processed frame.
      if (!blocking) com.example.engine.retouch.lighting.RelightLayoutCache.clearForClip(clip.id)
      com.example.engine.retouch.RetouchRenderFeedback.noteBlocked("Showing original (hold-to-compare)")
      return srcTex
    }

    return try {
      val out = renderInternal(clip, timelinePosMs, srcTex, width, height, blocking, transform, placementOverride, maskStage, state)
      consecutivePreviewFailures = 0
      // A successful render resets the auto-rearm window so a future 5-strike starts a fresh
      // 30s clock instead of inheriting the old one.
      disabledAtMs = 0L
      com.example.engine.retouch.RetouchRenderFeedback.clearBlocked()
      out
    } catch (t: Throwable) {
      Log.e(TAG, "SKIN_PROCESSING_FAILED clip=${clip?.id} t=${timelinePosMs}ms status=pass-through", t)
      Log.e(TAG, "Retouch stage failed; passing frames through", t)
      if (blocking) throw t
      consecutivePreviewFailures++
      com.example.engine.retouch.RetouchRenderFeedback.noteBlocked(
        "Retouch pass failed (${consecutivePreviewFailures}/$MAX_CONSECUTIVE_PREVIEW_FAILURES): " +
          "${t.javaClass.simpleName}: ${t.message ?: "no message"}"
      )
      if (consecutivePreviewFailures >= MAX_CONSECUTIVE_PREVIEW_FAILURES && !disabled) {
        disabled = true
        disabledAtMs = android.os.SystemClock.elapsedRealtime()
        com.example.diagnostics.CrashReport.breadcrumb(
          "retouch: stage disabled after $consecutivePreviewFailures consecutive preview failures (${t.javaClass.simpleName})"
        )
        com.example.engine.retouch.RetouchRenderFeedback.noteBlocked(
          "Retouch engine disabled after $consecutivePreviewFailures consecutive preview failures " +
            "(${t.javaClass.simpleName}: ${t.message ?: "no message"}); auto-retrying in ${DISABLED_AUTO_REARM_MS}ms"
        )
        Log.e(TAG, "Retouch stage latched OFF for ${DISABLED_AUTO_REARM_MS}ms (auto-rearm) after $consecutivePreviewFailures consecutive preview failures")
      }
      srcTex
    }
  }

  private fun renderInternal(
    clip: VideoClip,
    timelinePosMs: Long,
    srcTex: Int,
    width: Int,
    height: Int,
    blocking: Boolean,
    transform: InterpolatedClipTransform?,
    placementOverride: FaceWarpMapper.Placement?,
    maskStage: SubjectCutoutStage?,
    state: com.example.engine.retouch.state.RetouchState,
  ): Int {
    // FAILURE ISOLATION (root cause of "a preset is selected but the face never changes"):
    // ensurePrograms() used to be one all-or-nothing gate - if ANY of the seven retouch
    // programs failed to link, the ENTIRE stage latched off and every frame passed through
    // untouched while the panel kept reporting the preset as applied. The skin program is the
    // one that carries the skin presets, so it must not depend on makeup/hair/relight linking.
    // ensurePrograms() now returns per-program availability and the stage renders the passes it
    // can and reports (loudly, once) the ones it cannot.
    val programs = renderEngine.ensurePrograms()
    if (!programs.skin && !programs.beauty && !programs.makeup && !programs.hair && !programs.light &&
      !programs.cleanup && !programs.blur
    ) {
      if (blocking) throw IllegalStateException("Retouch shaders failed to compile: ${programs.brokenNames()}")
      // Nothing usable in this GL context (retrying recompiles the same broken sources every
      // frame), so latch; onContextLost re-arms it.
      if (!disabled) {
        disabled = true
        disabledAtMs = android.os.SystemClock.elapsedRealtime()
        com.example.diagnostics.CrashReport.breadcrumb(
          "retouch: stage disabled - no retouch shader compiled (${programs.brokenNames()})"
        )
        com.example.engine.retouch.RetouchRenderFeedback.noteBlocked(
          "Retouch engine disabled: no shader program compiled (${programs.brokenNames()}); auto-retrying in ${DISABLED_AUTO_REARM_MS}ms"
        )
      }
      return srcTex
    }
    val placement = placementOverride ?: faceClipPlacement(clip, timelinePosMs, width, height, transform)
    val sourceTimeUs = faceSourceTimeUs(clip, timelinePosMs)

    // --- geometry (same sources as the face-warp stack; blocking contract identical) ---
    val meshes = try {
      RetouchDetection.meshesAt(clip.id, sourceTimeUs, blocking)
    } catch (t: Throwable) {
      if (blocking) throw t
      emptyList()
    }
    val pose = try {
      BodyWarpRegistry.poseSource?.poseAt(clip.id, sourceTimeUs, blocking)
    } catch (t: Throwable) {
      if (blocking) throw t
      null
    }

    // Advanced > Temporal Smooth: landmark/mask stabilization across frames. The EMA history is
    // per stage instance, so preview and export each stay deterministic in frame order.
    // Default ON (2026-12-28, 20-agent audit): the smoothing stack used to default to OFF, so a
    // fresh install rendered raw per-frame meshes - jitter that the detector-level smoother (now
    // alive after the assignTrack units fix) plus this stage-level EMA are designed to absorb.
    // An explicit Advanced slider value still wins.
    val temporal = (state.advanced["temporal"] ?: RetouchConfig.DEFAULT_TEMPORAL).coerceIn(0f, 1f)
    val smoothedMeshes = com.example.engine.retouch.video.RetouchTemporalSmoother.smooth(
      meshes, temporal, sourceTimeUs, meshHistory, historyKeyPrefix = clip.id,
    )
    // SKIN_DETECTION_RESULT: how many valid face regions detection produced for this frame
    // (empty = the mask would be empty and the pass passes the original through).
    skinLogThrottled("detect") {
      "SKIN_DETECTION_RESULT clip=${clip.id} tUs=$sourceTimeUs meshes=${smoothedMeshes.size} " +
        "faces=${smoothedMeshes.joinToString(",") { it.faceKey }} " +
        "approx=${smoothedMeshes.any { it.isApproximate }} mode=${if (blocking) "export" else "preview"}"
    }

    // --- THE single shared evaluation ---
    // Clip-local media time (speed/trim/reverse aware): the relight keyframes are anchored to
    // the clip's own media, exactly like the face detection queries.
    val clipLocalMs = faceSourceTimeUs(clip, timelinePosMs) / 1000L
    val plan = RetouchFrameProcessor.buildPlan(
      clip.id, timelinePosMs, state, RetouchManager.get().registry, smoothedMeshes, pose,
      clipLocalMs,
      // Serve-strength decay (2026-12-28 BUG-B fix): meshes served from the nearest-hold window
      // are older than the frame being presented; their retouch strength decays with age so a
      // lagging mask fades out instead of sitting visibly off the moving face. Exact/freshly
      // analyzed meshes (paused frames, export blocking) are at scale 1 - no visual change.
      serveScale = com.example.engine.retouch.video.RetouchServePolicy.strengthScale(
        com.example.engine.retouch.video.RetouchServePolicy.meshAgeUs(sourceTimeUs, smoothedMeshes)
      ),
    )

    // ---- EXPORT GUARD (plan-driven, NOT global) -------------------------------------------
    // It used to be `if (blocking && !programs.skinRenderable) throw`, evaluated before any plan
    // existed. That failed EVERY export whose SKIN/BLUR program was missing - including exports
    // whose only retouch was makeup, hair, beauty or relighting, which do not need the skin
    // shader at all. The guard must fire only when the frame actually asks for skin work.
    // SKIN **and** BLUR are both required: the skin shader samples uBlurTex (the broad LF
    // reference produced by BLUR_FS), so a present SKIN program with a missing BLUR is still a
    // skin pass that cannot render correctly.
    if (blocking && !programs.skinRenderable) {
      val skinPlans = plan.faces.count { it.skin?.rendersSkin == true }
      if (skinPlans > 0) {
        throw IllegalStateException(
          "Skin retouch is active on $skinPlans face(s) but its shader failed to compile " +
            "(SKIN+BLUR required): ${programs.brokenNames()}",
        )
      }
      // No active skin work: the other passes (beauty / makeup / hair / lighting / cleanup /
      // body) are independent programs and this export is perfectly renderable.
      skinLogThrottled("export_no_skin") {
        "SKIN_EXPORT_WITHOUT_SKIN_PROGRAM clip=${clip.id} broken=${programs.brokenNames()} " +
          "- no active skin plan; other retouch passes continue"
      }
      com.example.engine.retouch.RetouchRenderFeedback.noteBlocked(
        "Skin shader unavailable (${programs.brokenNames()}); skin effects are skipped for this clip",
      )
    }
    // SKIN_ENGINE_CALLED: the plan the shared evaluation produced (skin pass present = the skin
    // preset's uniforms will be set on the skin shader this frame).
    skinLogThrottled("plan") {
      "SKIN_ENGINE_CALLED clip=${clip.id} t=${timelinePosMs}ms faces=${plan.faces.size} " +
        "skinPlans=${plan.faces.count { it.skin != null }} " +
        "skinParams=" + plan.faces.firstOrNull { it.skin != null }?.skin?.let { s ->
          "smooth=${s.smooth} blemish=${s.blemish} wrinkle=${s.wrinkle} restore=${s.textureRestore} " +
            "toneEven=${s.toneEven} darkCircle=${s.darkCircle} adaptive=${s.adaptive} detail=${s.detail}"
        } + " cleanup=${plan.cleanup != null}"
    }
    if (plan.isEmpty) {
      if (!blocking) {
        RetouchEngineHost.noteResolvedSplitX(clip.id, null)
        com.example.engine.retouch.lighting.RelightLayoutCache.clearForClip(clip.id)
        // Honest "no renderable result" feedback (e.g. state active but no face detected):
        // the pill must NOT claim a live processed frame here (spec: report accurately).
        // faceCount is the REAL detection count - a non-empty detection with an empty plan
        // (active-but-not-renderable state) must show "no change", never "No face detected".
        com.example.engine.retouch.RetouchRenderFeedback.notePreview(clip.id, false, smoothedMeshes.size)
      }
      return srcTex
    }

    // Honesty contract: when face passes are configured but no face geometry exists at this
    // frame, NOTHING face-specific may render (no synthesized masks, no arbitrary regions) and
    // the reason must be visible in the logs + UI. plan.faces is empty exactly then, because
    // buildPlan only creates face plans from real detected meshes.
    if (plan.faces.isEmpty()) {
      val status = com.example.engine.retouch.detection.RetouchDetection.statusFor(clip.id)
      skinLogThrottled("no_face") {
        "SKIN_NO_FACE clip=${clip.id} t=$sourceTimeUs reason=${status?.reason ?: "not_queried"} " +
          "- face retouch NOT applied this frame (no synthesized mask)"
      }
    } else if (plan.faces.any { it.mesh.isApproximate }) {
      skinLogThrottled("approx_face") {
        "SKIN_FACE_APPROXIMATE clip=${clip.id} t=$sourceTimeUs " +
          "faces=${plan.faces.size} - box-level fallback regions (no 468-point mesh)"
      }
    }

    // ---- MANDATORY DETECTION LOG: face count + per-face bbox, once per second ------------
    // Without this a device log cannot answer "did detection find the face at all?", which is
    // the first question for any "preset does nothing" report.
    if (plan.faces.isNotEmpty()) {
      skinLogThrottled("detect") {
        val boxes = plan.faces.joinToString(" ") { f ->
          val b = f.mesh.bounds
          "${f.mesh.faceKey}[%.3f,%.3f,%.3f,%.3f]".format(b[0], b[1], b[2], b[3])
        }
        "SKIN_FACE_DETECTED clip=${clip.id} t=${timelinePosMs}ms faces=${plan.faces.size} " +
          "bbox_ltrb_normalized=$boxes approx=${plan.faces.count { it.mesh.isApproximate }}"
      }
    }

    // ---- MANDATORY PRESET LOG: what the user selected and at what strength -----------------
    // Names the actual plan values that drive the skin pass, so "the preset is selected" can be
    // checked against "the shader received non-zero uniforms".
    skinLogThrottled("preset") {
      val look = plan.faces.firstOrNull()?.skin
      // PARENTHESIS MATTER: `"a" + "b".format(...)` applies format() to the SECOND literal only,
      // so the first five placeholders stayed literal text and five values were silently dropped
      // (verified on the JVM). One template, one call, all eleven values.
      val lookText = look?.let { sk ->
        ("lookAmount=%.2f brightness=%.2f exposure=%.2f contrast=%.2f saturation=%.2f " +
          "warmth=%.2f temperature=%.2f tint=%.2f skinTone=%.2f smooth=%.2f blemish=%.2f").format(
          sk.lookAmount, sk.toneBrightness, sk.toneExposure, sk.toneContrast, sk.toneSaturation,
          sk.toneWarmth, sk.toneTemperature, sk.toneTint, sk.toneSkinTone, sk.smooth, sk.blemish,
        )
      } ?: "no_skin_plan"
      ("SKIN_PRESET_APPLIED clip=${clip.id} t=${timelinePosMs}ms master=%.2f faces=${plan.faces.size} %s")
        .format(plan.masterIntensity, lookText)
    }

    // Save GL state like every other stage.
    val prevFbo = IntArray(1); GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, prevFbo, 0)
    val prevViewport = IntArray(4); GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, prevViewport, 0)
    val prevProgram = IntArray(1); GLES20.glGetIntegerv(GLES20.GL_CURRENT_PROGRAM, prevProgram, 0)
    val startedNs = System.nanoTime()
    skinLogThrottled("started") {
      "SKIN_PROCESSING_STARTED clip=${clip.id} t=${timelinePosMs}ms faces=${plan.faces.size} mode=${if (blocking) "export" else "preview"}"
    }
    try {
      var tex = srcTex

      // 1) Cleanup (CPU content-aware fill, cached per bucket).
      plan.cleanup?.let { cleanup ->
        tex = applyCleanup(plan, cleanup, clip.id, sourceTimeUs, tex, width, height, blocking, placement)
      }

      // 2) Per-face retouch stack + manual positional relighting (when no face mesh matched).
      val maskAffine = maskInverseAffine(placement, width, height)
      val publishedLights = ArrayList<com.example.engine.retouch.lighting.RelightLayoutCache.Resolved>(
        com.example.engine.retouch.lighting.RelightLights.MAX_LIGHTS
      )
      var lastLayoutCenter = 0.5f to 0.5f
      var lastLayoutFaceW = 0.3f
      var lastLayoutFaceH = 0.4f
      for (face in plan.faces) {
        tex = applyFace(
          face, plan, tex, width, height, placement, maskAffine, blocking, clip, timelinePosMs,
          transform, programs, publishedLights,
        )
        if (face.lighting != null) {
          val b = face.mesh.bounds
          lastLayoutFaceW = (faceUvX(b[2], placement, width) - faceUvX(b[0], placement, width)).coerceAtLeast(1e-5f)
          val fTop = faceUv(b[0], b[1], placement, width, height).second
          val fBot = faceUv(b[0], b[3], placement, width, height).second
          lastLayoutFaceH = kotlin.math.abs(fBot - fTop).coerceAtLeast(1e-5f)
          lastLayoutCenter = faceUv(face.mesh.centerX(), face.mesh.centerY(), placement, width, height)
        }
      }
      plan.manualLighting?.let { manual ->
        if (programs.light) {
          // Publish the SAME fallback anchor the pass resolved against, so the UI handles
          // land exactly where the lights rendered (and the next detection-less frame holds
          // the same anchor instead of jumping).
          val fb = com.example.engine.retouch.lighting.RelightLayoutCache.faceFallbackFor(clip.id)
          if (plan.faces.none { it.lighting != null }) {
            lastLayoutCenter = fb.faceCenterX to fb.faceCenterY
            lastLayoutFaceW = fb.faceWidthUv.coerceAtLeast(1e-5f)
            lastLayoutFaceH = fb.faceHeightUv.coerceAtLeast(1e-5f)
          }
          tex = applyLightingPass(
            light = manual,
            face = null,
            masks = null,
            srcTex = tex,
            width = width,
            height = height,
            placement = placement,
            maskAffine = maskAffine,
            master = plan.masterIntensity,
            feather = plan.maskFeather,
            publishedLights = publishedLights,
            clipId = clip.id,
          )
        }
      }
      if (!blocking) {
        if (publishedLights.isNotEmpty()) {
          com.example.engine.retouch.lighting.RelightLayoutCache.publish(
            com.example.engine.retouch.lighting.RelightLayoutCache.Layout(
              lights = publishedLights,
              faceCenterX = lastLayoutCenter.first,
              faceCenterY = lastLayoutCenter.second,
              faceWidthUv = lastLayoutFaceW,
              faceHeightUv = lastLayoutFaceH,
              frameWidth = width,
              frameHeight = height,
              clipId = clip.id,
            )
          )
        } else {
          com.example.engine.retouch.lighting.RelightLayoutCache.clearForClip(clip.id)
        }
      }

      // 3) Body warp channels through the existing BodyWarpStage (params override, no collision).
      val bodyState = state.faces.values.firstOrNull { f -> f.body.values.any { it != 0f } }
      if (bodyState != null && bodyWarpActive(bodyState.body) && plan.masterIntensity > 0.001f) {
        // Master Strength is a global multiplier, so pose-driven body channels must fade with
        // the face shaders rather than remaining at full strength when the master is reduced.
        val bodyParams = com.example.engine.retouch.core.RetouchMasterStrength.scale(
          com.example.engine.effects.BodyReshapeParams(
            reshape = bodyState.body["body_slim"] ?: 0f,
            waist = ((bodyState.body["waist"] ?: 0f) + (bodyState.body["curve"] ?: 0f) * 0.5f).coerceAtMost(1f),
            legs = bodyState.body["leg_length"] ?: 0f,
            shoulders = (bodyState.body["shoulders"] ?: 0f).coerceAtLeast(0f),
            proportions = bodyState.body["body_proportion"] ?: 0f,
          ),
          plan.masterIntensity,
        )
        // Ask the shared segmentation stage for the exact displayed frame before geometry runs.
        // Preview schedules its normal asynchronous worker; export waits on the same mask. If the
        // mask is unavailable, BodyWarpStage safely leaves the frame untouched.
        maskStage?.ensureMask(
          clipId = clip.id,
          srcTex = srcTex,
          analysisAspect = width.toFloat() / height.coerceAtLeast(1),
          analysisRotation = 0,
          frameKeyUs = timelinePosMs * 1000L,
          blocking = blocking,
        )
        val after = bodyWarpStage.apply(
          clip = clip, timelinePosMs = timelinePosMs, srcTex = tex,
          width = width, height = height, blocking = blocking,
          transform = transform, placementOverride = placement, paramsOverride = bodyParams,
        )
        if (after > 0) tex = after
      }
      // ---------------------------------------------------------------------------------
      // HONEST CHANGE MEASUREMENT
      //
      // `tex != srcTex` only proves a new texture was allocated - not that a single face pixel
      // moved. The pill and the logs used that, so "the preset does nothing" could never be
      // disproved from a device log. We now read both textures back on a small grid and report
      // real statistics. It is throttled: preview samples once per second (a 48x48 readback is
      // ~7 KB, cheap next to a full frame), export samples every frame it renders.
      // ---------------------------------------------------------------------------------
      val allocated = tex != srcTex
      var diff: RetouchRenderEngine.PixelDiff? = null
      var measured = false
      if (allocated) {
        val due = blocking || android.os.SystemClock.elapsedRealtime() - lastDiffAtMs >= 1000L
        if (due) {
          lastDiffAtMs = android.os.SystemClock.elapsedRealtime()
          // Measure the region that matters (the first face's bbox) plus the whole frame.
          // The face rect is REQUIRED for a "changed" verdict - see PixelDiff.changed.
          val faceRect = plan.faces.firstOrNull()?.mesh?.bounds
          diff = renderEngine.pixelDiff(
            srcTex, tex, width, height,
            grid = if (blocking) 96 else 48,
            faceRect = faceRect,
          )
          // "Measured" means the FACE region was sampled. A full-frame-only result is not a
          // measurement of the face and must not be reported as one.
          measured = diff != null && diff.faceRegionMeasured
          if (!measured && !blocking) {
            com.example.engine.retouch.RetouchRenderFeedback.noteMeasurementUnavailable()
          }
        }
      }
      // HONEST VERDICT - three distinct states, never conflated:
      //   measured && diff.changed  -> the pass really moved face pixels;
      //   measured && !diff.changed -> the pass rendered an identical frame (a defect, logged);
      //   !measured                 -> we could not measure. That is NOT a success: the old code
      //                                reported changed=true here purely because a texture had
      //                                been allocated.
      val changed = measured && diff!!.changed
      if (!blocking) {
        com.example.engine.retouch.RetouchRenderFeedback.notePreview(clip.id, changed, plan.faces.size, diff)
      }
      // ---- MANDATORY DIAGNOSTIC SET (one line per second per key, never a per-frame flood) --
      val diffText = when {
        diff != null && measured -> "in_out_diff $diff"
        diff != null -> "in_out_diff face_region_unavailable $diff"
        allocated -> "in_out_diff unavailable(measurement_failed) texAllocated=true"
        else -> "in_out_diff skipped(pass_through) texAllocated=false"
      }
      skinLogThrottled("output") {
        "SKIN_OUTPUT_BITMAP_VALID clip=${clip.id} t=${timelinePosMs}ms outTex=$tex valid=${tex > 0} " +
          "changed=$changed $diffText | SKIN_PREVIEW_FRAME_UPDATED " +
          "mode=${if (blocking) "export" else "preview"}"
      }
      skinLogThrottled("done") {
        "SKIN_PROCESSING_COMPLETED clip=${clip.id} t=${timelinePosMs}ms " +
          "in=${(System.nanoTime() - startedNs) / 1_000_000L}ms changed=$changed " +
          "measured=$measured $diffText"
      }
      if (allocated && !measured) {
        // Measurement unavailable: say so explicitly instead of implying the preset worked.
        skinLogThrottled("unmeasured") {
          "SKIN_CHANGE_UNMEASURED clip=${clip.id} t=${timelinePosMs}ms faces=${plan.faces.size} " +
            "reason=${if (diff != null) "face_region_unavailable" else "pixel_diff_unavailable"} " +
            "(no claim made about visible change)"
        }
      } else if (measured && diff != null && !diff.changed) {
        // LOUD, not silent: the stage ran and produced an identical frame. That is legitimate
        // only when the mask is empty or intensity is 0 - anything else is a real defect, so
        // name the reason instead of shipping a no-op as success.
        skinLogThrottled("noop") {
          "SKIN_PASS_NO_VISIBLE_CHANGE clip=${clip.id} t=${timelinePosMs}ms faces=${plan.faces.size} " +
            "reason=${if (plan.faces.isEmpty()) "no_face_geometry" else "mask_or_intensity_zero"} " +
            "$diffText"
        }
      }
      // Preview-only Before & After split-face compare: left half shows original natural skin
      // (srcTex), right half shows skin-enhanced & color-adjusted result (tex). Export
      // (blocking == true) always exports the complete enhanced frame.
      if (!blocking && RetouchEngineHost.isSplitPreview(clip.id) && tex != srcTex && programs.split) {
        val primary = plan.faces.firstOrNull()
        val splitUvX = (RetouchEngineHost.splitPosition(clip.id)
          ?: primary?.let { faceUv(it.mesh.centerX(), it.mesh.centerY(), placement, width, height).first }
          ?: 0.5f).coerceIn(0.05f, 0.95f)
        RetouchEngineHost.noteResolvedSplitX(clip.id, splitUvX)
        tex = renderEngine.drawPass(renderEngine.splitP(), tex, renderEngine.fboSplit(), width, height) {
          val p = renderEngine.splitP()
          GLES20.glActiveTexture(GLES20.GL_TEXTURE1); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, srcTex)
          GLES20.glUniform1i(renderEngine.location(p, "uOrigTex"), 1)
          GLES20.glUniform1f(renderEngine.location(p, "uSplitX"), splitUvX)
          GLES20.glUniform2f(renderEngine.location(p, "uTexel"), 1f / width, 1f / height)
        }
      } else if (!blocking) {
        RetouchEngineHost.noteResolvedSplitX(clip.id, null)
      }
      return tex
    } finally {
      GLES20.glUseProgram(prevProgram[0])
      GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, prevFbo[0])
      GLES20.glViewport(prevViewport[0], prevViewport[1], prevViewport[2], prevViewport[3])
    }
  }

  private fun bodyWarpActive(body: Map<String, Float>): Boolean =
    listOf("body_slim", "waist", "leg_length", "shoulders", "body_proportion", "curve").any { (body[it] ?: 0f) > 0.001f }

  // ------------------------------------------------------------------ per-face stack

  private fun applyFace(
    face: FaceRetouchPlan,
    plan: FrameRetouchPlan,
    srcTex: Int,
    width: Int,
    height: Int,
    placement: FaceWarpMapper.Placement,
    maskAffine: FloatArray,
    blocking: Boolean,
    clip: VideoClip,
    timelinePosMs: Long,
    transform: InterpolatedClipTransform?,
    programs: RetouchRenderEngine.Programs,
    publishedLights: MutableList<com.example.engine.retouch.lighting.RelightLayoutCache.Resolved>,
  ): Int {
    var tex = srcTex
    val master = plan.masterIntensity
    val feather = plan.maskFeather
    val edge = RetouchConfig.MASK_TEXTURE_EDGE
    val state = RetouchEngineHost.stateOf(clip.id) ?: return srcTex
    // LIVE-PREVIEW ACCURACY FIX: mask textures are pure GEOMETRY content. Keying them by the
    // clip's retouch STATE fingerprint was wrong in both directions: a moving face kept the
    // first frame's masks (state constant -> cache hit -> the skin effect stayed behind while
    // the face moved), and every slider tick re-baked all four textures on the GL thread
    // (drag jank + flicker). The proximity cache (RetouchMaskKeys) makes the masks follow real
    // motion while slider edits and detector micro-jitter stay cache hits.

    // Warp ops (sculpt + eye size/shape + lip plump) through the proven FaceWarpPass.
    if (face.warpOps.isNotEmpty() && master > 0.001f) {
      // Sculpting, eye enlargement and lip plumping are geometry operations, not shader
      // uniforms; scale their displacement explicitly so Master Strength applies consistently.
      val scaledWarpOps = com.example.engine.retouch.core.RetouchMasterStrength.scale(face.warpOps, master)
      val mapped = FaceWarpMapper.toTextureSpace(scaledWarpOps, placement)
      if (mapped.isNotEmpty()) {
        renderEngine.fboWork().setup(width, height)
        // Drain errors left behind by earlier draws so the post-draw check is attributable here.
        var pendingGuard = 0
        while (GLES20.glGetError() != GLES20.GL_NO_ERROR && pendingGuard++ < 16) { /* drain */ }
        warpPass.render(tex, renderEngine.fboWork().getFboId(), width, height, mapped)
        // THE BLACK-FRAME GATE (the ungated-adoption defect class; 8-agent audit finding): a
        // driver-level failed warp draw leaves the work FBO cleared — adopting it as the warp
        // output composited BLACK where the video is, upstream of every renderer gate. On any
        // error keep the un-warped input (the retouch passes then run on the ORIGINAL picture).
        val warpDrawError = GLES20.glGetError()
        if (warpDrawError == GLES20.GL_NO_ERROR) {
          val warped = renderEngine.fboWork().getTextureId()
          if (warped > 0) tex = warped
        } else {
          var guard = 0
          var last = warpDrawError
          while (last != GLES20.GL_NO_ERROR && guard++ < 16) last = GLES20.glGetError()
          skinLogThrottled("warp_gl_error") {
            "Retouch warp draw raised GL error 0x${Integer.toHexString(warpDrawError)} " +
              "clip=${clip.id}; passing the un-warped frame through"
          }
        }
      }
    }

    val masks = if (face.skin != null || face.beauty != null || face.makeup != null || face.lighting != null) {
      renderEngine.masksFor(face.mesh, edge)
    } else null

    // ---- MANDATORY MASK LOG: coverage %, per face. The masks are cached by geometry, so this
    // reports the CACHED coverage (no re-bake) - the number the shader is actually sampling.
    masks?.let { m ->
      skinLogThrottled("mask") {
        "SKIN_MASK_COVERAGE clip=${clip.id} face=${face.faceKey} " +
          "face_coverage=${"%.1f".format(m.faceCoverage * 100f)}% " +
          "texture_coverage=${"%.1f".format(m.skinCoverage * 100f)}% " +
          "edge=$edge maskTex=${m.tex1}"
      }
    }

    // Skin pass.
    face.skin?.let { skin ->
      if (!programs.skinRenderable) {
        // Report HONESTLY once per second instead of rendering an unchanged frame silently.
        skinLogThrottled("skin_program_missing") {
          "SKIN_PASS_SKIPPED clip=${clip.id} reason=shader_not_linked broken=${programs.brokenNames()}"
        }
        return@let
      }
      val m = masks ?: return@let
      val brushTex = resolveBrush(clip.id, "localized", faceFaceStrokes(state, face.faceKey, "localized"), blocking)
      // DEVICE-SCALE FIX: every frequency-separation radius is FACE-RELATIVE. The old shader
      // blurred at fixed 1-3 FRAME texels - at the 160px CI gate that is ~4% of the face
      // (visible), on a real 1080p+ frame it is ~0.9% (numerically present, visually dead:
      // the reported "tapping a preset does nothing"). uFaceTexel carries the face width in
      // UV units and uBlurTex the broad LF reference built at 5.5% face width below.
      val faceTexel = faceTexelOf(face.mesh, placement, width, height)
      val lfTex = renderLfReference(tex, width, height, faceTexel)
      tex = renderEngine.drawPass(renderEngine.skinP(), tex, renderEngine.fboA(), width, height) {
        val p = renderEngine.skinP()
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, m.tex1)
        GLES20.glUniform1i(renderEngine.location(p, "uMaskTex"), 1)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, brushTex)
        GLES20.glUniform1i(renderEngine.location(p, "uBrush"), 2)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE4); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lfTex)
        GLES20.glUniform1i(renderEngine.location(p, "uBlurTex"), 4)
        GLES20.glUniform4f(renderEngine.location(p, "uMaskM"), maskAffine[0], maskAffine[1], maskAffine[2], maskAffine[3])
        GLES20.glUniform2f(renderEngine.location(p, "uMaskO"), maskAffine[4], maskAffine[5])
        GLES20.glUniform2f(renderEngine.location(p, "uTexel"), 1f / width, 1f / height)
        GLES20.glUniform2f(renderEngine.location(p, "uFaceTexel"), faceTexel[0], faceTexel[1])
        // The tool->uniform mapping lives in SkinUniforms (pure Kotlin) so the skin-preset wiring
        // is unit-locked: RetouchSkinIntegrationTest proves every catalog preset lands on its
        // shader uniform with the master scaling. The stage executes the same pairs on the ONE
        // shared pass that serves BOTH preview and export.
        com.example.engine.retouch.render.SkinUniforms.floats(skin, master).forEach { (name, v) ->
          GLES20.glUniform1f(renderEngine.location(p, name), v)
        }
        GLES20.glUniform1f(renderEngine.location(p, "uUseBrush"), if (brushTex != 0) 1f else 0f)
        GLES20.glUniform1f(renderEngine.location(p, "uFeather"), feather)
      }
    }

    // Beauty pass (eyes / lips / teeth).
    face.beauty?.let { beauty ->
      if (!programs.beauty) return@let
      val m = masks ?: return@let
      tex = renderEngine.drawPass(renderEngine.beautyP(), tex, renderEngine.fboB(), width, height) {
        val p = renderEngine.beautyP()
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, m.tex1)
        GLES20.glUniform1i(renderEngine.location(p, "uMaskTex"), 1)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, m.tex2)
        GLES20.glUniform1i(renderEngine.location(p, "uMaskTex2"), 2)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE3); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, m.tex3)
        GLES20.glUniform1i(renderEngine.location(p, "uSupport"), 3)
        GLES20.glUniform4f(renderEngine.location(p, "uMaskM"), maskAffine[0], maskAffine[1], maskAffine[2], maskAffine[3])
        GLES20.glUniform2f(renderEngine.location(p, "uMaskO"), maskAffine[4], maskAffine[5])
        GLES20.glUniform2f(renderEngine.location(p, "uTexel"), 1f / width, 1f / height)
        val eyes = face.mesh.irisDiscs()
        val i0 = eyes.getOrNull(0)
        val i1 = eyes.getOrNull(1)
        bindIris(p, "uIris0", i0, placement, width, height)
        bindIris(p, "uIris1", i1, placement, width, height)
        GLES20.glUniform1f(renderEngine.location(p, "uFaceCenterX"), faceUvX(face.mesh.centerX(), placement, width))
        GLES20.glUniform1f(renderEngine.location(p, "uEyeBrighten"), beauty.eyeBrighten * master)
        GLES20.glUniform1f(renderEngine.location(p, "uEyeSharpen"), beauty.eyeSharpen * master)
        GLES20.glUniform1f(renderEngine.location(p, "uIrisEnhance"), beauty.irisEnhance * master)
        GLES20.glUniform1f(renderEngine.location(p, "uIrisDetail"), beauty.irisDetail * master)
        GLES20.glUniform1f(renderEngine.location(p, "uEyeWhite"), beauty.eyeWhiteCorrect * master)
        GLES20.glUniform1f(renderEngine.location(p, "uEyeBag"), beauty.eyeBag * master)
        GLES20.glUniform1f(renderEngine.location(p, "uEyelid"), beauty.eyelid * master)
        GLES20.glUniform1f(renderEngine.location(p, "uEyeSymmetry"), beauty.eyeSymmetry * master)
        GLES20.glUniform1f(renderEngine.location(p, "uEyeGlow"), beauty.eyeGlow * master)
        GLES20.glUniform1f(renderEngine.location(p, "uEyelash"), beauty.eyelash * master)
        GLES20.glUniform1f(renderEngine.location(p, "uTeethWhiten"), beauty.teethWhiten * master)
        GLES20.glUniform1f(renderEngine.location(p, "uTeethBrighten"), beauty.teethBrighten * master)
        GLES20.glUniform1f(renderEngine.location(p, "uTeethDetail"), beauty.teethDetail * master)
        GLES20.glUniform1f(renderEngine.location(p, "uTeethNatural"), beauty.teethNatural)
        GLES20.glUniform3f(renderEngine.location(p, "uLipColor"), beauty.lipColorR, beauty.lipColorG, beauty.lipColorB)
        GLES20.glUniform1f(renderEngine.location(p, "uLipColorAmount"), beauty.lipColorAmount * master)
        GLES20.glUniform1f(renderEngine.location(p, "uLipSmooth"), beauty.lipSmooth * master)
        GLES20.glUniform1f(renderEngine.location(p, "uLipDef"), beauty.lipDefinition * master)
        GLES20.glUniform1f(renderEngine.location(p, "uLipGloss"), beauty.lipGloss * master)
        GLES20.glUniform1f(renderEngine.location(p, "uLipBright"), beauty.lipBrightness * master)
        GLES20.glUniform1f(renderEngine.location(p, "uLipSym"), beauty.lipSymmetry * master)
        GLES20.glUniform1f(renderEngine.location(p, "uMaster"), 1f)
        GLES20.glUniform1f(renderEngine.location(p, "uFeather"), feather)
      }
    }

    // Makeup pass.
    face.makeup?.let { makeup ->
      if (!programs.makeup) return@let
      val m = masks ?: return@let
      // Painted custom-mask strokes live under the tool id "makeup_custom" (legacy key "custom").
      val customStrokes = faceFaceStrokes(state, face.faceKey, "makeup_custom")
        .ifEmpty { faceFaceStrokes(state, face.faceKey, "custom") }
      val brushTex = resolveBrush(clip.id, "makeup_custom", customStrokes, blocking)
      tex = renderEngine.drawPass(renderEngine.makeupP(), tex, renderEngine.fboA(), width, height) {
        val p = renderEngine.makeupP()
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, m.tex1)
        GLES20.glUniform1i(renderEngine.u(p, "uMaskTex"), 1)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, m.tex2)
        GLES20.glUniform1i(renderEngine.u(p, "uMaskTex2"), 2)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE3); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, m.tex3)
        GLES20.glUniform1i(renderEngine.u(p, "uSupport"), 3)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE4); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, brushTex)
        GLES20.glUniform1i(renderEngine.u(p, "uBrush"), 4)
        GLES20.glUniform4f(renderEngine.u(p, "uMaskM"), maskAffine[0], maskAffine[1], maskAffine[2], maskAffine[3])
        GLES20.glUniform2f(renderEngine.u(p, "uMaskO"), maskAffine[4], maskAffine[5])
        // MAKEUP_FS samples uTexel for its matte blur taps - left unbound it stayed 0 and the
        // blur degenerated to an identity sample (the harness binder contract caught this).
        GLES20.glUniform2f(renderEngine.u(p, "uTexel"), 1f / width, 1f / height)
        val n = makeup.layers.size.coerceAtMost(12)
        val colors = FloatArray(12 * 3)
        val a = FloatArray(12 * 4)
        val b = FloatArray(12 * 4)
        makeup.layers.take(n).forEachIndexed { i, l ->
          colors[i * 3] = l.r; colors[i * 3 + 1] = l.g; colors[i * 3 + 2] = l.b
          a[i * 4] = l.opacity * master; a[i * 4 + 1] = l.blendMode.toFloat()
          a[i * 4 + 2] = l.finish.toFloat(); a[i * 4 + 3] = l.matteHF
          b[i * 4] = l.maskChannel.toFloat(); b[i * 4 + 1] = l.chromaTransfer
          // GRADIENT WIRING (audit E6): the layer's real gradient mode reaches the shader -
          // MAKEUP_FS applies the matching face-relative falloff (radial-cheek / top /
          // lip-band / lid-band / t-zone). 0 stays flat.
          b[i * 4 + 2] = l.gradient.toFloat(); b[i * 4 + 3] = 0f
        }
        // Face-relative gradient anchors (same sources/conventions the light pass uploads).
        val fcM = faceUv(face.mesh.centerX(), face.mesh.centerY(), placement, width, height)
        GLES20.glUniform2f(renderEngine.u(p, "uFaceCenter"), fcM.first, fcM.second)
        GLES20.glUniform1f(renderEngine.u(p, "uFaceTopY"), face.mesh.bounds[1])
        GLES20.glUniform1f(renderEngine.u(p, "uFaceH"), face.mesh.height())
        GLES20.glUniform3fv(renderEngine.u(p, "uLayerColor"), 12, colors, 0)
        GLES20.glUniform4fv(renderEngine.u(p, "uLayerA"), 12, a, 0)
        GLES20.glUniform4fv(renderEngine.u(p, "uLayerB"), 12, b, 0)
        GLES20.glUniform1i(renderEngine.u(p, "uLayerCount"), n)
        GLES20.glUniform1f(renderEngine.u(p, "uMaster"), 1f)
        GLES20.glUniform1f(renderEngine.u(p, "uFeather"), feather)
      }
    }

    // Hair pass.
    face.hair?.let { hair ->
      if (!programs.hair) return@let
      // Hair strokes are stored under the brush tool id "hair_color" (legacy key "hair").
      val hairStrokes = faceFaceStrokes(state, face.faceKey, "hair_color")
        .ifEmpty { faceFaceStrokes(state, face.faceKey, "hair") }
      val brushTex = resolveBrush(clip.id, "hair_color", hairStrokes, blocking)
      if (brushTex != 0) ensureHairSeed(clip.id, hairStrokes, tex, width, height)
      if (brushTex != 0 || !hairNeedsBrush(hair)) {
        tex = renderEngine.drawPass(renderEngine.hairP(), tex, renderEngine.fboB(), width, height) {
          val p = renderEngine.hairP()
          GLES20.glActiveTexture(GLES20.GL_TEXTURE1); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, brushTex)
          GLES20.glUniform1i(renderEngine.u(p, "uBrush"), 1)
          GLES20.glUniform4f(renderEngine.u(p, "uMaskM"), maskAffine[0], maskAffine[1], maskAffine[2], maskAffine[3])
          GLES20.glUniform2f(renderEngine.u(p, "uMaskO"), maskAffine[4], maskAffine[5])
          GLES20.glUniform2f(renderEngine.u(p, "uTexel"), 1f / width, 1f / height)
          val seed = hairSeedColor(clip.id)
          GLES20.glUniform3f(renderEngine.u(p, "uSeedColor"), seed[0], seed[1], seed[2])
          GLES20.glUniform3f(renderEngine.u(p, "uTargetColor"), hair.targetR, hair.targetG, hair.targetB)
          GLES20.glUniform3f(renderEngine.u(p, "uRootColor"), hair.rootColorR, hair.rootColorG, hair.rootColorB)
          GLES20.glUniform1f(renderEngine.u(p, "uColorAmount"), hair.colorAmount * master)
          GLES20.glUniform1f(renderEngine.u(p, "uSmooth"), hair.smooth * master)
          GLES20.glUniform1f(renderEngine.u(p, "uFlyaway"), hair.flyaway * master)
          GLES20.glUniform1f(renderEngine.u(p, "uShine"), hair.shine * master)
          GLES20.glUniform1f(renderEngine.u(p, "uGrey"), hair.greyCoverage * master)
          GLES20.glUniform1f(renderEngine.u(p, "uRoot"), hair.rootColor * master)
          GLES20.glUniform1f(renderEngine.u(p, "uHighlight"), hair.highlight * master)
          GLES20.glUniform1f(renderEngine.u(p, "uDensity"), hair.density * master)
          GLES20.glUniform1f(renderEngine.u(p, "uVolume"), hair.volume * master)
          GLES20.glUniform1f(renderEngine.u(p, "uFrizz"), hair.frizz * master)
          GLES20.glUniform1f(renderEngine.u(p, "uDetail"), hair.detail * master)
          GLES20.glUniform1f(renderEngine.u(p, "uFaceTopY"), face.mesh.bounds[1])
          GLES20.glUniform1f(renderEngine.u(p, "uFaceH"), face.mesh.height())
          GLES20.glUniform1f(renderEngine.u(p, "uMaster"), 1f)
          GLES20.glUniform1f(renderEngine.u(p, "uFeather"), feather)
        }
      }
    }

    // Relighting pass (needs the depth proxy for face-masked work, and runs mask-free for
    // positional lights when masks are unavailable).
    face.lighting?.let { light ->
      if (!programs.light) return@let
      tex = applyLightingPass(
        light = light,
        face = face,
        masks = masks,
        srcTex = tex,
        width = width,
        height = height,
        placement = placement,
        maskAffine = maskAffine,
        master = master,
        feather = feather,
        publishedLights = publishedLights,
        clipId = clip.id,
      )
    }

    return tex
  }

  private fun applyLightingPass(
    light: com.example.engine.retouch.video.LightingPlan,
    face: FaceRetouchPlan?,
    masks: RetouchRenderEngine.MaskTextures?,
    srcTex: Int,
    width: Int,
    height: Int,
    placement: FaceWarpMapper.Placement,
    maskAffine: FloatArray,
    master: Float,
    feather: Float,
    publishedLights: MutableList<com.example.engine.retouch.lighting.RelightLayoutCache.Resolved>,
    clipId: String? = null,
  ): Int {
    val hasMasks = face != null && masks != null
    // ANCHOR FOR FACE-BOUND LIGHTS: the real face geometry when this frame has a mesh, the
    // clip-matched last-known fallback (else the documented default anchor) when it does not.
    // Relighting is a clip-level choice - it must light every frame of the clip, so a frame
    // without detection resolves the light against the fallback instead of dropping it.
    var faceWUv: Float
    var faceHUv: Float
    var fc0: Pair<Float, Float>
    val b = face?.mesh?.bounds
    if (face != null && b != null) {
      faceWUv = (faceUvX(b[2], placement, width) - faceUvX(b[0], placement, width)).coerceAtLeast(1e-5f)
      val fTop = faceUv(b[0], b[1], placement, width, height).second
      val fBot = faceUv(b[0], b[3], placement, width, height).second
      faceHUv = kotlin.math.abs(fBot - fTop).coerceAtLeast(1e-5f)
      fc0 = faceUv(face.mesh.centerX(), face.mesh.centerY(), placement, width, height)
    } else {
      val fb = com.example.engine.retouch.lighting.RelightLayoutCache.faceFallbackFor(clipId)
      faceWUv = fb.faceWidthUv.coerceAtLeast(1e-5f)
      faceHUv = fb.faceHeightUv.coerceAtLeast(1e-5f)
      fc0 = fb.faceCenterX to fb.faceCenterY
    }
    val resolvedLights = light.lights.take(com.example.engine.retouch.lighting.RelightLights.MAX_LIGHTS)
    var n = 0
    java.util.Arrays.fill(lightPosArr, 0f)
    java.util.Arrays.fill(lightShapeArr, 0f)
    java.util.Arrays.fill(lightLookArr, 0f)
    java.util.Arrays.fill(lightColorArr, 0f)
    for (l in resolvedLights) {
      if (!l.isActive()) continue
      // Face-bound lights render with the frame's anchor (real face geometry, or the fallback
      // anchor on detection-less frames) - never skipped outright.
      val (cx, cy) = com.example.engine.retouch.lighting.RelightLayoutCache.resolveCenter(
        l, fc0.first, fc0.second, faceWUv, faceHUv,
      )
      val (hx, hy) = com.example.engine.retouch.lighting.RelightLayoutCache.halfExtents(l, width, height)
      lightPosArr[n * 3] = cx; lightPosArr[n * 3 + 1] = cy; lightPosArr[n * 3 + 2] = 0f
      lightShapeArr[n * 4] = l.radius
      lightShapeArr[n * 4 + 1] = hx
      lightShapeArr[n * 4 + 2] = hy
      lightShapeArr[n * 4 + 3] = Math.toRadians(l.rotationDeg.toDouble()).toFloat()
      lightLookArr[n * 4] = (l.intensity * master).coerceIn(0f, 1.5f)
      lightLookArr[n * 4 + 1] = l.feather
      lightLookArr[n * 4 + 2] = l.falloff
      lightLookArr[n * 4 + 3] = l.temperature
      lightColorArr[n * 3] = l.colorR
      lightColorArr[n * 3 + 1] = l.colorG
      lightColorArr[n * 3 + 2] = l.colorB
      publishedLights += com.example.engine.retouch.lighting.RelightLayoutCache.Resolved(
        id = l.id, x = cx, y = cy, halfX = hx, halfY = hy,
        rotationDeg = l.rotationDeg, intensity = l.intensity,
        enabled = true, bindFace = l.bindFace,
        colorArgb = 0xFF shl 24 or
          ((l.colorR.coerceIn(0f, 1f) * 255f).toInt() shl 16) or
          ((l.colorG.coerceIn(0f, 1f) * 255f).toInt() shl 8) or
          (l.colorB.coerceIn(0f, 1f) * 255f).toInt(),
      )
      n++
      if (n >= com.example.engine.retouch.lighting.RelightLights.MAX_LIGHTS) break
    }
    if (!hasMasks && n == 0) return srcTex
    val zeroTex = if (!hasMasks) renderEngine.dummyZeroTex() else 0
    val depthTex = masks?.depth ?: zeroTex
    val maskTex1 = masks?.tex1 ?: zeroTex
    val maskTex2 = masks?.tex2 ?: zeroTex
    return renderEngine.drawPass(renderEngine.lightP(), srcTex, renderEngine.fboA(), width, height) {
      val p = renderEngine.lightP()
      GLES20.glActiveTexture(GLES20.GL_TEXTURE1); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, depthTex)
      GLES20.glUniform1i(renderEngine.u(p, "uDepth"), 1)
      GLES20.glActiveTexture(GLES20.GL_TEXTURE2); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTex1)
      GLES20.glUniform1i(renderEngine.u(p, "uMaskTex"), 2)
      GLES20.glActiveTexture(GLES20.GL_TEXTURE3); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTex2)
      GLES20.glUniform1i(renderEngine.u(p, "uMaskTex2"), 3)
      GLES20.glUniform4f(renderEngine.u(p, "uMaskM"), maskAffine[0], maskAffine[1], maskAffine[2], maskAffine[3])
      GLES20.glUniform2f(renderEngine.u(p, "uMaskO"), maskAffine[4], maskAffine[5])
      GLES20.glUniform2f(renderEngine.u(p, "uTexel"), 1f / width, 1f / height)
      GLES20.glUniform3f(renderEngine.u(p, "uLightDir"), light.lightDirX, light.lightDirY, light.lightDirZ)
      GLES20.glUniform2f(renderEngine.u(p, "uFaceCenter"), fc0.first, fc0.second)
      GLES20.glUniform1f(renderEngine.u(p, "uIntensity"), if (hasMasks) light.intensity * master else 0f)
      GLES20.glUniform1f(renderEngine.u(p, "uSoftness"), light.softness)
      GLES20.glUniform1f(renderEngine.u(p, "uTemp"), light.temperature.coerceIn(-1f, 1f))
      GLES20.glUniform1f(renderEngine.u(p, "uShadow"), if (hasMasks) light.shadowRecovery * master else 0f)
      GLES20.glUniform1f(renderEngine.u(p, "uHighlight"), if (hasMasks) light.highlightControl * master else 0f)
      GLES20.glUniform1f(renderEngine.u(p, "uRelight3d"), if (hasMasks) light.relight3d * master else 0f)
      GLES20.glUniform1f(renderEngine.u(p, "uBgBalance"), if (hasMasks) light.backgroundBalance * master else 0f)
      GLES20.glUniform1f(renderEngine.u(p, "uExposure"), if (hasMasks) light.faceExposure * master else 0f)
      GLES20.glUniform1f(renderEngine.u(p, "uContrast"), if (hasMasks) light.portraitContrast * master else 0f)
      GLES20.glUniform1f(renderEngine.u(p, "uFillLight"), if (hasMasks) light.fillLight * master else 0f)
      GLES20.glUniform1f(renderEngine.u(p, "uMaster"), if (hasMasks) 1f else 0f)
      GLES20.glUniform1f(renderEngine.u(p, "uFeather"), feather)
      // Positional relight sources (ResolvedLight numbers ARE the render parameters, not
      // decorations - the same values the fragment shader consumes this frame).
      GLES20.glUniform1i(renderEngine.u(p, "uLightCount"), n)
      if (n > 0) {
        GLES20.glUniform3fv(renderEngine.u(p, "uLPos"), 6, lightPosArr, 0)
        GLES20.glUniform4fv(renderEngine.u(p, "uLShape"), 6, lightShapeArr, 0)
        GLES20.glUniform4fv(renderEngine.u(p, "uLLook"), 6, lightLookArr, 0)
        GLES20.glUniform3fv(renderEngine.u(p, "uLColor"), 6, lightColorArr, 0)
      }
    }
  }

  private fun hairNeedsBrush(hair: com.example.engine.retouch.video.HairPlan): Boolean =
    hair.colorAmount > 0f || hair.greyCoverage > 0f || hair.rootColor > 0f

  // ------------------------------------------------------------------ face-relative LF reference

  /**
   * Face width in UV units per axis (pixel-square): x = faceW_uv_x, y = faceWidthPx / height.
   * The skin shader multiplies this by its per-tool fractions, so every blur radius scales
   * with the face instead of the frame - the device-scale fix.
   */
  private fun faceTexelOf(
    mesh: com.example.engine.retouch.mesh.RetouchFaceMesh,
    placement: FaceWarpMapper.Placement,
    width: Int,
    height: Int,
  ): FloatArray {
    val b = mesh.bounds
    val x0 = faceUvX(b[0], placement, width)
    val x1 = faceUvX(b[2], placement, width)
    val wUv = kotlin.math.abs(x1 - x0).coerceIn(0.02f, 1.5f)
    return floatArrayOf(wUv, wUv * width.toFloat() / height.toFloat())
  }

  /**
   * Broad LF reference for the skin frequency separation: a 9-tap separable gaussian with a
   * reach of [LF_RADIUS_FRACTION] (5.5%) of the FACE width, run at HALF resolution into the
   * ping-pong blur FBOs (the LF layer is a blur - half-res storage is visually identical and
   * 4x cheaper). Two extra fullscreen-half passes ONLY when a skin pass actually runs.
   */
  private fun renderLfReference(srcTex: Int, width: Int, height: Int, faceTexel: FloatArray): Int {
    val hw = (width / 2).coerceAtLeast(8)
    val hh = (height / 2).coerceAtLeast(8)
    val stepX = faceTexel[0] * LF_RADIUS_FRACTION / LF_TAPS
    val stepY = faceTexel[1] * LF_RADIUS_FRACTION / LF_TAPS
    val p = renderEngine.blurP()
    val hTex = renderEngine.drawPass(p, srcTex, renderEngine.fboBlurH(), hw, hh) {
      GLES20.glUniform2f(renderEngine.location(p, "uOffset"), stepX, 0f)
    }
    return renderEngine.drawPass(p, hTex, renderEngine.fboBlurV(), hw, hh) {
      GLES20.glUniform2f(renderEngine.location(p, "uOffset"), 0f, stepY)
    }
  }

  // ------------------------------------------------------------------ cleanup

  private fun applyCleanup(
    plan: FrameRetouchPlan,
    cleanup: com.example.engine.retouch.video.CleanupPlan,
    clipId: String,
    sourceTimeUs: Long,
    srcTex: Int,
    width: Int,
    height: Int,
    blocking: Boolean,
    placement: FaceWarpMapper.Placement,
  ): Int {
    val state = RetouchEngineHost.stateOf(clipId) ?: return srcTex
    val strokes = state.cleanup.strokes
    // Fill bucket is keyed by TIMELINE position so the painted fill is stable across replays
    // of the same frame. The FACE geometry below must NOT reuse this: timeline ms passed to
    // RetouchDetection as if they were source microseconds bound auto spots / bind-to-face
    // masks to the wrong frame (frame ~0) on trimmed or speed-adjusted clips. Query detection
    // with faceSourceTimeUs (speed / trim / reverse / freeze aware) like every other stage.
    val frameKeyUs = plan.timelinePosMs * 1000L
    val bucket = if (blocking) ObjectCleanupEngine.exportBucketUs(frameKeyUs)
    else ObjectCleanupEngine.previewBucketUs(frameKeyUs)
    val fingerprint = ObjectCleanupEngine.maskFingerprint(clipId, strokes, state.cleanup.epoch, emptyList())
    val cacheKey = "$clipId|$bucket"

    // Small working FBO for the CPU pass (budget-friendly; upscaled on composite).
    val cw = (width / 2).coerceAtMost(640).coerceAtLeast(64)
    val ch = (height / 2).coerceAtMost(640).coerceAtLeast(64)

    val needAutoSpots = state.cleanup.intensityOf("face_spots") > 0f || state.cleanup.intensityOf("stray_hair") > 0f
    val smartActive = state.cleanup.intensityOf("smart_select") > 0f &&
      strokes.any { it.mode == "smart_select" }

    // Fix (retouch audit G1, HIGH): the uploaded fill texture is cached per
    // (clipId, bucket, fingerprint, size). The old path called uploadRgba on EVERY frame —
    // glGenTextures + a full texImage2D (up to 640x640x4 ≈ 1.6 MB) with nothing ever deleting
    // the previous texture — ≈48 MB/s of leaked GPU allocations while a cleanup tool is active
    // in preview, and the same per-frame churn in export. The fill BITMAP is already cached by
    // ObjectCleanupEngine keyed by the same fingerprint; only the GL upload was per-frame.
    val fillTexCacheKey = "$clipId|$bucket|$fingerprint|$cw|$ch"
    var filledTex = if (fillTexCacheKey == cachedFillTexKey && cachedFillTex != 0) cachedFillTex
      else ObjectCleanupEngine.cachedFill(clipId, bucket, fingerprint)?.let { bmp ->
        releaseCachedFillTex()
        renderEngine.uploadRgba(bitmapBytes(bmp, cw, ch), cw, ch).also {
          cachedFillTex = it
          cachedFillTexKey = fillTexCacheKey
        }
      }

    if (filledTex == null) {
      // The analysis frame feeds spot detection AND the flood-select seeds - read it back first
      // (GL thread), then build the mask on the worker.
      val analysisBitmap = renderEngine.readBack(srcTex, cw, ch, fboCleanup) ?: return srcTex
      var spots: List<FloatArray> = emptyList()
      if (needAutoSpots) {
        val meshes = RetouchDetection.meshesAt(clipId, sourceTimeUs, blocking)
        spots = ObjectCleanupEngine.detectFaceSpots(analysisBitmap, meshes.firstOrNull())
      }
      val cleanupKey = com.example.engine.retouch.BrushMaskStore.keyOf(clipId, "cleanup", fingerprint)
      // The cleanup mask is rasterized off the GL thread (BrushMaskStore). Smart Select grows
      // its tap seeds over the analysis pixels; auto spots pass into the mask directly.
      val floodPixels = if (smartActive) bitmapBytes(analysisBitmap, cw, ch) else null
      com.example.engine.retouch.BrushMaskStore.request(
        cleanupKey, strokes,
        autoSpots = spots,
        bindFace = state.cleanup.bindToFace,
        faceProvider = { RetouchDetection.meshesAt(clipId, sourceTimeUs, false).firstOrNull() },
        floodPixels = floodPixels, frameW = cw, frameH = ch,
        floodTolerance = 0.10f + state.cleanup.intensityOf("smart_select").coerceIn(0f, 1f) * 0.25f,
      )
      val mask = if (blocking) {
        com.example.engine.retouch.BrushMaskStore.getBlocking(
          cleanupKey, strokes, EXPORT_BRUSH_WAIT_MS, hasAutoSpots = spots.isNotEmpty(),
        )
      } else com.example.engine.retouch.BrushMaskStore.get(cleanupKey)
      if (mask == null) return srcTex

      // Fill on a background worker; preview waits one short beat (the fill is cached for the
      // next frame), export blocks until deterministic.
      val future = RetouchManager.get().backgroundCall { ObjectCleanupEngine.fill(analysisBitmap, mask, 256, 256, 6) }
      val filled = try {
        future.get(if (blocking) 60_000L else 50L, java.util.concurrent.TimeUnit.MILLISECONDS)
      } catch (t: Throwable) { null }
      if (filled != null) {
        ObjectCleanupEngine.putFill(clipId, bucket, fingerprint, filled)
        releaseCachedFillTex()
        filledTex = renderEngine.uploadRgba(bitmapBytes(filled, cw, ch), cw, ch).also {
          cachedFillTex = it
          cachedFillTexKey = fillTexCacheKey
        }
      } else {
        return srcTex
      }
    }

    if (filledTex == null || filledTex <= 0) return srcTex

    // Composite the filled texture through the cleanup mask.
    val cleanupKey = com.example.engine.retouch.BrushMaskStore.keyOf(clipId, "cleanup", fingerprint)
    val maskBytes = com.example.engine.retouch.BrushMaskStore.get(cleanupKey)
    val maskTex = if (maskBytes != null) renderEngine.brushFor(cleanupKey, maskBytes, 256) else 0
    if (maskTex == 0) return srcTex
    val p = renderEngine.cleanupP()
    return renderEngine.drawPass(p, srcTex, fboFill, width, height) {
      GLES20.glActiveTexture(GLES20.GL_TEXTURE1); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, filledTex)
      GLES20.glUniform1i(renderEngine.u(p, "uFilled"), 1)
      GLES20.glActiveTexture(GLES20.GL_TEXTURE2); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTex)
      GLES20.glUniform1i(renderEngine.u(p, "uMask"), 2)
      GLES20.glUniform1f(renderEngine.u(p, "uIntensity"), com.example.engine.retouch.core.RetouchMasterStrength.scale(cleanup.intensity, plan.masterIntensity))
      GLES20.glUniform1f(renderEngine.u(p, "uDetail"), com.example.engine.retouch.core.RetouchMasterStrength.scale(state.cleanup.intensityOf("detail_reconstruction"), plan.masterIntensity))
    }
  }

  private fun bitmapBytes(bmp: android.graphics.Bitmap, w: Int, h: Int): ByteArray {
    val scaled = if (bmp.width != w || bmp.height != h)
      android.graphics.Bitmap.createScaledBitmap(bmp, w, h, true) else bmp
    val buf = java.nio.ByteBuffer.allocate(w * h * 4)
    scaled.copyPixelsToBuffer(buf)
    if (scaled !== bmp) scaled.recycle()
    // Bitmap row order is top-down; GL upload helper flips - so pass through as-is.
    return buf.array()
  }

  // ------------------------------------------------------------------ helpers

  private fun faceFaceStrokes(
    state: com.example.engine.retouch.state.RetouchState,
    faceKey: String,
    toolId: String,
  ): List<com.example.engine.retouch.state.RetouchStroke> {
    val fs = state.faces[faceKey] ?: return emptyList()
    return fs.strokes[toolId] ?: emptyList()
  }

  /** Brush mask texture for a painted-tool slot (rasterized off-thread by BrushMaskStore). */
  private fun resolveBrush(
    clipId: String,
    toolId: String,
    strokes: List<com.example.engine.retouch.state.RetouchStroke>,
    blocking: Boolean,
  ): Int {
    if (strokes.isEmpty()) return 0
    // FLICKER FIX: brush masks are pure STROKE content. The old full-state fingerprint key made
    // the painted region vanish and re-rasterize on every unrelated slider tick (new key -> no
    // texture until the async raster lands). Keying by the quantized stroke content keeps the
    // mask stable while sliders move and re-rasterizes only when the painting itself changes.
    val key = com.example.engine.retouch.BrushMaskStore.keyOf(
      clipId, toolId, com.example.engine.retouch.render.RetouchMaskKeys.strokesFingerprint(strokes)
    )
    if (renderEngine.brushMaskReady(key)) return renderEngine.brushFor(key, null, 0)
    val cached = com.example.engine.retouch.BrushMaskStore.get(key)
    if (cached != null) return renderEngine.brushFor(key, cached, 256)
    // Schedule the build; this frame renders without the painted mask (preview) or blocks (export).
    com.example.engine.retouch.BrushMaskStore.request(key, strokes)
    val mask = if (blocking) {
      com.example.engine.retouch.BrushMaskStore.getBlocking(key, strokes, EXPORT_BRUSH_WAIT_MS) ?: return 0
    } else return 0
    return renderEngine.brushFor(key, mask, 256)
  }

  private fun hairSeedColor(clipId: String): FloatArray =
    com.example.engine.retouch.HairSeedStore.get(clipId) ?: floatArrayOf(0.18f, 0.13f, 0.10f)

  /**
   * Samples the REAL hair color seed from the current frame inside the user's first hair stroke
   * (the chroma-key reference for the hair shader). Runs once per stroke change; the sampled
   * seed replaces the neutral default so the keying locks onto the actual hair color.
   */
  private fun ensureHairSeed(clipId: String, strokes: List<com.example.engine.retouch.state.RetouchStroke>, tex: Int, width: Int, height: Int) {
    if (strokes.isEmpty()) return
    val fp = com.example.engine.retouch.cleanup.ObjectCleanupEngine.maskFingerprint(clipId, strokes, 0L, emptyList())
    if (fp == hairSeedStrokesFp && com.example.engine.retouch.HairSeedStore.get(clipId) != null) return
    hairSeedStrokesFp = fp
    val bmp = renderEngine.readBack(tex, (width / 2).coerceIn(64, 512), (height / 2).coerceIn(64, 512), fboCleanup) ?: return
    val s = strokes.first()
    if (!s.isValid()) return
    val argb = com.example.engine.retouch.RetouchNative.sampleColor(
      bmp, s.points[0] * bmp.width, s.points[1] * bmp.height, (s.radius * bmp.width).coerceAtLeast(2f),
    )
    com.example.engine.retouch.HairSeedStore.set(
      clipId,
      floatArrayOf(
        android.graphics.Color.red(argb) / 255f,
        android.graphics.Color.green(argb) / 255f,
        android.graphics.Color.blue(argb) / 255f,
      ),
    )
  }

  private fun bindIris(
    program: Int,
    name: String,
    iris: Pair<com.ahstudio.face.core.Vec2, Float>?,
    placement: FaceWarpMapper.Placement,
    width: Int,
    height: Int,
  ) {    if (iris == null) {
      GLES20.glUniform4f(renderEngine.u(program, name), -1f, -1f, 0.01f, 0f)
      return
    }
    val uv = faceUv(iris.first.x, iris.first.y, placement, width, height)
    // Radius: frame-normalized distance scaled by the placement's x scale.
    val radiusPx = FaceWarpMapper.pointToViewportPx(
      placement, com.ahstudio.face.core.Vec2(iris.first.x + iris.second, iris.first.y)
    )
    val centerPx = FaceWarpMapper.pointToViewportPx(placement, iris.first)
    val rPx = kotlin.math.hypot((radiusPx.x - centerPx.x).toDouble(), (radiusPx.y - centerPx.y).toDouble())
    GLES20.glUniform4f(renderEngine.u(program, name), uv.first, uv.second, (rPx / width).toFloat().coerceAtLeast(0.004f), 0f)
  }

  /** Frame-normalized point (y down) -> vUv texture space (v up). */
  private fun faceUv(x: Float, y: Float, placement: FaceWarpMapper.Placement, width: Int, height: Int): Pair<Float, Float> {
    val px = FaceWarpMapper.pointToViewportPx(placement, com.ahstudio.face.core.Vec2(x, y))
    return (px.x / width).toFloat() to (1f - px.y / height).toFloat()
  }

  private fun faceUvX(x: Float, placement: FaceWarpMapper.Placement, width: Int): Float {
    val px = FaceWarpMapper.pointToViewportPx(placement, com.ahstudio.face.core.Vec2(x, 0.5f))
    return (px.x / width).toFloat()
  }

  /**
   * Inverse affine of the viewport -> mask-texture mapping (see [retouchMaskAffine] for the
   * coordinate contract that fixes the mirrored "chest mask" bug).
   */
  private fun maskInverseAffine(placement: FaceWarpMapper.Placement, width: Int, height: Int): FloatArray =
    retouchMaskAffine { fx, fy -> faceUv(fx, fy, placement, width, height) }

  fun onContextLost() {
    bodyWarpStage.onContextLost()
    renderEngine.onContextLost()
    meshHistory.clear()
    hairSeedStrokesFp = 0L
    // Fix (retouch audit G1): the cached fill texture name is dead in the new context — forget
    // it without glDelete (the driver-side object is already gone).
    cachedFillTex = 0
    cachedFillTexKey = null
    // A new GL context is a fresh environment: re-arm the stage regardless of why it was
    // disabled, or a latched failure from the old context would keep retouch off forever.
    disabled = false
    consecutivePreviewFailures = 0
    disabledAtMs = 0L
  }

  fun release() {
    bodyWarpStage.release()
    renderEngine.release()
    meshHistory.clear()
    hairSeedStrokesFp = 0L
    releaseCachedFillTex()
  }

  /** Cached GL handle of the uploaded cleanup fill texture (see the G1 fix in the cleanup path). */
  private var cachedFillTex: Int = 0
  private var cachedFillTexKey: String? = null

  /** Deletes the cached fill texture (GL thread only). Safe to call repeatedly. */
  private fun releaseCachedFillTex() {
    if (cachedFillTex != 0) {
      GLES20.glDeleteTextures(1, intArrayOf(cachedFillTex), 0)
      cachedFillTex = 0
      cachedFillTexKey = null
    }
  }

  /**
   * Diagnostic logger for the preset-execution audit (grep tag SkinRetouch). Throttled PER KEY
   * at 1/s: one rendered frame emits the whole chain (DETECTION_RESULT, ENGINE_CALLED,
   * PROCESSING_STARTED, OUTPUT_VALID, PROCESSING_COMPLETED) without flooding logcat during
   * playback. Uses logcat directly (no Android Log import needed beyond the existing one).
   */
  private val skinLogAtMs = HashMap<String, Long>()
  private fun skinLogThrottled(key: String = "", msg: () -> String) {
    val now = android.os.SystemClock.elapsedRealtime()
    synchronized(skinLogAtMs) {
      val last = skinLogAtMs[key]
      if (last != null && now - last < 1000L) return
      skinLogAtMs[key] = now
    }
    Log.i("SkinRetouch", msg())
  }

  companion object {
    private const val TAG = "RetouchStage"
    private const val EXPORT_BRUSH_WAIT_MS = 2000L

    /** Broad LF reference reach as a fraction of the FACE width (blotch/wrinkle scale). */
    private const val LF_RADIUS_FRACTION = 0.055f

    /** Gaussian tap span of the separable LF blur (4 taps each side, 9 taps total). */
    private const val LF_TAPS = 4f

    /** Consecutive preview failures before the stage latches off (a recovery budget, not one strike). */
    private const val MAX_CONSECUTIVE_PREVIEW_FAILURES = 5

    /**
     * How long after latching OFF the stage auto-rearms itself for a retry on the next render
     * (skin-presets audit B6 follow-up). 30 seconds bounds the silenced window for a transient
     * 5-frame failure streak (e.g. a surface resize, a one-frame decoder unavailability): the
     * user's next preset tap after that window sees the stage re-attempt the full render
     * instead of getting a forever-passthrough. A successful render clears the window; a
     * failure re-latches and starts a new 30s clock.
     */
    private const val DISABLED_AUTO_REARM_MS = 30_000L

    /** One log per key per second - the GL thread must never spam logcat at 30-60 fps. */
    private val lastLogAtMs = HashMap<String, Long>()

    fun skinLogThrottled(key: String, message: () -> String) {
      val now = android.os.SystemClock.uptimeMillis()
      val last = synchronized(lastLogAtMs) { lastLogAtMs[key] }
      if (last != null && now - last < 1000L) return
      synchronized(lastLogAtMs) { lastLogAtMs[key] = now }
      Log.i(TAG, message())
    }
  }
}
