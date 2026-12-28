package com.example.engine.retouch.video

import com.example.engine.retouch.body.BodyRetouchEngine
import com.example.engine.retouch.core.RetouchCatalog
import com.example.engine.retouch.core.RetouchConfig
import com.example.engine.retouch.core.RetouchEngineRegistry
import com.example.engine.retouch.eyes.EyeLipRetouchEngine
import com.example.engine.retouch.face.FaceSculptEngine
import com.example.engine.retouch.hair.HairRetouchEngine
import com.example.engine.retouch.lighting.PortraitLightingEngine
import com.example.engine.retouch.makeup.MakeupEngine
import com.example.engine.retouch.mesh.RetouchFaceMesh
import com.example.engine.retouch.skin.SkinRetouchEngine
import com.example.engine.retouch.state.RetouchFaceState
import com.example.engine.retouch.state.RetouchState
import com.example.engine.retouch.state.RetouchStateCodec

/**
 * THE single shared evaluation of retouch state -> per-frame render plan.
 *
 * The same function drives the live preview, timeline playback, scrubbing, tracked-face motion
 * and the final export (the export pipeline renders through the identical stage chain). There is
 * no separate "preview implementation": the GL stage consumes the plan this object builds, so
 * preview and export cannot diverge by construction.
 *
 * Pure Kotlin: unit-testable without Android.
 */
object RetouchFrameProcessor {

  /** Brush-mask slot sentinel: the stage replaces it with the real uploaded brush texture slot. */
  const val BRUSH_SLOT = 0
  const val NO_BRUSH = -1

