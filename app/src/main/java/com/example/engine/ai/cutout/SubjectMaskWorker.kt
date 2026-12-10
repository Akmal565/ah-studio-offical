package com.example.engine.ai.cutout

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.sdkinternal.MlKitContext
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenter
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Short name for the bundled selfie segmenter's client type (clashes with the subject one). */
private typealias SelfieSegmenterClient = com.google.mlkit.vision.segmentation.Segmenter

/**
 * Honest, process-wide state of the on-device person-segmentation models. The panel reads this
 * instead of guessing from a boolean: [Checking] until the background probe finishes,
 * [Available] once a REAL model has been built AND verified with a real inference, and
 * [Unavailable] — with the actual technical reason — when every model failed to initialize.
 */
sealed class SegmentationAvailability {
  /** The probe (client construction + verification inference) has not finished yet. */
  object Checking : SegmentationAvailability()

  /** At least one REAL model is verified working on this device. [engine] names it for diagnostics. */
  data class Available(val engine: String) : SegmentationAvailability()

  /** No usable model. [reason] carries the actual exception(s) observed, never a generic guess. */
  data class Unavailable(val reason: String) : SegmentationAvailability()
}

/**
 * Pure decision core of the model probe (no Android types, JVM-testable). Turns the individual
 * probe outcomes into the honest availability state plus the failure string to record.
 *
 * Engine priority: the BUNDLED selfie model first (its file ships inside the APK, so it must work
 * on every device — if it fails to build or verify, that is a hard failure worth reporting), then
 * the play-services subject model. A subject verification that only proves "model not installed"
 * is a hard failure of that engine (it cannot run at all); other subject verification notes are
 * recorded but do not disqualify it — the per-frame path reports what actually happens.
 */
object SegmentationProbeVerdict {
  const val NOT_INSTALLED_PREFIX = "not installed"

  /**
   * @return the honest [SegmentationAvailability] plus the failure string to record
   *   (null when a model is usable).
   */
  fun of(
    subjectError: String?,
    selfieError: String?,
    selfieVerifyError: String?,
    subjectNotInstalled: Boolean,
    subjectVerifyNote: String?,
  ): Pair<SegmentationAvailability, String?> {
    if (selfieError == null && selfieVerifyError == null) {
      return SegmentationAvailability.Available("bundled offline selfie model (ships in the APK)") to null
    }
    if (subjectError == null && !subjectNotInstalled) {
      return SegmentationAvailability.Available("play-services subject model") to null
    }
    val reasons = buildList {
      selfieError?.let { add("bundled selfie model: $it") }
      selfieVerifyError?.let { add("bundled selfie model verification: $it") }
      subjectError?.let { add("play-services subject model: $it") }
      if (subjectNotInstalled) add("play-services subject model: $NOT_INSTALLED_PREFIX on this device")
      subjectVerifyNote?.let { add("play-services subject model verification: $it") }
    }
    val reason = reasons.joinToString("; ")
      .ifBlank { "no on-device person segmentation model could be initialized" }
    return SegmentationAvailability.Unavailable(reason) to reason
  }
}

/** A subject mask: one confidence byte (0..255) per pixel, rows stored BOTTOM-UP (GL texture order). */
class SubjectMaskPixels(val width: Int, val height: Int, val alpha: ByteArray)

/** A finished mask tagged with the frame bucket / epoch it was computed for. */
class SubjectMaskResult(
  val pixels: SubjectMaskPixels,
  val bucket: Long,
  val epoch: Int,
  /**
   * Subject displacement per MICROSECOND of timeline between the previous analysed frame and this
   * one (uv/µs, translation only), or null when it could not be estimated. The preview extrapolates
   * it over the mask's age so the matte follows a moving subject between segmentations.
   */
  val motionUvPerUs: FloatArray? = null,
  /** Timeline time of the frame this mask was computed from. */
  val keyUs: Long = 0L,
)

/** Pure array helpers (no Android types) so they can be unit-tested on the JVM. */
object MaskGeometry {

  /** Rotates a row-major image clockwise by [deg] (0/90/180/270). Dimensions swap for 90/270. */
  fun rotateCw(src: IntArray, w: Int, h: Int, deg: Int): IntArray {
    val d = ((deg % 360) + 360) % 360
    if (d == 0) return src
    val out = IntArray(src.size)
    for (y in 0 until h) for (x in 0 until w) {
      val v = src[y * w + x]
      when (d) {
        90 -> out[x * h + (h - 1 - y)] = v
        180 -> out[(h - 1 - y) * w + (w - 1 - x)] = v
        270 -> out[(w - 1 - x) * h + y] = v
        else -> return src
      }
    }
    return out
  }

