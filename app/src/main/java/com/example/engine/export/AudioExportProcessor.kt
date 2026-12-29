package com.example.engine.export

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.util.Log
import com.example.domain.model.Timeline
import com.example.domain.model.TrackType
import com.example.engine.audio.PitchSafeStretch
import com.example.engine.controller.PreviewMixPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

// `DecodedPcm` and `AudioTrackDescriptor` live in the pure `AudioMixMath.kt`
// so the mixer's arithmetic can be unit tested on a plain JVM (same package, so every caller and
// test that used them here is unaffected).

class AudioExportProcessor(
    private val muxer: MediaMuxer? = null,
    private val muxerLock: Any = Any(),
    private val isMuxerStarted: () -> Boolean = { true },
    private val onTrackReady: (Int) -> Unit = {}
) {
    companion object {
        private const val TAG = "AudioExportProcessor"
        private const val TIMEOUT_US = 10_000L
        /**
         * Wall-clock budget of ONE window decode of the chunked mixer. The decode loop used to have
         * no deadline at all: a decoder that never produced output and never signalled EOS (a
         * broken/unusual file, a codec that lost its input) looped forever inside
         * `mixTimelineAudio`, and the export panel sat at 5 % until the process was killed - the
         * defect the 2026-10-16 report describes. A window is a few seconds of audio, so a codec
         * that needs longer than this is not slow, it is stuck.
         */
        const val DEFAULT_DECODE_DEADLINE_MS = 30_000L
        /**
         * PCM grows by doubling from here (samples, not frames).
         */
        private const val INITIAL_PCM_SAMPLES = 1 shl 16
        /** Upper bound for the pre-sized window buffer (8M samples = 16 MB); growth handles more. */
        private const val MAX_PREALLOC_SAMPLES = 8 shl 20

        /** android.media.AudioFormat.ENCODING_PCM_16BIT - the only PCM layout a short buffer can hold. */
        const val PCM_ENCODING_16BIT = 2
        /** android.media.AudioFormat.ENCODING_PCM_FLOAT - 32-bit samples in [-1, 1]. */
        const val PCM_ENCODING_FLOAT = 4
    }

    private var context: Context? = null

    constructor(context: Context) : this(null, Any(), { true }, {}) {
        this.context = context
    }

    /**
     * Deleted: the pass-through audio path (`processAudioTrack`) was dead code with unfixable
     * semantics - it added one muxer track PER clip and re-zeroed every clip's PTS to 0 (N clips
     * all overlapping at t=0), and muxed arbitrary source codecs into an MP4 without re-encoding.
     * The chunked decode->mix->encode path ([mixTimelineAudio] + the AAC encoder in the pipeline)
     * is the only audio path this class exposes now.
     */

    var sampleRate: Int = 48000
    var channelCount: Int = 2 // Stereo
    var bitrate: Int = 192000

    private val pcmCache = mutableMapOf<AudioDecodeKey, DecodedPcm>()

    /**
     * One continuous Audio Effects render per track of the current export ([EffectChainStream]).
     *
     * Created on the track's first window and fed window by window in timeline order, so the chain
     * carries its filter/envelope/WSOLA state across window boundaries exactly like the whole-clip
     * bake did - while the memory and the work stay bounded by one window. This is what turns the
     * reported 4-5 % freeze into a normal export: the first 5 s chunk finishes after 5 s of DSP
     * instead of after the whole clip, the AAC encoder announces its format and the muxer starts.
     *
     * Thread-safety: only touched from the mix thread (`AH-AudioMix`), which is the only caller.
     */
    private val effectSessions = HashMap<Int, TrackEffectSession>()

    private class TrackEffectSession(
        val key: AudioDecodeKey,
        val plan: EffectChainStream.Plan,
        val stream: EffectChainStream.Session,
        /** Decode cursor (ms of the source file) the next contiguous read starts at. */
        var nextReadMs: Long,
        /** Rate the chain was configured for (the timeline's). */
        val sampleRate: Int,
        /** Channels the chain was configured for (the timeline's). */
        val channels: Int
    ) {
        /** Sequential window driver; see [EffectChainStream.WindowReader]. */
        val reader = EffectChainStream.WindowReader(stream, channels)

        /** Set when the decoder's real output format cannot feed this chain. */
        var wrongFormat = false

        /** Source frames (of the clip's in-point) the reader has been fed up to. */
        val fedThroughFrame: Int get() = reader.fedFrames

        fun readStartMsFor(fromFrame: Int, rate: Int, inPointMs: Long): Long =
            inPointMs + fromFrame.toLong() * 1000L / rate.coerceAtLeast(1)

        fun readEndMsFor(toFrame: Int, rate: Int, inPointMs: Long): Long =
            inPointMs + toFrame.toLong() * 1000L / rate.coerceAtLeast(1) + 1L
    }

    fun clearCache() {
        pcmCache.clear()
        effectSessions.clear()
    }

    private fun selectAudioTrack(extractor: MediaExtractor): Int {
        for (i in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(i)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
            if (mime.startsWith("audio/")) {
                return i
            }
        }
        return -1
    }

    fun hasActiveAudio(timeline: Timeline): Boolean {
        val hasClipSolo = timeline.audioClips.any { it.isSolo }
        val hasAudibleVideoClips = timeline.videoClips.any {
            it.isVideo && it.hasAudio && isExportableAudioUri(it.uri) &&
                PreviewMixPolicy.clipGain(it, timeline, TrackType.MAIN_VIDEO) > 0f
        }
        val hasAudibleOverlays = timeline.overlayClips.any {
            it.isVideo && it.hasAudio && isExportableAudioUri(it.uri) &&
                PreviewMixPolicy.clipGain(it, timeline, TrackType.OVERLAY) > 0f
        }
        val hasAudibleAudioClips = timeline.audioClips.any {
            isExportableAudioUri(it.uri) && PreviewMixPolicy.audioClipGain(it, timeline, hasClipSolo) > 0f
        }
        return hasAudibleVideoClips || hasAudibleOverlays || hasAudibleAudioClips
    }

    /**
     * Result of a chunk-streaming timeline mix.
     *
     * The chunks themselves are delivered through the streaming callback as they are mixed; this
     * record is the bookkeeping the pipeline needs after (or while) the stream ends.
     */
    data class AudioMixStream(
        /** Timeline frames mixed (sum of the delivered chunk lengths). */
        val framesMixed: Int,
        /** Chunks delivered so far / planned. */
        val chunksMixed: Int,
        val chunksTotal: Int,
        /** True when the mix stopped because the caller cancelled it (not an export failure). */
        val cancelled: Boolean,
        /** Per track: windows the decoder could not deliver at all (fatal for the export). */
        val decodeFailuresPerTrack: Map<Int, Int>,
        /** Per track: timeline frames past the end of a shorter source (mixed as silence). */
        val silentFramesPerTrack: Map<Int, Long>
    )

    /**
     * Mixes the timeline's audio and streams it out chunk by chunk while it is still being mixed.
     *
     * This is the export pipeline's audio path: the mix itself no longer materialises the whole
     * timeline as one PCM array before the first sample is encoded, and the AAC encoder - whose
     * output format gates the muxer - is fed after the FIRST chunk instead of after the ENTIRE
     * mix. That is what used to pin the export behind the audio for minutes: the muxer could not
     * start until the whole-timeline PCM existed, the video encoder throttled behind it, and the
     * panel froze at the pre-roll ring.
     *
     * [onChunkReady] is called with every completed chunk in timeline order. The engine retains
     * the delivered chunks in a replayable stream so a retry attempt can re-encode them without
     * re-running the mix - the same total memory the old whole-timeline buffer held, but
     * observable while the mix runs instead of only at the end.
     *
     * @param onChunkReady called with every completed chunk's interleaved 16-bit PCM
     *   (`frames * channels` samples, 48 kHz stereo by default), in timeline order. Chunks tile the
     *   timeline exactly once, so concatenating them reproduces the whole-buffer mix bit for bit.
     * @param onProgress `(0..1)` of the mix, reported once per chunk: the export panel advances
     *   during the mix, and the stall watchdog can see that the mix is still moving.
     * @param onWindowProcessed called with `(windowEndMs, totalDurationMs)` for every decoded window
     *   of every track and every step of a long whole-buffer bake - the "still working" heartbeat.
     * @param onDecodeHeartbeat liveness-only signal from inside the media decodes (called on every
     *   decoder loop iteration): a long window decode keeps the no-progress guards fed without
     *   claiming progress it cannot measure.
     * @param decodeDeadlineMs per-window decode deadline. 0 disables it (used by analysis callers).
     * @throws ExportPipelineException when a track the user added cannot be decoded at all - the
     *   export never silently replaces a track with silence. Gaps past the end of a shorter source
     *   are not failures; they are mixed as silence and reported.
     */
    suspend fun mixTimelineAudioStreaming(
        timeline: Timeline,
        totalDurationMs: Long,
        targetSampleRate: Int = 48000,
        targetChannelCount: Int = 2,
        isCancelled: () -> Boolean = { false },
        onProgress: (Float) -> Unit = {},
        onWindowProcessed: (Long, Long) -> Unit = { _, _ -> },
        onChunkReady: (ShortArray) -> Unit,
        onDecodeHeartbeat: () -> Unit = {},
        decodeDeadlineMs: Long = DEFAULT_DECODE_DEADLINE_MS
    ): AudioMixStream = withContext(Dispatchers.IO) {
        this@AudioExportProcessor.sampleRate = targetSampleRate
        this@AudioExportProcessor.channelCount = targetChannelCount
        val totalFramesL = ((totalDurationMs / 1000.0) * targetSampleRate).toLong()
        if (totalFramesL <= 0L) {
            return@withContext AudioMixStream(0, 0, 0, false, emptyMap(), emptyMap())
        }
        if (totalFramesL > Int.MAX_VALUE.toLong()) {
            throw ExportPipelineException(
                "The project is too long to mix (${totalDurationMs / 1000L}s of audio at " +
                    "${targetSampleRate}Hz). Trim or split the project before exporting.",
                retryable = false
            )
        }
        runTimelineMix(
            out = null,
            totalFrames = totalFramesL.toInt(),
            targetSampleRate = targetSampleRate,
            targetChannelCount = targetChannelCount,
            timeline = timeline,
            totalDurationMs = totalDurationMs,
            isCancelled = isCancelled,
            onProgress = onProgress,
            onWindowProcessed = onWindowProcessed,
            onChunkReady = onChunkReady,
            onDecodeHeartbeat = onDecodeHeartbeat,
            decodeDeadlineMs = decodeDeadlineMs
        )
    }

    /**
     * Mixes the timeline's audio into one interleaved 16-bit buffer.
     *
     * The whole-buffer form of [mixTimelineAudioStreaming]: the same shared mix core runs with an
     * output array, the chunks are written into it, and the result is returned at the end. Kept for
     * analysis callers and tests that want the complete PCM; the export pipeline itself consumes
     * the streaming form so the audio can be encoded while the mix is still running.
     *
     * @throws ExportPipelineException on a track that cannot be decoded, or a project too long to
     *   hold in memory.
     */
    suspend fun mixTimelineAudio(
        timeline: Timeline,
        totalDurationMs: Long,
        targetSampleRate: Int = 48000,
        targetChannelCount: Int = 2,
        isCancelled: () -> Boolean = { false },
        onProgress: (Float) -> Unit = {},
        onWindowProcessed: (Long, Long) -> Unit = { _, _ -> },
        decodeDeadlineMs: Long = DEFAULT_DECODE_DEADLINE_MS
    ): ShortArray = withContext(Dispatchers.IO) {
        this@AudioExportProcessor.sampleRate = targetSampleRate
        this@AudioExportProcessor.channelCount = targetChannelCount

        // Long math + a hard ceiling: `toInt()` silently overflowed past ~12.4h at 48 kHz, and the
        // `totalFrames * channels` ShortArray size overflowed Int past ~6.2h stereo (a
        // NegativeArraySizeException instead of a message). A project that large cannot be mixed
        // into memory anyway, so the export fails with a named reason instead of a crash.
        val totalFramesL = ((totalDurationMs / 1000.0) * targetSampleRate).toLong()
        if (totalFramesL <= 0L) return@withContext ShortArray(0)
        if (totalFramesL * targetChannelCount.coerceAtLeast(1) > (Int.MAX_VALUE - 8).toLong()) {
            throw ExportPipelineException(
                "The project is too long to mix in memory (${totalDurationMs / 1000L}s of audio at " +
                    "${targetSampleRate}Hz). Trim or split the project before exporting.",
                retryable = false
            )
        }
        val totalFrames = totalFramesL.toInt()
        val mixedPcm = ShortArray(totalFrames * targetChannelCount)
        val stream = runTimelineMix(
            out = mixedPcm,
            totalFrames = totalFrames,
            targetSampleRate = targetSampleRate,
            targetChannelCount = targetChannelCount,
            timeline = timeline,
            totalDurationMs = totalDurationMs,
            isCancelled = isCancelled,
            onProgress = onProgress,
            onWindowProcessed = onWindowProcessed,
            onChunkReady = null,
            onDecodeHeartbeat = {},
            decodeDeadlineMs = decodeDeadlineMs
        )
        if (stream.cancelled) return@withContext ShortArray(0)
        mixedPcm
    }

    /**
     * The one timeline-mix implementation. `out == null` streams chunks through [onChunkReady]
     * instead of materialising the whole timeline; `out != null` is the whole-buffer form the
     * analysis callers and tests use. Everything else - track collection, chunking, decode, error
     * mapping, diagnostics - is shared, so the two forms cannot drift.
     */
    private fun runTimelineMix(
        out: ShortArray?,
        totalFrames: Int,
        targetSampleRate: Int,
        targetChannelCount: Int,
        timeline: Timeline,
        totalDurationMs: Long,
        isCancelled: () -> Boolean,
        onProgress: (Float) -> Unit,
        onWindowProcessed: (Long, Long) -> Unit,
        onChunkReady: ((ShortArray) -> Unit)?,
        onDecodeHeartbeat: () -> Unit,
        decodeDeadlineMs: Long
    ): AudioMixStream {
        val startedMs = System.currentTimeMillis()
        val tracks = collectAudioTracks(timeline)
        if (tracks.isEmpty()) {
            // Nothing exportable to decode (no source passed `isExportableAudioUri`, or every lane is
            // muted): the mix is silence. The pipeline only streams when `hasActiveAudio` is true,
            // i.e. when a real source does exist; a timeline that reaches this branch has no audio to
            // write, and [ExportPipelineException] is deliberately *not* thrown for it (the old mixer
            // returned the same silent buffer).
            Log.w(TAG, "Timeline has no exportable audio source; the mix is silence.")
            return AudioMixStream(0, 0, 0, false, emptyMap(), emptyMap())
        }
        val chunkFrames = AudioMixPlan.chunkFrames(targetSampleRate)
        val chunks = AudioMixPlan.chunks(totalFrames, chunkFrames)

        // End of the successfully decoded material of each track, so a window that lands entirely
        // past a shorter source is "the source ended" (silence, and honest reporting) rather than a
        // decode failure that aborts the export.
        val decodedUntilMs = HashMap<Int, Long>()

        val result = try {
            TimelineAudioMixer.mix(
                out = out,
                totalFrames = totalFrames,
                channels = targetChannelCount,
                targetSampleRate = targetSampleRate,
                tracks = tracks,
                chunks = chunks,
                decodeWindow = { request ->
                    // Cancelling must never look like a decode failure: a cancelled window comes back as
                    // an empty window of the right shape (its frames are counted as silent, and the
                    // export is being torn down anyway).
                    val decoded = if (isCancelled()) {
                        null
                    } else {
                        decodeWindowFor(
                            tracks[request.trackIndex], request, isCancelled, decodeDeadlineMs,
                            decodedUntilMs, onWindowProcessed, totalDurationMs, onDecodeHeartbeat
                        )
                    }
                    if (decoded == null && isCancelled()) {
                        MixPcmWindow(
                            ShortArray(0), targetSampleRate, targetChannelCount,
                            request.startMs, request.originSample
                        )
                    } else {
                        decoded
                    }
                },
                gainAt = { trackIndex, relativeFrame, durationFrames, rate ->
                    exportMixLinearGain(tracks[trackIndex], relativeFrame, durationFrames, rate)
                },
                isCancelled = isCancelled,
                onChunkMixed = { done, total ->
                    if (total > 0) onProgress((done.toFloat() / total.toFloat()).coerceIn(0f, 1f))
                },
                onChunkReady = onChunkReady
            )
        } finally {
            clearCache()
        }

        // A cancel anywhere (including inside the final decode) is not a failure: report it the way
        // the pipeline expects and let the render loop's own cancel path take over.
        if (result.cancelled || isCancelled()) {
            return AudioMixStream(result.framesMixed, result.chunksMixed, chunks.size, true, emptyMap(), emptyMap())
        }

        // A window that could not be decoded is an export error, not silence: the previous
        // implementation failed the export when a track's audio could not be decoded, and a silent
        // hole in the middle of a track is exactly the "successful export that lost the user's
        // audio" this pipeline is not allowed to produce. (A window that simply lies past the end of
        // a shorter source is handled in decodeWindowFor as end-of-source silence, not as a failure.)
        if (result.decodeFailuresPerTrack.isNotEmpty()) {
            val detail = result.decodeFailuresPerTrack.entries.joinToString(", ") { (index, failures) ->
                val track = tracks.getOrNull(index)
                "'${track?.title ?: "track $index"}' (${failures} window(s))"
            }
            throw ExportPipelineException(
                "Could not decode the audio of $detail. Export stopped instead of writing silence.",
                retryable = false
            )
        }
        val partial = tracks.indices.filter { index -> result.silentFrames(index) > 0L }
        if (partial.isNotEmpty()) {
            val detail = partial.joinToString(", ") { index ->
                "'${tracks[index].title}' ${result.silentFrames(index)} frame(s)"
            }
            Log.w(TAG, "Audio mix: no decoded samples for $detail; those frames are mixed as silence (source shorter than the clip).")
        }
        ExportDiagnostics.stage(
            "audio-mix-chunked",
            System.currentTimeMillis() - startedMs,
            "tracks=${tracks.size} chunks=${result.chunksMixed}/${chunks.size} frames=${result.framesMixed} " +
                "chunkMs=${AudioMixPlan.DEFAULT_CHUNK_MS} deadlineMs=$decodeDeadlineMs streaming=${out == null}"
        )
        return AudioMixStream(
            result.framesMixed, result.chunksMixed, chunks.size, false,
            result.decodeFailuresPerTrack, result.silentFramesPerTrack
        )
    }

    /**
     * Decodes one window of one track for the mixer.
     *
     * Streaming tracks (forward, unity speed, no audio effects - see [AudioMixPlan.isStreamable])
     * are decoded window by window: that is what keeps the peak memory of the mix at "one window per
     * track" instead of "the whole timeline in floats and shorts plus every decoded track". Tracks
     * that carry processing are decoded once for their trim window with exactly the previous
     * pipeline (decode -> reverse -> DSP -> pitch-safe speed), because those steps are
     * whole-buffer operations and a chunked version would change the sound.
     *
     * A whole-window track is expensive in a way that is invisible to the caller: the decode and the
     * full-length Audio Effects bake happen **inside** this one call. [onWindowProcessed] is the
     * heartbeat that makes that stretch visible (the streaming pipeline delivers the earlier chunks
     * while later tracks bake, so the muxer no longer waits for the whole mix), and
     * [onDecodeHeartbeat] keeps the no-progress guards fed inside the media decode itself.
     */
    private fun decodeWindowFor(
        track: AudioTrackDescriptor,
        request: AudioMixWindowRequest,
        isCancelled: () -> Boolean,
        deadlineMs: Long,
        decodedUntilMs: HashMap<Int, Long>,
        onWindowProcessed: (Long, Long) -> Unit = { _, _ -> },
        totalDurationMs: Long = 0L,
        onDecodeHeartbeat: () -> Unit = {}
    ): MixPcmWindow? {
        if (request.fullWindow) {
            val trackEndMs = track.timelineStartMs + track.durationMs
            val totalMs = totalDurationMs.coerceAtLeast(trackEndMs).coerceAtLeast(1L)
            // A whole-window decode covers the clip's entire trim window in ONE MediaCodec session.
            // The default 30 s window deadline is right for a 5 s chunk but wrong for a three-minute
            // effect clip: healthy media on slow storage was failing as "Could not decode audio".
            // The decode now gets at least its own duration (capped at ten minutes), and the decode
            // heartbeat keeps the no-progress guards fed for anything slower.
            val wholeWindowDeadlineMs = maxOf(
                deadlineMs,
                minOf(track.durationMs.coerceAtLeast(1_000L), 10 * 60_000L)
            )
            val decoded = runCatching {
                // The effect bake of this clip is the longest single step of the mix. Its own
                // progress is forwarded as a heartbeat so the panel (and the stall watchdog) can
                // tell "baking a long clip" from "stuck".
                decodeTrackOrFail(track, wholeWindowDeadlineMs, isCancelled) { fraction ->
                    onWindowProcessed(
                        track.timelineStartMs + (track.durationMs * fraction.toDouble()).toLong(),
                        totalMs
                    )
                }
            }
                .onFailure { if (!isCancelled()) Log.e(TAG, "Audio decode failed for '${track.title}': ${it.message}", it) }
                .getOrNull()
            val window = if (decoded == null || decoded.samples.isEmpty()) {
                null
            } else {
                onWindowProcessed(trackEndMs, totalMs)
                MixPcmWindow(decoded.samples, decoded.sampleRate, decoded.channels, request.startMs, 0)
            }
            return window
        }
        // An Audio Effects preset used to force this whole track through decodeTrackOrFail (whole
        // clip, whole bake) inside the FIRST chunk of the mix - the 4-5 % freeze. It now streams:
        // decode the window the chunk needs (plus the chain's run-in and look-ahead) and push it
        // through the same chain. Nothing about the samples changes (EffectChainStreamParityTest).
        val plan = effectPlanFor(track)
        if (plan.canStream && plan.hasToolChain) {
            return decodeEffectWindow(
                track, request, plan, sampleRate, channelCount, isCancelled, deadlineMs,
                onProgress = { fraction -> onWindowProcessed(track.timelineStartMs +
                    (track.durationMs * fraction.toDouble()).toLong(), totalDurationMs.coerceAtLeast(1L)) },
                onDecodeHeartbeat = onDecodeHeartbeat
            )
        }
        val decoded = decodePcmFromMedia(
            track.uri, request.startMs, request.endMs, deadlineMs, isCancelled,
            onDecodeHeartbeat = onDecodeHeartbeat
        )
        if (decoded == null || decoded.samples.isEmpty()) {
            val lastCovered = decodedUntilMs[request.trackIndex]
            if (lastCovered != null && request.startMs >= lastCovered) {
                // The source ended before this window: the clip is longer than its audio. Silence,
                // not a failure - exactly what the whole-window mixer produced before.
                return MixPcmWindow(ShortArray(0), decoded?.sampleRate ?: 48000, decoded?.channels ?: 2, request.startMs, request.originSample)
            }
            Log.w(
                TAG,
                "Audio window decode failed for '${track.title}' at ${request.startMs}..${request.endMs}ms " +
                    "(window #${request.chunk.index})"
            )
            return null
        }
        val coveredEndMs = request.startMs + (decoded.samples.size / decoded.channels.coerceAtLeast(1)).toLong() * 1000L /
            decoded.sampleRate.coerceAtLeast(1)
        decodedUntilMs[request.trackIndex] = maxOf(decodedUntilMs[request.trackIndex] ?: 0L, coveredEndMs)
        // The mixer indexes the window as `sampleIndex(relativeFrame) - originSample`, so the origin
        // must describe *this* buffer's first sample. It is derived from the window the decoder
        // actually used (and from the sample rate it actually reported), not from the request: the
        // request's window start is rounded to a millisecond, which is up to one sample away from the
        // index the mixer planned, and reading the buffer with the planned index would shift every
        // sample of the chunk by that much.
        return MixPcmWindow(
            samples = decoded.samples,
            sampleRate = decoded.sampleRate,
            channels = decoded.channels,
            windowStartMs = request.startMs,
            originSample = AudioMixPlan.windowOriginSample(track, request.startMs, decoded.sampleRate)
        )
    }

    private fun collectAudioTracks(timeline: Timeline): List<AudioTrackDescriptor> {
        val list = mutableListOf<AudioTrackDescriptor>()
        val videoAudible = PreviewMixPolicy.isTrackAudible(timeline, TrackType.MAIN_VIDEO)
        val overlayAudible = PreviewMixPolicy.isTrackAudible(timeline, TrackType.OVERLAY)
        val audioAudible = PreviewMixPolicy.isTrackAudible(timeline, TrackType.AUDIO)

        if (videoAudible) {
            timeline.videoClips.filter {
                it.isVideo && it.hasAudio && isExportableAudioUri(it.uri) &&
                    PreviewMixPolicy.clipGain(it, timeline, TrackType.MAIN_VIDEO) > 0f
            }.forEach {
                list.add(AudioTrackDescriptor(
                    uri = it.uri,
                    title = it.name,
                    timelineStartMs = it.timelineStartMs,
                    durationMs = it.durationMs,
                    sourceStartMs = it.sourceStartMs,
                    sourceEndMs = it.sourceEndMs,
                    speed = it.speed,
                    volume = it.volume,
                    gainDb = 0f,
                    fadeInMs = 0L,
                    fadeOutMs = 0L,
                    isMuted = it.isMuted,
                    isReversed = it.isReversed,
                    keyframes = it.keyframes,
                    audioEffects = it.audioEffects,
                    // AUDIO EFFECTS tool: a video/overlay clip's audio is processed by the same
                    // chain the audio-track clips use (decodeTrackOrFail applies it from the state).
                    audioEffectTool = it.audioEffectTool
                ))
            }
        }
        if (overlayAudible) {
            timeline.overlayClips.filter {
                it.isVideo && it.hasAudio && isExportableAudioUri(it.uri) &&
                    PreviewMixPolicy.clipGain(it, timeline, TrackType.OVERLAY) > 0f
            }.forEach {
                list.add(AudioTrackDescriptor(
                    uri = it.uri,
                    title = it.name,
                    timelineStartMs = it.timelineStartMs,
                    durationMs = it.durationMs,
                    sourceStartMs = it.sourceStartMs,
                    sourceEndMs = it.sourceEndMs,
                    speed = it.speed,
                    volume = it.volume,
                    gainDb = 0f,
                    fadeInMs = 0L,
                    fadeOutMs = 0L,
                    isMuted = it.isMuted,
                    isReversed = it.isReversed,
                    keyframes = it.keyframes,
                    audioEffects = it.audioEffects,
                    // AUDIO EFFECTS tool: a video/overlay clip's audio is processed by the same
                    // chain the audio-track clips use (decodeTrackOrFail applies it from the state).
                    audioEffectTool = it.audioEffectTool
                ))
            }
        }
        if (audioAudible) {
            val hasClipSolo = timeline.audioClips.any { it.isSolo }
            val duckEnvelopes = com.example.engine.audio.AutoDucking.envelopesFor(timeline)
            timeline.audioClips.filter {
                PreviewMixPolicy.audioClipGain(it, timeline, hasClipSolo) > 0f && isExportableAudioUri(it.uri)
            }.forEach {
                list.add(AudioTrackDescriptor(
                    uri = it.uri,
                    title = it.title,
                    timelineStartMs = it.timelineStartMs,
                    durationMs = it.durationMs,
                    sourceStartMs = it.sourceStartMs,
                    sourceEndMs = it.sourceEndMs,
                    speed = it.speed,
                    volume = it.volume,
                    gainDb = it.gainDb,
                    fadeInMs = it.fadeInMs,
                    fadeOutMs = it.fadeOutMs,
                    isMuted = it.isMuted,
                    isReversed = it.isReversed,
                    keyframes = it.keyframes,
                    audioEffects = it.audioEffects,
                    audioEffectTool = it.audioEffectTool,
                    duckEnvelope = duckEnvelopes[it.trackIndex]?.takeIf { env ->
                        env.affects(it.timelineStartMs, it.timelineStartMs + it.durationMs)
                    }
                ))
            }
        }
        return list
    }

    /**
     * Source window this descriptor actually uses, in milliseconds.
     *
     * The mixer only ever reads [AudioTrackDescriptor.timelineStartMs] +
     * [AudioTrackDescriptor.durationMs] of timeline time, which at [AudioTrackDescriptor.speed]
     * maps to this much source material. Decoding the whole file used to mean a 10 minute song
     * trimmed to 10 seconds was fully decoded (and kept in memory) for nothing.
     */
    private fun sourceWindowFor(track: AudioTrackDescriptor): Pair<Long, Long> = audioSourceWindow(track)

    /**
     * The whole-buffer features of [track], as one value the mixer and this class agree on
     * ([EffectChainStream.Plan]). An Audio Effects preset is NOT one of them any more: the chain is a
     * stateful block processor and is streamed per window from [decodeEffectWindow].
     */
    private fun effectPlanFor(track: AudioTrackDescriptor): EffectChainStream.Plan =
        EffectChainStream.planFor(
            toolPreset = com.example.engine.audio.effects.AudioEffectsEngine.parametersFor(track.audioEffectTool),
            legacyWholeBufferDsp = track.audioEffects.hasActiveEffects(),
            reversed = track.isReversed,
            speed = track.speed
        )

    /**
     * Streaming replacement for the whole-clip Audio Effects bake.
     *
     * The mixer asks for `[request.startMs, request.endMs)` of the *chain output*. A persistent
     * [EffectChainStream.Session] per track holds the chain (biquads, envelopes, STFT overlap-add,
     * WSOLA read pointer) across windows, so the source is decoded **once, forward**, window by
     * window, and the result is bit-identical to the whole-clip bake (`EffectChainStreamParityTest`
     * compares all 40 presets sample by sample).
     *
     * The decode is contiguous and monotone inside a session: each call reads from the cursor the
     * previous one stopped at, and every decoded slice is trimmed to the source range it was asked
     * for. That is what makes the result exact - a seek back to a codec sync point would feed the
     * chain duplicate samples, which the old per-window implementation did.
     *
     * A window that cannot be decoded returns null and is counted as a decode failure by the mixer;
     * it is never a silent hole and never a re-seek.
     */
    private fun decodeEffectWindow(
        track: AudioTrackDescriptor,
        request: AudioMixWindowRequest,
        plan: EffectChainStream.Plan,
        sampleRate: Int,
        channels: Int,
        isCancelled: () -> Boolean,
        deadlineMs: Long,
        onProgress: (Float) -> Unit,
        onDecodeHeartbeat: () -> Unit
    ): MixPcmWindow? {
        if (plan.toolPreset == null) return null
        val ch = channels.coerceAtLeast(1)
        val rate = sampleRate.coerceAtLeast(1)
        // The mixer's own planned source origin (`sampleIndex`), not a millisecond round-trip: the
        // returned window is indexed as `sampleIndex(relFrame) - originSample`, so this is the only
        // value that cannot shift the chunk by a sample. Output frame `f` of the session is source
        // frame `f` of the clip's in-point, so `origin` is also the frame to start taking at.
        val origin = request.originSample.coerceAtLeast(0)
        val spanFrames = (((request.endMs - request.startMs).coerceAtLeast(1L)) * rate / 1000L).toInt()
        if (spanFrames <= 0) return null
        val inPointMs = track.sourceStartMs.coerceAtLeast(0L)
        val key = AudioDecodeKey.forTrack(track, audioSourceWindow(track))

        var current = effectSessions[request.trackIndex]
        if (current != null && (current.key != key || origin < current.stream.outputFramesTaken)) {
            // The chain is a sequential filter: it cannot serve a window that starts before what it
            // has already emitted. Rebuild it from the clip's in-point (the mixer loops forward, so
            // this only happens after a cancelled or restarted mix - and it is logged).
            Log.w(
                TAG,
                "Audio effect stream for '${track.title}' was asked for overlap (window ${request.startMs}ms, " +
                    "origin $origin, already emitted ${current.stream.outputFramesTaken}); restarting from the clip in-point"
            )
            effectSessions.remove(request.trackIndex)
            current = null
        }
        if (current == null) {
            current = TrackEffectSession(
                key = key,
                plan = plan,
                stream = EffectChainStream.Session(plan, rate, ch),
                nextReadMs = inPointMs,
                sampleRate = rate,
                channels = ch
            )
            effectSessions[request.trackIndex] = current
            Log.i(
                TAG,
                "Audio effect stream opened for '${track.title}' (latency=${current.stream.latencyFrames} frames, " +
                    "rate=$rate, ch=$ch, inPoint=${inPointMs}ms)"
            )
        }
        // The window bookkeeping (sequential take, look-ahead, short reads, end of source) lives in
        // EffectChainStream.WindowReader - pure Kotlin, executed by the JVM harness against a fake
        // decoder so the "bit-identical to the whole-clip bake" claim is measured, not asserted.
        val session = current
        val result = session.reader.window(origin, spanFrames) { fromFrame, wantFrames ->
            if (isCancelled()) return@window null
            val readStartMs = session.readStartMsFor(fromFrame, rate, inPointMs)
            val readEndMs = session.readEndMsFor(fromFrame + wantFrames, rate, inPointMs)
            val decoded = decodePcmFromMedia(
                track.uri, readStartMs, readEndMs, deadlineMs, isCancelled,
                onDecodeHeartbeat = onDecodeHeartbeat
            )
            onDecodeHeartbeat()
            val srcChannels = decoded?.channels?.coerceAtLeast(1) ?: 0
            val srcRate = decoded?.sampleRate?.coerceAtLeast(1) ?: 0
            if (decoded == null || decoded.samples.isEmpty() || srcChannels <= 0) {
                if (session.reader.fedFrames == 0) {
                    Log.w(TAG, "Audio effect stream for '${track.title}' could not decode its first window")
                } else {
                    Log.i(
                        TAG,
                        "Audio effect stream for '${track.title}': source ended at ${readStartMs}ms " +
                            "(fed ${session.reader.fedFrames} frames); flushing the chain"
                    )
                }
                return@window null
            }
            if (srcRate != rate || srcChannels != ch) {
                // The chain is configured for the timeline's rate/channels (the mixer resamples, as
                // it always did). A decoder whose real output differs must not be pushed into a chain
                // configured for another rate: mark the session for the whole-clip fallback.
                session.wrongFormat = true
                return@window null
            }
            // Advance the decode cursor by exactly what the caller will consume (the reader trims
            // the overshoot of a whole codec buffer), and never by zero.
            session.nextReadMs = maxOf(
                session.readStartMsFor(session.reader.fedFrames, rate, inPointMs) +
                    wantFrames.toLong() * 1000L / rate,
                session.nextReadMs + 1L
            )
            decoded.samples
        }
        if (session.wrongFormat) {
            Log.w(
                TAG,
                "Audio effect stream for '${track.title}' got a source rate/channel layout the timeline chain " +
                    "cannot be fed at (${rate}Hz x$ch); using the whole-clip bake for this track"
            )
            effectSessions.remove(request.trackIndex)
            val whole = decodeTrackOrFail(track, maxOf(deadlineMs, 10 * 60_000L), isCancelled, onProgress)
                ?: return null
            // P0 (16-agent audit): the whole-clip bake starts at the clip's IN-POINT, i.e. its
            // sample 0 IS source sample 0 - MixPcmWindow's contract is "originSample = the source
            // sample index of samples[0]". Passing the mixer's chunk `origin` here made every
            // chunk >= 2 read `buffer[srcIndex0 - origin]`, i.e. source content displaced by up
            // to ~5 s with the clip tail never written (first chunk correct, rest shifted).
            // originSample = 0 restores the contract; the bake itself is cached by pcmCache.
            return MixPcmWindow(
                samples = whole.samples,
                sampleRate = whole.sampleRate,
                channels = whole.channels,
                windowStartMs = request.startMs,
                originSample = 0
            )
        }
        if (result == null) {
            // A window that could not be produced is a real failure for this track, not a slow one:
            // drop the session so a retry starts from the clip's in-point instead of continuing a
            // chain whose input jumped.
            effectSessions.remove(request.trackIndex)
            return null
        }
        onProgress(
            (session.reader.fedFrames.toFloat() / (origin + spanFrames).coerceAtLeast(1).toFloat())
                .coerceIn(0f, 1f)
        )
        return MixPcmWindow(
            samples = result,
            sampleRate = rate,
            channels = ch,
            windowStartMs = request.startMs,
            originSample = origin
        )
    }

    private fun decodeTrackOrFail(
        track: AudioTrackDescriptor,
        deadlineMs: Long,
        isCancelled: () -> Boolean,
        onBakeProgress: (Float) -> Unit = {}
    ): DecodedPcm {
        val fx = track.audioEffects
        val window = sourceWindowFor(track)
        val (windowStartMs, windowEndMs) = window
        val cacheKey = AudioDecodeKey.forTrack(track, window)
        pcmCache[cacheKey]?.let { return it }

        if (isPlaceholderCatalogUri(track.uri) || track.uri.isBlank()) {
            Log.w(TAG, "Skipping placeholder audio '${track.title}' (${track.uri}); no real media to decode.")
            val empty = DecodedPcm(ShortArray(0), sampleRate, 2)
            pcmCache[cacheKey] = empty
            return empty
        }
        if (context == null) {
            throw ExportPipelineException(
                "Audio '${track.title}' cannot be decoded without a context.",
                retryable = false
            )
        }
        var decoded = decodePcmFromMedia(track.uri, windowStartMs, windowEndMs, deadlineMs, isCancelled)
            ?: throw ExportPipelineException(
                "Could not decode audio from '${track.title}' (${track.uri}). Export stopped instead of writing silence.",
                retryable = false
            )

        // Apply audio reversal if enabled. The whole-buffer flip used to run with no callback and
        // no cancellation - after the fraction reset the panel froze on it for the whole pass and
        // cancelling an export could not stop it. It now reports its progress through the same
        // bake heartbeat and stops within one frame block of a cancellation.
        if (track.isReversed && decoded.samples.isNotEmpty()) {
            val channels = decoded.channels.coerceAtLeast(1)
            val frames = decoded.samples.size / channels
            val revSamples = ShortArray(decoded.samples.size)
            var lastBeatFrame = 0
            for (f in 0 until frames) {
                if (isCancelled()) {
                    throw java.util.concurrent.CancellationException("Audio reversal cancelled for '${track.title}'")
                }
                val srcF = frames - 1 - f
                for (ch in 0 until channels) {
                    revSamples[f * channels + ch] = decoded.samples[srcF * channels + ch]
                }
                if (f - lastBeatFrame >= 65536) {
                    lastBeatFrame = f
                    onBakeProgress(f.toFloat() / frames.coerceAtLeast(1))
                }
            }
            decoded = decoded.copy(samples = revSamples)
        }

        // Apply real DSP Audio Effects (Noise Gate, Equalizer, Voice Effects, Pitch Shift, Volume Normalization,
        // ENHANCE VOICE loudness boost)
        if (fx.voiceEffect != com.example.domain.model.VoiceEffect.NONE ||
            fx.pitchShiftSemitones != 0f ||
            fx.noiseReductionDb > 0f ||
            fx.lowGainDb != 0f ||
            fx.midGainDb != 0f ||
            fx.highGainDb != 0f ||
            fx.normalizeVolume ||
            fx.enhanceGainDb > 0f
        ) {
            // Same contract as the Audio Effects tool chain below: per-stage progress through the
            // bake heartbeat, cancellation honored between stages, so a long DSP pass is visible
            // and cancellable instead of a silent freeze.
            val processed = com.example.engine.audio.AdvancedAudioProcessor.processPcmBuffer(
                pcm = decoded.samples,
                sampleRate = decoded.sampleRate,
                channels = decoded.channels,
                effects = fx,
                onStageProgress = { stageIndex, stageCount ->
                    if (stageCount > 0) onBakeProgress(stageIndex.toFloat() / stageCount.coerceAtLeast(1))
                },
                isCancelled = isCancelled
            )
            decoded = decoded.copy(samples = processed)
        }

        // Audio Effects tool (its own field, its own chain): the same AudioEffectChain the live
        // preview runs in the audio sink, applied to the same samples with the same parameters.
        // Runs BEFORE the speed stage so the clip keeps its source duration, exactly like preview.
        val toolParams = com.example.engine.audio.effects.AudioEffectsEngine.parametersFor(track.audioEffectTool)
        if (decoded.samples.isNotEmpty() && toolParams != null &&
            toolParams != com.ahstudio.audio.master.effects.AudioEffectParameters.NEUTRAL
        ) {
            // Reporting the bake's own progress matters: a two-minute clip through a pitch/formant
            // preset is seconds of DSP on a phone; without a heartbeat it is indistinguishable
            // from a hang.
            decoded = decoded.copy(samples = com.ahstudio.audio.master.effects.AudioEffectChainRunner.renderShorts(
                parameters = toolParams,
                pcm = decoded.samples,
                channels = decoded.channels,
                sampleRate = decoded.sampleRate,
                onProgress = onBakeProgress,
                isCancelled = isCancelled
            ))
        }

        // Speed changes duration but not pitch, like the Media3 preview (pitch fixed at 1.0).
        // The mixer then reads this buffer 1:1 on the timeline. WSOLA used to be the single
        // longest silent, uncancellable stretch of the whole mix; it now reports per hop and
        // stops within one hop of a cancellation.
        val trackSpeed = track.speed.coerceIn(0.25f, 4.0f)
        if (!PitchSafeStretch.isUnity(trackSpeed) && decoded.samples.isNotEmpty()) {
            if (isCancelled()) {
                throw java.util.concurrent.CancellationException("Audio speed stretch cancelled for '${track.title}'")
            }
            decoded = decoded.copy(
                samples = PitchSafeStretch.applySpeed(
                    decoded.samples, decoded.channels, decoded.sampleRate, trackSpeed,
                    isCancelled = isCancelled,
                    onProgress = { fraction -> onBakeProgress(fraction) }
                )
            )
        }

        pcmCache[cacheKey] = decoded
        return decoded
    }

    /**
     * Decodes the audio of [uriString] to 16 bit PCM, covering only the source window
     * [windowStartMs]..[windowEndMs].
     *
     * The returned buffer's index 0 is the first sample of the window, which is what makes the
     * clip in-point (trim) audible-correct in the mix and keeps a 10 minute song trimmed to 10
     * seconds from being decoded in full. The old implementation also accumulated the PCM in a
     * `MutableList<Byte>` (one boxed element per byte) — the single biggest CPU/GC cost of the
     * whole export for projects with audio.
     */
    /** Decodes [startMs, endMs) of a media file's audio for analysis (beats, speech); null when it has no decodable audio. */
    fun decodeForAnalysis(uriString: String, startMs: Long, endMs: Long): DecodedPcm? =
        decodePcmFromMedia(uriString, startMs, endMs, AudioExportProcessor.DEFAULT_DECODE_DEADLINE_MS, { false })

    /**
     * @param deadlineMs wall-clock budget of this decode (0 = unbounded). A decode that overruns it
     *   gives up and returns null with the counter state in the log, instead of looping forever.
     *   The clock starts BEFORE `setDataSource`/codec open: those vendor calls have blocked for
     *   minutes on wedged storage or codecs, and they used to sit outside every deadline.
     * @param isCancelled checked on every loop iteration, so cancelling an export does not wait for
     *   the remaining minutes of audio to be decoded.
     * @param onDecodeHeartbeat liveness signal called on every decoder loop iteration - a long but
     *   healthy decode keeps the export's no-progress guards fed without claiming progress.
     */
    private fun decodePcmFromMedia(
        uriString: String,
        windowStartMs: Long = 0L,
        windowEndMs: Long = Long.MAX_VALUE,
        deadlineMs: Long = DEFAULT_DECODE_DEADLINE_MS,
        isCancelled: () -> Boolean = { false },
        onDecodeHeartbeat: () -> Unit = {}
    ): DecodedPcm? {
        val ctx = context ?: return null
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        // The deadline covers the WHOLE decode - including `setDataSource` and the codec open,
        // which run before the sample loop and used to be invisible to every bound.
        val deadlineAt = if (deadlineMs > 0L) android.os.SystemClock.elapsedRealtime() + deadlineMs else 0L
        fun deadlineExceeded(): Boolean = deadlineAt > 0L && android.os.SystemClock.elapsedRealtime() > deadlineAt
        try {
            val uri = Uri.parse(uriString)
            if (uri.scheme == "content" || uri.scheme == "file") {
                extractor.setDataSource(ctx, uri, null)
            } else {
                val f = File(uriString)
                if (f.exists()) extractor.setDataSource(f.absolutePath) else extractor.setDataSource(uriString)
            }
            if (deadlineExceeded()) {
                Log.e(TAG, "Audio decode deadline (${deadlineMs}ms) exceeded for $uriString while opening the data source; treating this window as undecodable.")
                return null
            }

            val audioTrack = selectAudioTrack(extractor)
            if (audioTrack == -1) return null

            extractor.selectTrack(audioTrack)
            val format = extractor.getTrackFormat(audioTrack)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            // The container's rate/channels are only the FIRST estimate: several containers (HE-AAC/SBR
            // is the classic case) advertise the core rate while the decoder outputs the doubled rate.
            // The authoritative values are the DECODER's output format - read right after start() and
            // updated on INFO_OUTPUT_FORMAT_CHANGED below - so the mixer indexes, the window maths and
            // the resampler all work on the stream the decoder actually produces.
            val containerSampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else 48000
            val containerChannels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            } else 2

            decoder = MediaCodec.createDecoderByType(mime)
            decoder.configure(format, null, null, 0)
            decoder.start()
            if (deadlineExceeded()) {
                Log.e(TAG, "Audio decode deadline (${deadlineMs}ms) exceeded for $uriString while opening the codec; treating this window as undecodable.")
                return null
            }

            // How the PCM bytes must be READ is decided by the decoder's output format, never by the
            // container. A codec that outputs 32-bit float (the default of several devices for
            // audio/raw, and increasingly common for compressed sources) used to be read with
            // `asShortBuffer` - every float bit pattern reinterpreted as a 16-bit sample - which is
            // exactly the "exported audio is strange, distorted, unintelligible noise" defect. The
            // preview (Media3) handles float correctly, so only the export sounded broken.
            var pcmEncoding = outputFormatPcmEncoding(decoder.outputFormat)
            var srcSampleRate = outputFormatSampleRate(decoder.outputFormat, containerSampleRate)
            var srcChannels = outputFormatChannels(decoder.outputFormat, containerChannels)
            if (pcmEncoding != PCM_ENCODING_16BIT && pcmEncoding != PCM_ENCODING_FLOAT) {
                Log.e(
                    TAG,
                    "Audio decoder reports unsupported PCM encoding $pcmEncoding for $uriString " +
                        "(only 16-bit and float are supported); treating this window as undecodable"
                )
                return null
            }

            val windowStartUs = (windowStartMs.coerceAtLeast(0L)) * 1000L
            val windowEndUs = if (windowEndMs == Long.MAX_VALUE) Long.MAX_VALUE else windowEndMs.coerceAtLeast(windowStartMs) * 1000L
            if (windowStartUs > 0L) {
                // Skip straight to the window. A failed seek only costs speed, never audio: the
                // per-buffer skip below drops everything that lands before the window start.
                try {
                    extractor.seekTo(windowStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    decoder.flush()
                } catch (seekError: Exception) {
                    Log.w(TAG, "Audio seek to ${windowStartMs}ms failed, decoding from the start: ${seekError.message}")
                }
            }

            var shorts = ShortArray(
                if (windowEndUs == Long.MAX_VALUE) INITIAL_PCM_SAMPLES
                else (((windowEndUs - windowStartUs) * srcSampleRate / 1_000_000L) * srcChannels)
                    .coerceIn(INITIAL_PCM_SAMPLES.toLong(), MAX_PREALLOC_SAMPLES.toLong()).toInt()
            )
            // Bytes per PCM sample of the DECODER OUTPUT (2 = int16, 4 = float32). Every frame-count
            // and skip computation below must use this, or a float stream would be counted at twice
            // its real frame count and cut at half its real duration.
            fun bytesPerSample(): Int = if (pcmEncoding == PCM_ENCODING_FLOAT) 4 else 2
            var sampleCount = 0
            var reachedWindowEnd = false
            val bufferInfo = MediaCodec.BufferInfo()
            // EOS is tracked on BOTH sides: the old loop set isEos the moment input EOS was queued
            // and then ran exactly ONE drain pass - a decoder that had not flushed its internal
            // pipeline within that ~10ms window (hardware decoders, MP3, codec delay) lost the tail
            // of the stream (the last 20-100ms of every track's final window). The loop now runs
            // until the decoder's own EOS arrives on an OUTPUT buffer (or the window end,
            // cancellation or the decode deadline ends it).
            var inputEosQueued = false
            var outputEosSeen = false
            var timedOut = false
            var cancelledEarly = false

            fun append(buffer: ByteBuffer, info: MediaCodec.BufferInfo, framesInBuffer: Int, skipFrames: Int) {
                val usableFrames = framesInBuffer - skipFrames
                if (usableFrames <= 0) return
                val needed = sampleCount + usableFrames * srcChannels
                if (needed > shorts.size) {
                    var newSize = shorts.size
                    while (newSize < needed) newSize = newSize shl 1
                    shorts = shorts.copyOf(newSize)
                }
                if (pcmEncoding == PCM_ENCODING_FLOAT) {
                    // 32-bit float [-1,1] -> int16, saturating (never wrapping an over-range sample
                    // into a sign-flipped one) and never confusing the two sample formats.
                    buffer.position(info.offset + skipFrames * srcChannels * 4)
                    buffer.limit(info.offset + info.size)
                    val floats = buffer.order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                    var f = 0
                    var s = sampleCount
                    for (frame in 0 until usableFrames) {
                        for (ch in 0 until srcChannels) {
                            shorts[s++] = AudioMixMath.floatSampleToShort(floats.get(f++))
                        }
                    }
                    sampleCount = s
                } else {
                    buffer.position(info.offset + skipFrames * srcChannels * 2)
                    buffer.limit(info.offset + info.size)
                    buffer.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts, sampleCount, usableFrames * srcChannels)
                    sampleCount += usableFrames * srcChannels
                }
            }

            while (!outputEosSeen && !reachedWindowEnd) {
                onDecodeHeartbeat()
                if (isCancelled()) {
                    cancelledEarly = true
                    break
                }
                if (deadlineAt > 0L && android.os.SystemClock.elapsedRealtime() > deadlineAt) {
                    timedOut = true
                    break
                }
                if (!inputEosQueued) {
                    val inIndex = decoder.dequeueInputBuffer(TIMEOUT_US)
                    if (inIndex >= 0) {
                        val inputBuf = decoder.getInputBuffer(inIndex) ?: continue
                        val sampleSize = extractor.readSampleData(inputBuf, 0)
                        if (sampleSize < 0) {
                            decoder.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEosQueued = true
                        } else {
                            decoder.queueInputBuffer(inIndex, 0, sampleSize, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                var outIndex = decoder.dequeueOutputBuffer(bufferInfo, TIMEOUT_US)
                while (outIndex >= 0 || outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        // The authoritative PCM description arrives here (c2 codecs emit it before the
                        // first buffer; the old loop silently SKIPPED it and kept the container's
                        // guess). Rate/channels/encoding are only adopted BEFORE the first sample is
                        // appended: a mid-stream change would re-index the accumulated buffer.
                        val newFormat = decoder.outputFormat
                        val newEncoding = outputFormatPcmEncoding(newFormat)
                        val newRate = outputFormatSampleRate(newFormat, srcSampleRate)
                        val newChannels = outputFormatChannels(newFormat, srcChannels)
                        if (sampleCount == 0) {
                            if (newEncoding != PCM_ENCODING_16BIT && newEncoding != PCM_ENCODING_FLOAT) {
                                Log.e(
                                    TAG,
                                    "Audio decoder switched to unsupported PCM encoding $newEncoding for $uriString; " +
                                        "treating this window as undecodable"
                                )
                                return null
                            }
                            pcmEncoding = newEncoding
                            srcSampleRate = newRate
                            srcChannels = newChannels
                        } else if (newRate != srcSampleRate || newChannels != srcChannels || newEncoding != pcmEncoding) {
                            Log.w(
                                TAG,
                                "Audio output format changed mid-decode ($pcmEncoding/$srcSampleRate/$srcChannels -> " +
                                    "$newEncoding/$newRate/$newChannels); keeping the first format for this window"
                            )
                        }
                        outIndex = decoder.dequeueOutputBuffer(bufferInfo, 0)
                        continue
                    }
                    val outBuf = decoder.getOutputBuffer(outIndex)
                    if (outBuf != null && bufferInfo.size >= srcChannels * bytesPerSample()) {
                        val ptsUs = bufferInfo.presentationTimeUs
                        val framesInBuffer = bufferInfo.size / (srcChannels * bytesPerSample())
                        val bufferEndUs = ptsUs + framesInBuffer * 1_000_000L / srcSampleRate
                        if (bufferEndUs > windowStartUs) {
                            // Drop the samples a seek landed before the window start.
                            val skipFrames = if (ptsUs >= windowStartUs) 0 else
                                (((windowStartUs - ptsUs) * srcSampleRate) / 1_000_000L).toInt().coerceIn(0, framesInBuffer)
                            append(outBuf, bufferInfo, framesInBuffer, skipFrames)
                        }
                        if (windowEndUs != Long.MAX_VALUE && bufferEndUs >= windowEndUs) {
                            reachedWindowEnd = true
                        }
                    }
                    decoder.releaseOutputBuffer(outIndex, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputEosSeen = true
                        break
                    }
                    if (reachedWindowEnd) break
                    outIndex = decoder.dequeueOutputBuffer(bufferInfo, 0)
                }
            }

            if (timedOut) {
                Log.e(
                    TAG,
                    "Audio decode deadline (${deadlineMs}ms) exceeded for $uriString " +
                        "[${windowStartMs}ms, ${windowEndMs}ms): decoded $sampleCount samples at ${srcSampleRate}Hz; " +
                        "the decoder produced no end of stream. Treating this window as undecodable."
                )
                return null
            }
            if (cancelledEarly) {
                Log.i(TAG, "Audio decode cancelled for $uriString [${windowStartMs}ms, ${windowEndMs}ms) after $sampleCount samples")
                return null
            }
            if (sampleCount == 0) return null
            Log.d(
                TAG,
                "Decoded ${sampleCount / srcChannels.coerceAtLeast(1)} frames from $uriString " +
                    "[${windowStartMs}ms, ${windowEndMs}ms) at $srcSampleRate Hz x $srcChannels ch, " +
                    "PCM encoding ${if (pcmEncoding == PCM_ENCODING_FLOAT) "float" else "int16"}"
            )
            return DecodedPcm(if (sampleCount == shorts.size) shorts else shorts.copyOf(sampleCount), srcSampleRate, srcChannels)
        } catch (e: Exception) {
            Log.e(TAG, "Failed decoding PCM from $uriString: ${e.message}")
            return null
        } finally {
            try { decoder?.stop() } catch (ignored: Exception) {}
            try { decoder?.release() } catch (ignored: Exception) {}
            try { extractor.release() } catch (ignored: Exception) {}
        }
    }

    /** PCM encodings the export decoder accepts (android.media.AudioFormat values). */
    private fun outputFormatPcmEncoding(f: MediaFormat): Int =
        if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) f.getInteger(MediaFormat.KEY_PCM_ENCODING)
        else PCM_ENCODING_16BIT

    private fun outputFormatSampleRate(f: MediaFormat, fallback: Int): Int =
        if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) f.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(1) else fallback

    private fun outputFormatChannels(f: MediaFormat, fallback: Int): Int =
        if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) f.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1) else fallback
}

// The audio-mix maths that used to live here - `softClipSample`, `isPlaceholderCatalogUri`,
// `isExportableAudioUri`, `audioSourceWindow`, `exportMixLinearGain` and `PcmByteSink` - moved to
// the pure `AudioMixMath.kt` (same package) so the values that decide what the exported audio
// sounds like are unit-testable on a plain JVM. `softClipSample` is now `AudioMixMath.softClip`.
