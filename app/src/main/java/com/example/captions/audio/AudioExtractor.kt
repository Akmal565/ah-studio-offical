package com.ahstudio.captions.audio

import android.net.Uri
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlin.math.max
import kotlin.math.min

interface AudioExtractor {
    fun probe(uri: Uri): AudioInfo
    fun extract(uri: Uri, targetSampleRate: Int = 16_000): Flow<AudioChunk>

    /**
     * Extracts mono PCM resampled to [targetSampleRate] over `[startUs, endUs)` with
     * `AudioChunk.startMicros` relative to `startUs` (`0L` corresponds to `startUs` in source media).
     * Hardware implementations seek directly to `startUs` and stop at `endUs`.
     */
    fun extractWindow(
        uri: Uri,
        targetSampleRate: Int = 16_000,
        startUs: Long = 0L,
        endUs: Long = Long.MAX_VALUE,
    ): Flow<AudioChunk> {
        val safeStart = startUs.coerceAtLeast(0L)
        if (safeStart == 0L && endUs == Long.MAX_VALUE) {
            return extract(uri, targetSampleRate)
        }
        return flow {
            extract(uri, targetSampleRate).collect { chunk ->
                val rate = chunk.sampleRateHz.coerceAtLeast(1)
                val chunkEndUs = chunk.startMicros + (chunk.samples.size.toLong() * 1_000_000L) / rate
                if (chunkEndUs <= safeStart || chunk.startMicros >= endUs) return@collect
                val sliceStartUs = max(chunk.startMicros, safeStart)
                val sliceEndUs = min(chunkEndUs, endUs)
                val fromIdx = (((sliceStartUs - chunk.startMicros) * rate) / 1_000_000L)
                    .toInt()
                    .coerceIn(0, chunk.samples.size)
                val toIdx = (((sliceEndUs - chunk.startMicros) * rate) / 1_000_000L)
                    .toInt()
                    .coerceIn(fromIdx, chunk.samples.size)
                if (toIdx > fromIdx) {
                    emit(
                        AudioChunk(
                            samples = chunk.samples.copyOfRange(fromIdx, toIdx),
                            startMicros = (sliceStartUs - safeStart).coerceAtLeast(0L),
                            sampleRateHz = rate,
                        )
                    )
                }
            }
        }
    }
}
