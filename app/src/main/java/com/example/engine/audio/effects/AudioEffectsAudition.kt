package com.example.engine.audio.effects

import android.content.Context
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import com.ahstudio.audio.master.effects.AudioEffectParameters
import com.example.domain.model.AudioEffectsSettings
import com.example.engine.media.MediaPlayableUri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** One short-lived audio-only Media3 player, used only when the existing clock is paused. */
@OptIn(UnstableApi::class)
internal class AudioEffectsAudition(context: Context, private val scope: CoroutineScope) {
  private val context = context.applicationContext
  private data class Input(val id: String, val uri: String, val window: AudioEffectAuditionWindow)
  private var input: Input? = null
  private var player: ExoPlayer? = null
  private var processor: AudioEffectsAudioProcessor? = null
  private var deadline: Job? = null
  private val _message = MutableStateFlow<String?>(null)
  val message = _message.asStateFlow()

  fun play(
    clipId: String,
    uri: String,
    window: AudioEffectAuditionWindow,
    gain: Float,
    parameters: AudioEffectParameters,
    legacy: AudioEffectsSettings?
  ) {
    val next = Input(clipId, uri, window)
    _message.value = null
    if (player != null && next == input) {
      processor?.setParameters(parameters)
      return
    }
    stop()
    if (gain <= 0f) {
      _message.value = "This clip is muted in the current mix."
      return
    }
    try {
      val dsp = AudioEffectsAudioProcessor().apply {
        setParameters(parameters)
        setLegacySettings(legacy)
      }
      val factory = AudioEffectsRenderersFactory(context, dsp).apply { setEnableDecoderFallback(true) }
      val p = ExoPlayer.Builder(context, factory)
        .setLoadControl(DefaultLoadControl.Builder().setBufferDurationsMs(250, 2500, 50, 150).build())
        .setSeekParameters(SeekParameters.EXACT)
        .setAudioAttributes(AudioAttributes.DEFAULT, true)
        .setHandleAudioBecomingNoisy(true)
        .build()
      input = next
      processor = dsp
      player = p
      p.addListener(object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
          if (player !== p) return
          if (state == Player.STATE_READY && !p.currentTracks.isTypeSelected(C.TRACK_TYPE_AUDIO)) {
            unavailable("No playable audio track in this clip.")
          } else if (state == Player.STATE_ENDED) {
            stop()
          }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
          if (player === p && !playWhenReady &&
            (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS ||
              reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY)
          ) stop()
        }

        override fun onPlayerError(error: PlaybackException) {
          if (player !== p) return
          Log.w("AudioEffectsAudition", "Could not play audio from clip $clipId", error)
          unavailable("Could not preview audio from this clip.")
        }
      })
      p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
        .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true).build()
      p.setMediaItem(MediaItem.Builder()
        .setUri(MediaPlayableUri.toExoPlayerUri(context, uri))
        .setClippingConfiguration(MediaItem.ClippingConfiguration.Builder()
          .setStartPositionMs(window.sourceStartMs)
          .setEndPositionMs(window.sourceEndMs)
          .build())
        .build())
      p.volume = gain.coerceIn(0f, 1f)
      p.playbackParameters = PlaybackParameters(window.speed)
      deadline = scope.launch {
        delay(6_000L)
        if (player === p) unavailable("Audio preview timed out.")
      }
      p.prepare()
      p.play()
    } catch (e: Exception) {
      Log.w("AudioEffectsAudition", "Could not initialize audition for clip $clipId", e)
      unavailable("Could not preview audio from this clip.")
    }
  }

  fun notice(message: String) {
    if (player != null) _message.value = message
  }

  fun unavailable(message: String) {
    stop()
    _message.value = message
  }

  fun stop() {
    _message.value = null
    deadline?.cancel()
    deadline = null
    val old = player
    player = null
    processor = null
    input = null
    old?.release()
  }
}
