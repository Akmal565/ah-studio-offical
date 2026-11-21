package com.example.engine.export

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ahstudio.audio.master.effects.AudioEffectCatalog
import com.ahstudio.audio.master.effects.AudioEffectChain
import com.ahstudio.audio.master.effects.AudioEffectChainRunner
import com.example.data.local.TimelineSerializer
import com.example.domain.model.AspectRatio
import com.example.domain.model.AudioClip
import com.example.domain.model.FrameRate
import com.example.domain.model.Resolution
import com.example.domain.model.Timeline
import com.example.domain.model.VideoClip
import com.example.engine.TimelineEngine
import com.example.engine.audio.AudioMediaImporter
import com.example.engine.audio.effects.AudioEffectsAudioProcessor
import com.example.engine.audio.effects.AudioEffectsEngine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(UnstableApi::class)
class AudioEffectsWorkflowInstrumentedTest {
  private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
  private val config = ExportConfig(resolution = Resolution.RES_480P, frameRate = FrameRate.FPS_30)

  @Test fun importCopiesEncodedAudioAndRejectsAVideoWithNoAudio() = inCache { dir ->
    val tone = TestMp4Factory.write(File(dir, "tone.m4a"), videoMs = null, audioMs = 1200L)
    val audio = AudioMediaImporter.copyFromPicker(context, Uri.fromFile(tone))
    try {
      assertTrue(tone.readBytes().contentEquals(audio.file.readBytes()))
      assertTrue(audio.durationMs in 1100L..1300L)
      val decoded = checkNotNull(AudioExportProcessor(context).decodeForAnalysis(audio.file.absolutePath, 0L, 1000L))
      assertTrue(rms(decoded, 150, 800) > 0.07)
    } finally { audio.file.delete() }
    val silent = TestMp4Factory.write(File(dir, "no-audio.mp4"), videoMs = 800L, audioMs = null)
    val result = runCatching { AudioMediaImporter.copyFromPicker(context, Uri.fromFile(silent)) }
    assertTrue(result.exceptionOrNull()?.message?.contains("no audio track") == true)
  }

  @Test fun media3SinkRunsTheSameDspAfterResetAndPreservesInterleavedPcm() = inCache { dir ->
    val file = TestMp4Factory.write(File(dir, "tone.m4a"), videoMs = null, audioMs = 1_800)
    val src = checkNotNull(AudioExportProcessor(context).decodeForAnalysis(file.absolutePath, 0, 1_600))
    val fx = AudioEffectCatalog.find("cv_deep_male")!!.parameters
    val frames = src.samples.size / src.channels
    val latency = AudioEffectChain(fx).also { it.prepare(src.sampleRate, src.channels) }.latencyFrames
    val processor = AudioEffectsAudioProcessor().apply { setParameters(fx) }
    // A renderer reset must retain the requested clip processing even before its first PCM block.
    processor.reset()
    processor.configure(AudioProcessor.AudioFormat(src.sampleRate, src.channels, C.ENCODING_PCM_16BIT))
    processor.flush()
    val aligned = ShortArray(src.samples.size)
    val pcm = ByteBuffer.allocateDirect(2 * src.channels * 513).order(ByteOrder.nativeOrder())
    var pos = 0
    while (pos < frames + latency) {
      val n = minOf(513, frames + latency - pos)
      pcm.clear()
      for (i in 0 until n * src.channels) pcm.putShort(src.samples.getOrElse(pos * src.channels + i) { 0 })
      pcm.flip()
      processor.queueInput(pcm)
      val out = processor.output
      assertEquals(n * src.channels * 2, out.remaining())
      for (i in 0 until n * src.channels) {
        val sample = out.short
        val index = (pos - latency) * src.channels + i
        if (index in aligned.indices) aligned[index] = sample
      }
      pos += n
    }
    val expected = AudioEffectChainRunner.renderShorts(fx, src.samples, src.channels, src.sampleRate)
    assertTrue(aligned.indices.all { abs(aligned[it] - expected[it]) <= 8 })
    assertTrue(aligned.indices.any { abs(aligned[it] - src.samples[it]) > 128 })
  }

