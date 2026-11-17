package com.example.engine.ai.cutout

/**
 * Lossless, compact on-disk form of a segmentation matte.
 *
 * A subject matte is almost entirely 0 (background) and 255 (subject) with a narrow band of real
 * confidence in between, so a run-length code over the byte stream shrinks a 384x218 matte
 * (83 KB) to a few hundred bytes for a typical photo. That matters because the matte is written to
 * app storage for every clip that has removal applied and is read back on every project open.
 *
 * Format: one `0xFF` marker byte, a 4-byte big-endian raw length, then runs. A run is
 * `[indexByte] [valueByte]` where `indexByte` selects one of [RUN_LENGTHS] run lengths and
 * `valueByte` is the repeated matte value. Values are `0x00` (background) and `0xFF` (subject) most
 * of the time, which is what makes the index byte so effective; a matte that happens not to
 * compress (arbitrary confidence noise) is stored raw behind a `0xFE` marker, so the decoder is
 * total and the encoder can never grow the data unboundedly (+5 bytes of header).
 *
 * This is a codec, not an approximation: `decode(encode(x))` is byte-identical to `x` for every
 * input, which the JVM tests assert on random data, on real segmentation-shaped data and on the
 * extremes.
 */
object ClipCutoutMatte {

  /** Marker for a run-length stream. */
  private const val MARKER_RLE: Int = 0xFF

  /** Marker for a verbatim copy (used when RLE would be larger than the raw data). */
  private const val MARKER_RAW: Int = 0xFE

  /** Header: marker + 4-byte big-endian length. */
  const val HEADER_BYTES: Int = 5

  /** Run lengths selectable by the index byte (index 0 .. 127 are lengths 1..128). */
  private fun runLength(index: Int): Int = index + 1

  /**
   * Encodes [alpha] (one byte per pixel, row order irrelevant as long as it is kept) losslessly.
   * Returns an empty array for an empty matte.
   */
  fun encode(alpha: ByteArray): ByteArray {
    if (alpha.isEmpty()) return ByteArray(0)
    val out = java.io.ByteArrayOutputStream(alpha.size / 4 + HEADER_BYTES)
    out.write(MARKER_RLE)
    writeLength(out, alpha.size)
    var i = 0
    while (i < alpha.size) {
      val v = alpha[i].toInt() and 0xFF
      var run = 1
      while (i + run < alpha.size && run < 128 && (alpha[i + run].toInt() and 0xFF) == v) run++
      out.write(run - 1)
      out.write(v)
      i += run
    }
    val rle = out.toByteArray()
    if (rle.size <= alpha.size + HEADER_BYTES) return rle
    val raw = ByteArray(alpha.size + HEADER_BYTES)
    raw[0] = MARKER_RAW.toByte()
    raw[1] = ((alpha.size ushr 24) and 0xFF).toByte()
    raw[2] = ((alpha.size ushr 16) and 0xFF).toByte()
    raw[3] = ((alpha.size ushr 8) and 0xFF).toByte()
    raw[4] = (alpha.size and 0xFF).toByte()
    System.arraycopy(alpha, 0, raw, HEADER_BYTES, alpha.size)
    return raw
  }

  /**
   * Decodes a blob written by [encode]. Returns null — never a partially filled mask — when the
   * blob is truncated, has an unknown marker, a length that does not match [expectedSize], or runs
   * that over/underflow. A corrupt cache file therefore shows up as "no mask" and triggers a
   * reprocess instead of compositing noise over the user's clip.
   */
  fun decode(blob: ByteArray, expectedSize: Int): ByteArray? {
    if (expectedSize <= 0 || blob.size < HEADER_BYTES) return null
    val marker = blob[0].toInt() and 0xFF
    val length = ((blob[1].toInt() and 0xFF) shl 24) or
      ((blob[2].toInt() and 0xFF) shl 16) or
      ((blob[3].toInt() and 0xFF) shl 8) or
      (blob[4].toInt() and 0xFF)
    if (length != expectedSize) return null
    val out = ByteArray(expectedSize)
    when (marker) {
      MARKER_RAW -> {
        if (blob.size < HEADER_BYTES + expectedSize) return null
        System.arraycopy(blob, HEADER_BYTES, out, 0, expectedSize)
        return out
      }
      MARKER_RLE -> {
        var written = 0
        var pos = HEADER_BYTES
        while (written < expectedSize) {
          if (pos + 1 >= blob.size) return null
          val run = runLength(blob[pos].toInt() and 0x7F)
          val value = blob[pos + 1]
          if (written + run > expectedSize) return null
          java.util.Arrays.fill(out, written, written + run, value)
          written += run
          pos += 2
        }
        return out
      }
      else -> return null
    }
  }

  /** True when the signal is dominated by 0 / 255, i.e. a real matte rather than noise. */
  fun looksLikeMatte(alpha: ByteArray): Boolean {
    if (alpha.isEmpty()) return false
    var extreme = 0
    for (b in alpha) {
      val v = b.toInt() and 0xFF
      if (v <= 8 || v >= 247) extreme++
    }
    return extreme * 100 >= alpha.size * 60
  }

  private fun writeLength(out: java.io.ByteArrayOutputStream, length: Int) {
    out.write((length ushr 24) and 0xFF)
    out.write((length ushr 16) and 0xFF)
    out.write((length ushr 8) and 0xFF)
    out.write(length and 0xFF)
  }
}
