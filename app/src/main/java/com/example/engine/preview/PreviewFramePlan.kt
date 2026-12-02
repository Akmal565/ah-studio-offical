package com.example.engine.preview

import com.example.domain.model.Timeline
import com.example.domain.model.VideoClip
import com.example.engine.composition.ComposedFrame
import com.example.engine.composition.CompositionRenderGraph
import com.example.engine.timeline.TimelineClipVisibility
import java.util.concurrent.atomic.AtomicLong

/**
 * What the preview compositor has to fetch to draw one [ComposedFrame]: one decode per video
 * layer at its exact source time, and one texture per still image.
 */
data class PreviewFramePlan(
  val frame: ComposedFrame,
  val decodes: List<DecodeRequest>,
  val imageUris: List<String>
) {
  enum class Role { MAIN, TRANSITION_BEFORE, TRANSITION_AFTER, OVERLAY }

  data class DecodeRequest(val clip: VideoClip, val sourceUs: Long, val role: Role)

  /** Decoder priority order: main picture first, then transition sources, then overlays. */
  val decodeClipIds: List<String> get() = decodes.map { it.clip.id }.distinct()

  /** Keep the clock picture/transition first. When codecs are scarce, give the remaining
   * slots to PIPs from the front of the evaluated stack, not the first rows in a source list. */
  fun decoderPriority(available: Int): List<String> {
    if (decodes.size <= available) return decodeClipIds
    val (overlays, primary) = decodes.partition { it.role == Role.OVERLAY }
    return (primary + overlays.sortedByDescending { frame.visualZ(it.clip.id) }).map { it.clip.id }.distinct()
  }

  companion object {

    private val SYNTHETIC_SCHEMES = listOf("stock://", "sample://", "demo://", "internal://", "template://")

    fun isSynthetic(uri: String): Boolean = uri.isBlank() || SYNTHETIC_SCHEMES.any { uri.startsWith(it) }

    private fun needsDecoder(clip: VideoClip) = clip.isVideo && !isSynthetic(clip.uri)

    private fun CompositionRenderGraph.LayerRole.toPreview(): Role = when (this) {
      CompositionRenderGraph.LayerRole.MAIN -> Role.MAIN
      CompositionRenderGraph.LayerRole.TRANSITION_BEFORE -> Role.TRANSITION_BEFORE
      CompositionRenderGraph.LayerRole.TRANSITION_AFTER -> Role.TRANSITION_AFTER
      CompositionRenderGraph.LayerRole.OVERLAY -> Role.OVERLAY
    }

    /**
     * Decode and image requests for [frame]. Source times come from [CompositionRenderGraph.layersOf],
     * the same list export samples. The side of a transition that is the main clip is not requested
     * again. All visual layers remain in [PreviewFramePlan.frame], just as in export.
     */
    fun of(frame: ComposedFrame): PreviewFramePlan {
      val decodes = mutableListOf<DecodeRequest>()
      val images = LinkedHashSet<String>()
      for (layer in CompositionRenderGraph.layersOf(frame)) {
        if (layer.role != CompositionRenderGraph.LayerRole.MAIN && layer.clip.id == frame.activeClip?.id) continue
        if (needsDecoder(layer.clip)) {
          decodes.add(DecodeRequest(layer.clip, layer.sourceUs, layer.role.toPreview()))
        } else if (!layer.clip.isVideo && !isSynthetic(layer.clip.uri)) {
          images.add(layer.clip.uri)
        }
      }
      return PreviewFramePlan(frame, decodes, images.toList())
    }

    /**
     * The compositor can only draw real media. Projects with placeholder clips (stock / sample
     * previews that the Compose path paints procedurally) stay on the legacy preview.
     *
     * Two rules, matched to what the compositor actually decodes:
     *  - Any non-hidden synthetic clip keeps the whole project off the compositor (GL has no way to draw it).
     *  - Playability is required only for the sources the CURRENT frame decodes (main clip under
     *    the playhead, its transition neighbours, overlays covering the playhead). A broken clip
     *    anywhere else must not blind the whole editor - that static whole-timeline probe used to
     *    latch the compositor off for projects where playback worked fine (missing proxy file,
     *    revoked content grant, exotic scheme), and every registry effect then stayed invisible
     *    forever while the player kept playing. Off-screen failures surface per frame at runtime
     *    through the compositor's `onMainLayerUndecodable` -> player fallback instead.
     *
     * The check is per clip, and the CALLER resolves the uri exactly the way the compositor's own
     * decoders will (proxy / relink). Probing the raw project uri here used to answer "not playable"
     * for clips that playback plays fine through their proxy - which latched the GPU compositor off
     * and made every registry effect permanently invisible while the same clip previewed unfiltered.
     */
    fun canComposite(timeline: Timeline, playheadMs: Long, isPlayable: (VideoClip) -> Boolean): Boolean {
      if (timeline.videoClips.isEmpty() && timeline.overlayClips.isEmpty()) {
        return timeline.textClips.isNotEmpty() || timeline.stickerClips.isNotEmpty() ||
          timeline.shapeClips.isNotEmpty() || timeline.effectClips.isNotEmpty()
      }
      if (timeline.visibleMediaClips().any { isSynthetic(it.uri) }) return false
      return clipsVisibleAt(timeline, playheadMs).all { isPlayable(it) }
    }

    /**
     * The clips whose sources the compositor decodes for the frame at [playheadMs]: the main clip
     * under the playhead and every overlay covering it. Transition sides are intentionally NOT
     * probed - they are decoded only while a transition overlaps the playhead, and a broken
     * transition source surfaces per frame at runtime (player fallback), never as a permanent
     * whole-project veto.
     */
    fun clipsVisibleAt(timeline: Timeline, playheadMs: Long): List<VideoClip> =
      listOfNotNull(TimelineClipVisibility.mainAt(timeline, playheadMs)) +
        TimelineClipVisibility.overlaysAt(timeline, playheadMs)
  }
}