  fun rotateCw(src: ByteArray, w: Int, h: Int, deg: Int): ByteArray {
    val d = ((deg % 360) + 360) % 360
    if (d == 0) return src
    val out = ByteArray(src.size)
    for (y in 0 until h) for (x in 0 until w) {
      val v = src[y * w + x]
      when (d) {
        90 -> out[x * h + (h - 1 - y)] = v
        180 -> out[(h - 1 - y) * w + (w - 1 - x)] = v
        270 -> out[(w - 1 - x) * h + y] = v
        else -> return src
      }
    }
    return out
  }

  /** Image dimensions after a clockwise rotation by [deg]. */
  fun rotatedSize(w: Int, h: Int, deg: Int): Pair<Int, Int> {
    val d = ((deg % 360) + 360) % 360
    return if (d == 90 || d == 270) Pair(h, w) else Pair(w, h)
  }

  /** Flips row order (top-down <-> bottom-up). */
  /**
   * Writes foreground alpha from [mask] onto [srcArgb]. First array is the cutout, second is the gray matte.
   * Null when the arrays disagree or are empty.
   */
  fun compositeForeground(srcArgb: IntArray, mask: ByteArray): Pair<IntArray, IntArray>? {
    if (srcArgb.isEmpty() || srcArgb.size != mask.size) return null
    val cutout = IntArray(srcArgb.size)
    val matte = IntArray(srcArgb.size)
    for (i in srcArgb.indices) {
      val a = mask[i].toInt() and 0xff
      cutout[i] = (a shl 24) or (srcArgb[i] and 0x00ffffff)
      matte[i] = (0xFF shl 24) or (a shl 16) or (a shl 8) or a
    }
    return cutout to matte
  }

  fun flipRows(src: ByteArray, w: Int, h: Int): ByteArray {
    val out = ByteArray(src.size)
    for (y in 0 until h) System.arraycopy(src, y * w, out, (h - 1 - y) * w, w)
    return out
  }

  /**
   * Builds a top-down opaque ARGB image from bottom-up RGBA readback bytes
   * (glReadPixels order), compositing any transparency over black.
   */
  fun rgbaBottomUpToArgb(rgba: ByteArray, w: Int, h: Int): IntArray {
    val px = IntArray(w * h)
    for (y in 0 until h) {
      val srcRow = (h - 1 - y) * w * 4
      for (x in 0 until w) {
        val o = srcRow + x * 4
        var r = rgba[o].toInt() and 0xFF
        var g = rgba[o + 1].toInt() and 0xFF
        var b = rgba[o + 2].toInt() and 0xFF
        val a = rgba[o + 3].toInt() and 0xFF
        if (a < 255) { r = r * a / 255; g = g * a / 255; b = b * a / 255 }
        px[y * w + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
      }
    }
    return px
  }
}

/**
 * Runs the on-device ML Kit person segmenters off the GL thread.
 * Two REAL on-device models back every mask consumer (AI cutout + mask-based Body Effects):
 *  1. The unbundled SubjectSegmenter (play-services-mlkit-subject-segmentation) when Google Play
 *     services has actually downloaded its model — usually the better multi-person mask.
 *  2. The BUNDLED selfie segmenter (com.google.mlkit:segmentation-selfie) whose model ships inside
 *     the APK, so segmentation works on every device even without the Play-services model.
 * The worker tries 1 first and transparently falls back to 2 — same confidence-mask decode,
 * no mock data.
 *
 * INITIALIZATION (why this is a probe and not `by lazy`): the previous lazy clients ran on the
 * MAIN thread during panel composition, swallowed every exception, cached a failure for the whole
 * process and never verified that a constructed client can actually run the model. The result was
 * the misleading "No person segmentation model on this device" state with zero diagnostics. Now a
 * one-shot background probe builds BOTH clients, VERIFIES the bundled model with a real inference
 * (real model, real output — the verification mask is validated for dimensions/decodability and
 * then discarded, never rendered) and publishes the honest outcome on [availability].
 * [resetAvailability] (panel Retry) really tears down and re-probes instead of flipping a flag.
 *
 * INITIALIZATION REPAIR (device-reported bare NullPointerException from BOTH getClient calls):
 * every ML Kit getClient() resolves its engine through the process-wide component registry
 * (MlKitContext -> ComponentRuntime). That registry is normally built once by the manifest's
 * MlKitInitProvider, whose discovery SILENTLY tolerates an unreadable manifest (it logs and
 * returns an empty registrar list) and which never re-runs after a process starts. When the
 * registry is missing the segmentation components, AbstractComponentContainer.get() returns
 * null and getClient() dereferences it — a bare NullPointerException with no message, exactly
 * the panel text. The probe now (1) runs the documented manual initialization
 * (MlKitContext.initializeIfNeeded, idempotent — a no-op when the provider already succeeded)
 * with a context supplied by the caller, and (2) when a client construction still fails, it
 * measures the component registry on this device (manifest metadata entries + registrar class
 * visibility) and records that with the failure, so the report names the true broken stage
 * instead of a bare exception class.
 *
 * Input is the raw GL readback of a texture; output is a mask in the SAME orientation as that texture,
 * so it can be sampled with the texture's own UVs without any placement maths.
 */
object SubjectMaskWorker {
  private const val TAG = "SubjectMaskWorker"
  /** First use may have to fetch the on-device model, which is slower than a steady-state frame. */
  private const val TIMEOUT_S = 10L

