package com.example.engine.audio

import java.io.File
import java.io.RandomAccessFile

/**
 * Duration of a PCM WAV file from its fmt and data chunks.
 * Returns null when the file is not a readable WAVE, so callers do not invent a length.
 */
object WavDuration {

  fun durationMs(file: File): Long? {
    if (!file.isFile || file.length() < 44L) return null
    return try {
      RandomAccessFile(file, "r").use { raf ->
        val header = ByteArray(minOf(file.length(), 65536L).toInt())
        // RandomAccessFile.read() may return fewer bytes than requested in a single call even
        // though the file is longer, which made the header parse fail spuriously; readFully()
        // loops until the buffer is filled.
        raf.readFully(header)
        val parsed = parse(header, header.size) ?: return null
        // Streamed/truncated WAVs declare 0xFFFFFFFF ("unknown size") or a data chunk larger
        // than the file actually is. The duration must come from the bytes that really exist,
        // never from the marker value (the old code produced multi-hour phantom durations).
        val realDataBytes = file.length() - parsed.dataBodyOffset
        val dataBytes = if (!parsed.dataSizeKnown || parsed.dataBytes > realDataBytes) realDataBytes else parsed.dataBytes
        if (parsed.byteRate <= 0 || dataBytes <= 0L) null else dataBytes * 1000L / parsed.byteRate
      }
    } catch (_: Throwable) {
      null
    }
  }

  fun durationMs(bytes: ByteArray, length: Int = bytes.size): Long? {
    if (length < 44 || bytes.size < length) return null
    val parsed = parse(bytes, length) ?: return null
    // Byte arrays carry no file length, so an "unknown size" data chunk cannot be measured —
    // return null (no invented duration) instead of trusting the 0xFFFFFFFF marker.
    if (!parsed.dataSizeKnown) return null
    if (parsed.byteRate <= 0 || parsed.dataBytes <= 0L) return null
    return parsed.dataBytes * 1000L / parsed.byteRate
  }

  private data class WavChunks(
    val byteRate: Int,
    val dataBytes: Long,
    val dataBodyOffset: Long,
    val dataSizeKnown: Boolean
  )

  private fun parse(bytes: ByteArray, length: Int): WavChunks? {
    if (tag(bytes, 0) != "RIFF" || tag(bytes, 8) != "WAVE") return null
    var offset = 12
    var byteRate = 0
    var dataBytes = 0L
    var dataBodyOffset = -1L
    var dataSizeKnown = true
    while (offset + 8 <= length) {
      val id = tag(bytes, offset)
      val size = u32(bytes, offset + 4)
      val body = offset + 8
      if (id == "fmt " && body + 16 <= length) {
        byteRate = u32(bytes, body + 8).toInt()
      } else if (id == "data") {
        dataBytes = size
        dataBodyOffset = body.toLong()
        // 0xFFFFFFFF is the RIFF "unknown size" marker used by streamed WAVs.
        dataSizeKnown = size != 0xFFFFFFFFL
        break
      }
      val step = size + if (size % 2L == 1L) 1L else 0L
      val next = body.toLong() + step
      if (next <= offset || next > length) break
      offset = next.toInt()
    }
    if (dataBodyOffset < 0) return null
    return WavChunks(byteRate, dataBytes, dataBodyOffset, dataSizeKnown)
  }

  private fun tag(bytes: ByteArray, offset: Int): String =
    String(bytes, offset, 4, Charsets.US_ASCII)

  private fun u32(bytes: ByteArray, offset: Int): Long {
    val b0 = bytes[offset].toLong() and 0xff
    val b1 = bytes[offset + 1].toLong() and 0xff
    val b2 = bytes[offset + 2].toLong() and 0xff
    val b3 = bytes[offset + 3].toLong() and 0xff
    return b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
  }
}
