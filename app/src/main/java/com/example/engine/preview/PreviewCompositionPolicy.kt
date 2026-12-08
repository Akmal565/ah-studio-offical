package com.example.engine.preview

import com.example.domain.model.Timeline
import com.example.engine.composition.ChromaKeyResolver

/**
 * Decides whether the live preview has to run the GPU compositor instead of the plain player path.
 *
 * Chroma key and background removal are per-pixel effects of the compositor's shader, which is also the
 * renderer the export uses. Keeping the decision in this pure object means the "same result in preview and
 * export" rule is one testable function instead of a condition buried in the playback engine.
 *
 * Pure Kotlin (domain models only) so the JVM test harness can execute it.
 */
object PreviewCompositionPolicy {

  /**
   * True when some layer of [timeline] cannot be drawn by the plain player path: a per-pixel key or
   * segmentation mask (chroma key / background removal), or any effect the light player graph must
   * not be trusted with - face / body reshape, AR overlays, colour-engine grades beyond a LUT,
   * clip-local looks on overlay clips, tracked effect clips (see [PreviewCoveragePolicy]).
   * Such a project must not silently fall back to the player path: an effect could be missing from
   * the preview while it is present in the export.
   */
  fun requiresCompositor(timeline: Timeline, cropDraftActive: Boolean = false): Boolean =
    timeline.visualLayerOrder.isNotEmpty() || timeline.shapeClips.isNotEmpty() || cropDraftActive ||
      timeline.visibleMediaClips().any { clip -> clip.crop?.normalized()?.isFullFrame == false } ||
      ChromaKeyResolver.requiresComposition(timeline) || PreviewCoveragePolicy.requiresComposition(timeline)

  /**
   * @param alwaysOn the user turned the GPU preview on in Settings (kept as an explicit override).
   * @param compositorFailed a previous attempt failed on this device; stay on the player path.
   * @param trimPreviewActive the trimming tool owns the player with its own preview item.
   * @param sourcesPlayable every layer can be decoded by our own decoder.
   */
  fun shouldActivate(
    alwaysOn: Boolean,
    compositorFailed: Boolean,
    trimPreviewActive: Boolean,
    sourcesPlayable: Boolean,
    requiresPixelEffects: Boolean
  ): Boolean = (alwaysOn || requiresPixelEffects) && !compositorFailed && !trimPreviewActive && sourcesPlayable

  /**
   * Short line for diagnostics / the settings screen: why the compositor is on, or why it is not.
   * Never a status placeholder - it names the actual gate that decided.
   */
  fun explain(
    timeline: Timeline,
    alwaysOn: Boolean,
    compositorFailed: Boolean,
    trimPreviewActive: Boolean,
    sourcesPlayable: Boolean,
    cropDraftActive: Boolean = false
  ): String {
    // Name the actual gate: chroma key / background removal, the look gate (filter / colour
    // adjustments), or the wider coverage rule (reshape, AR, non-LUT grades, tracked clips).
    val chromaKeyed = ChromaKeyResolver.requiresComposition(timeline)
    val covered = PreviewCoveragePolicy.requiresComposition(timeline)
    val lookGated = PreviewCoveragePolicy.hasActiveLook(timeline)
    // Master Retouch (skin presets, sculpt, eyes/lips/makeup/hair/lighting) is compositor-only.
    // Omitting it here made the preview path un-diagnosable: a user seeing "player path" could
    // not tell whether retouch was silently bypassed.
    val retouched = PreviewCoveragePolicy.retouchActiveIn(timeline)
    val arranged = timeline.visualLayerOrder.isNotEmpty() || timeline.shapeClips.isNotEmpty()
    val cropRequired = cropDraftActive || timeline.visibleMediaClips().any { clip ->
      clip.crop?.normalized()?.isFullFrame == false
    }
    val required = arranged || chromaKeyed || covered || cropRequired
    val effectGate = if (arranged) "visual layer arrangement"
    else if (cropRequired) "per-clip crop"
    else if (timeline.videoClips.any { !it.stabilize.isNullOrBlank() }) "video stabilization"
    else if (retouched && !chromaKeyed && !lookGated)
      "Master Retouch (skin / sculpt / eyes-lips / makeup / hair / lighting)"
    else if (chromaKeyed && covered && !lookGated)
      "chroma key and an effect the player path cannot draw (reshape, AR, retouch, colour grade, tracked clips)"
    else if (chromaKeyed) "chroma key"
    else if (lookGated) "a filter / colour look the player path cannot be trusted to draw"
    else "an effect the player path cannot draw (reshape, AR, retouch, colour grade, tracked clips)"
    return when {
      compositorFailed -> "GPU preview unavailable after a failure; using the player path"
      trimPreviewActive -> "Trimming preview owns the player"
      !sourcesPlayable -> "A layer cannot be decoded by the compositor"
      required && alwaysOn -> "GPU preview on ($effectGate, always-on setting)"
      required -> "GPU preview on ($effectGate)"
      alwaysOn -> "GPU preview on (always-on setting)"
      else -> "Player path (no effect that requires the compositor in this project)"
    }
  }
}
