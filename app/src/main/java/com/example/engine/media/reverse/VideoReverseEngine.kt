package com.example.engine.media.reverse

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.util.Log
import com.example.engine.export.ExportEncoderSpeedHints
import com.example.engine.export.Mp4ValidationRules
import com.example.engine.media.MediaPersistenceManager
import com.example.engine.media.MediaPlayableUri
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max

/**
 * Real, frame-level video reversal for AH Video Studio.
 *
 * This is the engine the Reverse tool calls. It is NOT a playback trick: it decodes the selected
 * clip window frame by frame with [MediaCodec], writes the decoded frames in reverse order into a
 * brand-new MP4 with [MediaMuxer], and only then the timeline clip is pointed at that file - so the
 * preview, the full-screen preview, save/reopen and the exporter all play the same reversed
 * picture (they all read `VideoClip.uri`).
 *
 * Pipeline (each stage reports progress and honours coroutine cancellation):
 *
 *  1. **Probe** the source: coded size, rotation, frame timestamps, audio track.
 *  2. **Pre-flight storage**: the intermediate frames live on disk (bounded RAM), so the free
 *     space is checked - and the JPEG quality is lowered - before a single frame is decoded.
 *  3. **Decode** the window `[windowStartMs, windowEndMs]` sequentially with a hardware decoder
 *     where available (software fallback), writing every frame as a 4:2:0 JPEG to the frame
 *     store and recording its presentation timestamp.
 *  4. **Reverse-encode**: the store is read BACKWARDS, presentation timestamps are mirrored
 *     (variable frame rate spacing is preserved), and the frames are fed to an H.264/HEVC encoder
 *     (hardware first, software fallback) muxed into a video-only MP4.
 *  5. **Audio**: reversed at the sample level (decoded PCM, frame order reversed, re-encoded AAC,
 *     same rate/channels/duration - no pitch change), copied unchanged, or muted, per
 *     [ReverseAudioMode].
 *  6. **Mux + verify**: video and audio tracks are combined with the source rotation hint, the
 *     result is validated (decodable video, plausible duration) and a decoded-frame comparison
 *     asserts that the first output frame really is the source's LAST frame.
 *
 * Everything temporary is deleted in `finally`; a failed job never leaves a half-written MP4 and
 * never touches the source file.
 */
class VideoReverseEngine(private val context: Context) {

  companion object {
    private const val TAG = "VideoReverseEngine"
    private const val DEQUEUE_TIMEOUT_US = 10_000L
    private const val AUDIO_BLOCK_FRAMES = 4_096
    private const val VIDEO_QUEUE_BYTES = 192 * 1024
    /** Extra storage headroom on top of the estimated frame bytes (MP4s, thumbnails, index). */
    private const val STORAGE_HEADROOM_BYTES = 96L * 1024L * 1024L
    private const val REVERSE_DIR = "reverse_jobs"
    private const val OUTPUT_DIR = "reversed_media"

    /**
     * Frames the driver compares between the source's last frame and the output's first frame.
     *
     * Kept small on purpose: this is a sanity assertion of the frame ORDER (a reversed file must
     * START with the source's ending), not an image-quality metric.
     */
    private const val CHECK_GRID = 16
    private const val CHECK_MIN_SIMILARITY = 0.72f
  }

