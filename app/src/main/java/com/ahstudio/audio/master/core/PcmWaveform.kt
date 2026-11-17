package com.ahstudio.audio.master.core

import kotlin.math.abs

/** Peak envelope across every channel and the entire decoded range. */
object PcmWaveform {
    fun peaks(data: Array<FloatArray>, points: Int = 160): List<Float> {
        require(points > 0)
        if (data.isEmpty() || data[0].isEmpty()) return emptyList()
        val frames = data.minOf { it.size }
        if (frames == 0) return emptyList()
        return List(points) { index ->
            val start = (index.toLong() * frames / points).toInt().coerceAtMost(frames - 1)
            val end = (((index + 1L) * frames / points).toInt()).coerceIn(start + 1, frames)
            var peak = 0f
            for (channel in data) for (i in start until end) peak = maxOf(peak, abs(channel[i]))
            peak.coerceIn(0f, 1f)
        }
    }
}
