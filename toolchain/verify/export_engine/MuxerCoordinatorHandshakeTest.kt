package com.example.engine.export

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The handshake between the encoders and `MediaMuxer`, driven on a plain JVM through the REAL
 * [MuxerCoordinator] against a recording fake of `android.media.MediaMuxer`.
 *
 * WHY THIS LIVES IN `toolchain/verify/export_engine/` AND NOT IN `app/src/test`:
 * the test needs `android.media.MediaMuxer` / `MediaFormat` / `MediaCodec.BufferInfo` to be REAL
 * objects. Gradle's `android.jar` ships them as stubs whose every method throws
 * `RuntimeException: Stub!` (there is no Robolectric shadow for `MediaMuxer`), so the same test
 * compiled into the app's unit-test source set cannot run - it would fail before touching a single
 * assertion. The verification harness supplies recording doubles for exactly those three framework
 * types (FakeMediaMuxerAndroid.kt, FakeMediaFormatAndroid.kt, FakeMediaCodecAndroid.kt) and runs this
 * file against them; the production code under test is unmodified. Run it with
 * `toolchain/verify/run_export_engine_tests.sh`.
 *
 * The rules this pins are exactly the ones whose violation produced "the ring sits at 4-5 % and
 * never moves, no error":
 *
 *  * the muxer is only started when every expected track has registered its format - if the audio
 *    track never arrives because the audio mix is stuck, NOTHING is written and the caller has to
 *    time that wait out (that timing is [ExportStallWatchdog]'s job, tested separately);
 *  * nothing is ever written before `start()` (a real `MediaMuxer` throws `IllegalStateException`,
 *    and a coordinator that swallowed it would produce a 0-byte file);
 *  * the first video sample written is a key frame (a file whose first sample is a P-frame does not
 *    decode from the beginning);
 *  * `CODEC_CONFIG` is never written as a sample;
 *  * per-track timestamps are strictly increasing (MP4 requires it; a repeated PTS from a duplicated
 *    frame is the "stuck video with advancing audio" symptom);
 *  * end-of-stream is a codec flag, never a container sample;
 *  * `stopAndRelease()` reports failure instead of pretending a muxer that never started produced a
 *    valid MP4.
 */
class MuxerCoordinatorHandshakeTest {

  /**
   * The recording fake of `android.media.MediaMuxer` supplied by the verification harness
   * (toolchain/verify/export_engine/FakeMediaMuxerAndroid.kt). Production code constructs the muxer
   * itself, so the fake publishes the most recent instance.
   */
  private val muxer: MediaMuxer get() = requireNotNull(MediaMuxer.last) { "the coordinator never constructed a MediaMuxer" }

  private fun coordinator(hasAudio: Boolean): Pair<MuxerCoordinator, MediaMuxer> {
    MediaMuxer.reset()
    val created = MediaMuxer("/tmp/harness-${System.nanoTime()}.mp4", MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    return MuxerCoordinator(created, hasAudio) to created
  }

  /** Prints the stack of whatever failed, so a harness failure names the file:line that threw. */
  private fun dump(t: Throwable) {
    System.err.println("[MuxerCoordinatorHandshakeTest] " + t)
    t.stackTrace.take(14).forEach { System.err.println("    at $it") }
    throw t
  }

  private fun videoFormat(): MediaFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 640, 360).apply {
    setByteBuffer("csd-0", ByteBuffer.wrap(byteArrayOf(0, 0, 0, 1, 0x67, 0x42.toByte())))
    setByteBuffer("csd-1", ByteBuffer.wrap(byteArrayOf(0, 0, 0, 1, 0x68, 0xCE.toByte())))
  }

  private fun audioFormat(): MediaFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 48_000, 2)

  private fun buffer(size: Int): ByteBuffer =
    ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder())

  private fun info(ptsUs: Long, flags: Int, size: Int): MediaCodec.BufferInfo =
    MediaCodec.BufferInfo().apply { set(0, size, ptsUs, flags) }

  @Test
  fun theMuxerStartsOnlyOnceEveryExpectedTrackArrived() {
    try {
      val (coordinator, muxer) = coordinator(hasAudio = true)
      coordinator.setVideoFormat(videoFormat())
      assertFalse("muxer must not start while the audio track is missing", muxer.started)
      // A video sample offered now must be buffered, not written.
      val sample = buffer(256)
      coordinator.writeVideoSample(sample, info(0L, MediaCodec.BUFFER_FLAG_KEY_FRAME, 256))
      assertEquals("nothing may reach the muxer before start()", 0, muxer.samples.size)
      assertTrue("the coordinator must report the buffered backlog", coordinator.pendingVideoBacklogBytes() > 0L)
      coordinator.setAudioFormat(audioFormat())
      assertTrue("the muxer must start once both formats are known", muxer.started)
      assertEquals("the buffered key frame must be flushed after start()", 1, muxer.samples.size)
      assertEquals(MediaCodec.BUFFER_FLAG_KEY_FRAME, muxer.samples[0].flags)
      assertTrue(coordinator.stopAndRelease())
  
    } catch (t: Throwable) { dump(t) }
  }
  @Test
  fun noMuxerStartWithoutAudioMeansNoFileIsPretendedToBeValid() {
    try {
      // hasAudio = true, but the audio encoder never announces a format (the wedged-audio-mix case).
      val (coordinator, muxer) = coordinator(hasAudio = true)
      coordinator.setVideoFormat(videoFormat())
      val sample = buffer(128)
      coordinator.writeVideoSample(sample, info(0L, MediaCodec.BUFFER_FLAG_KEY_FRAME, 128))
      assertFalse(muxer.started)
      assertFalse("a muxer that never started must not report success", coordinator.stopAndRelease())
      assertTrue("the muxer must still be released on that path", muxer.released)
  
    } catch (t: Throwable) { dump(t) }
  }
  @Test
  fun theFirstVideoSampleInTheFileIsAKeyFrame() {
    try {
      val (coordinator, muxer) = coordinator(hasAudio = false)
      coordinator.setVideoFormat(videoFormat())
      val b = buffer(64)
      // Two P-frames before the encoder's first key frame (some encoders emit them).
      assertEquals(
        MuxerCoordinator.VideoSampleResult.DROPPED_BEFORE_KEYFRAME,
        coordinator.writeVideoSample(b, info(0L, 0, 64))
      )
      assertEquals(
        MuxerCoordinator.VideoSampleResult.DROPPED_BEFORE_KEYFRAME,
        coordinator.writeVideoSample(b, info(33_333L, 0, 64))
      )
      assertEquals(
        MuxerCoordinator.VideoSampleResult.WRITTEN,
        coordinator.writeVideoSample(b, info(66_666L, MediaCodec.BUFFER_FLAG_KEY_FRAME, 64))
      )
      assertEquals(2L, coordinator.droppedLeadingVideoSamples)
      assertEquals(1, muxer.samples.size)
      assertEquals(MediaCodec.BUFFER_FLAG_KEY_FRAME, muxer.samples[0].flags)
  
    } catch (t: Throwable) { dump(t) }
  }
  @Test
  fun codecConfigIsNeverWrittenAsASampleAndEndOfStreamNeverReachesTheContainer() {
    try {
      val (coordinator, muxer) = coordinator(hasAudio = false)
      coordinator.setVideoFormat(videoFormat())
      val b = buffer(32)
      assertEquals(
        MuxerCoordinator.VideoSampleResult.CODEC_CONFIG,
        coordinator.writeVideoSample(b, info(0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG, 32))
      )
      assertEquals(0, muxer.samples.size)
      coordinator.writeVideoSample(b, info(0L, MediaCodec.BUFFER_FLAG_KEY_FRAME, 32))
      // An EOS-flagged buffer that still carries a picture: the picture is written, the EOS flag is not.
      coordinator.writeVideoSample(
        b, info(33_333L, MediaCodec.BUFFER_FLAG_END_OF_STREAM, 32)
      )
      assertTrue(muxer.samples.isNotEmpty())
      for (s in muxer.samples) {
        assertEquals("EOS must be stripped from container samples", 0, s.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        assertEquals("CODEC_CONFIG must be stripped from container samples", 0, s.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
      }
  
    } catch (t: Throwable) { dump(t) }
  }
  @Test
  fun timestampsAreStrictlyIncreasingPerTrack() {
    try {
      val (coordinator, muxer) = coordinator(hasAudio = true)
      coordinator.setVideoFormat(videoFormat())
      coordinator.setAudioFormat(audioFormat())
      val v = buffer(64)
      val a = buffer(64)
      // A duplicated PTS and a backwards PTS, both of which a timestamp-nudging encoder can emit.
      val videoPts = listOf(0L, 33_333L, 33_333L, 33_333L, 100_000L, 99_000L)
      videoPts.forEachIndexed { i, pts ->
        coordinator.writeVideoSample(v, info(pts, if (i == 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0, 64))
      }
      listOf(0L, 21_333L, 21_333L).forEach { pts ->
        coordinator.writeAudioSample(a, info(pts, 0, 64))
      }
      val video = muxer.samples.filter { it.trackIndex == coordinator.videoTrackIndex }.map { it.ptsUs }
      val audio = muxer.samples.filter { it.trackIndex == coordinator.audioTrackIndex }.map { it.ptsUs }
      assertTrue("video PTS must be strictly increasing: $video", video.zipWithNext().all { (x, y) -> y > x })
      assertTrue("audio PTS must be strictly increasing: $audio", audio.zipWithNext().all { (x, y) -> y > x })
      assertTrue("corrections must be counted, not hidden", coordinator.timestampCorrections >= 2L)
      assertTrue(coordinator.stopAndRelease())
  
    } catch (t: Throwable) { dump(t) }
  }
  @Test
  fun theMuxerIsStoppedAndReleasedExactlyOnce() {
    try {
      val (coordinator, muxer) = coordinator(hasAudio = false)
      coordinator.setVideoFormat(videoFormat())
      coordinator.writeVideoSample(buffer(16), info(0L, MediaCodec.BUFFER_FLAG_KEY_FRAME, 16))
      assertTrue(coordinator.stopAndRelease())
      assertTrue(muxer.stopped)
      assertTrue(muxer.released)
      assertTrue("a second stop must be a no-op that reports the first result", coordinator.stopAndRelease())
  
    } catch (t: Throwable) { dump(t) }
  }
}
