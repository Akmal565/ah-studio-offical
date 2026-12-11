package com.example.engine.export

import android.util.Log
import com.ahstudio.face.deformation.FaceWarpRegistry
import com.ahstudio.face.overlay.ArOverlayRegistry
import com.example.domain.model.Timeline
import com.example.domain.model.VideoClip
import com.example.engine.effects.BodyWarpRegistry
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Warms the face / body tracking the export is about to ask for, before the encoder starts
 * rendering.
 *
 * Why this exists: a clip with face reshape, an AR filter or body reshape is asked for a tracked
 * pose **once per exported frame**, with `blocking = true`, on the GL thread that also has to keep
 * the encoder fed (see [TrackingPrewarmPlan]). Each of those lookups is a cache miss unless the
 * exact source time was computed before, and each miss costs a `MediaMetadataRetriever` frame
 * extraction plus an ML Kit inference - up to the tracker's own export timeout. On a real project
 * (30 s at 30 fps = 900 frames) that is minutes of stalling inside the frame loop, which is how a
 * motion-tracked project turns into an export that crawls, trips the encoder-idle watchdog and
 * times out in teardown - while a simple project exports fine.
 *
 * This runs the very same lookups the render loop would run, but *before* the encoder is in the
 * pipeline, on a worker thread pool, bounded by [BUDGET_MS] and [TrackingPrewarmPlan]'s sample cap.
 * It never invents a result: samples that cannot be warmed stay misses, and the render loop then
 * does exactly what it does today. Nothing about the picture changes - only when the work happens.
 *
 * Nothing is warmed unless a clip actually carries tracking parameters, so projects without tracked
 * effects (and the preview, which never uses blocking lookups) are untouched.
 *
 * ## CapCut-style parallel prewarm
 *
 * Single-threaded prewarm was the old bottleneck: ML Kit inference on a single executor meant a
 * 30 s @ 30 fps clip (900 frames) × ~80 ms / inference ≈ 72 s of wall-clock before the encoder
 * could even start. On multi-core devices (which is essentially every Android phone sold since
 * 2018), ML Kit face / pose detection is safe to run in parallel because each detector operates
 * on an independent `InputImage` and the underlying ML Kit client is internally thread-safe.
 *
 * The prewarm hands each clip's whole sample list to the trackers' bulk `warmAll` entry point.
 * The face engine detects on a PARALLEL pool there (cfg.parallelDetectionWorkers) and applies the
 * temporal tracker strictly in timestamp order, so the track that gets baked is identical to the
 * one the sequential render loop would have produced. The outer pool here only parallelises
 * ACROSS clips (the common multi-clip project case for the body tracker, whose per-clip
 * retriever lock would otherwise serialise). Workers stop when the budget deadline is hit OR
 * the queue is empty.
 *
 * The render loop then hits those cached entries as cheap cache lookups instead of ML Kit
 * inferences, which is the CapCut "tracking result strip" pattern: bake the whole track
 * offline, then evaluate by interpolation at render time.
 */
object ExportTrackingPrewarm {
  private const val TAG = "ExportTrackingPrewarm"

  /**
   * Total wall-clock budget. Warming is an optimisation; it must never delay the export for long.
   *
   * 100 s of REAL parallel detection (the face engine's pool detects ~30-40 frames/s across its
   * workers) covers a ~2-minute @ 30 fps project end to end - long enough for typical social
   * exports. The outer [com.example.engine.export.AsyncFramePipelineEngine] phase budget
   * (120 s for `WARMING_TRACKERS`) is still the hard cap; 20 s of headroom is kept for the
   * final applies and the log line.
   */
  const val BUDGET_MS = 100_000L

  /**
   * Upper bound on warmed lookups for the whole export.
   *
   * The old 600-sample cap meant a 30 s @ 30 fps clip (900 source frames) only prewarmed ~600 /
   * N samples; the remaining 300+ frames became cache misses DURING the render loop, each one
   * re-paying 40–200 ms of ML Kit inference on the GL thread. The new cap (4_000) covers ~133 s
   * @ 30 fps of tracked footage — long enough for typical social exports. Beyond that the render
   * loop falls back to in-line detection, exactly as it did before. [TrackingPrewarmPlan] thins
   * evenly across clips so multi-clip projects still get fair coverage.
   */
  const val MAX_SAMPLES = 4_000