  /**
   * Why the last segmentation attempt failed, in words the panel can show the user. Null while the
   * segmenter has never failed. Never a placeholder: only set when something actually went wrong.
   */
  @Volatile
  var lastFailure: String? = null
    private set

  /**
   * True when the last analyse() verdict was "no person detected on this frame" — a CORRECT
   * model result, not a failure. Consumers (SubjectCutoutStage) use it to keep such verdicts
   * out of the 3-strike UNAVAILABLE latch: the person can walk back into the frame, and the
   * UI reports the condition through the person-presence channel instead of a red chip.
   */
  @Volatile
  var lastFailureWasEmptyFrame: Boolean = false
    private set

  /**
   * True while the startup probe is still verifying a model. analyse() returns null with
   * "still initializing" in this window; three preview frames (~100ms apart) used to latch
   * UNAVAILABLE before the model had its first real chance — consumers skip strike counting
   * while this is true.
   */
  val isProbeChecking: Boolean get() = _availability.value is SegmentationAvailability.Checking

  /**
   * A mask mean-confidence below this (~1/255) is treated as "no person on this frame": the
   * model answered with an essentially all-zero foreground. A REAL subject occupying even 3%
   * of the frame at 60% confidence has a mean of ~0.018 — two orders of magnitude above the
   * guard — so the threshold can never swallow a genuine detection. Without this guard the
   * all-zero mask decoded "successfully", the mask stage legitimately drew nothing, and the
   * panel kept showing the preset as selected with NO indication why (the reported
   * "body effect added but nothing shows" symptom class).
   */
  const val EMPTY_MASK_MEAN_CONFIDENCE = 0.004f

  /**
   * Records a failure observed OUTSIDE the worker (e.g. the GL mask readback in
   * SubjectCutoutStage) so the panel's red chip states the real reason instead of a stale one.
   */
  fun reportExternalFailure(reason: String) {
    lastFailure = reason
    lastFailureWasEmptyFrame = false
  }

  private val executor: ExecutorService = Executors.newSingleThreadExecutor { r ->
    Thread(r, "subject-cutout").apply {
      isDaemon = true
      priority = Thread.NORM_PRIORITY - 1
    }
  }

  /** Play-services subject client; null until the probe builds it (or after it failed). */
  @Volatile
  private var segmenter: SubjectSegmenter? = null

  /**
   * The BUNDLED person-segmentation model: the model file ships inside the APK, so this client
   * loads (and produces real masks) on every device — no Play-services download involved.
   * Raw-size masks keep the confidence buffer at the input's exact pixel count, which the
   * downstream decode already assumes.
   */
  @Volatile
  private var selfieSegmenter: SelfieSegmenterClient? = null

  private val _availability = MutableStateFlow<SegmentationAvailability>(SegmentationAvailability.Checking)

  /** Observable, honest model state — the panel collects this instead of probing inline. */
  val availability: StateFlow<SegmentationAvailability> = _availability.asStateFlow()

  /** True once the probe has VERIFIED at least one real model on this device. Never blocks. */
  val isAvailable: Boolean get() = _availability.value is SegmentationAvailability.Available

  /**
   * Sticky marker: the Play-services subject model is missing on this device (NOT_INSTALLED and
   * friends). After the first such failure the worker stops paying that round-trip per frame and
   * goes straight to the bundled model. Cleared by [resetAvailability].
   */
  @Volatile
  private var subjectModelMissing = false

