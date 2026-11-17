package com.example.engine.ai.cutout

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import com.example.domain.model.VideoClip
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Produces and caches the PERSISTENT matte of a still-image clip.
 *
 * Two callers, one contract:
 *
 *  - the GL compositor calls [ensure] for the frame it is about to draw. The matte of a still image
 *    does not depend on the frame, so the first call after the user switches removal on starts ONE
 *    background job and every later call — at any timeline position, after a trim, after an
 *    extension — reuses the same stored bytes;
 *  - the EXPORT calls [ensureBlocking]: the exported frame must never be a pass-through, so it waits
 *    (bounded) for that same job and, on a machine where nothing had processed the clip yet, runs the
 *    segmenter inline.
 *
 * This is why background removal can no longer depend on the playhead: there is no per-frame key in
 * the cache at all. The only keys are the clip id and the *source* signature, so moving, trimming,
 * extending or seeking a clip cannot miss.
 *
 * ### Valid states only
 * A matte is stored together with the signature of the pixels it was computed from and the signature
 * of the matte-affecting settings. [ClipCutoutRecord.isValidFor] answers "can this be used for the
 * frame I am about to draw" and everything else (a replaced photo, a changed cut point, a corrupt
 * file, a newer refinement engine) goes back through the segmenter instead of compositing an old
 * mask over new content.
 */
object ClipCutoutRunner {

  private const val TAG = "ClipCutoutRunner"

  /**
   * Attempts after a failure before the clip stops retrying automatically (Retry re-arms it).
   * Internal so the bound itself is asserted by the JVM tests instead of being trusted.
   */
  internal const val MAX_ATTEMPTS = 3

  /** Backoff between automatic retries; the first failure is retried almost immediately. */
  private val RETRY_BACKOFF_MS = longArrayOf(1500L, 4000L, 10_000L)

  /** How long the export waits for a job the preview already started. */
  private const val EXPORT_WAIT_MS = 20_000L

  private class Job(val clipId: String, val signal: CountDownLatch = CountDownLatch(1)) {
    /** True once the body finished (success or failure), so a waiter knows not to re-run it. */
    val finished = AtomicBoolean(false)
  }

  private val jobs = ConcurrentHashMap<String, Job>()

  /** Last state published per clip, so repeated polls do not rewrite the registry every frame. */
  private val lastPublished = ConcurrentHashMap<String, ClipCutoutRecord>()

  /**
   * Test seam for the two real effects of a job (decode + segment + persist). The production
   * implementation is [processJob]; a JVM test replaces it with a pure function so the ORCHESTRATION
   * — idempotency, retry/backoff, signature invalidation, state transitions — can be verified
   * without ML Kit, a GPU or an Android Context. Nothing else in this object is replaceable: the
   * happy path exercised by the tests is the same code the device runs.
   */
  internal var jobRunner: ((
    Context,
    VideoClip,
    BgRemoveParams,
    ClipCutoutRecord,
    Int,
    Int,
  ) -> ClipCutoutRecord)? = null

  /** Set by the ViewModel: persists a finished record onto the clip (one undoable timeline edit). */
  @Volatile
  var onPersist: ((clipId: String, record: ClipCutoutRecord) -> Unit)? = null

  /** Set by the ViewModel: wakes the preview so a matte that just landed is drawn immediately. */
  @Volatile
  var onReady: ((clipId: String) -> Unit)? = null

  // -------------------------------------------------------------------------------------------
  // Public entry points
  // -------------------------------------------------------------------------------------------

  /** The record that may be used for [clip]'s next frame, or null when there is none yet. */
  fun usable(
    context: Context,
    clip: VideoClip,
    params: BgRemoveParams,
    analysisWidth: Int,
    analysisHeight: Int,
  ): ClipCutoutRecord? {
    val record = currentRecord(clip, params, analysisWidth, analysisHeight)
    if (record.state != CutoutProcessState.READY) return null
    // Verifies the file: a corrupt / truncated / replaced matte is reported as unusable and the
    // caller's ensure() reprocesses it.
    val alpha = ClipCutoutStore.readMatte(context, record) ?: return null
    if (alpha.size != record.analysisWidth * record.analysisHeight) return null
    return record
  }

