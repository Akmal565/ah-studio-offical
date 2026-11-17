package com.example.engine.retouch

import android.util.Log
import com.example.domain.model.VideoClip
import com.example.engine.retouch.mesh.RetouchFaceSource
import com.example.engine.retouch.state.RetouchState
import com.example.engine.retouch.state.RetouchStateCodec

/**
 * App-wide mirror of the per-clip [RetouchState] render state.
 *
 * The timeline (`VideoClip.retouchJson`) is the source of truth: it is what gets saved, undone,
 * redone and exported. [syncFromTimeline] mirrors it into this registry, so undo, redo, project
 * load, split and duplicate all update the render state without extra code (same contract as
 * ColorEngineHost). The GPU stages read this registry for BOTH preview and export, which is what
 * makes preview and export identical by construction.
 *
 * GL resources are NOT shared: each GL context owns its own RetouchStage/RetouchRenderEngine.
 */
object RetouchEngineHost {
  private const val TAG = "RetouchEngineHost"

  @Volatile private var states: Map<String, RetouchState> = emptyMap()
  private val syncedJson = HashMap<String, String>()
  private val bypassed = HashSet<String>()
  private val splitClips = HashSet<String>()
  private val splitPositions = HashMap<String, Float>()
  private val resolvedSplitXs = HashMap<String, Float>()

  /** Process-wide face-mesh source for retouch (set by the ViewModel when retouch is active). */
  @Volatile var meshSource: RetouchFaceSource? = null

  /** Notified when any clip's retouch state changed (UI refresh, cache invalidation). */
  @Volatile var onStateChanged: ((clipId: String) -> Unit)? = null

  fun decodeOrDefault(json: String?): RetouchState =
    if (json.isNullOrBlank()) RetouchState() else RetouchStateCodec.decode(json)

  fun encode(state: RetouchState): String? = RetouchStateCodec.encode(state)

  /** Pushes a state into the render mirror immediately (live slider feedback). */
  fun applyToEngine(clipId: String, state: RetouchState) {
    states = if (state.isIdentity()) states - clipId else states + (clipId to state)
    onStateChanged?.invoke(clipId)
  }

  /** Mirrors timeline retouch JSON into the engine. Call whenever the timeline changes. */
  fun syncFromTimeline(clips: List<VideoClip>) {
    synchronized(this) {
      val present = HashSet<String>(clips.size)
      for (clip in clips) {
        present.add(clip.id)
        val json = clip.retouchJson
        if (json == null) {
          if (syncedJson.remove(clip.id) != null) {
            states = states - clip.id
            onStateChanged?.invoke(clip.id)
          }
        } else if (syncedJson[clip.id] != json) {
          syncedJson[clip.id] = json
          applyToEngine(clip.id, decodeOrDefault(json))
        }
      }
      // Clips that disappeared (deleted, undone away) must stop retouching.
      val gone = syncedJson.keys.filter { it !in present }
      if (gone.isNotEmpty()) {
        gone.forEach { syncedJson.remove(it) }
        states = states - gone.toSet()
        gone.forEach { onStateChanged?.invoke(it) }
      }
    }
  }

  fun stateOf(clipId: String?): RetouchState? = clipId?.let { states[it] }

  /** Fast active check (no decode) used by the render loop and the coverage policy. */
  fun isActive(clipId: String?): Boolean = clipId != null && states.containsKey(clipId)

  fun activeClipIds(): Set<String> = states.keys

  fun fingerprintFor(clipId: String): Long =
    stateOf(clipId)?.let { RetouchStateCodec.fingerprint(it) } ?: 0L

  /** Before/After compare: render-only bypass, never touches stored state. Cleared on panel close. */
  fun setBypass(clipId: String, on: Boolean) {
    synchronized(this) { if (on) bypassed.add(clipId) else bypassed.remove(clipId) }
  }

  fun isBypassed(clipId: String): Boolean = synchronized(this) { bypassed.contains(clipId) }

  /** Preview-only Before & After split-face compare: left half original, right half enhanced. */
  fun setSplitPreview(clipId: String, on: Boolean) {
    synchronized(this) {
      if (on) splitClips.add(clipId)
      else {
        splitClips.remove(clipId)
        resolvedSplitXs.remove(clipId)
      }
    }
    onStateChanged?.invoke(clipId)
  }

  fun isSplitPreview(clipId: String): Boolean = synchronized(this) { splitClips.contains(clipId) }

  /** Optional user-dragged split X (0..1 in preview frame); null = auto-align to face center. */
  fun setSplitPosition(clipId: String, fraction: Float?) {
    synchronized(this) {
      if (fraction == null) splitPositions.remove(clipId)
      else splitPositions[clipId] = fraction.coerceIn(0.05f, 0.95f)
    }
    onStateChanged?.invoke(clipId)
  }

  fun splitPosition(clipId: String): Float? = synchronized(this) { splitPositions[clipId] }

  fun noteResolvedSplitX(clipId: String, splitUvX: Float?) {
    synchronized(this) {
      if (splitUvX == null) resolvedSplitXs.remove(clipId)
      else resolvedSplitXs[clipId] = splitUvX.coerceIn(0.05f, 0.95f)
    }
  }

  fun resolvedSplitX(clipId: String): Float? = synchronized(this) { resolvedSplitXs[clipId] }

  fun clearAllBypass() = synchronized(this) {
    bypassed.clear()
    splitClips.clear()
    splitPositions.clear()
    resolvedSplitXs.clear()
  }

  /** Test/diagnostic hook: full reset of the mirror. */
  fun resetForTest() {
    synchronized(this) {
      states = emptyMap()
      syncedJson.clear()
      bypassed.clear()
      splitClips.clear()
      splitPositions.clear()
      resolvedSplitXs.clear()
      meshSource = null
    }
  }

}
