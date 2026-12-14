package com.ahstudio.captions.recognition

/**
 * Port of the web prototype's `looksLooped` guard (asrWorker.ts): Whisper decoders can enter
 * degenerate repetition loops where the same token (or word) repeats until the context/token
 * limit. Detection triggers a recovery re-decode instead of presenting a looping transcript.
 *
 * Rule: the same word appearing six or more times consecutively marks the text as looped.
 * Genuinely repeated speech ("no no no no") stays far below that bound.
 */
object WhisperLoopDetector {

    /** Consecutive same-word repeats that mark a degenerate decoder loop. */
    const val REPEAT_THRESHOLD = 6

    fun looksLooped(text: String): Boolean {
        val words = text.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.size < REPEAT_THRESHOLD) return false
        var run = 1
        for (i in 1 until words.size) {
            run = if (words[i] == words[i - 1]) run + 1 else 1
            if (run >= REPEAT_THRESHOLD) return true
        }
        return false
    }
}
