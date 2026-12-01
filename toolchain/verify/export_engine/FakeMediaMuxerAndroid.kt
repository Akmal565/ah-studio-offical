package android.media

import java.nio.ByteBuffer

/**
 * A recording double for `android.media.MediaMuxer`, compiled ONLY into the verification classpath
 * (never into the app: this file lives under toolchain/, and the app build only compiles app/src).
 *
 * It reproduces the platform contract the export depends on, and nothing else:
 *
 *  * indices returned by [addTrack] are dense and in call order;
 *  * [writeSampleData] BEFORE [start] throws `IllegalStateException` - the real contract. A
 *    coordinator that writes early therefore fails the harness instead of being quietly tolerated;
 *  * [start] twice throws, [stop] before [start] throws, [stop] twice throws (the platform does);
 *  * [release] is idempotent and marks the object dead.
 *
 * The recorded state is asserted by [com.example.engine.export.MuxerCoordinatorHandshakeTest]:
 * every assertion is about the file's real invariants (no sample before start, key frame first,
 * strictly increasing timestamps, EOS stripped), so the production coordinator is exercised
 * unmodified.
 */
class MediaMuxer(val path: String, val format: Int) {

  class Sample(val trackIndex: Int, val ptsUs: Long, val flags: Int, val size: Int)

  /** Mirrors `android.media.MediaMuxer.OutputFormat`, which is an inner class in the platform. */
  object OutputFormat {
    const val MUXER_OUTPUT_MPEG_4 = 0
    const val MUXER_OUTPUT_WEBM = 1
  }

  companion object {
    const val OUTPUT_MPEG_4 = 0
    const val OUTPUT_WEBM = 1

    /** The muxer most recently constructed by the code under test. */
    @Volatile
    var last: MediaMuxer? = null
      private set

    /** Samples written by the muxer currently under test (also reachable via [last]). */
    @JvmStatic
    fun reset() {
      last = null
    }
  }

  val trackMimes = mutableListOf<String>()
  val samples = mutableListOf<Sample>()

  @Volatile var started = false
  @Volatile var stopped = false
  @Volatile var released = false
  @Volatile var orientationHintDegrees: Int = 0
    private set
  @Volatile var startCount = 0
  @Volatile var stopCount = 0
  @Volatile var writesBeforeStart = 0

  init {
    last = this
  }

  @Suppress("FunctionName")
  fun setOrientationHint(degrees: Int) {
    check(!started) { "setOrientationHint after start()" }
    orientationHintDegrees = degrees
  }

  @Synchronized
  fun addTrack(format: MediaFormat): Int {
    check(!started) { "addTrack after start()" }
    trackMimes += format.getString(MediaFormat.KEY_MIME) ?: "?"
    return trackMimes.size - 1
  }

  @Synchronized
  fun start() {
    check(!started) { "MediaMuxer.start() called twice" }
    started = true
    startCount++
  }

  @Synchronized
  fun writeSampleData(trackIndex: Int, byteBuf: ByteBuffer, bufferInfo: MediaCodec.BufferInfo) {
    if (!started) {
      writesBeforeStart++
      throw IllegalStateException("writeSampleData() called before start()")
    }
    check(trackIndex in trackMimes.indices) { "invalid track index $trackIndex" }
    samples += Sample(trackIndex, bufferInfo.presentationTimeUs, bufferInfo.flags, bufferInfo.size)
  }

  @Synchronized
  fun stop() {
    check(started) { "MediaMuxer.stop() called before start()" }
    check(!stopped) { "MediaMuxer.stop() called twice" }
    stopped = true
    stopCount++
  }

  @Synchronized
  fun release() {
    released = true
  }
}
