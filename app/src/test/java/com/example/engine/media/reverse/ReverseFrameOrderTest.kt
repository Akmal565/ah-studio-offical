package com.example.engine.media.reverse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure unit tests of the reversal math (no device, no codec).
 *
 * These are the rules the MediaCodec engine relies on: frame ORDER, timestamp mirroring for
 * variable frame rate sources, disk-budget pre-flight and PCM frame reversal. If one of them breaks,
 * the produced MP4 plays the wrong frames or in the wrong order even though every codec call
 * "succeeded" - which is exactly the class of bug this tool was built to avoid.
 */
class ReverseFrameOrderTest {

  @Test
  fun mirroringReversesFrameOrderAndKeepsDuration() {
    // 5 frames at 30 fps, source order 0..133ms (µs below).
    val input = longArrayOf(0L, 33_333L, 66_666L, 99_999L, 133_332L)
    val out = ReverseFrameOrder.mirroredTimestampsUs(input)
    assertEquals(5, out.size)
    // Output frame 0 is the SOURCE'S LAST frame, and it starts the reversed clip.
    assertEquals(0L, out[0])
    // ... the last output frame starts where the source's last frame started.
    assertEquals(input.last(), out.last())
    // Timing is mirrored: same total span, same spacing (CFR stays CFR).
    for (i in 1 until out.size) {
      assertEquals(33_333L, out[i] - out[i - 1])
    }
  }

  @Test
  fun mirroringPreservesVariableFrameRateSpacing() {
    // A VFR source: 40ms, 20ms, 60ms, 20ms gaps.
    val input = longArrayOf(0L, 40_000L, 60_000L, 120_000L, 140_000L)
    val out = ReverseFrameOrder.mirroredTimestampsUs(input)
    val sourceGaps = input.toList().zipWithNext { a, b -> b - a }            // 40, 20, 60, 20
    val outputGaps = out.toList().zipWithNext { a, b -> b - a }
    // The reversed sequence mirrors the gaps: the last gap becomes the first one, etc.
    assertEquals(sourceGaps.reversed(), outputGaps)
    assertEquals(input.last(), out.last())
  }

  @Test
  fun timestampsAreStrictlyIncreasingEvenWithDuplicateSourceTimestamps() {
    val input = longArrayOf(0L, 10_000L, 10_000L, 20_000L)
    val out = ReverseFrameOrder.mirroredTimestampsUs(input)
    for (i in 1 until out.size) {
      assertTrue("output timestamps must increase: ${out.toList()}", out[i] > out[i - 1])
    }
  }

  @Test
  fun singleFrameAndEmptyInputsAreSafe() {
    assertTrue(ReverseFrameOrder.mirroredTimestampsUs(LongArray(0)).isEmpty())
    val single = ReverseFrameOrder.mirroredTimestampsUs(longArrayOf(900_000L))
    assertEquals(1, single.size)
    assertEquals(0L, single[0])
  }

  @Test
  fun averageFrameRateIsMeasuredFromTimestamps() {
    val thirty = LongArray(31) { it * 33_333L }
    assertEquals(30f, ReverseFrameOrder.averageFrameRate(thirty), 0.2f)
    val twentyFour = LongArray(25) { it * 41_666L }
    assertEquals(24f, ReverseFrameOrder.averageFrameRate(twentyFour), 0.2f)
    // Unusable input falls back instead of dividing by zero.
    assertEquals(30f, ReverseFrameOrder.averageFrameRate(LongArray(0), 30f), 0.01f)
    assertEquals(30f, ReverseFrameOrder.averageFrameRate(longArrayOf(5L, 5L), 30f), 0.01f)
  }

  @Test
  fun expectedFrameCountMatchesDurationAndFrameRate() {
    assertEquals(301, ReverseFrameOrder.expectedFrameCount(10_000L, 30f))
    assertEquals(1, ReverseFrameOrder.expectedFrameCount(0L, 30f))
    // No arbitrary frame ceiling: a 1 hour clip really is ~108 000 frames, and whether that is
    // reversible is decided by the device's free storage (ReverseFrameStoragePlanner), not by a
    // magic constant that silently refuses long clips.
    assertEquals(108_001, ReverseFrameOrder.expectedFrameCount(60L * 60L * 1000L, 30f))
    assertTrue(ReverseFrameOrder.expectedFrameCount(4L * 60L * 60L * 1000L, 60f) > 100_000)
  }

