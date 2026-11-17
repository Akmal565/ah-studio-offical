package com.example.engine.ai.cutout

/**
 * Small process-wide bridge for immutable segmentation results shared by background removal and
 * geometry warps. Keys are clip IDs and timeline microseconds; entries are intentionally bounded so
 * scrubbing across a long edit cannot retain an entire video's masks in memory.
 */
object SubjectMaskFrameCache {
  const val MAX_ENTRIES = 8

  private data class Key(val clipId: String, val timeUs: Long)
  private val masks = object : LinkedHashMap<Key, SubjectMaskPixels>(16, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, SubjectMaskPixels>): Boolean =
      size > MAX_ENTRIES
  }

  /** Returns the closest cached frame for [clipId] within [toleranceUs], touching its LRU entry. */
  @Synchronized
  fun get(clipId: String, timeUs: Long, toleranceUs: Long = 0L): Pair<Long, SubjectMaskPixels>? {
    val tolerance = toleranceUs.coerceAtLeast(0L)
    val match = masks.entries
      .asSequence()
      .filter { it.key.clipId == clipId && distance(it.key.timeUs, timeUs) <= tolerance }
      .minByOrNull { distance(it.key.timeUs, timeUs) }
      ?: return null
    masks[match.key]
    return match.key.timeUs to match.value
  }

  @Synchronized
  fun put(clipId: String, timeUs: Long, pixels: SubjectMaskPixels) {
    if (clipId.isBlank() || timeUs < 0L || pixels.width <= 0 || pixels.height <= 0 ||
      pixels.alpha.size < pixels.width * pixels.height
    ) return
    masks[Key(clipId, timeUs)] = pixels
  }

  @Synchronized
  fun clearClip(clipId: String) {
    masks.keys.removeAll { it.clipId == clipId }
  }

  @Synchronized
  fun clear() {
    masks.clear()
  }

  private fun distance(a: Long, b: Long): Long {
    val diff = if (a >= b) a - b else b - a
    return if (diff < 0L) Long.MAX_VALUE else diff
  }
}
