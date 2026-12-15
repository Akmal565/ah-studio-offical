package com.example.engine.media

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

object GalleryMediaSaver {
  private const val TAG = "GalleryMediaSaver"

  data class SaveResult(
    val uri: Uri?,
    val file: File,
    val isSavedToPublicGallery: Boolean,
    /** DISPLAY_NAME the video was published under in the device gallery (empty when unknown). */
    val displayName: String = "",
    /** XC-04: non-empty when the video is saved but NOT in the public gallery (accurate status
     *  for the user - e.g. legacy storage permission denied, file kept in app storage). */
    val notice: String = ""
  )

  /**
   * Auto-saves exported video files into the device's public Gallery (Movies/VideoStudio).
   * Registers the file in MediaStore and triggers MediaScanner so it is immediately visible
   * in Google Photos, Samsung Gallery, and device media pickers.
   */
  fun saveVideoToGallery(context: Context, sourceFile: File, title: String): SaveResult {
    if (!sourceFile.exists() || sourceFile.length() == 0L) {
      Log.e(TAG, "Source video file does not exist or is empty")
      return SaveResult(null, sourceFile, false)
    }

    val sanitizedTitle = title.replace("[^a-zA-Z0-9_\\-]".toRegex(), "_").ifBlank { "ExportedVideo" }
    val timeStamp = System.currentTimeMillis()
    val fileName = "${sanitizedTitle}_$timeStamp.mp4"

    // 1. MediaStore API for Android 10+ (API 29+)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      try {
        val contentValues = ContentValues().apply {
          put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
          put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
          put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/VideoStudio")
          put(MediaStore.Video.Media.IS_PENDING, 1)
          put(MediaStore.Video.Media.DATE_ADDED, timeStamp / 1000)
          put(MediaStore.Video.Media.DATE_TAKEN, timeStamp)
        }

        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, contentValues)

        if (uri != null) {
          // Copy first, publish only on success: the old code flipped IS_PENDING to 0 even when
          // openOutputStream returned null (a 0-byte "published" video) and left the pending row
          // orphaned when the copy threw mid-way (storage full) - a partial, invisible entry
          // lingering in MediaStore forever.
          var copied = false
          try {
            val outputStream = resolver.openOutputStream(uri)
            if (outputStream == null) {
              Log.e(TAG, "MediaStore returned no output stream for $uri; treating the save as failed")
            } else {
              outputStream.use { out ->
                FileInputStream(sourceFile).use { inputStream ->
                  inputStream.copyTo(out)
                }
              }
              copied = true
            }
          } catch (e: Exception) {
            Log.e(TAG, "MediaStore copy failed for $uri", e)
          }
          if (!copied) {
            // Remove the pending row so no ghost entry is left behind, then fall through to the
            // legacy public-folder copy below.
            runCatching { resolver.delete(uri, null, null) }
          } else {
            contentValues.clear()
            contentValues.put(MediaStore.Video.Media.IS_PENDING, 0)
            resolver.update(uri, contentValues, null, null)

            Log.d(TAG, "Successfully auto-saved video to MediaStore: $uri")

            // The MediaStore entry IS the gallery save on Q+; a direct copy into the public Movies
            // folder requires WRITE_EXTERNAL_STORAGE, which a scoped-storage app (targetSdk 30+,
            // no legacy storage permission) cannot hold - the old "if needed" copy silently
            // threw for every export and left SaveResult.file pointing at the source cache file.
            // Return the source file unchanged: it stays the app library's backing file, and
            // [displayName] is what the UI shows the user.
            return SaveResult(uri, sourceFile, true, fileName)
          }
        }
      } catch (e: Exception) {
        Log.e(TAG, "MediaStore Q+ insert failed, falling back to legacy public copy", e)
      }
    }

    // 2. Legacy / Public Folder Copy for older Android versions or fallback.
    // XC-04: on API 24-28 the public Movies folder requires WRITE_EXTERNAL_STORAGE. When the
    // user has granted it, save to the public gallery exactly as before; when not granted,
    // fall back to the app-specific Movies folder (no permission required, not purgeable) and
    // report the accurate location instead of throwing away a finished export.
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && !hasLegacyGalleryWritePermission(context)) {
      val appFile = saveToAppMoviesFolder(context, sourceFile, fileName)
      if (appFile != null && appFile.exists()) {
        Log.w(TAG, "Legacy storage permission not granted; exported video kept in app storage: $appFile")
        return SaveResult(
          uri = Uri.fromFile(appFile),
          file = appFile,
          isSavedToPublicGallery = false,
          displayName = fileName,
          notice = "Saved to app storage (Android ${Build.VERSION.RELEASE} folder). Grant the storage permission to save directly to your Gallery."
        )
      }
    }
    val publicFile = saveToPublicMoviesFolder(context, sourceFile, fileName)
    if (publicFile != null && publicFile.exists()) {
      var scannedUri: Uri? = Uri.fromFile(publicFile)
      try {
        MediaScannerConnection.scanFile(
          context.applicationContext,
          arrayOf(publicFile.absolutePath),
          arrayOf("video/mp4")
        ) { _, uri ->
          if (uri != null) {
            scannedUri = uri
          }
          Log.d(TAG, "MediaScanner finished scanning $publicFile -> $uri")
        }
      } catch (e: Exception) {
        Log.w(TAG, "MediaScannerConnection error", e)
      }
      return SaveResult(scannedUri, publicFile, true, fileName)
    }

    return SaveResult(Uri.fromFile(sourceFile), sourceFile, false)
  }

  /** XC-04: Android 7-9 (API 24-28) needs WRITE_EXTERNAL_STORAGE for the public Movies folder.
   *  The permission is declared with maxSdkVersion=28 and must be granted at runtime. */
  fun hasLegacyGalleryWritePermission(context: Context): Boolean {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return true
    return androidx.core.content.ContextCompat.checkSelfPermission(
      context, android.Manifest.permission.WRITE_EXTERNAL_STORAGE
    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
  }

  private fun saveToPublicMoviesFolder(context: Context, sourceFile: File, fileName: String): File? {
    return try {
      val moviesDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "VideoStudio")
      if (!moviesDir.exists()) {
        moviesDir.mkdirs()
      }
      val destFile = File(moviesDir, fileName)
      FileInputStream(sourceFile).use { input ->
        FileOutputStream(destFile).use { output ->
          input.copyTo(output)
        }
      }
      destFile
    } catch (e: Exception) {
      Log.e(TAG, "Public Movies folder save failed", e)
      null
    }
  }

  /** XC-04 safe alternative: app-specific external storage needs NO permission on any Android
   *  version and is NOT purgeable like cacheDir, so the exported video stays accessible. */
  private fun saveToAppMoviesFolder(context: Context, sourceFile: File, fileName: String): File? {
    return try {
      val baseDir = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES)
        ?: File(context.filesDir, "Movies")
      val moviesDir = File(baseDir, "VideoStudio")
      if (!moviesDir.exists()) moviesDir.mkdirs()
      val destFile = File(moviesDir, fileName)
      FileInputStream(sourceFile).use { input ->
        FileOutputStream(destFile).use { output ->
          input.copyTo(output)
        }
      }
      destFile
    } catch (e: Exception) {
      Log.e(TAG, "App-specific Movies folder save failed", e)
      null
    }
  }
}