  /**
   * Application context for the manual ML Kit initialization + registry diagnostics. Optional:
   * context-bearing callers (the ViewModel) pass it; the GL frame path calls [ensureProbed]
   * without one. Null until then — the probe still runs, it just cannot self-heal/report the
   * registry state.
   */
  @Volatile
  private var appContext: Context? = null

  private val probeStarted = AtomicBoolean(false)

  /** Kicks the one-shot model probe off the caller thread. Idempotent; safe to call repeatedly. */
  fun ensureProbed(context: Context? = null) {
    if (context != null) appContext = context.applicationContext
    if (probeStarted.compareAndSet(false, true)) {
      submit { probe() }
    }
  }

  /**
   * Panel Retry: REALLY rebuilds the model clients and re-verifies them. The play-services model
   * may have installed since the last attempt, and a transient construction failure must not stay
   * latched for the whole process. Replaced clients are closed (both ML Kit segmenters are
   * AutoCloseable) so a retry never leaks the previous native pipeline.
   */
  fun resetAvailability(context: Context? = null) {
    subjectModelMissing = false
    closeClient(segmenter); segmenter = null
    closeClient(selfieSegmenter); selfieSegmenter = null
    lastFailure = null
    _availability.value = SegmentationAvailability.Checking
    probeStarted.set(false)
    ensureProbed(context)
  }

  /** Both ML Kit segmenter clients are AutoCloseable; close failures are logged, never fatal. */
  private fun closeClient(client: Any?) {
    (client as? AutoCloseable)?.let { c ->
      runCatching { c.close() }.onFailure { Log.w(TAG, "Segmenter close failed", it) }
    }
  }

  /**
   * Names the two registrar classes whose absence silently empties the component registry:
   * firebase-components loads them by REFLECTION from manifest metadata, and both a missing
   * class and an unreadable metadata bundle skip them WITHOUT any exception reaching callers.
   */
  private const val SELFIE_REGISTRAR = "com.google.mlkit.vision.segmentation.internal.SegmentationRegistrar"
  private const val SUBJECT_REGISTRAR =
    "com.google.mlkit.vision.segmentation.subject.internal.SubjectSegmentationRegistrar"

  /**
   * Measures the on-device ML Kit component registry so a broken one is REPORTED, not guessed:
   * how many registrar entries the manifest metadata serves and whether the two segmentation
   * registrars are loadable. Null (and skipped) when no context was supplied.
   */
  private fun registryDiagnostic(context: Context?): String? {
    if (context == null) return null
    val entries = try {
      val service = ComponentName(
        context.packageName,
        "com.google.mlkit.common.internal.MlKitComponentDiscoveryService",
      )
      context.packageManager
        .getServiceInfo(service, PackageManager.GET_META_DATA)
        .metaData
        ?.keySet()
        ?.count { it.startsWith("com.google.firebase.components:") }
        ?: 0
    } catch (t: Throwable) {
      Log.w(TAG, "Component registry metadata unreadable", t)
      return "component registry unreadable (${t.javaClass.simpleName})"
    }
    val selfieVisible = registrarLoadable(SELFIE_REGISTRAR)
    val subjectVisible = registrarLoadable(SUBJECT_REGISTRAR)
    return "component registry: $entries registrar entries, selfie registrar loadable=$selfieVisible, subject registrar loadable=$subjectVisible"
  }

  private fun registrarLoadable(name: String): Boolean =
    try {
      Class.forName(name) != null
    } catch (t: Throwable) {
      false
    }

  /**
   * Builds both clients, verifies the bundled one with a real inference, publishes the verdict.
   * Explicit initialization runs first: the manifest provider may have been skipped or have
   * silently discovered nothing, and initializeIfNeeded is the documented, idempotent repair.
   */
  private fun probe() {
    val context = appContext
    if (context != null) {
      try {
        MlKitContext.initializeIfNeeded(context)
      } catch (t: Throwable) {
        Log.w(TAG, "Manual MlKitContext initialization failed", t)
      }
    }
    val registryNote = registryDiagnostic(context)
    val subjectError = buildSubjectClient(registryNote)
    val selfieError = buildSelfieClient(registryNote)
    val selfieVerifyError = selfieSegmenter?.let { verifySelfie(it) }
    var subjectNotInstalled = false
    var subjectVerifyNote: String? = null
    if (segmenter != null) {
      val (notInstalled, note) = verifySubject(segmenter!!)
      subjectNotInstalled = notInstalled
      subjectVerifyNote = note
      if (notInstalled) subjectModelMissing = true
    }
    val (state, failure) = SegmentationProbeVerdict.of(
      subjectError, selfieError, selfieVerifyError, subjectNotInstalled, subjectVerifyNote
    )
    _availability.value = state
    if (failure != null && lastFailure == null) lastFailure = failure
    when (state) {
      is SegmentationAvailability.Available ->
        Log.i(TAG, "Person segmentation verified: ${state.engine}")
      is SegmentationAvailability.Unavailable ->
        Log.w(TAG, "Person segmentation unavailable: ${state.reason}")
      SegmentationAvailability.Checking -> {}
    }
  }

