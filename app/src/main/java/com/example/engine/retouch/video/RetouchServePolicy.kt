package com.example.engine.retouch.video

import com.example.engine.retouch.mesh.RetouchFaceMesh

/**
 * Serve-strength policy for retouch meshes (2026-12-28, 20-agent audit - the DOMINANT
 * BUG-B mechanism).
 *
 * During playback the async mesh analysis (decode + ML Kit inference, 50-300ms per frame) cannot
 * keep pace with the presentation clock, so the retouch stage is served the NEAREST cached mesh
 * within the hold window (400ms preview / 500ms export) - a mesh analyzed for a moment up to
 * half a second away from the frame actually on screen. Rendering that stale mesh at FULL
 * strength is what visibly moved the mask away from the face the moment playback started (a
 * paused frame gets an exact analysis and sat perfectly).
 *
 * The policy: mesh AGE (served mesh timestamp vs the frame being presented) decides the strength
 * scale every retouch effect renders with -
 *  - fresh analysis (<= [FULL_STRENGTH_AGE_US]): scale 1.0 - identical to the old behavior;
 *  - inside the hold window the strength decays linearly toward 0.5;
 *  - at/over the hold edge 0.5 - the mask is half-faded while it trails, instead of sitting at
 *    full strength in the wrong place (and past the hold window the stage honestly renders no
 *    mask at all, exactly as before).
 *
 * Pure Kotlin (domain models only) so the JVM suite locks the curve. Applied in
 * [com.example.engine.composition.gpu.RetouchStage] - the ONE shared evaluation for preview and
 * export, so both paths decay by the same rule (parity by construction).
 */
object RetouchServePolicy {

  /** Age below which a served mesh is considered fresh (one 40ms bucket + jitter). */
  const val FULL_STRENGTH_AGE_US: Long = 80_000L

  /** Age at which the decay reaches its floor (mirrors the preview nearest-face hold). */
  const val HALF_STRENGTH_AGE_US: Long = 400_000L

  /** Strength floor at/over [HALF_STRENGTH_AGE_US]: half-faded, never silently full. */
  const val MIN_SERVE_SCALE: Float = 0.5f

  /** Age of the STALEST served mesh relative to the frame being presented (0 when exact). */
  fun meshAgeUs(sourceTimeUs: Long, meshes: List<RetouchFaceMesh>): Long =
    meshes.maxOfOrNull { (sourceTimeUs - it.timestampUs).coerceAtLeast(0L) } ?: 0L

  /** Strength scale for a served mesh of [ageUs]: 1.0 fresh -> 0.5 at the hold edge. */
  fun strengthScale(ageUs: Long): Float = when {
    ageUs <= FULL_STRENGTH_AGE_US -> 1f
    ageUs >= HALF_STRENGTH_AGE_US -> MIN_SERVE_SCALE
    else ->
      1f - (1f - MIN_SERVE_SCALE) *
        ((ageUs - FULL_STRENGTH_AGE_US).toFloat() / (HALF_STRENGTH_AGE_US - FULL_STRENGTH_AGE_US))
  }
}
