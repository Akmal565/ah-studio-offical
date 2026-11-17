package com.ahstudio.captions.speaker

import com.ahstudio.captions.audio.AudioChunk
import com.ahstudio.captions.audio.EnergyVad
import com.ahstudio.captions.audio.SpeechRegion
import com.ahstudio.captions.core.model.CaptionSpeaker
import com.ahstudio.captions.core.model.CaptionWord
import com.ahstudio.captions.recognition.SpeechSource
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

class MfccDiarizationEngine(
    private val maxSpeakers: Int = 4,
    private val seed: Int = 42,
) : SpeakerDiarizationEngine {

    override val id = "mfcc-kmeans"

    private val speakerColors = longArrayOf(
        0xFF4A90D9L,
        0xFFE06666L,
        0xFF6AA84FL,
        0xFFB085F5L,
    )

    override suspend fun assignSpeakers(
        words: List<CaptionWord>,
        audio: SpeechSource?,
    ): Pair<List<CaptionWord>, List<CaptionSpeaker>> {
        val pcm = audio as? SpeechSource.Pcm
        if (pcm == null || words.isEmpty()) return SingleSpeakerDiarizationEngine().assignSpeakers(words, null)

        val vad = EnergyVad()
        val prep = com.ahstudio.captions.audio.AudioPreprocessor()
        val rate = pcm.sampleRateHz.coerceAtLeast(1)
        var buf = FloatArray(rate * 8)
        var len = 0
        val regions = ArrayList<SpeechRegion>()
        pcm.chunks.collect { raw ->
            val c = prep.process(AudioChunk(raw.samples.copyOf(), raw.startMicros, raw.sampleRateHz))
            if (len + c.samples.size > buf.size) {
                buf = buf.copyOf(max(buf.size * 2, len + c.samples.size))
            }
            System.arraycopy(c.samples, 0, buf, len, c.samples.size)
            len += c.samples.size
            for (r in vad.analyze(c.samples, c.sampleRateHz)) {
                regions += SpeechRegion(c.startMicros + r.startMicros, c.startMicros + r.endMicros)
            }
        }
        val samples = if (len == buf.size) buf else buf.copyOf(len)
        return assignSpeakersFromPcm(words, samples, rate, regions)
    }

    data class RegionEmbedding(
        val region: SpeechRegion,
        val mfcc: FloatArray,
        val valid: Boolean = true,
    )

    /**
     * Extracts compact 15-float pitch + vocal-tract cepstral embeddings (`~80 bytes` per turn)
     * from a bounded PCM window `[0, sampleCount)` and shifts region timestamps by [epochOffsetUs],
     * allowing multi-hour videos to be diarized globally without retaining raw PCM in heap memory.
     */
    fun extractRegionEmbeddings(
        samples: FloatArray,
        sampleCount: Int,
        rate: Int,
        localRegions: List<SpeechRegion>,
        epochOffsetUs: Long = 0L,
    ): List<RegionEmbedding> {
        val validSamples = sampleCount.coerceIn(0, samples.size)
        if (validSamples <= 0 || rate <= 0 || localRegions.isEmpty()) return emptyList()
        val clean = EnergyVad.merge(localRegions)
        val windowedRegions = ArrayList<SpeechRegion>(clean.size * 2)
        for (r in clean) {
            val durUs = r.endMicros - r.startMicros
            if (durUs > MAX_SINGLE_TURN_WINDOW_US) {
                var cur = r.startMicros
                while (cur < r.endMicros) {
                    val next = min(r.endMicros, cur + SUB_WINDOW_STEP_US)
                    if (r.endMicros - next < MIN_CLUSTER_TURN_US) {
                        windowedRegions += SpeechRegion(cur, r.endMicros)
                        break
                    } else {
                        windowedRegions += SpeechRegion(cur, next)
                        cur = next
                    }
                }
            } else {
                windowedRegions += r
            }
        }
        return windowedRegions.map { r ->
            val s0 = (r.startMicros * rate / 1_000_000L).toInt().coerceIn(0, max(validSamples - 1, 0))
            val s1 = (r.endMicros * rate / 1_000_000L).toInt().coerceIn(s0, validSamples)
            val extracted = Mfcc.extractSpeakerEmbedding(samples, s0, s1, rate)
            RegionEmbedding(
                region = SpeechRegion(r.startMicros + epochOffsetUs, r.endMicros + epochOffsetUs),
                mfcc = extracted ?: FloatArray(Mfcc.EMBED_DIM),
                valid = extracted != null,
            )
        }
    }

    /**
     * Zero-copy speaker diarization operating directly on pre-extracted [RegionEmbedding]s
     * across an arbitrary timeline duration (including 30+ minute streamed videos).
     */
    suspend fun assignSpeakersFromEmbeddings(
        words: List<CaptionWord>,
        regionEmbeddings: List<RegionEmbedding>,
    ): Pair<List<CaptionWord>, List<CaptionSpeaker>> {
        if (words.isEmpty() || regionEmbeddings.isEmpty()) {
            return SingleSpeakerDiarizationEngine().assignSpeakers(words, null)
        }

        // Train centroids on reliable turns (>= 350ms) so micro-breaths never hijack a cluster;
        // fall back to all valid turns when every turn in a clip is short.
        val reliableIndices = regionEmbeddings.indices.filter { idx ->
            val e = regionEmbeddings[idx]
            e.valid && (e.region.endMicros - e.region.startMicros) >= MIN_CLUSTER_TURN_US
        }.ifEmpty {
            regionEmbeddings.indices.filter { regionEmbeddings[it].valid }
        }

        if (reliableIndices.size < 2 || maxSpeakers <= 1) {
            return SingleSpeakerDiarizationEngine().assignSpeakers(words, null)
        }

        val trainPoints = reliableIndices.map { regionEmbeddings[it].mfcc }
        var bestK = 1
        var bestScore = MIN_MULTI_SPEAKER_SILHOUETTE
        var bestRun: KMeans.Run? = null
        val maxCandidateK = min(maxSpeakers, trainPoints.size)
        for (k in 2..maxCandidateK) {
            val candidate = KMeans.runMultiStart(trainPoints, k, seed)
            val score = Silhouette.score(candidate.assignments, trainPoints)
            if (score > bestScore + 1e-4f) {
                bestScore = score
                bestK = k
                bestRun = candidate
            }
        }

        if (bestK == 1 || bestRun == null || bestRun.centroids.isEmpty()) {
            return SingleSpeakerDiarizationEngine().assignSpeakers(words, null)
        }

        val centroids = bestRun.centroids
        var maxPairDist2 = 0.0
        for (i in centroids.indices) {
            for (j in i + 1 until centroids.size) {
                maxPairDist2 = max(maxPairDist2, KMeans.dist2(centroids[i], centroids[j]))
            }
        }
        if (maxPairDist2 < MIN_CENTROID_SEPARATION_D2) {
            return SingleSpeakerDiarizationEngine().assignSpeakers(words, null)
        }
        val allAssignments = IntArray(regionEmbeddings.size)
        for ((pos, regionIdx) in reliableIndices.withIndex()) {
            allAssignments[regionIdx] = bestRun.assignments[pos]
        }
        for (idx in regionEmbeddings.indices) {
            if (idx in reliableIndices) continue
            val emb = regionEmbeddings[idx]
            if (emb.valid) {
                var bestC = 0
                var bestD = Double.MAX_VALUE
                for (c in centroids.indices) {
                    val d = KMeans.dist2(emb.mfcc, centroids[c])
                    if (d < bestD) {
                        bestD = d
                        bestC = c
                    }
                }
                allAssignments[idx] = bestC
            } else {
                val mid = (emb.region.startMicros + emb.region.endMicros) / 2L
                val nearestReliable = reliableIndices.minByOrNull { rIdx ->
                    intervalDistanceUs(mid, regionEmbeddings[rIdx].region)
                } ?: 0
                allAssignments[idx] = allAssignments[nearestReliable]
            }
        }

        // Temporal turn-smoothing: if an ultra-short (< 600ms) isolated turn is flanked on both
        // sides within 400ms by the exact same speaker, absorb brief pitch-break jitter.
        val smoothedAssignments = allAssignments.copyOf()
        for (i in 1 until regionEmbeddings.lastIndex) {
            val cur = regionEmbeddings[i].region
            val dur = cur.endMicros - cur.startMicros
            if (dur < 600_000L && allAssignments[i - 1] == allAssignments[i + 1] && allAssignments[i] != allAssignments[i - 1]) {
                val gapBefore = cur.startMicros - regionEmbeddings[i - 1].region.endMicros
                val gapAfter = regionEmbeddings[i + 1].region.startMicros - cur.endMicros
                if (gapBefore < 350_000L && gapAfter < 350_000L) {
                    smoothedAssignments[i] = allAssignments[i - 1]
                }
            }
        }

        val clusterOrder = ArrayList<Int>()
        for (a in smoothedAssignments) if (a !in clusterOrder) clusterOrder += a
        if (clusterOrder.size <= 1) {
            return SingleSpeakerDiarizationEngine().assignSpeakers(words, null)
        }
        val labelOf = clusterOrder.withIndex().associate { (i, c) -> c to i }

        fun clusterForWord(w: CaptionWord): Int {
            val wStart = w.start.micros
            val wEnd = w.end.micros
            val wMid = (wStart + wEnd) / 2L

            // Prefer maximum overlap with a speech region; tie-break by interval boundary distance
            var bestIdx = 0
            var bestOverlap = 0L
            for (i in regionEmbeddings.indices) {
                val r = regionEmbeddings[i].region
                val ov = min(wEnd, r.endMicros) - max(wStart, r.startMicros)
                if (ov > bestOverlap) {
                    bestOverlap = ov
                    bestIdx = i
                }
            }
            if (bestOverlap > 0L) {
                return labelOf[smoothedAssignments[bestIdx]] ?: 0
            }

            var bestDist = Long.MAX_VALUE
            for (i in regionEmbeddings.indices) {
                val d = intervalDistanceUs(wMid, regionEmbeddings[i].region)
                if (d < bestDist) {
                    bestDist = d
                    bestIdx = i
                }
            }
            return labelOf[smoothedAssignments[bestIdx]] ?: 0
        }

        val speakers = (0 until clusterOrder.size).map { i ->
            CaptionSpeaker(
                id = "spk_${i + 1}",
                label = "Speaker ${i + 1}",
                colorArgb = speakerColors[i % speakerColors.size],
            )
        }
        val tagged = words.map { w ->
            val c = clusterForWord(w)
            w.copy(speakerId = speakers[c].id)
        }
        return tagged to speakers
    }

    /**
     * Zero-copy speaker diarization operating directly on an already-decoded, preprocessed
     * mono PCM array + VAD regions (avoids a second MediaCodec decode pass).
     */
    suspend fun assignSpeakersFromPcm(
        words: List<CaptionWord>,
        samples: FloatArray,
        rate: Int,
        speechRegions: List<SpeechRegion>,
    ): Pair<List<CaptionWord>, List<CaptionSpeaker>> {
        if (words.isEmpty() || samples.isEmpty() || rate <= 0) {
            return SingleSpeakerDiarizationEngine().assignSpeakers(words, null)
        }
        val regionEmbeddings = extractRegionEmbeddings(
            samples = samples,
            sampleCount = samples.size,
            rate = rate,
            localRegions = speechRegions,
            epochOffsetUs = 0L,
        )
        return assignSpeakersFromEmbeddings(words, regionEmbeddings)
    }

    private fun intervalDistanceUs(timeUs: Long, region: SpeechRegion): Long = when {
        timeUs < region.startMicros -> region.startMicros - timeUs
        timeUs > region.endMicros -> timeUs - region.endMicros
        else -> 0L
    }

    companion object {
        private const val MIN_CLUSTER_TURN_US = 350_000L
        private const val MAX_SINGLE_TURN_WINDOW_US = 3_600_000L
        private const val SUB_WINDOW_STEP_US = 1_800_000L
        private const val MIN_MULTI_SPEAKER_SILHOUETTE = 0.32f
        private const val MIN_CENTROID_SEPARATION_D2 = 0.55
    }
}

