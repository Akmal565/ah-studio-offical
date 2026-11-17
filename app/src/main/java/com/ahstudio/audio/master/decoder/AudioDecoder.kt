package com.ahstudio.audio.master.decoder

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteOrder

class DecodedPcm(val data: Array<FloatArray>, val sampleRate: Int, val channels: Int)

interface AudioDecoder {
    fun decode(uri: String, startUs: Long = 0L, endUs: Long = -1L): DecodedPcm
}

class MediaCodecAudioDecoder(
    private val context: Context,
    private val maxPcmBytes: Long = Long.MAX_VALUE,
    private val checkCancelled: (() -> Unit)? = null,
) : AudioDecoder {
    override fun decode(uri: String, startUs: Long, endUs: Long): DecodedPcm {
        val ex = MediaExtractor()
        try {
            if (uri.startsWith("content:")) {
                ex.setDataSource(context, Uri.parse(uri), null)
            } else ex.setDataSource(if (uri.startsWith("file:")) Uri.parse(uri).path ?: uri else uri)

            var trackIdx = -1
            var format: MediaFormat? = null
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) { trackIdx = i; format = f; break }
            }
            require(trackIdx >= 0) { "No audio track in $uri" }
            ex.selectTrack(trackIdx)
            if (startUs > 0) ex.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val mime = format!!.getString(MediaFormat.KEY_MIME)!!
            var sr = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var ch = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)

            val codec = MediaCodec.createDecoderByType(mime)
            var started = false
            try {
                codec.configure(format, null, null, 0); codec.start(); started = true
                val chunks = ArrayList<FloatArray>(); var totalFrames = 0L
                val info = MediaCodec.BufferInfo()
                var inputDone = false; var outputDone = false
                while (!outputDone) {
                    checkCancelled?.invoke()
                    if (!inputDone) {
                        val inIdx = codec.dequeueInputBuffer(10_000)
                        if (inIdx >= 0) {
                            val bb = codec.getInputBuffer(inIdx)!!
                            bb.clear()
                            val sz = ex.readSampleData(bb, 0)
                            if (sz < 0 || (endUs in 1..ex.sampleTime)) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true
                            } else { codec.queueInputBuffer(inIdx, 0, sz, ex.sampleTime, 0); ex.advance() }
                        }
                    }
                    when (val outIdx = codec.dequeueOutputBuffer(info, 10_000)) {
                        in 0..Int.MAX_VALUE -> {
                            if (info.size > 0) {
                                val ob = codec.getOutputBuffer(outIdx)!!
                                ob.order(ByteOrder.LITTLE_ENDIAN); ob.position(info.offset); ob.limit(info.offset + info.size)
                                val outputFormat = codec.outputFormat
                                val encoding = if (outputFormat.containsKey(MediaFormat.KEY_PCM_ENCODING))
                                    outputFormat.getInteger(MediaFormat.KEY_PCM_ENCODING) else android.media.AudioFormat.ENCODING_PCM_16BIT
                                require(encoding == android.media.AudioFormat.ENCODING_PCM_16BIT || encoding == android.media.AudioFormat.ENCODING_PCM_FLOAT) {
                                    "Unsupported decoder PCM encoding: $encoding"
                                }
                                val floatPcm = encoding == android.media.AudioFormat.ENCODING_PCM_FLOAT
                                val frames = info.size / (ch * if (floatPcm) 4 else 2)
                                if (frames > 0) {
                                    // A seek lands on the sync frame AT OR BEFORE startUs, so the first
                                    // buffer(s) can begin before the requested start. Drop those samples:
                                    // callers index the result as if it really began at startUs (the WAV
                                    // renderer and the level analysers both assumed that), and the old
                                    // code returned windows shifted early by a sync frame.
                                    var skip = 0
                                    if (startUs > 0 && info.presentationTimeUs < startUs) {
                                        val safeRate = sr.coerceAtLeast(1)
                                        val bufferEndUs = info.presentationTimeUs + frames * 1_000_000L / safeRate
                                        skip = if (bufferEndUs <= startUs) frames
                                        else (((startUs - info.presentationTimeUs) * safeRate + 999_999L) / 1_000_000L).toInt().coerceIn(0, frames)
                                    }
                                    val endFrame = if (endUs > 0) {
                                        (((endUs - info.presentationTimeUs) * sr.coerceAtLeast(1) + 999_999L) / 1_000_000L)
                                            .coerceIn(0L, frames.toLong()).toInt()
                                    } else frames
                                    val kept = (endFrame - skip).coerceAtLeast(0)
                                    if (kept > 0) {
                                        require(totalFrames + kept <= Int.MAX_VALUE &&
                                            (totalFrames + kept) * ch * 4L <= maxPcmBytes) {
                                            "Audio is too long to process in available memory. Trim the clip and try again."
                                        }
                                        val inter = FloatArray(kept * ch)
                                        var k = 0
                                        if (floatPcm) { val fb = ob.asFloatBuffer(); for (i in skip until endFrame) for (c in 0 until ch) { inter[k] = fb.get(i * ch + c); k++ } }
                                        else { val sb = ob.asShortBuffer(); for (i in skip until endFrame) for (c in 0 until ch) { inter[k] = sb.get(i * ch + c) / 32768f; k++ } }
                                        chunks.add(inter); totalFrames += kept
                                    }
                                }
                            }
                            codec.releaseOutputBuffer(outIdx, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                        }
                        MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val f = codec.outputFormat
                            val newRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            val newChannels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            require(totalFrames == 0L || (sr == newRate && ch == newChannels)) {
                                "Audio format changed during decoding"
                            }
                            sr = newRate
                            ch = newChannels
                        }
                    }
                }
                return planarize(chunks, ch, totalFrames.toInt(), sr, ch)
            } finally {
                try { if (started) codec.stop() } finally { codec.release() }
            }
        } finally { ex.release() }
    }

    private fun planarize(chunks: List<FloatArray>, channels: Int, totalFrames: Int, sr: Int, ch: Int): DecodedPcm {
        val out = Array(ch) { FloatArray(totalFrames) }
        var f = 0
        for (chunk in chunks) {
            var k = 0
            while (k < chunk.size && f < totalFrames) {
                for (c in 0 until ch) { if (f < totalFrames) out[c][f] = chunk[k]; k++ }
                f++
            }
        }
        return DecodedPcm(out, sr, ch)
    }
}

