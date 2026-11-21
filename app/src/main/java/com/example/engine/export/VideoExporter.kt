package com.example.engine.export

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.util.Log
import com.example.domain.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.example.data.repository.AppNotification
import com.example.data.repository.NotificationRepository
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import kotlin.math.min

enum class CodecProfile(val label: String, val mimeType: String) {
  AUTO("Auto (Best Performance)", "auto"),
  H264_AVC("H.264 / AVC (Universal)", MediaFormat.MIMETYPE_VIDEO_AVC),
  H265_HEVC("H.265 / HEVC (High Efficiency 4K)", MediaFormat.MIMETYPE_VIDEO_HEVC),
  /**
   * Fix #3 (REMOVE_BG_OVERLAY_AUDIT_2026-11-18.md, defect P3): VP9 in a WebM container is the only
   * widely-supported Android codec path that can preserve the alpha channel for a Remove-BG
   * MODE_TRANSPARENT clip. H.264/HEVC in MP4 structurally discard alpha (YUV 4:2:0 only), so a
   * transparent cutout exports as opaque black; the VP9/WebM path is the alpha-preserving option.
   *
   * Device support is probed at planning time (ExportEncoderPlanner.encodersFor); if the device has
   * no VP9 surface encoder the planner falls back to AVC/HEVC (alpha is lost but the export still
   * succeeds - the user picked the wrong codec for their device). The muxer (AsyncFramePipelineEngine)
   * switches to MUXER_OUTPUT_WEBM and the audio encoder switches to Opus when the chosen plan's
   * mime is VP9; MP4 containers reject AAC for WebM, so the audio path is per-container too.
   */
  VP9_WEBM("VP9 / WebM (Alpha Transparency)", MediaFormat.MIMETYPE_VIDEO_VP9)
}

data class ExportConfig(
  val resolution: Resolution = Resolution.RES_1080P,
  val frameRate: FrameRate = FrameRate.FPS_30,
  val quality: ExportQuality = ExportQuality.HIGH,
  val customBitrateKbps: Int = 12000,
  val codecProfile: CodecProfile = CodecProfile.AUTO
)

sealed class ExportState {
  object Idle : ExportState()
  data class Rendering(
    val progressPercent: Float,
    val currentFrame: Int,
    val totalFrames: Int,
    val status: String = "Encoding video...",
    val fps: Float = 0f,
    val estimatedRemainingSec: Int = 0,
    val resolution: Resolution = Resolution.RES_1080P,
    val renderEngine: String = "Hardware Video Engine (GPU)",
    val isPaused: Boolean = false,
    /**
     * Human name of the pipeline stage the export is in (e.g. "Mixing audio", "Rendering frames").
     * Shown next to the ring so the panel always says *what* it is waiting for - the reported export
     * showed `encoded 0 / 18484` and "Finalizing..." for twenty minutes with no way to tell which
     * stage had stopped.
     */
    val phaseLabel: String? = null,
    /** Wall-clock time since the export started ("Elapsed" line in the panel). */
    val elapsedMs: Long = 0L,
    /** Name of the codec actually opened for the current attempt (null until the encoder is up). */
    val encoderName: String? = null,
    /** Honest encoding path: true = hardware codec, false = software fallback, null = unknown yet. */
    val encoderHardware: Boolean? = null,
    /** Size actually being encoded (what the finished file contains); 0 until the plan is known. */
    val plannedWidth: Int = 0,
    val plannedHeight: Int = 0,
    /** True when the encoder plan moved off the requested size/fps (capability fallback). */
    val planDegraded: Boolean = false,
    /** Device thermal status at the last progress tick ([ThermalStatus] constants). */
    val thermalStatus: Int = 0
  ) : ExportState()
  data class Success(
    val file: File,
    val durationMs: Long,
    val fileSizeBytes: Long,
    /** Real wall-clock duration of the export run (0 when unknown/legacy caller). */
    val wallClockMs: Long = 0L
  ) : ExportState()
  data class Error(
    val message: String,
    val failedFrame: Int = 0,
    val failedLayer: String? = null,
    val canRetry: Boolean = true
  ) : ExportState()
}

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
      com.example.engine.export.ExportDiagnostics.muxerStarted(videoTrackIndex, audioTrackIndex)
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
class VideoExporter(private val context: Context) {

