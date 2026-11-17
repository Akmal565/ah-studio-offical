package com.ahstudio.captions.android.audio

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.ahstudio.captions.audio.AudioChunk
import com.ahstudio.captions.audio.AudioExtractor
import com.ahstudio.captions.audio.AudioInfo
import com.ahstudio.captions.audio.StreamingLinearResampler
import com.ahstudio.captions.core.errors.CaptionEngineException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min

class AndroidAudioExtractor(private val context: Context) : AudioExtractor {

    override fun probe(uri: Uri): AudioInfo {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(context, uri, null)
            var hasAudio = false
            var audioMime: String? = null
            var channels: Int? = null
            var durationUs = -1L
            var rateHint: Int? = null
            for (t in 0 until ex.trackCount) {
                val fmt = ex.getTrackFormat(t)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    hasAudio = true
                    audioMime = mime
                    if (fmt.containsKey(MediaFormat.KEY_DURATION)) durationUs = fmt.getLong(MediaFormat.KEY_DURATION)
                    if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) rateHint = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    break
                }
            }
            if (durationUs <= 0) {
                durationUs = runCatching {
                    MediaMetadataRetriever().use { r ->
                        r.setDataSource(context, uri)
                        (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) * 1000L
                    }
                }.getOrDefault(-1L)
            }
            return AudioInfo(
                hasAudioTrack = hasAudio,
                durationUs = durationUs,
                sampleRateHint = rateHint,
                mimeType = audioMime,
                channelCount = channels,
            )
        } catch (e: Exception) {
            throw CaptionEngineException.AudioExtraction("cannot open media: ${e.message}", e)
        } finally {
            runCatching { ex.release() }
        }
    }

    override fun extract(uri: Uri, targetSampleRate: Int): Flow<AudioChunk> =
        extractWindow(uri = uri, targetSampleRate = targetSampleRate, startUs = 0L, endUs = Long.MAX_VALUE)

    override fun extractWindow(
        uri: Uri,
        targetSampleRate: Int,
        startUs: Long,
        endUs: Long,
    ): Flow<AudioChunk> = flow {
        val safeTargetRate = targetSampleRate.coerceAtLeast(8_000)
        val safeStartUs = startUs.coerceAtLeast(0L)
        if (endUs <= safeStartUs) {
            // A degenerate window (stale trim metadata, sourceEnd <= sourceStart) used to return an
            // EMPTY flow that downstream reported as a successful "0.0s decoded / no speech" run.
            // Fail with the specific cause instead; callers recover via the full-window retry.
            throw CaptionEngineException.AudioExtraction(
                "invalid audio window: start=${startUs}us end=${endUs}us (end must be after start)"
            )
        }

        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            ex.setDataSource(context, uri, null)
            var trackIndex = -1
            var format: MediaFormat? = null
            for (t in 0 until ex.trackCount) {
                val fmt = ex.getTrackFormat(t)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    trackIndex = t
                    format = fmt
                    break
                }
            }
            if (format == null) throw CaptionEngineException.AudioExtraction("media contains no audio track")

            var outRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(1)
            var outChannels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            var pcmFloat = runCatching {
                format.getInteger(MediaFormat.KEY_PCM_ENCODING) == android.media.AudioFormat.ENCODING_PCM_FLOAT
            }.getOrDefault(false)

            ex.selectTrack(trackIndex)
            if (safeStartUs > 0L) {
                ex.seekTo(safeStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }

            val mime = format.getString(MediaFormat.KEY_MIME)!!
            val dec = try {
                MediaCodec.createDecoderByType(mime)
            } catch (e: Exception) {
                throw CaptionEngineException.AudioExtraction(
                    "Audio decoder initialization failed: no system decoder for $mime (${e.message})", e
                )
            }
            codec = dec
            try {
                dec.configure(format, null, null, 0)
                dec.start()
            } catch (e: Exception) {
                runCatching { dec.release() }
                throw CaptionEngineException.AudioExtraction(
                    "Audio decoder initialization failed for $mime (rate=$outRate, channels=$outChannels): ${e.message}", e
                )
            }

            val resampler = StreamingLinearResampler(outRate, safeTargetRate)
            val info = MediaCodec.BufferInfo()
            var inputEos = false
            var outputEos = false

            // Some container/OEM extractor combinations report a missing or negative PTS for the
            // first audio samples (edit lists, priming offsets) while the compressed data itself is
            // perfectly decodable. The old loop treated `sampleTime < 0` as terminal EOS and aborted
            // before decoding a single buffer — the decoded audio then showed as 0.0s with no error.
            // The PTS is now synthesized from cumulative input frames whenever the extractor's own
            // timestamp is unavailable, and only `readSampleData < 0` counts as true end-of-stream.
            var synthesizedPtsUs = safeStartUs

            // Compressed audio carries a fixed number of PCM frames per sample for the common
            // codecs, so the synthesized timeline advances by whole frames per queued sample
            // (NOT by compressed bytes — a ~350 byte AAC sample still holds 1024 PCM frames).
            val framesPerCompressedSample: Long = when {
                mime.contains("mp4a") || mime.contains("aac") -> 1024L
                mime.contains("mpeg") || mime.contains("mp3") -> 1152L
                mime.contains("opus") -> 960L
                mime.contains("flac") -> 4096L
                mime.contains("vorbis") -> 1024L
                else -> 1024L
            }

            fun estimateSamplePtsAdvance(): Long =
                if (outRate > 0) (framesPerCompressedSample * 1_000_000L) / outRate else 0L

            // `acc` stores RESAMPLED mono samples at `safeTargetRate` (e.g. 16,000 Hz) — never raw `outRate`!
            var acc = FloatArray(safeTargetRate * 2)
            var accLen = 0
            var chunkStartUs = 0L
            var initializedStart = false
            var monoScratch = FloatArray(4096)
            var producedSamples = 0L

            fun appendResampled(sample: Float) {
                if (accLen == acc.size) {
                    acc = acc.copyOf(acc.size * 2)
                }
                acc[accLen++] = sample
                producedSamples++
            }

            fun decodeAndResampleBuffer(buffer: java.nio.ByteBuffer, size: Int, ptsUs: Long): Boolean {
                val bytesPerSample = if (pcmFloat) 4 else 2
                val totalFrames = size / bytesPerSample / outChannels
                if (totalFrames <= 0) return false

                val bufEndUs = ptsUs + (totalFrames.toLong() * 1_000_000L) / outRate
                if (bufEndUs <= safeStartUs) {
                    return false
                }
                if (ptsUs >= endUs) {
                    return true // Reached end of requested clip window!
                }

                val skipFrames = if (ptsUs < safeStartUs) {
                    (((safeStartUs - ptsUs) * outRate) / 1_000_000L).toInt().coerceIn(0, totalFrames)
                } else {
                    0
                }
                val limitFrames = if (endUs < Long.MAX_VALUE && bufEndUs > endUs) {
                    (((endUs - ptsUs) * outRate) / 1_000_000L).toInt().coerceIn(skipFrames, totalFrames)
                } else {
                    totalFrames
                }
                val keepFrames = limitFrames - skipFrames
                if (keepFrames <= 0) return ptsUs >= endUs

                if (!initializedStart) {
                    val effectivePtsUs = ptsUs + (skipFrames.toLong() * 1_000_000L) / outRate
                    chunkStartUs = (effectivePtsUs - safeStartUs).coerceAtLeast(0L)
                    initializedStart = true
                }

                if (monoScratch.size < keepFrames) {
                    monoScratch = FloatArray(max(keepFrames, monoScratch.size * 2))
                }

                buffer.order(ByteOrder.LITTLE_ENDIAN)
                val invChannels = 1f / outChannels.toFloat()
                if (pcmFloat) {
                    val fb = buffer.asFloatBuffer()
                    for (i in 0 until keepFrames) {
                        val f = skipFrames + i
                        var sum = 0f
                        for (c in 0 until outChannels) sum += fb.get(f * outChannels + c)
                        monoScratch[i] = sum * invChannels
                    }
                } else {
                    val sb = buffer.asShortBuffer()
                    val scale = invChannels / 32768f
                    for (i in 0 until keepFrames) {
                        val f = skipFrames + i
                        var sum = 0
                        for (c in 0 until outChannels) sum += sb.get(f * outChannels + c).toInt()
                        monoScratch[i] = sum * scale
                    }
                }

                resampler.push(monoScratch, keepFrames, ::appendResampled)
                return endUs < Long.MAX_VALUE && bufEndUs >= endUs
            }

            while (!outputEos) {
                currentCoroutineContext().ensureActive()

                if (!inputEos) {
                    val ib = dec.dequeueInputBuffer(8_000)
                    if (ib >= 0) {
                        val buf = dec.getInputBuffer(ib)!!
                        val size = ex.readSampleData(buf, 0)
                        val extractorPts = ex.sampleTime
                        when {
                            size < 0 -> {
                                // True end of stream: the extractor has no more compressed samples.
                                dec.queueInputBuffer(ib, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputEos = true
                            }
                            endUs < Long.MAX_VALUE && extractorPts.coerceAtLeast(synthesizedPtsUs) > endUs + 250_000L -> {
                                dec.queueInputBuffer(ib, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputEos = true
                            }
                            else -> {
                                val ptsUs = if (extractorPts >= 0L) extractorPts else synthesizedPtsUs
                                dec.queueInputBuffer(ib, 0, size, ptsUs, 0)
                                ex.advance()
                                synthesizedPtsUs += estimateSamplePtsAdvance()
                            }
                        }
                    }
                }

                when (val ob = dec.dequeueOutputBuffer(info, 8_000)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val of = dec.outputFormat
                        outRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(1)
                        outChannels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                        pcmFloat = runCatching {
                            of.getInteger(MediaFormat.KEY_PCM_ENCODING) == android.media.AudioFormat.ENCODING_PCM_FLOAT
                        }.getOrDefault(pcmFloat)
                        resampler.updateSourceRate(outRate)
                    }
                    MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    else -> if (ob >= 0) {
                        var hitWindowEnd = false
                        if (info.size > 0) {
                            val buf = dec.getOutputBuffer(ob)!!
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            hitWindowEnd = decodeAndResampleBuffer(
                                buffer = buf,
                                size = info.size,
                                ptsUs = info.presentationTimeUs.coerceAtLeast(0L),
                            )
                        }
                        dec.releaseOutputBuffer(ob, false)
                        if (hitWindowEnd || (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0)) {
                            outputEos = true
                        }

                        while (accLen >= safeTargetRate) {
                            val oneSecond = acc.copyOfRange(0, safeTargetRate)
                            val remaining = accLen - safeTargetRate
                            if (remaining > 0) {
                                System.arraycopy(acc, safeTargetRate, acc, 0, remaining)
                            }
                            accLen = remaining
                            emit(AudioChunk(oneSecond, chunkStartUs, safeTargetRate))
                            chunkStartUs += 1_000_000L
                        }
                    }
                }
            }

            if (accLen > 0) {
                val tail = acc.copyOfRange(0, min(accLen, acc.size))
                emit(AudioChunk(tail, chunkStartUs.coerceAtLeast(0L), safeTargetRate))
            }

            if (producedSamples == 0L) {
                // The container advertised an audio track and the decoder initialized, yet not one
                // PCM sample came out. Never let this masquerade as a successful extraction — the
                // caller gets the exact codec/format context instead of a generic "no speech".
                throw CaptionEngineException.AudioExtraction(
                    "Audio decoding produced zero samples (mime=$mime, rate=$outRate Hz, channels=$outChannels) " +
                        "— the audio track exists but no PCM could be decoded from it"
                )
            }
        } catch (e: CaptionEngineException) {
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            throw CaptionEngineException.AudioExtraction("audio decode failed: ${e.message}", e)
        } finally {
            runCatching { codec?.stop(); codec?.release() }
            runCatching { ex.release() }
        }
    }.flowOn(Dispatchers.IO)

    private fun MediaMetadataRetriever.use(block: (MediaMetadataRetriever) -> Long): Long =
        try {
            block(this)
        } finally {
            runCatching { release() }
        }
}
