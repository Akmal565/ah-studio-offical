package com.example.engine.ai.cutout

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import com.example.domain.model.VideoClip

/**
 * Android side of the colour-key detector: decodes ONE picture (a still image, or the first frame of
 * a video) and hands its pixels to the pure [ColorKeyDetector].
 *
 * Kept separate from the detector itself so the algorithm stays plain Kotlin and the JVM tests can
 * execute it; the only work done here is the decode, bounded to [SAMPLE_LONG_SIDE] so a 100 Mpx
 * photo or a 4K video costs one small bitmap.
 */
object KeyColourDetector {

  private const val TAG = "KeyColourDetector"

  /** Longest side of the decoded sample. The border statistic does not need more. */
  const val SAMPLE_LONG_SIDE = 96

  /**
   * The background colour of [clip]'s picture, or null when it has no dominant plain background (in
   * which case the caller keeps the previous key and the user can pick one).
   */
  fun detectForClip(context: Context, clip: VideoClip): Int? {
    val bitmap = decodeSample(context, clip) ?: return null
    return try {
      val pixels = IntArray(bitmap.width * bitmap.height)
      bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
      ColorKeyDetector.detectBackgroundColour(pixels, bitmap.width, bitmap.height)
    } catch (t: Throwable) {
      Log.w(TAG, "Could not detect the background colour of ${clip.uri}", t)
      null
    } finally {
      if (!bitmap.isRecycled) bitmap.recycle()
    }
  }

  private fun decodeSample(context: Context, clip: VideoClip): Bitmap? {
    return try {
      if (clip.isVideo) decodeVideoFrame(context, clip) else decodeImage(context, clip)
    } catch (t: Throwable) {
      Log.w(TAG, "Could not decode ${clip.uri} for key detection", t)
      null
    }
  }

  private fun decodeImage(context: Context, clip: VideoClip): Bitmap? {
    val uri = clip.uri
    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    decodeBounds(context, uri, opts)
    if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
    var sample = 1
    while (opts.outWidth / (sample * 2) >= SAMPLE_LONG_SIDE &&
      opts.outHeight / (sample * 2) >= SAMPLE_LONG_SIDE
    ) sample *= 2
    val decodeOpts = BitmapFactory.Options().apply {
      inSampleSize = sample
      inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    val bmp = decodeBitmap(context, uri, decodeOpts) ?: return null
    val scale = SAMPLE_LONG_SIDE.toFloat() / maxOf(bmp.width, bmp.height)
    if (scale >= 1f) return bmp
    val scaled = Bitmap.createScaledBitmap(
      bmp,
      (bmp.width * scale).toInt().coerceAtLeast(8),
      (bmp.height * scale).toInt().coerceAtLeast(8),
      true
    )
    if (scaled !== bmp) bmp.recycle()
    return scaled
  }

  /** The first frame is enough: a background colour does not change over a clip. */
  private fun decodeVideoFrame(context: Context, clip: VideoClip): Bitmap? {
    val retriever = MediaMetadataRetriever()
    return try {
      // Two-arg Context/Uri overload (the compileSdk no longer exposes the 3-arg headers
      // variant; the resolver failed onto setDataSource(FileDescriptor, Long, Long)). The
      // content/file scheme carries the uri directly; anything else is treated as a path.
      val uri = Uri.parse(clip.uri)
      if (uri.scheme == "content" || uri.scheme == "file") {
        retriever.setDataSource(context, uri)
      } else {
        retriever.setDataSource(clip.uri)
      }
      val frame = retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        ?: retriever.frameAtTime
        ?: return null
      val scale = SAMPLE_LONG_SIDE.toFloat() / maxOf(frame.width, frame.height)
      if (scale >= 1f) return frame
      val scaled = Bitmap.createScaledBitmap(
        frame,
        (frame.width * scale).toInt().coerceAtLeast(8),
        (frame.height * scale).toInt().coerceAtLeast(8),
        true
      )
      if (scaled !== frame) frame.recycle()
      scaled
    } finally {
      runCatching { retriever.release() }
    }
  }

  private fun decodeBounds(context: Context, uriString: String, opts: BitmapFactory.Options) {
    val uri = Uri.parse(uriString)
    if (uri.scheme == "content") {
      context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    } else {
      val path = if (uri.scheme == "file") uri.path ?: uriString else uriString
      BitmapFactory.decodeFile(path, opts)
    }
  }

  private fun decodeBitmap(context: Context, uriString: String, opts: BitmapFactory.Options): Bitmap? {
    val uri = Uri.parse(uriString)
    return if (uri.scheme == "content") {
      context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    } else {
      val path = if (uri.scheme == "file") uri.path ?: uriString else uriString
      BitmapFactory.decodeFile(path, opts)
    }
  }
}
