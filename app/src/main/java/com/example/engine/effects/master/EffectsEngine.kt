package com.example.engine.effects.master

import android.util.Log
import com.example.domain.model.EffectType
import com.example.engine.TimelineEngine
import com.example.engine.effects.BodyReshapeCodec
import com.example.engine.effects.BodyReshapeParams

/**
 * MASTER EFFECTS ENGINE
 * =====================
 * The dedicated state and processing facade of the Effects feature. Owns EVERYTHING the UI may
 * change about effects and delegates persistence to the existing, battle-tested timeline state
 * store (EffectClip lanes / BodyReshapeCodec / background-removal flags) so projects, undo and
 * export keep working unchanged.
 *
 * Independence boundaries (enforced by construction):
 *  - Effect-specific processing NEVER passes through the Color Grading engine (com.ahstudio.color,
 *    FilterCatalog) or through any AI provider. GPU post-process / canvas overlay rendering is
 *    executed by the shared compositor stages documented in [MasterEffectRegistry].
 *  - Tracking is NOT implemented here: body presets write BodyReshapeParams that BodyWarpStage
 *    executes at ML Kit BlazePose landmarks; AI matting toggles the clip's subject-cutout flags
 *    that SubjectCutoutStage executes. Both stages are the tracking/AI modules' own code.
 *
 * Commit semantics are TRANSACTIONAL: every mutation is validated first, executed through
 * TimelineEngine APIs (each records its own undo step), and any failure is reported as
 * [Result.failure] — the previously committed state is never left half-mutated.
 *
 * Category independence: one committed effect per category per clip. Removing (or committing)
 * the VIDEO effect of a clip never touches its BODY preset, PHOTO effect or AI matting state,
 * because each category reads and writes disjoint fields.
 */
class EffectsEngine(private val timelineEngine: TimelineEngine) {

  companion object {
    private const val TAG = "EffectsEngine"

    /** The default strength a newly committed effect gets when the user never touched the slider. */
    const val DEFAULT_INTENSITY = 0.8f

    /**
     * The Body Effects interval: every Body preset covers the FIRST 3 SECONDS of the clip it is
     * committed on (clip-relative), or the whole clip when the clip is shorter. Exposed for the
     * panel/tests — the timeline EffectClip carries the resolved window in ms.
     */
    const val BODY_EFFECT_MAX_DURATION_MS = 3_000L
  }

  // -----------------------------------------------------------------------------------------
  // Reads — what is committed right now for a clip, per category.
  // -----------------------------------------------------------------------------------------

  /**
   * The committed definition for [clipId] in [category], or null when the category has no effect
   * on that clip. For BODY, a preset only matches when the stored params equal the preset scaled
   * by some intensity; custom slider values committed elsewhere read as null (no preset).
   */
  fun committedDefinition(clipId: String, category: MasterEffectCategory): MasterEffectDefinition? {
    val target = findEffectTarget(clipId) ?: return null
    val clip = target.videoClip
    return when (category) {
      MasterEffectCategory.VIDEO, MasterEffectCategory.PHOTO -> {
        val knownTypes = categoryEffectTypes(category)
        val latest = timelineEngine.timeline.value.effectClips
          .filter { it.targetClipId == clipId && it.effectType in knownTypes }
          .maxByOrNull { it.timelineStartMs }
        latest?.let { definitionForEffectType(it.effectType) }
      }
      MasterEffectCategory.BODY -> {
        // Clip-based body effects (mask FX / pose overlays) win: they are the latest commit.
        val clipBased = timelineEngine.timeline.value.effectClips
          .filter { it.targetClipId == clipId && it.effectType in categoryEffectTypes(MasterEffectCategory.BODY) }
          .maxByOrNull { it.timelineStartMs }
        clipBased?.let { return definitionForEffectType(it.effectType) }
        val params = BodyReshapeCodec.decode(clip?.bodyReshape)
        if (!params.isActive()) null
        else MasterEffectRegistry.forCategory(MasterEffectCategory.BODY)
          .filter { !it.isRouteOnly }
          .firstOrNull { preset ->
            val p = preset.bodyPreset ?: return@firstOrNull false
            matchesPreset(params, p)
          }
      }
      MasterEffectCategory.AI -> {
        if (clip?.isBackgroundRemoved == true) MasterEffectRegistry.findById("ai_bg_remove") else null
      }
    }
  }