  private val tag = "VideoExporter"

  private val _exportState = MutableStateFlow<ExportState>(ExportState.Idle)
  val exportState: StateFlow<ExportState> = _exportState.asStateFlow()

  @Volatile
  private var isCancelled = false
  @Volatile
  private var isPaused = false

  /** Human-readable reason of the most recent failed [exportVideo]/[exportTimelineSegment] call. */
  @Volatile
  var lastError: String? = null
    private set

  /** True once the user asked to cancel (UI button) and until the next export begins. */
  fun isCancelRequested(): Boolean = isCancelled

  /** True while the user has export paused (UI button). */
  fun isPauseRequested(): Boolean = isPaused

  /**
   * Exports a single media file (optionally trimmed) to an MP4 of [targetWidth]x[targetHeight].
   *
   * This is NOT a separate engine: it builds a one-clip timeline and runs it through the one authoritative
   * pipeline ([AsyncFramePipelineEngine]) — decode -> OES texture -> GPU composition -> encoder input
   * Surface -> MediaCodec -> MediaMuxer — so every encoded frame really is rendered into the encoder Surface,
   * rotation metadata is honoured by the GPU compositor, timestamps are frame-index based (monotonic) and
   * audio is muxed with the video.
   *
   * @return true only when a validated MP4 with a real video track was written to [outputFilePath].
   *   On any failure the output file is removed, [lastError] holds the reason and [exportState] is Error.
   */
  suspend fun exportVideo(
    inputFilePath: String,
    outputFilePath: String,
    targetWidth: Int = 1080,
    targetHeight: Int = 1920,
    clipStartOffsetUs: Long = 0L,
    clipDurationUs: Long = Long.MAX_VALUE,
    onProgress: (Float) -> Unit
  ): Boolean = withContext(Dispatchers.IO) {
    isCancelled = false
    lastError = null
    val outputFile = File(outputFilePath)
    fun fail(message: String, cause: Throwable? = null): Boolean {
      Log.e(tag, "exportVideo failed: $message", cause)
      lastError = message
      _exportState.value = ExportState.Error(message = message)
      try { if (outputFile.exists()) outputFile.delete() } catch (_: Exception) {}
      return false
    }

    // 1. Probe the source (real video track required).
    var srcW = 0
    var srcH = 0
    var srcFps = 30
    var srcDurationUs = 0L
    var hasAudioTrack = false
    var rotation = 0
    val probe = MediaExtractor()
    try {
      probe.setDataSource(inputFilePath)
      var videoFormat: MediaFormat? = null
      for (i in 0 until probe.trackCount) {
        val f = probe.getTrackFormat(i)
        val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
        if (mime.startsWith("video/") && videoFormat == null) videoFormat = f
        if (mime.startsWith("audio/")) hasAudioTrack = true
      }
      val vf = videoFormat ?: return@withContext fail("Source contains no video track: $inputFilePath")
      srcW = vf.getInteger(MediaFormat.KEY_WIDTH)
      srcH = vf.getInteger(MediaFormat.KEY_HEIGHT)
      if (vf.containsKey(MediaFormat.KEY_FRAME_RATE)) srcFps = vf.getInteger(MediaFormat.KEY_FRAME_RATE)
      if (vf.containsKey(MediaFormat.KEY_DURATION)) srcDurationUs = vf.getLong(MediaFormat.KEY_DURATION)
      rotation = com.example.engine.media.MediaMetadataHelper.extractRotation(context, inputFilePath, vf)
    } catch (e: Exception) {
      return@withContext fail("Cannot read source media: ${e.message}", e)
    } finally {
      try { probe.release() } catch (_: Exception) {}
    }

    val startMs = (clipStartOffsetUs / 1000L).coerceAtLeast(0L)
    val availableMs = if (srcDurationUs > 0L) (srcDurationUs / 1000L - startMs) else Long.MAX_VALUE
    val requestedMs = if (clipDurationUs == Long.MAX_VALUE) Long.MAX_VALUE else clipDurationUs / 1000L
    val durationMs = minOf(availableMs, requestedMs)
    if (durationMs <= 0L || durationMs == Long.MAX_VALUE) {
      return@withContext fail("Clip has no usable duration (start=${startMs}ms, available=${availableMs}ms)")
    }

    // 2. One-clip timeline (rotation comes from the file; the GPU compositor applies it).
    val clip = VideoClip(
      uri = inputFilePath,
      name = File(inputFilePath).name,
      isVideo = true,
      timelineStartMs = 0L,
      durationMs = durationMs,
      sourceStartMs = startMs,
      sourceEndMs = startMs + durationMs,
      width = srcW,
      height = srcH,
      naturalRotation = rotation,
      hasAudio = hasAudioTrack
    )
    val timeline = Timeline(videoClips = listOf(clip))
    val fps = FrameRate.values().minByOrNull { kotlin.math.abs(it.fps - srcFps.coerceIn(24, 60)) } ?: FrameRate.FPS_30
    val bitrateKbps = ((targetWidth.toLong() * targetHeight * fps.fps * 0.15f) / 1000L).toInt().coerceIn(3_000, 20_000)
    val config = ExportConfig(
      frameRate = fps,
      quality = ExportQuality.CUSTOM,
      customBitrateKbps = bitrateKbps
    )

    // 3. Run the authoritative pipeline.
    val pipeline = AsyncFramePipelineEngine(context)
    try {
      coroutineScope {
        val total = maxOf(1L, kotlin.math.ceil(durationMs / 1000.0 * fps.fps).toLong())
        val progressJob = launch(Dispatchers.Default) {
          while (isActive) {
            if (isCancelled) pipeline.cancel()
            onProgress((pipeline.metrics.encodedFrames.get().toFloat() / total).coerceIn(0f, 1f))
            delay(100L)
          }
        }
        try {
          pipeline.export(timeline, config, outputFile, sizeOverride = targetWidth to targetHeight,
            isPaused = { isPaused })
        } finally {
          progressJob.cancel()
        }
      }
    } catch (e: CancellationException) {
      try { if (outputFile.exists()) outputFile.delete() } catch (_: Exception) {}
      throw e
    } catch (e: Throwable) {
      return@withContext fail(e.message ?: e.javaClass.simpleName, e)
    }

    if (isCancelled) {
      try { if (outputFile.exists()) outputFile.delete() } catch (_: Exception) {}
      return@withContext false
    }
    if (!validateMp4(outputFile)) {
      return@withContext fail("Export finished but the MP4 has no valid video track.")
    }
    onProgress(1f)
    true
  }