  /**
   * Makes sure a valid matte exists for [clip] for this frame. Non-blocking: starts a background job
   * when needed and returns the usable record (or null while one is being produced).
   */
  fun ensure(
    context: Context,
    clip: VideoClip,
    params: BgRemoveParams,
    analysisWidth: Int,
    analysisHeight: Int,
  ): ClipCutoutRecord? {
    val record = currentRecord(clip, params, analysisWidth, analysisHeight)
    when (record.state) {
      CutoutProcessState.READY -> {
        val alpha = ClipCutoutStore.readMatte(context, record)
        if (alpha != null && alpha.size == record.analysisWidth * record.analysisHeight) {
          return record
        }
        // The project says READY but the bytes are not usable: reprocess, never composite garbage.
        Log.w(TAG, "Clip ${clip.id} is marked READY but its matte is unreadable; reprocessing")
        return request(clip, params, analysisWidth, analysisHeight, record)
      }
      // PENDING / PROCESSING normally mean "a job is already running"; when nothing is in flight the
      // record came from the project (or from a previous session), so the work is (re)started here.
      CutoutProcessState.PENDING, CutoutProcessState.PROCESSING -> {
        if (jobs.containsKey(clip.id)) return null
        return request(clip, params, analysisWidth, analysisHeight, record)
      }
      CutoutProcessState.UNAVAILABLE -> {
        if (record.attempts >= MAX_ATTEMPTS) return null
        val since = System.currentTimeMillis() - record.processedAtMs
        val backoff = RETRY_BACKOFF_MS[(record.attempts - 1).coerceIn(0, RETRY_BACKOFF_MS.size - 1)]
        if (record.attempts > 0 && since < backoff) return null
        return request(clip, params, analysisWidth, analysisHeight, record)
      }
      CutoutProcessState.IDLE -> return request(clip, params, analysisWidth, analysisHeight, record)
    }
  }

  /**
   * Export-safe version of [ensure]: the returned record is READY with its bytes on disk, or null
   * only when the segmenter genuinely cannot produce a mask (in which case the export shows the
   * untouched picture for the frames — never a half-composited one).
   */
  fun ensureBlocking(
    context: Context,
    clip: VideoClip,
    params: BgRemoveParams,
    analysisWidth: Int,
    analysisHeight: Int,
  ): ClipCutoutRecord? {
    val record = currentRecord(clip, params, analysisWidth, analysisHeight)
    if (record.state == CutoutProcessState.READY) {
      val alpha = ClipCutoutStore.readMatte(context, record)
      if (alpha != null && alpha.size == record.analysisWidth * record.analysisHeight) return record
    }
    // A clip that has already failed MAX_ATTEMPTS times is DONE failing: the segmenter is not
    // called again, here or anywhere. This is the same bound [ensure] applies, and it is what
    // makes "never retried forever" true on the export path too. Returning null is the documented
    // contract - the caller composites the untouched picture rather than a half-masked one.
    //
    // Only the attempt CAP is honoured, not the inter-attempt backoff: export runs on a GL thread
    // and must not stall waiting out a timer, and a real export is a one-shot user action rather
    // than a per-frame poll. The backoff exists to stop the PREVIEW from hammering the segmenter.
    if (record.state == CutoutProcessState.UNAVAILABLE && record.attempts >= MAX_ATTEMPTS) {
      return null
    }
    // A job the preview already started: wait for it rather than doing the work twice. A job that
    // already finished (and failed) must not be waited on again, so `finished` is checked first.
    val inFlight = jobs[clip.id]
    if (inFlight != null && !inFlight.finished.get()) {
      inFlight.signal.await(EXPORT_WAIT_MS, TimeUnit.MILLISECONDS)
    }
    val afterWait = currentRecord(clip, params, analysisWidth, analysisHeight)
    if (afterWait.state == CutoutProcessState.READY) {
      val alpha = ClipCutoutStore.readMatte(context, afterWait)
      if (alpha != null) return afterWait
    }
    // Nothing was in flight (or it failed): segment inline. The export GL thread can afford it once
    // per clip; it is a still image, so "once per clip" is literally once.
    val job = Job(clip.id)
    jobs[clip.id] = job
    val record2 = ClipCutoutRecord(
      clipId = clip.id,
      state = CutoutProcessState.PROCESSING,
      sourceSignature = sourceSig(clip, analysisWidth, analysisHeight),
      paramsSignature = ClipCutoutSignature.params(params),
      engineVersion = ClipCutoutEngine.VERSION,
      attempts = afterWait.attempts,
      matteFileName = afterWait.matteFileName.ifBlank {
        ClipCutoutStore.fileNameFor(clip.id, sourceSig(clip, analysisWidth, analysisHeight))
      },
    )
    publish(record2)
    val result = try {
      runJob(context, clip, params, record2, analysisWidth, analysisHeight)
    } finally {
      job.finished.set(true)
      jobs.remove(clip.id, job)
      job.signal.countDown()
    }
    // The in-process path publishes its own result from inside ClipCutoutMasks.processSource;
    // the jobRunner path replaces that call, so the finished record would never reach the store
    // and every later frame re-segmented the same still image (and failure attempts were lost).
    // publish() drops identical records, so the double publish in the normal path is a no-op.
    publish(result)
    return if (result.state == CutoutProcessState.READY) result else null
  }