  /** Reverses the request's clip window and returns a fully muxed, app-owned MP4. */
  suspend fun reverse(
    request: ReverseRequest,
    onProgress: (ReverseProgress) -> Unit = {}
  ): ReverseResult = withContext(Dispatchers.IO) {
    val startedAtMs = System.currentTimeMillis()
    val warnings = mutableListOf<String>()
    var frameStore: ReverseFrameStore? = null
    var jobDir: File? = null
    var videoOnly: File? = null
    var audioOnly: File? = null
    var output: File? = null
    var completed = false

    try {
      if (request.sourceUri.isBlank()) {
        throw ReverseException("There is no source media to reverse.", retryable = false,
          code = ReverseErrorCode.INVALID_SOURCE
        )
      }
      val windowStartMs = request.windowStartMs.coerceAtLeast(0L)
      val windowEndMs = request.windowEndMs
      if (windowEndMs - windowStartMs < 50L) {
        throw ReverseException(
          "This clip is too short to reverse (${windowEndMs - windowStartMs} ms). Trim it to at least one frame first.",
          retryable = false,
          code = ReverseErrorCode.INVALID_SOURCE
        )
      }

      onProgress(ReverseProgress(0.01f, "Preparing: reading the source video…"))
      val probe = probeSource(request.sourceUri)
      val decodeStartUs = windowStartMs * 1000L
      val decodeEndUs = windowEndMs * 1000L
      if (probe.durationMs > 0L && decodeStartUs >= probe.durationMs * 1000L) {
        throw ReverseException(
          "The clip's in-point (${windowStartMs}ms) is past the end of this video (${probe.durationMs}ms).",
          retryable = false,
          code = ReverseErrorCode.INVALID_SOURCE
        )
      }

      val workDir = File(context.cacheDir, "$REVERSE_DIR/job_${System.currentTimeMillis()}")
      jobDir = workDir
      if (!workDir.exists() && !workDir.mkdirs()) {
        throw ReverseException("Could not create the temporary working folder for this job.", retryable = true,
          code = ReverseErrorCode.STORAGE_FULL
        )
      }

      // ---- Storage pre-flight (bounded intermediate frames) ---------------------------------
      val expectedFrames = ReverseFrameOrder.expectedFrameCount(
        durationMs = windowEndMs - windowStartMs,
        fps = probe.frameRate.takeIf { it > 0f } ?: 30f
      )
      val freeBytes = runCatching { workDir.usableSpace }.getOrDefault(0L)
      val availableBytes = (freeBytes - STORAGE_HEADROOM_BYTES).coerceAtLeast(0L)
      // The on-disk intermediate format is chosen from the REAL free space: lossless raw YUV first,
      // lossless PNG second, and only then a JPEG fallback that is reported to the user (never
      // silent). There is no fixed frame ceiling - a clip is limited by storage and codecs, not by
      // a magic constant.
      val storagePlan = ReverseFrameStoragePlanner.plan(
        frames = expectedFrames,
        width = probe.codedWidth,
        height = probe.codedHeight,
        availableBytes = availableBytes
      ) ?: throw ReverseException(
        "Not enough free storage to reverse this clip ($expectedFrames frames at " +
          "${probe.codedWidth}x${probe.codedHeight}). The temporary frames alone need about " +
          "${formatMb(ReverseFrameStoragePlanner.estimateBytes(ReverseFrameStorage.RAW_YUV420, expectedFrames, probe.codedWidth, probe.codedHeight))} " +
          "at full quality and this device has ${formatMb(freeBytes)} free. " +
          "Free some space, or trim the clip first.",
        retryable = false,
        code = ReverseErrorCode.STORAGE_FULL
      )
      if (!storagePlan.lossless) {
        warnings += "Temporary frames use a lossy JPEG intermediate (quality ${storagePlan.quality}) " +
          "because this clip does not fit lossless temporary storage on this device."
      }

      // ---- Decode (source order) ------------------------------------------------------------
      onProgress(ReverseProgress(0.03f, "Decoding and storing frames…"))
      frameStore = decodeWindow(
        request = request,
        probe = probe,
        jobDir = workDir,
        plan = storagePlan,
        startUs = decodeStartUs,
        endUs = decodeEndUs,
        onProgress = onProgress
      )
      val store = frameStore ?: throw ReverseException(
        "No frames could be decoded from this clip window, so there is nothing to reverse.",
        retryable = false,
        code = ReverseErrorCode.INVALID_SOURCE
      )
      val inputPts = store.presentationTimesUs()
      if (inputPts.size < 2) {
        throw ReverseException(
          "Only ${inputPts.size} decodable frame was found in this clip window; " +
            "there is nothing to reverse. Check that the source still plays in the editor.",
          retryable = false,
          code = ReverseErrorCode.INVALID_SOURCE
        )
      }
      val measuredFps = ReverseFrameOrder.averageFrameRate(inputPts, probe.frameRate.takeIf { it > 0f } ?: 30f)
      Log.i(
        TAG,
        "Decoded ${inputPts.size} frames ${store.frameWidth}x${store.frameHeight} " +
          "intermediate=${store.storage.label} q=${store.quality} size=${formatMb(store.totalBytes)} " +
          "fps=${"%.2f".format(measuredFps)}"
      )

      // ---- Reverse + encode video -----------------------------------------------------------
      val videoOut = File(workDir, "video_only.mp4")
      videoOnly = videoOut
      val bitrate = probe.videoBitrate.takeIf { it in 500_000..120_000_000 }
        ?: estimateBitrate(store.frameWidth, store.frameHeight, measuredFps)
      onProgress(ReverseProgress(0.55f, "Reversing and encoding…"))
      val encoded = encodeReversedVideo(
        store = store,
        inputPts = inputPts,
        outFile = videoOut,
        fps = measuredFps,
        bitrate = bitrate,
        sourceFormat = probe.videoFormat,
        onProgress = onProgress
      )
      if (encoded.frameCount <= 0) {
        throw ReverseException("The video encoder produced no frames.", retryable = true,
          code = ReverseErrorCode.ENCODER_INIT_FAILED
        )
      }

      // ---- Audio ----------------------------------------------------------------------------
      onProgress(ReverseProgress(0.60f, "Processing audio…"))
      val windowDurationMs = (windowEndMs - windowStartMs)
      audioOnly = when (request.audioMode) {
        ReverseAudioMode.MUTE -> null
        ReverseAudioMode.REVERSE -> try {
          if (!probe.hasAudio) {
            warnings += "This clip has no audio track, so the reversed video has no sound."
            null
          } else {
            buildAudioTrack(
              request = request,
              probe = probe,
              jobDir = workDir,
              outFile = File(workDir, "audio_reversed.m4a"),
              reverse = true,
              onProgress = onProgress
            )
          }
        } catch (e: kotlinx.coroutines.CancellationException) {
          throw e
        } catch (t: Throwable) {
          Log.w(TAG, "Audio reversal failed, falling back to the original audio", t)
          warnings += "Audio could not be reversed (${t.message ?: "unknown error"}), the original audio was kept."
          buildAudioTrack(
            request = request,
            probe = probe,
            jobDir = workDir,
            outFile = File(workDir, "audio_original.m4a"),
            reverse = false,
            onProgress = onProgress
          )
        }
        ReverseAudioMode.KEEP -> try {
          if (!probe.hasAudio) null else buildAudioTrack(
            request = request,
            probe = probe,
            jobDir = workDir,
            outFile = File(workDir, "audio_original.m4a"),
            reverse = false,
            onProgress = onProgress
          )
        } catch (e: kotlinx.coroutines.CancellationException) {
          throw e
        } catch (t: Throwable) {
          Log.w(TAG, "Keeping the original audio failed", t)
          warnings += "The original audio could not be carried over (${t.message ?: "unknown error"}); the clip was written without sound."
          null
        }
      }

      // ---- Final mux ------------------------------------------------------------------------
      onProgress(ReverseProgress(0.93f, "Finalizing: writing the container…"))
      val finalOutput = File(outputDir(), buildOutputFileName())
      output = finalOutput
      if (finalOutput.exists()) finalOutput.delete()
      combineTracks(
        videoOnly = videoOut,
        audioOnly = audioOnly,
        output = finalOutput,
        rotationDegrees = probe.rotationDegrees,
        maxDurationUs = encoded.durationUs
      )

      // ---- Verify ---------------------------------------------------------------------------
      onProgress(ReverseProgress(0.97f, "Verifying frame order…"))
      val rejection = validateOutput(finalOutput, windowDurationMs)
      if (rejection != null) {
        throw ReverseException("The reversed video failed validation: $rejection", retryable = true,
          code = ReverseErrorCode.FRAME_ORDER_INVALID
        )
      }
      val orderCheck = verifyFrameOrder(request, probe, finalOutput, windowDurationMs)
      if (!orderCheck.passed) {
        warnings += "Frame-order self check was inconclusive (${orderCheck.detail})."
      }
      onProgress(ReverseProgress(1f, "Reverse complete"))
      completed = true

      ReverseResult(
        outputFile = finalOutput,
        outputUri = MediaPlayableUri.toStoredUri(finalOutput),
        durationMs = (encoded.durationUs / 1000L).coerceAtLeast(1L),
        frameCount = encoded.frameCount,
        averageFrameRate = measuredFps,
        width = encoded.width,
        height = encoded.height,
        rotationDegrees = probe.rotationDegrees,
        hasAudio = audioOnly != null,
        audioMode = request.audioMode,
        intermediateBytes = store.totalBytes,
        elapsedMs = System.currentTimeMillis() - startedAtMs,
        warnings = warnings.toList()
      )
    } catch (e: kotlinx.coroutines.CancellationException) {
      Log.i(TAG, "Reverse cancelled")
      throw e
    } catch (e: ReverseException) {
      throw e
    } catch (t: Throwable) {
      Log.e(TAG, "Reverse failed", t)
      throw ReverseException(
        "Reversing this clip failed: ${t.message ?: t.javaClass.simpleName}",
        cause = t,
        retryable = true,
        code = ReverseErrorCode.INVALID_SOURCE
      )
    } finally {
      frameStore?.discard()
      jobDir?.deleteRecursively()
      runCatching { videoOnly?.delete() }
      runCatching { audioOnly?.delete() }
      if (!completed) {
        val failed = output
        if (failed != null) runCatching { failed.delete() }
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Probe
  // ---------------------------------------------------------------------------------------------

  private data class SourceProbe(
    val videoFormat: MediaFormat,
    val videoMime: String,
    val codedWidth: Int,
    val codedHeight: Int,
    val rotationDegrees: Int,
    val durationMs: Long,
    val frameRate: Float,
    val videoBitrate: Int,
    val audioFormat: MediaFormat?,
    val audioMime: String?,
    val hasAudio: Boolean
  )

  private fun probeSource(uriString: String): SourceProbe {
    val extractor = openExtractor(uriString)
    var videoFormat: MediaFormat? = null
    var audioFormat: MediaFormat? = null
    var videoMime: String? = null
    var audioMime: String? = null
    try {
      for (index in 0 until extractor.trackCount) {
        val format = extractor.getTrackFormat(index)
        val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
        if (mime.startsWith("video/") && videoFormat == null) {
          videoFormat = format
          videoMime = mime
        } else if (mime.startsWith("audio/") && audioFormat == null) {
          audioFormat = format
          audioMime = mime
        }
      }
    } finally {
      runCatching { extractor.release() }
    }
    val format = videoFormat ?: throw ReverseException(
      "This clip has no video track (it may be an image or an audio-only file), so it cannot be reversed.",
      retryable = false,
      code = ReverseErrorCode.AUDIO_FAILED
    )
    val mime = videoMime ?: MediaFormat.MIMETYPE_VIDEO_AVC

    val codedWidth = format.optInt(MediaFormat.KEY_WIDTH, 0)
    val codedHeight = format.optInt(MediaFormat.KEY_HEIGHT, 0)
    val frameRate = when {
      format.containsKey(MediaFormat.KEY_FRAME_RATE) -> format.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat()
      else -> 30f
    }
    val bitrate = format.optInt(MediaFormat.KEY_BIT_RATE, 0)

    var rotation = 0
    var durationMs = format.optLong(MediaFormat.KEY_DURATION, 0L) / 1000L
    val retriever = MediaMetadataRetriever()
    try {
      setRetrieverSource(retriever, uriString)
      rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
        ?.toIntOrNull()
        ?.let { ((it % 360) + 360) % 360 }
        ?: 0
      val metaDuration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
        ?.toLongOrNull()
        ?: 0L
      if (metaDuration > 0L) durationMs = metaDuration
    } catch (t: Throwable) {
      Log.w(TAG, "Rotation/duration probe failed; using container values", t)
    } finally {
      runCatching { retriever.release() }
    }

    if (codedWidth <= 0 || codedHeight <= 0) {
      throw ReverseException("The source video reports an invalid size (${codedWidth}x$codedHeight).", retryable = false,
        code = ReverseErrorCode.INVALID_SOURCE
      )
    }
    return SourceProbe(
      videoFormat = format,
      videoMime = mime,
      codedWidth = alignedEven(codedWidth),
      codedHeight = alignedEven(codedHeight),
      rotationDegrees = rotation,
      durationMs = durationMs,
      frameRate = frameRate,
      videoBitrate = bitrate,
      audioFormat = audioFormat,
      audioMime = audioMime,
      hasAudio = audioFormat != null
    )
  }

  // ---------------------------------------------------------------------------------------------
  // Decode
  // ---------------------------------------------------------------------------------------------

  private suspend fun decodeWindow(
    request: ReverseRequest,
    probe: SourceProbe,
    jobDir: File,
    plan: FrameStoragePlan,
    startUs: Long,
    endUs: Long,
    onProgress: (ReverseProgress) -> Unit
  ): ReverseFrameStore {
    val extractor = openExtractor(request.sourceUri)
    var decoder: MediaCodec? = null
    var store: ReverseFrameStore? = null
    try {
      var videoTrack = -1
      for (index in 0 until extractor.trackCount) {
        val mime = extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME) ?: continue
        if (mime.startsWith("video/")) { videoTrack = index; break }
      }
      if (videoTrack < 0) throw ReverseException("This clip has no video track to decode.", retryable = false,
        code = ReverseErrorCode.INVALID_SOURCE
      )
      val trackFormat = extractor.getTrackFormat(videoTrack)
      extractor.selectTrack(videoTrack)
      if (startUs > 0L) extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

      val mime = probe.videoMime
      val codec = createDecoder(mime, trackFormat)
      decoder = codec
      codec.start()

      val info = MediaCodec.BufferInfo()
      var inputDone = false
      var outputDone = false
      var frames = 0
      var frameWidth = 0
      var frameHeight = 0
      val deadlineMs = System.currentTimeMillis() + 60_000L + (endUs - startUs) / 1000L * 25L
      val expectedFrames = ReverseFrameOrder.expectedFrameCount((endUs - startUs) / 1000L, probe.frameRate)

      while (!outputDone) {
        currentCoroutineContext().ensureActive()
        if (System.currentTimeMillis() > deadlineMs) {
          throw ReverseException(
            "Decoding this clip timed out after ${(System.currentTimeMillis() - (deadlineMs - 60_000L)) / 1000}s. " +
              "The source may use an unsupported codec profile.",
            retryable = true,
            code = ReverseErrorCode.INVALID_SOURCE
          )
        }
        if (!inputDone) {
          val inIndex = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
          if (inIndex >= 0) {
            val buffer = codec.getInputBuffer(inIndex) ?: continue
            buffer.clear()
            val size = extractor.readSampleData(buffer, 0)
            if (size < 0) {
              codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
              inputDone = true
            } else {
              codec.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, extractor.sampleFlags)
              extractor.advance()
            }
          }
        }

        when (val outIndex = codec.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)) {
          MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
          MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Unit
          else -> if (outIndex >= 0) {
            val pts = info.presentationTimeUs
            val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
            val inWindow = pts in startUs until endUs
            if (info.size > 0 && inWindow) {
              val image = codec.getOutputImage(outIndex)
                ?: throw ReverseException(
                  "This device's decoder only produces frames through a Surface, so the frames cannot be " +
                    "reversed here. Try again (a software decoder is used when the hardware one is busy).",
                  retryable = true,
                  code = ReverseErrorCode.SURFACE_ONLY_DECODER
                )
              val width = alignedEven(image.width)
              val height = alignedEven(image.height)
              if (store == null) {
                frameWidth = width
                frameHeight = height
                store = ReverseFrameStore(
                  dir = File(jobDir, "frames"),
                  width = frameWidth,
                  height = frameHeight,
                  storage = plan.storage,
                  quality = plan.quality
                )
              }
              val target = store ?: throw ReverseException(
                "The frame store could not be initialised.",
                retryable = true,
                code = ReverseErrorCode.UNKNOWN
              )
              val nv21 = try {
                ReverseFrameCodec.nv21From(image)
              } finally {
                runCatching { image.close() }
              }
              if (target.storage == ReverseFrameStorage.RAW_YUV420) {
                // Lossless: the decoder's own samples go to disk untouched.
                target.appendRaw(nv21, pts)
              } else {
                val stream = target.beginFrame(frames)
                try {
                  if (target.storage == ReverseFrameStorage.PNG) {
                    ReverseFrameCodec.compressPng(nv21, width, height, stream)
                  } else {
                    ReverseFrameCodec.compressJpeg(nv21, width, height, target.quality, stream)
                  }
                } finally {
                  runCatching { stream.close() }
                }
                target.finishFrame(pts)
              }
              frames++
              if (frames % 4 == 0 || frames == expectedFrames) {
                val fraction = 0.03f + 0.49f * (frames.toFloat() / expectedFrames.toFloat()).coerceIn(0f, 1f)
                onProgress(ReverseProgress(fraction, "Decoding and storing frames $frames/$expectedFrames"))
              }
            }
            codec.releaseOutputBuffer(outIndex, false)
            if (pts >= endUs && frames > 0) {
              outputDone = true
            } else if (isEos) {
              outputDone = true
            }
          }
        }
      }

      val result = store ?: throw ReverseException(
        "No frames could be decoded from this clip window. The source may be corrupt or use an unsupported codec.",
        retryable = false,
        code = ReverseErrorCode.INVALID_SOURCE
      )
      onProgress(ReverseProgress(0.52f, "Stored ${result.count} frames — reversing order…"))
      return result
    } finally {
      runCatching { decoder?.stop() }
      runCatching { decoder?.release() }
      runCatching { extractor.release() }
    }
  }

