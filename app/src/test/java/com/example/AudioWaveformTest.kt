package com.example

import com.example.domain.model.*
import com.example.engine.TimelineEngine
import com.example.engine.audio.AudioPeak
import com.example.engine.audio.AudioWaveformManager
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class AudioWaveformTest {
  private lateinit var timelineEngine: TimelineEngine

  @Before fun setup() {
    timelineEngine = TimelineEngine()
    AudioWaveformManager.clearCache()
  }

  @Test fun testWaveformGeneration_createsValidAmplitudesAndDynamics() {
    val waveform = AudioWaveformManager.generateRichWaveform("test_seed_123", durationMs = 5000L)
    assertTrue(waveform.size >= 100)
    waveform.forEach { amp -> assertTrue(amp >= 0.01f); assertTrue(amp <= 1.0f) }
    val minVal = waveform.minOrNull() ?: 0f
    val maxVal = waveform.maxOrNull() ?: 0f
    assertTrue((maxVal - minVal) > 0.4f)
  }

  @Test fun testWaveformAnalysis_detectsPeaksAndCalculatesRms() {
    val samples = listOf(0.2f,0.3f,0.95f,0.3f,0.1f,0.2f,0.4f,0.70f,0.3f,0.1f,0.1f,0.2f,0.88f,0.2f,0.1f)
    val analysis = AudioWaveformManager.analyzeWaveform(samples, 1500L, 0.60f)
    assertEquals(3, analysis.peaks.size); assertEquals(2, analysis.prominentPeaks.size)
    assertEquals(2, analysis.peaks[0].index); assertEquals(7, analysis.peaks[1].index); assertEquals(12, analysis.peaks[2].index)
    assertTrue(analysis.rmsAverage > 0.2f); assertEquals(0.95f, analysis.maxPeak, 0.001f)
  }

  @Test fun testSliceForTrim_preservesTrimRatioAndAlignment() {
    val sliced = AudioWaveformManager.sliceForTrim((0..99).map { it / 100f }, 2000L, 6000L, 10_000L)
    assertEquals(40, sliced.size); assertEquals(0.20f, sliced.first(), 0.02f); assertEquals(0.59f, sliced.last(), 0.02f)
  }

  @Test fun testSliceForTrim_secondSplitSourceWindowDoesNotThrow() {
    val samples = (0..99).map { it / 100f }
    val sliced = AudioWaveformManager.sliceForTrim(samples, 4000L, 7000L, 3000L)
    assertTrue(sliced.isNotEmpty())
    val emptyRange = AudioWaveformManager.sliceForTrim(samples, 8000L, 8000L, 1000L)
    assertTrue(emptyRange.isNotEmpty())
    val inverted = AudioWaveformManager.sliceForTrim(samples, 7000L, 4000L, 3000L)
    assertTrue(inverted.isNotEmpty())
  }

  @Test fun testPeakSnappingAndNavigation() {
    val peaks = listOf(AudioPeak(5,500L,0.9f,true), AudioPeak(10,1000L,0.85f,true), AudioPeak(15,1500L,0.92f,true))
    assertEquals(1000L, AudioWaveformManager.findNearestPeak(1030L, peaks, 80L)?.timeMs)
    assertNull(AudioWaveformManager.findNearestPeak(1120L, peaks, 80L))
    assertEquals(1000L, AudioWaveformManager.findNextPeak(600L, peaks)?.timeMs)
    assertEquals(500L, AudioWaveformManager.findPrevPeak(950L, peaks)?.timeMs)
  }

  @Test fun testTimelineEngine_jumpToNextAudioPeak_seeksPlayhead() {
    timelineEngine.setPosition(0L)
    // Deterministic waveform (no uri): a random-UUID-seeded synthetic waveform used to make this a
    // per-run coin flip — if its first detected peak landed at 0ms the seek was skipped and this
    // assert failed (CI run 40503415885). Explicit samples pin the first peak to 200ms.
    val samples = List(150) { i -> if (i == 5) 0.95f else if (i == 4 || i == 6) 0.4f else 0.1f }
    timelineEngine.addAudioClip("Beat Drop Track", 6000L, waveformData = samples)
    assertTrue(timelineEngine.jumpToNextAudioPeak()); assertTrue(timelineEngine.currentPositionMs.value > 0L)
  }

  @Test fun testSilenceDetection_identifiesDeadAirRegions() {
    val samples = listOf(0.8f,0.7f,0.9f,0.6f,0.5f,0.02f,0.01f,0.04f,0.02f,0.01f,0.03f,0.01f,0.02f,0.01f,0.03f,0.7f,0.85f,0.9f,0.8f,0.75f)
    val silences = AudioWaveformManager.detectSilenceRegions(samples, 2000L, 0.05f, 500L)
    assertEquals(1, silences.size); val region = silences.first(); assertEquals(500L, region.startMs); assertEquals(1500L, region.endMs); assertEquals(1000L, region.durationMs)
    assertEquals(500L, AudioWaveformManager.findNextSilence(200L, silences)?.startMs); assertEquals(500L, AudioWaveformManager.findPrevSilence(1800L, silences)?.startMs)
  }

  @Test fun testTimelineEngine_removeSilence_splitsAndStitchesAudioClip() {
    val samples = listOf(0.8f,0.7f,0.9f,0.6f,0.5f,0.01f,0.02f,0.01f,0.01f,0.02f,0.01f,0.01f,0.02f,0.01f,0.02f,0.75f,0.85f,0.92f,0.8f,0.7f)
    val clip = AudioClip(
      id = "clip_vocal_1",
      uri = "asset:///audio/voiceover.mp3",
      title = "Voiceover",
      timelineStartMs = 0L,
      durationMs = 2000L,
      sourceStartMs = 0L,
      sourceEndMs = 2000L,
      waveformData = samples
    )
    timelineEngine.loadTimeline(Timeline(audioClips=listOf(clip)))
    assertTrue(timelineEngine.removeSilenceFromAudioClip("clip_vocal_1",0.05f,500L))
    val result = timelineEngine.timeline.value.audioClips
    assertEquals(2,result.size); assertEquals(0L,result[0].timelineStartMs); assertEquals(500L,result[0].durationMs); assertEquals(500L,result[1].timelineStartMs); assertEquals(500L,result[1].durationMs)
  }
}
