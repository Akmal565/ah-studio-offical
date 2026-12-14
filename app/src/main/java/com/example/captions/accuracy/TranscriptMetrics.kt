package com.ahstudio.captions.accuracy

import java.text.Normalizer
import kotlin.math.min

/**
 * Deterministic transcript accuracy metrics, ported 1:1 from the web prototype's Accuracy Lab
 * (`src/lib/subtitle.ts`): word error rate (WER), character error rate (CER) and Latin-script
 * (English loan-word) recall. Used by accuracy benchmarks and verification tests so every
 * layer measures with the same normalization rules.
 */
object TranscriptMetrics {

    /**
     * Normalization for scoring: NFKC fold, Urdu diacritics/zero-width marks stripped,
     * Arabic letter variants unified to Pakistani Urdu forms, punctuation mapped to spaces,
     * lower-cased, whitespace collapsed. Mirrors `normalizeForScoring` in the prototype.
     */
    fun normalizeForScoring(input: String): String {
        var s = Normalizer.normalize(input, Normalizer.Form.NFKC)
        // Strip Arabic harakat, superscript alef, and zero-width directional marks.
        val sb = StringBuilder(s.length)
        for (ch in s) {
            val c = ch.code
            if (c in 0x064B..0x0652 || c == 0x0670 || c in 0x200C..0x200F) continue
            sb.append(ch)
        }
        s = sb.toString()
        // ي ى -> ی ; ك -> ک ; ه ۀ ة -> ہ
        s = s.replace('ي', 'ی').replace('ى', 'ی')
        s = s.replace('ك', 'ک')
        for (ch in charArrayOf('ه', 'ۀ', 'ة')) s = s.replace(ch, 'ہ')
        // Punctuation -> space (Urdu and Latin forms).
        val punctuation = "۔؟،؛!?.,;:\"'()[]«»-–—"
        val spaced = StringBuilder(s.length)
        for (ch in s) {
            spaced.append(if (ch in punctuation) ' ' else ch)
        }
        return spaced.toString().lowercase().split(Regex("\\s+")).filter { it.isNotBlank() }.joinToString(" ")
    }

    private fun <T> editDistance(a: List<T>, b: List<T>): Int {
        if (a.size < b.size) return editDistance(b, a)
        var prev = IntArray(b.size + 1) { it }
        val cur = IntArray(b.size + 1)
        for (i in 1..a.size) {
            cur[0] = i
            for (j in 1..b.size) {
                val substitution = prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = min(prev[j] + 1, min(cur[j - 1] + 1, substitution))
            }
            System.arraycopy(cur, 0, prev, 0, cur.size)
        }
        return prev[b.size]
    }

    data class Rate(val errors: Int, val total: Int) {
        val rate: Double get() = if (total > 0) errors.toDouble() / total else Double.NaN
    }

    /** Word error rate over [normalizeForScoring] tokens. */
    fun wer(reference: String, hypothesis: String): Rate {
        val r = normalizeForScoring(reference).split(' ').filter { it.isNotBlank() }
        val h = normalizeForScoring(hypothesis).split(' ').filter { it.isNotBlank() }
        return Rate(editDistance(r, h), r.size)
    }

    /** Character error rate over non-space characters of [normalizeForScoring]. */
    fun cer(reference: String, hypothesis: String): Rate {
        val r = normalizeForScoring(reference).replace(" ", "").toList()
        val h = normalizeForScoring(hypothesis).replace(" ", "").toList()
        return Rate(editDistance(r, h), r.size)
    }

    /**
     * Recall of Latin-script (English) reference words inside the hypothesis, matched as a bag
     * so duplicated loan-words cannot inflate the score.
     */
    fun englishRecall(reference: String, hypothesis: String): Rate {
        val engWords = normalizeForScoring(reference).split(' ').filter { it.isNotBlank() && LATIN_WORD.matches(it) }
        val bag = HashMap<String, Int>()
        normalizeForScoring(hypothesis).split(' ').filter { it.isNotBlank() }.forEach { w ->
            bag[w] = (bag[w] ?: 0) + 1
        }
        var hits = 0
        for (w in engWords) {
            val n = bag[w] ?: 0
            if (n > 0) {
                hits++
                bag[w] = n - 1
            }
        }
        return Rate(hits, engWords.size)
    }

    private val LATIN_WORD = Regex("^[a-z0-9']+$")
}
