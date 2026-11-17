package com.ahstudio.captions.transcript

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Robust parser for the Gemini transcription response.
 *
 * The model is asked for a strict JSON array of caption objects, but real responses drift:
 * the array can arrive inside markdown fences, behind a short prose sentence, or wrapped in
 * an object such as {"captions": [...]}. Numbers may arrive as 1234 or 1234.5 - the old
 * org.json getLong() path threw on the latter and killed the whole run. This parser is a
 * pure function (no Android classes) so it is directly unit-testable, and it never throws
 * on well-formed model output: it degrades to skipping malformed items instead.
 */
object GeminiTranscriptParser {

  data class ParsedWord(val word: String, val startMs: Long, val durationMs: Long)

  data class ParsedCaption(
    val text: String,
    val startMs: Long,
    val durationMs: Long,
    val words: List<ParsedWord>,
  )

  private val json = Json { isLenient = true; ignoreUnknownKeys = true }

  /**
   * Pulls the caption JSON array out of a raw model response:
   *  1. strip markdown code fences,
   *  2. if a JSON object wraps the array under any key ("captions", "segments", "data", ...),
   *     lift the first array-valued member,
   *  3. otherwise take the first balanced [...] block in the text,
   *  4. return null when no array is present (caller reports an honest parse failure).
   */
  fun extractJsonArrayBlock(response: String): String? {
    var cleaned = response.trim()
    cleaned = cleaned.replace("```json", "```")
    if (cleaned.contains("```")) {
      val parts = cleaned.split("```")
      // The fenced block (first non-empty part between fences) is the most likely payload.
      cleaned = parts.firstOrNull { it.isNotBlank() && it.contains('[') } ?: cleaned
    }
    cleaned = cleaned.trim()

    // Object wrapper: {"captions": [...]} / {"segments": [...]}
    if (cleaned.startsWith("{")) {
      val obj = runCatching { json.parseToJsonElement(cleaned) }.getOrNull() as? JsonObject
      if (obj != null) {
        val arrayMember = obj.values.filterIsInstance<JsonArray>().firstOrNull()
        if (arrayMember != null) return arrayMember.toString()
      }
    }

    // First balanced [ ... ] block.
    val start = cleaned.indexOf('[')
    if (start < 0) return null
    var depth = 0
    var inString = false
    var escaped = false
    for (i in start until cleaned.length) {
      val c = cleaned[i]
      if (inString) {
        when {
          escaped -> escaped = false
          c == '\\' -> escaped = true
          c == '"' -> inString = false
        }
        continue
      }
      when (c) {
        '"' -> inString = true
        '[' -> depth++
        ']' -> {
          depth--
          if (depth == 0) return cleaned.substring(start, i + 1)
        }
      }
    }
    return null
  }

  /** Parses the array text into captions, skipping items that carry no usable text. */
  fun parseTranscriptArray(arrayJson: String): List<ParsedCaption> {
    val element = runCatching { json.parseToJsonElement(arrayJson) }.getOrNull()
    val array = element as? JsonArray ?: return emptyList()
    val out = ArrayList<ParsedCaption>(array.size)
    for (item in array) {
      val obj = item as? JsonObject ?: continue
      // One malformed item must not kill the whole transcription - skip it.
      val parsedItem = runCatching { parseCaptionItem(obj) }.getOrNull() ?: continue
      out += parsedItem
    }
    return out
  }

  private fun parseCaptionItem(obj: JsonObject): ParsedCaption {
    val text = obj["text"]?.jsonPrimitive?.content?.trim().orEmpty()
    if (text.isEmpty()) throw IllegalArgumentException("caption item without text")
    val startMs = numberField(obj, "startMs", "start_ms", "start", "startSeconds") ?: 0.0
    // "endMs"/"end" is an absolute end, not a duration - convert when present.
    val endMs = numberField(obj, "endMs", "end_ms")
    val durMs = endMs
      ?: numberField(obj, "durationMs", "duration_ms", "duration", "durationSeconds")
      ?: 0.0
    val durMsRaw = if (endMs != null) (endMs - startMs) else durMs
    val words = ArrayList<ParsedWord>()
    val wordsEl = obj["words"] as? JsonArray
    if (wordsEl != null) {
      for (w in wordsEl) {
        val wObj = w as? JsonObject ?: continue
        val token = wObj["word"]?.jsonPrimitive?.content?.trim()
          ?: wObj["text"]?.jsonPrimitive?.content?.trim()
          ?: continue
        if (token.isEmpty()) continue
        val wStart = numberField(wObj, "startMs", "start_ms", "start") ?: 0.0
        val wDur = numberField(wObj, "durationMs", "duration_ms", "duration") ?: 300.0
        words += ParsedWord(token, wStart.toLong().coerceAtLeast(0L), wDur.toLong().coerceAtLeast(50L))
      }
    }
    // "startSeconds"-style fields are seconds, not ms - detect by unit hint.
    val unitIsSeconds = obj.keys.any { it.contains("Second", ignoreCase = true) }
    val startMsFinal = if (unitIsSeconds) (startMs * 1000.0).toLong() else startMs.toLong()
    val durMsFinal = if (unitIsSeconds) (durMsRaw * 1000.0).toLong() else durMsRaw.toLong()
    val wordsFinal = if (words.isNotEmpty()) words else {
      // No word timings in the response - distribute evenly across the text tokens so the
      // highlight-word renderer still has per-word data (same contract as before).
      val tokens = text.split(Regex("\\s+")).filter { it.isNotBlank() }
      if (tokens.isEmpty()) words
      else {
        val wDur = (durMsFinal.coerceAtLeast(tokens.size * 50L) / tokens.size).coerceAtLeast(50L)
        tokens.mapIndexed { idx, token -> ParsedWord(token, idx * wDur, wDur) }
      }
    }
    return ParsedCaption(
      text = text,
      startMs = startMsFinal.coerceAtLeast(0L),
      durationMs = durMsFinal.coerceAtLeast(150L),
      words = wordsFinal,
    )
  }

  /** Reads a numeric field under any of the candidate keys; returns null when absent/unparsable. */
  private fun numberField(obj: JsonObject, vararg keys: String): Double? {
    for (key in keys) {
      val el: JsonElement = obj[key] ?: continue
      val prim = runCatching { el as? JsonPrimitive ?: el.jsonPrimitive }.getOrNull() ?: continue
      prim.doubleOrNull?.let { return it }
      runCatching { prim.content.toDoubleOrNull() }.getOrNull()?.let { return it }
    }
    return null
  }
}