  /**
   * A bare NullPointerException out of getClient() is never the app's own null — it is the
   * component registry handing back a null engine (unregistered component). When that
   * happens the registry measurement says WHICH stage is broken on this device; other
   * exceptions keep their own (usually self-explanatory) text.
   */
  private fun describeClientFailure(t: Throwable, registryNote: String?): String {
    val base = "${t.javaClass.simpleName}${t.message?.let { m -> ": $m" } ?: ""}"
    return if (registryNote != null && t is NullPointerException) "$base ($registryNote)" else base
  }

  /** @return null on success, otherwise the real technical error for the panel/diagnostics. */
  private fun buildSubjectClient(registryNote: String? = null): String? =
    runCatching {
      segmenter = SubjectSegmentation.getClient(
        SubjectSegmenterOptions.Builder()
          .enableForegroundConfidenceMask()
          .build()
      )
      null
    }.getOrElse {
      Log.w(TAG, "Subject segmenter unavailable", it)
      describeClientFailure(it, registryNote)
    }

  /** @return null on success, otherwise the real technical error for the panel/diagnostics. */
  private fun buildSelfieClient(registryNote: String? = null): String? =
    runCatching {
      selfieSegmenter = com.google.mlkit.vision.segmentation.Segmentation.getClient(
        com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions.Builder()
          .enableRawSizeMask()
          .build()
      )
      null
    }.getOrElse {
      Log.w(TAG, "Bundled selfie segmenter unavailable", it)
      describeClientFailure(it, registryNote)
    }

  /**
   * VERIFIES the bundled model with a real inference on a small real bitmap: the model file is
   * loaded by the MediaPipe runtime, the graph runs, and the confidence buffer must decode.
   * The verification output is validated for dimensions/decodability and discarded — it is never
   * used as a frame mask, so no fake data ever reaches a render.
   * @return null when verified, otherwise the actual failure reason.
   */
  private fun verifySelfie(seg: SelfieSegmenterClient): String? = try {
    // 256x256 on purpose: the bundled model's RAW-SIZE output has a 256px minimum on some
    // runtimes — a smaller verification input comes back as a 256x256 mask and a strict
    // dims==input check would falsely mark a WORKING model unavailable (measured on the
    // CI emulator: "raw-size mask 256x256 != 64 x 64 input" while per-frame 256-long-side
    // masks decode fine). 256x256 matches the model's native output on every runtime, so
    // the strict equality still proves real inference happened.
    val size = 256
    val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val result = try {
      bmp.eraseColor(0xFF88AACC.toInt())
      Tasks.await(seg.process(InputImage.fromBitmap(bmp, 0)), TIMEOUT_S, TimeUnit.SECONDS)
    } finally {
      bmp.recycle()
    }
    when {
      result.width != size || result.height != size ->
        "raw-size mask ${result.width}x${result.height} != $size x $size input"
      MaskDecoding.confidenceToBytes(result.buffer, size * size) == null ->
        "confidence buffer unreadable (${result.buffer.javaClass.simpleName})"
      else -> null
    }
  } catch (t: Throwable) {
    Log.w(TAG, "Bundled selfie model verification failed", t)
    "${t.javaClass.simpleName}${t.message?.let { m -> ": $m" } ?: ""}"
  }

