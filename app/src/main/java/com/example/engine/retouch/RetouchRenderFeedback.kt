package com.example.engine.retouch

/**
 * Real render feedback from the Retouch stage to the UI (the "Live preview" pill).
 *
 * The stage notes every PREVIEW pass it renders: whether the pass produced a CHANGED output
 * texture (the processed frame actually replaced the original) and how many face plans were
 * active. The overlay turns this into honest state instead of a static label:
 *
 *  - cyan dot  "Live preview"     -> the displayed frame IS the processed output;
 *  - amber dot "No face detected" -> retouch state is active but the last pass had no face
 *                                    geometry (empty mask -> pass-through; never pretend);
 *  - gray dot  "Live preview"     -> no retouch state on the clip yet (nothing to process);
 *  - while Hold-to-compare is on the "Original" badge already shows (bypass is render-only).
 *
 * Cheap volatile writes from the GL thread; the ViewModel samples it - no locks, no allocation
 * in the render path.
 */
object RetouchRenderFeedback {

  data class Snapshot(
    val renderedAtMs: Long,
    val clipId: String?,
    val changed: Boolean,
    val faceCount: Int,
    val active: Boolean,
    /** Real sampled input/output difference, when the stage could measure it. */
    val meanDelta: Float = 0f,
    val peakDelta: Int = 0,
    val changedFraction: Float = 0f,
    /**
     * Timestamp of the last VALID diff sample - deliberately NOT [renderedAtMs]. Frames render at
     * 30-60 fps while a diff is sampled about once a second, so sharing one timestamp made a
     * freshly rendered frame look "unmeasured" and the pill oscillated between LIVE and
     * LIVE_NO_CHANGE on every alternate poll. 0 = never measured.
     */
    val measuredAtMs: Long = 0L,
    /** True when at least one real diff sample exists and it has not been superseded. */
    val hasMeasurement: Boolean = false,
  ) {
    val isFresh: Boolean
      get() = renderedAtMs > 0 && kotlin.math.abs(System.currentTimeMillis() - renderedAtMs) < FRESH_WINDOW_MS

    /** A measurement stays usable well beyond one render tick (samples are ~1 s apart). */
    val isMeasurementFresh: Boolean
      get() = hasMeasurement && measuredAtMs > 0 &&
        kotlin.math.abs(System.currentTimeMillis() - measuredAtMs) < MEASUREMENT_WINDOW_MS

    /** The honest pill state (see the class doc). */
    val state: PillState
      get() = when {
        !active -> PillState.IDLE
        // A retained measurement drives the state, so the pill does not flicker between polls.
        isMeasurementFresh && changed -> PillState.LIVE
        isMeasurementFresh && !changed && faceCount == 0 -> PillState.NO_FACE
        isMeasurementFresh && !changed -> PillState.LIVE_NO_CHANGE
        // No measurement yet (or the stage has not rendered for a while): say so.
        isFresh && changed -> PillState.LIVE
        isFresh && !changed && faceCount == 0 -> PillState.NO_FACE
        isFresh && !changed -> PillState.LIVE_NO_CHANGE
        else -> PillState.IDLE
      }
  }

  enum class PillState { IDLE, LIVE, LIVE_NO_CHANGE, NO_FACE }

  /**
   * Why the retouch stage is not producing frames, when it is not.
   *
   * The stage used to latch itself off with nothing but a breadcrumb, so a user report of
   * "presets do nothing" was indistinguishable from "no face" or "intensity 0". Every
   * pass-through path now publishes its reason here and the UI can show it verbatim.
   */
  @Volatile private var blockedReason: String? = null

  fun noteBlocked(reason: String) {
    blockedReason = reason
  }

  fun clearBlocked() {
    blockedReason = null
  }

  fun blockedReasonText(): String? = blockedReason

  private const val FRESH_WINDOW_MS = 2500L

  /** A diff sample stays authoritative for this long (samples are ~1 s apart in preview). */
  private const val MEASUREMENT_WINDOW_MS = 4000L

  @Volatile private var renderedAtMs: Long = 0L
  @Volatile private var clipId: String? = null
  @Volatile private var changed: Boolean = false
  @Volatile private var faceCount: Int = 0
  @Volatile private var active: Boolean = false
  @Volatile private var meanDelta: Float = 0f
  @Volatile private var peakDelta: Int = 0
  @Volatile private var changedFraction: Float = 0f
  @Volatile private var measuredChanged: Boolean = false
  @Volatile private var measuredAtMs: Long = 0L
  @Volatile private var hasMeasurement: Boolean = false

  /**
   * Called by the stage after each PREVIEW pass (blocking == false).
   *
   * [diff] is the REAL sampled input/output difference when the stage measured one; the pill
   * and any UI readout use it so "the preset is doing something" is backed by pixel numbers
   * instead of a texture-id comparison.
   */
  fun notePreview(
    clipId: String,
    changed: Boolean,
    faceCount: Int,
    diff: com.example.engine.retouch.render.RetouchRenderEngine.PixelDiff? = null,
  ) {
    this.clipId = clipId
    this.faceCount = faceCount
    this.active = true
    this.renderedAtMs = System.currentTimeMillis()
    if (diff != null) {
      // A REAL sample: replace the retained one, and remember WHICH frame it describes.
      this.changed = changed
      this.meanDelta = diff.meanAbs
      this.peakDelta = diff.peakAbs
      this.changedFraction = diff.changedFraction
      this.measuredChanged = changed
      this.measuredAtMs = this.renderedAtMs
      this.hasMeasurement = true
    } else {
      // An UNSAMPLED frame (the diff is throttled to ~1 Hz): keep the last valid measurement
      // and its own timestamp. Zeroing the deltas here is what made the pill flicker between
      // LIVE and LIVE_NO_CHANGE. With a retained measurement that measurement wins over the
      // stage flag (anti-flicker); without one the stage's own texture comparison is the only
      // evidence, and ignoring it made the very first pass claim "no change" - dishonest in
      // exactly the way this pill exists to avoid.
      this.changed = if (hasMeasurement) measuredChanged else changed
    }
  }

  /**
   * Called when no diff can be taken (readback unsupported / face region unavailable). Keeps the
   * last valid numbers but marks the state so the UI can say "measuring..." instead of pretending.
   */
  fun noteMeasurementUnavailable() {
    if (!hasMeasurement) {
      changed = false
      meanDelta = 0f
      peakDelta = 0
      changedFraction = 0f
    }
  }

  /** The ViewModel clears this when the retouch panel opens on a clip with no retouch state. */
  fun markInactive() {
    active = false
  }

  fun snapshot(): Snapshot = Snapshot(
    renderedAtMs = renderedAtMs, clipId = clipId, changed = changed, faceCount = faceCount,
    active = active, meanDelta = meanDelta, peakDelta = peakDelta,
    changedFraction = changedFraction, measuredAtMs = measuredAtMs, hasMeasurement = hasMeasurement,
  )

  /** Test hook. */
  fun reset() {
    renderedAtMs = 0L; clipId = null; changed = false; faceCount = 0; active = false
    meanDelta = 0f; peakDelta = 0; changedFraction = 0f
    measuredChanged = false; measuredAtMs = 0L; hasMeasurement = false
  }
}
