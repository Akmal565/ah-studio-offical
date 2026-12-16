package com.ahstudio.captions.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Deterministic unit tests for the monotonic Auto Captions progress rail. A fake clock drives
 * every exponential advance, so the chase/creep math is verified without wall-clock sleeps.
 */
class CaptionProgressRailTest {

  private var clockMs = 0L
  private fun rail(
    chaseBaseMs: Long = 300L,
    chasePerGapMs: Long = 2_200L,
    creepIdleMs: Long = 1_200L,
    creepTauMs: Long = 45_000L,
  ) = CaptionProgressRail(
    nowMs = { clockMs },
    chaseBaseMs = chaseBaseMs,
    chasePerGapMs = chasePerGapMs,
    creepIdleMs = creepIdleMs,
    creepTauMs = creepTauMs,
  )

  private fun advance(ms: Long) { clockMs += ms }

  @Test
  fun `first emit surfaces the phase at zero`() {
    val rail = rail()
    val emitted = ArrayList<Pair<Float, String>>()
    rail.emitReal(0f, "Extracting clip audio…", CaptionProgressRail.EXTRACTION_END) { f, s -> emitted += f to s }
    assertEquals(1, emitted.size)
    assertEquals(0f, emitted[0].first, 1e-6f)
    assertEquals("Extracting clip audio…", emitted[0].second)
  }

  @Test
  fun `backward real events never move the journey backwards`() {
    val rail = rail()
    val emitted = ArrayList<Float>()
    rail.emitReal(0.5f, "a", 0.6f) { f, _ -> emitted += f }
    // Simulate the loop-recovery re-decode: native percent restarts from 0 mid-run.
    repeat(12) {
      advance(500L)
      rail.emitReal(0.2f, "a", 0.6f) { f, _ -> emitted += f }
      rail.poll { f, _ -> emitted += f }
    }
    assertTrue("emitted=$emitted", emitted.zipWithNext().all { (a, b) -> b >= a - 1e-6f })
  }

  @Test
  fun `big real jump is ramped through intermediate values instead of teleporting`() {
    val rail = rail()
    val emitted = ArrayList<Float>()
    // Steady state near 8% (end of extraction), then the transcription target jumps ~65 points.
    rail.emitReal(0.08f, "extract", 0.08f) { _, _ -> }
    advance(2_000L)
    rail.poll { _, _ -> }
    rail.emitReal(0.74f, "transcribe", 0.94f) { _, _ -> }
    advance(250L)
    rail.poll { f, _ -> emitted += f }
    repeat(40) {
      advance(250L)
      rail.poll { f, _ -> emitted += f }
    }
    // No single displayed step may teleport: each emission moves a bounded fraction of the gap.
    assertTrue("steps=$emitted", emitted.zipWithNext().all { (a, b) -> b - a <= 0.12f })
    // The ramp converges onto the real target and never overshoots the phase ceiling.
    assertTrue("final=${emitted.last()}", emitted.last() in 0.73f..0.941f)
    assertTrue(emitted.zipWithNext().all { (a, b) -> b >= a - 1e-6f })
  }

  @Test
  fun `creep keeps the bar alive during long silent phases but never crosses the ceiling`() {
    val rail = rail()
    val emitted = ArrayList<Float>()
    // Language detection style stall: one real event at 10%, ceiling at 50%, then silence.
    rail.emitReal(0.10f, "detect", 0.50f) { _, _ -> }
    advance(5_000L)
    rail.poll { f, _ -> emitted += f }
    repeat(60) {
      advance(10_000L)
      rail.poll { f, _ -> emitted += f }
    }
    assertTrue("creep did not start", emitted.first() > 0.10f)
    assertTrue("creep overshot ceiling: ${emitted.last()}", emitted.last() < 0.50f)
    assertTrue("creep stalled", emitted.last() > 0.45f)
    assertTrue(emitted.zipWithNext().all { (a, b) -> b >= a - 1e-6f })
    // Regime structure (white-box, matches the exponential implementation): the base regime
    // (creep gap >= 0.06, tau 45 s) tapers smoothly - a long strictly-decreasing run of deltas -
    // then CP-04's faster tail tau (12 s below the 0.06 gap) intentionally steps UP once at the
    // regime switch and tapers again. The user-visible contracts that always hold: monotonic
    // movement (asserted above), bounded per-tick steps, ceiling never crossed (asserted above).
    val deltas = emitted.zipWithNext().map { (a, b) -> b - a }
    var longestDecreasingRun = 1
    var currentRun = 1
    for (i in 1 until deltas.size) {
      currentRun = if (deltas[i] <= deltas[i - 1] + 1e-4f) currentRun + 1 else 1
      longestDecreasingRun = maxOf(longestDecreasingRun, currentRun)
    }
    // ~8-9 base-regime deltas are expected at these constants; >= 5 proves the taper is real
    // and not a single-step coincidence.
    assertTrue("no smooth taper in creep deltas: $deltas", longestDecreasingRun >= 5)
    // No single tick may teleport, in either regime.
    assertTrue("step too large: ${deltas.maxOrNull()}", (deltas.maxOrNull() ?: 0f) <= 0.12f)
  }

