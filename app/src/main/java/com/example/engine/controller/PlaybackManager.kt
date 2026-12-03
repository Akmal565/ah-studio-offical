package com.example.engine.controller

import android.content.Context
import android.net.Uri
import android.util.Log
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import com.example.domain.model.Timeline
import com.example.domain.model.VideoClip
import com.example.engine.audio.effects.AudioEffectsAudioProcessor
import com.example.engine.audio.effects.AudioEffectsRenderersFactory
import com.example.engine.media.MediaPlayableUri

/**
 * Owns the single Media3/ExoPlayer hardware playback pipeline.
 * It deliberately reuses the player and surface instead of recreating them per Play/Seek.
 */
@OptIn(UnstableApi::class)
class PlaybackManager(
  private val context: Context,
  private val onPlaybackStateChanged: (Int) -> Unit = {},
  private val onIsPlayingChanged: (Boolean) -> Unit = {},
  private val onPlayerError: (PlaybackException) -> Unit = {}
) {
  companion object {
    /** Media3's sink accepts up to this many ms of pre-roll media before a clip join. */
    private const val DEFAULT_VIDEO_JOINING_MS = 5000L
 private const val TAG = "PlaybackManager" }

  private var mainPreviewEffectsProcessor = AudioEffectsAudioProcessor()
  private var audioClipId: String? = null
  private var _player: ExoPlayer = createPlayer()
  val player: ExoPlayer get() = _player

  private var currentLoadedUri: String? = null

  /** Follows the clip actually loaded by transport, not the selection in any tool panel. */
  fun setAudioClip(clip: VideoClip?) {
    val audibleClip = clip?.takeIf { it.isVideo && it.hasAudio }
    audioClipId = audibleClip?.id
    mainPreviewEffectsProcessor.setClipState(audibleClip?.audioEffectTool)
    mainPreviewEffectsProcessor.setLegacySettings(audibleClip?.audioEffects)
  }

  fun refreshAudioClip(timeline: Timeline) {
    val id = audioClipId ?: return
    setAudioClip(timeline.videoClips.firstOrNull { it.id == id }
      ?: timeline.overlayClips.firstOrNull { it.id == id })
  }

  private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

  val isPlaying: Boolean
    get() = try {
      if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) player.isPlaying else false
    } catch (_: Throwable) {
      false
    }

  val currentPosition: Long
    get() = try {
      if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) player.currentPosition else 0L
    } catch (_: Throwable) {
      0L
    }

  val duration: Long
    get() = try {
      if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) player.duration.coerceAtLeast(0L) else 0L
    } catch (_: Throwable) {
      0L
    }

  val bufferedPosition: Long
    get() = try {
      if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) player.bufferedPosition else 0L
    } catch (_: Throwable) {
      0L
    }

  val playbackState: Int
    get() = try {
      if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) player.playbackState else Player.STATE_IDLE
    } catch (_: Throwable) {
      Player.STATE_IDLE
    }

  private val playerListener = object : Player.Listener {
    override fun onPlaybackStateChanged(state: Int) {
      if (state == Player.STATE_BUFFERING) Log.d(TAG, "BUFFERING at ${player.currentPosition}ms")
      if (state == Player.STATE_READY) Log.d(TAG, "READY at ${player.currentPosition}ms")
      if (state == Player.STATE_ENDED) Log.d(TAG, "ENDED")
      this@PlaybackManager.onPlaybackStateChanged(state)
    }
    override fun onIsPlayingChanged(isPlaying: Boolean) {
      Log.d(TAG, "isPlaying=$isPlaying pos=${player.currentPosition}ms")
      this@PlaybackManager.onIsPlayingChanged(isPlaying)
    }
    override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
      Log.d(TAG, "videoSize=${videoSize.width}x${videoSize.height}")
    }
    override fun onRenderedFirstFrame() { Log.d(TAG, "first video frame rendered") }
    override fun onPlayerError(error: PlaybackException) {
      Log.e(TAG, "player error [${error.errorCodeName}] ${error.message}", error)
      this@PlaybackManager.onPlayerError(error)
    }
  }

  init { _player.addListener(playerListener) }

  private fun createPlayer(): ExoPlayer {
    val effectsFactory = AudioEffectsRenderersFactory(context.applicationContext, mainPreviewEffectsProcessor)
    return ExoPlayer.Builder(
      context.applicationContext,
      // Audio Effects: the tool's AudioProcessor rides in this sink (see AudioEffectsRenderersFactory).
      // Every other renderer setting is unchanged, so video/subtitle behaviour is identical.
      effectsFactory
        .setEnableDecoderFallback(true)
        .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)
        .setAllowedVideoJoiningTimeMs(DEFAULT_VIDEO_JOINING_MS)
    ).setLoadControl(
      DefaultLoadControl.Builder()
        .setBufferDurationsMs(
          1500,
          8000,
          500,
          1000
        )
        .setPrioritizeTimeOverSizeThresholds(true)
        .build()
    ).setSeekParameters(SeekParameters.EXACT)
      // Take audio focus while previewing: without this the editor kept playing over other
      // apps (and over phone calls), and a headphone unplug kept blasting the preview.
      .setAudioAttributes(androidx.media3.common.AudioAttributes.DEFAULT, /* handleAudioFocus= */ true)
      .setHandleAudioBecomingNoisy(true)
      .build().apply {
        playWhenReady = false
        repeatMode = Player.REPEAT_MODE_OFF
      }
  }

  /**
   * Tears down the current ExoPlayer / MediaCodec / VideoFrameProcessor chain and installs a
   * fresh instance. Required after a failed effect graph: the dead processor stays black
   * across later projects if the same player is reused.
   */
  fun resetPlaybackSession() {
    val old = _player
    try {
      old.playWhenReady = false
      old.stop()
      old.clearVideoSurface()
      try {
        old.setVideoEffects(emptyList<Effect>())
      } catch (_: Throwable) {
      }
      old.removeListener(playerListener)
      old.release()
    } catch (e: Exception) {
      Log.w(TAG, "resetPlaybackSession old player teardown failed", e)
    }
    mainPreviewEffectsProcessor = AudioEffectsAudioProcessor()
    audioClipId = null
    currentLoadedUri = null
    _player = createPlayer()
    _player.addListener(playerListener)
    Log.i(TAG, "Preview ExoPlayer recreated after session reset")
  }

  fun loadMedia(uri: Uri, startPosMs: Long = 0L, autoPlay: Boolean = false) {
    try {
      val uriString = normalizeUri(uri).toString()
      if (uriString == currentLoadedUri && playbackState != Player.STATE_IDLE) {
        seekTo(startPosMs)
        if (autoPlay) play()
        return
      }
      currentLoadedUri = uriString
      player.setMediaItem(MediaItem.fromUri(Uri.parse(uriString)), startPosMs.coerceAtLeast(0L))
      player.prepare()
      player.playWhenReady = autoPlay
      Log.d(TAG, "prepared media=$uriString start=${startPosMs}ms autoPlay=$autoPlay")
    } catch (e: Exception) {
      Log.e(TAG, "loadMedia failed", e)
    }
  }

  /**
   * Drops the current media item (used after the Trimming tool, which loads a clipped
   * MediaItem into this shared player). Resets the loaded-uri bookkeeping so the next
   * loadMedia() really reloads the full clip instead of keeping the clipped window.
   */
  fun clearMediaItems() {
    try {
      player.stop()
      player.clearMediaItems()
    } catch (e: Exception) {
      Log.w(TAG, "clearMediaItems failed", e)
    }
    currentLoadedUri = null
  }

  fun play() {
    try {
      if (playbackState == Player.STATE_IDLE && player.mediaItemCount > 0) player.prepare()
      player.play()
    } catch (e: Exception) {
      Log.e(TAG, "play failed", e)
    }
  }

  fun pause() {
    try {
      player.pause()
    } catch (e: Exception) {
      Log.e(TAG, "pause failed", e)
    }
  }

  /** Frame-accurate seek used while scrubbing. */
  fun seekTo(positionMs: Long) {
    try {
      player.setSeekParameters(SeekParameters.EXACT)
      player.seekTo(positionMs.coerceAtLeast(0L))
    } catch (e: Exception) {
      Log.e(TAG, "seekTo failed", e)
    }
  }

  /** Fast seek using closest keyframe sync for smooth, responsive scrubbing. */
  fun seekToFast(positionMs: Long) {
    try {
      player.setSeekParameters(SeekParameters.CLOSEST_SYNC)
      player.seekTo(positionMs.coerceAtLeast(0L))
    } catch (e: Exception) {
      Log.e(TAG, "seekToFast failed", e)
    }
  }

  /** Exact final seek used after scrub/reposition requests. */
  fun seekToExact(positionMs: Long) {
    try {
      player.setSeekParameters(SeekParameters.EXACT)
      player.seekTo(positionMs.coerceAtLeast(0L))
    } catch (e: Exception) {
      Log.e(TAG, "seekToExact failed", e)
    }
  }

  fun setVolume(volume: Float) {
    try {
      player.volume = volume.coerceIn(0f, 2f)
    } catch (_: Exception) {}
  }

  fun setMuted(isMuted: Boolean) {
    try {
      player.volume = if (isMuted) 0f else 1f
    } catch (_: Exception) {}
  }

  fun setPlaybackSpeed(speed: Float) {
    try {
      val safe = speed.coerceIn(0.1f, 10f)
      if (player.playbackParameters.speed != safe) player.playbackParameters = PlaybackParameters(safe)
    } catch (_: Exception) {}
  }

  fun setSurface(surface: Surface?) {
    try {
      if (surface?.isValid == true) player.setVideoSurface(surface) else player.clearVideoSurface()
    } catch (e: Exception) {
      Log.w(TAG, "setSurface failed", e)
    }
  }

  fun clearSurface() {
    try {
      player.clearVideoSurface()
    } catch (_: Exception) {}
  }

  fun addListener(listener: Player.Listener) {
    try {
      player.addListener(listener)
    } catch (_: Exception) {}
  }

  fun removeListener(listener: Player.Listener) {
    try {
      player.removeListener(listener)
    } catch (_: Exception) {}
  }

  fun release() {
    try {
      _player.removeListener(playerListener)
      _player.stop()
      _player.clearVideoSurface()
      _player.release()
    } catch (_: Exception) { }
    currentLoadedUri = null
  }

  private fun normalizeUri(uri: Uri): Uri = MediaPlayableUri.toExoPlayerUri(uri.toString())
}
