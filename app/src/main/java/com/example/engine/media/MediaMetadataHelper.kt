package com.example.engine.media

import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import com.example.domain.model.AspectRatio
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class RealMediaMetadata(
  val durationMs: Long,
  val width: Int,
  val height: Int,
  val rotationDegrees: Int,
  val frameRate: Float,
  val mimeType: String,
  val hasAudio: Boolean,
  val isVideo: Boolean,
  val detectedAspectRatio: AspectRatio = AspectRatio.fromDimensions(width, height, rotationDegrees)
)

object MediaMetadataHelper {
  private const val TAG = "MediaMetadataHelper"

  /**
   * Reads actual media metadata on Dispatchers.IO to prevent any Main Thread stalls.
   */
  suspend fun extractMetadataAsync(context: Context, uriString: String, defaultImageDurationMs: Long = 3000L): RealMediaMetadata =
    withContext(Dispatchers.IO) {
      extractMetadata(context, uriString, defaultImageDurationMs)
    }

  /**
   * Reads actual media metadata using MediaMetadataRetriever and BitmapFactory.
   * Handles content:// URIs, file:// URIs, and fallback defaults.
   */
  fun extractMetadata(context: Context, uriString: String, defaultImageDurationMs: Long = 3000L): RealMediaMetadata {
    if (uriString.isBlank()) {
      return RealMediaMetadata(
        durationMs = 4000L,
        width = 1920,
        height = 1080,
        rotationDegrees = 0,
        frameRate = 30f,
        mimeType = "video/mp4",
        hasAudio = true,
        isVideo = true
      )
    }

    val uri = try {
      Uri.parse(uriString)
    } catch (e: Exception) {
      null
    }

    val contentResolver = context.contentResolver
    val mimeType = try {
      if (uri != null && uri.scheme == "content") {
        contentResolver.getType(uri) ?: ""
      } else ""
    } catch (e: Exception) {
      ""
    }

    // A persisted clip is a file:// path whose ContentResolver mime is ALWAYS empty, so image
    // classification cannot rest on the mime alone: camera-default HEIC, AVIF, GIF and BMP
    // photos must classify as images too, or they land as video clips and the Photo Effects
    // panel reports a freshly picked photo as "not selected" (the misclassification root cause).
    val isImageMime = MediaKindClassifier.looksLikeImage(uriString, mimeType)

    if (isImageMime) {
      return imageMetadataFromBounds(context, uri, mimeType, uriString, defaultImageDurationMs)
        ?: RealMediaMetadata(
          durationMs = defaultImageDurationMs,
          width = 1080,
          height = 1920,
          rotationDegrees = 0,
          frameRate = 30f,
          mimeType = MediaKindClassifier.imageMimeFor(uriString)
            ?: mimeType.takeIf { it.startsWith("image/") }
            ?: "image/jpeg",
          hasAudio = false,
          isVideo = false
        )
    }

    // Try MediaMetadataRetriever for video / audio
    val retriever = MediaMetadataRetriever()
    try {
      if (uri != null && (uri.scheme == "content" || uri.scheme == "file")) {
        retriever.setDataSource(context, uri)
      } else {
        retriever.setDataSource(uriString)
      }

      val durationStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
      val widthStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
      val heightStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
      val rotationStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
      val hasAudioStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO)
      val extractedMime = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE)
      val captureFpsStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)

      // MediaMetadataRetriever "succeeds" on still images too (a frame IS decodable) — the honest
      // signal that the file is NOT a video is a zero/absent duration. Classify those as images
      // instead of returning isVideo=true with a bogus fallback duration.
      val rawDurationMs = durationStr?.toLongOrNull() ?: 0L
      if (rawDurationMs <= 0L) {
        imageMetadataFromBounds(context, uri, mimeType, uriString, defaultImageDurationMs)?.let { return it }
      }

      val durationMs = durationStr?.toLongOrNull()?.coerceAtLeast(300L) ?: 4000L
      var width = widthStr?.toIntOrNull() ?: 1920
      var height = heightStr?.toIntOrNull() ?: 1080
      val rotation = rotationStr?.toIntOrNull() ?: 0
      val hasAudio = hasAudioStr.equals("yes", ignoreCase = true)
      val frameRate = captureFpsStr?.toFloatOrNull()?.takeIf { it in 10f..120f } ?: 30.0f
      val finalMime = extractedMime ?: if (mimeType.isNotBlank()) mimeType else "video/mp4"

      // width/height stay the coded (unrotated) frame size: VideoClip, the decoder and the GPU compositor all
      // pair them with rotationDegrees/naturalRotation and swap exactly once when laying the frame out.
      return RealMediaMetadata(
        durationMs = durationMs,
        width = width,
        height = height,
        rotationDegrees = rotation,
        frameRate = frameRate,
        mimeType = finalMime,
        hasAudio = hasAudio,
        isVideo = true
      )
    } catch (e: Exception) {
      Log.w(TAG, "MediaMetadataRetriever failed for $uriString, attempting fallback image check", e)
      // Check if it's an image that didn't have mimeType set
      try {
        if (uri != null) {
          contentResolver.openInputStream(uri)?.use { stream ->
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeStream(stream, null, options)
            if (options.outWidth > 0 && options.outHeight > 0) {
              return RealMediaMetadata(
                durationMs = defaultImageDurationMs,
                width = options.outWidth,
                height = options.outHeight,
                rotationDegrees = 0,
                frameRate = 30f,
                mimeType = "image/jpeg",
                hasAudio = false,
                isVideo = false
              )
            }
          }
        }
      } catch (ignored: Exception) {}

      return RealMediaMetadata(
        durationMs = 4000L,
        width = 1920,
        height = 1080,
        rotationDegrees = 0,
        frameRate = 30f,
        mimeType = "video/mp4",
        hasAudio = true,
        isVideo = true
      )
    } finally {
      try {
        retriever.release()
      } catch (e: Exception) {
        // Ignored
      }
    }
  }

  /**
   * Extracts rotation degrees (0, 90, 180, 270) using MediaFormat and/or MediaMetadataRetriever.
   */
  fun extractRotation(context: Context, uriString: String, format: android.media.MediaFormat? = null): Int {
    if (format != null && format.containsKey(android.media.MediaFormat.KEY_ROTATION)) {
      try {
        val rot = format.getInteger(android.media.MediaFormat.KEY_ROTATION)
        return ((rot % 360) + 360) % 360
      } catch (ignored: Exception) {}
    }
    if (uriString.isBlank()) return 0
    val retriever = MediaMetadataRetriever()
    return try {
      val uri = Uri.parse(uriString)
      if (uri.scheme == "content" || uri.scheme == "file") {
        retriever.setDataSource(context, uri)
      } else {
        retriever.setDataSource(uriString)
      }
      val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
      ((rot % 360) + 360) % 360
    } catch (e: Exception) {
      0
    } finally {
      try { retriever.release() } catch (ignored: Exception) {}
    }
  }

  fun extractRotation(context: Context, clip: com.example.domain.model.VideoClip?): Int {
    if (clip == null || clip.uri.isBlank()) return 0
    if (clip.naturalRotation in listOf(0, 90, 180, 270) && clip.naturalRotation != 0) {
      return clip.naturalRotation
    }
    return extractRotation(context, clip.uri)
  }

  /** Decodes image bounds without loading pixels; null when the stream is not a decodable image. */
  private fun imageMetadataFromBounds(
    context: Context,
    uri: Uri?,
    mimeType: String,
    uriString: String,
    defaultImageDurationMs: Long,
  ): RealMediaMetadata? {
    if (uri == null) return null
    return try {
      val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
      context.contentResolver.openInputStream(uri)?.use { stream ->
        BitmapFactory.decodeStream(stream, null, options)
      }
      if (options.outWidth <= 0 || options.outHeight <= 0) return null
      // EXIF-upright metadata (16-agent audit P1): phone photos store the RAW coded bounds and
      // carry the upright orientation in EXIF. Reporting the raw dims made the project canvas
      // auto-configure with a sideways aspect while the player path showed the upright picture.
      // Report the EXIF-upright dimensions; rotationDegrees stays 0 because every decode path
      // (compositor / export, via ExifOrientation.toUpright) bakes the rotation into the pixels.
      val exifDegrees = ExifOrientation.rotationDegrees(context, uri)
      val swap = ExifOrientation.swapsDimensions(exifDegrees)
      val width = if (swap) options.outHeight else options.outWidth
      val height = if (swap) options.outWidth else options.outHeight
      RealMediaMetadata(
        durationMs = defaultImageDurationMs,
        width = width,
        height = height,
        rotationDegrees = 0,
        frameRate = 30f,
        mimeType = MediaKindClassifier.imageMimeFor(uriString)
          ?: mimeType.takeIf { it.startsWith("image/") }
          ?: "image/jpeg",
        hasAudio = false,
        isVideo = false
      )
    } catch (e: Exception) {
      Log.w(TAG, "Failed reading image bounds for $uriString", e)
      null
    }
  }
}