  /**
   * Best-effort verification of the play-services subject model: proves the model is actually
   * installed and answers. @return (notInstalled, note) — notInstalled marks the hard failure.
   */
  private fun verifySubject(seg: SubjectSegmenter): Pair<Boolean, String?> = try {
    val size = 64
    val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val result = try {
      bmp.eraseColor(0xFF88AACC.toInt())
      Tasks.await(seg.process(InputImage.fromBitmap(bmp, 0)), TIMEOUT_S, TimeUnit.SECONDS)
    } finally {
      bmp.recycle()
    }
    val mask = result.foregroundConfidenceMask
    if (mask == null) {
      false to "no foreground confidence mask returned"
    } else if (MaskDecoding.confidenceToBytes(mask, size * size) == null) {
      false to "confidence mask unreadable"
    } else {
      false to null
    }
  } catch (t: Throwable) {
    Log.w(TAG, "Subject model verification failed", t)
    if (isModelMissing(t)) true to "${SegmentationProbeVerdict.NOT_INSTALLED_PREFIX}: ${t.javaClass.simpleName}${t.message?.let { m -> ": $m" } ?: ""}"
    else false to "${t.javaClass.simpleName}${t.message?.let { m -> ": $m" } ?: ""}"
  }

  fun submit(job: Runnable) {
    runCatching { executor.execute(job) }
  }

  /**
   * Blocks the CALLING thread (never the worker — the probe runs there) until the one-shot
   * probe has published a real verdict, or [timeoutMs] elapsed. Kicks the probe when it has
   * not started yet. Returns [isAvailable].
   *
   * Why this exists: the deterministic export path segments ON the GL thread and used to call
   * [analyse] while the probe was still loading the model — every early export bucket failed,
   * three failures latched CutoutStatus.UNAVAILABLE, and the whole export lost its masks even
   * though the bundled model was perfectly fine a second later. A bounded wait turns that race
   * into a one-time start-up delay on exactly the frames that must not pass through.
   */
  fun awaitProbeVerified(timeoutMs: Long, context: Context? = null): Boolean {
    ensureProbed(context)
    val deadline = System.currentTimeMillis() + timeoutMs.coerceAtLeast(0L)
    while (_availability.value is SegmentationAvailability.Checking) {
      if (System.currentTimeMillis() >= deadline) break
      try {
        Thread.sleep(50)
      } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        break
      }
    }
    return isAvailable
  }

  /**
   * Runs the subject segmenter, then the bundled selfie segmenter, and returns the first usable
   * foreground confidence buffer (one float per pixel, upright, at least [pixelCount] entries).
   * Both ML Kit segmenters hand back a confidence buffer (FloatBuffer for the subject model,
   * ByteBuffer for the bundled model) — MaskDecoding reads both layouts.
   */
  private fun segmentUpright(bitmap: Bitmap, pixelCount: Int): java.nio.Buffer? {
    val subjectMask = maskFromSubject(bitmap)
    if (subjectMask != null && subjectMask.capacity() >= pixelCount) return subjectMask
    val selfieMask = maskFromSelfie(bitmap)
    if (selfieMask != null && selfieMask.capacity() >= pixelCount) return selfieMask
    return null
  }

  /** Play-services subject model; null/failure signals fall through to the bundled model. */
  private fun maskFromSubject(bitmap: Bitmap): java.nio.Buffer? {
    val seg = segmenter ?: return null
    if (subjectModelMissing) return null
    return try {
      val result = Tasks.await(seg.process(InputImage.fromBitmap(bitmap, 0)), TIMEOUT_S, TimeUnit.SECONDS)
      result.foregroundConfidenceMask
    } catch (t: Throwable) {
      if (isModelMissing(t)) {
        subjectModelMissing = true
        Log.i(TAG, "Play-services subject model not usable on this device; using the bundled model", t)
      } else {
        Log.w(TAG, "Subject segmentation failed; trying the bundled model", t)
      }
      null
    }
  }

  /** The bundled model — same confidence-mask contract, no availability dependency. */
  private fun maskFromSelfie(bitmap: Bitmap): java.nio.Buffer? {
    val seg = selfieSegmenter ?: return null
    return try {
      val result = Tasks.await(seg.process(InputImage.fromBitmap(bitmap, 0)), TIMEOUT_S, TimeUnit.SECONDS)
      // Raw-size masks come back at the MODEL's native grid (256-class), not at the input's —
      // measured on-device: "Bundled mask 256x256 != input 480x840". The old strict dims
      // equality therefore dropped EVERY real frame mask (only the 256x256 probe input could
      // pass the check), which is exactly the "probe says Available but no frame ever gets a
      // mask" signature the device tests caught. Decode the native confidence buffer and
      // resample it onto the input grid with the existing nearest-neighbour helper: real
      // model output, interpolated — never invented, never faked.
      if (result.width == bitmap.width && result.height == bitmap.height) {
        result.buffer
      } else {
        val native = MaskDecoding.confidenceToBytes(result.buffer, result.width * result.height)
        if (native == null) {
          Log.w(TAG, "Bundled mask ${result.width}x${result.height} could not be decoded; dropping frame mask")
          null
        } else {
          java.nio.ByteBuffer.wrap(
            MaskDecoding.resampleNearest(native, result.width, result.height, bitmap.width, bitmap.height)
          )
        }
      }
    } catch (t: Throwable) {
      Log.w(TAG, "Bundled selfie segmentation failed", t)
      null
    }
  }

