package com.ahstudio.captions.recognition.providers

import com.ahstudio.captions.audio.EnergyVad
import com.ahstudio.captions.audio.SpeechRegion
import kotlin.math.max
import kotlin.math.min

/**
 * Speech-island chunking planner for instant offline Whisper inference.
 *
 * Strips dead air / music-free silences and packs spoken islands into compact windows
 * (`<= 22s`) so `whisper_jni.cpp`'s dynamic `audio_ctx` runs 3x-6x faster on short clips
 * without ever slicing mid-word.
 */
object VadSpeechChunker {
  private const val MERGE_GAP_US = 450_000L
  // Generous island padding so word onsets / codas at slice edges are never clipped
  // (clipped first/last phonemes surfaced as missing and substituted words).
  private const val PAD_BEFORE_US = 280_000L
  private const val PAD_AFTER_US = 340_000L
  private const val TARGET_MAX_CHUNK_SEC = 22
  private const val HARD_SPLIT_MIN_SEC = 16
  private const val HARD_SPLIT_MAX_SEC = 24

  data class AudioSlice(
    val startSample: Int,
    val endSample: Int,
    val startOffsetUs: Long
  ) {
    val lengthSamples: Int get() = (endSample - startSample).coerceAtLeast(0)
  }

  fun buildSlices(
    samples: FloatArray,
    sampleRateHz: Int,
    speechRegions: List<SpeechRegion>
  ): List<AudioSlice> {
    if (samples.isEmpty() || sampleRateHz <= 0) return emptyList()
    val merged = EnergyVad.merge(speechRegions, maxGapUs = MERGE_GAP_US)
    if (merged.isEmpty()) return emptyList()

    val padBeforeSamples = ((PAD_BEFORE_US * sampleRateHz) / 1_000_000L).toInt()
    val padAfterSamples = ((PAD_AFTER_US * sampleRateHz) / 1_000_000L).toInt()
    val maxGroupSamples = TARGET_MAX_CHUNK_SEC * sampleRateHz

    val rawSpans = ArrayList<IntRange>(merged.size)
    for (region in merged) {
      val s0 = (((region.startMicros * sampleRateHz) / 1_000_000L).toInt() - padBeforeSamples)
        .coerceIn(0, samples.size)
      val s1 = (((region.endMicros * sampleRateHz) / 1_000_000L).toInt() + padAfterSamples)
        .coerceIn(s0, samples.size)
      if (s1 - s0 >= sampleRateHz / 8) { // Ignore micro-clicks shorter than 125 ms
        if (rawSpans.isNotEmpty() && s0 <= rawSpans.last().last + sampleRateHz / 10) {
          val prev = rawSpans.removeAt(rawSpans.lastIndex)
          rawSpans += prev.first..max(prev.last, s1)
        } else {
          rawSpans += s0..s1
        }
      }
    }
    if (rawSpans.isEmpty()) return emptyList()

    // Group only nearly-contiguous speech islands (post-padding gap <= 125ms) up to 22s so genuine
    // dead-air gaps (>= 500ms) remain stripped and distinct clauses/speakers stay cleanly separated;
    // split continuous >24s monologues at their quietest valley.
    val maxIslandBridgeSamples = sampleRateHz / 8
    val grouped = ArrayList<IntRange>()
    var curStart = -1
    var curEnd = -1
    for (span in rawSpans) {
      val spanLen = span.last - span.first
      if (spanLen > HARD_SPLIT_MAX_SEC * sampleRateHz) {
        if (curStart >= 0) {
          grouped += curStart..curEnd
          curStart = -1
          curEnd = -1
        }
        grouped += splitLongSpanAtValleys(samples, sampleRateHz, span.first, span.last)
      } else if (curStart < 0) {
        curStart = span.first
        curEnd = span.last
      } else if (span.first - curEnd <= maxIslandBridgeSamples && span.last - curStart <= maxGroupSamples) {
        curEnd = max(curEnd, span.last)
      } else {
        grouped += curStart..curEnd
        curStart = span.first
        curEnd = span.last
      }
    }
    if (curStart >= 0 && curEnd > curStart) {
      grouped += curStart..curEnd
    }

    return grouped.map { range ->
      AudioSlice(
        startSample = range.first,
        endSample = range.last,
        startOffsetUs = (range.first.toLong() * 1_000_000L) / sampleRateHz
      )
    }
  }

  private fun splitLongSpanAtValleys(
    samples: FloatArray,
    sampleRateHz: Int,
    fromSample: Int,
    toSample: Int
  ): List<IntRange> {
    val out = ArrayList<IntRange>()
    val minChunk = HARD_SPLIT_MIN_SEC * sampleRateHz
    val maxChunk = HARD_SPLIT_MAX_SEC * sampleRateHz
    val window = (sampleRateHz * 20) / 1000 // 20 ms RMS window
    var cursor = fromSample
    while (toSample - cursor > maxChunk) {
      val searchFrom = cursor + minChunk
      val searchTo = min(toSample - window, cursor + maxChunk)
      var bestPos = searchTo
      var minEnergy = Float.MAX_VALUE
      var p = searchFrom
      while (p <= searchTo) {
        var e = 0f
        for (k in 0 until window) {
          val v = samples[p + k]
          e += v * v
        }
        if (e < minEnergy) {
          minEnergy = e
          bestPos = p + window / 2
        }
        p += window
      }
      out += cursor..bestPos
      cursor = bestPos
    }
    if (toSample > cursor) {
      out += cursor..toSample
    }
    return out
  }
}
