package com.example.engine.export

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.util.Log
import com.example.domain.model.Timeline
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import java.io.File
import java.io.FileInputStream
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max

data class ExportFramePlan(val frameIndex: Long, val presentationTimeUs: Long, val timelinePositionMs: Long)
data class ExportPlan(val durationMs: Long, val totalFrames: Long, val frameRate: Int, val frames: Sequence<ExportFramePlan>)

/** Deterministic planning metadata; VideoExporter remains the authoritative fallback compositor. */
object ExportRenderPlanner {
  fun build(timeline: Timeline, config: ExportConfig): ExportPlan {
    val durationMs = timeline.totalDurationMs.coerceAtLeast(0L)
    val fps = config.frameRate.fps.coerceAtLeast(1)
    val totalFrames = if (durationMs == 0L) 0L else ceil(durationMs / 1000.0 * fps).toLong()
    val frames = sequence {
      var index = 0L
      while (index < totalFrames) {
        val ptsUs = index * 1_000_000L / fps
        val positionMs = (ptsUs / 1000L).coerceAtMost(max(0L, durationMs - 1L))
        yield(ExportFramePlan(index, ptsUs, positionMs))
        index++
      }
    }
    return ExportPlan(durationMs, totalFrames, fps, frames)
  }

  fun activeVideoClipCount(timeline: Timeline, positionMs: Long): Int =
    timeline.videoClips.count { positionMs >= it.timelineStartMs && positionMs < it.timelineStartMs + it.durationMs }

  fun activeAudioClipCount(timeline: Timeline, positionMs: Long): Int =
    timeline.audioClips.count { positionMs >= it.timelineStartMs && positionMs < it.timelineStartMs + it.durationMs }
}

data class ExportCapabilityReport(
  val videoEncoders: List<String>, val audioEncoders: List<String>, val h264Supported: Boolean,
  val hevcSupported: Boolean, val requestedSupported: Boolean, val width: Int = 0,
  val height: Int = 0, val effectiveMime: String? = null, val reason: String? = null
)

object ProfessionalCodecCapabilities {
  private const val AAC = "audio/mp4a-latm"
  fun inspect(config: ExportConfig, dimensions: Pair<Int, Int>): ExportCapabilityReport {
    val width = dimensions.first; val height = dimensions.second
    val videoEncoders = mutableListOf<String>(); val audioEncoders = mutableListOf<String>()
    var h264 = false; var hevc = false
    // Fix #3 (defect P3): track VP9 surface-encoder presence so the capability report can warn
    // the user when the device has no VP9 encoder. The planner would silently fall back to
    // H.264/MP4 (alpha lost) without this signal; surfacing it lets the export dialog explain.
    var vp9 = false
    return try {
      for (info in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
        if (!info.isEncoder) continue
        val types = info.supportedTypes.asList()
        if (types.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) }) h264 = true
        if (types.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, true) }) hevc = true
        if (types.any { it.equals(MediaFormat.MIMETYPE_VIDEO_VP9, true) }) {
          val vp9Caps = runCatching { info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_VP9) }.getOrNull()
          if (vp9Caps != null && vp9Caps.colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)) {
            vp9 = true
          }
        }
        if (types.any { it.equals(AAC, true) }) audioEncoders += info.name
        for (mime in listOf(MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_VIDEO_HEVC)) {
          if (!types.any { it.equals(mime, true) }) continue
          val caps = runCatching { info.getCapabilitiesForType(mime) }.getOrNull() ?: continue
          val vc = caps.videoCapabilities ?: continue
          val sizeOk = vc.isSizeSupported(width, height) || vc.isSizeSupported(height, width)
          val fpsOk = runCatching {
            vc.supportedFrameRates.contains(config.frameRate.fps) ||
            vc.getSupportedFrameRatesFor(width, height).contains(config.frameRate.fps.toDouble())
          }.getOrDefault(true)
          if (sizeOk && fpsOk) videoEncoders += "${info.name}:$mime"
        }
      }
      val effectiveMime = when (config.codecProfile) {
        CodecProfile.H265_HEVC -> MediaFormat.MIMETYPE_VIDEO_HEVC
        CodecProfile.H264_AVC -> MediaFormat.MIMETYPE_VIDEO_AVC
        // Fix #3 (defect P3): the capability report should reflect the user's VP9/WebM pick so the
        // export dialog can warn when the device has no VP9 encoder. The actual fallback happens
        // inside ExportEncoderPlanner (which silently picks AVC/HEVC if VP9 is unavailable).
        CodecProfile.VP9_WEBM -> MediaFormat.MIMETYPE_VIDEO_VP9
        CodecProfile.AUTO -> if ((width >= 2160 || height >= 2160) && hevc) MediaFormat.MIMETYPE_VIDEO_HEVC else if (h264) MediaFormat.MIMETYPE_VIDEO_AVC else MediaFormat.MIMETYPE_VIDEO_HEVC
      }
      val requested = videoEncoders.any { it.endsWith(":$effectiveMime") } ||
        (config.codecProfile == CodecProfile.VP9_WEBM && vp9) ||
        videoEncoders.isNotEmpty() || h264 || hevc
      val reason = when {
        config.codecProfile == CodecProfile.VP9_WEBM && !vp9 ->
          "VP9 surface encoder not found on this device; the export will fall back to H.264/MP4 (alpha is lost). Pick H.264 or H.265 to silence this warning."
        !requested ->
          "No compatible video encoder found for ${width}x${height} @ ${config.frameRate.fps}fps ($effectiveMime)."
        else -> null
      }
      ExportCapabilityReport(videoEncoders.distinct(), audioEncoders.distinct(), h264, hevc, requested, width, height, effectiveMime, reason)
    } catch (t: Throwable) {
      ExportCapabilityReport(emptyList(), emptyList(), h264, hevc, false, width, height, null, "Codec capability scan failed: ${t.message ?: "unknown error"}")
    }
  }
  private fun isHardware(info: MediaCodecInfo): Boolean = if (android.os.Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated else {
    val n = info.name.lowercase(); !n.startsWith("omx.google.") && !n.startsWith("c2.android.") && !n.contains("software") && !n.contains("sw.")
  }
}

