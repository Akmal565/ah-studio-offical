package com.example.engine.export

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.nio.ByteBuffer

/**
 * MuxerCoordinator manages dynamic track registration and sample writing to MediaMuxer.
 * It ensures:
 * 1. Tracks are registered before MediaMuxer is started; the muxer only starts once EVERY expected
 *    track (video, and audio when [hasAudio]) has its real encoder output format.
 * 2. Exact track indices returned by MediaMuxer are stored and used.
 * 3. CODEC_CONFIG packets are never written as samples (CSD is supplied via MediaFormat) and the codec EOS
 *    flag is stripped from samples (it is a codec-queue signal, not a container flag). A buffer flagged
 *    CODEC_CONFIG that also carries the first IDR picture is split: the parameter sets become CSD, the
 *    picture is written as the first key frame. A video track is only registered once its format has
 *    valid csd-0 (+ csd-1 for AVC); missing CSD is rebuilt from the encoder's parameter sets.
 * 4. The first video sample in the file is always a sync (key) frame; leading non-key frames are dropped
 *    and reported so the caller can request a sync frame.
 * 5. Per-track strictly monotonic timestamps; any correction is counted so callers can detect it.
 * 6. Any muxer failure (add track, start, write) is thrown, never swallowed: a file that silently lost
 *    its video samples (audio-only / empty-video MP4) is worse than a clear export error.
 * 7. Safe finalization of the MP4 container (moov atom) before file inspection.
 *
 * WHY THIS LIVES IN ITS OWN FILE: it used to sit on top of `VideoExporter.kt`, which imports
 * `android.content.Context`, Media3/domain models and the whole exporter surface. That made the one
 * component whose handshake decides whether an export produces a file at all impossible to execute
 * outside an Android device - and the 4-5 % freeze is *exactly* a muxer handshake that never
 * completes (the muxer waits for an audio track whose mix is wedged). Moved verbatim into its own
 * file with only `android.media.*` dependencies, `MuxerCoordinatorHandshakeTest` now drives the
 * REAL class against a recording fake of MediaMuxer on a plain JVM.
 */
