package com.example.engine.crop

import com.example.domain.model.CropSettings
import com.example.domain.model.VideoClip
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.ConcurrentHashMap

/**
 * Live crop drafts — the single store the Crop panel and the preview frame overlay both write
 * while a gesture is in flight, and the GPU compositor reads per frame.
 *
 * Mirrors the established draft-registry pattern (BodyEffectsDraftRegistry / retouch drafts):
 * drafts are PREVIEW-ONLY state keyed by clip id. They never touch the timeline, so undo/redo
 * history stays at one entry per committed gesture (the panel/overlay commit through
 * `TimelineEngine.applyCropToTargetClip` on every gesture end), and a project save can never
 * capture a half-finished drag.
 *
 * [version] is a monotonic counter Compose observes (collectAsState) so stateless readers —
 * the plain preview layer in EditorScreen, the overlay — recompose the moment any draft moves.
 */
object CropDraftRegistry {

  private val drafts = ConcurrentHashMap<String, CropSettings>()

  private val _version = MutableStateFlow(0)

  /** Monotonic draft-generation counter; changes every time any draft is published/cleared. */
  val version: StateFlow<Int> = _version

  /** Publishes (or clears, with null) the live draft for [clipId]. */
  fun publish(clipId: String, crop: CropSettings?) {
    if (crop == null) drafts.remove(clipId) else drafts[clipId] = crop
    _version.value = _version.value + 1
  }

  /** Drops the draft for [clipId] (panel closed / clip changed); bumps [version] if one existed. */
  fun clear(clipId: String) {
    if (drafts.remove(clipId) != null) {
      _version.value = _version.value + 1
    }
  }

  /** Drops every draft (editor exit). */
  fun clearAll() {
    if (drafts.isNotEmpty()) {
      drafts.clear()
      _version.value = _version.value + 1
    }
  }

  /** The live draft for [clipId], or null when no gesture is in flight. */
  fun draftFor(clipId: String): CropSettings? = drafts[clipId]
}

/**
 * The ONE crop-resolution rule for every renderer and preview path (GPU compositor, canvas
 * fallback, plain Compose preview, and therefore the export, which shares the compositor):
 *
 * 1. A live draft wins — it is what the user is actively framing.
 * 2. Otherwise the committed [VideoClip.crop] applies, normalized.
 * 3. A committed FULL-FRAME crop renders as no crop (identical pixels, no wasted maths).
 *
 * Reading this single function is what makes the editor preview and the exported file show the
 * exact same window for the exact same clip state.
 */
fun resolvedCropOf(clip: VideoClip?): CropSettings? {
  if (clip == null) return null
  CropDraftRegistry.draftFor(clip.id)?.let { return it.normalized() }
  val committed = clip.crop ?: return null
  return committed.normalized().takeIf { !it.isFullFrame }
}