  fun pauseExport() {
    isPaused = true
    (_exportState.value as? ExportState.Rendering)?.let { _exportState.value = it.copy(isPaused = true) }
  }

  fun resumeExport() {
    isPaused = false
    (_exportState.value as? ExportState.Rendering)?.let { _exportState.value = it.copy(isPaused = false) }
  }

  /** Optional hook so an externally driven export can abort the pipeline immediately. */
  var onExternalCancel: (() -> Unit)? = null

  fun cancelExport() {
    isCancelled = true
    isPaused = false
    onExternalCancel?.invoke()
  }

  fun beginExternalExport(config: ExportConfig) {
    isCancelled = false
    isPaused = false
    _exportState.value = ExportState.Rendering(
      progressPercent = 0f,
      currentFrame = 0,
      totalFrames = 0,
      status = "Preparing hardware export...",
      resolution = config.resolution,
      renderEngine = "Hardware GPU Engine"
    )
  }

  fun updateExternalExportProgress(
    progress: Float,
    status: String,
    currentFrame: Int = 0,
    totalFrames: Int = 0,
    fps: Float = 0f,
    estimatedRemainingSec: Int = 0,
    phaseLabel: String? = null,
    elapsedMs: Long = 0L,
    encoderName: String? = null,
    encoderHardware: Boolean? = null,
    plannedWidth: Int = 0,
    plannedHeight: Int = 0,
    planDegraded: Boolean = false,
    thermalStatus: Int = 0
  ) {
    // Atomic read-modify-write: the old read-then-write could interleave with the completion
    // write from the export coroutine, replacing Success/Error with a stale Rendering frame -
    // the panel then stayed on "exporting" (with a cancel nobody observes) until process death.
    _exportState.update { current ->
      (current as? ExportState.Rendering)?.copy(
        progressPercent = progress.coerceIn(0f, 1f),
        status = status,
        currentFrame = currentFrame,
        totalFrames = totalFrames,
        fps = fps,
        estimatedRemainingSec = estimatedRemainingSec.coerceAtLeast(0),
        phaseLabel = phaseLabel,
        elapsedMs = elapsedMs,
        encoderName = encoderName,
        encoderHardware = encoderHardware,
        plannedWidth = plannedWidth,
        plannedHeight = plannedHeight,
        planDegraded = planDegraded,
        thermalStatus = thermalStatus
      ) ?: current
    }
  }