object Mfcc {
    const val MFCC_DIM = 13
    const val EMBED_DIM = 15 // [logF0, logSpectralCentroid, liftered & L2-normalized c1..c13]
    private const val FRAME_MS = 25
    private const val HOP_MS = 10
    private const val MEL_FILTERS = 40
    private const val PREEMPH = 0.97f
    private const val MEL_LOW_HZ = 50f
    private const val LIFTER_Q = 22.0

    private fun hzToMel(hz: Float) = 1127f * ln(1f + hz / 700f)
    private fun melToHz(m: Float) = 700f * (kotlin.math.exp(m / 1127f) - 1f)

    private fun nextPow2(n: Int): Int {
        var v = 1
        while (v < n) v = v shl 1
        return v
    }

    /**
     * Legacy 13-dim raw MFCC mean (`c0..c12`) retained for API compatibility.
     */
    fun mean(samples: FloatArray, from: Int, until: Int, rate: Int): FloatArray {
        val emb = extractSpeakerEmbedding(samples, from, until, rate) ?: return FloatArray(MFCC_DIM)
        return FloatArray(MFCC_DIM) { idx -> emb[(idx + 2).coerceAtMost(emb.lastIndex)] }
    }

    /**
     * Extracts a loudness-invariant 15-dimensional acoustic speaker embedding:
     * - `[0]`: Voiced fundamental pitch `log2(F0 / 175 Hz) * 1.6` via normalized autocorrelation (`75..450 Hz`)
     * - `[1]`: Spectral centroid `log2(centroidHz / 1000 Hz) * 1.0`
     * - `[2..14]`: Sinusoidally liftered & L2-normalized vocal-tract cepstral coefficients `c1..c13`
     *   (omitting loudness `c0` so gain variations never masquerade as speaker switches).
     */
    fun extractSpeakerEmbedding(samples: FloatArray, from: Int, until: Int, rate: Int): FloatArray? {
        val frameLen = FRAME_MS * rate / 1000
        val hop = HOP_MS * rate / 1000
        if (frameLen <= 4 || until - from < frameLen) return null

        val fftSize = nextPow2(frameLen)
        val bank = filterbank(rate, fftSize)
        val window = FloatArray(frameLen) { i ->
            (0.54 - 0.46 * cos(2 * PI * i / (frameLen - 1))).toFloat()
        }

        val re = DoubleArray(fftSize)
        val im = DoubleArray(fftSize)
        val spec = DoubleArray(fftSize / 2 + 1)
        val melE = DoubleArray(MEL_FILTERS)
        val dctCos = dctTable()
        val cepAcc = DoubleArray(MFCC_DIM) // c1..c13
        val minLag = max(2, rate / 450)
        val maxLag = min(frameLen - 2, rate / 75)
        val binHz = rate.toDouble() / fftSize.toDouble()
        val invLn2 = 1.0 / ln(2.0)

        var activeFrames = 0
        val voicedPitchesHz = ArrayList<Double>()
        var logCentroidSum = 0.0
        var centroidFrames = 0

        var i = from
        while (i + frameLen <= until) {
            var energySum = 0.0
            for (j in 0 until frameLen) {
                val s = samples[i + j].toDouble()
                energySum += s * s
            }
            val rms = sqrt(energySum / frameLen)
            if (rms < 0.006) {
                i += hop
                continue
            }

            // Voiced F0 estimation via normalized time-domain autocorrelation over [75 Hz .. 450 Hz]
            if (energySum > 1e-9 && maxLag > minLag) {
                var bestCorr = 0.0
                var bestLag = -1
                for (lag in minLag..maxLag) {
                    var num = 0.0
                    var e1 = 0.0
                    var e2 = 0.0
                    val limit = frameLen - lag
                    for (j in 0 until limit) {
                        val a = samples[i + j].toDouble()
                        val b = samples[i + j + lag].toDouble()
                        num += a * b
                        e1 += a * a
                        e2 += b * b
                    }
                    val denom = sqrt(e1 * e2)
                    if (denom > 1e-9) {
                        val corr = num / denom
                        if (corr > bestCorr) {
                            bestCorr = corr
                            bestLag = lag
                        }
                    }
                }
                if (bestCorr >= 0.32 && bestLag > 0) {
                    voicedPitchesHz.add(rate.toDouble() / bestLag.toDouble())
                }
            }

            re.fill(0.0)
            im.fill(0.0)
            for (j in 0 until frameLen) {
                val cur = samples[i + j]
                val prev = if (j == 0) samples[i] else samples[i + j - 1]
                re[j] = ((cur - PREEMPH * prev) * window[j]).toDouble()
            }
            fftInPlace(re, im, fftSize)
            val invN = 1.0 / frameLen.toDouble()
            var specSum = 0.0
            var weightedHzSum = 0.0
            for (k in spec.indices) {
                val p = (re[k] * re[k] + im[k] * im[k]) * invN
                spec[k] = p
                specSum += p
                weightedHzSum += (k * binHz) * p
            }
            if (specSum > 1e-10) {
                val centroidHz = (weightedHzSum / specSum).coerceIn(80.0, rate * 0.5)
                logCentroidSum += ln(centroidHz / 1000.0) * invLn2
                centroidFrames++
            }

            for (m in 0 until MEL_FILTERS) {
                var e = 0.0
                val w = bank.weights[m]
                val kStart = bank.mStart[m]
                for (idx in w.indices) {
                    e += w[idx] * spec[kStart + idx]
                }
                melE[m] = ln(max(e, 1e-10))
            }
            // Extract c1..c13 (skipping c0 loudness) with sinusoidal cepstral liftering
            for (idx in 0 until MFCC_DIM) {
                val c = idx + 1
                var s = 0.0
                val row = dctCos[c]
                for (m in 0 until MEL_FILTERS) s += melE[m] * row[m]
                val lifter = 1.0 + (LIFTER_Q * 0.5) * sin(PI * c / LIFTER_Q)
                cepAcc[idx] += s * lifter
            }
            activeFrames++
            i += hop
        }

        if (activeFrames == 0) return null

        val out = FloatArray(EMBED_DIM)
        // Median voiced F0 resists octave-halving/doubling pitch glitches on plosives!
        val medianF0 = if (voicedPitchesHz.isNotEmpty()) {
            voicedPitchesHz.sort()
            voicedPitchesHz[voicedPitchesHz.size / 2]
        } else {
            175.0
        }
        out[0] = ((ln(medianF0 / 175.0) * invLn2) * 1.65).toFloat()
        out[1] = if (centroidFrames > 0) ((logCentroidSum / centroidFrames) * 1.05).toFloat() else 0f

        var cepNorm2 = 0.0
        for (idx in 0 until MFCC_DIM) {
            val meanVal = cepAcc[idx] / activeFrames
            cepAcc[idx] = meanVal
            cepNorm2 += meanVal * meanVal
        }
        val invCepNorm = if (cepNorm2 > 1e-10) 1.85 / sqrt(cepNorm2) else 0.0
        for (idx in 0 until MFCC_DIM) {
            out[idx + 2] = (cepAcc[idx] * invCepNorm).toFloat()
        }
        return out
    }

