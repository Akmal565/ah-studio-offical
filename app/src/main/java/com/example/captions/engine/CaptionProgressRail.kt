package com.ahstudio.captions.engine

import kotlin.math.exp
import kotlin.math.max

/**
 * Single monotonic progress "rail" for one Auto Captions run.
 *
 * Real pipeline events (decode chunk transcribed, whisper segment decoded, phase entered) are
 * reported through [emitReal]. The rail converts them into a UI journey that:
 *  - never moves backwards (a lower real value, e.g. the loop-recovery re-decode restarting its
 *    native percent from 0, is clamped to the current high-water mark);
 *  - never teleports (a large real jump is closed by an exponential chase with a gap-scaled time
 *    constant, so the bar climbs through intermediate values instead of leaping);
 *  - never stalls dead (while no real event arrives, an exponential "creep" keeps the bar moving
 *    slowly toward the phase [ceiling] supplied by the engine, and stops asymptotically — it can
 *    never cross into the next phase or reach 1 on its own, so creep is bounded honest pacing,
 *    never invented completion).
 *
 * All state transitions are guarded by one lock because real events arrive on the native
 * inference thread while [poll] runs on the run's ticker coroutine. Emissions are collected under
 * the lock and dispatched after unlock, so sinks (StateFlow writes) never run re-entrant.
 *
 * Time constants are constructor parameters so tests can run the same math on a fast clock.
 */