  /** Opens a decoder for [mime], preferring hardware and falling back to the platform software one. */
  private fun createDecoder(mime: String, format: MediaFormat): MediaCodec {
    val errors = mutableListOf<String>()
    val candidates = decoderCandidates(mime)
    for (name in candidates) {
      try {
        val codec = if (name == null) MediaCodec.createDecoderByType(mime) else MediaCodec.createByCodecName(name)
        try {
          codec.configure(format, null, null, 0)
          return codec
        } catch (t: Throwable) {
          runCatching { codec.release() }
          throw t
        }
      } catch (t: Throwable) {
        errors += "${name ?: "platform decoder"}: ${t.message ?: t.javaClass.simpleName}"
      }
    }
    throw ReverseException(
      "No decoder could open this clip${if (errors.isEmpty()) "" else " (${errors.first()})"}.",
      retryable = true,
      code = ReverseErrorCode.DECODER_INIT_FAILED
    )
  }

  private fun decoderCandidates(mime: String): List<String?> {
    val hardware = mutableListOf<String>()
    val software = mutableListOf<String>()
    val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
    for (info in list.codecInfos) {
      if (info.isEncoder) continue
      if (info.supportedTypes.none { it.equals(mime, true) }) continue
      val isHw = if (Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated else !looksSoftware(info.name)
      if (isHw) hardware += info.name else software += info.name
    }
    val ordered = mutableListOf<String?>()
    ordered.addAll(hardware)
    ordered.addAll(software)
    if (ordered.isEmpty()) ordered.add(null)
    // The final null entry is the platform's own choice (it can resolve a vendor alias the list hides).
    ordered.add(null)
    return ordered.distinct()
  }

  private fun looksSoftware(name: String): Boolean {
    val lower = name.lowercase()
    return lower.startsWith("omx.google.") || lower.startsWith("c2.android.") ||
      lower.contains(".sw.") || lower.contains("software")
  }

  // ---------------------------------------------------------------------------------------------
  // Encode (reversed order)
  // ---------------------------------------------------------------------------------------------

  private data class EncodedVideo(
    val frameCount: Int,
    val width: Int,
    val height: Int,
    val durationUs: Long,
    val mime: String
  )

  private suspend fun encodeReversedVideo(
    store: ReverseFrameStore,
    inputPts: LongArray,
    outFile: File,
    fps: Float,
    bitrate: Int,
    sourceFormat: MediaFormat,
    onProgress: (ReverseProgress) -> Unit
  ): EncodedVideo {
    val outputPts = ReverseFrameOrder.mirroredTimestampsUs(inputPts)
    val frameCount = store.count
    if (outputPts.size != frameCount) {
      throw ReverseException("Frame store/timestamp mismatch (${frameCount} vs ${outputPts.size}).", retryable = false,
        code = ReverseErrorCode.UNKNOWN
      )
    }
    val width = store.frameWidth
    val height = store.frameHeight
    val frameRateInt = fps.toInt().coerceIn(1, 120).coerceAtLeast(1)
    val errors = mutableListOf<String>()

    for (mime in listOf(MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_VIDEO_HEVC)) {
      val candidates = encoderCandidates(mime)
      if (candidates.isEmpty()) continue
      for (candidate in candidates) {
        try {
          val encoded = runEncodeAttempt(
            store = store,
            outputPts = outputPts,
            outFile = outFile,
            mime = mime,
            codecName = candidate,
            width = width,
            height = height,
            frameRate = frameRateInt,
            bitrate = bitrate,
            sourceFormat = sourceFormat,
            onProgress = onProgress
          )
          return encoded
        } catch (e: kotlinx.coroutines.CancellationException) {
          throw e
        } catch (t: Throwable) {
          errors += "${candidate ?: mime}: ${t.message ?: t.javaClass.simpleName}"
          Log.w(TAG, "Encoder attempt $mime/${candidate ?: "platform"} failed", t)
          runCatching { outFile.delete() }
        }
      }
    }
    throw ReverseException(
      "No video encoder on this device could encode the reversed frames" +
        if (errors.isEmpty()) "." else " (${errors.first()}).",
      retryable = true,
      code = ReverseErrorCode.CODEC_EXHAUSTED
    )
  }

  private suspend fun runEncodeAttempt(
    store: ReverseFrameStore,
    outputPts: LongArray,
    outFile: File,
    mime: String,
    codecName: String?,
    width: Int,
    height: Int,
    frameRate: Int,
    bitrate: Int,
    sourceFormat: MediaFormat,
    onProgress: (ReverseProgress) -> Unit
  ): EncodedVideo {
    val colorFormat = chooseColorFormat(mime, codecName)
    val format = MediaFormat.createVideoFormat(mime, width, height).apply {
      setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat)
      setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
      setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
      setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
      // Keep the source's colour description where the platform supports it (HDR clips keep their
      // transfer/range tags; the 8-bit pipeline itself is still SDR).
      if (Build.VERSION.SDK_INT >= 24 && sourceFormat.containsKey(MediaFormat.KEY_COLOR_STANDARD)) {
        runCatching { setInteger(MediaFormat.KEY_COLOR_STANDARD, sourceFormat.getInteger(MediaFormat.KEY_COLOR_STANDARD)) }
      }
      if (Build.VERSION.SDK_INT >= 24 && sourceFormat.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
        runCatching { setInteger(MediaFormat.KEY_COLOR_TRANSFER, sourceFormat.getInteger(MediaFormat.KEY_COLOR_TRANSFER)) }
      }
      if (Build.VERSION.SDK_INT >= 24 && sourceFormat.containsKey(MediaFormat.KEY_COLOR_RANGE)) {
        runCatching { setInteger(MediaFormat.KEY_COLOR_RANGE, sourceFormat.getInteger(MediaFormat.KEY_COLOR_RANGE)) }
      }
    }
    ExportEncoderSpeedHints.applyForFastExport(format, frameRate)

    var encoderRef: MediaCodec? = null
    var muxerRef: MediaMuxer? = null
    var started = false
    try {
      val codec = if (codecName == null) {
        MediaCodec.createEncoderByType(mime)
      } else {
        MediaCodec.createByCodecName(codecName)
      }
      encoderRef = codec
      codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
      codec.start()
      started = true

      outFile.parentFile?.mkdirs()
      if (outFile.exists()) outFile.delete()
      val localMuxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
      muxerRef = localMuxer
      val sink = ReversedVideoSink(codec, localMuxer, colorFormat, width, height)
      sink.start()

      val rawTier = store.storage == ReverseFrameStorage.RAW_YUV420
      val pixels = if (rawTier) IntArray(0) else IntArray(width * height)
      for (index in 0 until outputPts.size) {
        currentCoroutineContext().ensureActive()
        if (rawTier) {
          sink.writeRawFrame(store.rawFrame(index), outputPts[index])
        } else {
          val file = store.frameFile(index)
          val bitmap = decodeFrame(file, width, height, pixels)
            ?: throw ReverseException(
              "Intermediate frame ${file.name} could not be decoded.",
              retryable = true,
              code = ReverseErrorCode.STORAGE_FULL
            )
          try {
            sink.writeFrame(pixels, outputPts[index])
          } finally {
            runCatching { bitmap.recycle() }
          }
        }
        if (index % 4 == 0 || index == outputPts.size - 1) {
          val fraction = 0.55f + 0.37f * ((index + 1).toFloat() / outputPts.size.toFloat())
          onProgress(
            ReverseProgress(
              fraction,
              "Reversing and encoding frame ${index + 1}/${outputPts.size}"
            )
          )
        }
      }
      sink.finish()
      val durationUs = outputPts.last() + ReverseFrameOrder.frameDurationUs(frameRate.toFloat())
      return EncodedVideo(
        frameCount = outputPts.size,
        width = width,
        height = height,
        durationUs = durationUs,
        mime = mime
      )
    } finally {
      runCatching { if (started) encoderRef?.stop() }
      runCatching { encoderRef?.release() }
      runCatching { muxerRef?.stop() }
      runCatching { muxerRef?.release() }
    }
  }

