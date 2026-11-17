package com.example.engine.ai.cutout

/**
 * Compact text form of [ClipCutoutRecord], stored on the clip ([VideoClip.cutoutClip]) so the
 * persistent cutout saves, loads, undoes and redoes with the timeline.
 *
 * ```
 * v1|state|matteFileName|analysisWidth|analysisHeight|byteLength|magic|engineVersion|processedAtMs
 *  |attempts|modelId|modelVersion|sourceSignature|paramsSignature|failure
 * ```
 *
 * The MATTE PIXELS ARE NOT IN HERE. A project file must stay a document, not a bitmap archive: the
 * bytes live in app-managed storage ([ClipCutoutStore]) and this record only carries the reference
 * plus everything needed to decide whether that reference is still valid for the clip's current
 * source pixels and matte parameters. Every field is plain text (the failure message and the
 * signatures are URL-encoded so a separator inside them cannot corrupt the record), and unknown
 * trailing fields are ignored so a future version can add data without breaking older builds.
 *
 * Pure Kotlin (`java.net` only) so the JVM tests can pin the round trip.
 */
object ClipCutoutCodec {
  private const val PREFIX = "v1|"
  private const val SEP = "|"

  /** Encodes a record, or null for "nothing to store" (no matte and nothing to report). */
  fun encode(record: ClipCutoutRecord?): String? {
    if (record == null) return null
    if (record.state == CutoutProcessState.IDLE && record.matteFileName.isBlank()) return null
    return buildString {
      append(PREFIX)
      append(record.state.wireName).append(SEP)
      append(enc(record.clipId)).append(SEP)
      append(enc(record.matteFileName)).append(SEP)
      append(record.analysisWidth).append(SEP)
      append(record.analysisHeight).append(SEP)
      append(record.byteLength).append(SEP)
      append(enc(record.magic)).append(SEP)
      append(record.engineVersion).append(SEP)
      append(record.processedAtMs).append(SEP)
      append(record.attempts).append(SEP)
      append(enc(record.modelId)).append(SEP)
      append(enc(record.modelVersion)).append(SEP)
      append(enc(record.sourceSignature)).append(SEP)
      append(enc(record.paramsSignature)).append(SEP)
      append(enc(record.failure ?: ""))
    }
  }

  /** Decodes a stored record; null when the text is absent or not a record this build understands. */
  fun decode(text: String?): ClipCutoutRecord? {
    if (text.isNullOrBlank()) return null
    if (!text.startsWith(PREFIX)) return null
    val v = text.removePrefix(PREFIX).split(SEP)
    if (v.size < 15) return null
    fun n(i: Int, def: Int): Int = v.getOrNull(i)?.toIntOrNull() ?: def
    fun l(i: Int, def: Long): Long = v.getOrNull(i)?.toLongOrNull() ?: def
    return ClipCutoutRecord(
      clipId = dec(v.getOrNull(1)),
      matteFileName = dec(v.getOrNull(2)),
      analysisWidth = n(3, 0),
      analysisHeight = n(4, 0),
      byteLength = n(5, 0),
      magic = dec(v.getOrNull(6)),
      engineVersion = n(7, 0),
      processedAtMs = l(8, 0L),
      attempts = n(9, 0),
      modelId = dec(v.getOrNull(10)),
      modelVersion = dec(v.getOrNull(11)),
      sourceSignature = dec(v.getOrNull(12)),
      paramsSignature = dec(v.getOrNull(13)),
      failure = dec(v.getOrNull(14)).takeIf { it.isNotBlank() },
      state = CutoutProcessState.fromWire(v.getOrNull(0)),
    )
  }

  /**
   * Copies a record to a different clip id. Used by duplicate / split: the matte FILE is shared
   * (identical source pixels, immutable bytes) while the record object is a fresh immutable value, so
   * neither clip can mutate the other's processing state.
   */
  fun rehost(record: ClipCutoutRecord?, newClipId: String): ClipCutoutRecord? =
    record?.copy(clipId = newClipId)

  /** Stable identity used to decide "this matte was written for THAT clip". */
  fun matchesClip(record: ClipCutoutRecord?, clipId: String): Boolean =
    record != null && (record.clipId.isBlank() || record.clipId == clipId)

  private fun enc(value: String?): String {
    if (value.isNullOrEmpty()) return ""
    return runCatching { java.net.URLEncoder.encode(value, "UTF-8") }.getOrNull() ?: ""
  }

  private fun dec(value: String?): String {
    if (value.isNullOrEmpty()) return ""
    return runCatching { java.net.URLDecoder.decode(value, "UTF-8") }.getOrNull() ?: value
  }
}