class CaptionProgressRail(
    private val nowMs: () -> Long = System::currentTimeMillis,
    /** Base seconds for the real-jump chase; scaled by jump size. */
    private val chaseBaseMs: Long = 300L,
    /** Extra seconds of chase per unit of jump distance (0.5 jump -> ~1.4s total ramp). */
    private val chasePerGapMs: Long = 2_200L,
    /** Idle time after the last real event before creep kicks in. */
    private val creepIdleMs: Long = 1_200L,
    /** Exponential time constant of the bounded creep toward the phase ceiling. */
    private val creepTauMs: Long = 45_000L,
    /** CP-04: faster creep time constant when the remaining creep gap is small (the 80%+ tail
     *  region): the old single 45 s tau made the last stretch crawl, reading as "stuck at 93%".
     *  Still bounded-honest pacing — the tail creep never crosses the phase ceiling. */
    private val creepTailTauMs: Long = 12_000L,
    /** Creep gaps smaller than this use the tail time constant. */
    private val creepTailGap: Float = 0.06f,
    /** Exponential time constant for phase-boundary events (fast ramp, never a teleport). */
    private val boundaryTauMs: Long = 600L,
    /** Minimum forward movement (or a stage change) required to emit. */
    private val emitDelta: Float = 0.0015f,
) {

    /** Highest fraction forwarded so far. Displayed progress and target never regress below it. */
    @Volatile private var highWater = 0f
    /** Latest real event value (>= highWater target the chase closes onto). */
    @Volatile private var target = 0f
    /** True when the pending target is a phase boundary (fast-ramp chase). */
    @Volatile private var targetIsBoundary = false
    /** Creep limit for the current phase; the engine always passes ceiling >= its real value. */
    @Volatile private var ceiling = 0f
    @Volatile private var lastStage: String = ""
    @Volatile private var lastRealMs: Long = 0L
    @Volatile private var lastAdvanceMs: Long = 0L
    @Volatile private var lastEmitted: Float = -1f
    @Volatile private var lastEmittedStage: String = ""
    @Volatile private var restartCount: Int = 0
    /** CP-10: terminal-state latch. Once the run ended (completed or failed), every rail
     *  emission below 1.0 is suppressed so a late ticker poll — which can still fire for one
     *  poll interval after the terminal state reached the UI — can never flicker the displayed
     *  ring backward (e.g. back to 99.5% 'Formatting captions…'). */
    @Volatile private var runEnded: Boolean = false

    private val lock = Any()

    data class Snapshot(val fraction: Float, val stage: String)

    /**
     * Reports a real pipeline event. [value] is the engine-mapped 0..1 fraction, [stage] the human
     * phase label, [ceiling] the furthest the bar may creep during this phase (>= [value] when the
     * engine maps it, enforced defensively here). [boundary] marks a phase edge (extraction done,
     * transcription done, speakers assigned...) — boundaries close with a fixed fast ramp instead
     * of the gap-scaled one, so the journey completes responsively without teleporting. Backward
     * values are clamped; forward values are approached through the exponential chase, and the
     * first chase step is emitted immediately so the bar reacts without waiting for the next tick.
     */
    fun emitReal(
        value: Float,
        stage: String,
        ceiling: Float,
        boundary: Boolean = false,
        sink: (Float, String) -> Unit,
    ) {
        val pending = ArrayList<Pair<Float, String>>(2)
        synchronized(lock) {
            val now = nowMs()
            if (runEnded && value.coerceIn(0f, 1f) < 1.0f) return
            target = max(target, value.coerceIn(0f, 1f))
            if (boundary) targetIsBoundary = true else if (value > highWater) targetIsBoundary = false
            this.ceiling = max(max(this.ceiling, target), ceiling.coerceIn(0f, 1f))
            if (stage.isNotEmpty()) lastStage = stage
            advanceLocked(now, pending)
            // advanceLocked already emitted when the stage crossed the emit threshold; only add a
            // dedicated stage-change emission when it did NOT (prevents a double first emission).
            val stageChanged = lastStage.isNotEmpty() && lastStage != lastEmittedStage
            if (stageChanged) {
                lastEmittedStage = lastStage
                pending.add(lastEmitted to lastStage)
            }
            lastRealMs = now
        }
        pending.forEach { (f, s) -> sink(f, s) }
    }

    /**
     * Opens a fresh journey at [ceiling] (used by the engine's rare full-window re-decode restart,
     * the only legitimate backward reset). All other callers must use [emitReal].
     */
    fun restart(ceiling: Float, stage: String, sink: (Float, String) -> Unit) {
        val pending = ArrayList<Pair<Float, String>>(1)
        synchronized(lock) {
            val now = nowMs()
            restartCount++
            // A restart opens a fresh journey mid-run, so any terminal latch is cleared.
            runEnded = false
            highWater = 0f
            target = 0f
            targetIsBoundary = false
            this.ceiling = ceiling.coerceIn(0f, 1f)
            lastStage = stage
            lastRealMs = now
            lastAdvanceMs = now
            lastEmitted = -1f
            lastEmittedStage = ""
            pending.add(0f to stage)
        }
        pending.forEach { (f, s) -> sink(f, s) }
    }

    /**
     * Ticker entry point: closes the chase toward the last real target and, after [creepIdleMs]
     * without a real event, creeps toward the phase ceiling. Emits only when the movement or the
     * stage passes the emit threshold.
     */
    fun poll(sink: (Float, String) -> Unit) {
        val pending = ArrayList<Pair<Float, String>>(1)
        synchronized(lock) {
            advanceLocked(nowMs(), pending)
        }
        pending.forEach { (f, s) -> sink(f, s) }
    }

    fun snapshot(): Snapshot = synchronized(lock) { Snapshot(lastEmitted.coerceAtLeast(0f), lastStage) }

    fun restartCount(): Int = synchronized(lock) { restartCount }

    /**
     * CP-10: marks the run's terminal state (the engine calls this right before emitting
     * Completed/Failed). From this point [poll] and [emitReal] drop every emission below 1.0:
     * the ticker must never re-send a pre-completion fraction after the terminal state reached
     * the UI (poll-race flicker back to the 99.5% segmenting plateau). Only an explicit 1.0
     * real event still passes through.
     */
    fun markRunEnded() {
        synchronized(lock) { runEnded = true }
    }

    fun isRunEnded(): Boolean = synchronized(lock) { runEnded }

    /**
     * Core advance + emit decision. Caller holds [lock]. Chase and creep are both exponential
     * approaches, so movement is largest right after an event and tapers smoothly — the bar can
     * approach a boundary indefinitely without crossing it.
     */
    private fun advanceLocked(now: Long, pending: MutableList<Pair<Float, String>>) {
        if (lastAdvanceMs == 0L) lastAdvanceMs = now
        val dtMs = (now - lastAdvanceMs).coerceAtLeast(0L)
        lastAdvanceMs = now

        // 1. Chase the last real target. Mid-phase events use a gap-scaled time constant (big
        //    jumps ramp over ~2s, small ones snap); phase boundaries use a fixed fast ramp so the
        //    journey completes responsively without ever teleporting.
        val gap = target - highWater
        if (gap > 0f) {
            val tauMs = if (targetIsBoundary) {
                boundaryTauMs.coerceAtLeast(1L)
            } else {
                (chaseBaseMs + chasePerGapMs * gap).toLong().coerceAtLeast(1L)
            }
            highWater += gap * (1f - exp(-dtMs.toFloat() / tauMs.toFloat())).toFloat()
            if (target - highWater < emitDelta) highWater = target
        }
        // 2. Bounded creep: only after a real idle window, only toward the phase ceiling, never
        //    past it, never past a pending chase (creep applies to the portion beyond target).
        val idleMs = now - lastRealMs
        if (idleMs > creepIdleMs && ceiling > highWater) {
            val creepGap = ceiling - highWater
            // CP-04: the tail of a phase (small remaining gap) closes with the faster tail tau,
            // so the last stretch no longer crawls at 45 s per e-fold.
            val tau = if (creepGap < creepTailGap) creepTailTauMs.coerceAtLeast(1L) else creepTauMs.coerceAtLeast(1L)
            highWater += creepGap * (1f - exp(-dtMs.toFloat() / tau)).toFloat()
        }
        highWater = highWater.coerceIn(0f, max(ceiling, target).coerceAtMost(1f))

        // CP-10: after the terminal-state latch, below-1.0 emissions are dropped (see markRunEnded).
        if (runEnded && highWater < 1.0f) return

        val shouldEmit = lastEmitted < 0f ||
            (highWater - lastEmitted >= emitDelta) ||
            (lastStage.isNotEmpty() && lastStage != lastEmittedStage)
        if (shouldEmit) {
            lastEmitted = highWater
            lastEmittedStage = if (lastStage.isNotEmpty()) lastStage else lastEmittedStage
            pending.add(lastEmitted to lastEmittedStage)
        }
    }

    companion object {
        /** Phase budget of the unified journey (see [AutoCaptionEngine]). */
        const val EXTRACTION_END = 0.08f
        const val TRANSCRIBE_END = 0.94f
        const val DIARIZE_END = 0.97f
        const val SEGMENT_END = 0.995f
        const val DONE = 1.0f

        /** Maps an audio-position 0..1 into the transcription band. */
        fun transcribeBand(position: Float): Float =
            EXTRACTION_END + (TRANSCRIBE_END - EXTRACTION_END) * position.coerceIn(0f, 1f)
    }
}
