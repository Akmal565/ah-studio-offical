package com.example.engine.export

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.util.Log
import com.example.domain.model.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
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
    val wallClockMs: Long = 0L,
    /**
     * DISPLAY_NAME of the MediaStore entry the file was published under ("My Video_1234.mp4"),
     * when the export was saved to the device gallery. The Success card shows this instead of the
     * temp/cache file name, which under scoped storage is NOT the name the gallery shows.
     */
    val savedDisplayName: String? = null,
    /** XC-04: non-empty when the video saved successfully but NOT to the public device gallery
     *  (e.g. Android 7-9 without storage permission - file kept in app storage). The Success
     *  card shows this accurate status instead of claiming a gallery save. */
    val galleryNotice: String? = null,
    /** EX-01: non-empty when verification could not finish (device timeout) - the file was kept
     *  but carries NO verification verdict. Always shown, never claimed as "verified". */
    val completionNotice: String? = null
  ) : ExportState()
  data class Error(
    val message: String,
    val failedFrame: Int = 0,
    val failedLayer: String? = null,
    val canRetry: Boolean = true
  ) : ExportState()
}

class VideoExporter(private val context: Context) {

  private val tag = "VideoExporter"

  private val _exportState = MutableStateFlow<ExportState>(ExportState.Idle)
  val exportState: StateFlow<ExportState> = _exportState.asStateFlow()

  @Volatile
  private var isCancelled = false
  @Volatile
  private var isPaused = false

  /** True once the user asked to cancel (UI button) and until the next export begins. */
  fun isCancelRequested(): Boolean = isCancelled

  /** True while the user has export paused (UI button). */
  fun isPauseRequested(): Boolean = isPaused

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

  fun completeExternalExport(file: File, durationMs: Long, wallClockMs: Long = 0L, savedDisplayName: String? = null, galleryNotice: String? = null, completionNotice: String? = null) {
    _exportState.value = ExportState.Success(
      file = file,
      durationMs = durationMs,
      fileSizeBytes = file.length(),
      wallClockMs = wallClockMs,
      savedDisplayName = savedDisplayName,
      galleryNotice = galleryNotice,
      completionNotice = completionNotice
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
   * The user dismissed a TERMINAL export result (Success or Error) — the floating overlay's
   * Done / Close action (export redesign: the export no longer owns a standalone screen).
   *
   * Without this, the in-memory [ExportState.Success] / [ExportState.Error] lived forever: a
   * user who exported video A, edited B and tapped Export again would see A's stale completion
   * card instead of a fresh sheet flow. Reported as "pehli vedio ka complete export page ajata
   * ha" (the first video's complete export page reappears).
   *
   * Clears the terminal UI state back to [ExportState.Idle]. It deliberately does NOT touch
   * [ExportState.Rendering]: a render still running must keep its state so the floating
   * overlay (or the top-bar mini ring) can keep observing it. The exported file on disk and
   * the notification/project-history records are untouched — this only clears the in-memory
   * UI snapshot.
   *
   * Idempotent: a no-op when the state is already non-terminal (Idle/Rendering), so it is safe
   * to call from any path without first checking the current state.
   */
  fun dismissTerminalExportResult() {
    val s = _exportState.value
    if (s is ExportState.Success || s is ExportState.Error) {
      isPaused = false
      _exportState.value = ExportState.Idle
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

  fun release() {
    isCancelled = true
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

  fun getDimensionsForResolution(res: Resolution, aspect: AspectRatio): Pair<Int, Int> =
    ExportDimensionResolver.resolve(res, aspect)
}
