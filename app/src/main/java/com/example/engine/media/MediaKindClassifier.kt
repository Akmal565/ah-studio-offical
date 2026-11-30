package com.example.engine.media

/**
 * Pure (JVM-testable) media-kind classification shared by the import pipeline.
 *
 * The picker persists every selection to a private `file://` copy BEFORE metadata extraction, and
 * `ContentResolver.getType` returns nothing for `file://` URIs — so for the common import path the
 * mime is empty and classification rests on the file extension. The original whitelist covered
 * only jpg/jpeg/png/webp, which silently classified HEIC (the modern camera default), AVIF, GIF
 * and BMP photos as VIDEOS: they landed as video clips, and the Photo Effects panel then told the
 * user a freshly-picked photo was "not selected" while commit stayed disabled.
 */
object MediaKindClassifier {
  /** Extensions treated as still images at import, case-insensitive. */
  val imageExtensions: Set<String> = setOf(
    "jpg", "jpeg", "png", "webp", "heic", "heif", "avif", "gif", "bmp", "dng"
  )

  private val extensionMimes: Map<String, String> = mapOf(
    "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "png" to "image/png",
    "webp" to "image/webp", "heic" to "image/heic", "heif" to "image/heif",
    "avif" to "image/avif", "gif" to "image/gif", "bmp" to "image/bmp", "dng" to "image/x-adobe-dng"
  )

  /** True when the URI's extension or a content-provider mime says "still image". */
  fun looksLikeImage(uriString: String, contentMime: String): Boolean {
    if (contentMime.startsWith("image/", ignoreCase = true)) return true
    return extensionOf(uriString) in imageExtensions
  }

  /** Best-effort mime for an image extension; null for unknown/other extensions. */
  fun imageMimeFor(uriString: String): String? {
    return extensionMimes[extensionOf(uriString)]
  }

  /**
   * Lowercased extension of [uriString] ("" when none). `substringAfterLast('/', "")` returns
   * the DEFAULT when the delimiter is absent — a bare persisted filename has no slash, so the
   * fallback must be the whole path, not an empty string.
   */
  private fun extensionOf(uriString: String): String {
    val path = uriString.substringBeforeLast('?')
    val fileName = path.substringAfterLast('/', path)
    val ext = fileName.substringAfterLast('.', "")
    return ext.lowercase()
  }
}