  fun buildPlan(
    clipId: String,
    timelinePosMs: Long,
    state: RetouchState,
    registry: RetouchEngineRegistry,
    meshes: List<RetouchFaceMesh>,
    pose: com.example.engine.effects.BodyPose?,
    /** CLIP-LOCAL media time (speed/trim/reverse aware) - drives relight keyframe evaluation. */
    clipLocalMs: Long = 0L,
    /**
     * Strength scale for meshes served from the nearest-hold window (2026-12-28 BUG-B age
     * decay; 1f = fresh/exact analysis - paused frames and export blocking are unaffected).
     */
    serveScale: Float = 1f,
  ): FrameRetouchPlan {
    if (!state.enabled || state.isIdentity()) {
      return FrameRetouchPlan(clipId, timelinePosMs, 1f, 0f, emptyList(), emptyList(), null)
    }
    val master = state.masterIntensity.coerceIn(0f, 2f)
    // CapCut-style soft default: mask edges feather smoothly even when the user never touched
    // the Advanced > Mask Feather slider (0 produced a visible boundary ring around the face).
    val feather = (state.advanced["mask_feather"] ?: RetouchConfig.DEFAULT_MASK_FEATHER).coerceIn(0f, 1f)
    val refine = (state.advanced["sculpt_refine"] ?: 0f).coerceIn(0f, 1f)

    // Face selection (audit E5 - documented decision): "primary" state binds to the LARGEST
    // detected face (size-based, not identity-based). Rationale: FACE_PRIMARY is the default
    // slot every fresh panel edit writes into, and in the single-face case (the overwhelmingly
    // common one) largest == only. In multi-face scenes the panel's face chips let the user
    // target named per-person slots (identity keys from FaceIdentityTracker / the fallback
    // track ids) - THOSE are identity-based. Primary re-binding by size only ever affects the
    // un-targeted default slot; named-slot bindings never re-target
    // (namedFaceBindingNeverSwitchesBetweenPeople). When no key matches and the frame shows
    // exactly ONE face, the preset state aliases to it (retouchPresetAlias) - face slots
    // legitimately change identity across frames, and a lost binding used to silence the
    // user's presets with no feedback.
    val ordered = meshes.sortedByDescending { it.width() * it.height() }
    // Multi-face "All Faces" targeting (spec section 9): a state entry under FACE_ALL binds to
    // EVERY detected face that has no more specific entry (per-person key first, FACE_PRIMARY
    // on the largest face second). Precedence per mesh:
    //   1. state.faces[mesh.faceKey]   - the panel's per-person chip (identity binding)
    //   2. state.faces[FACE_PRIMARY]   - the default slot, largest face only (audit E5)
    //   3. state.faces[FACE_ALL]       - the shared look every remaining face picks up
    //   4. retouchPresetAlias          - the exactly-one-face rescue (unchanged)
    val allFacesState = state.faces[RetouchState.FACE_ALL]?.takeIf { !it.isIdentity() }
    val facePlans = ArrayList<FaceRetouchPlan>(meshes.size)
    for (mesh in ordered) {
      val bound = state.faces[mesh.faceKey]
        ?: state.faces[RetouchState.FACE_PRIMARY]?.takeIf { mesh === ordered.first() }
        ?: allFacesState
        ?: retouchPresetAlias(state, mesh, ordered)
        ?: continue
      // Serve-strength decay (2026-12-28 BUG-B fix): scale every strength the bound face state
      // carries so a lagging served mask renders faded instead of full-strength off-face.
      val fs = if (serveScale < 0.999f) bound.decayed(serveScale) else bound

      val warpOps = ArrayList<com.ahstudio.face.deformation.WarpOp>(16)
      if (fs.face.values.any { it != 0f }) {
        warpOps += FaceSculptEngine.build(mesh, fs.face, refine)
      }

      // Hairline Correct (signed, hair category): geometric push at the mesh forehead-top
      // boundary - positive raises the hairline, negative lowers it. Executed by the same
      // FaceWarpPass as the sculpt ops.
      val hairline = fs.hair.intensities["hairline"] ?: 0f
      if (kotlin.math.abs(hairline) > 0.001f) {
        val b = mesh.bounds
        val cx = (b[0] + b[2]) * 0.5f
        val top = b[1] + mesh.height() * 0.03f
        warpOps += com.ahstudio.face.deformation.WarpOp(
          com.ahstudio.face.deformation.WarpType.PUSH,
          com.ahstudio.face.core.Vec2(cx, top),
          mesh.width() * 0.55f,
          kotlin.math.abs(hairline) * 0.03f,
          com.ahstudio.face.core.Vec2(0f, if (hairline > 0) -1f else 1f),
        )
      }

      // Brow Shape (makeup category): gentle grooming lifts at the detected eyebrows - a
      // geometric tool, executed through the same warp pass as the sculpt ops.
      val browShape = fs.makeup.intensities["eyebrow_shape"] ?: 0f
      if (browShape > 0.001f) {
        for (c in mesh.browCentroids()) {
          warpOps += com.ahstudio.face.deformation.WarpOp(
            com.ahstudio.face.deformation.WarpType.PUSH,
            c, mesh.width() * 0.18f, browShape * 0.018f,
            com.ahstudio.face.core.Vec2(0f, -1f),
          )
        }
      }

      // Eyes & lips: color plan + geometric ops appended to the sculpt list.
      val lipColor = fs.colors["lip_color"]
      val (beautyPlan, eyeLipOps) = EyeLipRetouchEngine.build(mesh, fs.eyes, fs.lips, lipColor)
      warpOps += eyeLipOps

      // Skin: the per-tool sliders PLUS the active skin-look preset + its adjustments (one
      // evaluation, one shared pass -> preview and export consume identical values).
      val skinPlan = SkinRetouchEngine.buildForFace(fs, brushNeeded(fs.skin["localized"]))
      var makeupPlan = MakeupEngine.build(
        fs.makeup.styles, fs.makeup.colors, fs.makeup.intensities,
        brushNeeded(if (fs.makeup.intensityOf("makeup_custom") != 0f) 1f else 0f),
      )
      // Face Contour (face category): boundary shading along the mesh contour - the same
      // multiply-darkened CH_CONTOUR channel the makeup contouring layer uses, driven by the
      // face tool's intensity so the slider renders through the shared makeup pass.
      val faceContour = fs.face["contour"] ?: 0f
      if (faceContour > 0.001f) {
        val contourLayer = com.example.engine.retouch.video.MakeupLayer(
          maskChannel = com.example.engine.retouch.core.RetouchMaskBaker.MaskBake.CH_CONTOUR,
          r = 0.10f, g = 0.06f, b = 0.05f,
          opacity = faceContour * 0.55f,
          blendMode = com.example.engine.retouch.makeup.MakeupEngine.BLEND_MULTIPLY,
          finish = 0, gradient = com.example.engine.retouch.makeup.MakeupEngine.GRADIENT_FLAT,
          matteHF = 0f, chromaTransfer = 0f,
        )
        makeupPlan = if (makeupPlan == null)
          com.example.engine.retouch.video.MakeupPlan(listOf(contourLayer), NO_BRUSH)
        else com.example.engine.retouch.video.MakeupPlan(
          (makeupPlan.layers + contourLayer).take(RetouchConfig.MAX_MAKEUP_LAYERS),
          makeupPlan.customMaskIndex,
        )
      }
      // Hair strokes are stored under the brush tool id ("hair_color"); accept the legacy
      // "hair" key so projects saved by earlier builds keep working.
      val hairBrushed = fs.strokes["hair_color"].orEmpty().isNotEmpty() ||
        fs.strokes["hair"].orEmpty().isNotEmpty()
      val hairPlan = HairRetouchEngine.build(
        fs.hair.intensities, fs.hair.colorArgb, null,
        if (hairBrushed) BRUSH_SLOT else NO_BRUSH,
      )
      val lightingPlan = PortraitLightingEngine.build(fs.lighting.intensities, fs.lighting, clipLocalMs)

      val plan = FaceRetouchPlan(
        faceKey = mesh.faceKey,
        mesh = mesh,
        warpOps = FaceSculptEngine.prioritize(warpOps, RetouchConfig.MAX_WARP_OPS),
        skin = skinPlan,
        beauty = beautyPlan,
        makeup = makeupPlan,
        hair = hairPlan,
        lighting = lightingPlan,
      )
      if (!plan.isInactive) facePlans += plan
    }

    // Body: pose-driven plan (independent of faces; one body per frame).
    var hasBodyChannels = false
    var bodyOpsSkipped = false
    val bodyState = state.faces.values.firstOrNull { f -> f.body.values.any { it != 0f } }
    if (bodyState != null) {
      val bodyPlan = BodyRetouchEngine.build(
        bodyState.body, pose,
        customStrokes = bodyState.strokes["custom"].orEmpty(),
        customStrength = bodyState.body["custom"] ?: 0f,
      )
      hasBodyChannels = bodyPlan.warpChannels?.isActive() == true
      // Extra pose-anchored ops ride the first face plan's warp list; when no face plan exists,
      // synthesize a face-less entry so body-only retouch still renders.
      if (bodyPlan.extraOps.isNotEmpty()) {
        val target = facePlans.firstOrNull()
        if (target != null) {
          val idx = facePlans.indexOf(target)
          facePlans[idx] = target.copy(
            warpOps = FaceSculptEngine.prioritize(target.warpOps + bodyPlan.extraOps, RetouchConfig.MAX_WARP_OPS)
          )
        } else if (meshes.isNotEmpty()) {
          facePlans += FaceRetouchPlan(
            faceKey = meshes.first().faceKey, mesh = meshes.first(),
            warpOps = FaceSculptEngine.prioritize(bodyPlan.extraOps, RetouchConfig.MAX_WARP_OPS),
            skin = null, beauty = null, makeup = null, hair = null, lighting = null,
          )
        } else {
          // No mesh to carry body ops. Keep evaluating independent cleanup and relighting.
          bodyOpsSkipped = true
        }
      }
    }

    val cleanupPlan = if (!state.cleanup.isIdentity()) {
      CleanupPlan(
        strokesEpoch = state.cleanup.epoch,
        intensity = state.cleanup.intensities.values.maxOrNull()?.coerceIn(0f, 1f) ?: 1f,
        bindToFace = state.cleanup.bindToFace,
      )
    } else null

    val activeOrder = registry.evaluationOrder(state.order)
    // Positional lights that no face plan emitted this frame — whether because NO face mesh
    // was detected at all, or because this frame's detected faces were all bound to OTHER
    // slots — still render. Relighting presets are a clip-level choice: they must show on
    // every frame of the clip, not only on frames with a live detection. Face-anchored
    // lights without a mesh are resolved by the stage against the fallback face anchor
    // (RelightLayoutCache.faceFallbackFor) instead of being dropped.
    val emittedLightIds = facePlans.asSequence()
      .mapNotNull { it.lighting }
      .flatMap { it.lights.asSequence() }
      .map { it.id }
      .toSet()
    val unmatchedSources = state.faces.entries
      .sortedBy { if (it.key == RetouchState.FACE_PRIMARY) "" else it.key }
      .flatMap { it.value.lighting.lights }
      .filter { it.id !in emittedLightIds }
    val manualLights = com.example.engine.retouch.lighting.RelightLights.buildAll(
      unmatchedSources, clipLocalMs,
    )
    val manualLighting = if (manualLights.isNotEmpty()) {
      LightingPlan(
        lightDirX = 0f, lightDirY = 0f, lightDirZ = 1f,
        intensity = 0f, softness = 0.5f, temperature = 0f,
        shadowRecovery = 0f, highlightControl = 0f, relight3d = 0f,
        backgroundBalance = 0f, faceExposure = 0f, portraitContrast = 0f, fillLight = 0f,
        lights = manualLights,
      )
    } else null

    return FrameRetouchPlan(
      clipId = clipId,
      timelinePosMs = timelinePosMs,
      masterIntensity = master,
      maskFeather = feather,
      order = activeOrder.map { it.id },
      faces = facePlans,
      cleanup = cleanupPlan,
      notes = if (bodyOpsSkipped) listOf("body reshape skipped: no face mesh to carry pose ops") else emptyList(),
      manualLighting = manualLighting,
    ).let { if (!bodyOpsSkipped && !hasBodyChannels && bodyState != null && facePlans.isEmpty() && cleanupPlan == null && manualLighting == null) {
      // Nothing ended up renderable (e.g. body channels empty and no pose ops) - honest no-op.
      FrameRetouchPlan(clipId, timelinePosMs, master, feather, emptyList(), emptyList(), null)
    } else it }
  }