  @Test
  fun intermediateStorageIsLosslessFirstAndJpegOnlyAsALastResort() {
    val frames = 900 // 30 s @ 30 fps
    val w = 1920
    val h = 1080
    val raw = ReverseFrameStoragePlanner.estimateBytes(ReverseFrameStorage.RAW_YUV420, frames, w, h)
    assertEquals(frames.toLong() * (w.toLong() * h * 3 / 2), raw)

    // Room for raw YUV: the lossless tier is used, never JPEG.
    val roomy = ReverseFrameStoragePlanner.plan(frames, w, h, availableBytes = raw * 4)
    assertNotNull(roomy)
    assertEquals(ReverseFrameStorage.RAW_YUV420, roomy!!.storage)
    assertTrue(roomy.lossless)

    // Only room for the compressed lossless tier (between PNG and raw estimates).
    val png = ReverseFrameStoragePlanner.estimateBytes(ReverseFrameStorage.PNG, frames, w, h)
    val tight = ReverseFrameStoragePlanner.plan(frames, w, h, availableBytes = (png * 1.2).toLong())
    assertNotNull(tight)
    assertEquals(ReverseFrameStorage.PNG, tight!!.storage)
    assertTrue(tight.lossless)

    // No lossless room at all: a quality-degraded JPEG is the documented fallback (and the engine
    // reports it in the result warnings instead of silently degrading the picture).
    val cramped = ReverseFrameStoragePlanner.plan(frames, w, h, availableBytes = (png / 6))
    assertNotNull(cramped)
    assertEquals(ReverseFrameStorage.JPEG, cramped!!.storage)
    assertFalse(cramped.lossless)
    assertTrue(cramped.quality in 74..92)

    // Not even the worst JPEG fits: fail (clear "not enough storage" error) instead of filling the disk.
    assertNull(ReverseFrameStoragePlanner.plan(frames, w, h, availableBytes = 1024L * 1024L))
    // Callers that refuse to degrade can forbid the lossy tier entirely.
    assertNull(
      ReverseFrameStoragePlanner.plan(frames, w, h, availableBytes = (png / 6), allowLossy = false)
    )
  }

  @Test
  fun failuresCarryTheirPipelineStage() {
    val e = ReverseException("boom", retryable = false, code = ReverseErrorCode.STORAGE_FULL)
    assertEquals(ReverseErrorCode.STORAGE_FULL, e.code)
    assertEquals("storage", e.code.stage)
    assertFalse(e.retryable)
    assertTrue(e.describe().contains("STORAGE_FULL"))
    // Legacy call sites keep working and are tagged UNKNOWN rather than losing the error.
    assertEquals(ReverseErrorCode.UNKNOWN, ReverseException("x").code)
  }

  @Test
  fun storageEstimateGrowsWithQualityAndPixels() {
    val low = ReverseFrameOrder.estimateIntermediateBytes(100, 1920, 1080, 74)
    val high = ReverseFrameOrder.estimateIntermediateBytes(100, 1920, 1080, 94)
    assertTrue("high quality must need more space", high > low)
    assertTrue("300 frames of 1080p must not be estimated at zero", low > 0L)
    assertEquals(0L, ReverseFrameOrder.estimateIntermediateBytes(0, 1920, 1080, 90))
  }

  @Test
  fun qualityLadderDegradesInsteadOfOverflowingTheDisk() {
    val frames = 900            // 30 s @ 30 fps
    val w = 1920
    val h = 1080
    // Plenty of space: keep the best quality.
    assertEquals(92, ReverseFrameOrder.chooseQuality(frames, w, h, availableBytes = 50L * 1024 * 1024 * 1024))
    // Tight but possible: degrade.
    val tight = ReverseFrameOrder.estimateIntermediateBytes(frames, w, h, 84)
    val selected = ReverseFrameOrder.chooseQuality(frames, w, h, availableBytes = tight)
    assertNotNull(selected)
    assertTrue("must not exceed the available budget", selected!! <= 84)
    // Impossible: refuse (the engine turns this into a clear "not enough storage" error).
    assertNull(ReverseFrameOrder.chooseQuality(frames, w, h, availableBytes = 1024L * 1024L))
    // The hard cap applies even when the device reports a huge free space.
    assertNull(
      ReverseFrameOrder.chooseQuality(
        frames = 30_000,
        width = 3840,
        height = 2160,
        availableBytes = Long.MAX_VALUE / 4,
        hardCapBytes = 100L * 1024 * 1024
      )
    )
  }