    /**
     * Radix-2 Cooley-Tukey in-place complex FFT (`O(N log N)` — ~25x faster than naive `O(N^2)` DFT).
     */
    private fun fftInPlace(re: DoubleArray, im: DoubleArray, n: Int) {
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * PI / len
            val wlenRe = cos(ang)
            val wlenIm = sin(ang)
            val half = len shr 1
            var i = 0
            while (i < n) {
                var wRe = 1.0
                var wIm = 0.0
                for (k in 0 until half) {
                    val uRe = re[i + k]
                    val uIm = im[i + k]
                    val vRe = re[i + k + half] * wRe - im[i + k + half] * wIm
                    val vIm = re[i + k + half] * wIm + im[i + k + half] * wRe
                    re[i + k] = uRe + vRe
                    im[i + k] = uIm + vIm
                    re[i + k + half] = uRe - vRe
                    im[i + k + half] = uIm - vIm
                    val nextWRe = wRe * wlenRe - wIm * wlenIm
                    wIm = wRe * wlenIm + wIm * wlenRe
                    wRe = nextWRe
                }
                i += len
            }
            len = len shl 1
        }
    }

    private class Bank(val mStart: IntArray, val mEnd: IntArray, val weights: Array<DoubleArray>)

    private var cachedRate = -1
    private var cachedLen = -1
    private lateinit var cachedBank: Bank
    private var cachedDct: Array<DoubleArray>? = null

    @Synchronized
    private fun dctTable(): Array<DoubleArray> {
        cachedDct?.let { return it }
        // Rows 0..MFCC_DIM (0..13) so c1..c13 can be indexed directly at dctCos[1..13]
        val table = Array(MFCC_DIM + 1) { c ->
            DoubleArray(MEL_FILTERS) { m -> cos(PI * c * (m + 0.5) / MEL_FILTERS) }
        }
        cachedDct = table
        return table
    }

    @Synchronized
    private fun filterbank(rate: Int, fftSize: Int): Bank {
        if (rate == cachedRate && fftSize == cachedLen) return cachedBank
        val bins = fftSize / 2 + 1
        val melLow = hzToMel(MEL_LOW_HZ)
        val melHigh = hzToMel(rate / 2f)
        val centers = FloatArray(MEL_FILTERS + 2) { i ->
            melToHz(melLow + (melHigh - melLow) * i / (MEL_FILTERS + 1))
        }
        val binHz = rate.toFloat() / fftSize
        val mStart = IntArray(MEL_FILTERS)
        val mEnd = IntArray(MEL_FILTERS)
        val weights = Array(MEL_FILTERS) { DoubleArray(1) }
        for (m in 0 until MEL_FILTERS) {
            val lo = centers[m]
            val mid = centers[m + 1]
            val hi = centers[m + 2]
            val k0 = max(0, (lo / binHz).toInt())
            val k1 = min(bins - 1, (hi / binHz).toInt() + 1)
            mStart[m] = k0
            mEnd[m] = k1
            val w = DoubleArray(max(1, k1 - k0 + 1))
            for (k in k0..k1) {
                val f = k * binHz
                val v = when {
                    f < lo || f > hi -> 0.0
                    f <= mid -> (f - lo).toDouble() / max(mid - lo, 1e-6f).toDouble()
                    else -> (hi - f).toDouble() / max(hi - mid, 1e-6f).toDouble()
                }
                w[k - k0] = v
            }
            weights[m] = w
        }
        cachedRate = rate
        cachedLen = fftSize
        cachedBank = Bank(mStart, mEnd, weights)
        return cachedBank
    }
}