  /**
   * Parallel ML Kit workers across CLIPS. Within a clip, the face engine's own parallel detect
   * pool does the work; 4 here keeps multi-clip body projects (whose per-clip retriever lock
   * serialises same-clip detection) saturated too. 4 is the sweet spot on most modern Android
   * phones (Snapdragon / Exynos / Tensor all expose 4+ big cores); more would oversubscribe and
   * contend with the decoder / encoder threads.
   */
  private const val PARALLEL_WORKERS = 4

  /** Clips of [timeline] whose export frames need a tracked pose. */
  fun trackedClips(timeline: Timeline): List<VideoClip> =
    (timeline.videoClips + timeline.overlayClips).filter { clip ->
      FaceWarpRegistry.paramsFor(clip.id) != null ||
        ArOverlayRegistry.paramsFor(clip.id) != null ||
        BodyWarpRegistry.paramsFor(clip.id) != null ||
        // Master Retouch face-dependent categories need the mesh/face track warmed too.
        com.example.engine.retouch.state.RetouchStateCodec.requiresFaceTracking(clip.retouchJson) ||
        com.example.engine.retouch.state.RetouchStateCodec.requiresBodyTracking(clip.retouchJson) ||
        // Pose-based Body Effects (skeleton / neon skeleton / trails / particles) draw the
        // tracked landmarks per exported frame, and MASK-based Body Effects (glowing double /
        // hand drawn / electric border / electric burn / flash glassing) pay the segmentation
        // latency on the render loop for the FIRST bucket of each clip — both need the
        // tracking/segmentation subsystems warmed before the encoder starts.
        timeline.effectClips.any {
          it.targetClipId == clip.id && (
            com.example.engine.effects.master.MasterEffectRegistry.poseOverlayForType(it.effectType) != null ||
              com.example.engine.effects.master.MasterEffectRegistry.maskModeForType(it.effectType) != null
            )
        }
    }

  /**
   * Warms every tracked lookup the export will make for [timeline] at [fps]. Returns the number of
   * samples handed to the trackers (0 when the project has no tracked effect).
   *
   * Samples are grouped per clip and handed to the tracker sources' bulk `warmAll`, which bakes
   * the track in parallel inside the tracker (face) or on this pool across clips (body). The
   * deadline is honoured by both layers, so warming never outlives [budgetMs] by more than one
   * in-flight detection.
   */
  fun warm(timeline: Timeline, fps: Int, budgetMs: Long = BUDGET_MS): Int {
    val clips = trackedClips(timeline)
    if (clips.isEmpty()) return 0

    val faceSource = FaceWarpRegistry.faceSource
    val poseSource = BodyWarpRegistry.poseSource
    val meshSource = com.example.engine.retouch.RetouchEngineHost.meshSource
    if (faceSource == null && poseSource == null && meshSource == null) {
      // The editor never installed a tracking source, so the stages pass through and there is
      // nothing to warm. (FaceWarpRegistry params restored from a project without a source are the
      // same no-op the render loop performs.)
      Log.i(TAG, "${clips.size} clip(s) carry tracking params but no tracking source is installed")
      return 0
    }

    // Never warm more finely than the export can reuse: the retouch/face stages hold the nearest
    // analysed result for the export hold window, so a denser track only costs inference time.
    val retouchHoldUs = com.example.engine.retouch.mesh.ClipMeshLookup.EXPORT_NEAREST_FACE_HOLD_US
    val samples = TrackingPrewarmPlan.samplesFor(clips, fps, MAX_SAMPLES, minStrideUs = retouchHoldUs)
    if (samples.isEmpty()) return 0

    val deadlineMs = System.currentTimeMillis() + budgetMs.coerceAtLeast(0L)
    val startedMs = System.currentTimeMillis()
    val warmed = AtomicInteger(0)
    val skipped = AtomicInteger(0)

    // Preserve sample order per clip (the tracker applies in this order), keep clip groups
    // separate so parallel workers never interleave one clip's timeline.
    val perClip = LinkedHashMap<String, MutableList<Long>>()
    for (s in samples) perClip.getOrPut(s.clipId) { ArrayList() }.add(s.sourceUs)
    val clipIds = perClip.keys.toList()

    val pool = Executors.newFixedThreadPool(PARALLEL_WORKERS) { r ->
      Thread(r, "tracking-prewarm").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 }
    }