  /** True when any face entry in the state would render (used by the coverage policy + UI). */
  fun planWouldRender(state: RetouchState): Boolean {
    val plan = buildPlan("probe", 0L, state, RetouchEngineRegistry(), emptyList(), null)
    return plan.faces.isNotEmpty() || plan.cleanup != null || plan.manualLighting != null
  }

  /**
   * FACE-KEY CHURN ALIAS - the "presets sometimes apply, sometimes not" fix (device report
   * 2026-11-06). Preset state is written per face slot key, but a slot's key legitimately
   * changes identity over time: FaceIdentityTracker expires a slot after 3s without a detection
   * (SLOT_TTL_US) and issues a NEW key on re-detection; a fast head move past MAX_SLOT_DISTANCE
   * does the same; the box-level fallback path keys faces by per-frame index. When the stored
   * key no longer matches any detected face, the state lookup missed and the user's applied
   * preset silently stopped rendering - the panel kept showing it applied while the video
   * showed nothing (or the effect flickered off mid-playback).
   *
   * Contract: when the frame contains EXACTLY ONE detected face, that face can be nobody else
   * - any non-primary state entry belongs to it. Bind the MOST-EDITED entry (deterministic:
   * most non-zero tool values, ties broken by key order). With two or more detected faces the
   * strict per-key binding stays EXACTLY as before (namedFaceBindingNeverSwitchesBetweenPeople):
   * settings must never jump between two real people.
   */
  private fun retouchPresetAlias(
    state: RetouchState,
    mesh: RetouchFaceMesh,
    ordered: List<RetouchFaceMesh>,
  ): RetouchFaceState? {
    if (ordered.size != 1 || ordered.first() !== mesh) return null
    val candidates = state.faces.entries.filter {
      it.key != RetouchState.FACE_PRIMARY && !it.value.isIdentity()
    }
    if (candidates.isEmpty()) return null
    return candidates.maxWithOrNull(compareBy({ editedWeight(it.value) }, { it.key }))?.value
  }

  /** Deterministic "how much has this face been edited" score for the single-face alias. */
  private fun editedWeight(fs: RetouchFaceState): Int =
    fs.skin.count { it.value != 0f } +
      fs.face.count { it.value != 0f } +
      fs.eyes.count { it.value != 0f } +
      fs.lips.count { it.value != 0f } +
      fs.body.count { it.value != 0f } +
      fs.makeup.intensities.count { it.value != 0f } +
      fs.makeup.styles.size +
      fs.hair.intensities.count { it.value != 0f } +
      fs.lighting.intensities.count { it.value != 0f } +
      fs.colors.size +
      fs.strokes.values.count { it.isNotEmpty() }

  private fun brushNeeded(v: Float?): Int = if (v != null && v != 0f) BRUSH_SLOT else NO_BRUSH
}