class MuxerCoordinator(
  private val mediaMuxer: MediaMuxer,
  private val hasAudio: Boolean,
  /** Upper bound for samples buffered while waiting for the remaining track format(s). */
  private val maxPendingBytes: Long = 96L * 1024 * 1024,
  private var videoMime: String? = null
) {
  private val tag = "MuxerCoordinator"

  enum class VideoSampleResult { WRITTEN, CODEC_CONFIG, DROPPED_BEFORE_KEYFRAME, IGNORED }

  /** Encoder output format still waiting for its CSD (parameter sets) before it can be registered. */
  private var pendingVideoFormat: MediaFormat? = null
  private var capturedParameterSets: ByteArray? = null
  private var sawVideoKeyFrame = false

  /** Non-key frames the encoder emitted before its first key frame (never written to the file). */
  var droppedLeadingVideoSamples: Long = 0L
    private set
  val hasWrittenKeyFrame: Boolean @Synchronized get() = sawVideoKeyFrame

  var videoTrackIndex: Int = -1
    private set
  var audioTrackIndex: Int = -1
    private set
  var isStarted: Boolean = false
    private set
  var isStopped: Boolean = false
    private set

  private var lastVideoPtsUs: Long = -1L
  private var lastAudioPtsUs: Long = -1L
  private var pendingBytes: Long = 0L
  private var finalizationSucceeded = false

  /** Samples actually handed to MediaMuxer (queued samples count once they are flushed). */
  var videoSamplesWritten: Long = 0L
    private set
  var audioSamplesWritten: Long = 0L
    private set
  /** Number of timestamps that had to be nudged to stay strictly increasing. */
  var timestampCorrections: Long = 0L
    private set
  val lastWrittenVideoPtsUs: Long get() = lastVideoPtsUs

  private class QueuedPacket(
    val isAudio: Boolean,
    val data: ByteArray,
    val presentationTimeUs: Long,
    val flags: Int
  ) : Comparable<QueuedPacket> {
    override fun compareTo(other: QueuedPacket): Int {
      return presentationTimeUs.compareTo(other.presentationTimeUs)
    }
  }

  private val pendingQueue = mutableListOf<QueuedPacket>()

  /**
   * Bytes of encoded samples currently buffered while the muxer waits for the remaining track
   * format(s). The drain thread reads this as its backpressure signal: past the soft cap it stops
   * pulling from the video encoder until the background audio path registers its track.
   */
  @Synchronized
  fun pendingVideoBacklogBytes(): Long = pendingBytes

  @Synchronized
  fun setOrientationHint(rotation: Int) {
    if (!isStarted && !isStopped) {
      try {
        val normalized = ((rotation % 360) + 360) % 360
        mediaMuxer.setOrientationHint(normalized)
        Log.i(tag, "MuxerCoordinator setOrientationHint: $normalized degrees")
      } catch (e: Exception) {
        Log.w(tag, "Failed to set orientation hint on MediaMuxer", e)
      }
    }
  }

  /**
   * Registers the video track. Codec output-format changes after the muxer started cannot be applied to
   * an MP4; they are only acceptable if the format is the one already registered (encoders re-announce
   * the same format), so an attempted second registration is ignored rather than corrupting the file.
   */
  @Synchronized
  fun setVideoFormat(format: MediaFormat) {
    if (isStopped) return
    if (videoTrackIndex >= 0) {
      Log.w(tag, "Ignoring repeated video output format after track registration: $format")
      return
    }
    format.getString(MediaFormat.KEY_MIME)?.let { videoMime = it }
    if (!hasValidCsd(format)) {
      val captured = capturedParameterSets
      if (captured == null || !injectCsd(format, captured)) {
        Log.w(tag, "Video output format has no csd-0/csd-1 yet; waiting for the encoder's parameter sets: $format")
        pendingVideoFormat = format
        return
      }
      Log.i(tag, "Rebuilt missing video CSD from the encoder's codec-config buffer")
    }
    registerVideoTrack(format)
  }

  private fun registerVideoTrack(format: MediaFormat) {
    pendingVideoFormat = null
    try {
      videoTrackIndex = mediaMuxer.addTrack(format)
    } catch (e: Exception) {
      throw IllegalStateException("MediaMuxer rejected the video track (${e.message})", e)
    }
    Log.d(tag, "Added video track with index $videoTrackIndex")
    checkStart()
  }

  @Synchronized
  fun setAudioFormat(format: MediaFormat) {
    if (isStopped) return
    if (audioTrackIndex >= 0) {
      Log.w(tag, "Ignoring repeated audio output format after track registration: $format")
      return
    }
    try {
      audioTrackIndex = mediaMuxer.addTrack(format)
    } catch (e: Exception) {
      throw IllegalStateException("MediaMuxer rejected the audio track (${e.message})", e)
    }
    Log.d(tag, "Added audio track with index $audioTrackIndex")
    checkStart()
  }

  @Synchronized
  private fun checkStart() {
    if (isStarted || isStopped) return
    val videoReady = videoTrackIndex >= 0
    val audioReady = !hasAudio || audioTrackIndex >= 0
    if (videoReady && audioReady) {
      try {
        mediaMuxer.start()
      } catch (e: Exception) {
        throw IllegalStateException("MediaMuxer failed to start (${e.message})", e)
      }
      isStarted = true
      Log.d(tag, "MediaMuxer started successfully (videoTrack=$videoTrackIndex, audioTrack=$audioTrackIndex)")
      ExportPhaseSupport.muxerStarted(videoTrackIndex, audioTrackIndex)
      flushPending()
    }
  }

  private fun nextPts(isAudio: Boolean, raw: Long): Long {
    var pts = if (raw < 0L) 0L else raw
    val last = if (isAudio) lastAudioPtsUs else lastVideoPtsUs
    if (pts <= last) {
      pts = last + 1L
      timestampCorrections++
    }
    return pts
  }

  private fun writeNow(isAudio: Boolean, buffer: ByteBuffer, offset: Int, size: Int, rawPts: Long, flags: Int) {
    val trackIndex = if (isAudio) audioTrackIndex else videoTrackIndex
    val pts = nextPts(isAudio, rawPts)
    val info = MediaCodec.BufferInfo().apply {
      set(offset, size, pts, flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM.inv())
    }
    buffer.position(offset)
    buffer.limit(offset + size)
    try {
      mediaMuxer.writeSampleData(trackIndex, buffer, info)
    } catch (e: Exception) {
      throw IllegalStateException("MediaMuxer failed writing ${if (isAudio) "audio" else "video"} sample at pts=${pts}us (${e.message})", e)
    }
    if (isAudio) {
      lastAudioPtsUs = pts
      audioSamplesWritten++
    } else {
      lastVideoPtsUs = pts
      videoSamplesWritten++
    }
  }

  @Synchronized
  private fun flushPending() {
    if (!isStarted || isStopped) return
    pendingQueue.sort()
    for (packet in pendingQueue) {
      writeNow(packet.isAudio, ByteBuffer.wrap(packet.data), 0, packet.data.size, packet.presentationTimeUs, packet.flags)
    }
    pendingQueue.clear()
    pendingBytes = 0L
  }

  private fun enqueue(isAudio: Boolean, buffer: ByteBuffer, offset: Int, size: Int, presentationTimeUs: Long, flags: Int) {
    pendingBytes += size
    if (pendingBytes > maxPendingBytes) {
      val missing = when {
        videoTrackIndex < 0 && pendingVideoFormat != null -> "video encoder never produced its codec config (SPS/PPS)"
        videoTrackIndex < 0 -> "video encoder never produced an output format"
        else -> "audio encoder never produced an output format"
      }
      throw IllegalStateException("The $missing; export aborted instead of buffering without bound.")
    }
    pendingQueue.add(QueuedPacket(isAudio, copyBytes(buffer, offset, size), presentationTimeUs, flags))
  }

  /**
   * Accepts EVERY non-empty video encoder output buffer, including CODEC_CONFIG ones (see class doc).
   * [DROPPED_BEFORE_KEYFRAME] means the caller should request a sync frame from the encoder.
   */
  @Synchronized
  fun writeVideoSample(buffer: ByteBuffer, info: MediaCodec.BufferInfo): VideoSampleResult {
    if (isStopped || info.size <= 0) return VideoSampleResult.IGNORED
    val hevc = ExportVideoBitstream.isHevc(videoMime)
    val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
    var isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
    var sampleBuffer = buffer
    var offset = info.offset
    var size = info.size

    // Only buffers that may carry parameter sets are parsed: config buffers and everything up to the
    // first key frame. Steady-state frames go straight to the muxer.
    if (isConfig || !sawVideoKeyFrame || videoTrackIndex < 0) {
      val bytes = copyBytes(buffer, info.offset, info.size)
      val split = ExportVideoBitstream.splitParameterSets(bytes, hevc)
      if (split.parameterSets.isNotEmpty()) captureParameterSets(split.parameterSets)
      if (isConfig) {
        if (split.picture.isEmpty()) return VideoSampleResult.CODEC_CONFIG
        if (!isKey && !ExportVideoBitstream.containsRandomAccess(split.picture, hevc)) {
          Log.w(tag, "Discarding CODEC_CONFIG buffer with trailing non-IDR data (${split.picture.size} bytes)")
          return VideoSampleResult.CODEC_CONFIG
        }
        Log.i(tag, "Encoder delivered the IDR picture inside a CODEC_CONFIG buffer; writing it as the key frame")
        isKey = true
        sampleBuffer = ByteBuffer.wrap(split.picture); offset = 0; size = split.picture.size
      } else if (!isKey && !sawVideoKeyFrame && ExportVideoBitstream.containsRandomAccess(bytes, hevc)) {
        Log.w(tag, "Encoder sample at pts=${info.presentationTimeUs}us contains an IDR but no KEY_FRAME flag; marking it as key frame")
        isKey = true
      }
    }

    if (!sawVideoKeyFrame) {
      if (!isKey) {
        droppedLeadingVideoSamples++
        Log.w(tag, "Dropping non-key video sample at pts=${info.presentationTimeUs}us before the first key frame")
        return VideoSampleResult.DROPPED_BEFORE_KEYFRAME
      }
      sawVideoKeyFrame = true
    }

    val flags = (if (isKey) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0) or
      (info.flags and (MediaCodec.BUFFER_FLAG_KEY_FRAME or MediaCodec.BUFFER_FLAG_CODEC_CONFIG or MediaCodec.BUFFER_FLAG_END_OF_STREAM).inv())
    if (isStarted && videoTrackIndex >= 0) {
      writeNow(false, sampleBuffer, offset, size, info.presentationTimeUs, flags)
    } else {
      enqueue(false, sampleBuffer, offset, size, info.presentationTimeUs, flags)
    }
    return VideoSampleResult.WRITTEN
  }

  private fun captureParameterSets(params: ByteArray) {
    if (capturedParameterSets == null) capturedParameterSets = params
    val pending = pendingVideoFormat ?: return
    if (injectCsd(pending, params)) {
      Log.i(tag, "Registering video track with CSD rebuilt from the encoder's parameter sets")
      registerVideoTrack(pending)
    }
  }

  /** MediaMuxer accepts AVC SPS+PPS either split over csd-0/csd-1 or concatenated in csd-0. */
  private fun hasValidCsd(format: MediaFormat): Boolean =
    format.containsKey("csd-0") &&
      (runCatching { format.getByteBuffer("csd-0") }.getOrNull()?.remaining() ?: 0) > 0

  private fun injectCsd(format: MediaFormat, params: ByteArray): Boolean {
    return if (ExportVideoBitstream.isHevc(format.getString(MediaFormat.KEY_MIME))) {
      val csd = ExportVideoBitstream.hevcCsd(params) ?: return false
      format.setByteBuffer("csd-0", ByteBuffer.wrap(csd))
      true
    } else {
      val csd = ExportVideoBitstream.avcCsd(params) ?: return false
      format.setByteBuffer("csd-0", ByteBuffer.wrap(csd.sps))
      format.setByteBuffer("csd-1", ByteBuffer.wrap(csd.pps))
      true
    }
  }

  private fun copyBytes(buffer: ByteBuffer, offset: Int, size: Int): ByteArray {
    val dup = buffer.duplicate()
    dup.limit(offset + size)
    dup.position(offset)
    return ByteArray(size).also { dup.get(it) }
  }

  @Synchronized
  fun writeAudioSample(buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
    if (isStopped) return
    if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0 || info.size <= 0) return
    if (isStarted && audioTrackIndex >= 0) {
      writeNow(true, buffer, info.offset, info.size, info.presentationTimeUs, info.flags)
    } else {
      enqueue(true, buffer, info.offset, info.size, info.presentationTimeUs, info.flags)
    }
  }

  /**
   * Starts the muxer with the tracks registered so far. Only valid when no audio is expected, or when
   * the caller has explicitly decided to give up on audio; never called implicitly by [stopAndRelease].
   */
  @Synchronized
  fun forceStartIfPossible() {
    if (isStarted || isStopped) return
    if (videoTrackIndex >= 0) {
      try {
        mediaMuxer.start()
      } catch (e: Exception) {
        throw IllegalStateException("MediaMuxer failed to start (${e.message})", e)
      }
      isStarted = true
      Log.i(tag, "MediaMuxer started (videoTrack=$videoTrackIndex, audioTrack=$audioTrackIndex)")
      flushPending()
    }
  }

  /**
   * Finalizes and releases the muxer. Returns true only when a started muxer stopped cleanly (moov written).
   * A muxer that never started because an expected track never appeared is NOT silently started here, so an
   * audio-less (or video-less) MP4 can never be produced by accident.
   */
  @Synchronized
  fun stopAndRelease(): Boolean {
    if (isStopped) return finalizationSucceeded
    var success = true
    try {
      if (!isStarted && !hasAudio && videoTrackIndex >= 0) {
        forceStartIfPossible()
      }
      if (isStarted) {
        flushPending()
        try {
          mediaMuxer.stop()
          Log.i(tag, "MediaMuxer stopped successfully. MOOV atom finalized.")
        } catch (e: Exception) {
          Log.e(tag, "MediaMuxer.stop() failed", e)
          success = false
        }
      } else {
        Log.w(tag, "MuxerCoordinator was never started prior to stopAndRelease (video=$videoTrackIndex audio=$audioTrackIndex)")
        success = false
      }
    } finally {
      isStopped = true
      isStarted = false
      pendingQueue.clear()
      pendingBytes = 0L
      try {
        mediaMuxer.release()
        Log.d(tag, "MediaMuxer released.")
      } catch (e: Exception) {
        Log.w(tag, "MediaMuxer.release() warning", e)
        success = false
      }
    }
    finalizationSucceeded = success
    return success
  }
}

/**
 * High-Performance, Professional Video Rendering & Export Engine.
 * Supports 4K UHD, 2K QHD, 1080p FHD, 60fps, complex multi-layer compositions,
 * GPU hardware surface rendering, memory-bounded bitmap pooling, orientation stabilization,
 * and sample-accurate multi-track audio mixing with smooth, freeze-free gallery playback.
 */