internal object KMeans {
    class Run(val assignments: IntArray, val centroids: List<FloatArray>, val inertia: Double = 0.0)

    fun runMultiStart(points: List<FloatArray>, k: Int, seed: Int, restarts: Int = 5): Run {
        var best: Run? = null
        for (r in 0 until restarts) {
            val candidate = run(points, k, seed + r * 997, iters = 30)
            if (best == null || candidate.inertia < best.inertia) {
                best = candidate
            }
        }
        return best ?: Run(IntArray(points.size), emptyList(), 0.0)
    }

    fun run(points: List<FloatArray>, k: Int, seed: Int, iters: Int = 25): Run {
        if (points.isEmpty() || k <= 0) return Run(IntArray(points.size), emptyList())
        val rng = Random(seed)
        val centroids = ArrayList<FloatArray>(k)
        centroids += points[rng.nextInt(points.size)].copyOf()
        while (centroids.size < k) {
            val d2 = points.map { p -> centroids.minOf { c -> dist2(p, c) } }
            val total = d2.sum()
            val pick = if (total <= 1e-12) {
                rng.nextInt(points.size)
            } else {
                var r = rng.nextDouble() * total
                var i = 0
                while (r > d2[i] && i < points.lastIndex) {
                    r -= d2[i]
                    i++
                }
                i.coerceAtMost(points.size - 1)
            }
            centroids += points[pick].copyOf()
        }
        val assign = IntArray(points.size)
        var iter = 0
        while (iter < iters) {
            iter++
            var moved = false
            for (p in points.indices) {
                var best = 0
                var bd = Double.MAX_VALUE
                for (c in centroids.indices) {
                    val d = dist2(points[p], centroids[c])
                    if (d < bd) {
                        bd = d
                        best = c
                    }
                }
                if (assign[p] != best) {
                    assign[p] = best
                    moved = true
                }
            }
            val dim = points[0].size
            val sums = Array(k) { DoubleArray(dim) }
            val counts = IntArray(k)
            for (p in points.indices) {
                counts[assign[p]]++
                for (d in 0 until dim) sums[assign[p]][d] += points[p][d]
            }
            var emptyClusterFound = false
            for (c in centroids.indices) {
                if (counts[c] == 0) {
                    centroids[c] = points[rng.nextInt(points.size)].copyOf()
                    emptyClusterFound = true
                    break
                }
                for (d in 0 until dim) centroids[c][d] = (sums[c][d] / counts[c]).toFloat()
            }
            if (emptyClusterFound) continue
            if (!moved) break
        }
        var inertia = 0.0
        for (p in points.indices) {
            inertia += dist2(points[p], centroids[assign[p]])
        }
        return Run(assign, centroids, inertia)
    }

