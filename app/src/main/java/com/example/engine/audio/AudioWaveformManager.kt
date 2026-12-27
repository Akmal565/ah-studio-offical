package com.example.engine.audio

import android.content.Context
import android.net.Uri
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.*

/**
 * Classification of audio transient peaks to help users identify rhythm beats,
 * vocal bursts, crest accents, and distortion/clipping warnings.
 */
enum class AudioPeakType {
  BEAT,
  CREST,
  TRANSIENT,
  CLIPPING
}

/**
 * Represents a detected transient peak or rhythm beat in an audio track.
 * Used for visual waveform accents, clipping warnings, and cut/split alignment.
 */
data class AudioPeak(
  val index: Int,
  val timeMs: Long,
  val amplitude: Float,
  val isProminent: Boolean,
  val isClipping: Boolean = amplitude >= 0.95f,
  val peakType: AudioPeakType = when {
    amplitude >= 0.95f -> AudioPeakType.CLIPPING
    amplitude >= 0.82f -> AudioPeakType.CREST
    isProminent -> AudioPeakType.BEAT
    else -> AudioPeakType.TRANSIENT
  }
)

/**
 * Represents a detected silence / quiet interval in an audio track.
 * Used for visual dead-air highlighting, auto-trimming, and voice pause removal.
 */
data class AudioSilenceRegion(
  val startIndex: Int,
  val endIndex: Int,
  val startMs: Long,
  val endMs: Long,
  val durationMs: Long,
  val avgAmplitude: Float
)

/**
 * Detailed audio waveform analysis containing normalized samples, detected peaks,
 * and identified silence intervals.
 */
data class WaveformAnalysis(
  val samples: List<Float>,
  val peaks: List<AudioPeak>,
  val prominentPeaks: List<AudioPeak>,
  val clippingPeaks: List<AudioPeak>,
  val silenceRegions: List<AudioSilenceRegion>,
  val totalSilenceDurationMs: Long,
  val silencePercentage: Float,
  val rmsAverage: Float,
  val maxPeak: Float,
  val minAmplitude: Float
)

/**
 * Manages extraction, synthesis, peak detection, silence analysis, and caching
 * for real-time audio waveform visualizations.
 */
object AudioWaveformManager {

  private const val TAG = "AudioWaveformManager"