  @Test fun selectedMediaEditsSurviveUndoExtractionAndRealMp4Export() = inCache { dir ->
    val video = TestMp4Factory.write(File(dir, "source.mp4"), videoMs = 2400L, audioMs = 2400L)
    val external = TestMp4Factory.write(File(dir, "external.m4a"), videoMs = null, audioMs = 1200L)
    val clip = VideoClip(id = "video", uri = video.absolutePath, name = "Original video", durationMs = 2400L,
      sourceEndMs = 2400L, width = TestMp4Factory.W, height = TestMp4Factory.H,
      frameRate = TestMp4Factory.FPS.toFloat(), hasAudio = true)
    val dry = AudioEffectsEngine.stateFor(AudioEffectCatalog.find("af_bass_boost")!!)
    val quiet = dry.copy(parameters = dry.parameters!!.copy(outputGainDb = -18f))
    val engine = TimelineEngine()
    engine.loadTimeline(Timeline(videoClips = listOf(clip), aspectRatio = AspectRatio.RATIO_4_3))
    engine.addAudioClip("Imported sound", 1200L, external.absolutePath, emptyList(), 0L, 0L, 1200L)
    val audioId = engine.timeline.value.audioClips.single().id
    assertTrue(engine.setClipAudioEffectTool(audioId, dry))
    assertTrue(engine.setClipAudioEffectTool(clip.id, quiet))
    assertTrue(engine.undo())
    assertEquals(null, engine.getClipAudioEffectTool(clip.id))
    assertTrue(engine.redo())
    assertEquals(quiet, engine.getClipAudioEffectTool(clip.id))
    val pausedFrame = engine.currentPositionMs.value
    val original = engine.timeline.value
    val extractedId = checkNotNull(engine.extractAudioFromClip(clip.id))
    assertEquals(quiet, engine.getClipAudioEffectTool(extractedId))
    assertTrue(!engine.timeline.value.videoClips.single().hasAudio)
    assertEquals(pausedFrame, engine.currentPositionMs.value)

    val (head, tail) = checkNotNull(engine.splitClipAtTime(extractedId, 1200L))
    assertEquals(quiet, engine.getClipAudioEffectTool(head))
    assertEquals(quiet, engine.getClipAudioEffectTool(tail))
    assertTrue(engine.duplicateClips(setOf(tail)))
    assertEquals(3, engine.timeline.value.audioClips.count { it.audioEffectTool == quiet })

    val restored = checkNotNull(TimelineSerializer.fromJsonOrNull(TimelineSerializer.serializeTimeline(original)))
    assertEquals(quiet, restored.videoClips.single().audioEffectTool)
    assertEquals(dry, restored.audioClips.single().audioEffectTool)
    val louder = restored.copy(videoClips = listOf(clip.copy(audioEffectTool = dry)))
    fun export(timeline: Timeline, name: String): DecodedPcm {
      val out = File(dir, name)
      val file = runBlocking { AsyncFramePipelineEngine(context).export(timeline, config, out, sizeOverride = 320 to 240) }
      assertTrue(file.length() > 0)
      return checkNotNull(AudioExportProcessor(context).decodeForAnalysis(file.absolutePath, 0, 2480L))
    }
    val quietOutput = export(restored, "quiet.mp4")
    val loudOutput = export(louder, "louder.mp4")
    assertEquals(loudOutput.sampleRate, quietOutput.sampleRate)
    assertEquals(loudOutput.channels, quietOutput.channels)
    assertTrue(quietOutput.channels in 1..2 && quietOutput.sampleRate in 22050..96000)
    val durationMs = quietOutput.samples.size * 1000L / quietOutput.sampleRate / quietOutput.channels
    assertTrue("AAC duration $durationMs", durationMs in 2300L..2480L)
    assertTrue(quietOutput.samples.none { abs(it.toInt()) >= 32767 })
    assertTrue(rms(quietOutput, 250, 950) < rms(loudOutput, 250, 950) * 0.30)
    assertTrue(rms(quietOutput, 1450, 2050) > rms(quietOutput, 250, 950) * 2.5)
  }

  @Test fun sameSourceWindowsWithDifferentOutputGainsDoNotShareRenderedPcm() = inCache { dir ->
    val tone = TestMp4Factory.write(File(dir, "same.m4a"), videoMs = null, audioMs = 1300L)
    val preset = AudioEffectsEngine.stateFor(AudioEffectCatalog.find("af_bass_boost")!!)
    val loud = AudioClip(id = "loud", title = "Loud", uri = tone.absolutePath, timelineStartMs = 0L,
      durationMs = 1200L, sourceStartMs = 0L, sourceEndMs = 1200L, audioEffectTool = preset)
    val quiet = loud.copy(id = "quiet", title = "Quiet", timelineStartMs = 1200L,
      audioEffectTool = preset.copy(parameters = preset.parameters!!.copy(outputGainDb = -18f)))
    val mixed = runBlocking {
      AudioExportProcessor(context).mixTimelineAudio(Timeline(audioClips = listOf(loud, quiet)), 2400L,
        targetSampleRate = 48000, targetChannelCount = 2)
    }
    val pcm = DecodedPcm(mixed, 48000, 2)
    assertTrue(rms(pcm, 1400, 2150) < rms(pcm, 200, 950) * 0.30)
  }

  private fun rms(pcm: DecodedPcm, fromMs: Int, toMs: Int): Double {
    val start = fromMs * pcm.sampleRate / 1000 * pcm.channels
    val end = toMs * pcm.sampleRate / 1000 * pcm.channels
    return sqrt((start until end).sumOf { i -> (pcm.samples[i] / 32768.0).let { it * it } } / (end - start))
  }

  private fun inCache(test: (File) -> Unit) {
    val dir = File(context.cacheDir, "effects-workflow-${System.nanoTime()}").apply { mkdirs() }
    try { test(dir) } finally { dir.deleteRecursively() }
  }
}