    // One worker per clip (round-robin across the pool): each calls warmAll once for its clip.
    // The face tracker bakes that clip's track on its internal parallel pool; the body tracker
    // warms on this thread with its own executor underneath - both honour the deadline.
    val futures = ArrayList<Future<*>>(clipIds.size)
    for (clipId in clipIds) {
      futures += pool.submit {
        val times = perClip[clipId] ?: return@submit
        if (System.currentTimeMillis() >= deadlineMs) {
          skipped.addAndGet(times.size)
          return@submit
        }
        if (faceSource != null) {
          val n = runCatching { faceSource.warmAll(clipId, times, deadlineMs) }.getOrDefault(0)
          warmed.addAndGet(n)
          if (n < times.size) skipped.addAndGet(times.size - n)
        }
        if (meshSource != null) {
          val n = runCatching { meshSource.warmAll(clipId, times, deadlineMs) }.getOrDefault(0)
          warmed.addAndGet(n)
        }
        if (poseSource != null) {
          val n = runCatching { poseSource.warmAll(clipId, times, deadlineMs) }.getOrDefault(0)
          warmed.addAndGet(n)
        }
      }
    }

    // Wait for completion or deadline. Use a generous join: the per-call blocking tracker has
    // its own timeout (8 s for body, 20 s for face) so a single worker can never block forever.
    try {
      for (f in futures) {
        val remaining = (deadlineMs - System.currentTimeMillis()).coerceAtLeast(1L)
        runCatching { f.get(remaining + 30_000L, TimeUnit.MILLISECONDS) }
      }
    } finally {
      pool.shutdownNow()
      // Drain any in-flight tasks: a thread blocked inside ML Kit's Tasks.await() will be
      // interrupted by shutdownNow; give it 2 s to unwind so we don't leak threads into the next
      // export attempt.
      runCatching { pool.awaitTermination(2_000L, TimeUnit.MILLISECONDS) }
    }

    Log.i(
      TAG,
      "Warmed ${warmed.get()} of ${samples.size} tracked lookup(s) for ${clips.size} clip(s) in " +
        "${System.currentTimeMillis() - startedMs}ms" +
        "${if (skipped.get() > 0) " (${skipped.get()} left to the render loop)" else ""}" +
        " (parallel=$PARALLEL_WORKERS clips, face workers=${FaceTrackingParallelism.report})"
    )
    return warmed.get()
  }

  /** Log-only helper naming the face engine's detect parallelism, for the export diagnostics. */
  private object FaceTrackingParallelism {
    val report: String
      get() = runCatching {
        com.ahstudio.face.core.FaceTrackingConfig().parallelDetectionWorkers.toString()
      }.getOrDefault("unknown")
  }

  /**
   * Render-loop safety net for long projects (beyond the prewarm budget): fire-and-forget
   * prefetch of the tracked lookups the NEXT [aheadFrames] output frames will ask for. Called
   * from the GL render thread - it must never block and never throw. When the prewarm already
   * covered the project, every call is a no-op (cache check inside the trackers).
   *
   * Positions are computed with the render loop's EXACT integer math (frameIndex -> ptsUs ->
   * timelinePosMs) so the warmed timestamps land in the same cache buckets the per-frame lookups
   * will read - a 1 ms drift would straddle bucket boundaries and turn a prefetch into a miss.
   */
  fun prefetchAhead(timeline: Timeline, frameIndex: Long, fps: Int, aheadFrames: Int = 24) {
    if (aheadFrames <= 0 || frameIndex < 0L) return
    val faceSource = FaceWarpRegistry.faceSource
    val poseSource = BodyWarpRegistry.poseSource
    if (faceSource == null && poseSource == null) return
    val clips = trackedClips(timeline)
    if (clips.isEmpty()) return
    val f = fps.coerceAtLeast(1)
    val lastTimelineMs = (timeline.totalDurationMs - 1L).coerceAtLeast(0L)
    fun posMsOf(j: Long): Long {
      val ptsUs = j * 1_000_000L / f
      return (ptsUs / 1000L).coerceAtMost(lastTimelineMs)
    }
    val horizonMs = posMsOf(frameIndex + aheadFrames)
    val currentMs = posMsOf(frameIndex)
    for (clip in clips) {
      val clipEndMs = clip.timelineStartMs + clip.durationMs
      if (currentMs >= clipEndMs) continue
      if (clip.timelineStartMs > horizonMs) continue
      val times = ArrayList<Long>(aheadFrames)
      var i = 1L
      while (i <= aheadFrames) {
        val pos = posMsOf(frameIndex + i)
        if (pos >= clipEndMs) break
        if (pos >= clip.timelineStartMs) times += TrackingPrewarmPlan.sourceUsAt(clip, pos)
        i++
      }
      if (times.isEmpty()) continue
      val distinct = times.distinct()
      if (faceSource != null) runCatching { faceSource.requestAhead(clip.id, distinct) }
      if (poseSource != null) runCatching { poseSource.requestAhead(clip.id, distinct) }
    }
  }
}