  // In-memory bounded cache for fast O(1) waveform lookup during 60fps timeline rendering and scrolling
  private val waveformCache = object : LinkedHashMap<String, List<Float>>(64, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Float>>?): Boolean = size > 64
  }
  private val analysisCache = object : LinkedHashMap<String, WaveformAnalysis>(64, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, WaveformAnalysis>?): Boolean = size > 64
  }

  /**
   * Dedicated lock for the two LRU caches. Previously every cache accessor was
   * @Synchronized on the manager instance, so a main-thread analyzeWaveform() call
   * could block behind a background getOrGenerateWaveform() file extraction holding
   * the same monitor — freezing composition on the UI thread.
   */
  private val cacheLock = Any()

  /**
   * Returns a real waveform extracted from a local audio file when one exists, otherwise the
   * caller-provided waveform (usually empty). No waveform is ever fabricated: clips whose URI
   * does not resolve to a readable local file (synthetic catalog placeholders, remote URIs,
   * missing files) simply render without a waveform.
   */
  fun getOrGenerateWaveform(
    clipId: String,
    uri: String,
    title: String,
    totalDurationMs: Long,
    existingWaveform: List<Float> = emptyList()
  ): List<Float> {
    if (existingWaveform.size >= 40) {
      return existingWaveform
    }

    val cacheKey = "$clipId-$uri-$totalDurationMs"
    synchronized(cacheLock) { waveformCache[cacheKey] }?.let { return it }

    val filePath = try {
      val parsed = Uri.parse(uri)
      when {
        parsed.scheme == "file" -> parsed.path
        parsed.scheme.isNullOrBlank() -> uri
        else -> null
      }
    } catch (_: Exception) {
      null
    }
    if (!filePath.isNullOrBlank()) {
      val file = File(filePath)
      if (file.exists() && file.length() > 0L) {
        val extracted = extractWaveformFromFile(file)
        if (extracted.size >= 20) {
          synchronized(cacheLock) { waveformCache[cacheKey] = extracted }
          return extracted
        }
        // The file exists but real decoding failed (transient codec exhaustion, unreadable
        // container, UI-thread skip). Caching the empty result used to poison this cache key
        // forever, so the background retry that shares the same key could never win. Failures
        // are returned but never cached; only successful extractions fill the LRU.
        return existingWaveform
      }
    }

    // No real local audio to decode: keep whatever the caller supplied (typically empty) so the
    // timeline renders this clip without a waveform instead of inventing one.
    synchronized(cacheLock) { waveformCache[cacheKey] = existingWaveform }
    return existingWaveform
  }

  /**
   * Asynchronously extracts a real audio waveform from a file or URI by decoding real PCM
   * (PcmWaveformExtractor -> AndroidAudioExtractor MediaCodec). Returns an empty list when the
   * source is unavailable or not decodable — no waveform is fabricated for synthetic/placeholder
   * URIs. Decode failures are intentionally NOT cached: the old code stored an empty entry on
   * failure, permanently poisoning this LRU key so a transient codec failure could never recover.
   */
  suspend fun extractWaveformRealtime(
    context: Context?,
    uriString: String,
    durationMs: Long,
    sampleCount: Int = 160
  ): List<Float> = withContext(Dispatchers.IO) {
    val cacheKey = "$uriString-$durationMs-$sampleCount"
    synchronized(cacheLock) { waveformCache[cacheKey]?.let { return@withContext it } }

    if (uriString.isBlank()) {
      // A blank URI is permanently unresolvable; caching that is safe.
      synchronized(cacheLock) { waveformCache[cacheKey] = emptyList() }
      return@withContext emptyList()
    }

    try {
      val uri = Uri.parse(uriString)
      if (uri.scheme == "file" || (uri.path != null && File(uri.path ?: "").exists())) {
        val path = uri.path ?: uriString
        val file = File(path)
        if (file.exists() && file.length() > 0) {
          val extracted = extractWaveformFromFile(file, sampleCount)
          if (extracted.isNotEmpty() && extracted.size >= 20) {
            synchronized(cacheLock) { waveformCache[cacheKey] = extracted }
            return@withContext extracted
          }
          // Empty/partial result: fall through to the URI decode below instead of caching.
        }
      }

      // Real decode for content:// and file:// URIs alike (the same MediaCodec pipeline the
      // captions feature uses; replaces the old compressed-bytes-as-amplitudes sampler).
      if (context != null) {
        val extracted = PcmWaveformExtractor.extractWaveform(context, uri, sampleCount)
        if (extracted.isNotEmpty() && extracted.size >= 20) {
          synchronized(cacheLock) { waveformCache[cacheKey] = extracted }
          return@withContext extracted
        }
      }
    } catch (e: Exception) {
      Log.w(TAG, "Realtime audio extraction fallback for $uriString: ${e.message}")
    }

    // Failure: return empty WITHOUT caching so a later attempt can retry the decode.
    return@withContext emptyList()
  }

  /**
   * ROOT-CAUSE FIX (AUDIO-DECODE): the old implementation read the first <=512KB of RAW FILE
   * BYTES and treated every byte as an amplitude. For compressed formats (MP3/M4A/AAC/FLAC/OGG/
   * Opus) those are COMPRESSED bytes, not PCM — the "waveform" was meaningless noise, violating
   * the "Real waveforms are generated" requirement. Even 16-bit PCM WAV was misread: little-
   * endian sample alignment and channel interleaving were ignored.
   *
   * Now: (1) a fast byte-level path ONLY for files whose RIFF/fmt header proves the payload is
   * real integer or IEEE-float PCM (see [readWavPcmInfo]); (2) everything else is MediaCodec-
   * decoded to real mono PCM through [PcmWaveformExtractor], which reuses the captions feature's
   * battle-tested AndroidAudioExtractor (no second codec loop anywhere). Decode failure returns
   * emptyList() + Log.w with the cause: the import flow must not fail and no waveform is ever
   * fabricated (see getOrGenerateWaveform).
   */
  fun extractWaveformFromFile(audioFile: File, sampleCount: Int = 160): List<Float> {
    if (!audioFile.exists() || audioFile.length() == 0L) return emptyList()
    if (sampleCount <= 0) return emptyList()

    // Decoding can take seconds for compressed sources, so it never runs on the UI thread —
    // callers that reach this object from click handlers / composition (e.g. RecordAudioPanel's
    // confirm button, TimelineEngine.removeSilenceFromAudioClip) would otherwise freeze or ANR.
    // Those callers get an honest empty result; the background getOrGenerateWaveform() retry
    // owns the same cache key and fills the cache once decode completes (failures are not
    // cached, so that retry always lands).
    if (isOnUiThread()) {
      Log.w(TAG, "Waveform decode skipped on the UI thread for ${audioFile.name}")
      return emptyList()
    }

    return try {
      val wav = readWavPcmInfo(audioFile)
      if (wav != null) {
        // Real PCM bytes: stream the data chunk directly (fast, no codec involved).
        extractWaveformFromWavBytes(audioFile, wav, sampleCount)
      } else {
        // Compressed/exotic container: decode to real PCM first. runBlocking is safe here —
        // the UI-thread case is excluded above and PcmWaveformExtractor decodes on its own
        // dedicated single-thread dispatcher, never on the caller's pool.
        runBlocking { PcmWaveformExtractor.extractWaveform(audioFile, sampleCount) }
      }
    } catch (e: Exception) {
      Log.w(TAG, "Failed to extract waveform from ${audioFile.name}: ${e.message}")
      emptyList()
    }
  }

  // ---------------------------------------------------------------------------
  // Byte-level PCM WAVE support. Used ONLY when the RIFF/fmt header proves the payload is real
  // PCM (audioFormat 1 = integer PCM, 3 = IEEE float, including WAVE_FORMAT_EXTENSIBLE whose
  // SubFormat GUID resolves to 1 or 3). Everything else falls back to the MediaCodec decode
  // path. Kept here deliberately — WavDuration.kt is a separate duration-only utility.
  // ---------------------------------------------------------------------------

  /** Parsed WAVE header for files whose payload is real PCM. */
  private data class WavPcmInfo(
    val dataOffset: Long,
    val dataBytes: Long,
    /** 1 = integer PCM, 3 = IEEE float (resolved from SubFormat for 0xFFFE containers). */
    val audioFormat: Int,
    val channels: Int,
    val sampleRate: Int,
    val bitsPerSample: Int,
    val blockAlign: Int
  )

  /**
   * Minimal RIFF/WAVE chunk walker. Returns null unless a complete fmt+data pair declares a
   * supported PCM payload; null sends the file to the real MediaCodec decode path instead of
   * guessing (the old code guessed and rendered compressed bytes as amplitudes).
   */
  private fun readWavPcmInfo(file: File): WavPcmInfo? {
    if (file.length() < 44L) return null
    return try {
      RandomAccessFile(file, "r").use { raf ->
        val magic = ByteArray(12)
        raf.readFully(magic)
        if (!matchesTag(magic, 0, "RIFF") || !matchesTag(magic, 8, "WAVE")) return null

        var fmt: WavPcmInfo? = null
        var offset = 12L
        while (offset + 8L <= file.length()) {
          raf.seek(offset)
          val header = ByteArray(8)
          if (raf.read(header) < 8) break
          val chunkId = String(header, 0, 4, Charsets.US_ASCII)
          val chunkSize = u32le(header, 4)
          val bodyOffset = offset + 8L

          when (chunkId) {
            "fmt " -> fmt = parseWavFmtChunk(raf, bodyOffset, chunkSize) ?: return null
            "data" -> {
              if (fmt == null) return null // valid WAVE declares fmt before data
              val available = file.length() - bodyOffset
              val size = if (chunkSize <= 0L || chunkSize > available) available else chunkSize
              if (size < fmt.blockAlign) return null
              return fmt.copy(dataOffset = bodyOffset, dataBytes = size)
            }
          }
          // RIFF chunks are word-aligned: odd sizes are followed by one pad byte.
          val step = chunkSize + (chunkSize % 2L)
          if (step <= 0L) break // degenerate chunk size; nothing sane left to parse
          offset = bodyOffset + step
        }
        null
      }
    } catch (_: Exception) {
      null
    }
  }

  private fun parseWavFmtChunk(raf: RandomAccessFile, bodyOffset: Long, chunkSize: Long): WavPcmInfo? {
    if (chunkSize < 16L) return null
    val fmt = ByteArray(minOf(chunkSize, 64L).toInt())
    raf.seek(bodyOffset)
    if (raf.read(fmt) < 16) return null
    val formatTag = u16le(fmt, 0)
    val channels = u16le(fmt, 2)
    val sampleRate = u32le(fmt, 4).toInt()
    val blockAlign = u16le(fmt, 12)
    val bits = u16le(fmt, 14)

    // WAVE_FORMAT_EXTENSIBLE (0xFFFE) stores the real format as the first 2 bytes of the
    // SubFormat GUID at fmt-body offset 24; the byte-level path still requires plain PCM or
    // IEEE float there.
    val audioFormat = when (formatTag) {
      1, 3 -> formatTag
      0xFFFE -> if (chunkSize >= 40L) u16le(fmt, 24) else return null
      else -> return null // ADPCM, µ-law, MP3-in-WAV, etc. go through the MediaCodec path
    }
    if (audioFormat != 1 && audioFormat != 3) return null
    if (channels < 1 || channels > 8) return null
    if (sampleRate < 1) return null
    if (bits !in intArrayOf(8, 16, 24, 32)) return null
    if (audioFormat == 3 && bits != 32) return null
    val frameBytes = channels * (bits / 8)
    if (blockAlign > 0 && blockAlign != frameBytes) return null // inconsistent fmt: do not trust
    return WavPcmInfo(
      dataOffset = 0L,
      dataBytes = 0L,
      audioFormat = audioFormat,
      channels = channels,
      sampleRate = sampleRate,
      bitsPerSample = bits,
      blockAlign = if (blockAlign > 0) blockAlign else frameBytes
    )
  }

  /**
   * Streams the REAL PCM payload with correct little-endian sample alignment and channel
   * interleaving (the old byte-as-amplitude loop ignored both), channel-averages every frame,
   * and pools the mono stream into peak/RMS buckets. The analysis is bounded by
   * [PcmWaveformExtractor.MAX_ANALYSIS_MS]; a truncated analysis is documented real data, not
   * fabricated amplitudes.
   */
  private fun extractWaveformFromWavBytes(file: File, info: WavPcmInfo, sampleCount: Int): List<Float> {
    val accumulator = WaveformBucketAccumulator(
      info.sampleRate, PcmWaveformExtractor.BUCKET_MS, PcmWaveformExtractor.MAX_ANALYSIS_MS
    )
    val readBuffer = ByteArray(64 * 1024)
    val mono = FloatArray(readBuffer.size / info.blockAlign + 1)
    RandomAccessFile(file, "r").use { raf ->
      raf.seek(info.dataOffset)
      var consumed = 0L
      while (consumed < info.dataBytes && !accumulator.isTruncated) {
        val rawWant = minOf(readBuffer.size.toLong(), info.dataBytes - consumed).toInt()
        // Whole frames only: round the read down to a frame boundary so no sample is ever
        // dropped between blocks; a torn file tail shorter than one frame is discarded once.
        val want = rawWant - (rawWant % info.blockAlign)
        if (want <= 0) break
        raf.readFully(readBuffer, 0, want)
        accumulator.add(mono, decodeWavFrames(readBuffer, want, info, mono))
        consumed += want
      }
    }
    accumulator.finish()
    return accumulator.toWaveform(sampleCount)
  }

  /** Channel-averages [usableBytes] of interleaved PCM into [out]; returns the frame count. */
  private fun decodeWavFrames(buffer: ByteArray, usableBytes: Int, info: WavPcmInfo, out: FloatArray): Int {
    val frames = usableBytes / info.blockAlign
    val channels = info.channels
    when (info.audioFormat) {
      3 -> {
        // 32-bit IEEE float; the WAVE spec stores floats in little-endian byte order.
        val fb = ByteBuffer.wrap(buffer, 0, frames * info.blockAlign)
          .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        for (f in 0 until frames) {
          var sum = 0f
          for (c in 0 until channels) sum += fb.get(f * channels + c)
          out[f] = sum / channels
        }
      }
      1 -> when (info.bitsPerSample) {
        16 -> {
          val sb = ByteBuffer.wrap(buffer, 0, frames * info.blockAlign)
            .order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
          for (f in 0 until frames) {
            var sum = 0
            for (c in 0 until channels) sum += sb.get(f * channels + c).toInt()
            out[f] = sum / (channels * 32768f)
          }
        }
        8 -> {
          // 8-bit WAVE PCM is unsigned with a 128 bias.
          for (f in 0 until frames) {
            var sum = 0
            for (c in 0 until channels) sum += (buffer[f * info.blockAlign + c].toInt() and 0xff) - 128
            out[f] = sum / (channels * 128f)
          }
        }
        24 -> {
          for (f in 0 until frames) {
            var sum = 0
            for (c in 0 until channels) {
              val base = f * info.blockAlign + c * 3
              var v = (buffer[base].toInt() and 0xff) or
                ((buffer[base + 1].toInt() and 0xff) shl 8) or
                ((buffer[base + 2].toInt() and 0xff) shl 16)
              if ((v and 0x800000) != 0) v -= 0x1000000 // sign-extend 24-bit
              sum += v
            }
            out[f] = sum / (channels * 8388608f)
          }
        }
        else -> { // 32-bit signed int
          val ib = ByteBuffer.wrap(buffer, 0, frames * info.blockAlign)
            .order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
          for (f in 0 until frames) {
            var sum = 0L
            for (c in 0 until channels) sum += ib.get(f * channels + c).toLong()
            out[f] = (sum / channels) / 2147483648f
          }
        }
      }
      else -> return 0 // unreachable: readWavPcmInfo only accepts audioFormat 1 and 3
    }
    return frames
  }

  private fun matchesTag(bytes: ByteArray, offset: Int, tag: String): Boolean {
    if (offset + tag.length > bytes.size) return false
    for (i in tag.indices) {
      if (bytes[offset + i] != tag[i].code.toByte()) return false
    }
    return true
  }

  private fun u16le(bytes: ByteArray, offset: Int): Int =
    (bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8)

  private fun u32le(bytes: ByteArray, offset: Int): Long =
    (bytes[offset].toLong() and 0xff) or
      ((bytes[offset + 1].toLong() and 0xff) shl 8) or
      ((bytes[offset + 2].toLong() and 0xff) shl 16) or
      ((bytes[offset + 3].toLong() and 0xff) shl 24)

  private fun isOnUiThread(): Boolean = try {
    val myLooper = Looper.myLooper()
    myLooper != null && myLooper == Looper.getMainLooper()
  } catch (_: Throwable) {
    false
  }

  /**
   * Slices the source waveform according to clip trimming (sourceStartMs to sourceEndMs),
   * preserving exact transient peak and silence positions relative to cuts.
   */
  fun sliceForTrim(
    fullWaveform: List<Float>,
    sourceStartMs: Long,
    sourceEndMs: Long,
    totalSourceDurationMs: Long
  ): List<Float> {
    if (fullWaveform.isEmpty()) return emptyList()
    val totalDur = totalSourceDurationMs.coerceAtLeast(1L)
    val windowStart = minOf(sourceStartMs, sourceEndMs).coerceAtLeast(0L)
    val windowEnd = maxOf(sourceStartMs, sourceEndMs).coerceAtLeast(windowStart)
    val startRatio = (windowStart.toFloat() / totalDur).coerceIn(0f, 1f)
    val endRatio = (windowEnd.toFloat() / totalDur).coerceIn(0f, 1f)
    val loRatio = minOf(startRatio, endRatio)
    val hiRatio = maxOf(startRatio, endRatio)

    val lastIndex = (fullWaveform.size - 1).coerceAtLeast(0)
    val startIndex = (loRatio * fullWaveform.size).toInt().coerceIn(0, lastIndex)
    val exclusiveEnd = (hiRatio * fullWaveform.size).toInt().coerceIn(0, fullWaveform.size)
    val endIndex = maxOf(exclusiveEnd, startIndex + 1).coerceAtMost(fullWaveform.size)
    if (startIndex >= endIndex) {
      return listOf(fullWaveform[startIndex])
    }
    val sublist = fullWaveform.subList(startIndex, endIndex)
    return if (sublist.isNotEmpty()) sublist else fullWaveform
  }

  /**
   * Detects silence and dead-air intervals where amplitude remains below [silenceThreshold]
   * for at least [minSilenceDurationMs].
   */
  fun detectSilenceRegions(
    samples: List<Float>,
    clipDurationMs: Long,
    silenceThreshold: Float = 0.10f,
    minSilenceDurationMs: Long = 200L
  ): List<AudioSilenceRegion> {
    if (samples.isEmpty() || clipDurationMs <= 0L) return emptyList()

    val regions = mutableListOf<AudioSilenceRegion>()
    val msPerSample = clipDurationMs.toFloat() / samples.size
    val minSampleCount = max(1, (minSilenceDurationMs / msPerSample).toInt())

    var inSilence = false
    var silenceStartIdx = 0
    var silenceSum = 0f

    for (i in samples.indices) {
      val amp = samples[i]
      val isQuiet = amp <= silenceThreshold

      if (isQuiet) {
        if (!inSilence) {
          inSilence = true
          silenceStartIdx = i
          silenceSum = amp
        } else {
          silenceSum += amp
        }
      } else {
        if (inSilence) {
          val silenceLen = i - silenceStartIdx
          if (silenceLen >= minSampleCount) {
            val startMs = (silenceStartIdx * msPerSample).toLong()
            val endMs = (i * msPerSample).toLong()
            val avgAmp = silenceSum / silenceLen
            regions.add(
              AudioSilenceRegion(
                startIndex = silenceStartIdx,
                endIndex = i - 1,
                startMs = startMs,
                endMs = endMs,
                durationMs = endMs - startMs,
                avgAmplitude = avgAmp
              )
            )
          }
          inSilence = false
        }
      }
    }

    // Check tail silence
    if (inSilence) {
      val silenceLen = samples.size - silenceStartIdx
      if (silenceLen >= minSampleCount) {
        val startMs = (silenceStartIdx * msPerSample).toLong()
        val endMs = clipDurationMs
        val avgAmp = silenceSum / silenceLen
        regions.add(
          AudioSilenceRegion(
            startIndex = silenceStartIdx,
            endIndex = samples.size - 1,
            startMs = startMs,
            endMs = endMs,
            durationMs = endMs - startMs,
            avgAmplitude = avgAmp
          )
        )
      }
    }

    return regions
  }

  /**
   * Detects peaks and rhythm transients in the waveform to aid in cut alignment.
   */
  fun analyzeWaveform(
    samples: List<Float>,
    clipDurationMs: Long,
    peakThreshold: Float = 0.55f,
    silenceThreshold: Float = 0.10f
  ): WaveformAnalysis {
    if (samples.isEmpty() || clipDurationMs <= 0L) {
      return WaveformAnalysis(
        samples = emptyList(),
        peaks = emptyList(),
        prominentPeaks = emptyList(),
        clippingPeaks = emptyList(),
        silenceRegions = emptyList(),
        totalSilenceDurationMs = 0L,
        silencePercentage = 0f,
        rmsAverage = 0f,
        maxPeak = 0f,
        minAmplitude = 0f
      )
    }

    val cacheKey = "${samples.hashCode()}-$clipDurationMs-$peakThreshold-$silenceThreshold"
    synchronized(cacheLock) { analysisCache[cacheKey] }?.let { return it }

    val peaks = mutableListOf<AudioPeak>()
    var sumSq = 0f
    var maxVal = 0f
    var minVal = 1.0f

    for (i in samples.indices) {
      val amp = samples[i]
      sumSq += amp * amp
      if (amp > maxVal) maxVal = amp
      if (amp < minVal) minVal = amp

      // Local maximum check
      val prev = if (i > 0) samples[i - 1] else 0f
      val next = if (i < samples.size - 1) samples[i + 1] else 0f

      if (amp >= peakThreshold && amp >= prev && amp >= next) {
        val timeMs = ((i.toFloat() / samples.size) * clipDurationMs).toLong()
        val isProminent = amp >= 0.78f
        val isClipping = amp >= 0.95f
        peaks.add(
          AudioPeak(
            index = i,
            timeMs = timeMs,
            amplitude = amp,
            isProminent = isProminent,
            isClipping = isClipping
          )
        )
      }
    }

    val silenceRegions = detectSilenceRegions(samples, clipDurationMs, silenceThreshold)
    val totalSilenceDurationMs = silenceRegions.sumOf { it.durationMs }
    val silencePercentage = if (clipDurationMs > 0) (totalSilenceDurationMs.toFloat() / clipDurationMs) * 100f else 0f

    val rmsAverage = sqrt(sumSq / samples.size)
    val prominentPeaks = peaks.filter { it.isProminent }
    val clippingPeaks = peaks.filter { it.isClipping }

    val analysis = WaveformAnalysis(
      samples = samples,
      peaks = peaks,
      prominentPeaks = prominentPeaks,
      clippingPeaks = clippingPeaks,
      silenceRegions = silenceRegions,
      totalSilenceDurationMs = totalSilenceDurationMs,
      silencePercentage = silencePercentage,
      rmsAverage = rmsAverage,
      maxPeak = maxVal,
      minAmplitude = minVal
    )

    synchronized(cacheLock) { analysisCache[cacheKey] = analysis }
    return analysis
  }

  /**
   * Finds the closest audio peak near a candidate playhead position within [snapThresholdMs].
   */
  fun findNearestPeak(
    candidateTimeMs: Long,
    peaks: List<AudioPeak>,
    snapThresholdMs: Long = 90L
  ): AudioPeak? {
    if (peaks.isEmpty()) return null
    var closest: AudioPeak? = null
    var minDiff = Long.MAX_VALUE

    for (peak in peaks) {
      val diff = abs(peak.timeMs - candidateTimeMs)
      if (diff <= snapThresholdMs && diff < minDiff) {
        minDiff = diff
        closest = peak
      }
    }
    return closest
  }

  /**
   * Finds the next peak after the given timestamp.
   */
  fun findNextPeak(currentTimeMs: Long, peaks: List<AudioPeak>): AudioPeak? {
    return peaks.firstOrNull { it.timeMs > currentTimeMs + 30L }
  }

  /**
   * Finds the previous peak before the given timestamp.
   */
  fun findPrevPeak(currentTimeMs: Long, peaks: List<AudioPeak>): AudioPeak? {
    return peaks.lastOrNull { it.timeMs < currentTimeMs - 30L }
  }

  /**
   * Finds the nearest silence region near a candidate timestamp.
   */
  fun findNearestSilence(
    candidateTimeMs: Long,
    silenceRegions: List<AudioSilenceRegion>,
    snapThresholdMs: Long = 120L
  ): AudioSilenceRegion? {
    if (silenceRegions.isEmpty()) return null
    return silenceRegions.firstOrNull { region ->
      candidateTimeMs in (region.startMs - snapThresholdMs)..(region.endMs + snapThresholdMs)
    }
  }

  /**
   * Finds the next silence region after the given timestamp.
   */
  fun findNextSilence(currentTimeMs: Long, silenceRegions: List<AudioSilenceRegion>): AudioSilenceRegion? {
    return silenceRegions.firstOrNull { it.startMs > currentTimeMs + 30L }
  }

  /**
   * Finds the previous silence region before the given timestamp.
   */
  fun findPrevSilence(currentTimeMs: Long, silenceRegions: List<AudioSilenceRegion>): AudioSilenceRegion? {
    return silenceRegions.lastOrNull { it.endMs < currentTimeMs - 30L }
  }

  fun clearCache() {
    synchronized(cacheLock) {
      waveformCache.clear()
      analysisCache.clear()
    }
  }
}