  private fun isModelMissing(t: Throwable): Boolean {
    var cur: Throwable? = t
    while (cur != null) {
      if (cur is com.google.mlkit.common.MlKitException) return true
      if (cur.message?.contains("model", ignoreCase = true) == true) return true
      cur = cur.cause
    }
    return false
  }

  /**
   * @param rgba glReadPixels bytes (RGBA, rows bottom-up), [w] x [h]
   * @param rotationDeg clockwise rotation that makes the texture content upright (0 for already-upright content)
   * @return mask in the texture's own orientation (rows bottom-up), or null if segmentation failed
   */
  fun analyse(rgba: ByteArray, w: Int, h: Int, rotationDeg: Int): SubjectMaskPixels? {
    if (w <= 0 || h <= 0 || rgba.size < w * h * 4) {
      // A silent null here used to look identical to a model failure (3 of them latched
      // UNAVAILABLE with reason=null): record the real reason so the chip and the logs differ.
      Log.w(TAG, "analyse() rejected the readback buffer: w=$w h=$h bytes=${rgba.size} (need ${maxOf(0, w) * maxOf(0, h) * 4})")
      lastFailure = "The person-mask frame buffer was invalid (size mismatch)."
      lastFailureWasEmptyFrame = false
      return null
    }
    if (!isAvailable) {
      // First mask request also kicks the probe — it runs on this same single-thread executor,
      // so the NEXT frame benefits even when this one must pass through honestly.
      ensureProbed()
      if (lastFailure == null) {
        lastFailure = when (val a = _availability.value) {
          is SegmentationAvailability.Unavailable -> a.reason
          else -> "Person segmentation is still initializing; try again in a moment."
        }
      }
      return null
    }
    val rot = ((rotationDeg % 360) + 360) % 360
    var bitmap: Bitmap? = null
    try {
      val argb = MaskGeometry.rgbaBottomUpToArgb(rgba, w, h)
      val (rw, rh) = MaskGeometry.rotatedSize(w, h, rot)
      val upright = MaskGeometry.rotateCw(argb, w, h, rot)
      bitmap = Bitmap.createBitmap(rw, rh, Bitmap.Config.ARGB_8888)
      bitmap.setPixels(upright, 0, rw, 0, 0, rw, rh)

      val n = rw * rh
      val confidence = segmentUpright(bitmap, n)
      if (confidence == null) {
        // Name the engines so a device report says WHICH model failed (probe verified one of
        // them on a synthetic square input; per-frame inference can still fail here).
        Log.w(
          TAG,
          "analyse: no usable mask (subjectClient=${segmenter != null}, subjectMissing=$subjectModelMissing, " +
            "selfieClient=${selfieSegmenter != null}, workerFailure=${lastFailure ?: "none"})"
        )
        lastFailure = "Person segmentation returned no usable mask for this frame."
        lastFailureWasEmptyFrame = false
        return null
      }
      // ML Kit hands back the confidence mask as a buffer of floats (one per pixel); MaskDecoding reads
      // both the typed-float and the raw-byte layouts instead of assuming one of them.
      val topDown = MaskDecoding.confidenceToBytes(confidence, n)
      if (topDown == null) {
        lastFailure = "The segmentation model returned no usable mask for this frame."
        lastFailureWasEmptyFrame = false
        return null
      }
      // Empty-frame verdict: an essentially all-zero foreground is the model CORRECTLY
      // reporting that no person is visible. Surface it as a distinct condition (never a
      // red-chip model failure) instead of "successfully" producing a mask that renders
      // nothing with zero explanation.
      val mean = MaskDecoding.meanConfidence(topDown)
      if (mean < EMPTY_MASK_MEAN_CONFIDENCE) {
        // One measured line: an all-zero answer from an "Available" model was invisible —
        // no latch, no strike, no log — and looked identical to the pipeline silently doing
        // nothing (the "preset committed, nothing renders" report class).
        Log.i(
          TAG,
          String.format(
            "analyse: empty mask verdict %dx%d rot=%d mean=%.5f (< %.3f) — the model correctly reports no person on this frame",
            w, h, rot, mean, EMPTY_MASK_MEAN_CONFIDENCE
          )
        )
        lastFailure = "No person detected on this frame."
        lastFailureWasEmptyFrame = true
        return null
      }
      lastFailure = null
      lastFailureWasEmptyFrame = false
      // Undo the analysis rotation, then convert to GL (bottom-up) row order.
      val back = MaskGeometry.rotateCw(topDown, rw, rh, (360 - rot) % 360)
      return SubjectMaskPixels(w, h, MaskGeometry.flipRows(back, w, h))
    } catch (t: Throwable) {
      Log.w(TAG, "Subject segmentation failed", t)
      // Record the REAL reason: the stage's 3-strike latch reports lastFailure to the panel's
      // red chip — a swallowed exception here left the chip describing a stale/absent reason.
      lastFailure = t.message ?: t.javaClass.simpleName
      lastFailureWasEmptyFrame = false
      return null
    } finally {
      bitmap?.recycle()
    }
  }