data class ExportValidationResult(
  val valid: Boolean, val message: String, val durationMs: Long = 0L, val videoCodec: String? = null,
  val audioCodec: String? = null, val width: Int = 0, val height: Int = 0, val frameRate: Int? = null,
  val failure: ExportFailure? = null,
  /** EX-01: true when the deadline hit before the device finished probing. The fully muxed file
   *  is KEPT (a slow vendor retriever is not corruption) and the user sees an accurate
   *  "unverified" notice - it is never reported as verified success. */
  val verificationTimedOut: Boolean = false
)

/**
 * Acceptance gate for every exported file. A file is only valid when it has a real, decodable video track
 * with the planned size/orientation, the right duration, readable samples up to the end, and frames that are
 * actually visible. There is deliberately NO "looks big enough, so accept it" fallback: unparsable or
 * suspicious output is rejected with a reason.
 *
 * The file is probed here (Android: MediaExtractor / MediaMetadataRetriever) into an [ExportContentProbe];
 * every accept/reject decision lives in [ExportContentRules], which is pure and unit-tested. Black-frame
 * detection thresholds are documented on [FrameAnalyzer].
 */
object ExportValidator {
  private const val TAG = "ExportValidator"
  private const val GRID = 24
  private const val EXTRA_SAMPLES = 9

  fun validate(
    file: File,
    config: ExportConfig,
    expectedDurationMs: Long,
    requireAudio: Boolean = true,
    expectedDimensions: Pair<Int, Int>? = null,
    sampleFrames: Boolean = true,
    expectedRotation: Int = 0,
    pipelineFailure: String? = null,
    hiddenStackCanvas: Long? = null
  ): ExportValidationResult {
    val expectations = ExportExpectations(
      expectedDurationMs = expectedDurationMs, requireAudio = requireAudio,
      expectedDimensions = expectedDimensions, expectedRotation = expectedRotation,
      fallbackFrameRate = config.frameRate.fps, checkFrames = sampleFrames, hiddenStackCanvas = hiddenStackCanvas
    )
    val probe = try {
      probe(file, sampleFrames, pipelineFailure, hiddenStackCanvas)
    } catch (t: Throwable) {
      Log.e(TAG, "Unexpected error validating ${file.absolutePath}", t)
      return ExportValidationResult(false, "MP4 validation failed (${t.javaClass.simpleName}: ${t.message ?: "unknown parsing error"})", failure = ExportFailure.CONTAINER_UNREADABLE)
    }
    val verdict = ExportContentRules.check(probe, expectations)
    val duration = max(probe.videoDurationMs, probe.containerDurationMs)
    return if (verdict != null) {
      Log.e(TAG, "Validation failed [${verdict.failure}]: ${verdict.message} (${file.absolutePath}, ${probe.fileBytes} bytes)")
      ExportValidationResult(false, verdict.message, duration, probe.videoMime, probe.audioMime, probe.width, probe.height, probe.frameRate, verdict.failure)
    } else {
      Log.i(TAG, "MP4 validation succeeded: video=${probe.videoDurationMs}ms ${probe.width}x${probe.height} samples=${probe.sampleTimesUs.size} frames=${probe.frames.size}")
      ExportValidationResult(true, "Verified", duration, probe.videoMime, probe.audioMime, probe.width, probe.height, probe.frameRate)
    }
  }