  fun completeExternalExport(file: File, durationMs: Long, wallClockMs: Long = 0L) {
    _exportState.value = ExportState.Success(
      file = file,
      durationMs = durationMs,
      fileSizeBytes = file.length(),
      wallClockMs = wallClockMs
    )
    // Real event: notify the in-app notification centre that an export finished.
    NotificationRepository.addNotification(
      AppNotification(
        id = "export_${file.name}_${System.currentTimeMillis()}",
        title = "Export complete",
        message = "${file.name} • ${String.format("%.1f MB", file.length() / (1024f * 1024f))}",
        iconType = "export"
      )
    )
  }

  fun failExternalExport(message: String) {
    _exportState.value = ExportState.Error(message = message)
  }

  /** The user cancelled an externally driven export: return to the idle (settings) state. */
  fun markExternalCancelled() {
    isPaused = false
    _exportState.value = ExportState.Idle
  }

  /**
   * The user dismissed a TERMINAL export result (Success or Error) by leaving the Export screen
   * (back arrow, "Return to Home", "View in App Library", system back press, etc.).
   *
   * Without this, the in-memory [ExportState.Success] / [ExportState.Error] lived forever: a user
   * who exported video A, went back to the editor, edited video B and tapped Export again would
   * land on the Export screen with A's "Export Complete" / "Export Failed" page still showing,
   * with no visible Start button — the panel was a stale snapshot of the previous run, not the
   * fresh configuration form the user expected. Reported as "pehli vedio ka complete export page
   * ajata ha" (the first video's complete export page reappears).
   *
   * This method clears the terminal UI state back to [ExportState.Idle] so the next Export-screen
   * entry shows the configuration form. It deliberately does NOT touch [ExportState.Rendering]:
   * a render still running in the background (user navigated away mid-export via the Close
   * button on the process page) must keep its state so the user can come back and observe it.
   * The actual exported file on disk and the [com.example.data.repository.NotificationRepository]
   * / project-history records are untouched — this only clears the in-memory UI snapshot.
   *
   * Idempotent: a no-op when the state is already non-terminal (Idle/Rendering), so it is safe to
   * call from any navigation path without first checking the current state.
   */
  fun dismissTerminalExportResult() {
    val s = _exportState.value
    if (s is ExportState.Success || s is ExportState.Error) {
      isPaused = false
      _exportState.value = ExportState.Idle
    }
  }


