package com.example.ui.components.effects

import android.content.Context
import android.graphics.Bitmap
import com.example.domain.model.VideoClip
import com.example.engine.effects.master.EffectLayerTarget
import com.example.engine.effects.master.MasterEffectDefinition
import com.example.engine.effects.thumbnails.EffectThumbnailPipeline
import com.example.engine.media.VideoThumbnailManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * UI glue between the Effects gallery and [EffectThumbnailPipeline].
 *
 * Every preset card shows a REAL rendered preview of the effect on a representative video frame.
 * The controller owns the per-panel state machine:
 *
 *  - the representative source frame is resolved ONCE per (clip, window) — every card renders the
 *    SAME video picture with a different effect applied, CapCut-style;
 *  - requests are deduplicated (one render per preset + source, ever, until the source changes);
 *  - results are tagged with the [EffectThumbUi.sourceKey] they were rendered for, so a recycled
 *    card can NEVER display another preset's (or an older frame's) thumbnail — the exact
 *    "wrong effect on the wrong card" failure the spec forbids;
 *  - a preset whose render produced nothing visible stays on [EffectThumbUi.Failed] for the
 *    session (honest icon fallback, no retry spam) and re-requests automatically when the source
 *    frame changes.
 *
 * Rendering itself never touches the UI thread or the playback engines (the pipeline owns a
 * dedicated background worker); scrolling stays smooth, and cards pop in as their previews land.
 */
object EffectThumbnailController {

  sealed interface EffectThumbUi {
    /** The source frame this state belongs to — the recycling guard. */
    val sourceKey: String

    /** Render queued or in progress; the card shows its loading fallback (reference image / icon). */
    data class Pending(override val sourceKey: String) : EffectThumbUi

    /** A rendered preview is available. [animated] entries loop [frames] at [fps]. */
    data class Ready(
      override val sourceKey: String,
      val animated: Boolean,
      val fps: Int,
      val frames: List<java.io.File>,
      val width: Int,
      val height: Int,
    ) : EffectThumbUi

    /** Nothing visibly rendered for this preset+frame; the card keeps its icon (honest fallback). */
    data class Failed(override val sourceKey: String) : EffectThumbUi
  }

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  private val _thumbs = MutableStateFlow<Map<String, EffectThumbUi>>(emptyMap())
  val thumbs: StateFlow<Map<String, EffectThumbUi>> = _thumbs.asStateFlow()

  private val inFlight = ConcurrentHashMap.newKeySet<String>()

  /** Guards request ordering as well as the state map; completion callbacks run off the UI thread. */
  private val requestLock = Any()
  private var requestSequence = 0L
  /** Preset id -> (source key, request token). Older completions must not publish over a newer layer. */
  private val latestRequests = mutableMapOf<String, Pair<String, Long>>()

  /** Resolved representative source frame for the current panel target (key -> frame). */
  @Volatile private var sourceCache: Pair<String, EffectThumbnailPipeline.SourceFrame>? = null

  fun currentSource(): EffectThumbnailPipeline.SourceFrame? = sourceCache?.second

  /** Stable source identity shared by the panel's stale-thumbnail guard and the resolver. */
  fun sourceKeyFor(clip: VideoClip?): String =
    clip?.let {
      "media:${it.id}:${it.timelineStartMs}:${it.sourceStartMs}:${it.durationMs}:" +
        "${it.isVideo}:${it.rotationDegrees}:${it.uri}"
    } ?: "no_clip"

  /**
   * Layer-aware identity for the panel. Raster layers have no media URI, so their model content
   * and timeline window are part of the key; an edited shape/sticker must not reuse an old card.
   */
  fun layerSourceKeyFor(target: EffectLayerTarget?): String = when {
    target == null -> "no_clip"
    target.videoClip != null -> sourceKeyFor(target.videoClip)
    else -> {
      val content = target.shapeClip?.hashCode() ?: target.stickerClip?.hashCode() ?: 0
      "layer:${target.kind}:${target.id}:${target.timelineStartMs}:${target.durationMs}:$content"
    }
  }