  /** Decoded-frame statistics of one file, for the black-frame check the export pipeline runs itself. */
  data class FrameCheckResult(
    val failure: ExportFailure?,
    val decodedFrames: Int,
    val blackFrames: Int,
    val detail: String
  )

  /**
   * Decodes the sampled frames of a finished MP4 and reports whether every one of them is black.
   * Used by [AsyncFramePipelineEngine] right after muxing: a black output is the one failure no
   * container statistic reveals, and catching it inside the pipeline lets the attempt ladder retry
   * with the fallback compositor instead of rejecting the whole export at the end.
   *
   * Returns no failure when nothing could be decoded - an unreadable file is a different failure,
   * reported by [validate], and must not be misreported as black frames.
   */
  fun checkDecodedFrames(file: File, hiddenStackCanvas: Long? = null): FrameCheckResult {
    val probe = try {
      probe(file, sampleFrames = true, pipelineFailure = null, hiddenStackCanvas = hiddenStackCanvas)
    } catch (t: Throwable) {
      Log.w(TAG, "Decoded-frame check skipped: ${t.javaClass.simpleName}: ${t.message}")
      return FrameCheckResult(null, 0, 0, "frames could not be probed")
    }
    val stats = probe.frames.mapNotNull { it.stats }
    if (stats.isEmpty()) return FrameCheckResult(null, 0, 0, "no sampled frame could be decoded")
    val black = stats.count { it.isBlack }
    val detail = stats.joinToString(prefix = "${stats.size} frame(s), $black black: ", separator = " | ") {
      "p99=${it.p99Luma} stddev=${"%.1f".format(it.stdDevLuma)} mean=${"%.1f".format(it.meanLuma)}"
    }
    val failure = if (black == stats.size && !ExportContentRules.expectedBlackCanvas(hiddenStackCanvas)) ExportFailure.ALL_FRAMES_BLACK else null
    return FrameCheckResult(failure, stats.size, black, detail)
  }