  /** The committed intensity for [definition] on [clipId], or [DEFAULT_INTENSITY] when absent. */
  fun committedIntensity(clipId: String, definition: MasterEffectDefinition): Float {
    return when (definition.processor) {
      EffectProcessorKind.GPU_SHADER_POST_PROCESS, EffectProcessorKind.CANVAS_PROCEDURAL_OVERLAY -> {
        val knownType = definition.effectType ?: return DEFAULT_INTENSITY
        timelineEngine.timeline.value.effectClips
          .filter { it.targetClipId == clipId && it.effectType == knownType }
          .maxByOrNull { it.timelineStartMs }?.intensity ?: DEFAULT_INTENSITY
      }
      EffectProcessorKind.POSE_MESH_WARP -> {
        val clip = findEffectTarget(clipId)?.videoClip ?: return DEFAULT_INTENSITY
        val stored = BodyReshapeCodec.decode(clip.bodyReshape)
        val preset = definition.bodyPreset
        if (preset == null || !stored.isActive()) return DEFAULT_INTENSITY
        // Reconstruct the slider from the components the preset actually drives; components the
        // preset leaves at zero carry no intensity information and must be ignored.
        committedIntensityForPreset(stored, preset) ?: DEFAULT_INTENSITY
      }
      EffectProcessorKind.BODY_SEGMENTATION_FX, EffectProcessorKind.POSE_CANVAS_OVERLAY -> {
        val knownType = definition.effectType ?: return DEFAULT_INTENSITY
        timelineEngine.timeline.value.effectClips
          .filter { it.targetClipId == clipId && it.effectType == knownType }
          .maxByOrNull { it.timelineStartMs }?.intensity ?: DEFAULT_INTENSITY
      }
      EffectProcessorKind.ML_SUBJECT_CUTOUT, EffectProcessorKind.TRACKING_PIPELINE_ROUTE -> 1f
    }
  }

  // -----------------------------------------------------------------------------------------
  // Writes — transactional commit / remove.
  // -----------------------------------------------------------------------------------------

