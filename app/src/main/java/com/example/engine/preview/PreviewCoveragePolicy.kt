package com.example.engine.preview

import com.ahstudio.color.core.ColorState
import com.ahstudio.face.deformation.DeformationCodec
import com.ahstudio.face.deformation.isActive as isFaceDeformActive
import com.example.domain.model.FilterSettings
import com.example.domain.model.Timeline
import com.example.domain.model.VideoAdjustments
import com.example.domain.model.VideoClip
import com.example.engine.color.ColorEngineHost
import com.example.engine.composition.gpu.GpuMaskUniforms
import com.example.engine.effects.BodyReshapeCodec
import com.example.engine.effects.media3.PreviewLookPolicy

/**
 * The other half of the preview/export parity rule: effects the plain player path cannot draw
 * must switch the live preview to the GPU compositor, exactly like chroma key / background
 * removal already do. Without this, an effect landed on the clip (and showed up in the export)
 * while the preview silently kept showing the un-effected picture.
 *
 * Everything checked here renders only in the compositor (`GpuCompositionRenderer` /
 * `ColorGradeStage`), never in the Media3 player graph:
 *  - face / body reshape (mesh warps),
 *  - AR overlays,
 *  - colour-engine grades beyond a plain LUT (`ColorGradeJson` lift/gamma/curves/HSL/...),
 *  - explicitly set looks (filter / adjustments): main-track clips, overlay clips and the
 *    project-level fallback. The player path's ONLY success signal for a look graph is a
 *    non-throwing `setVideoEffects` - it never proved a graded frame was actually presented
 *    (the Media3 GL node can silently degrade to identity / drop presentation on some devices,
 *    which is the reported "filter preview only works after switching to another tool" bug),
 *    so looks render with the export shaders in the compositor instead,
 *  - tracked blur / mosaic effect clips.
 *
 * Pure Kotlin (domain models + pure codecs only) so the JVM test harness can execute it.
 */
object PreviewCoveragePolicy {

  fun requiresComposition(timeline: Timeline): Boolean {
    if (timeline.videoClips.any { !it.stabilize.isNullOrBlank() }) return true
    val clips = timeline.videoClips + timeline.overlayClips
    // Master Retouch (skin / sculpt / eyes-lips / makeup / hair / lighting) renders ONLY in the
    // compositor stage; without this term a retouched project would preview through the plain
    // player and silently show no retouch while the export did - the exact parity bug class the
    // rest of this policy guards against.
    if (clips.any { retouchActive(it) }) return true
    // Mesh-warp retouch (face / body) and AR face overlays.
    if (clips.any { faceReshapeActive(it) || bodyReshapeActive(it) }) return true
    if (clips.any { !it.arOverlay.isNullOrBlank() }) return true
    // A colour-engine grade that is more than a LUT (wheels / curves / HSL / mixer / ...).
    if (clips.any { hasNonLutGrade(it) }) return true
    // An explicitly set look (main-track clip, project-level fallback, or overlay clip) renders
    // in the compositor. Overlay clips always needed this (the overlay lane has no grading node);
    // main-track / project-level looks joined them after the cold-launch filter-preview bug: the
    // Media3 graph reported APPLIED while the device silently presented no graded frame, so the
    // look became visible only when another tool (Chroma Key / Effects) activated the compositor.
    // There is no reliable failure signal to react to on that path - the compositor is the one
    // renderer whose presentation chain is verifiable (generation bump -> decode -> draw ->
    // swapBuffers), and it grades every layer with the export shaders.
    if (hasActiveLook(timeline)) return true
    // Keyframed legacy colour (brightness / contrast / saturation): only the compositor evaluates
    // clip keyframes over time (GpuCompositionRenderer folds them into the base adjustments at
    // render time). The player path resolves its look from STATIC adjustments only, so a clip
    // whose colour animates through keyframes previewed frozen while the export animated - the
    // same preview/export parity break the look term above guards. Main-track clips only: the
    // compositor applies colour keyframes in its main base pass.
    if (timeline.videoClips.any { hasColourKeyframes(it) }) return true
    // Tracked blur / mosaic regions are compositor-only.
    if (timeline.effectClips.isNotEmpty()) return true
    // Mask & Blend are compositor-only features: the shape mask is a fragment-shader uniform
    // block (GpuMaskUniforms -> uMask*) and blending is a GL blend-func (NativeBlendMode), and
    // neither exists in the Media3 player graph. Without these terms the Mask & Blend panel
    // wrote the values into the timeline (and the export rendered them) while the live preview
    // silently stayed on the player path and showed no change at all - the reported
    // "Mask & Blend tools do nothing" bug. A reset (shape None / blend Normal) releases the
    // compositor again, the same rule the looks term above follows.
    if (clips.any { GpuMaskUniforms.isEnabled(it.mask) }) return true
    if (clips.any { !it.blendMode.equals(BLEND_NORMAL, ignoreCase = true) }) return true
    return false
  }

