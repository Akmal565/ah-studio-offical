package com.ahstudio.captions.cache

import com.ahstudio.captions.recognition.RecognizedUtterance
import com.ahstudio.captions.recognition.RecognizedWord
import com.ahstudio.captions.recognition.SpeechRecognitionResult
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * Fast, R8-safe disk cache for speech recognition results keyed by
 * `(providerId, mediaUri, languageTag, startUs, endUs, translateToEnglish)`.
 *
 * CP-13: the cache is bounded. Long editing sessions used to accumulate per-window result files
 * forever (one file per recognized segment). Now:
 *  - **LRU cap** — at most [maxEntries] result files are kept; the least-recently-used files are
 *    deleted after each write. Recency is the file's last-modified stamp, bumped on every cache
 *    hit, so the order survives process restarts without an in-memory index.
 *  - **TTL** — entries older than [ttlMs] are expired on access and swept when the cache is
 *    created, so a stale result is never replayed after days of editing.
 */
class RecognitionCache(
  private val cacheDir: File,
  /** CP-13: maximum number of stored recognition results. */
  private val maxEntries: Int = 32,
  /** CP-13: age after which a cached result is considered stale. */
  private val ttlMs: Long = DEFAULT_TTL_MS,
) {
  // MUST precede the init block: init calls sweepExpired(), which synchronizes on this lock.
  // Declared after init, lock was still null there and every construction crashed with
  // "Cannot enter synchronized block because <local1> is null" (regression caught by
  // OfflineAutoCaptionsLogicTest).
  private val lock = Any()

  init {
    cacheDir.mkdirs()
    sweepExpired()
  }

  private fun key(
    uri: android.net.Uri,
    languageTag: String,
    providerId: String,
    startUs: Long = 0L,
    endUs: Long = Long.MAX_VALUE,
    translateToEnglish: Boolean = false,
  ): String {
    val md = MessageDigest.getInstance("SHA-256")
    md.update("asr-policy-small-packed-islands-v2:".toByteArray(Charsets.UTF_8))
    md.update(providerId.toByteArray(Charsets.UTF_8))
    md.update(byteArrayOf(0))
    md.update(uri.toString().toByteArray(Charsets.UTF_8))
    md.update(byteArrayOf(0))
    md.update(languageTag.lowercase().toByteArray(Charsets.UTF_8))
    md.update(byteArrayOf(0))
    md.update("$startUs:$endUs:$translateToEnglish".toByteArray(Charsets.UTF_8))
    return md.digest().joinToString("") { "%02x".format(it) } + ".rc1"
  }

  fun get(
    uri: android.net.Uri,
    languageTag: String,
    providerId: String,
    startUs: Long = 0L,
    endUs: Long = Long.MAX_VALUE,
    translateToEnglish: Boolean = false,
  ): SpeechRecognitionResult? {
    val f = File(cacheDir, key(uri, languageTag, providerId, startUs, endUs, translateToEnglish))
    if (!f.exists() || f.length() == 0L) return null
    // CP-13: TTL expiry — a result older than the bound is deleted instead of replayed.
    if (ttlMs > 0L && isExpired(f.lastModified(), System.currentTimeMillis())) {
      runCatching { f.delete() }
      return null
    }
    // CP-13: LRU recency bump — a hit is what makes this entry worth keeping.
    runCatching { f.setLastModified(System.currentTimeMillis()) }
    return runCatching {
      DataInputStream(BufferedInputStream(FileInputStream(f))).use { inp ->
        if (inp.readInt() != MAGIC_V1) return null
        val storedProviderId = inp.readUTF()
        if (storedProviderId != providerId) return null
        val lang = inp.readUTF()
        val uttCount = inp.readInt()
        require(uttCount in 0..100_000)
        val utterances = ArrayList<RecognizedUtterance>(uttCount)
        repeat(uttCount) {
          val text = inp.readUTF()
          val uStart = inp.readLong()
          val uEnd = inp.readLong()
          val wordCount = inp.readInt()
          val words: List<RecognizedWord>? = if (wordCount < 0) {
            null
          } else {
            require(wordCount <= 100_000)
            val list = ArrayList<RecognizedWord>(wordCount)
            repeat(wordCount) {
              list += RecognizedWord(
                text = inp.readUTF(),
                startUs = inp.readLong(),
                endUs = inp.readLong(),
                confidence = inp.readFloat()
              )
            }
            list
          }
          utterances += RecognizedUtterance(
            text = text,
            startUs = uStart,
            endUs = uEnd,
            words = words
          )
        }
        SpeechRecognitionResult(
          providerId = storedProviderId,
          languageTag = lang,
          utterances = utterances
        )
      }
    }.getOrNull()
  }

  fun put(
    uri: android.net.Uri,
    languageTag: String,
    result: SpeechRecognitionResult,
    startUs: Long = 0L,
    endUs: Long = Long.MAX_VALUE,
    translateToEnglish: Boolean = false,
  ) {
    if (result.utterances.isEmpty()) return
    val f = File(cacheDir, key(uri, languageTag, result.providerId, startUs, endUs, translateToEnglish))
    runCatching {
      DataOutputStream(BufferedOutputStream(FileOutputStream(f))).use { out ->
        out.writeInt(MAGIC_V1)
        out.writeUTF(result.providerId)
        out.writeUTF(result.languageTag)
        out.writeInt(result.utterances.size)
        for (utt in result.utterances) {
          out.writeUTF(utt.text)
          out.writeLong(utt.startUs)
          out.writeLong(utt.endUs)
          val words = utt.words
          if (words == null) {
            out.writeInt(-1)
          } else {
            out.writeInt(words.size)
            for (w in words) {
              out.writeUTF(w.text)
              out.writeLong(w.startUs)
              out.writeLong(w.endUs)
              out.writeFloat(w.confidence)
            }
          }
        }
      }
    }
    evictBeyondCap()
  }

  /** CP-13: deletes the least-recently-used result files until at most [maxEntries] remain. */
  private fun evictBeyondCap() {
    synchronized(lock) {
      val files = cacheDir.listFiles { file -> file.isFile && file.name.endsWith(".rc1") } ?: return
      if (files.size <= maxEntries) return
      files.sortedBy { it.lastModified() }
        .take(files.size - maxEntries)
        .forEach { stale -> runCatching { stale.delete() } }
    }
  }

  /** CP-13: startup sweep of entries older than [ttlMs]. */
  private fun sweepExpired() {
    if (ttlMs <= 0L) return
    synchronized(lock) {
      val now = System.currentTimeMillis()
      cacheDir.listFiles { file -> file.isFile && file.name.endsWith(".rc1") }
        ?.forEach { file ->
          if (isExpired(file.lastModified(), now)) runCatching { file.delete() }
        }
    }
  }

  private fun isExpired(storedAtMs: Long, nowMs: Long): Boolean = nowMs - storedAtMs > ttlMs

  private companion object {
    const val MAGIC_V1 = 0x41485231 // "AHR1"

    /** CP-13: one week — results older than this are re-recognized rather than replayed. */
    const val DEFAULT_TTL_MS = 7L * 24L * 60L * 60L * 1000L
  }
}
