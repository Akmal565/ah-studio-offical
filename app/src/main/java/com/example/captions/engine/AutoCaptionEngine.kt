package com.ahstudio.captions.engine

import com.ahstudio.captions.audio.AudioChunk
import com.ahstudio.captions.audio.AudioLevelAccumulator
import com.ahstudio.captions.audio.AudioPreprocessor
import com.ahstudio.captions.audio.AudioQualityReport
import com.ahstudio.captions.audio.EnergyVad
import com.ahstudio.captions.audio.SilenceAnalyzer
import com.ahstudio.captions.audio.SpeechRegion
import com.ahstudio.captions.core.errors.CaptionEngineException
import com.ahstudio.captions.core.model.CaptionClip
import com.ahstudio.captions.core.model.CaptionMetadata
import com.ahstudio.captions.core.model.CaptionProject
import com.ahstudio.captions.core.model.CaptionTrack
import com.ahstudio.captions.core.model.ClipSource
import com.ahstudio.captions.core.model.TrackKind
import com.ahstudio.captions.core.time.TimelineUs
import com.ahstudio.captions.recognition.PcmSpeechRecognitionEngine
import com.ahstudio.captions.recognition.ProviderAvailability
import com.ahstudio.captions.recognition.RecognitionOptions
import com.ahstudio.captions.recognition.RecognizedUtterance
import com.ahstudio.captions.recognition.SpeechRecognitionProviderRegistry
import com.ahstudio.captions.recognition.SpeechRecognitionResult
import com.ahstudio.captions.recognition.SpeechSource
import com.ahstudio.captions.segmentation.CaptionSegmentationEngine
import com.ahstudio.captions.segmentation.SegmentationOptions
import com.ahstudio.captions.speaker.MfccDiarizationEngine
import com.ahstudio.captions.speaker.SingleSpeakerDiarizationEngine
import com.ahstudio.captions.speaker.SpeakerDiarizationEngine
import com.ahstudio.captions.timing.CaptionTimingEngine
import com.ahstudio.captions.transcript.TranscriptEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min

sealed class CaptionGenerationState {
    data object Idle : CaptionGenerationState()
    data class ExtractingAudio(val progress: Float) : CaptionGenerationState()
    data class Transcribing(val progress: Float, val providerId: String, val stage: String = "") : CaptionGenerationState()
    data class Diarizing(val progress: Float) : CaptionGenerationState()
    /** [progress] carries the unified journey fraction so UI layers can pass it through 1:1. */
    data class Segmenting(val clipCount: Int, val progress: Float = CaptionProgressRail.SEGMENT_END - 0.02f) : CaptionGenerationState()
    data class Completed(val project: CaptionProject, val warnings: List<String>) : CaptionGenerationState()
    data class Failed(val error: Throwable) : CaptionGenerationState()
}

data class AutoCaptionOptions(
    val languageTag: String = "auto",
    val preferredProviderId: String? = null,
    val styleId: String = "style.default",
    val segOptions: SegmentationOptions = SegmentationOptions(),
    val detectSpeakers: Boolean = false,
    val translateToEnglish: Boolean = false,
    val startUs: Long = 0L,
    val endUs: Long = Long.MAX_VALUE,
)

