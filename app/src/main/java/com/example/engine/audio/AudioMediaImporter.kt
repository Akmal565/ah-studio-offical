package com.example.engine.audio

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import java.io.File
import java.nio.ByteBuffer

/** Stores a picker result beyond its temporary URI grant, without transcoding the original. */
object AudioMediaImporter {
  data class ImportedAudio(val file: File, val durationMs: Long)

  /** Blocking file/codec metadata work; call on an IO dispatcher. */
  fun copyFromPicker(context: Context, uri: Uri): ImportedAudio {
    val resolver = context.contentResolver
    val name = runCatching {
      resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
      }
    }.getOrNull()
    val extension = (name ?: uri.lastPathSegment)?.substringAfterLast('.', "")?.takeIf { it.matches(Regex("[A-Za-z0-9]{1,8}")) }
      ?: runCatching { resolver.getType(uri) }.getOrNull()?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
      ?: "media"
    val dest = File.createTempFile("imported_audio_", ".$extension", context.filesDir)
    try {
      val input = resolver.openInputStream(uri) ?: error("Could not read the selected file")
      input.use { src -> dest.outputStream().use { src.copyTo(it) } }
      return measure(context, dest)
    } catch (e: Exception) {
      dest.delete()
      throw e
    }
  }

  fun measure(context: Context, file: File): ImportedAudio {
    require(file.isFile && file.length() > 0L) { "Imported audio file is empty" }
    val extractor = MediaExtractor()
    val trackDuration = try {
      extractor.setDataSource(file.absolutePath)
      val index = (0 until extractor.trackCount).firstOrNull {
        extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
      } ?: error("The selected file has no audio track")
      extractor.selectTrack(index)
      val format = extractor.getTrackFormat(index)
      // Root cause of "Import failed: The selected audio track has no samples": the old code
      // trusted extractor.sampleTime immediately after selectTrack() with no seekTo() and no
      // readSampleData(). getSampleTime() legitimately returns -1 before the first sample is
      // latched on several OEM extractors / container quirks (edit lists, priming offsets)
      // while the compressed data itself is perfectly decodable — the same quirk class
      // documented in AndroidAudioExtractor.kt:141-146, whose decode loop treats
      // readSampleData(...) < 0 as the ONLY true end-of-stream. Only readSampleData() can
      // prove whether a track really carries samples, so seekTo() latches the cursor first
      // and the probe below validates actual bytes instead of a possibly-unlatched PTS.
      extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
      // The probe buffer must be able to hold a full sample: readSampleData() also returns -1
      // when the buffer is too small, which would be indistinguishable from end-of-stream and
      // reject a perfectly playable file.
      val probe = ByteBuffer.allocate(probeBufferCapacity(format))
      var hasSample = false
      var advanceAttempts = 0
      while (true) {
        val sampleSize = extractor.readSampleData(probe, 0)
        if (sampleSize > 0) {
          hasSample = true
          break
        }
        if (sampleSize < 0) break // true end-of-stream: the track really has no readable samples
        // A single zero-size buffer is a container marker, not proof the track is empty; a
        // bounded number of advance() calls looks through consecutive markers for a sample
        // with actual bytes. A zero-size EOS marker cannot count as a valid sample.
        if (advanceAttempts >= 8) break
        advanceAttempts++
        if (!extractor.advance()) break
      }
      if (!hasSample) {
        // Optional format keys are diagnostics only: a playable file must not be rejected for
        // missing metadata. When nothing is readable, surface the track facts instead of the
        // misleading "no samples".
        val mime = format.getString(MediaFormat.KEY_MIME) ?: "unknown"
        val sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE).toString() else "unknown"
        val channelCount = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).toString() else "unknown"
        val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION).toString() else "unknown"
        throw IllegalStateException(
          "The selected audio track carries no readable samples " +
            "(mime=$mime, sampleRate=$sampleRate Hz, channels=$channelCount, durationUs=$durationUs)"
        )
      }
      // KEY_DURATION is valid straight from the track format — it needs no sample reads.
      if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) / 1000L else 0L
    } finally {
      extractor.release()
    }
    val duration = trackDuration.takeIf { it > 0L }
      ?: AudioMediaDuration.durationMs(context, file.absolutePath) ?: error("Could not read audio duration")
    return ImportedAudio(file, duration)
  }

  /** Largest sample the track advertises, clamped to sane bounds; readSampleData() returns
   *  -1 both at end-of-stream and when the buffer cannot hold the sample, so the probe must
   *  be sized for real samples or valid files get rejected as empty. */
  private fun probeBufferCapacity(format: MediaFormat): Int =
    (if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0)
      .coerceIn(64 * 1024, 4 * 1024 * 1024)
}