  /**
   * Reads a record's stored matte bytes. The renderer's mask loader calls this, so the ONE place that
   * knows the on-disk format/window of validity is this object (which owns the store).
   */
  fun readStoredMatte(context: Context, record: ClipCutoutRecord): ByteArray? =
    ClipCutoutStore.readMatte(context, record)

  /** True when an automatic process for [clipId] is running right now (the panel shows progress). */
  fun isProcessing(clipId: String): Boolean = jobs.containsKey(clipId)

  /** Re-arms a clip after [CutoutProcessState.UNAVAILABLE]: clears the attempt counter. */
  fun retry(clip: VideoClip?): ClipCutoutRecord? {
    if (clip == null) return null
    val previous = ClipCutoutStore.recordFor(clip.id) ?: ClipCutoutCodec.decode(clip.cutoutClip) ?: return null
    val reset = previous.copy(attempts = 0, failure = null, state = CutoutProcessState.IDLE)
    publish(reset)
    return reset
  }

  /** Drops every in-memory trace of [clipId] (deleted clip / removed media). */
  fun forget(clipId: String) {
    jobs.remove(clipId)
    lastPublished.remove(clipId)
    ClipCutoutStore.forgetClip(clipId)
  }

  fun clear() {
    jobs.clear()
    lastPublished.clear()
    ClipCutoutStore.clear()
  }

  // -------------------------------------------------------------------------------------------
  // Internals
  // -------------------------------------------------------------------------------------------