class AutoCaptionEngine(
    private val registry: SpeechRecognitionProviderRegistry,
    private val extractor: com.ahstudio.captions.audio.AudioExtractor,
    private val diarizer: SpeakerDiarizationEngine,
    private val cache: com.ahstudio.captions.cache.RecognitionCache? = null,
    private val railFactory: () -> CaptionProgressRail = { CaptionProgressRail() },
) {

    /**
 * Why a run produced (or failed to produce) captions — surfaced in UI error messages.
 * `decodedSamples` counts 16 kHz mono samples that actually reached the recognition engine,
 * so `decodedSamples == 0` always means the audio never arrived (extraction/decode failure).
 */
data class RunDiagnostics(
    val providerId: String,
    val decodedSamples: Long,
    val speechRegionCount: Int,
    val utteranceCount: Int,
    val usedFullWindowFallback: Boolean,
    /** Duration of the actually decoded PCM at 16 kHz. */
    val decodedDurationUs: Long = 0L,
    val sampleRateHz: Int = 16_000,
    /** Peak absolute sample of the decoded PCM (raw, pre-normalization). */
    val peak: Float = 0f,
    /** RMS of the decoded PCM (raw, pre-normalization). */
    val rms: Float = 0f,
    /** True when PCM decoded but its peak never left digital silence (~-60 dBFS). */
    val isSilent: Boolean = false,
    /** Container audio codec reported by the extractor probe, e.g. `audio/mp4a-latm`. */
    val sourceMimeType: String? = null,
    /** Speech slices that needed the sampling recovery re-decode to break a repetition loop. */
    val loopRetriedWindows: Int = 0,
)

    private val _lastRunDiagnostics = MutableStateFlow<RunDiagnostics?>(null)
    val lastRunDiagnostics: StateFlow<RunDiagnostics?> get() = _lastRunDiagnostics
    /**
     * Runs one caption journey behind a single monotonic [CaptionProgressRail]. The rail is the
     * ONLY thing UI layers should render: it receives the real pipeline events below and turns
     * them into a smooth, ordered 0→1 climb (no phase teleports, no multi-minute dead stalls).
     * A ticker coroutine forwards the rail's smoothed value even when the native inference thread
     * is silent for minutes, bounded by each phase's real ceiling.
     */
    suspend fun generate(
        mediaUri: android.net.Uri,
        options: AutoCaptionOptions,
        onState: (CaptionGenerationState) -> Unit,
    ): CaptionProject {
        val rail = railFactory()
        val phaseFactory = AtomicReference<((Float, String) -> CaptionGenerationState)?>()
        val railActive = AtomicBoolean(true)
        // CP-10: the sink re-checks BOTH the active flag and the rail's terminal latch at
        // DISPATCH time — an emission already captured into the rail's pending list just before
        // the run ended is dropped here, so it can never reach the UI after the terminal state.
        val railSink: (Float, String) -> Unit = { fraction, stage ->
            if (railActive.get() && !rail.isRunEnded()) {
                phaseFactory.get()?.let { rebuild -> onState(rebuild(fraction, stage)) }
            }
        }
        // The ticker is intentionally DETACHED from the caller's coroutine: generate() must finish
        // synchronously when the pipeline itself never suspends (the unit-test harness contract),
        // and a coroutineScope child would keep it waiting for the poll loop. The active flag plus
        // cancel() stop the loop right after the run ends, so no stale emission can escape.
        val tickerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        tickerScope.launch {
            while (railActive.get()) {
                rail.poll(railSink)
                delay(RAIL_POLL_INTERVAL_MS)
            }
        }
        try {
            return runGeneration(mediaUri, options, onState, rail, phaseFactory)
        } catch (ce: kotlinx.coroutines.CancellationException) {
            // User-initiated cancellation is not a failure: no Failed state, the caller maps
            // CancellationException to its own cancelled indicator state.
            throw ce
        } catch (t: Throwable) {
            // CP-14: Failed is a real terminal state, not dead code. Surface it through the same
            // onState channel the UI already consumes, THEN rethrow so the caller's error path
            // (Result.failure / indicator FAILED phase) still happens — the exception is never
            // suppressed.
            rail.markRunEnded()
            onState(CaptionGenerationState.Failed(t))
            throw t
        } finally {
            railActive.set(false)
            tickerScope.cancel()
        }
    }

    private suspend fun runGeneration(
        mediaUri: android.net.Uri,
        options: AutoCaptionOptions,
        onState: (CaptionGenerationState) -> Unit,
        rail: CaptionProgressRail,
        phaseFactory: AtomicReference<((Float, String) -> CaptionGenerationState)?>,
    ): CaptionProject {
        phaseFactory.set { fraction, _ -> CaptionGenerationState.ExtractingAudio(fraction) }
        rail.emitReal(0f, "Extracting clip audio…", CaptionProgressRail.EXTRACTION_END) { f, s ->
            onState(CaptionGenerationState.ExtractingAudio(f))
        }

        // Provider selection + live availability check come FIRST so unavailable engines fail fast.
        val engine = registry.select(options.preferredProviderId, options.languageTag)
        val availabilityNow = engine.refreshAvailability()
        if (availabilityNow is ProviderAvailability.Unavailable) {
            throw com.ahstudio.captions.core.errors.CaptionEngineException.RecognitionUnavailable(
                availabilityNow.reason
            )
        }
        if (availabilityNow is ProviderAvailability.Failed) {
            throw com.ahstudio.captions.core.errors.CaptionEngineException.RecognitionUnavailable(
                availabilityNow.message
            )
        }

        if (options.translateToEnglish && !engine.supportsEnglishTranslation) {
            throw CaptionEngineException.RecognitionUnavailable(
                "${engine.id} does not support speech translation to English. Use the offline Whisper model or select Same as Spoken."
            )
        }

        val info = extractor.probe(mediaUri)
        if (!info.hasAudioTrack) {
            throw com.ahstudio.captions.core.errors.CaptionEngineException.AudioExtraction(
                "no audio track found in media"
            )
        }

        val safeStartUs = options.startUs.coerceAtLeast(0L)
        val effectiveEndUs = if (info.durationUs > 0L && options.endUs < Long.MAX_VALUE) {
            min(options.endUs, info.durationUs)
        } else {
            options.endUs
        }
        val requestedWindowUs = when {
            effectiveEndUs < Long.MAX_VALUE -> (effectiveEndUs - safeStartUs).coerceAtLeast(0L)
            info.durationUs > safeStartUs -> info.durationUs - safeStartUs
            else -> info.durationUs.coerceAtLeast(0L)
        }
        // A stale/degenerate trim window (sourceEnd <= sourceStart, zero-duration import metadata)
        // used to decode a few milliseconds that always transcribed to "0.0s decoded / 0 words".
        // When the clip itself is longer, decode the FULL media window instead — the planner passes
        // Long.MAX_VALUE for the same reason, this is the engine-side second line of defence.
        val windowIsDegenerate = requestedWindowUs in 1 until MIN_AUDIO_WINDOW_US &&
            (info.durationUs <= 0L || info.durationUs > safeStartUs + MIN_AUDIO_WINDOW_US)
        val requestedEndUs = if (windowIsDegenerate) Long.MAX_VALUE else options.endUs
        val windowDurationUs = when {
            windowIsDegenerate -> if (info.durationUs > safeStartUs) info.durationUs - safeStartUs else info.durationUs.coerceAtLeast(0L)
            effectiveEndUs < Long.MAX_VALUE -> (effectiveEndUs - safeStartUs).coerceAtLeast(0L)
            info.durationUs > safeStartUs -> info.durationUs - safeStartUs
            else -> info.durationUs.coerceAtLeast(0L)
        }

        val cached = cache?.get(
            uri = mediaUri,
            languageTag = options.languageTag,
            providerId = engine.id,
            startUs = safeStartUs,
            endUs = options.endUs,
            translateToEnglish = options.translateToEnglish,
        )

        var singleEpochPcm = FloatArray(0)
        var speechRegions: List<SpeechRegion> = emptyList()
        val regionEmbeddings = ArrayList<MfccDiarizationEngine.RegionEmbedding>()
        val streamedUtterances = ArrayList<RecognizedUtterance>()
        var resolvedLangTag = options.languageTag
        var totalDecodedSamples = 0L
        var levelAccumulator = AudioLevelAccumulator(16_000)
        val needsAudioDecode = (cached == null) || options.detectSpeakers

        var usedFullWindowFallback = false
        var quality = AudioQualityReport(0L, 0L, 16_000, 0f, 0f, false)

        if (needsAudioDecode) {
            val targetRate = 16_000
            // Strictly cap reusable PCM working buffer at 120s (1,920,000 floats = 7.68 MB)
            // so 30-minute to multi-hour videos run in bounded O(1) PCM memory without OOM.
            val maxEpochSamples = targetRate * 120
            val initialCap = if (windowDurationUs > 0L) {
                ((windowDurationUs * targetRate) / 1_000_000L)
                    .coerceIn(targetRate.toLong(), maxEpochSamples.toLong())
                    .toInt()
            } else {
                targetRate * 15
            }
            var epochBuf = FloatArray(initialCap)
            var epochLen = 0
            var epochConsumedSamples = 0L
            // Two views of the SAME decoded PCM:
            //  - prep (legacy 8x boost cap) drives EnergyVad so quiet mic audio still crosses
            //    the 0.008 RMS speech floor;
            //  - prepFeed (gentle 2x cap, peak <= 0.96, never clips) is what Whisper actually
            //    receives: natural-level audio preserves relative dynamics and stops the lifted
            //    noise floor between words from being transcribed as phantom speech.
            val prep = AudioPreprocessor()
            val prepFeed = AudioPreprocessor(maxGain = 2.0f)
            val vad = EnergyVad()
            val epochRegions = ArrayList<SpeechRegion>()
            val allGlobalRegions = ArrayList<SpeechRegion>()
            var epochCount = 0
            var windowDecodedSamples = 0L
            // Real decode position denominator for the whole requested window (all epochs).
            val decodeTotalSamples = if (windowDurationUs > 0L) {
                (windowDurationUs * targetRate) / 1_000_000L
            } else {
                0L
            }

            suspend fun flushEpoch(splitSamples: Int, isFinalEpoch: Boolean) {
                if (splitSamples <= 0) return
                currentCoroutineContext().ensureActive()
                val epochOffsetUs = (epochConsumedSamples * 1_000_000L) / targetRate
                val epochDurUs = (splitSamples.toLong() * 1_000_000L) / targetRate
                val mergedLocal = EnergyVad.merge(epochRegions)
                val inEpochRegions = mergedLocal.mapNotNull { r ->
                    val clampedEnd = min(r.endMicros, epochDurUs)
                    if (clampedEnd > r.startMicros) SpeechRegion(r.startMicros, clampedEnd) else null
                }
                for (r in inEpochRegions) {
                    allGlobalRegions += SpeechRegion(epochOffsetUs + r.startMicros, epochOffsetUs + r.endMicros)
                }

                val slice = if (isFinalEpoch && epochCount == 0 && splitSamples == epochBuf.size) {
                    epochBuf
                } else {
                    epochBuf.copyOf(splitSamples)
                }

                if (options.detectSpeakers && diarizer is MfccDiarizationEngine && inEpochRegions.isNotEmpty()) {
                    regionEmbeddings += diarizer.extractRegionEmbeddings(
                        samples = slice,
                        sampleCount = splitSamples,
                        rate = targetRate,
                        localRegions = inEpochRegions,
                        epochOffsetUs = epochOffsetUs,
                    )
                }

                if (cached == null) {
                    val recOpts = RecognitionOptions(
                        languageTag = if (resolvedLangTag != "auto" && resolvedLangTag.isNotBlank()) resolvedLangTag else options.languageTag,
                        wordTimestamps = true,
                        sampleRateHz = targetRate,
                        totalDurationUs = epochDurUs.coerceAtLeast(1L),
                        translateToEnglish = options.translateToEnglish,
                        maxSegmentChars = options.segOptions.maxLines * options.segOptions.maxCharsPerLine,
                    )
                    val baseProgress = if (windowDurationUs > 0L) {
                        (epochOffsetUs.toFloat() / windowDurationUs.toFloat()).coerceIn(0f, 0.99f)
                    } else 0f
                    val spanProgress = if (windowDurationUs > 0L) {
                        (epochDurUs.toFloat() / windowDurationUs.toFloat()).coerceIn(0.01f, 1f)
                    } else 1f
                    // Transcription occupies one continuous band of the unified journey; the
                    // epoch's own span maps inside it so multi-epoch runs climb in order.
                    phaseFactory.set { fraction, stage ->
                        CaptionGenerationState.Transcribing(fraction, engine.id, stage)
                    }
                    val bandCeiling = CaptionProgressRail.transcribeBand(baseProgress + spanProgress)
                    rail.emitReal(
                        CaptionProgressRail.transcribeBand(baseProgress),
                        "Preparing transcription…",
                        bandCeiling,
                    ) { f, s -> onState(CaptionGenerationState.Transcribing(f, engine.id, s)) }

                    val epochRes = if (engine is PcmSpeechRecognitionEngine) {
                        engine.transcribePreloadedPcm(
                            samples = slice,
                            sampleRateHz = targetRate,
                            speechRegions = inEpochRegions,
                            options = recOpts,
                        ) { p ->
                            rail.emitReal(
                                CaptionProgressRail.transcribeBand(baseProgress + p.fraction * spanProgress),
                                p.stage,
                                bandCeiling,
                            ) { f, s -> onState(CaptionGenerationState.Transcribing(f, engine.id, s)) }
                        }
                    } else {
                        val singleChunkFlow = flowOf(AudioChunk(slice, 0L, targetRate))
                        engine.transcribe(SpeechSource.Pcm(targetRate, singleChunkFlow), recOpts) { p ->
                            rail.emitReal(
                                CaptionProgressRail.transcribeBand(baseProgress + p.fraction * spanProgress),
                                p.stage,
                                bandCeiling,
                            ) { f, s -> onState(CaptionGenerationState.Transcribing(f, engine.id, s)) }
                        }
                    }
                    if (epochRes.languageTag.isNotBlank() && epochRes.languageTag != "auto") {
                        resolvedLangTag = epochRes.languageTag
                    }
                    for (u in epochRes.utterances) {
                        streamedUtterances += shiftUtterance(u, epochOffsetUs)
                    }
                }

                if (isFinalEpoch && epochCount == 0 && diarizer !is MfccDiarizationEngine && options.detectSpeakers) {
                    singleEpochPcm = slice
                }

                val rem = epochLen - splitSamples
                if (rem > 0) {
                    System.arraycopy(epochBuf, splitSamples, epochBuf, 0, rem)
                    val carry = mergedLocal.mapNotNull { r ->
                        if (r.endMicros > epochDurUs) {
                            SpeechRegion(max(0L, r.startMicros - epochDurUs), r.endMicros - epochDurUs)
                        } else null
                    }
                    epochRegions.clear()
                    epochRegions.addAll(carry)
                } else {
                    epochRegions.clear()
                }
                epochConsumedSamples += splitSamples
                epochLen = max(0, rem)
                epochCount++
            }

            // One decode pass over [rangeStartUs..rangeEndUs]; returns true when at least one
            // sample landed. Epoch state is reset at the start so retries start from a clean slate.
            suspend fun decodeWindowIntoEpochs(rangeStartUs: Long, rangeEndUs: Long): Boolean {
                epochBuf = FloatArray(initialCap)
                epochLen = 0
                epochConsumedSamples = 0L
                windowDecodedSamples = 0L
                epochRegions.clear()
                allGlobalRegions.clear()
                epochCount = 0
                // Fresh raw-PCM level metrics for this attempt (peak/RMS measure THIS decode only)
                levelAccumulator = AudioLevelAccumulator(targetRate)

                extractor.extractWindow(
                    uri = mediaUri,
                    targetSampleRate = targetRate,
                    startUs = rangeStartUs,
                    endUs = rangeEndUs,
                ).collect { raw ->
                    currentCoroutineContext().ensureActive()
                    // Level metrics on the RAW decoded chunk (pre high-pass / normalization) so the
                    // numbers describe the source audio, not the preprocessing gain.
                    levelAccumulator.add(raw.samples)
                    val clean = prep.process(raw)
                    val feed = prepFeed.process(raw)
                    val maxSubSlice = targetRate * 20
                    var offset = 0
                    while (offset < clean.samples.size) {
                        val subLen = min(maxSubSlice, clean.samples.size - offset)
                        if (epochLen + subLen > maxEpochSamples && epochLen > 0) {
                            val mergedNow = EnergyVad.merge(epochRegions)
                            val epochNowUs = (epochLen.toLong() * 1_000_000L) / targetRate
                            val lastR = mergedNow.lastOrNull()
                            // If speech is active right at the 120s mark, split at the silence right before that speech turn
                            val splitAt = if (
                                lastR != null &&
                                lastR.endMicros >= epochNowUs - 100_000L &&
                                lastR.startMicros >= max(15_000_000L, epochNowUs - 15_000_000L)
                            ) {
                                ((lastR.startMicros * targetRate) / 1_000_000L).toInt().coerceIn(targetRate, epochLen)
                            } else {
                                epochLen
                            }
                            flushEpoch(splitAt, isFinalEpoch = false)
                        }
                        if (epochLen + subLen > epochBuf.size) {
                            val grown = min(maxEpochSamples, max(epochBuf.size * 2, epochLen + subLen))
                            epochBuf = epochBuf.copyOf(max(grown, epochLen + subLen))
                        }
                        val localChunkOffsetUs = (epochLen.toLong() * 1_000_000L) / targetRate
                        // epochBuf feeds RECOGNITION: natural-level view (feed). VAD regions keep
                        // the boosted view (clean) so tiny speech islands are still detected.
                        System.arraycopy(feed.samples, offset, epochBuf, epochLen, subLen)
                        val vadView = if (offset == 0 && subLen == clean.samples.size) {
                            clean.samples
                        } else {
                            clean.samples.copyOfRange(offset, offset + subLen)
                        }
                        for (r in vad.analyze(vadView, targetRate)) {
                            epochRegions += SpeechRegion(localChunkOffsetUs + r.startMicros, localChunkOffsetUs + r.endMicros)
                        }
                        epochLen += subLen
                        windowDecodedSamples += subLen
                        offset += subLen

                        if (decodeTotalSamples > 0L) {
                            // Reported for EVERY epoch (the old epochCount==0 gate left the bar
                            // dead during the decode of epoch 2+ between transcriptions).
                            val decodedUs = (windowDecodedSamples * 1_000_000L) / targetRate
                            val decodeFrac = (decodedUs.toFloat() / windowDurationUs.toFloat()).coerceIn(0f, 0.99f)
                            rail.emitReal(
                                CaptionProgressRail.EXTRACTION_END * decodeFrac,
                                "Decoding clip audio…",
                                CaptionProgressRail.EXTRACTION_END,
                            ) { f, _ -> onState(CaptionGenerationState.ExtractingAudio(f)) }
                        }
                    }
                }

                if (epochLen > 0) {
                    rail.emitReal(
                        CaptionProgressRail.EXTRACTION_END,
                        "Decoding clip audio…",
                        CaptionProgressRail.EXTRACTION_END,
                        boundary = true,
                    ) { f, _ -> onState(CaptionGenerationState.ExtractingAudio(f)) }
                    flushEpoch(epochLen, isFinalEpoch = true)
                } else {
                    rail.emitReal(
                        CaptionProgressRail.EXTRACTION_END,
                        "Decoding clip audio…",
                        CaptionProgressRail.EXTRACTION_END,
                        boundary = true,
                    ) { f, _ -> onState(CaptionGenerationState.ExtractingAudio(f)) }
                }
                totalDecodedSamples += windowDecodedSamples
                return windowDecodedSamples > 0L
            }

            var lastAudioExtractionError: CaptionEngineException.AudioExtraction? = null
            val firstPassDecoded = try {
                decodeWindowIntoEpochs(safeStartUs, requestedEndUs)
            } catch (e: CaptionEngineException.AudioExtraction) {
                // A zero-sample / invalid-window decode of the requested range is recoverable when
                // the media itself is longer: remember the specific cause and retry the full window.
                lastAudioExtractionError = e
                false
            }
            if (!firstPassDecoded) {
                // The requested trim window decoded to zero samples (stale trim metadata, seek
                // beyond EOF, or a container quirk). Retry ONCE with the full media audio so a
                // recoverable window bug can never end the run as "no speech detected". This used
                // to be restricted to startUs > 0, which left the common full-clip case (start = 0)
                // completing "successfully" with zero decoded audio and zero words.
                usedFullWindowFallback = true
                phaseFactory.set { fraction, _ -> CaptionGenerationState.ExtractingAudio(fraction) }
                rail.restart(CaptionProgressRail.EXTRACTION_END, "Re-extracting full clip audio…") { f, _ ->
                    onState(CaptionGenerationState.ExtractingAudio(f))
                }
                try {
                    decodeWindowIntoEpochs(0L, Long.MAX_VALUE)
                } catch (e: CaptionEngineException.AudioExtraction) {
                    // Even the full media window failed to decode — surface the extractor's
                    // specific cause (zero samples / decoder init failure / invalid window).
                    throw e
                }
            }
            speechRegions = EnergyVad.merge(allGlobalRegions)

            quality = levelAccumulator.report()
            if (totalDecodedSamples <= 0L) {
                // Never report a successful run when zero PCM samples were produced. This throws
                // with the extractor's specific cause instead of falling through to a vacuous
                // "No speech detected [decoded 0.0s]" completion.
                throw lastAudioExtractionError ?: CaptionEngineException.AudioExtraction(
                    "Audio decoding produced zero samples" +
                        (info.mimeType?.let { " (mime=$it)" } ?: "") +
                        " — the clip's audio track could not be decoded"
                )
            }
        }

        val actualWindowDurationUs = when {
            totalDecodedSamples > 0L -> (totalDecodedSamples * 1_000_000L) / 16_000L
            windowDurationUs > 0L -> windowDurationUs
            else -> info.durationUs.coerceAtLeast(1_000_000L)
        }

        val result = cached ?: run {
            val finalLang = if (options.translateToEnglish) {
                "en"
            } else if (resolvedLangTag.isNotBlank() && resolvedLangTag != "auto") {
                resolvedLangTag
            } else {
                "en"
            }
            val res = SpeechRecognitionResult(
                providerId = engine.id,
                languageTag = finalLang,
                utterances = streamedUtterances,
            )
            rail.emitReal(
                CaptionProgressRail.TRANSCRIBE_END,
                "Transcription complete",
                CaptionProgressRail.TRANSCRIBE_END,
                boundary = true,
            ) { f, s -> onState(CaptionGenerationState.Transcribing(f, engine.id, s)) }
            cache?.put(
                uri = mediaUri,
                languageTag = options.languageTag,
                result = res,
                startUs = safeStartUs,
                endUs = options.endUs,
                translateToEnglish = options.translateToEnglish,
            )
            res
        }

        val doc = TranscriptEngine.fromRecognition(result).let { TranscriptEngine.withEstimatedWords(it) }
        val allWords = doc.flatWords()

        val (taggedWords, speakers) = if (!options.detectSpeakers || allWords.isEmpty()) {
            SingleSpeakerDiarizationEngine().assignSpeakers(allWords, null)
        } else {
            phaseFactory.set { fraction, _ -> CaptionGenerationState.Diarizing(fraction) }
            rail.emitReal(0.945f, "Detecting speakers…", CaptionProgressRail.DIARIZE_END, boundary = true) { f, _ ->
                onState(CaptionGenerationState.Diarizing(f))
            }
            val diarized = if (diarizer is MfccDiarizationEngine) {
                diarizer.assignSpeakersFromEmbeddings(allWords, regionEmbeddings)
            } else {
                val singleChunkFlow = flowOf(AudioChunk(singleEpochPcm, 0L, 16_000))
                diarizer.assignSpeakers(allWords, SpeechSource.Pcm(16_000, singleChunkFlow))
            }
            rail.emitReal(
                CaptionProgressRail.DIARIZE_END,
                "Speakers detected",
                CaptionProgressRail.DIARIZE_END,
                boundary = true,
            ) { f, _ -> onState(CaptionGenerationState.Diarizing(f)) }
            diarized
        }

        phaseFactory.set { fraction, _ -> CaptionGenerationState.Segmenting(taggedWords.size, fraction) }
        rail.emitReal(0.975f, "Formatting captions…", CaptionProgressRail.SEGMENT_END, boundary = true) { f, _ ->
            onState(CaptionGenerationState.Segmenting(taggedWords.size, f))
        }
        val trackId = "track_" + UUID.randomUUID().toString().take(6)
        // Only emit silence regions when real speech islands were analyzed; never mark the whole
        // timeline silent on an empty/cached buffer (fixes premature every-word splitting).
        val silenceRegions = if (speechRegions.isNotEmpty()) {
            SilenceAnalyzer.silences(speechRegions, actualWindowDurationUs)
        } else {
            emptyList()
        }

        val segResult = CaptionSegmentationEngine(options.segOptions)
            .segment(taggedWords, trackId, options.styleId, silenceRegions, ClipSource.RECOGNIZED)

        val normalizedWindowClips = CaptionTimingEngine(options.segOptions.reading)
            .normalize(segResult.clips, actualWindowDurationUs)

        // Restore source-media timestamps if a trimmed window [safeStartUs..endUs] was decoded.
        // (The full-window fallback decodes file-absolute audio, so no shift applies there.)
        val finalClips = if (safeStartUs > 0L && !usedFullWindowFallback) {
            normalizedWindowClips.map { clip -> shiftClipByOffset(clip, safeStartUs) }
        } else {
            normalizedWindowClips
        }

        val track = CaptionTrack(
            id = trackId,
            name = "Auto Captions",
            kind = TrackKind.PRIMARY,
            languageTag = result.languageTag,
            clips = finalClips,
        )

        val runWarnings = ArrayList<String>(segResult.warnings)
        if (needsAudioDecode && quality.isSilent) {
            runWarnings += "Audio is silent (peak ${"%.5f".format(quality.peak)}): the clip's audio track decoded " +
                "${"%.1f".format(quality.durationUs / 1_000_000f)}s but contains no audible signal — captions may be empty."
        }
        if (result.loopRetriedWindows > 0) {
            runWarnings += "${result.loopRetriedWindows} section(s) repeated the same words, so they were re-decoded " +
                "with sampling recovery; review those captions before publishing."
        }

        val project = CaptionProject(
            id = UUID.randomUUID().toString(),
            metadata = CaptionMetadata(
                source = ClipSource.RECOGNIZED,
                providerId = result.providerId,
                languageTag = result.languageTag,
                mediaDurationUs = info.durationUs.coerceAtLeast(safeStartUs + actualWindowDurationUs),
            ),
            tracks = listOf(track),
            speakers = speakers,
        )
        _lastRunDiagnostics.value = RunDiagnostics(
            providerId = engine.id,
            decodedSamples = totalDecodedSamples,
            speechRegionCount = speechRegions.size,
            utteranceCount = result.utterances.size,
            usedFullWindowFallback = usedFullWindowFallback,
            decodedDurationUs = (totalDecodedSamples * 1_000_000L) / 16_000L,
            sampleRateHz = 16_000,
            peak = quality.peak,
            rms = quality.rms,
            isSilent = quality.isSilent,
            sourceMimeType = info.mimeType,
            loopRetriedWindows = result.loopRetriedWindows,
        )

        // CP-10: latch the rail BEFORE emitting the terminal state. The detached ticker can still
        // fire one poll after this point; without the latch that stale poll would re-emit the
        // 99.5% segmenting fraction and flicker the UI ring backward from the completed state.
        rail.markRunEnded()
        onState(CaptionGenerationState.Completed(project, runWarnings))
        return project
    }

    private fun shiftUtterance(u: RecognizedUtterance, offsetUs: Long): RecognizedUtterance {
        if (offsetUs == 0L) return u
        return u.copy(
            startUs = u.startUs + offsetUs,
            endUs = u.endUs + offsetUs,
            words = u.words?.map { w ->
                w.copy(
                    startUs = w.startUs + offsetUs,
                    endUs = w.endUs + offsetUs,
                )
            },
        )
    }

    private fun shiftClipByOffset(clip: CaptionClip, offsetUs: Long): CaptionClip {
        return clip.copy(
            timing = com.ahstudio.captions.core.model.CaptionTiming(
                start = TimelineUs(clip.timing.start.micros + offsetUs),
                end = TimelineUs(clip.timing.end.micros + offsetUs),
            ),
            words = clip.words.map { w ->
                w.copy(
                    start = TimelineUs(w.start.micros + offsetUs),
                    end = TimelineUs(w.end.micros + offsetUs),
                )
            },
        )
    }

    companion object {
        /** Requested windows shorter than this are treated as stale trim metadata and retried as the full media window. */
        const val MIN_AUDIO_WINDOW_US = 250_000L

        /** Ticker cadence for the progress rail; 4 emissions/s bounds recomposition churn. */
        const val RAIL_POLL_INTERVAL_MS = 250L
    }
}
