package com.example.engine.audio

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import java.io.File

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
      check(extractor.sampleTime >= 0L) { "The selected audio track has no samples" }
      val format = extractor.getTrackFormat(index)
      if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) / 1000L else 0L
    } finally {
      extractor.release()
    }
    val duration = trackDuration.takeIf { it > 0L }
      ?: AudioMediaDuration.durationMs(context, file.absolutePath) ?: error("Could not read audio duration")
    return ImportedAudio(file, duration)
  }
}
