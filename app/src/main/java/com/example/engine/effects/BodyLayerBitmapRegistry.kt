package com.example.engine.effects

import android.graphics.Bitmap

/**
 * Short-lived bitmap source for layers which are rasterised by the compositor (stickers and
 * shapes), rather than decoded from a media URI.
 *
 * The registry owns its stored snapshots. [get] returns a NEW immutable copy owned by the caller;
 * [ClipBodyTracker] recycles that copy when its ML Kit task completes. Consequently replacing or
 * evicting a registry entry never recycles a bitmap which a detector is still reading. Large
 * full-viewport shape snapshots are downsampled before they are stored; normalized landmark
 * coordinates remain valid because the aspect ratio is preserved.
 */
object BodyLayerBitmapRegistry {
  private const val MAX_ENTRIES = 24
  private const val DEFAULT_MAX_EDGE = 512
  private val entries = object : LinkedHashMap<String, Bitmap>(MAX_ENTRIES, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>): Boolean {
      if (size <= MAX_ENTRIES) return false
      eldest.value.recycle()
      return true
    }
  }

  @Synchronized
  fun put(clipId: String, bitmap: Bitmap?, maxEdge: Int = DEFAULT_MAX_EDGE) {
    if (clipId.isBlank()) return
    if (bitmap == null || bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
      entries.remove(clipId)?.recycle()
      return
    }
    val scaled = try {
      val largest = maxOf(bitmap.width, bitmap.height)
      val bound = maxEdge.coerceAtLeast(64)
      if (largest <= bound) bitmap
      else {
        val scale = bound.toFloat() / largest
        Bitmap.createScaledBitmap(
          bitmap,
          (bitmap.width * scale).toInt().coerceAtLeast(1),
          (bitmap.height * scale).toInt().coerceAtLeast(1),
          true
        )
      }
    } catch (_: Throwable) {
      null
    } ?: return
    val copy = try {
      scaled.copy(Bitmap.Config.ARGB_8888, false)
    } catch (_: Throwable) {
      null
    } ?: run {
      if (scaled !== bitmap) scaled.recycle()
      // Do not leave an older picture available under a target whose new snapshot could not be
      // copied; a later detector must not silently analyse stale content.
      entries.remove(clipId)?.recycle()
      return
    }
    if (scaled !== bitmap) scaled.recycle()
    val previous = entries.put(clipId, copy)
    previous?.recycle()
  }

  @Synchronized
  fun contains(clipId: String): Boolean = entries[clipId]?.isRecycled == false

  /** Returns an owned copy; the caller must recycle it when detection finishes. */
  @Synchronized
  fun get(clipId: String): Bitmap? {
    val stored = entries[clipId] ?: return null
    if (stored.isRecycled) {
      entries.remove(clipId)
      return null
    }
    return try {
      stored.copy(Bitmap.Config.ARGB_8888, false)
    } catch (_: Throwable) {
      null
    }
  }

  @Synchronized
  fun remove(clipId: String) {
    entries.remove(clipId)?.recycle()
  }

  @Synchronized
  fun clear() {
    entries.values.forEach { it.recycle() }
    entries.clear()
  }
}