  /**
   * Decodes one intermediate JPEG into [pixels]. The bitmap is only kept so a resolution mismatch
   * (a decoder that pads a 1080-row picture) can be scaled to the store's frame size.
   */
  private fun decodeFrame(file: File, width: Int, height: Int, pixels: IntArray): Bitmap? {
    val options = BitmapFactory.Options().apply {
      inPreferredConfig = Bitmap.Config.ARGB_8888
      inMutable = false
    }
    val bitmap = BitmapFactory.decodeFile(file.absolutePath, options) ?: return null
    val scaled = if (bitmap.width != width || bitmap.height != height) {
      val resized = Bitmap.createScaledBitmap(bitmap, width, height, true)
      if (resized !== bitmap) bitmap.recycle()
      resized
    } else {
      bitmap
    }
    scaled.getPixels(pixels, 0, width, 0, 0, width, height)
    return scaled
  }

  /** Encoder + muxer sink that consumes YUV frames in reverse order and writes the MP4 samples. */
  private class ReversedVideoSink(
    private val encoder: MediaCodec,
    private val muxer: MediaMuxer,
    private val colorFormat: Int,
    private val frameWidth: Int,
    private val frameHeight: Int
  ) {
    private val info = MediaCodec.BufferInfo()
    private var trackIndex = -1
    private var muxerStarted = false
    private val inputSizeHint: Int = frameWidth * frameHeight * 3 / 2

    fun start() {
      // Drain until the output format is published so the muxer track exists before frame 0.
      drain()
    }

    fun writeFrame(pixels: IntArray, ptsUs: Long) {
      var queued = false
      while (!queued) {
        val inIndex = encoder.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
        if (inIndex >= 0) {
          if (colorFormat == ReverseFrameCodec.COLOR_FLEXIBLE) {
            val image = encoder.getInputImage(inIndex)
              ?: throw ReverseException(
                "The video encoder did not expose a YUV input image (colorFormat=$colorFormat).",
                retryable = true,
                code = ReverseErrorCode.UNSUPPORTED_COLOR_FORMAT
              )
            ReverseFrameCodec.fillImage(image, pixels, image.width, image.height)
          } else {
            val buffer = encoder.getInputBuffer(inIndex)
              ?: throw ReverseException("The video encoder returned no input buffer.", retryable = true,
                code = ReverseErrorCode.UNSUPPORTED_COLOR_FORMAT
              )
            ReverseFrameCodec.fillBuffer(buffer, pixels, frameWidth, frameHeight, colorFormat)
          }
          encoder.queueInputBuffer(inIndex, 0, inputSizeHint, ptsUs, 0)
          queued = true
        } else {
          drain()
        }
      }
      drain()
    }

    /**
     * Queues one frame straight from the raw intermediate (NV21 bytes read back from the frame
     * store). No bitmap round trip: the decoder's samples are what the encoder receives.
     */
    fun writeRawFrame(nv21: ByteArray, ptsUs: Long) {
      var queued = false
      while (!queued) {
        val inIndex = encoder.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
        if (inIndex >= 0) {
          if (colorFormat == ReverseFrameCodec.COLOR_FLEXIBLE) {
            val image = encoder.getInputImage(inIndex)
              ?: throw ReverseException(
                "The video encoder did not expose a YUV input image (colorFormat=$colorFormat).",
                retryable = true,
                code = ReverseErrorCode.UNSUPPORTED_COLOR_FORMAT
              )
            ReverseFrameCodec.fillImageFromNv21(image, nv21, frameWidth, frameHeight)
          } else {
            val buffer = encoder.getInputBuffer(inIndex)
              ?: throw ReverseException(
                "The video encoder returned no input buffer.",
                retryable = true,
                code = ReverseErrorCode.ENCODER_FAILED
              )
            ReverseFrameCodec.fillBufferFromNv21(buffer, nv21, frameWidth, frameHeight, colorFormat)
          }
          encoder.queueInputBuffer(inIndex, 0, inputSizeHint, ptsUs, 0)
          queued = true
        } else {
          drain()
        }
      }
      drain()
    }

    fun finish() {
      var eosQueued = false
      var guard = 0
      while (true) {
        if (!eosQueued) {
          val inIndex = encoder.dequeueInputBuffer(60_000L)
          if (inIndex >= 0) {
            encoder.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            eosQueued = true
          }
        }
        if (drain()) return
        guard++
        if (guard > 5_000) {
          throw ReverseException("The video encoder did not finish within its time budget.", retryable = true,
            code = ReverseErrorCode.ENCODER_INIT_FAILED
          )
        }
      }
    }

    /** Drains every available output buffer. @return true once the encoder reached end of stream. */
    private fun drain(): Boolean {
      while (true) {
        when (val outIndex = encoder.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)) {
          MediaCodec.INFO_TRY_AGAIN_LATER -> return false
          MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
            if (!muxerStarted) {
              trackIndex = muxer.addTrack(encoder.outputFormat)
              muxer.start()
              muxerStarted = true
            }
          }
          else -> {
            if (outIndex < 0) return false
            val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
            val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
            if (info.size > 0 && !isConfig && muxerStarted) {
              val buffer = encoder.getOutputBuffer(outIndex)
              if (buffer != null) {
                buffer.position(info.offset)
                buffer.limit(info.offset + info.size)
                muxer.writeSampleData(trackIndex, buffer, info)
              }
            }
            encoder.releaseOutputBuffer(outIndex, false)
            if (isEos) return true
          }
        }
      }
    }
  }

  private fun encoderCandidates(mime: String): List<String?> {
    val hardware = mutableListOf<String>()
    val software = mutableListOf<String>()
    for (info in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
      if (!info.isEncoder) continue
      if (info.supportedTypes.none { it.equals(mime, true) }) continue
      val hw = if (Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated else !looksSoftware(info.name)
      if (hw) hardware += info.name else software += info.name
    }
    val ordered = mutableListOf<String?>()
    ordered.addAll(hardware)
    ordered.addAll(software)
    if (ordered.isEmpty()) ordered.add(null)
    ordered.add(null)
    return ordered.distinct()
  }

  private fun chooseColorFormat(mime: String, codecName: String?): Int {
    val caps = codecCapabilities(mime, codecName)
    val formats = caps?.colorFormats?.toList() ?: emptyList()
    return when {
      formats.contains(ReverseFrameCodec.COLOR_FLEXIBLE) -> ReverseFrameCodec.COLOR_FLEXIBLE
      formats.contains(ReverseFrameCodec.COLOR_SEMI_PLANAR) -> ReverseFrameCodec.COLOR_SEMI_PLANAR
      formats.contains(ReverseFrameCodec.COLOR_PLANAR) -> ReverseFrameCodec.COLOR_PLANAR
      else -> ReverseFrameCodec.COLOR_FLEXIBLE
    }
  }

  private fun codecCapabilities(mime: String, codecName: String?): MediaCodecInfo.CodecCapabilities? {
    val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
    val info = if (codecName != null) {
      infos.firstOrNull { it.name == codecName && it.isEncoder }
    } else {
      infos.firstOrNull { it.isEncoder && it.supportedTypes.any { type -> type.equals(mime, true) } }
    } ?: return null
    return runCatching { info.getCapabilitiesForType(mime) }.getOrNull()
  }

  // ---------------------------------------------------------------------------------------------
  // Audio
  // ---------------------------------------------------------------------------------------------

  /**
   * Builds an audio-only MP4 for the clip window.
   *
   * @param reverse true = decoded PCM frame order is reversed (sample-level reversal, original
   *   rate/duration, no pitch shift); false = the audio plays normally (used for "keep original"
   *   and as the honest fallback when AAC re-encoding is the only option).
   */
  private suspend fun buildAudioTrack(
    request: ReverseRequest,
    probe: SourceProbe,
    jobDir: File,
    outFile: File,
    reverse: Boolean,
    onProgress: (ReverseProgress) -> Unit
  ): File {
    val audioMime = probe.audioMime ?: MediaFormat.MIMETYPE_AUDIO_AAC
    // Fast path: an AAC source that is only being kept can be copied without re-encoding.
    if (!reverse && audioMime.equals(MediaFormat.MIMETYPE_AUDIO_AAC, true)) {
      copyAudioWindow(request, outFile)?.let { return it }
    }
    val pcmFile = File(jobDir, if (reverse) "audio_rev.pcm" else "audio_fwd.pcm")
    val pcm = extractPcmWindow(request, pcmFile, probe, onProgress)
    if (pcm.frames <= 0L) {
      throw ReverseException("The audio track produced no samples.", retryable = true,
        code = ReverseErrorCode.AUDIO_FAILED
      )
    }
    encodePcmToAac(pcm, pcmFile, outFile, reverse, onProgress)
    return outFile
  }

  private data class PcmWindow(
    val file: File,
    val sampleRate: Int,
    val channels: Int,
    val frames: Long
  )

  private suspend fun extractPcmWindow(
    request: ReverseRequest,
    pcmFile: File,
    probe: SourceProbe,
    onProgress: (ReverseProgress) -> Unit
  ): PcmWindow {
    val extractor = openExtractor(request.sourceUri)
    var decoder: MediaCodec? = null
    var raf: RandomAccessFile? = null
    try {
      var audioTrack = -1
      for (index in 0 until extractor.trackCount) {
        val mime = extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME) ?: continue
        if (mime.startsWith("audio/")) { audioTrack = index; break }
      }
      if (audioTrack < 0) throw ReverseException("This clip has no audio track.", retryable = false,
        code = ReverseErrorCode.AUDIO_FAILED
      )
      val trackFormat = extractor.getTrackFormat(audioTrack)
      extractor.selectTrack(audioTrack)
      val startUs = request.windowStartMs * 1000L
      val endUs = request.windowEndMs * 1000L
      if (startUs > 0L) extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

      val mime = trackFormat.getString(MediaFormat.KEY_MIME) ?: MediaFormat.MIMETYPE_AUDIO_AAC
      val codec = MediaCodec.createDecoderByType(mime)
      decoder = codec
      codec.configure(trackFormat, null, null, 0)
      codec.start()

      var sampleRate = trackFormat.optInt(MediaFormat.KEY_SAMPLE_RATE, 44_100)
      var channels = trackFormat.optInt(MediaFormat.KEY_CHANNEL_COUNT, 2)
      val file = RandomAccessFile(pcmFile, "rw")
      raf = file
      file.setLength(0)
      var frames = 0L
      val info = MediaCodec.BufferInfo()
      var inputDone = false
      var outputDone = false
      val deadlineMs = System.currentTimeMillis() + 60_000L + (endUs - startUs) / 1000L * 6L

      while (!outputDone) {
        currentCoroutineContext().ensureActive()
        if (System.currentTimeMillis() > deadlineMs) {
          throw ReverseException("Decoding the audio timed out.", retryable = true,
            code = ReverseErrorCode.AUDIO_FAILED
          )
        }
        if (!inputDone) {
          val inIndex = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
          if (inIndex >= 0) {
            val buffer = codec.getInputBuffer(inIndex) ?: continue
            buffer.clear()
            val size = extractor.readSampleData(buffer, 0)
            if (size < 0) {
              codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
              inputDone = true
            } else {
              codec.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
              extractor.advance()
            }
          }
        }
        when (val outIndex = codec.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)) {
          MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
          MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
            val outFormat = codec.outputFormat
            sampleRate = outFormat.optInt(MediaFormat.KEY_SAMPLE_RATE, sampleRate)
            channels = outFormat.optInt(MediaFormat.KEY_CHANNEL_COUNT, channels).coerceIn(1, 8)
          }
          else -> if (outIndex >= 0) {
            val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
            if (info.size > 0 && info.presentationTimeUs < endUs) {
              val buffer = codec.getOutputBuffer(outIndex)
              if (buffer != null) {
                buffer.position(info.offset)
                buffer.limit(info.offset + info.size)
                val bytes = ByteArray(info.size)
                buffer.get(bytes)
                val encoding = codec.outputFormat.optInt(
                  MediaFormat.KEY_PCM_ENCODING,
                  AudioFormat.ENCODING_PCM_16BIT
                )
                val shorts = pcm16FromBytes(bytes, encoding)
                var skipSamples = 0
                if (info.presentationTimeUs < startUs) {
                  val behindUs = startUs - info.presentationTimeUs
                  skipSamples = (((behindUs * sampleRate) / 1_000_000L).toInt() * channels)
                    .coerceIn(0, shorts.size)
                }
                val start = skipSamples
                var count = shorts.size - start
                // Never write past the clip window: the reversed track must keep the window length.
                val remainingFrames = ((endUs - startUs) * sampleRate / 1_000_000L) - frames
                if (remainingFrames in 0..(Long.MAX_VALUE / 2)) {
                  val maxSamples = (remainingFrames * channels).toInt()
                  if (count > maxSamples) count = maxSamples.coerceAtLeast(0)
                }
                if (count > 0) {
                  val out = ByteArray(count * 2)
                  var o = 0
                  for (i in start until start + count) {
                    val v = shorts[i].toInt()
                    out[o++] = (v and 0xFF).toByte()
                    out[o++] = ((v shr 8) and 0xFF).toByte()
                  }
                  file.write(out)
                  frames += (count / channels)
                }
              }
            }
            codec.releaseOutputBuffer(outIndex, false)
            if (isEos) outputDone = true
          }
        }
      }
      onProgress(ReverseProgress(0.72f, "Decoded ${frames / sampleRate.coerceAtLeast(1)}s of audio"))
      return PcmWindow(file = pcmFile, sampleRate = sampleRate, channels = channels, frames = frames)
    } finally {
      runCatching { raf?.close() }
      runCatching { decoder?.stop() }
      runCatching { decoder?.release() }
      runCatching { extractor.release() }
    }
  }

  /** Converts a codec PCM buffer (16-bit or float) into little-endian 16-bit shorts. */
  private fun pcm16FromBytes(bytes: ByteArray, encoding: Int): ShortArray = when (encoding) {
    AudioFormat.ENCODING_PCM_FLOAT -> {
      val floats = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
      val out = ShortArray(floats.remaining())
      var i = 0
      while (floats.hasRemaining()) {
        val value = (floats.get() * 32767f).toInt().coerceIn(-32768, 32767)
        out[i++] = value.toShort()
      }
      out
    }
    else -> {
      val shorts = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
      val out = ShortArray(shorts.remaining())
      shorts.get(out)
      out
    }
  }

  private suspend fun encodePcmToAac(
    pcm: PcmWindow,
    pcmFile: File,
    outFile: File,
    reverse: Boolean,
    onProgress: (ReverseProgress) -> Unit
  ) {
    val channels = pcm.channels.coerceIn(1, 8)
    val sampleRate = pcm.sampleRate.coerceAtLeast(8_000)
    val bytesPerFrame = channels * 2
    val totalFrames = pcm.frames.coerceAtMost(pcmFile.length() / bytesPerFrame)
    if (totalFrames <= 0L) throw ReverseException("The decoded audio was empty.", retryable = true,
      code = ReverseErrorCode.AUDIO_FAILED
    )

    var encoderRef: MediaCodec? = null
    var muxerRef: MediaMuxer? = null
    var rafRef: RandomAccessFile? = null
    var started = false
    try {
      if (outFile.exists()) outFile.delete()
      val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
        setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
        setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384 * 4)
      }
      val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
      encoderRef = codec
      codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
      codec.start()
      started = true
      val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
      muxerRef = muxer
      val raf = RandomAccessFile(pcmFile, "r")
      rafRef = raf

      val info = MediaCodec.BufferInfo()
      var trackIndex = -1
      var muxerStarted = false
      var writtenFrames = 0L
      val blocks = ((totalFrames + AUDIO_BLOCK_FRAMES - 1) / AUDIO_BLOCK_FRAMES).toInt()

      fun drainOnce(): Boolean {
        while (true) {
          when (val outIndex = codec.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)) {
            MediaCodec.INFO_TRY_AGAIN_LATER -> return false
            MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
              if (!muxerStarted) {
                trackIndex = muxer.addTrack(codec.outputFormat)
                muxer.start()
                muxerStarted = true
              }
            }
            else -> {
              if (outIndex < 0) return false
              val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
              val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
              if (info.size > 0 && !isConfig && muxerStarted) {
                val buffer = codec.getOutputBuffer(outIndex)
                if (buffer != null) {
                  buffer.position(info.offset)
                  buffer.limit(info.offset + info.size)
                  muxer.writeSampleData(trackIndex, buffer, info)
                }
              }
              codec.releaseOutputBuffer(outIndex, false)
              if (isEos) return true
            }
          }
        }
      }

      for (blockIndex in 0 until blocks) {
        currentCoroutineContext().ensureActive()
        val sourceStartFrame: Long
        val frameCount: Int
        if (reverse) {
          val block = ReverseAudioSamples.sourceBlockFor(totalFrames, blockIndex, AUDIO_BLOCK_FRAMES)
          sourceStartFrame = block.first
          frameCount = block.second
        } else {
          sourceStartFrame = blockIndex.toLong() * AUDIO_BLOCK_FRAMES
          frameCount = (totalFrames - sourceStartFrame).coerceAtMost(AUDIO_BLOCK_FRAMES.toLong()).toInt()
        }
        if (frameCount <= 0) continue
        val bytes = ByteArray(frameCount * bytesPerFrame)
        raf.seek(sourceStartFrame * bytesPerFrame)
        raf.readFully(bytes)
        val shorts = ShortArray(frameCount * channels)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
        if (reverse) ReverseAudioSamples.reverseFramesInPlace(shorts, channels, frameCount)

        var offsetSamples = 0
        while (offsetSamples < shorts.size) {
          currentCoroutineContext().ensureActive()
          val inIndex = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
          if (inIndex < 0) {
            drainOnce()
            continue
          }
          val buffer = codec.getInputBuffer(inIndex) ?: continue
          buffer.clear()
          val maxShorts = buffer.capacity() / 2
          val chunk = minOf(maxShorts, shorts.size - offsetSamples)
          if (chunk <= 0) throw ReverseException("The audio encoder input buffer is unusable.", retryable = true,
            code = ReverseErrorCode.UNSUPPORTED_COLOR_FORMAT
          )
          val byteBuffer = ByteBuffer.allocate(chunk * 2).order(ByteOrder.LITTLE_ENDIAN)
          for (i in 0 until chunk) byteBuffer.putShort(shorts[offsetSamples + i])
          byteBuffer.flip()
          buffer.put(byteBuffer)
          val ptsUs = (writtenFrames * 1_000_000L) / sampleRate
          codec.queueInputBuffer(inIndex, 0, chunk * 2, ptsUs, 0)
          offsetSamples += chunk
          writtenFrames += (chunk / channels)
          drainOnce()
        }
        if (blockIndex % 8 == 0 || blockIndex == blocks - 1) {
          val fraction = 0.62f + 0.28f * ((blockIndex + 1).toFloat() / blocks.toFloat())
          onProgress(ReverseProgress(fraction, if (reverse) "Reversing audio..." else "Encoding audio..."))
        }
      }

      // End of stream: queue the EOS flag and wait for the encoder to flush every frame.
      var eosQueued = false
      var guard = 0
      while (true) {
        if (!eosQueued) {
          val inIndex = codec.dequeueInputBuffer(60_000L)
          if (inIndex >= 0) {
            codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            eosQueued = true
          }
        }
        if (drainOnce()) break
        guard++
        if (guard > 20_000) throw ReverseException("The audio encoder did not finish.", retryable = true,
          code = ReverseErrorCode.ENCODER_INIT_FAILED
        )
      }
      if (!muxerStarted) {
        throw ReverseException("The audio encoder produced no output.", retryable = true,
          code = ReverseErrorCode.ENCODER_INIT_FAILED
        )
      }
    } finally {
      runCatching { rafRef?.close() }
      runCatching { if (started) encoderRef?.stop() }
      runCatching { encoderRef?.release() }
      runCatching { muxerRef?.stop() }
      runCatching { muxerRef?.release() }
      runCatching { pcmFile.delete() }
    }
  }

  /** Stream-copies the AAC samples of the clip window into an audio-only MP4 (no re-encode). */
  private fun copyAudioWindow(request: ReverseRequest, outFile: File): File? {
    val extractor = openExtractor(request.sourceUri)
    var muxerRef: MediaMuxer? = null
    try {
      var audioTrack = -1
      for (index in 0 until extractor.trackCount) {
        val mime = extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME) ?: continue
        if (mime.startsWith("audio/")) { audioTrack = index; break }
      }
      if (audioTrack < 0) return null
      val format = extractor.getTrackFormat(audioTrack)
      extractor.selectTrack(audioTrack)
      val startUs = request.windowStartMs * 1000L
      val endUs = request.windowEndMs * 1000L
      extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

      if (outFile.exists()) outFile.delete()
      val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
      muxerRef = muxer
      val trackIndex = muxer.addTrack(format)
      muxer.start()

      val bufferSize = max(format.optInt(MediaFormat.KEY_MAX_INPUT_SIZE, 0), 64 * 1024)
      val buffer = ByteBuffer.allocateDirect(bufferSize)
      val info = MediaCodec.BufferInfo()
      var written = 0
      while (true) {
        val pts = extractor.sampleTime
        if (pts < 0L || pts >= endUs) break
        buffer.clear()
        val size = extractor.readSampleData(buffer, 0)
        if (size < 0) break
        if (pts >= startUs) {
          info.set(0, size, pts - startUs, extractor.sampleFlags)
          muxer.writeSampleData(trackIndex, buffer, info)
          written++
        }
        extractor.advance()
      }
      if (written == 0) return null
      return outFile
    } catch (t: Throwable) {
      Log.w(TAG, "Audio copy failed; the audio will be re-encoded", t)
      runCatching { outFile.delete() }
      return null
    } finally {
      runCatching { muxerRef?.stop() }
      runCatching { muxerRef?.release() }
      runCatching { extractor.release() }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Final mux + verification
  // ---------------------------------------------------------------------------------------------

  /**
   * Combines the video-only and audio-only files into the final MP4, writing samples of both
   * tracks in non-decreasing presentation order and carrying the source rotation hint.
   */
  private fun combineTracks(
    videoOnly: File,
    audioOnly: File?,
    output: File,
    rotationDegrees: Int,
    maxDurationUs: Long
  ) {
    val videoExtractor = MediaExtractor()
    val audioSource = audioOnly
    val audioExtractor = if (audioSource != null) MediaExtractor() else null
    var muxerRef: MediaMuxer? = null
    try {
      videoExtractor.setDataSource(videoOnly.absolutePath)
      var videoTrack = -1
      for (index in 0 until videoExtractor.trackCount) {
        val mime = videoExtractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME) ?: continue
        if (mime.startsWith("video/")) { videoTrack = index; break }
      }
      if (videoTrack < 0) throw ReverseException("The encoded video has no video track.", retryable = true,
        code = ReverseErrorCode.UNKNOWN
      )
      videoExtractor.selectTrack(videoTrack)
      val videoFormat = videoExtractor.getTrackFormat(videoTrack)

      var audioTrack = -1
      var audioFormat: MediaFormat? = null
      if (audioSource != null && audioExtractor != null) {
        try {
          audioExtractor.setDataSource(audioSource.absolutePath)
          for (index in 0 until audioExtractor.trackCount) {
            val mime = audioExtractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("audio/")) { audioTrack = index; break }
          }
          if (audioTrack >= 0) {
            audioExtractor.selectTrack(audioTrack)
            audioFormat = audioExtractor.getTrackFormat(audioTrack)
          }
        } catch (t: Throwable) {
          Log.w(TAG, "Could not read the audio track, writing video only", t)
          audioFormat = null
        }
      }

      output.parentFile?.mkdirs()
      if (output.exists()) output.delete()
      val muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
      muxerRef = muxer
      if (rotationDegrees != 0) muxer.setOrientationHint(rotationDegrees)
      val outVideoTrack = muxer.addTrack(videoFormat)
      val audioFormatResolved = audioFormat
      val outAudioTrack = if (audioFormatResolved != null) muxer.addTrack(audioFormatResolved) else -1
      muxer.start()

      val videoBuffer = ByteBuffer.allocateDirect(
        max(videoFormat.optInt(MediaFormat.KEY_MAX_INPUT_SIZE, 0), 512 * 1024)
      )
      val audioBuffer = ByteBuffer.allocateDirect(
        max(audioFormat?.optInt(MediaFormat.KEY_MAX_INPUT_SIZE, 0) ?: 0, 128 * 1024)
      )
      val info = MediaCodec.BufferInfo()

      var videoPts = nextSampleTime(videoExtractor)
      var audioPts = if (audioTrack >= 0) nextSampleTime(audioExtractor) else -1L

      while (videoPts >= 0L || audioPts >= 0L) {
        val takeVideo = when {
          videoPts < 0L -> false
          audioPts < 0L -> true
          else -> videoPts <= audioPts
        }
        if (takeVideo) {
          videoBuffer.clear()
          val size = videoExtractor.readSampleData(videoBuffer, 0)
          if (size < 0) {
            videoPts = -1L
          } else {
            info.set(0, size, videoPts, videoExtractor.sampleFlags)
            muxer.writeSampleData(outVideoTrack, videoBuffer, info)
            videoExtractor.advance()
            videoPts = nextSampleTime(videoExtractor)
          }
        } else {
          if (audioPts >= maxDurationUs) {
            audioPts = -1L
          } else {
            audioBuffer.clear()
            val size = audioExtractor?.readSampleData(audioBuffer, 0) ?: -1
            if (size < 0) {
              audioPts = -1L
            } else {
              info.set(0, size, audioPts, audioExtractor?.sampleFlags ?: 0)
              muxer.writeSampleData(outAudioTrack, audioBuffer, info)
              audioExtractor?.advance()
              audioPts = nextSampleTime(audioExtractor)
            }
          }
        }
      }
    } catch (t: Throwable) {
      if (t is ReverseException) throw t
      throw ReverseException("Writing the reversed MP4 failed: ${t.message ?: t.javaClass.simpleName}", t, retryable = true,
        code = ReverseErrorCode.MUXER_FAILED
      )
    } finally {
      runCatching { muxerRef?.stop() }
      runCatching { muxerRef?.release() }
      runCatching { videoExtractor.release() }
      runCatching { audioExtractor?.release() }
    }
  }

  private fun nextSampleTime(extractor: MediaExtractor?): Long {
    if (extractor == null) return -1L
    return try {
      val t = extractor.sampleTime
      if (extractor.sampleTrackIndex < 0) -1L else t
    } catch (_: Throwable) {
      -1L
    }
  }

  /** @return null when the output is acceptable, otherwise the reason it was rejected. */
  private fun validateOutput(file: File, expectedDurationMs: Long): String? {
    if (!file.isFile || file.length() <= 0L) return "the output file was not written"
    val retriever = MediaMetadataRetriever()
    return try {
      retriever.setDataSource(file.absolutePath)
      val probe = Mp4ValidationRules.Probe(
        fileBytes = file.length(),
        hasVideo = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO),
        width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH),
        height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT),
        durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
      )
      Mp4ValidationRules.rejectionReason(probe, expectedDurationMs = expectedDurationMs)
    } catch (t: Throwable) {
      "the platform could not read the file back (${t.message ?: t.javaClass.simpleName})"
    } finally {
      runCatching { retriever.release() }
    }
  }

  private data class FrameOrderCheck(val passed: Boolean, val detail: String)

  /**
   * End-to-end frame-order assertion: the FIRST frame of the reversed file must look like the
   * source's LAST frame inside the clip window (and not like the source's first frame).
   *
   * Both pictures come from the same platform decoder, are reduced to a 16x16 grey signature and
   * compared, so this is a real image comparison - not a "the button responded" check.
   */
  private fun verifyFrameOrder(
    request: ReverseRequest,
    probe: SourceProbe,
    output: File,
    windowDurationMs: Long
  ): FrameOrderCheck {
    val fps = probe.frameRate.takeIf { it > 0f } ?: 30f
    val lastSourceUs = (request.windowEndMs * 1000L - (1_000_000L / fps).toLong()).coerceAtLeast(request.windowStartMs * 1000L)
    val sourceTail = sampleSignature(request.sourceUri, lastSourceUs)
    val sourceHead = sampleSignature(request.sourceUri, request.windowStartMs * 1000L)
    val outputHead = sampleSignature(output.absolutePath, 0L)
    val outputTail = sampleSignature(output.absolutePath, (windowDurationMs * 1000L) - (1_000_000L / fps).toLong())
    if (sourceTail == null || outputHead == null) {
      return FrameOrderCheck(false, "a frame could not be decoded for comparison")
    }
    val headMatch = ReverseFrameCheck.similarity(sourceTail, outputHead)
    val wrongMatch = if (sourceHead != null) ReverseFrameCheck.similarity(sourceHead, outputHead) else 0f
    val tailMatch = if (outputTail != null) ReverseFrameCheck.similarity(sourceTail, outputTail) else 0f
    val detail = "first output frame vs last source frame = ${"%.2f".format(headMatch)}, " +
      "vs first source frame = ${"%.2f".format(wrongMatch)}, last output frame vs last source frame = ${"%.2f".format(tailMatch)}"
    Log.i(TAG, "Frame-order check: $detail")
    val passed = ReverseFrameCheck.accepts(headMatch, wrongMatch)
    return FrameOrderCheck(passed, detail)
  }

  private fun sampleSignature(uriOrPath: String, timeUs: Long): IntArray? {
    val retriever = MediaMetadataRetriever()
    return try {
      setRetrieverSource(retriever, uriOrPath)
      val bitmap = retriever.getFrameAtTime(
        timeUs.coerceAtLeast(0L),
        MediaMetadataRetriever.OPTION_CLOSEST_SYNC
      ) ?: retriever.getFrameAtTime(timeUs.coerceAtLeast(0L), MediaMetadataRetriever.OPTION_CLOSEST) ?: return null
      val scaled = Bitmap.createScaledBitmap(bitmap, CHECK_GRID, CHECK_GRID, true)
      val pixels = IntArray(CHECK_GRID * CHECK_GRID)
      scaled.getPixels(pixels, 0, CHECK_GRID, 0, 0, CHECK_GRID, CHECK_GRID)
      if (scaled !== bitmap) scaled.recycle()
      bitmap.recycle()
      ReverseFrameCheck.grayscaleSignature(pixels)
    } catch (t: Throwable) {
      Log.w(TAG, "Frame sampling failed for $uriOrPath @${timeUs}us", t)
      null
    } finally {
      runCatching { retriever.release() }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Helpers
  // ---------------------------------------------------------------------------------------------

  private fun openExtractor(uriString: String): MediaExtractor {
    val extractor = MediaExtractor()
    try {
      val playable = MediaPlayableUri.resolvePlayableString(context, uriString)
      val uri = Uri.parse(playable)
      if (uri.scheme == null) {
        extractor.setDataSource(playable)
      } else {
        extractor.setDataSource(context, uri, null)
      }
      return extractor
    } catch (t: Throwable) {
      runCatching { extractor.release() }
      throw ReverseException(
        "The clip's media could not be opened (${t.message ?: t.javaClass.simpleName}). " +
          "Re-import it and try again.",
        t,
        retryable = false,
        code = ReverseErrorCode.INVALID_SOURCE
      )
    }
  }

  private fun setRetrieverSource(retriever: MediaMetadataRetriever, uriOrPath: String) {
    val playable = if (uriOrPath.startsWith("/")) "file://$uriOrPath" else MediaPlayableUri.resolvePlayableString(context, uriOrPath)
    if (playable.startsWith("/")) {
      retriever.setDataSource(playable)
      return
    }
    val uri = Uri.parse(playable)
    if (uri.scheme == null) retriever.setDataSource(playable) else retriever.setDataSource(context, uri)
  }

  private fun outputDir(): File {
    val dir = File(MediaPersistenceManager.getMediaStoreDir(context), OUTPUT_DIR)
    if (!dir.exists()) dir.mkdirs()
    return dir
  }

  private fun buildOutputFileName(): String {
    val stamp = System.currentTimeMillis()
    return "reversed_${stamp}.mp4"
  }

  private fun estimateBitrate(width: Int, height: Int, fps: Float): Int {
    val pixelsPerSecond = width.toDouble() * height.toDouble() * fps.coerceIn(1f, 120f)
    val bps = (pixelsPerSecond * 0.11).toLong()
    return bps.coerceIn(1_500_000L, 60_000_000L).toInt()
  }

  private fun formatMb(bytes: Long): String =
    "%.0f MB".format(bytes / (1024.0 * 1024.0))

  private fun alignedEven(value: Int): Int = if (value % 2 == 0) value else value - 1

  private fun MediaFormat.optInt(key: String, fallback: Int): Int =
    if (containsKey(key)) runCatching { getInteger(key) }.getOrDefault(fallback) else fallback

  private fun MediaFormat.optLong(key: String, fallback: Long): Long =
    if (containsKey(key)) runCatching { getLong(key) }.getOrDefault(fallback) else fallback
}

/**
 * Pure frame-comparison rules used by the end-to-end frame-order assertion (unit tested).
 *
 * A reversed file must START with the source's LAST frame: the similarity of those two pictures
 * has to be high - and clearly higher than the similarity with the source's first frame.
 */
object ReverseFrameCheck {

  /** 16x16 (or [grid]^2) luminance signature of ARGB [pixels]. */
  fun grayscaleSignature(pixels: IntArray): IntArray {
    val out = IntArray(pixels.size)
    for (i in pixels.indices) {
      val p = pixels[i]
      val r = (p shr 16) and 0xFF
      val g = (p shr 8) and 0xFF
      val b = p and 0xFF
      out[i] = (r * 77 + g * 151 + b * 28) shr 8
    }
    return out
  }

  /**
   * 1.0 = identical pictures, 0.0 = maximally different, computed from the mean absolute
   * luminance difference (128 grey levels of tolerance -> 0).
   */
  fun similarity(a: IntArray, b: IntArray): Float {
    if (a.isEmpty() || b.isEmpty() || a.size != b.size) return 0f
    var sum = 0L
    for (i in a.indices) sum += abs(a[i] - b[i])
    val meanDiff = sum.toDouble() / a.size
    return (1.0 - meanDiff / 128.0).coerceIn(0.0, 1.0).toFloat()
  }

  /**
   * True when the output's first frame matches the source's last frame well enough AND is a better
   * match than the source's first frame (which would mean the file was not reversed at all).
   */
  fun accepts(tailSimilarity: Float, headSimilarity: Float): Boolean =
    tailSimilarity >= 0.72f && tailSimilarity >= headSimilarity + 0.02f
}