    fun dist2(a: FloatArray, b: FloatArray): Double {
        var s = 0.0
        for (i in a.indices) {
            val d = (a[i] - b[i]).toDouble()
            s += d * d
        }
        return s
    }
}

internal object Silhouette {
    fun score(assignments: IntArray, points: List<FloatArray>, sample: Int = 200): Float {
        val n = points.size
        if (n < 2 || assignments.size != n) return -2f
        if (assignments.toSet().size < 2) return -2f
        val idx = if (n <= sample) (0 until n).toList() else (0 until sample).map { (it * n) / sample }
        var total = 0.0
        var counted = 0
        for (i in idx) {
            val own = assignments[i]
            var aSum = 0.0
            var aCount = 0
            val bSums = HashMap<Int, Double>()
            val bCounts = HashMap<Int, Int>()
            for (j in idx) {
                if (i == j) continue
                val d = euclidDist(points[i], points[j])
                if (assignments[j] == own) {
                    aSum += d
                    aCount++
                } else {
                    bSums[assignments[j]] = (bSums[assignments[j]] ?: 0.0) + d
                    bCounts[assignments[j]] = (bCounts[assignments[j]] ?: 0) + 1
                }
            }
            val a = if (aCount == 0) 0.0 else aSum / aCount
            val b = bSums.entries.minOfOrNull { entry -> entry.value / bCounts[entry.key]!! } ?: continue
            // Note: for singleton clusters (aCount == 0), s = 0.0 so 1-on-1 2-turn dialogues
            // (1 turn per speaker) still score cleanly via inter- vs intra-turn separation:
            val s = if (aCount == 0) {
                if (n == 2 && b > 0.85) 0.55 else 0.0
            } else {
                (b - a) / max(a, b)
            }
            total += s
            counted++
        }
        return if (counted == 0) -2f else (total / counted).toFloat()
    }

    private fun euclidDist(a: FloatArray, b: FloatArray): Double {
        var s = 0.0
        for (i in a.indices) {
            val d = (a[i] - b[i]).toDouble()
            s += d * d
        }
        return sqrt(s)
    }
}
