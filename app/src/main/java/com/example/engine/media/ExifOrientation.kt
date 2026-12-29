package com.example.engine.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.net.Uri
import androidx.exifinterface.media.ExifInterface

/**
 * Single source of truth for image EXIF orientation (16-agent audit, P1 parity fix).
 *
 * The app previously IGNORED EXIF entirely: the compositor preview and the export pipeline both
 * drew the raw coded pixels (a portrait phone photo stored landscape rendered SIDEWAYS), while
 * the player path (Coil AsyncImage) auto-rotated — so applying any filter/effect to an image
 * clip visibly rotated it, and every image exported sideways. Three consumers now agree:
 *  - [MediaMetadataHelper] reports the EXIF-upright dimensions (width/height swapped for 90/270),
 *  - the compositor's image decode and the export image decode both run through
 *    [decodeUpright] (pixels physically rotated, `naturalRotation` stays 0 — no double rotation),
 *  - the player path already auto-rotates.
 */
object ExifOrientation {

  /** EXIF rotation degrees (0/90/180/270) for the image at [uri]; 0 when absent or unreadable. */
  fun rotationDegrees(context: Context, uri: Uri): Int = try {
    context.contentResolver.openInputStream(uri)?.use { stream ->
      val orientation = ExifInterface(stream)
        .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
      when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90, ExifInterface.ORIENTATION_TRANSPOSE -> 90
        ExifInterface.ORIENTATION_ROTATE_180 -> 180
        ExifInterface.ORIENTATION_ROTATE_270, ExifInterface.ORIENTATION_TRANSVERSE -> 270
        else -> 0
      }
    } ?: 0
  } catch (t: Throwable) {
    0
  }

  /** True when the EXIF rotation swaps the stored width and height (90 / 270). */
  fun swapsDimensions(degrees: Int): Boolean = degrees == 90 || degrees == 270

  /**
   * EXIF-mirror flag: a mirrored variant (TRANSPOSE / TRANSVERSE / FLIP_*) also needs a flip in
   * addition to (or instead of) the rotation. Phone photos almost never use these; supported for
   * completeness so a mirrored JPEG does not silently render un-mirrored.
   */
  private fun mirrorAxis(context: Context, uri: Uri): Pair<Boolean, Boolean>? = try {
    context.contentResolver.openInputStream(uri)?.use { stream ->
      when (
        ExifInterface(stream)
          .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
      ) {
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> true to false
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> false to true
        ExifInterface.ORIENTATION_TRANSPOSE -> false to true
        ExifInterface.ORIENTATION_TRANSVERSE -> true to false
        else -> null
      }
    } ?: null
  } catch (t: Throwable) {
    null
  }

  /**
   * Returns [bitmap] rotated (and mirrored when the EXIF variant asks for it) into the upright
   * orientation, or the input unchanged when no EXIF orientation applies. Recycles the input
   * bitmap when a new one is produced.
   */
  fun toUpright(context: Context, uri: Uri, bitmap: Bitmap): Bitmap {
    if (bitmap.isRecycled) return bitmap
    val degrees = rotationDegrees(context, uri)
    val mirror = mirrorAxis(context, uri)
    if (degrees == 0 && mirror == null) return bitmap
    val matrix = Matrix()
    if (mirror != null) {
      matrix.postScale(if (mirror.first) -1f else 1f, if (mirror.second) -1f else 1f)
    }
    if (degrees != 0) matrix.postRotate(degrees.toFloat())
    return try {
      val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
      if (rotated != bitmap) bitmap.recycle()
      rotated
    } catch (t: Throwable) {
      // OOM / recycled mid-transform: keep the original rather than losing the image.
      bitmap
    }
  }
}
