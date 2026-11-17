package com.example.engine.media

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.example.domain.model.Timeline
import com.example.domain.model.VideoClip
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/**
 * Stores one real cover frame per saved project.
 *
 * The saved-project list used to show the same generic movie icon for every entry, so the user
 * could not tell which project to edit. [ensureThumbnail] renders the frame of the project's first
 * visual clip (main video track first, then overlay) into app storage and returns its absolute
 * path, which is persisted in [com.example.data.local.ProjectEntity.thumbnailPath] and shown by the
 * project cards.
 *
 * A small `.sig` sidecar records which clip/frame the cover was rendered from, so the 15 s autosave
 * never re-decodes the same frame. When no decodable visual clip exists the cover stays empty and
 * the list keeps its icon fallback: no synthetic image is ever written.
 */
object ProjectThumbnailManager {

  private const val TAG = "ProjectThumbnailManager"
  private const val THUMBNAILS_DIR = "project_thumbnails"
  private const val COVER_WIDTH = 320
  private const val COVER_HEIGHT = 320
  private const val JPEG_QUALITY = 88

  fun getThumbnailDir(context: Context): File {
    val dir = File(context.filesDir, THUMBNAILS_DIR)
    if (!dir.exists()) dir.mkdirs()
    return dir
  }

  fun thumbnailFile(context: Context, projectId: String): File =
    File(getThumbnailDir(context), "$projectId.jpg")

  private fun signatureFile(context: Context, projectId: String): File =
    File(getThumbnailDir(context), "$projectId.sig")

  /**
   * Guarantees a real cover frame for [projectId]. Returns the cover path, or an empty string when
   * the timeline has no decodable visual clip.
   */
  suspend fun ensureThumbnail(
    context: Context,
    projectId: String,
    timeline: Timeline
  ): String = withContext(Dispatchers.IO) {
    if (projectId.isBlank()) return@withContext ""
    val file = thumbnailFile(context, projectId)
    val clip = firstVisualClip(timeline)
    if (clip == null || !MediaRelinkManager.isRealPlayableMedia(context, clip.uri)) {
      // Nothing decodable (audio / text only project, or missing media): keep the icon fallback
      // instead of storing a synthetic frame that would look like real content.
      return@withContext if (file.exists() && file.length() > 0L) file.absolutePath else ""
    }

    val signature = "${clip.id}|${clip.uri}|${clip.isVideo}"
    val sigFile = signatureFile(context, projectId)
    val storedSignature = try {
      if (sigFile.exists()) sigFile.readText() else ""
    } catch (t: Throwable) {
      ""
    }
    if (storedSignature == signature && file.exists() && file.length() > 0L) {
      return@withContext file.absolutePath
    }

    val bitmap = try {
      VideoThumbnailManager.getThumbnail(
        context = context,
        uri = clip.uri,
        sourceTimeMs = clip.sourceStartMs.coerceAtLeast(0L),
        targetWidth = COVER_WIDTH,
        targetHeight = COVER_HEIGHT,
        isVideo = clip.isVideo,
        rotation = if (clip.naturalRotation != 0) clip.naturalRotation else clip.rotationDegrees
      )
    } catch (t: Throwable) {
      Log.w(TAG, "Cover frame decode failed for project $projectId", t)
      null
    }
    if (bitmap == null || bitmap.isRecycled) {
      return@withContext if (file.exists() && file.length() > 0L) file.absolutePath else ""
    }

    try {
      FileOutputStream(file).use { out ->
        bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
        out.flush()
      }
      try {
        sigFile.writeText(signature)
      } catch (t: Throwable) {
        Log.w(TAG, "Cover signature write failed for project $projectId", t)
      }
      file.absolutePath
    } catch (t: Throwable) {
      Log.w(TAG, "Cover frame write failed for project $projectId", t)
      ""
    }
  }

  /** Removes the stored cover of a deleted project. */
  fun deleteThumbnail(context: Context, projectId: String) {
    try {
      thumbnailFile(context, projectId).delete()
    } catch (t: Throwable) {
      Log.w(TAG, "Cover delete failed for project $projectId", t)
    }
    try {
      signatureFile(context, projectId).delete()
    } catch (t: Throwable) {
      Log.w(TAG, "Cover signature delete failed for project $projectId", t)
    }
  }

  /**
   * Copies a project's cover to its duplicate so both rows keep a real thumbnail.
   * Returns the duplicate's own cover path, or an empty string when nothing was copied.
   */
  fun copyThumbnail(context: Context, fromProjectId: String, toProjectId: String): String {
    return try {
      val source = thumbnailFile(context, fromProjectId)
      if (!source.exists() || source.length() <= 0L) {
        ""
      } else {
        val target = thumbnailFile(context, toProjectId)
        source.copyTo(target, overwrite = true)
        val sourceSignature = signatureFile(context, fromProjectId)
        if (sourceSignature.exists()) {
          sourceSignature.copyTo(signatureFile(context, toProjectId), overwrite = true)
        }
        target.absolutePath
      }
    } catch (t: Throwable) {
      Log.w(TAG, "Cover copy failed from $fromProjectId to $toProjectId", t)
      ""
    }
  }

  /** First drawn clip: earliest clip on the main video track, otherwise the earliest overlay. */
  private fun firstVisualClip(timeline: Timeline): VideoClip? =
    timeline.videoClips.minByOrNull { it.timelineStartMs }
      ?: timeline.overlayClips.minByOrNull { it.timelineStartMs }
}
