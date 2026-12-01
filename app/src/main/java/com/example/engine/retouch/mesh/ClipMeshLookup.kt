package com.example.engine.retouch.mesh

import com.example.engine.retouch.core.RetouchConfig
import kotlin.math.abs

/**
 * Pure-Kotlin timestamp quantization, nearest-frame lookup, and timeline sampling helpers for
 * [ClipMeshTracker]. Kept free of Android framework types so the JVM test suite can lock
 * continuous timeline tracking and empty-frame honesty directly.
 */
object ClipMeshLookup {

  /** 40 ms preview grid (25 Hz) so playback jitter hits cached mesh slots cleanly. */
  const val PREVIEW_QUANTIZE_US = 40_000L

  /** Empty (genuine no-face) cache hold window matching [RetouchConfig.PREVIEW_HOLD_MS]. */
  const val PREVIEW_EMPTY_HOLD_US = RetouchConfig.PREVIEW_HOLD_MS * 1000L

  /**
   * Nearest non-empty cached face mesh hold window during live preview/scrub while the exact
   * bucket decodes asynchronously (prevents skin retouch from dropping out to 1 point on the
   * timeline).
   *
   * Mask-separation fix (tracking audit 2026-11-24): the hold was 1.5 s - during a fast head
   * move whose analysis had fallen behind, the mask was served from a mesh up to a SECOND AND A
   * HALF old, so the retouch hung in space behind the moving face (the reported "mask separates
   * from the face during head movement" / flicker complaints). 400 ms still bridges the normal
   * async decode cadence (one or two dropped buckets), but a mask that stale is now allowed to
   * drop out for a frame instead of visibly lagging the face - an honest gap beats a mask that
   * is visibly in the wrong place.
   */
  const val PREVIEW_NEAREST_FACE_HOLD_US = 400_000L

  /**
   * How far an EXPORT frame may hold the nearest analysed mesh.
   *
   * The export is a strict per-frame consumer: without a hold, a thinned prewarm track turns every
   * un-warmed frame into a blocking decode + ML Kit inference inside the render loop, and a mesh
   * that is one prewarm stride away from the frame is the difference between a mask that follows
   * the face and a mask that blinks out. 500 ms keeps the mask on a moving face across the export
   * prewarm's stride while staying short enough that a real scene change still re-analyses (an
   * exact-time hit always wins, and empty detections are cached as empty).
   */
  const val EXPORT_NEAREST_FACE_HOLD_US = 500_000L

  /** Default background timeline warm stride (350 ms) across an active clip. */
  const val PREVIEW_WARM_STEP_US = 350_000L

  /** Upper bound on background warm samples per clip so long videos stay memory-bounded. */
  const val PREVIEW_WARM_MAX_SAMPLES = 120

  fun quantizePreviewTimeUs(sourceTimeUs: Long, intervalUs: Long = PREVIEW_QUANTIZE_US): Long {
    if (intervalUs <= 1L || sourceTimeUs <= 0L) return sourceTimeUs.coerceAtLeast(0L)
    return (sourceTimeUs / intervalUs) * intervalUs
  }

  /**
   * Picks the best cached preview meshes for [sourceTimeUs] from [entries] (assumed synchronized
   * by the caller), or null if nothing within hold range exists.
   *
   * Rules:
   *  1. Exact timestamp or quantized [PREVIEW_QUANTIZE_US] bucket hit wins immediately (even if
   *     empty, because this frame was already analyzed).
   *  2. Otherwise, if a non-empty face mesh exists within [nearestFaceHoldUs], return the
   *     closest one — UNLESS a genuinely empty detection is much closer (within [emptyHoldUs]
   *     and strictly under half the distance to the nearest face, e.g. cut to a faceless scene).
   *  3. Otherwise, return null so the caller falls back to `lastSeen` or `emptyList()`.
   */
  fun pickCachedPreview(
    entries: Map<Long, List<RetouchFaceMesh>>,
    sourceTimeUs: Long,
    bucketUs: Long = quantizePreviewTimeUs(sourceTimeUs),
    nearestFaceHoldUs: Long = PREVIEW_NEAREST_FACE_HOLD_US,
    emptyHoldUs: Long = PREVIEW_EMPTY_HOLD_US,
  ): Pair<Long, List<RetouchFaceMesh>>? {
    entries[sourceTimeUs]?.let { return sourceTimeUs to it }
    entries[bucketUs]?.let { return bucketUs to it }

    var bestFaceTime = -1L
    var bestFaceDist = Long.MAX_VALUE
    var bestFaceMeshes: List<RetouchFaceMesh>? = null

    var bestEmptyTime = -1L
    var bestEmptyDist = Long.MAX_VALUE

    for ((t, meshes) in entries) {
      val d = abs(t - sourceTimeUs)
      if (meshes.isNotEmpty()) {
        if (d < bestFaceDist) {
          bestFaceDist = d
          bestFaceTime = t
          bestFaceMeshes = meshes
        }
      } else if (d < bestEmptyDist) {
        bestEmptyDist = d
        bestEmptyTime = t
      }
    }

    if (bestFaceMeshes != null && bestFaceDist <= nearestFaceHoldUs) {
      if (bestEmptyTime >= 0L && bestEmptyDist <= emptyHoldUs && bestEmptyDist * 2L < bestFaceDist) {
        return bestEmptyTime to emptyList()
      }
      return bestFaceTime to bestFaceMeshes
    }
    if (bestEmptyTime >= 0L && bestEmptyDist <= emptyHoldUs) {
      return bestEmptyTime to emptyList()
    }
    return null
  }

  /**
   * Builds evenly-spaced quantized timestamps covering `[startUs, endUs]` for background preview
   * warming so skin retouch renders smoothly across every point of the timeline.
   */
  fun buildWarmScheduleUs(
    startUs: Long,
    endUs: Long,
    stepUs: Long = PREVIEW_WARM_STEP_US,
    maxSamples: Int = PREVIEW_WARM_MAX_SAMPLES,
  ): List<Long> {
    val lo = minOf(startUs, endUs).coerceAtLeast(0L)
    val hi = maxOf(startUs, endUs).coerceAtLeast(lo)
    val qLo = quantizePreviewTimeUs(lo)
    val qHi = quantizePreviewTimeUs(hi)
    val span = (qHi - qLo).coerceAtLeast(0L)
    if (span == 0L) return listOf(qLo)
    val cap = maxSamples.coerceAtLeast(2)
    val effectiveStep = maxOf(stepUs.coerceAtLeast(PREVIEW_QUANTIZE_US), span / (cap - 1))
    val out = ArrayList<Long>(cap)
    var t = qLo
    while (t < qHi && out.size < cap - 1) {
      val qt = quantizePreviewTimeUs(t)
      if (out.isEmpty() || out.last() != qt) out.add(qt)
      t += effectiveStep
    }
    if (out.isEmpty() || out.last() != qHi) out.add(qHi)
    return out
  }
}
