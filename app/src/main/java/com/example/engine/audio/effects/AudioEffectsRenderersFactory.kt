package com.example.engine.audio.effects

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import com.ahstudio.audio.master.effects.AudioEffectParameters
import com.example.domain.model.AudioEffectsSettings
import java.util.concurrent.CopyOnWriteArrayList

/**
 * AUDIO EFFECTS — installs the tool's [AudioEffectsAudioProcessor] into a preview player, without
 * touching any other audio path.
 *
 * Media3 only admits audio processors through the sink, and the sink is built inside
 * `DefaultRenderersFactory.buildAudioSink(...)`. Overriding that single method is the smallest
 * possible hook: every other renderer (video, subtitles, decoder fallback, allowed video join time)
 * stays exactly as the app configured it.
 *
 * One factory instance belongs to one player and carries that player's processor, so the DSP state
 * of two simultaneously playing clips can never be shared. The audio-track players created in
 * `VideoPlaybackEngine.syncAudioTrackPlayers` are the ones that need it — those are the players that
 * render [com.example.domain.model.AudioClip] sources, i.e. exactly the clips the tool may affect.
 */
@OptIn(UnstableApi::class)
class AudioEffectsRenderersFactory(
  context: Context,
  private val processor: AudioEffectsAudioProcessor = AudioEffectsAudioProcessor(),
  private val role: AudioEffectsProcessorRegistry.SinkRole = AudioEffectsProcessorRegistry.SinkRole.AUDIO_TRACK
) : DefaultRenderersFactory(context) {

  init {
    // The sink is built lazily, but the editor may push a preset before the first `prepare()`.
    // Registering here means the very first rendered block already carries the right processing.
    // The role tells the registry which player this sink belongs to (main preview sinks are
    // re-bindable to the clip under the playhead; track/overlay sinks are bound at creation).
    AudioEffectsProcessorRegistry.register(processor, clipId = null, role = role)
  }

  override fun buildAudioSink(
    context: Context,
    enableFloatOutput: Boolean,
    enableAudioTrackPlaybackParams: Boolean
  ): AudioSink {
    return DefaultAudioSink.Builder(context)
      .setEnableFloatOutput(enableFloatOutput)
      .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
      .setAudioProcessors(arrayOf(processor))
      .build()
  }

  /** The live processor of this player; the editor pushes the selected preset into it. */
  fun audioProcessor(): AudioEffectsAudioProcessor = processor
}

/**
 * The set of live processors, each tagged with the clip it renders.
 *
 * There is more than one player (the main preview plus one audio-track player per audible clip near
 * the playhead) and each one may be rendering a DIFFERENT clip, so a preset is addressed to the
 * processor of the clip it belongs to. That is what lets a project with several processed clips play
 * them simultaneously with their own presets — a single global "current preset" would apply one
 * clip's voice to another.
 *
 * Entries are pruned when their player is released (`VideoPlaybackEngine` unregisters), and
 * registering the same processor again re-binds it to the new clip (never a duplicate entry).
 */
object AudioEffectsProcessorRegistry {

  /**
   * Which player a sink belongs to. The MAIN_PREVIEW sink renders the clip that is under the
   * playhead (a video clip's audio), so it must be re-bindable to a different clip id at runtime —
   * AUDIO_TRACK and OVERLAY players each render exactly one clip and are registered with its id.
   */
  enum class SinkRole { MAIN_PREVIEW, AUDIO_TRACK, OVERLAY }

  /** One live sink, the clip it currently renders ([clipId] null = unbound) and its player kind. */
  private class Entry(val clipId: String?, val role: SinkRole, val processor: AudioEffectsAudioProcessor)

  private val entries = CopyOnWriteArrayList<Entry>()

  /**
   * True while the Audio Effects panel points the MAIN_PREVIEW sink at a specific video/overlay
   * clip. While it holds, the engine's playhead-driven re-bind must not override the panel's
   * target (the panel's clip wins for as long as it is open).
   */
  @Volatile
  var isMainPreviewPanelBound = false
    private set

  /**
   * Last parameters pushed per clip, so a sink created AFTER the preset was pushed still starts
   * processed. Without this, opening the tool (which pushes immediately) and then pressing play —
   * which creates the audio-track players — would play the clip dry until the next tap.
   */
  private val lastByClip = java.util.concurrent.ConcurrentHashMap<String, AudioEffectParameters>()

  /**
   * ENHANCE VOICE: last legacy loudness-boost settings pushed per clip. Absence = boost off
   * (the OFF push removes the entry), so a sink created after a re-bind starts in the exact
   * state the clip asks for — boosted clips stay boosted, cleared clips stay dry.
   */
  private val lastLegacyByClip = java.util.concurrent.ConcurrentHashMap<String, AudioEffectsSettings>()

  private fun keyOf(clipId: String?): String = clipId ?: MAIN_KEY

  private const val MAIN_KEY = "__main_preview__"

  /**
   * Binds [processor] to [clipId] and re-pushes the clip's last parameters. Registering the same
   * processor again RE-BINDS it (no duplicate entry) instead of being a no-op: the factory's init
   * registers every sink unbound (it cannot know the clip yet), and the player setup in
   * `VideoPlaybackEngine` then registers the same processor with the real clip id — a pure no-op
   * there left every sink permanently mislabelled, so per-clip addressing (and with it the tool's
   * live preview) never received any preset.
   */
  fun register(
    processor: AudioEffectsAudioProcessor,
    clipId: String? = null,
    role: SinkRole = SinkRole.AUDIO_TRACK
  ) {
    val index = entries.indexOfFirst { it.processor === processor }
    if (index >= 0) entries[index] = Entry(clipId, role, processor) else entries.add(Entry(clipId, role, processor))
    lastByClip[keyOf(clipId)]?.let { processor.setParameters(it) }
    lastLegacyByClip[keyOf(clipId)]?.let { processor.setLegacySettings(it) }
    if (clipId == null) processor.setLegacySettings(null)
  }

