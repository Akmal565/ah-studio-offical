package com.example.engine.audio.effects

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioOffloadSupport
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink

/** Installs the shared clip DSP in a single player's PCM sink. The player owner holds the processor. */
@OptIn(UnstableApi::class)
class AudioEffectsRenderersFactory(
  context: Context,
  private val processor: AudioEffectsAudioProcessor
) : DefaultRenderersFactory(context) {
  override fun buildAudioSink(
    context: Context,
    enableFloatOutput: Boolean,
    enableAudioTrackPlaybackParams: Boolean
  ): AudioSink {
    // Media3's high-resolution float path skips user processors. Use the standard PCM chain,
    // with Sonic after the clip DSP for pitch-preserving timeline speed changes.
    val sink = DefaultAudioSink.Builder(context)
      .setEnableFloatOutput(false)
      .setEnableAudioTrackPlaybackParams(false)
      .setAudioProcessors(arrayOf(processor))
      .build()
    return object : ForwardingAudioSink(sink) {
      // Encoded HDMI passthrough and hardware offload skip the processor entirely.
      override fun supportsFormat(format: Format) = getFormatSupport(format) != AudioSink.SINK_FORMAT_UNSUPPORTED
      override fun getFormatSupport(format: Format) = if (format.sampleMimeType == MimeTypes.AUDIO_RAW) {
        super.getFormatSupport(format)
      } else AudioSink.SINK_FORMAT_UNSUPPORTED
      override fun getFormatOffloadSupport(format: Format): AudioOffloadSupport = AudioOffloadSupport.DEFAULT_UNSUPPORTED
    }
  }
}