/**
 * One immutable timeline per draw. Updates may arrive from the editor while the GL thread is
 * blocked in a decoder. Check again at buffer submission; never cache a skipped or failed swap
 * as the presented frame. Only the GL thread calls [renderIfNeeded]; publishers never wait on EGL.
 */
class PreviewRenderGate {
  private class Scene(val timeline: Timeline)
  @Volatile private var requested = Scene(Timeline())
  private val repaint = AtomicLong()
  // Only the GL thread owns the following presentation state.
  private var handled: Scene? = null
  private var lastFrameIndex = Long.MIN_VALUE
  private var lastRepaint = Long.MIN_VALUE

  fun updateTimeline(next: Timeline) {
    requested = Scene(next) // Publish the snapshot and its identity in one write.
  }

  fun invalidate() { repaint.incrementAndGet() }

  /** [draw] returns false only when a pending source/retry will call [invalidate]. No partial
   * buffer is submitted and the held frame need not spin on the decoder while waiting. */
  fun renderIfNeeded(posMs: Long, fps: Int, draw: (Timeline) -> Boolean, swap: () -> Boolean): Boolean {
    val scene = requested
    val pulse = repaint.get()
    val frameIndex = com.example.engine.timeline.TimelineFrameMath.timeToFrame(posMs, fps)
    if (scene === handled && frameIndex == lastFrameIndex && pulse == lastRepaint) return false
    val ready = draw(scene.timeline)
    // Submission boundary. Do not hold an editor lock across a potentially blocking BufferQueue
    // swap. A buffer already submitted belongs to the surface; later edits apply to the next one.
    if (scene !== requested || (ready && !swap())) return false
    handled = scene
    lastFrameIndex = frameIndex
    lastRepaint = pulse // A same-scene image/mask arrival during draw still earns a trailing repaint.
    return ready // Only a submitted buffer counts as a presentation.
  }
}