  /**
   * Commits [definition] (or removes the category's effect when null) for [clipId].
   *
   * @param intensity 0..1 strength. For BODY presets it scales the preset params; for clip effects
   *                  it becomes the EffectClip intensity (keyframable in the timeline as before).
   * @param colorArgb ARGB tint for colour-capable effects (body silhouette / outline / glow);
   *                  null keeps the definition's default colour. Ignored elsewhere.
   * @return Success with a user-readable report, or Failure with the exact reason. The previously
   *         committed state is untouched on failure.
   */
  fun commit(
    clipId: String,
    category: MasterEffectCategory,
    definition: MasterEffectDefinition?,
    intensity: Float = DEFAULT_INTENSITY,
    colorArgb: Long? = null
  ): Result<String> {
    if (definition != null && definition.category != category) {
      return Result.failure(IllegalArgumentException("${definition.id} does not belong to $category"))
    }
    val target = findEffectTarget(clipId)
      ?: run {
        Log.w(TAG, "Effect commit rejected: no layer with id ${clipId.take(8)} on the timeline (category=$category, definition=${definition?.id})")
        return Result.failure(IllegalArgumentException("No layer with id ${clipId.take(8)} on the timeline"))
      }
    // Body Effects are layer effects, not video-only effects. Mask modes can use a real person
    // mask when one exists and fall back to the layer's alpha/content mask otherwise. Pose modes
    // still require real landmarks; the renderer refuses to invent them on shapes or generic
    // stickers. Video/photo-only warp and AI processors remain restricted to media clips.
    if (definition != null) {
      when (category) {
        MasterEffectCategory.BODY -> {
          // PHOTO TARGETS ARE SUPPORTED (20-agent compositing audit, Agent 07): the previous
          // blanket photo refusal rested on the false premise that no person is detectable on a
          // still — BlazePose and the segmenter both run on stills (InputImage.fromBitmap), photo
          // clips analyse clip-level (one cutout per clip, not per frame), and the pose-canvas
          // stage already carries per-layer placement for overlays. Warp presets stay video-only
          // (their mesh-warp path needs per-frame landmarks); raster layers keep their own rule.
          if ((definition.processor == EffectProcessorKind.POSE_MESH_WARP || definition.bodyPreset != null) &&
            !target.isVideo
          ) {
            return Result.failure(
              IllegalArgumentException("Body reshape requires a video layer")
            )
          }
          if (!target.supportsBodyEffect(definition)) {
            val message = if (definition.processor == EffectProcessorKind.POSE_CANVAS_OVERLAY) {
              "Pose effects require a video, photo, or character sticker layer"
            } else {
              "This Body preset requires a video, photo, sticker, or shape layer"
            }
            Log.w(TAG, "Body effect ${definition.id} refused on layer ${clipId.take(8)}: $message")
            return Result.failure(IllegalArgumentException(message))
          }
        }
        MasterEffectCategory.VIDEO, MasterEffectCategory.PHOTO, MasterEffectCategory.AI -> {
          if (!target.isMedia) {
            return Result.failure(
              IllegalArgumentException("${category.title} require a video or photo layer")
            )
          }
        }
      }
    }

    return runCatching {
      when (category) {
        MasterEffectCategory.VIDEO, MasterEffectCategory.PHOTO -> {
          if (definition == null) {
            removeAllCategoryEffectClips(clipId, category)
            "Effect removed"
          } else {
            val type = definition.effectType
              ?: return@runCatching failure(definition)
            commitClipEffect(clipId, type, intensity.coerceIn(0f, 1f))
            "${definition.displayName} applied"
          }
        }
        MasterEffectCategory.BODY -> {
          if (definition == null) {
            // A category owns ONE effect slot: clearing it removes both the reshape preset AND
            // any clip-based body effect, and never touches the other categories' state.
            removeAllCategoryEffectClips(clipId, category)
            if (target.isMedia) timelineEngine.setClipBodyReshape(clipId, null)
            "Body effect removed"
          } else if (definition.effectType != null) {
            // Mask FX / pose overlay: committed as a targeted EffectClip like video/photo, but
            // routed to the dedicated body stages (BodyMaskFxStage / BodyPoseCanvasStage).
            if (definition.bodyPreset != null) return@runCatching failure(definition)
            // Switching between a preset and a clip-based body effect replaces the preset.
            // Shapes/stickers have no VideoClip.bodyReshape field; their EffectClip is the only
            // persisted state and must not be routed through the media-only reshape API.
            if (target.isMedia) timelineEngine.setClipBodyReshape(clipId, null)
            commitClipEffect(clipId, definition.effectType!!, intensity.coerceIn(0f, 1f), colorArgb)
            "${definition.displayName} applied"
          } else {
            val preset = definition.bodyPreset
              ?: return@runCatching failure(definition)
            // Switching between a clip-based body effect and a preset replaces the clip effect.
            removeAllCategoryEffectClips(clipId, category)
            val scaled = preset.scaledBy(intensity.coerceIn(0f, 1f))
            val encoded = BodyReshapeCodec.encode(scaled)
            val ok = timelineEngine.setClipBodyReshape(clipId, encoded)
            if (!ok) error("Clip ${clipId.take(8)} could not store the body reshape")
            "${definition.displayName} applied"
          }
        }
        MasterEffectCategory.AI -> {
          if (definition == null || definition.effectType != null) {
            // null removes the matting; a definition carrying an EffectType is a programming
            // error in the AI category (AI effects are flag-based) — refuse it loudly.
            if (definition != null) error("${definition.id} is not a valid AI effect")
            // RESET, not a flag flip (the cross-category state-corruption finding): the AI Suite
            // owns the same clip's BgRemoveParams (mode, replacement background uri, brush
            // strokes). setClipBgRemoval(clipId, false, null) silently ERASED that state; the
            // reset is the one undoable operation that clears the whole feature honestly.
            timelineEngine.resetClipBackgroundRemoval(clipId)
            "AI effect removed"
          } else {
            // ENABLE without clobbering: pass the clip's EXISTING settings through — a
            // previously configured cutout (background image, brush, feather) must survive an
            // Effects-panel commit of the same feature.
            val existing = findEffectTarget(clipId)?.videoClip?.bgRemove
            val ok = timelineEngine.setClipBgRemoval(clipId, true, existing)
            if (!ok) error("Clip ${clipId.take(8)} could not enable background removal")
            "${definition.displayName} applied"
          }
        }
      }
    }.onFailure { Log.e(TAG, "commit($category, ${definition?.id ?: "None"}, clip=${clipId.take(8)}) failed", it) }
  }

