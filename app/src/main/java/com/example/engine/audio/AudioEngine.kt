package com.example.engine.audio

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.speech.tts.TextToSpeech
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.Locale
import kotlin.math.log10
import kotlin.math.sin

class AudioEngine(private val context: Context) {
  private val tag = "AudioEngine"

  private var tts: TextToSpeech? = null
  private val _ttsReady = MutableStateFlow(false)
  val ttsReady: StateFlow<Boolean> = _ttsReady.asStateFlow()

  private val _isRecording = MutableStateFlow(false)
  val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

  private val _recordingDurationMs = MutableStateFlow(0L)
  val recordingDurationMs: StateFlow<Long> = _recordingDurationMs.asStateFlow()

  private val _currentDecibels = MutableStateFlow(0f)
  val currentDecibels: StateFlow<Float> = _currentDecibels.asStateFlow()

  private var mediaRecorder: MediaRecorder? = null
  private var currentRecordingFile: File? = null
  private var recordingJob: Job? = null
  private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

  // Dedicated audio player for sound effects and music tracks
  private val sfxPlayer: ExoPlayer = ExoPlayer.Builder(context.applicationContext).build()

  init {
    try {
      tts = TextToSpeech(context.applicationContext) { status ->
        if (status == TextToSpeech.SUCCESS) {
          tts?.language = Locale.US
          _ttsReady.value = true
        }
      }
    } catch (e: Exception) {
      Log.w(tag, "TTS initialization error", e)
    }
  }

  fun playAudioUri(uriString: String) {
    try {
      val mediaItem = MediaItem.fromUri(Uri.parse(uriString))
      sfxPlayer.setMediaItem(mediaItem)
      sfxPlayer.prepare()
      sfxPlayer.play()
    } catch (e: Exception) {
      Log.e(tag, "Failed to play audio URI $uriString", e)
    }
  }

  fun stopAudio() {
    sfxPlayer.stop()
  }

