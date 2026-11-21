package com.example.engine.audio.effects

/** Bounded timeline/source coordinates for a paused, audio-only audition. */
internal data class AudioEffectAuditionWindow(
  val timelineStartMs: Long,
  val sourceStartMs: Long,
  val sourceEndMs: Long,
  val speed: Float
) {
  companion object {
    fun at(
      playheadMs: Long,
      clipStartMs: Long,
      durationMs: Long,
      toSourceMs: (Long) -> Long
    ): AudioEffectAuditionWindow? {
      if (durationMs <= 0) return null
      val clipEndMs = clipStartMs + durationMs
      // If the selected clip is elsewhere, audition its in-point without moving the playhead.
      val start = if (playheadMs in clipStartMs until clipEndMs) playheadMs else clipStartMs
      val end = minOf(clipEndMs, start + 2_000L)
      val from = toSourceMs(start)
      val to = toSourceMs(end)
      if (from < 0 || to <= from) return null
      val speed = ((to - from).toFloat() / (end - start)).coerceIn(0.1f, 10f)
      return AudioEffectAuditionWindow(start, from, to, speed)
    }
  }
}
