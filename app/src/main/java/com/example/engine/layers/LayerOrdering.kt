package com.example.engine.layers

import com.example.domain.model.AudioClip
import com.example.domain.model.EffectClip
import com.example.domain.model.ShapeClip
import com.example.domain.model.StickerClip
import com.example.domain.model.TextClip
import com.example.domain.model.Timeline
import com.example.domain.model.TrackType
import com.example.domain.model.VideoClip
import com.example.engine.timeline.trackElementFor
import com.example.engine.timeline.TimelineTrackLocks

/** Real project rows; ordering is resolved by [LayerOrdering], shared with the compositor. */
sealed class ProjectLayer {
  abstract val id: String
  abstract val name: String
  abstract val trackType: TrackType
  abstract val visible: Boolean
  abstract val locked: Boolean
  /** Timeline lane. Visual arrangement never changes it. */
  abstract val lane: Int

  data class VideoLayer(val clip: VideoClip) : ProjectLayer() {
    override val id: String = clip.id
    override val name: String = clip.name.ifBlank { "Main Video" }
    override val trackType: TrackType = TrackType.MAIN_VIDEO
    override val visible: Boolean = !clip.isHidden
    override val locked: Boolean = clip.isLocked
    override val lane: Int = clip.trackIndex
  }

  data class OverlayLayer(val clip: VideoClip) : ProjectLayer() {
    override val id: String = clip.id
    override val name: String = clip.name.ifBlank { "Video Overlay" }
    override val trackType: TrackType = TrackType.OVERLAY
    override val visible: Boolean = !clip.isHidden
    override val locked: Boolean = clip.isLocked
    override val lane: Int = clip.trackIndex
  }

  data class TextLayer(val clip: TextClip) : ProjectLayer() {
    override val id: String = clip.id
    override val name: String = clip.text.lineSequence().firstOrNull { it.isNotBlank() }?.trim()
      ?.take(48) ?: "Text"
    override val trackType: TrackType = TrackType.TEXT
    override val visible: Boolean = !clip.isHidden
    override val locked: Boolean = clip.isLocked
    override val lane: Int = clip.trackIndex
  }

  data class StickerLayer(val clip: StickerClip) : ProjectLayer() {
    override val id: String = clip.id
    override val name: String = clip.badgeType?.displayName ?: "Sticker"
    override val trackType: TrackType = TrackType.STICKER
    override val visible: Boolean = !clip.isHidden
    override val locked: Boolean = clip.isLocked
    override val lane: Int = clip.trackIndex
  }

  data class ShapeLayer(val clip: ShapeClip) : ProjectLayer() {
    override val id: String = clip.id
    override val name: String = clip.shapeType.displayName
    override val trackType: TrackType = TrackType.SHAPE
    override val visible: Boolean = !clip.isHidden
    override val locked: Boolean = clip.isLocked
    override val lane: Int = clip.trackIndex
  }

  data class EffectLayer(val clip: EffectClip) : ProjectLayer() {
    override val id: String = clip.id
    override val name: String = clip.customName.ifEmpty { clip.effectType.displayName }
    override val trackType: TrackType = TrackType.EFFECT
    override val visible: Boolean = !clip.isHidden
    override val locked: Boolean = clip.isLocked
    override val lane: Int = clip.trackIndex
  }

  data class AudioLayer(val clip: AudioClip) : ProjectLayer() {
    override val id: String = clip.id
    override val name: String = clip.uri.substringAfterLast('/').ifBlank { "Audio" }
    override val trackType: TrackType = TrackType.AUDIO
    override val visible: Boolean = !clip.isHidden
    override val locked: Boolean = clip.isLocked
    override val lane: Int = clip.trackIndex
  }
}

object LayerOrdering {
  /** Legacy painter order, used only when migrating projects without an explicit visual order. */
  private fun legacyVisuals(t: Timeline): List<ProjectLayer> = buildList {
    addAll(t.videoClips.map { ProjectLayer.VideoLayer(it) })
    addAll(t.overlayClips.sortedWith(compareBy({ it.trackIndex }, { it.timelineStartMs }))
      .map { ProjectLayer.OverlayLayer(it) })
    addAll(t.effectClips.sortedBy { it.timelineStartMs }.map { ProjectLayer.EffectLayer(it) })
    addAll(t.shapeClips.sortedBy { it.trackIndex }.map { ProjectLayer.ShapeLayer(it) })
    addAll(t.stickerClips.map { ProjectLayer.StickerLayer(it) })
    addAll(t.textClips.sortedWith(compareBy({ it.trackIndex }, { it.timelineStartMs }))
      .map { ProjectLayer.TextLayer(it) })
  }

  /** Back to front; filters deleted IDs, de-duplicates and includes newly inserted clips. */
  fun visualLayers(timeline: Timeline): List<ProjectLayer> {
    val legacy = legacyVisuals(timeline)
    val byId = legacy.associateBy { it.id }
    val ids = (timeline.visualLayerOrder + legacy.map { it.id }).distinct()
    return ids.mapNotNull { byId[it] }
  }

