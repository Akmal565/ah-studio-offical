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
            // threw for every export. [displayName] is what the UI shows the user.
            //
            // XC-09: the library's BACKING file must NOT be the export temp in cacheDir. cacheDir
            // is purgeable, so a storage-pressure purge silently emptied the user's export library
            // (the row stayed, the media vanished). Copy the muxed file into the non-purgeable
            // library backing store and return THAT as the record's file; MediaStore remains
            // gallery visibility only. The source is left in place - the export flow deletes its
            // cacheDir temp itself once the record points at the backing file, and other callers
            // (e.g. the template share dialog) keep using their source file afterwards.
            val backingFile = copyIntoLibraryBackingStore(context, sourceFile, fileName)
            if (backingFile != null) {
              return SaveResult(uri, backingFile, true, fileName)
            }
            // Library backing copy failed (e.g. disk full): the media is NOT lost - the gallery
            // copy in MediaStore is durable and the record keeps the source path, as before.
            Log.w(TAG, "Library backing copy failed; record keeps the export temp path ${sourceFile.absolutePath}")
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

  /**
   * XC-09: the exported-videos library is backed by this directory instead of cacheDir. cacheDir is
   * purgeable under storage pressure, which silently wiped the library's media; filesDir is not
   * purgeable, and MediaStore remains gallery visibility only.
   */
  fun libraryBackingDir(context: Context): File = File(context.filesDir, "exports").apply { mkdirs() }

  /**
   * XC-09: copies [sourceFile] into [libraryBackingDir] under [fileName]. The source is NOT removed:
   * the export flow deletes its own cacheDir temp after the record points at the backing file, and
   * other callers keep their source. Returns the backing file, or null when the copy could not be
   * done - the caller then keeps the source path, so the media is never silently lost.
   */
  private fun copyIntoLibraryBackingStore(context: Context, sourceFile: File, fileName: String): File? {
    return try {
      val sourceBytes = sourceFile.length()
      if (sourceBytes <= 0L) return null
      val dest = File(libraryBackingDir(context), fileName)
      if (dest.exists() && !dest.delete()) {
        Log.e(TAG, "Library backing file $dest could not be replaced")
        return null
      }
      FileInputStream(sourceFile).use { input ->
        FileOutputStream(dest).use { output -> input.copyTo(output) }
      }
      if (dest.length() == sourceBytes) {
        dest
      } else {
        // Never hand back a truncated backing file: delete it and let the caller keep the source.
        Log.e(TAG, "Library backing copy came up short (${dest.length()} of $sourceBytes bytes)")
        runCatching { dest.delete() }
        null
      }
    } catch (e: Exception) {
      Log.e(TAG, "Library backing copy failed for ${sourceFile.absolutePath}", e)
      null
    }
  }

  /**
   * XC-09 relink for records written before the library moved to the non-purgeable backing store
   * (or whose backing file was otherwise lost): finds the export's surviving copy in the app's
   * public gallery folder (Movies/VideoStudio), copies it back into the backing store and returns
   * the new backing file. The match is exact - relative path plus the recorded file size, taken
   * from the very file that was published - and the copy is verified byte-for-byte in length before
   * it is returned. Returns null when nothing matches (the media really is gone; the caller keeps
   * the record untouched and never invents a replacement).
   */
  fun relinkExportedVideo(context: Context, storedPath: String, fileSizeBytes: Long, recordedAtMs: Long): File? {
    if (fileSizeBytes <= 0L || storedPath.isBlank()) return null
    if (File(storedPath).exists()) return null // record still backed; nothing to relink
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
    return try {
      val resolver = context.contentResolver
      val collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
      val projection = arrayOf(
        MediaStore.Video.Media._ID,
        MediaStore.Video.Media.DISPLAY_NAME,
        MediaStore.Video.Media.SIZE,
        MediaStore.Video.Media.DATE_TAKEN
      )
      val selection = "${MediaStore.Video.Media.RELATIVE_PATH}=? AND ${MediaStore.Video.Media.SIZE}=?"
      val selectionArgs = arrayOf("${Environment.DIRECTORY_MOVIES}/VideoStudio", fileSizeBytes.toString())
      var repaired: File? = null
      resolver.query(collection, projection, selection, selectionArgs, "${MediaStore.Video.Media.DATE_TAKEN} DESC")?.use { cursor ->
        while (cursor.moveToNext() && repaired == null) {
          val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID))
          val displayName = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)).orEmpty()
          val dateTaken = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_TAKEN))
          // The MediaStore row is created seconds before the library record is written; a gallery
          // entry stamped AFTER the record can only be a different video that happens to share
          // the size. DATE_TAKEN is unset (0) on some devices - there the size match alone stands.
          if (dateTaken > 0L && recordedAtMs > 0L && dateTaken > recordedAtMs + 60_000L) continue
          val contentUri = android.content.ContentUris.withAppendedId(collection, id)
          val backingFile = File(
            libraryBackingDir(context),
            displayName.ifBlank { "relinked_$id" }.let { name -> if (name.endsWith(".mp4", true)) name else "$name.mp4" }
          )
          try {
            val copied = resolver.openInputStream(contentUri)?.use { input ->
              FileOutputStream(backingFile).use { output -> input.copyTo(output) }
            } != null
            if (copied && backingFile.length() == fileSizeBytes) {
              Log.i(TAG, "Relinked lost export record to its gallery copy: $backingFile (from $contentUri)")
              repaired = backingFile
            } else {
              Log.w(TAG, "Relink copy of $contentUri came up short (${backingFile.length()} of $fileSizeBytes bytes)")
              runCatching { backingFile.delete() }
            }
          } catch (e: Exception) {
            Log.w(TAG, "Relink copy failed for $contentUri", e)
            runCatching { backingFile.delete() }
          }
        }
      }
      repaired
    } catch (e: Exception) {
      Log.w(TAG, "Export relink query failed for $storedPath", e)
      null
    }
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