  @Test
  fun `creep waits for the idle window before moving past the last real event`() {
    val rail = rail()
    var observed = 0f
    rail.emitReal(0.10f, "detect", 0.50f) { _, _ -> }
    // Within the idle window the chase converges onto the real target and stops there.
    repeat(6) {
      advance(150L)
      rail.poll { f, _ -> observed = f }
    }
    assertTrue("value=$observed", observed <= 0.101f)
    // Past the idle window creep activates and moves beyond the target, still under the ceiling.
    advance(4_000L)
    rail.poll { f, _ -> observed = f }
    assertTrue("value=$observed", observed > 0.10f && observed < 0.50f)
  }

  @Test
  fun `tail creep with a small remaining gap closes faster than the base tau (CP-04)`() {
    val rail = rail()
    val emitted = ArrayList<Float>()
    // Drive close to the phase ceiling with one real event, then let creep run: with only 0.05
    // of gap left (under the 0.06 tail threshold), the tail time constant (12 s) applies instead
    // of the 45 s base one.
    rail.emitReal(0.89f, "transcribe", 0.94f) { f, _ -> emitted += f }
    advance(4_000L)
    rail.poll { f, _ -> emitted += f }
    advance(12_000L)
    rail.poll { f, _ -> emitted += f }
    // One tail-tau e-fold moves > 63% of the remaining gap; the base tau would move ~23%.
    assertTrue("last=${emitted.last()}", emitted.last() > 0.91f)
    assertTrue("must stay under the ceiling: ${emitted.last()}", emitted.last() < 0.94f)
    assertTrue(emitted.zipWithNext().all { (a, b) -> b >= a - 1e-6f })
  }

  @Test
  fun `restart resets the journey and counts the reset`() {
    val rail = rail()
    val emitted = ArrayList<Float>()
    rail.emitReal(0.6f, "a", 0.9f) { f, _ -> emitted += f }
    advance(2_000L)
    rail.poll { f, _ -> emitted += f }
    rail.restart(0.08f, "retry") { f, _ -> emitted += f }
    assertEquals(1, rail.restartCount())
    assertEquals(0f, emitted.last(), 1e-6f)
    // A fresh climb from zero stays monotonic and bounded by the new ceiling.
    repeat(10) {
      advance(1_000L)
      rail.emitReal(0.08f * it / 10f, "retry", 0.08f) { f, _ -> emitted += f }
      rail.poll { f, _ -> emitted += f }
    }
    assertTrue(emitted.zipWithNext().all { (a, b) -> b >= a - 1e-6f })
    assertTrue("over ceiling: ${emitted.last()}", emitted.last() <= 0.081f)
  }

  @Test
  fun `stage change emits immediately even when the fraction is unchanged`() {
    val rail = rail()
    val emitted = ArrayList<String>()
    rail.emitReal(0.3f, "slicing", 0.9f) { _, s -> emitted += s }
    advance(2_000L)
    rail.poll { _, _ -> }
    val before = emitted.size
    rail.emitReal(0.3f, "re-decoding", 0.9f) { _, s -> emitted += s }
    assertEquals(before + 1, emitted.size)
    assertEquals("re-decoding", emitted.last())
  }

  @Test
  fun `tiny movements below the emit threshold do not spam emissions`() {
    val rail = rail()
    var emissions = 0
    rail.emitReal(0.5f, "a", 0.5f) { _, _ -> emissions++ }
    val steady = emissions
    repeat(2) {
      advance(1L)
      rail.poll { _, _ -> emissions++ }
    }
    assertEquals("chase converged; further 1ms polls must not emit", steady, emissions)
  }

  @Test
  fun `transcribeBand maps audio position into the unified journey`() {
    assertEquals(0.08f, CaptionProgressRail.transcribeBand(0f), 1e-6f)
    assertEquals(0.94f, CaptionProgressRail.transcribeBand(1f), 1e-6f)
    assertEquals(0.08f + 0.86f * 0.5f, CaptionProgressRail.transcribeBand(0.5f), 1e-4f)
    assertEquals(0.08f, CaptionProgressRail.transcribeBand(-0.5f), 1e-6f)
    assertEquals(0.94f, CaptionProgressRail.transcribeBand(1.5f), 1e-6f)
  }
}