  fun synthesizeTts(text: String, voicePitch: Float = 1.0f, speechRate: Float = 1.0f) {
    if (_ttsReady.value && text.isNotBlank()) {
      try {
        tts?.setPitch(voicePitch)
        tts?.setSpeechRate(speechRate)
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "AH_TTS_${System.currentTimeMillis()}")
      } catch (e: Exception) {
        Log.e(tag, "TTS speak failed", e)
      }
    }
  }

  /**
   * Retrieves optimal hardware sample rate from AudioManager, defaulting to 48000 Hz pro video standard.
   */
  fun getOptimalSampleRate(): Int {
    return try {
      val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
      val rateStr = audioManager?.getProperty(android.media.AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
      rateStr?.toIntOrNull()?.coerceIn(44100, 96000) ?: 48000
    } catch (_: Throwable) {
      48000
    }
  }

  /**
   * Starts real microphone voice recording to an AAC/M4A file using MediaRecorder.
   */
  fun startVoiceRecording(onDurationTick: (Long) -> Unit) {
    var recorder: MediaRecorder? = null
    try {
      val outputDir = File(context.cacheDir, "audio_recordings").apply { if (!exists()) mkdirs() }
      val file = File(outputDir, "voiceover_${System.currentTimeMillis()}.m4a")
      currentRecordingFile = file

      recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        MediaRecorder(context)
      } else {
        @Suppress("DEPRECATION")
        MediaRecorder()
      }

      val sampleRate = getOptimalSampleRate()
      recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
      recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
      recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
      recorder.setAudioEncodingBitRate(128000)
      recorder.setAudioSamplingRate(sampleRate)
      recorder.setOutputFile(file.absolutePath)
      recorder.prepare()
      recorder.start()

      mediaRecorder = recorder
      _isRecording.value = true
      _recordingDurationMs.value = 0L

      val startTime = System.currentTimeMillis()
      val runningRecorder = recorder // immutable snapshot for the meter coroutine
      recordingJob?.cancel()
      recordingJob = scope.launch {
        while (isActive && _isRecording.value) {
          val elapsed = System.currentTimeMillis() - startTime
          _recordingDurationMs.value = elapsed
          onDurationTick(elapsed)

          val amp = try { runningRecorder?.maxAmplitude ?: 0 } catch (e: Exception) { 0 }
          val db = if (amp > 0) (20 * log10(amp / 32767f)).coerceIn(-60f, 0f) else -60f
          _currentDecibels.value = db
          delay(100L)
        }
      }
    } catch (e: Exception) {
      Log.e(tag, "Failed to start real audio recording", e)
      _isRecording.value = false
      // AU-08: prepare()/start() can throw (permission revoked mid-flow, mic held by another app).
      // The local recorder was never assigned to mediaRecorder in that path, so without this
      // release it leaked its native resources and kept the mic busy for every later attempt.
      try {
        recorder?.release()
      } catch (releaseError: Exception) {
        Log.w(tag, "MediaRecorder release after failed start", releaseError)
      }
      currentRecordingFile = null
    }
  }

  fun updateRecordingState(durationMs: Long, amplitude: Float) {
    _recordingDurationMs.value = durationMs
    _currentDecibels.value = amplitude
  }

  /**
   * Stops recording and returns the captured file, or null when nothing was written.
   * Callers must not invent silence or report success on a missing file.
   */
  fun stopVoiceRecording(): File? {
    _isRecording.value = false
    recordingJob?.cancel()
    try {
      mediaRecorder?.stop()
    } catch (e: Exception) {
      Log.w(tag, "MediaRecorder stop warning", e)
    }
    try {
      mediaRecorder?.release()
    } catch (e: Exception) {
      Log.w(tag, "MediaRecorder release warning", e)
    }
    mediaRecorder = null

    val file = currentRecordingFile
    currentRecordingFile = null
    if (file == null || !file.exists() || file.length() == 0L) {
      Log.w(tag, "Recording produced no audio file")
      return null
    }
    return file
  }

  /**
   * Extracts real audio track from a video file/URI into an .m4a file.
   */
  fun extractAudioFromVideo(videoUri: String, persist: Boolean = false): File? {
    val outputDir = File(if (persist) context.filesDir else context.cacheDir, "extracted_audio").apply { if (!exists()) mkdirs() }
    val outputFile = File(outputDir, "audio_${System.currentTimeMillis()}.m4a")

    val extractor = MediaExtractor()
    var muxer: MediaMuxer? = null
    try {
      val uri = Uri.parse(videoUri)
      if (uri.scheme == "content" || uri.scheme == "file") {
        extractor.setDataSource(context, uri, null)
      } else {
        extractor.setDataSource(videoUri)
      }

      var audioTrackIndex = -1
      for (i in 0 until extractor.trackCount) {
        val format = extractor.getTrackFormat(i)
        val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
        if (mime.startsWith("audio/")) {
          audioTrackIndex = i
          break
        }
      }

      if (audioTrackIndex == -1) return null

      extractor.selectTrack(audioTrackIndex)
      val format = extractor.getTrackFormat(audioTrackIndex)
      // Latch the first sample before the copy loop: getSampleTime() may return -1 right after
      // selectTrack() on some container/OEM extractor combinations (same quirk class as
      // AndroidAudioExtractor.kt:141-146). A -1 PTS written into the muxer makes MediaMuxer
      // reject the whole extraction, so seekTo() deterministically positions on the first sync
      // sample — which for audio tracks is the first sample itself.
      extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)

      muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
      val muxerTrack = muxer.addTrack(format)
      muxer.start()

      // readSampleData() returns -1 not only at end-of-stream but also when the buffer cannot
      // hold the sample; the copy loop would misread that as EOS and silently truncate the
      // output. Size the buffer for the largest sample the track advertises.
      val buffer = ByteBuffer.allocate(sampleBufferCapacity(format))
      val bufferInfo = android.media.MediaCodec.BufferInfo()
      var samplesWritten = 0

      while (true) {
        val sampleSize = extractor.readSampleData(buffer, 0)
        if (sampleSize < 0) break

        if (sampleSize == 0) {
          // A zero-size sample is a container marker, not audio data, and MediaMuxer rejects
          // zero-length writes; skip it instead of failing the whole extraction (same policy
          // as AudioMediaImporter.measure()).
          if (!extractor.advance()) break
          continue
        }

        bufferInfo.offset = 0
        bufferInfo.size = sampleSize
        bufferInfo.presentationTimeUs = extractor.sampleTime
        bufferInfo.flags = extractor.sampleFlags

        muxer.writeSampleData(muxerTrack, buffer, bufferInfo)
        samplesWritten++
        extractor.advance()
      }

      // MediaMuxer.stop() throws when zero samples were written (e.g. an audio track the
      // muxer silently dropped). Delete the partial file and report null explicitly so no
      // stale/truncated .m4a is left behind for later callers; the panel then falls back to
      // importing the original container, which the timeline can still play.
      if (samplesWritten == 0) {
        runCatching { outputFile.delete() }
        return null
      }

      muxer.stop()
      return outputFile
    } catch (e: Exception) {
      Log.e(tag, "Audio extraction failed", e)
      // A truncated .m4a (no moov box) is unplayable; leaving it in the cache only wastes space
      // and risks handing a dead file to a later caller.
      runCatching { outputFile.delete() }
      return null
    } finally {
      extractor.release()
      try { muxer?.release() } catch (ignored: Exception) {}
    }
  }

  /** Largest sample the audio track advertises, clamped to sane bounds. readSampleData()
   *  returns -1 both at end-of-stream and when the buffer is too small, so the remux copy
   *  buffer must be sized for real samples or valid tracks get silently truncated. */
  private fun sampleBufferCapacity(format: MediaFormat): Int =
    (if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0)
      .coerceIn(64 * 1024, 4 * 1024 * 1024)

  /**
   * Extracts accurate waveform amplitudes from an audio file.
   */
  fun extractWaveformFromFile(audioFile: File, sampleCount: Int = 32): List<Float> {
    val extracted = AudioWaveformManager.extractWaveformFromFile(audioFile, sampleCount)
    return if (extracted.size >= 8) extracted else emptyList()
  }

  fun playUriPreview(uriString: String) {
    try {
      val mediaItem = MediaItem.fromUri(Uri.parse(uriString))
      sfxPlayer.setMediaItem(mediaItem)
      sfxPlayer.prepare()
      sfxPlayer.play()
    } catch (e: Exception) {
      Log.e(tag, "Failed to preview audio $uriString", e)
    }
  }

  /**
   * Previews a voice effect through [AdvancedAudioProcessor] on a short voiced tone,
   * not a generic catalog whoosh.
   */
  fun playVoiceEffectPreview(
    effect: com.example.domain.model.VoiceEffect,
    pitchShiftSemitones: Float = 0f
  ) {
    try {
      val sampleRate = 22050
      val frames = sampleRate
      val pcm = ShortArray(frames)
      for (i in 0 until frames) {
        val t = i.toDouble() / sampleRate
        val env = sin(Math.PI * (i.toDouble() / frames)).coerceIn(0.0, 1.0)
        val wave = 0.55 * sin(2.0 * Math.PI * 180.0 * t) +
          0.30 * sin(2.0 * Math.PI * 360.0 * t) +
          0.15 * sin(2.0 * Math.PI * 720.0 * t)
        pcm[i] = (wave * env * 24000.0).toInt().coerceIn(-32768, 32767).toShort()
      }
      val processed = AdvancedAudioProcessor.processPcmBuffer(
        pcm = pcm,
        sampleRate = sampleRate,
        channels = 1,
        effects = com.example.domain.model.AudioEffectsSettings(
          voiceEffect = effect,
          pitchShiftSemitones = pitchShiftSemitones
        )
      )
      val previewDir = File(context.cacheDir, "voice_fx_preview").apply { if (!exists()) mkdirs() }
      val previewFile = File(previewDir, "preview_${effect.name.lowercase()}.wav")
      writeWavFile(previewFile, processed, sampleRate)
      val mediaItem = MediaItem.fromUri(Uri.fromFile(previewFile))
      sfxPlayer.setMediaItem(mediaItem)
      sfxPlayer.prepare()
      sfxPlayer.play()
    } catch (e: Exception) {
      Log.e(tag, "Failed to preview voice effect $effect", e)
    }
  }

  private fun writeWavFile(file: File, pcm: ShortArray, sampleRate: Int) {
    val totalAudioLen = pcm.size * 2
    val totalDataLen = totalAudioLen + 36
    val byteRate = sampleRate * 2

    val header = ByteArray(44)
    header[0] = 'R'.code.toByte()
    header[1] = 'I'.code.toByte()
    header[2] = 'F'.code.toByte()
    header[3] = 'F'.code.toByte()
    header[4] = (totalDataLen and 0xff).toByte()
    header[5] = ((totalDataLen shr 8) and 0xff).toByte()
    header[6] = ((totalDataLen shr 16) and 0xff).toByte()
    header[7] = ((totalDataLen shr 24) and 0xff).toByte()
    header[8] = 'W'.code.toByte()
    header[9] = 'A'.code.toByte()
    header[10] = 'V'.code.toByte()
    header[11] = 'E'.code.toByte()
    header[12] = 'f'.code.toByte()
    header[13] = 'm'.code.toByte()
    header[14] = 't'.code.toByte()
    header[15] = ' '.code.toByte()
    header[16] = 16 // Subchunk1Size (16 for PCM)
    header[17] = 0
    header[18] = 0
    header[19] = 0
    header[20] = 1 // AudioFormat 1 = PCM
    header[21] = 0
    header[22] = 1 // Mono = 1
    header[23] = 0
    header[24] = (sampleRate and 0xff).toByte()
    header[25] = ((sampleRate shr 8) and 0xff).toByte()
    header[26] = ((sampleRate shr 16) and 0xff).toByte()
    header[27] = ((sampleRate shr 24) and 0xff).toByte()
    header[28] = (byteRate and 0xff).toByte()
    header[29] = ((byteRate shr 8) and 0xff).toByte()
    header[30] = ((byteRate shr 16) and 0xff).toByte()
    header[31] = ((byteRate shr 24) and 0xff).toByte()
    header[32] = 2 // BlockAlign
    header[33] = 0
    header[34] = 16 // BitsPerSample
    header[35] = 0
    header[36] = 'd'.code.toByte()
    header[37] = 'a'.code.toByte()
    header[38] = 't'.code.toByte()
    header[39] = 'a'.code.toByte()
    header[40] = (totalAudioLen and 0xff).toByte()
    header[41] = ((totalAudioLen shr 8) and 0xff).toByte()
    header[42] = ((totalAudioLen shr 16) and 0xff).toByte()
    header[43] = ((totalAudioLen shr 24) and 0xff).toByte()

    FileOutputStream(file).use { fos ->
      fos.write(header)
      val byteBuffer = ByteBuffer.allocate(pcm.size * 2)
      byteBuffer.order(java.nio.ByteOrder.LITTLE_ENDIAN)
      for (s in pcm) {
        byteBuffer.putShort(s)
      }
      fos.write(byteBuffer.array())
      fos.flush()
    }
  }

  fun release() {
    recordingJob?.cancel()
    scope.cancel()
    try {
      mediaRecorder?.release()
      tts?.stop()
      tts?.shutdown()
      sfxPlayer.release()
    } catch (e: Exception) {
      Log.w(tag, "AudioEngine release warning", e)
    }
  }
}