  /**
   * Foreground confidence, one byte per pixel, top-down, matching [bitmap]'s orientation.
   * Null when no on-device segmentation model can run or the frame cannot be segmented.
   * Does not invent a mask.
   */
  fun segmentTopDown(bitmap: Bitmap): ByteArray? {
    if (bitmap.width <= 0 || bitmap.height <= 0) return null
    if (!isAvailable) {
      ensureProbed()
      if (lastFailure == null) {
        lastFailure = when (val a = _availability.value) {
          is SegmentationAvailability.Unavailable -> a.reason
          else -> "Person segmentation is still initializing; try again in a moment."
        }
      }
      return null
    }
    return try {
      val n = bitmap.width * bitmap.height
      val confidence = segmentUpright(bitmap, n)
      if (confidence == null) {
        lastFailure = "Person segmentation returned no usable mask for this frame."
        return null
      }
      val bytes = MaskDecoding.confidenceToBytes(confidence, n)
      if (bytes == null) {
        lastFailure = "The segmentation model returned no usable mask for this frame."
        return null
      }
      lastFailure = null
      bytes
    } catch (t: Throwable) {
      lastFailure = when (t) {
        is java.util.concurrent.TimeoutException, is java.util.concurrent.ExecutionException ->
          "The on-device subject model did not answer in time (${TIMEOUT_S}s). Retry, or remove the background from a still frame."
        else -> "Background removal failed on this device: ${t.javaClass.simpleName}${t.message?.let { ": $it" } ?: ""}."
      }
      Log.w(TAG, "Subject segmentation failed", t)
      null
    }
  }

  /**
   * Applies a top-down foreground mask to [source]. Returns the transparent cutout and a gray matte.
   * Null when the mask does not cover the bitmap. Does not invent pixels and does not recycle [source].
   */
  fun applyForeground(source: Bitmap, mask: ByteArray): Pair<Bitmap, Bitmap>? {
    val w = source.width
    val h = source.height
    if (w <= 0 || h <= 0 || mask.size < w * h) return null
    val src = IntArray(w * h)
    source.getPixels(src, 0, w, 0, 0, w, h)
    val (cutoutPx, mattePx) = MaskGeometry.compositeForeground(src, mask.copyOf(w * h)) ?: return null
    val cutout = Bitmap.createBitmap(cutoutPx, w, h, Bitmap.Config.ARGB_8888)
    val matte = Bitmap.createBitmap(mattePx, w, h, Bitmap.Config.ARGB_8888)
    return cutout to matte
  }

  /**
   * Identity of the segmenter that will actually run for a still-image mask, for the persistent
   * clip-level record ([com.example.engine.ai.cutout.ClipCutoutRecord.modelId]).
   *
   * Reported, never guessed: `id` names the model family the worker currently prefers, `version`
   * the availability verdict that decided it. A matte produced by an older identity is regenerated
   * by [com.example.engine.ai.cutout.ClipCutoutRunner] instead of being composited by a shader that
   * expects different confidence semantics.
   */
  fun modelInfo(): Pair<String, String> {
    val available = isAvailable
    val id = when {
      !available -> "unavailable"
      !subjectModelMissing -> "mlkit-subject-segmentation"
      else -> "mlkit-selfie-segmentation"
    }
    val version = when (val a = _availability.value) {
      is SegmentationAvailability.Available -> "v1-${a.engine.replace("[^A-Za-z0-9_-]".toRegex(), "_")}"
      is SegmentationAvailability.Unavailable -> "unavailable"
      else -> "checking"
    }
    return id to version
  }
}
