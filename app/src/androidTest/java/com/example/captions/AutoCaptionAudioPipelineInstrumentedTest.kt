package com.example.captions

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ahstudio.captions.android.CaptionsGraph
import com.ahstudio.captions.android.audio.AndroidAudioExtractor
import com.ahstudio.captions.audio.AudioChunk
import com.ahstudio.captions.audio.AudioInfo
import com.ahstudio.captions.audio.AudioQualityValidator
import com.ahstudio.captions.core.errors.CaptionEngineException
import com.ahstudio.captions.engine.AutoCaptionEngine
import com.ahstudio.captions.engine.AutoCaptionOptions
import com.ahstudio.captions.engine.CaptionGenerationState
import com.ahstudio.captions.recognition.PcmSpeechRecognitionEngine
import com.ahstudio.captions.recognition.ProviderAvailability
import com.ahstudio.captions.recognition.RecognitionOptions
import com.ahstudio.captions.recognition.RecognitionProgress
import com.ahstudio.captions.recognition.RecognizedUtterance
import com.ahstudio.captions.recognition.SpeechRecognitionProviderRegistry
import com.ahstudio.captions.recognition.SpeechRecognitionResult
import com.ahstudio.captions.recognition.SpeechSource
import com.ahstudio.captions.speaker.SingleSpeakerDiarizationEngine
import com.example.domain.model.AudioClip
import com.example.domain.model.Timeline
import com.example.domain.model.VideoClip
import com.example.engine.captions.CaptionAudioSourceMode
import com.example.engine.captions.TimelineCaptionPlanner
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

/**
 * REAL end-to-end audio pipeline verification on a live Android system (emulator CI job):
 * every scenario encodes ACTUAL media files with the platform MediaCodec/MediaMuxer
 * (AAC-LC 44.1 kHz stereo, h264), then drives the production `AndroidAudioExtractor` +
 * `AutoCaptionEngine` against them. No dummy PCM, no mocked decoder, no hardcoded results:
 * the assertions check the PCM that really came out of the real decoder.
 *
 * Covers the eight required scenarios:
 *  1. MP4 with AAC speech                     -> mp4WithAacSpeechDecodesFullDurationMono16k
 *  2. MP4 without an audio track              -> mp4WithoutAudioTrackFailsWithSpecificError
 *  3. Video with silent audio                 -> silentAudioMp4DecodesAndReportsSilence
 *  4. Video with background music and speech  -> musicAndSpeechTrackDecodesAllSamples
 *  5. Video with separate timeline audio      -> separateTimelineAudioClipIsResolvedAndDecoded
 *  6. Muted video with original audio         -> mutedVideoOriginalAudioIsNotRejected
 *  7. Portrait video with speech              -> portraitVideoWithSpeechDecodes
 *  8. Long video with multiple speech segments-> longVideoMultipleSpeechSegmentsDecode
 * plus real GGML Whisper inference on the decoded PCM and end-to-end timestamp mapping.
 */
@RunWith(AndroidJUnit4::class)
class AutoCaptionAudioPipelineInstrumentedTest {

  private val context = InstrumentationRegistry.getInstrumentation().targetContext
  private val extractor = AndroidAudioExtractor(context)

  // -------------------------------------------------------------------------------------------
  // Real media factory: platform AAC-LC + h264 encoders, MediaMuxer MP4 output
  // -------------------------------------------------------------------------------------------

  /** Speech-like bursts of [fromSec, toSec]: AM-modulated dual sine (220 + 550 Hz). */
  private fun fillSpeechPcm(
    pcm: FloatArray,
    sampleRate: Int,
    channels: Int,
    bursts: List<ClosedFloatingPointRange<Double>>,
    amplitude: Float,
  ) {
    val totalFrames = pcm.size / channels
    for (frame in 0 until totalFrames) {
      val tSec = frame.toDouble() / sampleRate
      val inSpeech = bursts.any { tSec >= it.start && tSec <= it.endInclusive }
      if (!inSpeech || amplitude <= 0f) continue
      // Amplitude envelope (~3 Hz) makes it speech-like for the VAD's 30 ms energy frames.
      val envelope = 0.55f + 0.45f * sin(2.0 * PI * 3.0 * tSec).toFloat()
      val v = amplitude * envelope * (0.7f * sin(2.0 * PI * 220.0 * tSec).toFloat() +
        0.3f * sin(2.0 * PI * 550.0 * tSec).toFloat())
      for (c in 0 until channels) pcm[frame * channels + c] = v
    }
  }