  private fun probe(file: File, sampleFrames: Boolean, pipelineFailure: String?, hiddenStackCanvas: Long?): ExportContentProbe {
    if (!file.exists()) return ExportContentProbe(fileExists = false, pipelineFailure = pipelineFailure)
    val fileBytes = file.length()
    // A short solid canvas can legitimately encode below the normal size floor. Probe it in
    // full; the rules require actual decoded samples, not merely an MP4 header.
    if (fileBytes <= 0 || (fileBytes <= ExportContentRules.MIN_FILE_BYTES && hiddenStackCanvas == null)) {
      return ExportContentProbe(fileBytes = fileBytes, pipelineFailure = pipelineFailure)
    }

    val boxes = try { Mp4BoxScanner.scan(file) } catch (_: Throwable) { null }
    val extractor = MediaExtractor()
    val retriever = MediaMetadataRetriever()
    try {
      try {
        extractor.setDataSource(file.absolutePath)
      } catch (e: Throwable) {
        return ExportContentProbe(
          fileBytes = fileBytes, containerReadable = false,
          containerError = "${e.javaClass.simpleName}: ${e.message ?: "corrupted or incomplete moov atom"}",
          boxes = boxes, pipelineFailure = pipelineFailure
        )
      }

      var videoTrack = -1; var audioTrack = -1
      var videoMime: String? = null; var audioMime: String? = null
      var w = 0; var h = 0; var fps: Int? = null
      var videoDurationUs = 0L; var audioDurationUs = 0L; var formatRotation = 0
      for (i in 0 until extractor.trackCount) {
        val f = extractor.getTrackFormat(i)
        val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
        if (mime.startsWith("video/") && videoTrack < 0) {
          videoTrack = i; videoMime = mime
          if (f.containsKey(MediaFormat.KEY_WIDTH)) w = f.getInteger(MediaFormat.KEY_WIDTH)
          if (f.containsKey(MediaFormat.KEY_HEIGHT)) h = f.getInteger(MediaFormat.KEY_HEIGHT)
          if (f.containsKey(MediaFormat.KEY_FRAME_RATE)) fps = f.getInteger(MediaFormat.KEY_FRAME_RATE)
          if (f.containsKey(MediaFormat.KEY_DURATION)) videoDurationUs = f.getLong(MediaFormat.KEY_DURATION)
          if (f.containsKey(MediaFormat.KEY_ROTATION)) formatRotation = f.getInteger(MediaFormat.KEY_ROTATION)
        } else if (mime.startsWith("audio/") && audioTrack < 0) {
          audioTrack = i; audioMime = mime
          if (f.containsKey(MediaFormat.KEY_DURATION)) audioDurationUs = f.getLong(MediaFormat.KEY_DURATION)
        }
      }

      var retrieverError: String? = null
      try { retriever.setDataSource(file.absolutePath) } catch (e: Throwable) {
        retrieverError = "${e.javaClass.simpleName}: ${e.message ?: "unknown"}"
      }
      val rotation = if (retrieverError == null)
        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: formatRotation
      else formatRotation
      val containerMs = if (retrieverError == null)
        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L else 0L

      // Walk every video sample header (no decoding): timestamps, payload size, keyframes.
      val times = ArrayList<Long>()
      var bytes = 0L
      var hasSync = false
      if (videoTrack >= 0) {
        extractor.selectTrack(videoTrack)
        while (true) {
          val t = extractor.sampleTime
          if (t < 0) break
          if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) hasSync = true
          val size = extractor.sampleSize
          if (size > 0) bytes += size
          times += t
          if (!extractor.advance()) break
        }
      }
      val sampleTimes = times.toLongArray()
      val videoMs = if (videoDurationUs > 0L) videoDurationUs / 1000L else containerMs

      val frames = ArrayList<FrameProbe>()
      if (sampleFrames && retrieverError == null && videoTrack >= 0 && sampleTimes.isNotEmpty()) {
        val sorted = sampleTimes.sortedArray()
        fun grab(role: FrameRole, us: Long): FrameProbe = FrameProbe(role, us, decodeStats(retriever, us))
        frames += grab(FrameRole.FIRST, sorted.first())
        frames += grab(FrameRole.MIDDLE, sorted[sorted.size / 2])
        var last = grab(FrameRole.LAST, sorted.last())
        // Some retrievers return null for the exact final timestamp; accept the sample just before it.
        if (!last.decoded && sorted.size >= 2) last = grab(FrameRole.LAST, sorted[sorted.size - 2])
        frames += last
        // All key frames black? Look at more of the clip before deciding (fade-ins, dark intros).
        if (frames.mapNotNull { it.stats }.let { it.isNotEmpty() && it.all { s -> s.isBlack } }) {
          for (i in 1..EXTRA_SAMPLES) {
            val idx = (sorted.size * i / (EXTRA_SAMPLES + 1)).coerceIn(0, sorted.size - 1)
            frames += grab(FrameRole.EXTRA, sorted[idx])
          }
        }
      }

      return ExportContentProbe(
        fileBytes = fileBytes,
        containerReadable = retrieverError == null,
        containerError = retrieverError,
        boxes = boxes,
        hasVideoTrack = videoTrack >= 0, hasAudioTrack = audioTrack >= 0,
        videoMime = videoMime, audioMime = audioMime,
        width = w, height = h,
        videoDurationMs = videoMs,
        audioDurationMs = audioDurationUs / 1000L,
        containerDurationMs = containerMs,
        rotationDegrees = rotation,
        sampleTimesUs = sampleTimes, sampleBytes = bytes, hasSyncSample = hasSync,
        frameRate = fps, frames = frames, pipelineFailure = pipelineFailure
      )
    } finally {
      try { retriever.release() } catch (_: Throwable) {}
      try { extractor.release() } catch (_: Throwable) {}
    }
  }

  /** Fully decodes the frame at [timeUs] (OPTION_CLOSEST, not the sync-frame shortcut) and measures it. */
  private fun decodeStats(retriever: MediaMetadataRetriever, timeUs: Long): FrameAnalyzer.Stats? {
    val bmp = try {
      retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
    } catch (_: Throwable) { null } ?: return null
    return try {
      val bw = bmp.width; val bh = bmp.height
      if (bw <= 0 || bh <= 0) FrameAnalyzer.Stats(0.0, 0, 0.0, 0)
      else {
        val px = IntArray(GRID * GRID)
        for (gy in 0 until GRID) for (gx in 0 until GRID) {
          px[gy * GRID + gx] = bmp.getPixel(
            ((gx + 0.5f) / GRID * bw).toInt().coerceIn(0, bw - 1),
            ((gy + 0.5f) / GRID * bh).toInt().coerceIn(0, bh - 1)
          )
        }
        FrameAnalyzer.analyze(px)
      }
    } finally {
      try { bmp.recycle() } catch (_: Throwable) {}
    }
  }
}