  /**
   * Resolves the representative frame ONCE per (clip, window): the target clip's first frame at
   * the effect window start (extracted through the existing [VideoThumbnailManager] cache), or a
   * null bitmap when no frame is available. The pipeline then uses its honest Failed fallback;
   * it never substitutes a different layer's picture.
   */
  suspend fun resolveSource(context: Context, clip: VideoClip?): EffectThumbnailPipeline.SourceFrame {
    val key = sourceKeyFor(clip)
    sourceCache?.let { if (it.first == key) return it.second }
    val bitmap: Bitmap? = clip?.let { c ->
      runCatching {
        VideoThumbnailManager.getThumbnail(
          context, c.uri, c.sourceStartMs,
          EffectThumbnailPipeline.TILE_W, EffectThumbnailPipeline.TILE_H,
          c.isVideo, c.rotationDegrees,
        )
      }.getOrNull()
    }
    val frame = EffectThumbnailPipeline.SourceFrame(key, bitmap)
    sourceCache = key to frame
    return frame
  }

  /**
   * Resolves a panel target without ever substituting a main-video or bundled-person picture for
   * a shape/sticker. Media uses the real frame path above. A raster layer currently has no honest
   * thumbnail source in [EffectThumbnailPipeline], so it returns a null bitmap and the controller
   * records the normal Failed fallback instead of displaying a fabricated preview.
   */
  suspend fun resolveLayerSource(
    context: Context,
    target: EffectLayerTarget?,
  ): EffectThumbnailPipeline.SourceFrame {
    target?.videoClip?.let { return resolveSource(context, it) }
    val key = layerSourceKeyFor(target)
    sourceCache?.let { if (it.first == key) return it.second }
    val frame = EffectThumbnailPipeline.SourceFrame(key, bitmap = null)
    sourceCache = key to frame
    return frame
  }

  /**
   * Requests the rendered thumbnail for [definition] on [source]. Cheap and idempotent: cached
   * results return from disk inside the worker, duplicates are deduped, and everything runs on
   * the pipeline's background thread.
   */
  fun request(context: Context, definition: MasterEffectDefinition, source: EffectThumbnailPipeline.SourceFrame) {
    if (definition.isRouteOnly) return
    val id = definition.id
    val request = synchronized(requestLock) {
      val existing = _thumbs.value[id]
      val isLatestSource = latestRequests[id]?.first == source.key
      when (existing) {
        is EffectThumbUi.Ready -> if (isLatestSource && existing.sourceKey == source.key) return
        is EffectThumbUi.Pending -> if (isLatestSource && existing.sourceKey == source.key) return
        is EffectThumbUi.Failed -> if (isLatestSource && existing.sourceKey == source.key) return
        null -> Unit
      }
      // A new token is required even when switching back to a source whose older request is
      // still running. Otherwise that old request could be mistaken for the new one and its
      // completion would be discarded, leaving a permanent Pending card.
      val token = ++requestSequence
      latestRequests[id] = source.key to token
      val inFlightKey = "$id:${source.key}:$token"
      inFlight.add(inFlightKey)
      // Atomic update: renders complete on a shared dispatcher, and a read-modify-write here can
      // lose a concurrently finishing entry (a card would stay Pending forever).
      _thumbs.update { it + (id to EffectThumbUi.Pending(source.key)) }
      token to inFlightKey
    }
    val (token, inFlightKey) = request
    scope.launch {
      fun publish(ui: EffectThumbUi) {
        synchronized(requestLock) {
          if (latestRequests[id]?.second == token) {
            _thumbs.update { it + (id to ui) }
          }
        }
      }
      try {
        val result = EffectThumbnailPipeline.renderThumbnail(context, definition, source)
        val ui = when {
          result == null -> EffectThumbUi.Failed(source.key)
          else -> EffectThumbUi.Ready(source.key, result.animated, result.fps, result.frameFiles, result.width, result.height)
        }
        publish(ui)
      } catch (t: Throwable) {
        android.util.Log.w("EffectThumbs", "Thumbnail request failed for $id: ${t.message}")
        publish(EffectThumbUi.Failed(source.key))
      } finally {
        inFlight.remove(inFlightKey)
      }
    }
  }

  /**
   * Drops the session state (source cache + pending/failed markers). Ready entries re-load from
   * disk. Test-facing API (EffectThumbnailControllerTest's @Before/@After isolation and its
   * reset-contract test): production has no caller — session state is deliberately never wiped
   * behind the user's back (thumbnails re-render through the cache-key/engine-version path).
   */
  fun resetSession() {
    synchronized(requestLock) {
      sourceCache = null
      latestRequests.clear()
      inFlight.clear()
      _thumbs.update { emptyMap() }
    }
  }
}