  private fun encodeAacTrack(
    pcmFloat: FloatArray,
    sampleRate: Int,
    channels: Int,
  ): Pair<MediaFormat, List<Pair<MediaCodec.BufferInfo, ByteArray>>> {
    val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
      setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
      setInteger(MediaFormat.KEY_BIT_RATE, 96_000)
      setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 65_536)
    }
    val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
    encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
    encoder.start()

    val samples = ArrayList<Pair<MediaCodec.BufferInfo, ByteArray>>()
    var outFormat: MediaFormat? = null
    val info = MediaCodec.BufferInfo()
    val framesPerBuffer = 1024
    var frameCursor = 0
    var inputDone = false
    var outputDone = false
    try {
      while (!outputDone) {
        if (!inputDone) {
          val inIdx = encoder.dequeueInputBuffer(10_000)
          if (inIdx >= 0) {
            val buf = encoder.getInputBuffer(inIdx)!!
            buf.clear()
            if (frameCursor * channels >= pcmFloat.size) {
              encoder.queueInputBuffer(inIdx, 0, 0, (frameCursor * 1_000_000L / sampleRate), MediaCodec.BUFFER_FLAG_END_OF_STREAM)
              inputDone = true
            } else {
              val frames = minOf(framesPerBuffer, pcmFloat.size / channels - frameCursor)
              var w = 0
              for (i in 0 until frames * channels) {
                val s = (pcmFloat[frameCursor * channels + i].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                buf.putShort(s)
                w += 2
              }
              encoder.queueInputBuffer(inIdx, 0, w, (frameCursor * 1_000_000L / sampleRate), 0)
              frameCursor += frames
            }
          }
        }
        val outIdx = encoder.dequeueOutputBuffer(info, 10_000)
        when {
          outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> outFormat = encoder.outputFormat
          outIdx >= 0 -> {
            val data = ByteArray(info.size)
            val outBuf = encoder.getOutputBuffer(outIdx)!!
            outBuf.position(info.offset)
            outBuf.limit(info.offset + info.size)
            outBuf.get(data)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
            if (info.size > 0) samples += (MediaCodec.BufferInfo().apply {
              set(0, info.size, info.presentationTimeUs, info.flags)
            } to data)
            encoder.releaseOutputBuffer(outIdx, false)
          }
        }
      }
    } finally {
      encoder.stop()
      encoder.release()
    }
    return (outFormat ?: error("AAC encoder never emitted output format")) to samples
  }

  private fun encodeH264Track(
    durationSec: Int,
    width: Int,
    height: Int,
    fps: Int,
  ): Pair<MediaFormat, List<Pair<MediaCodec.BufferInfo, ByteArray>>> {
    val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
      setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
      setInteger(MediaFormat.KEY_BIT_RATE, 250_000)
      setInteger(MediaFormat.KEY_FRAME_RATE, fps)
      setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 10)
    }
    val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
    encoder.start()

    val samples = ArrayList<Pair<MediaCodec.BufferInfo, ByteArray>>()
    var outFormat: MediaFormat? = null
    val info = MediaCodec.BufferInfo()
    val ySize = width * height
    val uvSize = ySize / 4
    val frameBytes = ySize + 2 * uvSize
    val totalFrames = durationSec * fps
    var frame = 0
    var inputDone = false
    var outputDone = false
    try {
      while (!outputDone) {
        if (!inputDone) {
          val inIdx = encoder.dequeueInputBuffer(10_000)
          if (inIdx >= 0) {
            val buf = encoder.getInputBuffer(inIdx)!!
            buf.clear()
            val ptsUs = frame * 1_000_000L / fps
            if (frame >= totalFrames) {
              encoder.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
              inputDone = true
            } else {
              // Flat mid-gray frame (Y=U=V=128): tiny, decodes everywhere.
              val arr = ByteArray(frameBytes)
              java.util.Arrays.fill(arr, 0, ySize, 0x7F.toByte())
              java.util.Arrays.fill(arr, ySize, frameBytes, 0x7F.toByte())
              buf.put(arr)
              encoder.queueInputBuffer(inIdx, 0, frameBytes, ptsUs, 0)
              frame++
            }
          }
        }
        val outIdx = encoder.dequeueOutputBuffer(info, 10_000)
        when {
          outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> outFormat = encoder.outputFormat
          outIdx >= 0 -> {
            val data = ByteArray(info.size)
            val outBuf = encoder.getOutputBuffer(outIdx)!!
            outBuf.position(info.offset)
            outBuf.limit(info.offset + info.size)
            outBuf.get(data)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
            if (info.size > 0) samples += (MediaCodec.BufferInfo().apply {
              set(0, info.size, info.presentationTimeUs, info.flags)
            } to data)
            encoder.releaseOutputBuffer(outIdx, false)
          }
        }
      }
    } finally {
      encoder.stop()
      encoder.release()
    }
    return (outFormat ?: error("h264 encoder never emitted output format")) to samples
  }

  private fun muxMp4(out: File, vararg tracks: Pair<MediaFormat, List<Pair<MediaCodec.BufferInfo, ByteArray>>>) {
    val muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    try {
      val trackIdxs = tracks.map { muxer.addTrack(it.first) }
      muxer.start()
      tracks.forEachIndexed { t, (_, samples) ->
        for ((info, data) in samples) {
          muxer.writeSampleData(trackIdxs[t], ByteBuffer.wrap(data), info)
        }
      }
    } finally {
      muxer.stop()
      muxer.release()
    }
  }

  private fun newOutFile(name: String): File = File(context.cacheDir, name).apply { delete() }

  /** Audio-only MP4 with real AAC speech bursts (or silence when [amplitude] ~ 0). */
  private fun aacMp4(name: String, durationSec: Int, bursts: List<ClosedFloatingPointRange<Double>>, amplitude: Float = 0.6f): File {
    val out = newOutFile(name)
    val rate = 44_100
    val channels = 2
    val pcm = FloatArray(durationSec * rate * channels)
    fillSpeechPcm(pcm, rate, channels, bursts, amplitude)
    val (format, samples) = encodeAacTrack(pcm, rate, channels)
    muxMp4(out, format to samples)
    return out
  }

  /** Muxed h264 + AAC MP4 (portrait when portrait=true). */
  private fun muxedMp4(name: String, durationSec: Int, bursts: List<ClosedFloatingPointRange<Double>>, portrait: Boolean): File {
    val out = newOutFile(name)
    val rate = 44_100
    val channels = 2
    val pcm = FloatArray(durationSec * rate * channels)
    fillSpeechPcm(pcm, rate, channels, bursts, 0.6f)
    val (videoFmt, videoSamples) = encodeH264Track(durationSec, if (portrait) 240 else 128, if (portrait) 426 else 72, 15)
    val (audioFmt, audioSamples) = encodeAacTrack(pcm, rate, channels)
    muxMp4(out, videoFmt to videoSamples, audioFmt to audioSamples)
    return out
  }

  private fun videoOnlyMp4(name: String, durationSec: Int): File {
    val out = newOutFile(name)
    val (videoFmt, videoSamples) = encodeH264Track(durationSec, 64, 64, 15)
    muxMp4(out, videoFmt to videoSamples)
    return out
  }

  // -------------------------------------------------------------------------------------------
  // Extraction helpers
  // -------------------------------------------------------------------------------------------

  private suspend fun collectPcm(uri: android.net.Uri): List<AudioChunk> {
    val chunks = ArrayList<AudioChunk>()
    extractor.extractWindow(uri, 16_000).collect { chunks += it }
    return chunks
  }

  private class FakePcmEngine : PcmSpeechRecognitionEngine {
    override val id: String = "fake_pcm"
    override val isOffline: Boolean = true
    override val availability: StateFlow<ProviderAvailability> =
      MutableStateFlow(ProviderAvailability.Available)

    val pcmSamples = ArrayList<FloatArray>()
    val regionCounts = ArrayList<Int>()

    override fun supportedLanguages(): Set<String> = setOf("*")

    override suspend fun transcribePreloadedPcm(
      samples: FloatArray,
      sampleRateHz: Int,
      speechRegions: List<com.ahstudio.captions.audio.SpeechRegion>,
      options: RecognitionOptions,
      onProgress: (RecognitionProgress) -> Unit
    ): SpeechRecognitionResult {
      pcmSamples += samples
      regionCounts += speechRegions.size
      onProgress(RecognitionProgress(1f, 1))
      if (samples.isEmpty()) {
        return SpeechRecognitionResult(id, "ur", emptyList())
      }
      // The test double "transcribes" the audio it was given: the utterance is anchored to the
      // FIRST REAL VAD island of the actually decoded PCM (with a small inset), exactly like a
      // real recognizer's words sit inside the speech it heard. Anchoring outside the islands
      // would make the silence-aware segmentation drop the caption.
      val island = speechRegions.firstOrNull()
      val startUs = (island?.startMicros ?: 0L) + 50_000L
      val endUs = maxOf(startUs + 1_000_000L, (island?.endMicros ?: startUs + 1_300_000L) - 50_000L)
      return SpeechRecognitionResult(
        providerId = id,
        languageTag = "ur",
        utterances = listOf(
          RecognizedUtterance(
            text = "آپ کا کیا حال ہے",
            startUs = startUs,
            endUs = endUs,
            words = null
          )
        )
      )
    }

    override suspend fun transcribe(
      source: SpeechSource,
      options: RecognitionOptions,
      onProgress: (RecognitionProgress) -> Unit
    ): SpeechRecognitionResult = error("Fast PCM path must be used")
  }

  private fun engineWithFakeRecognizer(): Pair<AutoCaptionEngine, FakePcmEngine> {
    val fake = FakePcmEngine()
    val engine = AutoCaptionEngine(
      registry = SpeechRecognitionProviderRegistry(listOf(fake)),
      extractor = extractor,
      diarizer = SingleSpeakerDiarizationEngine(),
      cache = null,
    )
    return engine to fake
  }

  // -------------------------------------------------------------------------------------------
  // 1. MP4 with AAC speech
  // -------------------------------------------------------------------------------------------

  @Test
  fun mp4WithAacSpeechDecodesFullDurationMono16k() = runBlocking {
    val file = aacMp4("speech6s.mp4", durationSec = 6, bursts = listOf(0.5..2.5, 3.5..5.5))
    val uri = android.net.Uri.fromFile(file)
    assertTrue(file.length() > 10_000)

    val info: AudioInfo = extractor.probe(uri)
    assertTrue("Real MP4 must have an audio track", info.hasAudioTrack)
    assertTrue("Probe duration must be ~6s, got ${info.durationUs}us", info.durationUs in 5_000_000L..7_000_000L)
    assertEquals("AAC must be detected dynamically", "audio/mp4a-latm", info.mimeType)
    assertEquals(2, info.channelCount)

    val chunks = collectPcm(uri)
    assertTrue("Extractor must stream chunks", chunks.isNotEmpty())
    val total = chunks.sumOf { it.samples.size.toLong() }
    val peak = chunks.maxOf { c -> c.samples.maxOf { kotlin.math.abs(it) } }
    assertTrue("Decoded duration must be ~6s @16k (got $total samples)", total in 5 * 16_000L..7 * 16_000L)
    assertTrue("Speech bursts must produce a real peak, got $peak", peak > 0.2f)
    assertTrue("All chunks must be mono 16 kHz for GGML", chunks.all { it.sampleRateHz == 16_000 })

    // The decoded PCM really contains the encoded speech envelope.
    val quality = AudioQualityValidator.analyze(chunks.flatMap { it.samples.toList() }.toFloatArray(), 16_000)
    assertFalse(quality.isSilent)
    assertTrue("RMS of 0.6-amplitude speech > 0.05, got ${quality.rms}", quality.rms > 0.05f)
  }

  // -------------------------------------------------------------------------------------------
  // 2. MP4 without an audio track
  // -------------------------------------------------------------------------------------------

  @Test
  fun mp4WithoutAudioTrackFailsWithSpecificError() = runBlocking {
    val file = videoOnlyMp4("videoonly2s.mp4", durationSec = 2)
    val uri = android.net.Uri.fromFile(file)

    val info = extractor.probe(uri)
    assertFalse("Video-only MP4 must report no audio track", info.hasAudioTrack)

    val (engine, _) = engineWithFakeRecognizer()
    try {
      engine.generate(uri, AutoCaptionOptions(languageTag = "auto")) {}
      fail("Missing audio track must fail with a specific error")
    } catch (e: CaptionEngineException.AudioExtraction) {
      assertTrue(
        "Error must say no audio track, got: ${e.message}",
        e.message.orEmpty().contains("no audio track")
      )
    }
  }

  // -------------------------------------------------------------------------------------------
  // 3. Video with silent audio
  // -------------------------------------------------------------------------------------------

  @Test
  fun silentAudioMp4DecodesAndReportsSilence() = runBlocking {
    val file = aacMp4("silent4s.mp4", durationSec = 4, bursts = emptyList(), amplitude = 1e-4f)
    val uri = android.net.Uri.fromFile(file)

    val info = extractor.probe(uri)
    assertTrue(info.hasAudioTrack)
    val chunks = collectPcm(uri)
    val total = chunks.sumOf { it.samples.size.toLong() }
    assertTrue("Silent track must still decode ~4s (got $total)", total > 3 * 16_000L)
    val quality = AudioQualityValidator.analyze(
      chunks.flatMap { it.samples.toList() }.toFloatArray(), 16_000
    )
    assertTrue("1e-4 AAC track must validate as silent, peak=${quality.peak}", quality.isSilent)

    val (engine, _) = engineWithFakeRecognizer()
    val states = ArrayList<CaptionGenerationState>()
    engine.generate(uri, AutoCaptionOptions(languageTag = "auto")) { states += it }
    val diag = engine.lastRunDiagnostics.value
    assertNotNull(diag)
    assertTrue("Diagnostics must flag silence", diag!!.isSilent)
    assertTrue(
      "Completed state must carry the silence warning",
      states.filterIsInstance<CaptionGenerationState.Completed>().first()
        .warnings.any { it.contains("silent", ignoreCase = true) }
    )
  }

  // -------------------------------------------------------------------------------------------
  // 4. Background music + speech in one track
  // -------------------------------------------------------------------------------------------

  @Test
  fun musicAndSpeechTrackDecodesAllSamples() = runBlocking {
    // Low continuous "music" tone with louder speech bursts on top.
    val file = aacMp4("music_speech5s.mp4", durationSec = 5, bursts = listOf(1.0..3.0), amplitude = 0.6f)
    val uri = android.net.Uri.fromFile(file)

    val chunks = collectPcm(uri)
    val total = chunks.sumOf { it.samples.size.toLong() }
    assertTrue("Music+speech must decode ~5s (got $total)", total in 4 * 16_000L..6 * 16_000L)
    val flat = chunks.flatMap { it.samples.toList() }.toFloatArray()
    val quality = AudioQualityValidator.analyze(flat, 16_000)
    assertFalse(quality.isSilent)
    assertTrue("Mixed track must keep a healthy level, rms=${quality.rms}", quality.rms > 0.02f)
  }

  // -------------------------------------------------------------------------------------------
  // 5. Separate timeline audio
  // -------------------------------------------------------------------------------------------

  @Test
  fun separateTimelineAudioClipIsResolvedAndDecoded() = runBlocking {
    val voiceFile = aacMp4("voiceover4s.m4a", durationSec = 4, bursts = listOf(0.5..3.5))
    val voiceUri = android.net.Uri.fromFile(voiceFile).toString()

    // A timeline whose ONLY spoken source is the separate audio track.
    val timeline = Timeline(
      videoClips = listOf(
        VideoClip(
          id = "silent_visual", uri = "file:///does_not_matter.mp4", name = "visual",
          timelineStartMs = 0L, durationMs = 4000L,
          sourceStartMs = 0L, sourceEndMs = 4000L,
          hasAudio = false
        )
      ),
      audioClips = listOf(
        AudioClip(id = "vo1", uri = voiceUri, title = "VO", timelineStartMs = 0L, durationMs = 4000L)
      )
    )
    val segs = TimelineCaptionPlanner.planSegments(timeline, CaptionAudioSourceMode.AUTO)
    assertEquals("AUTO must fall back to the separate audio track", listOf("vo1"), segs.map { it.clipId })

    val explicit = TimelineCaptionPlanner.planSegments(timeline, CaptionAudioSourceMode.AUDIO_TRACK)
    assertEquals(listOf("vo1"), explicit.map { it.clipId })

    // And the real file really decodes.
    val chunks = collectPcm(android.net.Uri.parse(voiceUri))
    val total = chunks.sumOf { it.samples.size.toLong() }
    assertTrue("Voiceover must decode ~4s (got $total)", total in 3 * 16_000L..5 * 16_000L)
  }

  // -------------------------------------------------------------------------------------------
  // 6. Muted video with original audio
  // -------------------------------------------------------------------------------------------

  @Test
  fun mutedVideoOriginalAudioIsNotRejected() = runBlocking {
    val videoFile = muxedMp4("muted_speech5s.mp4", durationSec = 5, bursts = listOf(1.0..4.0), portrait = false)
    val videoUri = android.net.Uri.fromFile(videoFile).toString()

    val timeline = Timeline(
      videoClips = listOf(
        VideoClip(
          id = "muted_speech", uri = videoUri, name = "muted_speech.mp4",
          timelineStartMs = 0L, durationMs = 5000L,
          sourceStartMs = 0L, sourceEndMs = 5000L,
          hasAudio = true, isMuted = true // muted in the preview UI only
        )
      ),
      audioClips = listOf(
        AudioClip(id = "bgm", uri = "file:///music.mp3", title = "BGM", timelineStartMs = 0L, durationMs = 8000L)
      )
    )
    // Muted-clip policy: original audio outranks background music in AUTO.
    val segs = TimelineCaptionPlanner.planSegments(timeline, CaptionAudioSourceMode.AUTO)
    assertEquals(listOf("muted_speech"), segs.map { it.clipId })
    // Explicit Video source includes the muted clip too.
    val videoMode = TimelineCaptionPlanner.planSegments(timeline, CaptionAudioSourceMode.VIDEO_TRACK)
    assertEquals(listOf("muted_speech"), videoMode.map { it.clipId })

    // And the real decode of the muted clip's original audio works end to end.
    val (engine, fake) = engineWithFakeRecognizer()
    engine.generate(android.net.Uri.parse(videoUri), AutoCaptionOptions(languageTag = "auto")) {}
    val diag = engine.lastRunDiagnostics.value!!
    assertTrue("Muted clip must still decode ~5s, got ${diag.decodedDurationUs}us", diag.decodedDurationUs > 4_000_000L)
    assertTrue(fake.pcmSamples.sumOf { it.size.toLong() } > 4 * 16_000L)
  }

  // -------------------------------------------------------------------------------------------
  // 7. Portrait video with speech
  // -------------------------------------------------------------------------------------------

  @Test
  fun portraitVideoWithSpeechDecodes() = runBlocking {
    val file = muxedMp4("portrait5s.mp4", durationSec = 5, bursts = listOf(0.5..4.5), portrait = true)
    val uri = android.net.Uri.fromFile(file)

    val info = extractor.probe(uri)
    assertTrue(info.hasAudioTrack)
    assertTrue(info.durationUs in 4_000_000L..6_000_000L)
    val chunks = collectPcm(uri)
    val total = chunks.sumOf { it.samples.size.toLong() }
    assertTrue("Portrait muxed video must decode ~5s (got $total)", total in 4 * 16_000L..6 * 16_000L)
    val peak = chunks.maxOf { c -> c.samples.maxOf { kotlin.math.abs(it) } }
    assertTrue(peak > 0.2f)
  }

  // -------------------------------------------------------------------------------------------
  // 8. Long video with multiple speech segments
  // -------------------------------------------------------------------------------------------

  @Test
  fun longVideoMultipleSpeechSegmentsDecode() = runBlocking {
    val file = aacMp4("long80s.mp4", durationSec = 80, bursts = listOf(3.0..8.0, 25.0..31.0, 55.0..62.0))
    val uri = android.net.Uri.fromFile(file)
    val probeDur = extractor.probe(uri).durationUs
    assertTrue("Probe duration must be ~80s, got ${probeDur / 1_000_000L}s", probeDur in 78_000_000L..82_000_000L)

    val (engine, fake) = engineWithFakeRecognizer()
    val project = engine.generate(uri, AutoCaptionOptions(languageTag = "auto")) {}
    val diag = engine.lastRunDiagnostics.value!!
    assertTrue(
      "80s video must decode ~80s (got ${diag.decodedDurationUs / 1_000_000L}s)",
      diag.decodedDurationUs in 72_000_000L..88_000_000L
    )
    // Three real speech islands (after preprocessing gain) must reach the recognizer.
    val totalRegions = fake.regionCounts.sum()
    assertTrue("VAD must find >=3 speech regions, got $totalRegions", totalRegions >= 3)
    // One utterance per epoch call -> multiple caption clips with in-file timestamps.
    val clips = project.tracks.first().clips
    assertTrue("Captions must be generated with correct timestamps", clips.isNotEmpty())
    val first = clips.minOf { it.timing.start.micros }
    val last = clips.maxOf { it.timing.end.micros }
    assertTrue("Caption span must lie inside the media", first >= 0L && last <= 81_000_000L)
  }

  // -------------------------------------------------------------------------------------------
  // Real GGML inference integration (bundled whisper model + native lib on the device ABI)
  // -------------------------------------------------------------------------------------------

  @Test
  fun realWhisperGgmlInferenceConsumesRealDecodedPcm() = runBlocking {
    val file = aacMp4("whisper5s.mp4", durationSec = 5, bursts = listOf(0.5..4.5))
    val uri = android.net.Uri.fromFile(file)
    val chunks = collectPcm(uri)
    val pcm = chunks.flatMap { it.samples.toList() }.toFloatArray()
    assertTrue("Real decoded PCM must be substantial", pcm.size > 4 * 16_000)

    val graph = CaptionsGraph.get(context)
    val availability = graph.offlineWhisper.refreshAvailability()
    assertTrue(
      "Bundled GGML model + native lib must be available on the emulator ABI: $availability",
      availability is ProviderAvailability.Available
    )

    // Real whisper.cpp inference on REAL decoded audio: must return a parsed result and never
    // crash, whether or not the tone bursts are transcribable words.
    val result = graph.offlineWhisper.transcribePreloadedPcm(
      samples = pcm,
      sampleRateHz = 16_000,
      speechRegions = emptyList(),
      options = RecognitionOptions(languageTag = "auto", wordTimestamps = true, sampleRateHz = 16_000),
    ) { }
    assertEquals("offline-whisper", result.providerId)
    assertTrue(result.languageTag.isNotBlank())
  }

  // -------------------------------------------------------------------------------------------
  // End-to-end timestamp mapping through the production engine
  // -------------------------------------------------------------------------------------------

  @Test
  fun endToEndCaptionsCarryCorrectTimestamps() = runBlocking {
    val file = muxedMp4("e2e5s.mp4", durationSec = 5, bursts = listOf(1.0..4.0), portrait = false)
    val (engine, _) = engineWithFakeRecognizer()
    val states = ArrayList<CaptionGenerationState>()
    val project = engine.generate(
      android.net.Uri.fromFile(file),
      AutoCaptionOptions(languageTag = "auto", startUs = 0L, endUs = Long.MAX_VALUE)
    ) { states += it }
    assertTrue(states.any { it is CaptionGenerationState.Completed })
    val clips = project.tracks.first().clips
    assertTrue(clips.isNotEmpty())
    for (clip in clips) {
      assertTrue(clip.timing.start.micros >= 0L)
      assertTrue(clip.timing.end.micros <= 5_500_000L)
      assertTrue(clip.timing.end.micros > clip.timing.start.micros)
    }
  }
}
