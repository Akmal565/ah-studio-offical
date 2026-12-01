/*
 * Verification-only double for the two `android.media.MediaCodec` nested types the export engine's
 * muxer path uses. Compiled ONLY into the JVM harness classpath, never into the app.
 *
 * `android.jar`'s `MediaCodec.BufferInfo` is a stub that throws `RuntimeException: Stub!`, so a JVM
 * test cannot construct sample metadata through the platform API. The production code only reads
 * `offset`, `size`, `presentationTimeUs` and `flags`, so this is a plain value holder with the same
 * setters. No behaviour of the code under test is replaced.
 */
package android.media

class MediaCodec {
  companion object {
    const val BUFFER_FLAG_KEY_FRAME = 1
    const val BUFFER_FLAG_CODEC_CONFIG = 2
    const val BUFFER_FLAG_END_OF_STREAM = 4
    const val BUFFER_FLAG_PARTIAL_FRAME = 8
  }

  class BufferInfo {
    @JvmField var offset: Int = 0
    @JvmField var size: Int = 0
    @JvmField var presentationTimeUs: Long = 0L
    @JvmField var flags: Int = 0

    fun set(offset: Int, size: Int, presentationTimeUs: Long, flags: Int) {
      this.offset = offset
      this.size = size
      this.presentationTimeUs = presentationTimeUs
      this.flags = flags
    }

    override fun toString(): String =
      "BufferInfo(offset=$offset, size=$size, pts=$presentationTimeUs, flags=$flags)"
  }
}