  private const val BLEND_NORMAL = "Normal"

  private fun faceReshapeActive(clip: VideoClip): Boolean {
    val json = clip.faceReshape ?: return false
    return runCatching { DeformationCodec.decode(json).isFaceDeformActive() }.getOrDefault(false)
  }

  /** True when the clip carries legacy colour keyframes that actually change the picture. */
  private fun hasColourKeyframes(clip: VideoClip): Boolean =
    clip.keyframes.any { it.brightness != 0f || it.contrast != 1f || it.saturation != 1f }

  /**
   * True when any clip in the timeline has retouch the compositor must render.
   * Public so PreviewCompositionPolicy.explain() can name retouch as the actual gate.
   */
  fun retouchActiveIn(timeline: Timeline): Boolean =
    (timeline.videoClips + timeline.overlayClips).any { retouchActive(it) }

  /** True when the clip's retouch JSON contains values the retouch stage would render. */
  private fun retouchActive(clip: VideoClip): Boolean {
    val json = clip.retouchJson ?: return false
    return runCatching {
      val state = com.example.engine.retouch.state.RetouchStateCodec.decode(json)
      state.enabled && !state.isIdentity()
    }.getOrDefault(false)
  }

  private fun bodyReshapeActive(clip: VideoClip): Boolean {
    val json = clip.bodyReshape ?: return false
    return runCatching { BodyReshapeCodec.decode(json).isActive() }.getOrDefault(false)
  }

  /** True when the grade changes the picture without its LUT (LUT-only grades stay on the player path). */
  private fun hasNonLutGrade(clip: VideoClip): Boolean {
    val json = clip.colorGradeJson ?: return false
    if (json.isBlank()) return false
    val state = runCatching { ColorEngineHost.decodeOrDefault(json) }.getOrDefault(ColorState())
    return !state.copy(lut = null).isIdentity()
  }

  /**
   * True when a filter / colour look is explicitly set anywhere the preview must draw it: a
   * main-track clip, the project-level fallback look ([Timeline.filter] / [Timeline.adjustments],
   * written by the Filters tools when no clip is targeted and consumed by
   * `CompositionLookResolver.timelineFallback`), or an overlay clip.
   *
   * Disabled / zero-intensity / reset-to-default looks never count - a reset must release the
   * compositor again (same rule the overlay term has always used).
   */
  fun hasActiveLook(timeline: Timeline): Boolean =
    timeline.videoClips.any { hasClipLocalLook(it) } ||
      PreviewLookPolicy.hasAnyLook(timeline.adjustments, timeline.filter) ||
      timeline.overlayClips.any { hasClipLocalLook(it) }

  /** Explicit, non-identity look written on the clip itself (not inherited from the project default). */
  private fun hasClipLocalLook(clip: VideoClip): Boolean {
    val adj = clip.adjustments
    val flt = clip.filter
    if (adj == null && flt == null) return false
    // Same "is anything actually set" rule the Filters tools use, so a clip that carries the
    // defaults written back by a reset (type NONE, identity adjustments) stays on the player path.
    return PreviewLookPolicy.hasAnyLook(adj ?: VideoAdjustments(), flt ?: FilterSettings())
  }
}