class WavPcmReader {
    fun read(file: File): DecodedPcm {
        RandomAccessFile(file, "r").use { raf ->
            val riff = ByteArray(12); raf.readFully(riff)
            require(String(riff, 0, 4) == "RIFF" && String(riff, 8, 4) == "WAVE") { "Not a WAV file" }
            var audioFormat = 0; var channels = 0; var sampleRate = 0; var bits = 0
            var dataStart = -1L; var dataLen = 0L
            while (true) {
                val hdr = ByteArray(8)
                if (raf.read(hdr) < 8) break
                val id = String(hdr, 0, 4); val size = ((hdr[4].toLong() and 0xFF) or ((hdr[5].toLong() and 0xFF) shl 8) or
                    ((hdr[6].toLong() and 0xFF) shl 16) or ((hdr[7].toLong() and 0xFF) shl 24))
                if (id == "fmt ") {
                    val fb = ByteArray(size.toInt()); raf.readFully(fb)
                    audioFormat = (fb[0].toInt() and 0xFF) or ((fb[1].toInt() and 0xFF) shl 8)
                    channels = (fb[2].toInt() and 0xFF) or ((fb[3].toInt() and 0xFF) shl 8)
                    sampleRate = (fb[4].toInt() and 0xFF) or ((fb[5].toInt() and 0xFF) shl 8) or
                        ((fb[6].toInt() and 0xFF) shl 16) or ((fb[7].toInt() and 0xFF) shl 24)
                    bits = (fb[14].toInt() and 0xFF) or ((fb[15].toInt() and 0xFF) shl 8)
                } else if (id == "data") { dataStart = raf.filePointer; dataLen = size; break }
                else raf.seek(raf.filePointer + size + (size and 1))
            }
            require(dataStart >= 0) { "No data chunk" }
            val bytesPerSample = bits / 8
            val frames = (dataLen / (channels * bytesPerSample)).toInt()
            val out = Array(channels) { FloatArray(frames) }
            raf.seek(dataStart)
            val buf = ByteArray(channels * bytesPerSample)
            for (f in 0 until frames) {
                raf.readFully(buf)
                for (c in 0 until channels) {
                    val o = c * bytesPerSample
                    out[c][f] = when {
                        audioFormat == 3 && bits == 32 -> java.lang.Float.intBitsToFloat(
                            (buf[o].toInt() and 0xFF) or ((buf[o+1].toInt() and 0xFF) shl 8) or
                            ((buf[o+2].toInt() and 0xFF) shl 16) or ((buf[o+3].toInt() and 0xFF) shl 24))
                        bits == 16 -> (((buf[o].toInt() and 0xFF) or ((buf[o+1].toInt() and 0xFF) shl 8)).toShort()) / 32768f
                        bits == 24 -> {
                            var v = (buf[o].toInt() and 0xFF) or ((buf[o+1].toInt() and 0xFF) shl 8) or ((buf[o+2].toInt() and 0xFF) shl 16)
                            if (v and 0x800000 != 0) v = v or -0x1000000
                            v / 8388608f
                        }
                        else -> throw IllegalArgumentException("Unsupported WAV: fmt=$audioFormat bits=$bits")
                    }
                }
            }
            return DecodedPcm(out, sampleRate, channels)
        }
    }
}

object AudioDecoderFactory {
    fun create(context: Context): AudioDecoder = MediaCodecAudioDecoder(context)
    fun isWav(path: String): Boolean {
        val f = File(path)
        if (!f.exists() || f.length() < 12) return false
        f.inputStream().use { s ->
            val h = ByteArray(12); if (s.read(h) < 12) return false
            return String(h, 0, 4) == "RIFF" && String(h, 8, 4) == "WAVE"
        }
    }
}