  /**
   * The best record for the next frame: the live one when its source still matches (that is the
   * case that makes trim/extend/seek free), otherwise the project's stored one, otherwise a blank
   * record that still remembers a previous failure so retry accounting survives.
   */
  private fun currentRecord(
    clip: VideoClip,
    params: BgRemoveParams,
    analysisWidth: Int,
    analysisHeight: Int,
  ): ClipCutoutRecord {
    val sourceSig = sourceSig(clip, analysisWidth, analysisHeight)
    val paramsSig = ClipCutoutSignature.params(params)
    val live = ClipCutoutStore.recordFor(clip.id)
    if (live != null && live.isValidFor(sourceSig, paramsSig)) return live
    val stored = ClipCutoutCodec.decode(clip.cutoutClip)
    val storedForThisSource = stored != null && stored.matchesSource(sourceSig)
    if (storedForThisSource && stored.isValidFor(sourceSig, paramsSig)) {
      // The project knows a good matte the in-memory store has not loaded (project open).
      publish(stored.copy(state = CutoutProcessState.READY))
      return stored
    }
    val targetName = when {
      live != null && live.matchesSource(sourceSig) -> live.matteFileName
      storedForThisSource -> stored.matteFileName
      else -> ClipCutoutStore.fileNameFor(clip.id, sourceSig)
    }
    return ClipCutoutRecord(
      clipId = clip.id,
      matteFileName = targetName,
      analysisWidth = analysisWidth,
      analysisHeight = analysisHeight,
      sourceSignature = sourceSig,
      paramsSignature = paramsSig,
      engineVersion = ClipCutoutEngine.VERSION,
      // A record that is settling (PENDING/PROCESSING) or has FAILED must keep its own state.
      // Collapsing a failure to PENDING sent it down ensure()'s "start the work again" branch and
      // made the UNAVAILABLE branch - the one holding RETRY_BACKOFF_MS and MAX_ATTEMPTS - dead
      // code. That is why a broken segmenter could be retried forever while the caps looked
      // correct in isolation.
      state = when {
        live == null && stored == null -> CutoutProcessState.IDLE
        (live ?: stored)?.state == CutoutProcessState.UNAVAILABLE -> CutoutProcessState.UNAVAILABLE
        else -> CutoutProcessState.PENDING
      },
      attempts = (live ?: stored)?.attempts ?: 0,
      failure = (live ?: stored)?.failure,
      processedAtMs = (live ?: stored)?.processedAtMs ?: 0L,
      byteLength = (if (storedForThisSource) stored?.byteLength else live?.byteLength) ?: 0,
      magic = (if (storedForThisSource) stored?.magic else live?.magic) ?: "",
      modelId = (live ?: stored)?.modelId ?: "",
      modelVersion = (live ?: stored)?.modelVersion ?: "",
    )
  }

  private fun sourceSig(clip: VideoClip, w: Int, h: Int): String =
    ClipCutoutSignature.source(clip, w, h, ClipCutoutMasks.SOURCE_ROTATION_DEG)

  /** Starts ONE background job for [clipId] (idempotent) and returns null while it runs. */
  private fun request(
    clip: VideoClip,
    params: BgRemoveParams,
    analysisWidth: Int,
    analysisHeight: Int,
    previous: ClipCutoutRecord,
  ): ClipCutoutRecord? {
    val sourceSig = sourceSig(clip, analysisWidth, analysisHeight)
    val request = previous.copy(
      clipId = clip.id,
      analysisWidth = analysisWidth,
      analysisHeight = analysisHeight,
      sourceSignature = sourceSig,
      paramsSignature = ClipCutoutSignature.params(params),
      engineVersion = ClipCutoutEngine.VERSION,
      state = CutoutProcessState.PENDING,
    )
    publish(request)
    val job = Job(clip.id)
    if (jobs.putIfAbsent(clip.id, job) != null) return null
    SubjectMaskWorker.submit(Runnable {
      try {
        val context = appContext()
        if (context == null) {
          publish(
            request.copy(
              state = CutoutProcessState.UNAVAILABLE,
              failure = "No application context to load the image from.",
              attempts = request.attempts + 1,
              processedAtMs = System.currentTimeMillis(),
            )
          )
          return@Runnable
        }
        publish(request.copy(state = CutoutProcessState.PROCESSING))
        runJob(context, clip, params, request.copy(state = CutoutProcessState.PROCESSING), analysisWidth, analysisHeight)
      } catch (t: Throwable) {
        Log.w(TAG, "Clip cutout processing failed for ${clip.id}", t)
        publish(
          request.copy(
            state = CutoutProcessState.UNAVAILABLE,
            failure = "Background removal failed on this device: " +
              "${t.javaClass.simpleName}${t.message?.let { m -> ": $m" } ?: ""}.",
            attempts = request.attempts + 1,
            processedAtMs = System.currentTimeMillis(),
          )
        )
      } finally {
        job.finished.set(true)
        jobs.remove(clip.id, job)
        job.signal.countDown()
      }
    })
    return null
  }