enum class ProfessionalExportStage { PREPARING, DECODING, RENDERING, ENCODING_VIDEO, MIXING_AUDIO, MUXING, VERIFYING, COMPLETED, FAILED, CANCELLED }
data class ProfessionalExportProgress(
  val stage: ProfessionalExportStage = ProfessionalExportStage.PREPARING,
  val fraction: Float = 0f,
  val renderedDurationMs: Long = 0L,
  val estimatedRemainingMs: Long? = null,
  val message: String = "Preparing export",
  val currentFrame: Long = 0L,
  val totalFrames: Long = 0L,
  val encodeFps: Float = 0f,
  /**
   * Pipeline stage this value describes ([ExportPhase]). The panel shows [ExportPhase.label] next to
   * the ring, so a stalled export names the stage it is stuck in instead of only its frame count -
   * the previous release had no way to say anything about the stages before frame 0, which all read
   * as the 5 % pre-roll floor (see [ExportProgressModel]).
   */
  val phase: ExportPhase = ExportPhase.PREPARING,
  /** Progress inside [phase] (0..1); only the PCM mix and the frame stage report one. */
  val phaseFraction: Float = 0f,
  /** Wall-clock time since this export started (drives the "Elapsed" line in the panel). */
  val elapsedMs: Long = 0L,
  /** Name of the codec the current attempt actually opened (null until the encoder is up). */
  val encoderName: String? = null,
  /**
   * The honest encoding path: true = hardware (vendor) codec, false = software fallback, null =
   * not known yet. The UI must never claim hardware acceleration from this being absent.
   */
  val encoderHardware: Boolean? = null,
  /** Encoder plan size actually being encoded (what the file will really contain). */
  val plannedWidth: Int = 0,
  val plannedHeight: Int = 0,
  /** True when the encoder plan had to move off the requested size/fps (capability fallback). */
  val planDegraded: Boolean = false,
  /** Device thermal status ([ThermalStatus] constants) at the last progress tick. */
  val thermalStatus: Int = 0
)

// `ExportProgressMapping` (the frame->ring formula the previous release used) now lives in
// ExportProgressModel.kt, which owns the whole mapping including the pre-roll stages.

/**
 * Orchestrates one export through the single authoritative pipeline ([AsyncFramePipelineEngine]), then
 * validates the produced file. There is no secondary renderer: if the pipeline (including its encoder
 * fallback ladder) cannot produce a valid video, the export FAILS with a clear message.
 */
class ProfessionalExportEngine(private val context: Context) {
  private val tag = "ProfessionalExportEngine"
  private val _progress = MutableStateFlow(ProfessionalExportProgress())
  val progress: StateFlow<ProfessionalExportProgress> = _progress.asStateFlow()
  @Volatile private var cancelled = false
  @Volatile private var activePipeline: AsyncFramePipelineEngine? = null
  @Volatile private var lastProgressLogMs = 0L
  @Volatile private var lastThermalLogMs = 0L
  /** EX-01: accurate status of the last run's verification ("unverified - device timeout"). */
  @Volatile
  var lastVerificationNotice: String? = null
    private set
  // Class-level re-entrancy guard: every export() call used to build a brand-new pipeline, so the
  // pipeline's own "already running" CAS never fired for a second concurrent startExport.
  // Extracted into [ExportSessionGuard] so the single-session contract is unit-tested on its own.
  // internal: the session-regression test pre-occupies it to simulate a concurrent second export.
  internal val exportSession = ExportSessionGuard()

  /** Test/diagnostics visibility of the running session's cancel flag (regression-tested order). */
  internal val isCancelledForTest: Boolean get() = cancelled

  fun cancel() {
    cancelled = true
    activePipeline?.cancel()
  }

  /** Clears a previous run's progress so a new export never flashes the stale "100% / completed". */
  fun resetProgress() {
    _progress.value = ProfessionalExportProgress()
  }