  fun visualIds(timeline: Timeline): List<String> = visualLayers(timeline).map { it.id }

  /** Panel top = drawn last. Audio is listed, but never participates in visual arrangement. */
  fun buildLayers(timeline: Timeline): List<ProjectLayer> =
    visualLayers(timeline).reversed() + timeline.audioClips.map { ProjectLayer.AudioLayer(it) }

  fun isEmpty(timeline: Timeline): Boolean = buildLayers(timeline).isEmpty()

  fun isReorderable(timeline: Timeline, id: String): Boolean =
    visualLayers(timeline).any {
      it.id == id && !it.locked && !TimelineTrackLocks.isLocked(timeline, it.trackType, it.lane)
    }

  /** The only reorder transformation. Never rewrites clips, lanes, transitions, or audio data. */
  fun move(timeline: Timeline, id: String, targetPosition: Int): Timeline {
    if (!isReorderable(timeline, id)) return timeline
    val ids = visualIds(timeline)
    val from = ids.indexOf(id)
    val to = targetPosition.coerceIn(0, ids.lastIndex)
    if (from == to) return timeline
    return timeline.copy(visualLayerOrder = ids.toMutableList().apply { add(to, removeAt(from)) })
  }

  /** True only for stacking or visibility edits (including undo/redo).
   * Never take the no-seek path for a simultaneous trim, relink, mix or source-list change.
   */
  fun isPresentationOnlyEdit(before: Timeline, after: Timeline): Boolean {
    if (before == after || before.copy(
        visualLayerOrder = after.visualLayerOrder, videoClips = after.videoClips,
        overlayClips = after.overlayClips, textClips = after.textClips, stickerClips = after.stickerClips,
        shapeClips = after.shapeClips, effectClips = after.effectClips, audioClips = after.audioClips,
        tracks = after.tracks, trackSettings = after.trackSettings
      ) != after) return false

    fun <T> sameContent(old: List<T>, new: List<T>, exceptVisibility: (T, T) -> Boolean): Boolean =
      old === new || (old.size == new.size && old.indices.all { i ->
        old[i] === new[i] || exceptVisibility(old[i], new[i])
      })
    if (before.trackSettings !== after.trackSettings && (before.trackSettings.keys != after.trackSettings.keys ||
        !before.trackSettings.all { (type, a) -> after.trackSettings.getValue(type).let { b -> a.copy(isHidden = b.isHidden) == b } }
      )) return false
    // setTrackVisible can materialize implicit tracks. A layout change, lock, mute, solo, etc.
    // is NOT just a visibility change, even when it arrives in the same emission as a reorder.
    if (before.tracks !== after.tracks && !sameContent(before.getEffectiveTracks(), after.getEffectiveTracks()) {
        a, b -> a.copy(isVisible = b.isVisible) == b
      }) return false
    fun sameMedia(a: VideoClip, b: VideoClip) = a.copy(isHidden = b.isHidden) == b
    return sameContent(before.videoClips, after.videoClips, ::sameMedia) &&
      sameContent(before.overlayClips, after.overlayClips, ::sameMedia) &&
      sameContent(before.audioClips, after.audioClips) { a, b -> a.copy(isHidden = b.isHidden) == b } &&
      sameContent(before.textClips, after.textClips) { a, b -> a.copy(isHidden = b.isHidden) == b } &&
      sameContent(before.stickerClips, after.stickerClips) { a, b -> a.copy(isHidden = b.isHidden) == b } &&
      sameContent(before.shapeClips, after.shapeClips) { a, b -> a.copy(isHidden = b.isHidden) == b } &&
      sameContent(before.effectClips, after.effectClips) { a, b -> a.copy(isHidden = b.isHidden) == b }
  }

  /** Null for an empty or normally drawable project. Only an explicitly hidden stack may export
   * canvas-only frames without treating missing picture layers as a renderer failure.
   */
  fun hiddenStackCanvas(timeline: Timeline): Long? {
    val layers = visualLayers(timeline)
    return timeline.canvasBackgroundColor.takeIf {
      layers.isNotEmpty() && layers.none { it.visible && timeline.trackSettings[it.trackType]?.isHidden != true }
    }
  }

  /** Legacy callers may still query lanes, but no longer own an independent ordering model. */
  fun lanesInBand(layers: List<ProjectLayer>, band: TrackType): List<ProjectLayer> =
    layers.filter { it.trackType == band }
}

/**
 * Maps a layer row id back to the engine's selection type, so tapping a row in the panel selects
 * exactly what tapping the same clip on the timeline selects. Kept next to [LayerOrdering] because
 * both answer the same question: "what IS this row, in project terms?".
 */
object LayerSelection {
  fun elementFor(timeline: Timeline, clipId: String): com.example.engine.SelectedTrackElement? =
    timeline.trackElementFor(clipId).takeUnless { it == com.example.engine.SelectedTrackElement.None }
}