  /**
   * Evaluates if any asset in the project has a native resolution significantly below 1080p
   * when targeting 2K / 4K UHD rendering.
   */
  fun checkLowResolutionAssets(timeline: Timeline, targetRes: Resolution): List<String> {
    if (targetRes != Resolution.RES_2K &&
        targetRes != Resolution.RES_4K &&
        targetRes != Resolution.RES_VERTICAL_2K &&
        targetRes != Resolution.RES_VERTICAL_4K &&
        targetRes != Resolution.RES_SQUARE_2K
    ) {
      return emptyList()
    }

    val lowRes = mutableListOf<String>()
    for (clip in timeline.videoClips + timeline.overlayClips) {
      if (clip.width > 0 && clip.height > 0) {
        val minDim = min(clip.width, clip.height)
        if (minDim < 720) {
          lowRes.add("${clip.name} (${clip.width}×${clip.height})")
        }
      }
    }
    return lowRes
  }

  /**
   * Validates hardware encoder capability for 4K / 2K HEVC and AVC encoding.
   */
  fun check4KSupport(): Boolean {
    return try {
      val codecList = MediaCodecList(MediaCodecList.REGULAR_CODECS)
      val hevcMime = MediaFormat.MIMETYPE_VIDEO_HEVC
      for (info in codecList.codecInfos) {
        if (info.isEncoder) {
          try {
            val caps = info.getCapabilitiesForType(hevcMime)
            val videoCaps = caps.videoCapabilities
            if (videoCaps != null && videoCaps.isSizeSupported(3840, 2160)) {
              return true
            }
          } catch (ignored: Exception) {}
        }
      }
      false
    } catch (e: Exception) {
      Log.w(tag, "4K encoder probe failed", e)
      false
    }
  }

  fun calculateEstimatedSizeBytes(durationMs: Long, config: ExportConfig): Long {
    val durationSec = (durationMs / 1000f).coerceAtLeast(1f)
    val effectiveBitrate = if (config.quality == ExportQuality.CUSTOM && config.customBitrateKbps > 0) {
      config.customBitrateKbps * 1000L
    } else {
      val baseBitrate = when (config.resolution) {
        Resolution.RES_480P -> 2_500_000L
        Resolution.RES_720P -> 5_000_000L
        Resolution.RES_1080P -> 10_000_000L
        Resolution.RES_2K, Resolution.RES_VERTICAL_2K -> 18_000_000L
        Resolution.RES_4K, Resolution.RES_VERTICAL_4K -> 35_000_000L
        Resolution.RES_SQUARE_2K -> 22_000_000L
      }
      val codecMultiplier = when (config.codecProfile) {
        CodecProfile.H265_HEVC -> 0.75f
        // Fix #3 (defect P3): VP9 is ~30% more efficient than AVC at the same visual quality.
        CodecProfile.VP9_WEBM -> 0.70f
        else -> 1.0f
      }
      (baseBitrate * config.quality.bitrateMultiplier * (config.frameRate.fps / 30f) * codecMultiplier).toLong()
    }
    return (effectiveBitrate * durationSec / 8).toLong()
  }

  /**
   * Shifts a clip's source window for a segment export [startMs]..[endMs]. Cutting [startMs] off
   * the head of a clip that began earlier must advance the source window by the same amount
   * (scaled by playback speed, mirrored for reversed clips), so the exported segment shows the
   * same source pictures the preview shows at those timeline positions. Speed-curve clips
   * approximate their ramp by the constant [speed] (the curve is not re-integrated here).
   *
   * @return the shifted `(sourceStartMs, sourceEndMs)` pair, clamped to the original window.
   */
  private fun cutSourceWindow(
    timelineStartMs: Long,
    durationMs: Long,
    sourceStartMs: Long,
    sourceEndMs: Long,
    speed: Float,
    isReversed: Boolean,
    startMs: Long,
    endMs: Long
  ): Pair<Long, Long> {
    val headCutMs = (startMs - timelineStartMs).coerceAtLeast(0L)
    val tailCutMs = ((timelineStartMs + durationMs) - endMs).coerceAtLeast(0L)
    val effectiveSpeed = speed.coerceAtLeast(0.01f)
    val srcLo = minOf(sourceStartMs, sourceEndMs)
    val srcHi = maxOf(sourceStartMs, sourceEndMs)
    // Forward playback consumes source [start..end]; a head cut eats the LOW source times and a
    // tail cut eats the HIGH ones. Reversed playback consumes [end..start], so the cuts mirror.
    val shiftedStart = if (isReversed) {
      sourceStartMs + (tailCutMs * effectiveSpeed).toLong()
    } else {
      sourceStartMs + (headCutMs * effectiveSpeed).toLong()
    }
    val shiftedEnd = if (isReversed) {
      sourceEndMs - (headCutMs * effectiveSpeed).toLong()
    } else {
      sourceEndMs - (tailCutMs * effectiveSpeed).toLong()
    }
    return shiftedStart.coerceIn(srcLo, srcHi) to shiftedEnd.coerceIn(srcLo, srcHi)
  }

