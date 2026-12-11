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
 */
class RecognitionCache(private val cacheDir: File) {
  init {
    cacheDir.mkdirs()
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
  }

  private companion object {
    const val MAGIC_V1 = 0x41485231 // "AHR1"
  }
}