  @Test
  fun audioBlocksWalkThePcmBackwards() {
    val totalFrames = 10_000L
    val block = 4_096
    val blocks = ((totalFrames + block - 1) / block).toInt()
    assertEquals(3, blocks)
    // Output block 0 is the LAST source block.
    assertEquals(8_192L to 1_808, ReverseAudioSamples.sourceBlockFor(totalFrames, 0, block))
    assertEquals(4_096L to 4_096, ReverseAudioSamples.sourceBlockFor(totalFrames, 1, block))
    assertEquals(0L to 4_096, ReverseAudioSamples.sourceBlockFor(totalFrames, 2, block))
    assertEquals(0L to 0, ReverseAudioSamples.sourceBlockFor(totalFrames, 3, block))
    assertEquals(0L to 0, ReverseAudioSamples.sourceBlockFor(0L, 0, block))
  }

  @Test
  fun pcmFrameReversalKeepsChannelsTogether() {
    // Stereo: L,R pairs 1..4. Reversing must swap FRAMES, not individual shorts.
    val pcm = shortArrayOf(1, -1, 2, -2, 3, -3, 4, -4)
    ReverseAudioSamples.reverseFramesInPlace(pcm, channels = 2)
    assertArrayEquals(shortArrayOf(4, -4, 3, -3, 2, -2, 1, -1), pcm)

    // Mono is plain sample reversal.
    val mono = shortArrayOf(1, 2, 3, 4, 5)
    ReverseAudioSamples.reverseFramesInPlace(mono, channels = 1)
    assertArrayEquals(shortArrayOf(5, 4, 3, 2, 1), mono)

    // Single frame / empty are no-ops.
    val single = shortArrayOf(7, 8)
    ReverseAudioSamples.reverseFramesInPlace(single, channels = 2)
    assertArrayEquals(shortArrayOf(7, 8), single)
  }

  @Test
  fun frameOrderCheckAcceptsAReversedFileAndRejectsAForwardOne() {
    // A 2x2 "picture" grid of real ARGB pixels: the source head is dark, the tail is bright.
    fun grey(v: Int) = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
    val head = intArrayOf(grey(10), grey(12), grey(14), grey(12))
    val tail = intArrayOf(grey(240), grey(238), grey(242), grey(240))
    val headSig = ReverseFrameCheck.grayscaleSignature(head)
    val tailSig = ReverseFrameCheck.grayscaleSignature(tail)

    // A correctly reversed file starts with the tail picture.
    val reversedHead = tailSig.copyOf()
    assertTrue(ReverseFrameCheck.accepts(
      ReverseFrameCheck.similarity(tailSig, reversedHead),
      ReverseFrameCheck.similarity(headSig, reversedHead)
    ))
    // A file that was NOT reversed starts with the head picture: that must be rejected.
    val forwardHead = headSig.copyOf()
    assertFalse(ReverseFrameCheck.accepts(
      ReverseFrameCheck.similarity(tailSig, forwardHead),
      ReverseFrameCheck.similarity(headSig, forwardHead)
    ))
    // Similarity sanity.
    assertEquals(1f, ReverseFrameCheck.similarity(headSig, headSig), 0.0001f)
    assertTrue(ReverseFrameCheck.similarity(headSig, tailSig) < 0.2f)
  }

  @Test
  fun reverseAudioModesRoundTrip() {
    ReverseAudioMode.entries.forEach { mode ->
      assertEquals(mode, ReverseAudioMode.fromName(mode.name))
    }
    assertEquals(ReverseAudioMode.REVERSE, ReverseAudioMode.fromName("nonsense"))
    assertEquals(ReverseAudioMode.REVERSE, ReverseAudioMode.fromName(null))
  }

  @Test
  fun requestWindowDurationIsNeverZero() {
    val request = ReverseRequest(
      sourceUri = "file:///tmp/a.mp4",
      windowStartMs = 1_000L,
      windowEndMs = 1_000L
    )
    assertEquals(1L, request.windowDurationMs)
    assertEquals(3_000L, request.copy(windowEndMs = 4_000L).windowDurationMs)
  }

  private fun assertArrayEquals(expected: ShortArray, actual: ShortArray) {
    assertEquals("expected ${expected.toList()} but was ${actual.toList()}", expected.size, actual.size)
    for (i in expected.indices) assertEquals("index $i", expected[i], actual[i])
  }
}