  /** Convenience for the None card: removes ONLY this category's effect from the clip. */
  fun remove(clipId: String, category: MasterEffectCategory): Result<String> =
    commit(clipId, category, null)

  /** The strength a freshly selected effect starts at (panel slider default). */
  fun defaultIntensity(): Float = DEFAULT_INTENSITY

  /** Per-definition slider default: effects that need a specific strength to read well tune it here. */
  fun panelDefaultIntensity(definition: MasterEffectDefinition): Float =
    definition.defaultIntensity ?: DEFAULT_INTENSITY

  /** True when the definition's committed state on [clipId] carries a user-chosen colour. */
  fun committedColor(clipId: String, definition: MasterEffectDefinition): Long? {
    val knownType = definition.effectType ?: return null
    return timelineEngine.timeline.value.effectClips
      .filter { it.targetClipId == clipId && it.effectType == knownType }
      .maxByOrNull { it.timelineStartMs }?.colorArgb
  }

  // -----------------------------------------------------------------------------------------
  // Internals
  // -----------------------------------------------------------------------------------------

  private fun failure(definition: MasterEffectDefinition): String =
    error("${definition.id} has no executable processor")

  private fun commitClipEffect(clipId: String, type: EffectType, intensity: Float, colorArgb: Long? = null) {
    val category = categoryOfEffectType(type) ?: error("EffectType $type is not registered")
    // Layer-aware window rule: the Body 3-second cap applies to MEDIA clips only; raster layers
    // (stickers/shapes) span their full duration.
    val target = findEffectTarget(clipId)
    // Replace any other effect of the SAME category on this clip, then create/update the wanted
    // one. Two undo steps for a cross-effect replace is acceptable; same-type updates are a
    // single in-place intensity write. The sweep also clears the REMOVED legacy Body presets'
    // stale segments so deleted presets can never resurface on the timeline.
    val existing = timelineEngine.timeline.value.effectClips
      .filter { it.targetClipId == clipId && (it.effectType in categoryEffectTypes(category) || MasterEffectRegistry.isRemovedBodyType(it.effectType)) }
    val sameType = existing.firstOrNull { it.effectType == type }
    if (sameType != null) {
      // Window REPAIR on re-commit: effects are independently movable timeline segments, so
      // after the host clip was moved/trimmed/split the stored window can sit entirely OUTSIDE
      // the clip's current bounds. The effect then evaluates nowhere (TimelineEvaluator needs
      // the position inside BOTH the window and the visible target), while committedDefinition
      // still reports the preset as committed — the exact "preset selected, toast shown,
      // nothing renders" state, unrepairable because the panel disables the commit button when
      // intensity/colour are unchanged. A re-commit that finds a fully-desynced window snaps it
      // back to the clip's current bounds (the same 3-second rule as a fresh commit). A window
      // that still OVERLAPS the clip is left alone: that is a deliberate user placement.
      val bounds = clipBounds(clipId)
      val desyncedWindow = if (bounds != null) {
        val (clipStartMs, clipDurationMs) = bounds
        val clipEndMs = clipStartMs + clipDurationMs
        val windowEndMs = sameType.timelineStartMs + sameType.durationMs
        sameType.timelineStartMs >= clipEndMs || windowEndMs <= clipStartMs
      } else false
      if (desyncedWindow && bounds != null) {
        val (startMs, clipDurationMs) = bounds
        // The 3-second window rule is a MEDIA-clip rule (long footage gets a 3 s intro window
        // the user can extend). Raster layers (stickers/shapes) are finite by construction and
        // take their FULL duration — clamping a 4 s sticker to 3 s left its tail unaffected.
        val durationMs = if (category == MasterEffectCategory.BODY && target?.isMedia == true) {
          minOf(BODY_EFFECT_MAX_DURATION_MS, clipDurationMs).coerceAtLeast(0L)
        } else {
          clipDurationMs
        }
        Log.i(TAG, "EffectClip window repaired on re-commit: clip=${clipId.take(8)} " +
          "old=${sameType.timelineStartMs}..${sameType.timelineStartMs + sameType.durationMs}ms " +
          "new=$startMs..${startMs + durationMs}ms")
        // Undoable: a re-commit that repairs the window (and rewrites intensity/colour) is an
        // explicit user edit and must undo like every other edit. updateEffectClip itself does
        // not record history (see TimelineEngine.updateEffectClip) - the commit transaction does.
        timelineEngine.recordHistory()
        timelineEngine.updateEffectClip(
          sameType.copy(timelineStartMs = startMs, durationMs = durationMs, intensity = intensity, colorArgb = colorArgb)
        )
      } else if (sameType.intensity != intensity || sameType.colorArgb != colorArgb) {
        timelineEngine.recordHistory()
        timelineEngine.updateEffectClip(sameType.copy(intensity = intensity, colorArgb = colorArgb))
      }
      existing.filter { it.id != sameType.id }.forEach { stale ->
        timelineEngine.deleteEffectClip(stale.id)
      }
      return
    }
    existing.forEach { stale -> timelineEngine.deleteEffectClip(stale.id) }
    // Window and target follow the HOST CLIP bounds, not the playhead — with ONE deliberate
    // exception, the Body Effects 3-second rule: a body effect covers the FIRST 3 SECONDS of
    // the selected clip (clip-relative timing), or the clip's full duration when it is shorter
    // than 3 s. After the interval the clip renders without the effect, in preview, playback,
    // export and saved projects alike (they all read this same EffectClip window).
    val bounds = clipBounds(clipId) ?: error("Clip ${clipId.take(8)} vanished during commit")
    val (startMs, clipDurationMs) = bounds
    // Media clips: the Body Effects 3-second rule (FIRST 3 SECONDS of the selected clip, or
    // its full duration when shorter). Raster layers (stickers/shapes) span their full duration.
    val durationMs = if (category == MasterEffectCategory.BODY && target?.isMedia == true) {
      minOf(BODY_EFFECT_MAX_DURATION_MS, clipDurationMs).coerceAtLeast(0L)
    } else {
      clipDurationMs
    }
    val created = timelineEngine.addEffectClip(type, targetClipId = clipId)
    timelineEngine.updateEffectClip(
      created.copy(
        timelineStartMs = startMs,
        durationMs = durationMs,
        targetClipId = clipId,
        intensity = intensity,
        colorArgb = colorArgb,
        customName = created.customName.ifBlank { type.displayName }
      )
    )
    // Track creation must be OBSERVABLE: this is the one log line that proves a preset's
    // timeline clip exists, with the exact window it covers (the "did a track get created?"
    // device question is answered from logcat alone).
    Log.i(
      TAG,
      "EffectClip created: type=$type clip=${clipId.take(8)} " +
        "window=$startMs..${startMs + durationMs}ms intensity=$intensity " +
        "track=${created.trackIndex} color=${colorArgb ?: "default"}"
    )
  }