  suspend fun export(
    projectName: String,
    timeline: Timeline,
    config: ExportConfig,
    outputFile: File,
    requireAudio: Boolean = true,
    shouldCancel: () -> Boolean = { false },
    isPaused: () -> Boolean = { false }
  ): Result<File> = withContext(Dispatchers.IO) {
    // Single-session CAS FIRST. The session state below is reset only AFTER this call owns the
    // session: the old order (reset before the CAS) let a duplicate startExport CLEAR the running
    // session's cancel flag, so the active export became uncancellable and ran to completion
    // against a cancelled UI.
    if (!exportSession.tryBegin()) {
      return@withContext Result.failure(
        IllegalStateException("An export is already running. Wait for it to finish or cancel it first.")
      )
    }
    try {
      cancelled = false
      activePipeline = null
      ExportThermalGate.attach(context)
      _progress.value = ProfessionalExportProgress(message = "Checking device encoder capabilities")
      val dimensions = ExportDimensionResolver.resolve(config.resolution, timeline.aspectRatio)
      val capability = ProfessionalCodecCapabilities.inspect(config, dimensions)
      if (!capability.requestedSupported) {
        Log.w(tag, "Capability check warning: ${capability.reason}. The pipeline will try its encoder fallbacks.")
      }
      coroutineContext.ensureActive()
      checkCancelled()

      val plan = ExportRenderPlanner.build(timeline, config)
      if (plan.durationMs <= 0L || plan.totalFrames <= 0L) {
        return@withContext Result.failure(IllegalArgumentException("Timeline contains no renderable duration."))
      }
      _progress.value = ProfessionalExportProgress(
        ProfessionalExportStage.PREPARING,
        ExportProgressModel.FLOOR_FRACTION,
        message = "Prepared ${plan.totalFrames} deterministic output frames",
        totalFrames = plan.totalFrames,
        phase = ExportPhase.PREPARING
      )

      val hasAudio = AudioExportProcessor(context).hasActiveAudio(timeline)
      val pipeline = AsyncFramePipelineEngine(context)
      activePipeline = pipeline

      val renderStartMs = System.currentTimeMillis()
      val rendered: File = coroutineScope {
        val progressJob = launch(Dispatchers.Default) {
          // Monotonic clamp: a retry attempt resets the pipeline's frame counters, so the raw
          // mapping walks backwards (75% -> 5%). Holding the highest fraction shown keeps the
          // ring steady through a retry instead of jumping back to the pre-roll floor.
          var reportedMax = 0f
          while (isActive) {
            if (shouldCancel()) this@ProfessionalExportEngine.cancel()
            val total = pipeline.plannedTotalFrames.takeIf { it > 0L } ?: plan.totalFrames
            val encoded = pipeline.metrics.encodedFrames.get()
            val submitted = pipeline.metrics.gpuFrames.get()
            // Encoder output can lag submitted frames by seconds; count submitted work so the
            // ring is not stuck at 5% while the GPU pipeline is already rendering.
            val done = max(encoded, submitted)
            // Which stage the pipeline is in right now. Without this the panel could only ever show
            // the frame formula, so every pre-roll stage was indistinguishable from "rendering but no
            // frame yet" - all of them read 5 % (see [ExportPhase]).
            // [AsyncFramePipelineEngine.reportedPhase], not [AsyncFramePipelineEngine.currentPhase]:
            // while the PCM mix is still producing chunks before the first frame, the audio path is
            // the only one with visible progress, so the mix stage is what the panel names.
            val phase = pipeline.reportedPhase
            val phaseFraction = pipeline.reportedPhaseFraction
            // One mapping for every phase. The mix stays inside its pre-roll slice, so the mapping
            // itself is monotonic across phase changes (see [ExportProgressModel.overall]) - the
            // reported "Audio Mixing 45 % -> 4 %" regression was a special mix band (5 %..40 %)
            // handing over to a frame band that restarts at 5 %, which this no longer has.
            val mappedRaw = ExportProgressModel.overall(phase, phaseFraction, done, total)
            // Global monotonic clamp for the whole export: hold the highest fraction shown so far.
            // It keeps the ring steady through a retry attempt (fresh frame counters would walk it
            // back to the pre-roll floor) and through any residual phase hand-off. "Never reset
            // progress when a phase changes" is a hard requirement of the export contract.
            val mapped = max(mappedRaw, reportedMax)
            reportedMax = mapped
            val fps = pipeline.activePlan?.fps ?: plan.frameRate
            val renderedMs = ((done.toDouble() / max(1, fps)) * 1000L).toLong()
            val wallMs = (System.currentTimeMillis() - renderStartMs).coerceAtLeast(1L)
            val encodeFps = if (wallMs > 0L) (done.toFloat() * 1000f / wallMs.toFloat()) else 0f
            val remainingFrames = (total - done).coerceAtLeast(0L)
            // An ETA exists only while frames are really being produced: during the pre-roll the
            // honest answer is the stage name, not "Finalizing..." - which is what the reported panel
            // showed for the whole twenty minutes it was stuck.
            val etaMs = if (phase.isFrameStage && encodeFps > 0.05f) {
              ((remainingFrames / encodeFps) * 1000f).toLong()
            } else {
              null
            }
            // Honest pipeline facts for the panel: what is really encoding, at what size, and is
            // the device throttling. All read from the live attempt, so a retry attempt's fallback
            // encoder/size replaces the previous one on the next tick.
            val activePlanNow = pipeline.activePlan
            val thermalNow = ExportThermalGate.currentStatus()
            if (ExportThermalPolicy.isThrottling(thermalNow)) {
              // At most one warning line every 5 s: the tick runs every 200 ms and the device log
              // of a long export would otherwise drown in thermal lines.
              val nowForThermal = System.currentTimeMillis()
              if (nowForThermal - lastThermalLogMs >= 5_000L) {
                lastThermalLogMs = nowForThermal
                Log.w(tag, "Thermal throttling during export: status=${ExportThermalGate.describe} " +
                  "prefetchAllowed=${ExportThermalGate.prefetchAllowed} yieldMs=${ExportThermalGate.renderLoopYieldMs}")
              }
            }
            _progress.value = ProfessionalExportProgress(
              stage = phase.toExportStage(),
              fraction = mapped,
              renderedDurationMs = renderedMs,
              estimatedRemainingMs = etaMs,
              message = ExportProgressModel.message(phase, phaseFraction, done, total, encodeFps),
              currentFrame = done,
              totalFrames = total,
              encodeFps = encodeFps,
              phase = phase,
              phaseFraction = phaseFraction,
              elapsedMs = wallMs,
              encoderName = pipeline.activeEncoderName,
              encoderHardware = pipeline.activeEncoderHardware,
              plannedWidth = activePlanNow?.width ?: 0,
              plannedHeight = activePlanNow?.height ?: 0,
              planDegraded = activePlanNow?.isDegraded ?: false,
              thermalStatus = thermalNow
            )
            // One heartbeat line every 5 s: an export that is alive keeps writing them, so the device
            // log of a stalled export ends with the line that says where it stopped.
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastProgressLogMs >= 5_000L) {
              lastProgressLogMs = nowMs
              ExportDiagnostics.heartbeat(
                phase = phase,
                phasePercent = (phaseFraction.coerceIn(0f, 1f) * 100f).toInt(),
                framesSubmitted = submitted,
                framesEncoded = encoded,
                framesTotal = total,
                elapsedMs = nowMs - renderStartMs,
                fps = encodeFps
              )
            }
            delay(200L)
          }
        }
        try {
          pipeline.export(timeline, config, outputFile, isPaused = isPaused)
        } finally {
          progressJob.cancel()
        }
      }
      checkCancelled()

      val validateStartMs = System.currentTimeMillis()
      _progress.value = ProfessionalExportProgress(ProfessionalExportStage.VERIFYING, 0.96f, plan.durationMs, message = "Verifying exported video integrity...")
      val encoded = pipeline.activePlan?.let { it.width to it.height } ?: dimensions
      // 1080p and below must match the requested canvas exactly; 2K/4K may use a capability fallback size.
      val expectedDims = if (max(dimensions.first, dimensions.second) <= 1920) dimensions else encoded
      // EX-01: verification runs inside a DEADLINE. The probe walks every sample header and issues
      // vendor MediaMetadataRetriever/MediaCodec calls that have no timeout of their own - when a
      // device wedges in one of them, the old unbounded call froze the panel on "Verifying..."
      // forever AFTER a fully successful render. The budget scales with output length/resolution.
      val verifyBudgetMs = (
        90_000L +
        (plan.durationMs / 60_000L).coerceAtMost(120L) * 1_000L +
        (if (max(expectedDims.first, expectedDims.second) >= 2160) 60_000L else 0L)
      ).coerceAtMost(300_000L)
      val validation = runBoundedVerification(verifyBudgetMs) {
        ExportValidator.validate(rendered, config, plan.durationMs, requireAudio && hasAudio, expectedDims,
          hiddenStackCanvas = com.example.engine.layers.LayerOrdering.hiddenStackCanvas(timeline))
      } ?: run {
        Log.w(tag, "[VALIDATION_TIMEOUT] verification exceeded ${verifyBudgetMs / 1000}s - keeping the muxed file as unverified")
        lastVerificationNotice = "Video saved, but integrity verification timed out on this device - the file was kept without a verification verdict."
        ExportValidationResult(
          valid = true, message = "Unverified (verification timed out after ${verifyBudgetMs / 1000}s)",
          verificationTimedOut = true
        )
      }
      Log.i(tag, "[VALIDATION_RESULT] valid=${validation.valid} message=${validation.message} duration=${validation.durationMs}ms videoCodec=${validation.videoCodec} audioCodec=${validation.audioCodec} res=${validation.width}x${validation.height}")
      Log.i(tag, "[EXPORT_TIMING] render=${System.currentTimeMillis() - renderStartMs}ms validation=${System.currentTimeMillis() - validateStartMs}ms")
      if (!validation.valid) {
        // Never hand a broken file to the user as a successful export. The project is untouched, so the user can retry.
        // Keep the pixel evidence with the failure: "black" is otherwise impossible to debug from a file.
        val evidence = if (validation.failure == ExportFailure.ALL_FRAMES_BLACK) {
          ExportValidator.checkDecodedFrames(rendered).detail
        } else {
          "not sampled"
        }
        Log.e(tag, "Export validation FAILED [${validation.failure}]: ${validation.message} (${rendered.length()} bytes). Frames: $evidence. Rejecting output.")
        try { rendered.delete() } catch (_: Exception) {}
        _progress.value = ProfessionalExportProgress(
          ProfessionalExportStage.FAILED, 0f, plan.durationMs,
          message = "Export failed verification: ${validation.message}"
        )
        return@withContext Result.failure(IllegalStateException("Exported video failed verification: ${validation.message}"))
      }
      if (!validation.verificationTimedOut) {
        lastVerificationNotice = null
      }
      checkCancelled()

      Log.i(tag, "[EXPORT_COMPLETE] path=${rendered.absolutePath} sizeBytes=${rendered.length()}")
      _progress.value = ProfessionalExportProgress(ProfessionalExportStage.COMPLETED, 1f, plan.durationMs, message = "Export completed successfully!")
      Result.success(rendered)
    } catch (e: CancellationException) {
      activePipeline?.cancel()
      activePipeline = null
      outputFile.delete()
      _progress.value = ProfessionalExportProgress(ProfessionalExportStage.CANCELLED, 0f, message = "Export cancelled")
      throw e
    } catch (t: Throwable) {
      activePipeline?.cancel()
      activePipeline = null
      outputFile.delete()
      Log.e(tag, "Export failed", t)
      _progress.value = ProfessionalExportProgress(ProfessionalExportStage.FAILED, 0f, message = t.message ?: "Export failed")
      Result.failure(t)
    } finally {
      activePipeline = null
      // EX-01/Session guard: ownership is released exactly once, no matter how the attempt ended.
      exportSession.finish()
      ExportThermalGate.detach()
    }
  }

  /** Maps the pipeline's phase onto the coarser UI stage enum (kept for existing callers/UI). */
  private fun ExportPhase.toExportStage(): ProfessionalExportStage = when (this) {
    ExportPhase.RENDERING -> ProfessionalExportStage.ENCODING_VIDEO
    ExportPhase.MIXING_AUDIO -> ProfessionalExportStage.MIXING_AUDIO
    ExportPhase.OPENING_MUXER, ExportPhase.FINALISING -> ProfessionalExportStage.MUXING
    ExportPhase.VERIFYING -> ProfessionalExportStage.VERIFYING
    else -> ProfessionalExportStage.PREPARING
  }

  private fun checkCancelled() {
    if (cancelled) throw CancellationException("Export cancelled")
  }

  /**
   * EX-01: runs the verification probe on its own daemon thread with a hard deadline. On timeout
   * the worker is abandoned (vendor calls are not interruptible) and null is returned so the
   * caller can keep the muxed file with an accurate unverified status instead of freezing forever
   * or deleting a good file.
   */
  private fun <T> runBoundedVerification(timeoutMs: Long, block: () -> T): T? {
    val executor = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
      Thread(runnable, "AH-Export-Verify").apply { isDaemon = true }
    }
    return try {
      val future = executor.submit(java.util.concurrent.Callable { block() })
      try {
        future.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
      } catch (_: java.util.concurrent.TimeoutException) {
        future.cancel(true)
        null
      } catch (e: java.util.concurrent.ExecutionException) {
        throw (e.cause ?: e)
      }
    } finally {
      executor.shutdown()
    }
  }
}