  /**
   * Exports one slice of a timeline through the authoritative pipeline.
   * Returns true only if a file with a valid video track was written.
   */
  suspend fun exportTimelineSegment(
    timeline: Timeline,
    config: ExportConfig,
    outputFile: File,
    startMs: Long,
    endMs: Long
  ): Boolean = withContext(Dispatchers.IO) {
    val segmentDuration = (endMs - startMs).coerceAtLeast(1000L)
    val shiftedVideo = timeline.videoClips.mapNotNull { clip ->
      val clipEnd = clip.timelineStartMs + clip.durationMs
      if (clipEnd <= startMs || clip.timelineStartMs >= endMs) null
      else {
        val newStart = (clip.timelineStartMs - startMs).coerceAtLeast(0L)
        val newEnd = (clipEnd - startMs).coerceIn(0L, segmentDuration)
        if (newEnd <= newStart) return@mapNotNull null
        val (srcStart, srcEnd) = cutSourceWindow(
          clip.timelineStartMs, clip.durationMs, clip.sourceStartMs, clip.sourceEndMs,
          clip.speed, clip.isReversed, startMs, endMs
        )
        // Source window shifted with the cut: the old mapping kept sourceStartMs/sourceEndMs,
        // so every partially-visible clip restarted from its SOURCE BEGINNING inside the
        // exported segment - a different picture than the preview shows at that position.
        clip.copy(timelineStartMs = newStart, durationMs = newEnd - newStart, sourceStartMs = srcStart, sourceEndMs = srcEnd)
      }
    }
    val shiftedAudio = timeline.audioClips.mapNotNull { clip ->
      val clipEnd = clip.timelineStartMs + clip.durationMs
      if (clipEnd <= startMs || clip.timelineStartMs >= endMs) null
      else {
        val newStart = (clip.timelineStartMs - startMs).coerceAtLeast(0L)
        val newEnd = (clipEnd - startMs).coerceIn(0L, segmentDuration)
        if (newEnd <= newStart) return@mapNotNull null
        val (srcStart, srcEnd) = cutSourceWindow(
          clip.timelineStartMs, clip.durationMs, clip.sourceStartMs, clip.sourceEndMs,
          clip.speed, clip.isReversed, startMs, endMs
        )
        clip.copy(timelineStartMs = newStart, durationMs = newEnd - newStart, sourceStartMs = srcStart, sourceEndMs = srcEnd)
      }
    }
    val segmentTimeline = timeline.copy(
      videoClips = shiftedVideo,
      audioClips = shiftedAudio
    )

    lastError = null
    try {
      AsyncFramePipelineEngine(context).export(segmentTimeline, config, outputFile)
      validateMp4(outputFile)
    } catch (e: CancellationException) {
      try { if (outputFile.exists()) outputFile.delete() } catch (_: Exception) {}
      throw e
    } catch (e: Throwable) {
      lastError = e.message ?: e.javaClass.simpleName
      Log.e(tag, "exportTimelineSegment failed: $lastError", e)
      false
    }
  }

  fun release() {
    isCancelled = true
  }