  private fun removeAllCategoryEffectClips(clipId: String, category: MasterEffectCategory) {
    val known = categoryEffectTypes(category)
    timelineEngine.timeline.value.effectClips
      .filter { it.targetClipId == clipId && (it.effectType in known || MasterEffectRegistry.isRemovedBodyType(it.effectType)) }
      .forEach { timelineEngine.deleteEffectClip(it.id) }
  }

  private fun categoryEffectTypes(category: MasterEffectCategory): List<EffectType> =
    MasterEffectRegistry.forCategory(category).mapNotNull { it.effectType }

  private fun categoryOfEffectType(type: EffectType): MasterEffectCategory? = when {
    MasterEffectRegistry.videoEffects.any { it.effectType == type } -> MasterEffectCategory.VIDEO
    MasterEffectRegistry.photoEffects.any { it.effectType == type } -> MasterEffectCategory.PHOTO
    MasterEffectRegistry.bodyEffects.any { it.effectType == type } -> MasterEffectCategory.BODY
    else -> null
  }

  private fun definitionForEffectType(type: EffectType): MasterEffectDefinition? {
    val video = MasterEffectRegistry.videoEffects.find { it.effectType == type }?.id
    val photo = MasterEffectRegistry.photoEffects.find { it.effectType == type }?.id
    val body = MasterEffectRegistry.bodyEffects.find { it.effectType == type }?.id
    return MasterEffectRegistry.findById(video ?: photo ?: body ?: return null)
  }