  fun unregister(processor: AudioEffectsAudioProcessor?) {
    if (processor == null) return
    entries.removeAll { it.processor === processor }
  }

  /** Sets the clip a processor renders, keeping its role. */
  fun bind(processor: AudioEffectsAudioProcessor, clipId: String?) {
    lastByClip[keyOf(clipId)]?.let { processor.setParameters(it) }
    lastLegacyByClip[keyOf(clipId)]?.let { processor.setLegacySettings(it) }
    if (clipId == null) processor.setLegacySettings(null)
    val index = entries.indexOfFirst { it.processor === processor }
    if (index >= 0) {
      entries[index] = Entry(clipId, entries[index].role, processor)
    } else {
      entries.add(Entry(clipId, SinkRole.AUDIO_TRACK, processor))
    }
  }

  /**
   * Re-binds the MAIN_PREVIEW sink (the player that renders the clip under the playhead) to
   * [clipId]. The main player's sink carries one processor for whichever video clip plays, so the
   * Audio Effects tool can address it: with a panel targeting a video clip, or with the playhead
   * moving over a clip whose persisted preset must keep sounding. [fromPanel] marks the panel's
   * binding so the playhead sync does not fight it while the panel is open.
   */
  fun bindMainPreview(clipId: String?, fromPanel: Boolean = false) {
    if (fromPanel) isMainPreviewPanelBound = clipId != null
    else if (isMainPreviewPanelBound) return
    var changed = false
    entries.forEachIndexed { index, entry ->
      if (entry.role == SinkRole.MAIN_PREVIEW) {
        entries[index] = Entry(clipId, entry.role, entry.processor)
        changed = true
      }
    }
    if (changed) {
      val main = entries.firstOrNull { it.role == SinkRole.MAIN_PREVIEW }
      if (main != null) {
        lastByClip[keyOf(clipId)]?.let { params -> main.processor.setParameters(params) }
        // ENHANCE VOICE follows the clip the sink re-binds to: a boosted clip must start boosted
        // the moment it comes under the playhead, an unboosted one must drop the old boost.
        val legacy = clipId?.let { lastLegacyByClip[it] }
        main.processor.setLegacySettings(legacy)
      }
    }
  }

  /**
   * Clears the panel's hold on the MAIN_PREVIEW sink WITHOUT touching its current binding or
   * parameters — used when the panel switches to an audio-track target (or nothing): the playing
   * video clip's own preset keeps sounding and the engine's playhead sync takes over again.
   */
  fun releaseMainPreviewPanelBinding() {
    isMainPreviewPanelBound = false
  }

  /**
   * Pushes [parameters] into the sinks of [clipId] (a null [clipId] means every still-unbound
   * sink). Other clips' processors are untouched, so their own presets keep playing.
   */
  fun apply(clipId: String?, parameters: AudioEffectParameters?) {
    val safe = parameters ?: AudioEffectParameters.NEUTRAL
    lastByClip[keyOf(clipId)] = safe
    entries.forEach { entry ->
      if (entry.clipId == clipId) entry.processor.setParameters(safe)
    }
  }

  /**
   * ENHANCE VOICE: pushes the legacy loudness-boost [settings] of [clipId] into that clip's
   * sinks. A null [settings] (boost off / removed) clears the boost on those sinks and drops
   * the stored state, so a later re-bind starts dry instead of replaying a stale boost.
   */
  fun applyLegacy(clipId: String?, settings: AudioEffectsSettings?) {
    val key = keyOf(clipId)
    if (settings == null) lastLegacyByClip.remove(key) else lastLegacyByClip[key] = settings
    entries.forEach { entry ->
      if (entry.clipId == clipId) entry.processor.setLegacySettings(settings)
    }
  }

  /** What the given clip's sinks are running for the legacy boost (diagnostics and tests). */
  fun legacyFor(clipId: String?): AudioEffectsSettings? = lastLegacyByClip[keyOf(clipId)]

  /** Bypasses every sink (panel closed, export starting, selection cleared). */
  fun bypassAll() {
    lastByClip.clear()
    lastLegacyByClip.clear()
    entries.forEach {
      it.processor.setParameters(AudioEffectParameters.NEUTRAL)
      it.processor.setLegacySettings(null)
    }
  }

  /** What the main preview is running (diagnostics and tests). */
  fun current(): AudioEffectParameters =
    entries.firstOrNull { it.role == SinkRole.MAIN_PREVIEW }?.processor?.currentParameters
      ?: AudioEffectParameters.NEUTRAL

  /** The clip id the MAIN preview sink is currently bound to (null = unbound; diagnostics/tests). */
  fun mainPreviewBoundClipId(): String? =
    entries.firstOrNull { it.role == SinkRole.MAIN_PREVIEW }?.clipId

  /** Number of live preview sinks (used by the verification harness). */
  fun size(): Int = entries.size

  internal fun clearForTest() {
    entries.clear()
    lastByClip.clear()
    lastLegacyByClip.clear()
  }
}
