/*
 * Verification-only double for `android.media.MediaFormat`.
 *
 * Compiled ONLY into the JVM harness classpath (toolchain/verify/run_export_engine_tests.sh), never
 * into the app: `app/src/test` is not part of any APK, and this file does not live in `app/` at all.
 *
 * Why it exists: `android.jar` ships *stub* classes whose every method throws `RuntimeException:
 * Stub!`, so a JVM test cannot build a `MediaFormat` through the platform API. The production code
 * under test ([com.example.engine.export.MuxerCoordinator]) only ever calls the handful of
 * key/value accessors below, so implementing exactly those is enough to drive the real coordinator.
 * No behaviour of the code under test is replaced: the values the test sets are the values it reads.
 */
package android.media

import java.nio.ByteBuffer

class MediaFormat {
  private val values = LinkedHashMap<String, Any>()

  companion object {
    const val KEY_MIME = "mime"
    const val KEY_WIDTH = "width"
    const val KEY_HEIGHT = "height"
    const val KEY_SAMPLE_RATE = "sample-rate"
    const val KEY_CHANNEL_COUNT = "channel-count"

    const val MIMETYPE_VIDEO_AVC = "video/avc"
    const val MIMETYPE_VIDEO_HEVC = "video/hevc"
    const val MIMETYPE_AUDIO_AAC = "audio/mp4a-latm"

    @JvmStatic
    fun createVideoFormat(mime: String, width: Int, height: Int): MediaFormat =
      MediaFormat().apply {
        values[KEY_MIME] = mime
        values[KEY_WIDTH] = width
        values[KEY_HEIGHT] = height
      }

    @JvmStatic
    fun createAudioFormat(mime: String, sampleRate: Int, channelCount: Int): MediaFormat =
      MediaFormat().apply {
        values[KEY_MIME] = mime
        values[KEY_SAMPLE_RATE] = sampleRate
        values[KEY_CHANNEL_COUNT] = channelCount
      }
  }

  fun containsKey(name: String): Boolean = values.containsKey(name)

  fun getString(name: String): String? = values[name] as? String

  fun setString(name: String, value: String) {
    values[name] = value
  }

  fun getInteger(name: String): Int = values[name] as? Int ?: 0

  fun setInteger(name: String, value: Int) {
    values[name] = value
  }

  fun getLong(name: String, default: Long = 0L): Long = values[name] as? Long ?: default

  fun setLong(name: String, value: Long) {
    values[name] = value
  }

  fun getByteBuffer(name: String): ByteBuffer? = values[name] as? ByteBuffer

  fun setByteBuffer(name: String, bytes: ByteBuffer?) {
    if (bytes == null) values.remove(name) else values[name] = bytes
  }

  fun size(): Int = values.size

  override fun toString(): String = values.entries.joinToString(prefix = "{", postfix = "}") { (k, v) ->
    if (v is ByteBuffer) "$k=ByteBuffer(${v.remaining()})" else "$k=$v"
  }
}