  /**
   * The job body: decode the source ONCE, segment it, store the files, publish the READY record.
   * Runs on the segmenter's single-thread executor (or inline for the export).
   */
  private fun runJob(
    context: Context,
    clip: VideoClip,
    params: BgRemoveParams,
    record: ClipCutoutRecord,
    analysisWidth: Int,
    analysisHeight: Int,
  ): ClipCutoutRecord {
    jobRunner?.let { custom -> return custom(context, clip, params, record, analysisWidth, analysisHeight) }
    if (!SubjectMaskWorker.isAvailable) {
      // The probe may still be running; a still image is allowed to wait once for it.
      SubjectMaskWorker.awaitProbeVerified(timeoutMs = 15_000L, context = context)
    }
    val bitmap = decodeSource(context, clip)
      ?: return record.copy(
        state = CutoutProcessState.UNAVAILABLE,
        failure = "The image could not be decoded: ${clip.uri}",
        attempts = record.attempts + 1,
        processedAtMs = System.currentTimeMillis(),
      ).also { publish(it) }
    return try {
      ClipCutoutMasks.processSource(
        context = context,
        clipId = clip.id,
        source = bitmap,
        record = record.copy(
          analysisWidth = analysisWidth,
          analysisHeight = analysisHeight,
        ),
        params = params,
        sourceSignature = sourceSig(clip, analysisWidth, analysisHeight),
      ).also { publish(it) }
    } finally {
      if (!bitmap.isRecycled) bitmap.recycle()
    }
  }

  /** Publishes a record and notifies the editor. Idempotent: identical records are not re-emitted. */
  private fun publish(record: ClipCutoutRecord) {
    if (lastPublished[record.clipId] == record) return
    lastPublished[record.clipId] = record
    ClipCutoutStore.publish(record)
    SubjectCutoutRegistry.noteClipCutout(record)
    if (record.state == CutoutProcessState.READY) {
      onPersist?.invoke(record.clipId, record)
      onReady?.invoke(record.clipId)
    } else if (record.state == CutoutProcessState.UNAVAILABLE) {
      onPersist?.invoke(record.clipId, record)
      onReady?.invoke(record.clipId)
    }
  }

  /** Decodes the clip's source picture, bounded to the analysis size (a 100 Mpx photo is fine). */
  private fun decodeSource(context: Context, clip: VideoClip): Bitmap? {
    return try {
      val uri = Uri.parse(clip.uri)
      val longSide = ClipCutoutEngine.ANALYSIS_LONG_SIDE
      val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
      if (uri.scheme == "content") {
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
      } else {
        val path = if (uri.scheme == "file") uri.path ?: clip.uri else clip.uri
        BitmapFactory.decodeFile(path, opts)
      }
      var sample = 1
      while (opts.outWidth / (sample * 2) >= longSide && opts.outHeight / (sample * 2) >= longSide) sample *= 2
      val decodeOpts = BitmapFactory.Options().apply {
        inSampleSize = sample
        inPreferredConfig = Bitmap.Config.ARGB_8888
      }
      val bmp = if (uri.scheme == "content") {
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, decodeOpts) }
      } else {
        val path = if (uri.scheme == "file") uri.path ?: clip.uri else clip.uri
        BitmapFactory.decodeFile(path, decodeOpts)
      } ?: return null
      val target = ClipCutoutEngine.analysisSize(bmp.width.toFloat() / bmp.height.toFloat())
      if (bmp.width <= target.first && bmp.height <= target.second) return bmp
      val scaled = Bitmap.createScaledBitmap(bmp, target.first, target.second, true)
      if (scaled !== bmp) bmp.recycle()
      scaled
    } catch (t: Throwable) {
      Log.w(TAG, "Could not decode source image ${clip.uri}", t)
      null
    }
  }

  @Volatile
  private var contextRef: Context? = null

  /** Wires the application context once, from the ViewModel (before any render can ask for a mask). */
  fun init(context: Context) {
    contextRef = context.applicationContext
    ClipCutoutStore.init(context)
  }

  private fun appContext(): Context? = contextRef
}