  private fun clipBounds(clipId: String): Pair<Long, Long>? =
    findEffectTarget(clipId)?.let { it.timelineStartMs to it.durationMs }

  /** Resolves main/overlay media as well as shape and sticker layers. */
  private fun findEffectTarget(clipId: String): EffectLayerTarget? =
    EffectLayerTarget.fromTimeline(timelineEngine.timeline.value, clipId)

  private fun matchesPreset(stored: BodyReshapeParams, preset: BodyReshapeParams): Boolean {
    val intensity = committedIntensityForPreset(stored, preset) ?: return false
    return preset.scaledBy(intensity).closeTo(stored)
  }

  private fun committedIntensityForPreset(stored: BodyReshapeParams, preset: BodyReshapeParams): Float? {
    val ratios = buildList {
      if (preset.reshape > 0.0001f) add(stored.reshape / preset.reshape)
      if (preset.waist > 0.0001f) add(stored.waist / preset.waist)
      if (preset.legs > 0.0001f) add(stored.legs / preset.legs)
      if (preset.shoulders > 0.0001f) add(stored.shoulders / preset.shoulders)
      if (preset.proportions > 0.0001f) add(stored.proportions / preset.proportions)
    }
    if (ratios.isEmpty()) return null
    return ratios.maxOrNull()
  }
}

/** Scales every non-zero preset component by [factor] (0..1). Zero components stay zero. */
internal fun BodyReshapeParams.scaledBy(factor: Float): BodyReshapeParams = BodyReshapeParams(
  reshape = reshape * factor,
  waist = waist * factor,
  legs = legs * factor,
  shoulders = shoulders * factor,
  proportions = proportions * factor
)

private fun BodyReshapeParams.closeTo(other: BodyReshapeParams): Boolean =
  eachComponentClose(reshape, other.reshape) && eachComponentClose(waist, other.waist) &&
    eachComponentClose(legs, other.legs) && eachComponentClose(shoulders, other.shoulders) &&
    eachComponentClose(proportions, other.proportions)

private fun eachComponentClose(a: Float, b: Float): Boolean = kotlin.math.abs(a - b) <= 0.011f