  fun updateSuccessFile(file: File) {
    val currentState = _exportState.value
    if (currentState is ExportState.Success) {
      _exportState.value = currentState.copy(file = file, fileSizeBytes = file.length())
    }
  }

  /**
   * Strict validation of an exported MP4: it must contain a real video track with positive dimensions and duration.
   * The file is probed with MediaMetadataRetriever and, if that cannot parse it, with MediaExtractor.
   * A file is never accepted merely because it is large enough; if it cannot be parsed it is rejected.
   */
  fun validateMp4(file: File): Boolean {
    if (!file.exists()) {
      Log.w(tag, "MP4 validation failed: Output file does not exist at ${file.absolutePath}")
      return false
    }
    val fileLength = file.length()
    if (fileLength <= 10240L) {
      Log.w(tag, "MP4 validation failed: File size too small or incomplete ($fileLength bytes, expected > 10240 bytes)")
      return false
    }

    val probe = probeWithRetriever(file) ?: probeWithExtractor(file)
    if (probe == null) {
      Log.e(tag, "MP4 validation failed: neither MediaMetadataRetriever nor MediaExtractor could parse ${file.absolutePath}")
      return false
    }
    val reason = Mp4ValidationRules.rejectionReason(probe)
    if (reason != null) {
      Log.e(tag, "MP4 validation failed for ${file.absolutePath}: $reason")
      return false
    }
    Log.i(tag, "validateMp4 verified playable MP4: $probe")
    return true
  }

  private fun probeWithRetriever(file: File): Mp4ValidationRules.Probe? {
    var fis: FileInputStream? = null
    val retriever = MediaMetadataRetriever()
    return try {
      fis = FileInputStream(file)
      retriever.setDataSource(fis.fd)
      Mp4ValidationRules.Probe(
        fileBytes = file.length(),
        hasVideo = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO),
        width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH),
        height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT),
        durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
      )
    } catch (e: Exception) {
      Log.w(tag, "MediaMetadataRetriever could not read output (${e.javaClass.simpleName}: ${e.message}); trying MediaExtractor", e)
      null
    } finally {
      try { retriever.release() } catch (ignored: Exception) {}
      try { fis?.close() } catch (ignored: Exception) {}
    }
  }

  /** Independent parse of the container: a real video track must be present. Never accepts a file just for its size. */
  private fun probeWithExtractor(file: File): Mp4ValidationRules.Probe? {
    val extractor = MediaExtractor()
    return try {
      extractor.setDataSource(file.absolutePath)
      for (i in 0 until extractor.trackCount) {
        val f = extractor.getTrackFormat(i)
        val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
        if (!mime.startsWith("video/")) continue
        val durationUs = if (f.containsKey(MediaFormat.KEY_DURATION)) f.getLong(MediaFormat.KEY_DURATION) else 0L
        return Mp4ValidationRules.Probe(
          fileBytes = file.length(),
          hasVideo = "yes",
          width = if (f.containsKey(MediaFormat.KEY_WIDTH)) f.getInteger(MediaFormat.KEY_WIDTH).toString() else null,
          height = if (f.containsKey(MediaFormat.KEY_HEIGHT)) f.getInteger(MediaFormat.KEY_HEIGHT).toString() else null,
          durationMs = (durationUs / 1000L).toString()
        )
      }
      Mp4ValidationRules.Probe(file.length(), hasVideo = "no", width = null, height = null, durationMs = null)
    } catch (e: Exception) {
      Log.e(tag, "MediaExtractor could not read output (${e.javaClass.simpleName}: ${e.message})", e)
      null
    } finally {
      try { extractor.release() } catch (ignored: Exception) {}
    }
  }

  fun validateMp4Safely(file: File): Boolean = validateMp4(file)

  private fun validatePlayableMp4(file: File): Boolean = validateMp4(file)

  fun getDimensionsForResolution(res: Resolution, aspect: AspectRatio): Pair<Int, Int> =
    ExportDimensionResolver.resolve(res, aspect)
}
