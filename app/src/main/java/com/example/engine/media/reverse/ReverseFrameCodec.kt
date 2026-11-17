package com.example.engine.media.reverse

import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import android.media.MediaCodecInfo
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.Locale

/**
 * YUV plumbing shared by the decode (Image -> NV21 -> JPEG) and the encode
 * (JPEG -> Bitmap -> YUV -> MediaCodec input) sides of a reversal.
 *
 * The intermediate frames never leave the 8-bit 4:2:0 domain: no RGB conversion is involved until
 * a player decodes the output file, which is what keeps this path fast enough to run on device
 * without FFmpeg or native code.
 */
internal object ReverseFrameCodec {

  /** `COLOR_FormatYUV420Flexible` (the API constant exists from 21, this keeps it greppable). */
  val COLOR_FLEXIBLE = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible

  /** NV12 / semi planar: Y plane followed by interleaved U,V. */
  val COLOR_SEMI_PLANAR = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar

  /** I420 / planar: Y, then U, then V planes. */
  val COLOR_PLANAR = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar

  /**
   * Converts a decoded `YUV_420_888` [image] into an NV21 byte array (what [YuvImage] needs to
   * write a JPEG). Row and pixel strides of every plane are honoured, because hardware decoders
   * pad the luma rows (e.g. 1088 rows for a 1080-row picture).
   */
  fun nv21From(image: Image): ByteArray {
    // YUV 4:2:0 needs even dimensions; decoders may report an odd padded width.
    val width = image.width - (image.width % 2)
    val height = image.height - (image.height % 2)
    val nv21 = ByteArray(width * height * 3 / 2)
    val yPlane = image.planes[0]
    val uPlane = image.planes[1]
    val vPlane = image.planes[2]
    val yBuf = yPlane.buffer.duplicate().apply { clear() }
    val uBuf = uPlane.buffer.duplicate().apply { clear() }
    val vBuf = vPlane.buffer.duplicate().apply { clear() }

    val yRowStride = yPlane.rowStride
    val yPixelStride = yPlane.pixelStride
    var out = 0
    for (row in 0 until height) {
      val rowStart = row * yRowStride
      if (yPixelStride == 1) {
        val end = rowStart + width
        if (end <= yBuf.capacity()) {
          val dup = yBuf.duplicate()
          dup.position(rowStart)
          dup.get(nv21, out, width)
        } else {
          for (col in 0 until width) nv21[out + col] = yBuf.get(rowStart + col)
        }
        out += width
      } else {
        for (col in 0 until width) {
          nv21[out++] = yBuf.get(rowStart + col * yPixelStride)
        }
      }
    }

    val chromaRowStride = uPlane.rowStride
    val chromaPixelStride = uPlane.pixelStride
    val chromaWidth = width / 2
    val chromaHeight = height / 2
    for (row in 0 until chromaHeight) {
      var idx = width * height + row * width
      val rowStart = row * chromaRowStride
      for (col in 0 until chromaWidth) {
        val offset = rowStart + col * chromaPixelStride
        val u = if (offset < uBuf.capacity()) uBuf.get(offset) else 128.toByte()
        val v = if (offset < vBuf.capacity()) vBuf.get(offset) else 128.toByte()
        nv21[idx++] = v
        nv21[idx++] = u
      }
    }
    return nv21
  }

  /** Compresses one NV21 picture into [out] as a JPEG at [quality]. */
  fun compressJpeg(nv21: ByteArray, width: Int, height: Int, quality: Int, out: OutputStream) {
    val yuv = YuvImage(nv21, ImageFormat.NV21, width, height, null)
    yuv.compressToJpeg(Rect(0, 0, width, height), quality, out)
  }

  /**
   * Compresses one NV21 picture into [out] as a LOSSLESS PNG.
   *
   * Used by the lossless intermediate tier ([ReverseFrameStorage.PNG]) when the clip is too large
   * for raw YUV on this device: the picture is expanded to ARGB once, PNG-compressed, and decoded
   * back with `BitmapFactory` (also lossless) during the reverse pass.
   */
  fun compressPng(nv21: ByteArray, width: Int, height: Int, out: OutputStream) {
    val bitmap = bitmapFromNv21(nv21, width, height)
    try {
      bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
    } finally {
      bitmap.recycle()
    }
  }

  /** ARGB bitmap of an NV21 picture (BT.601 studio swing). Only used by the PNG intermediate tier. */
  fun bitmapFromNv21(nv21: ByteArray, width: Int, height: Int): Bitmap {
    val pixels = IntArray(width * height)
    val ySize = width * height
    val chromaSize = ySize / 4
    for (row in 0 until height) {
      val chromaRow = (row / 2) * (width / 2)
      for (col in 0 until width) {
        val y = (nv21[row * width + col].toInt() and 0xFF)
        val chromaIndex = chromaRow + col / 2
        val v = if (chromaIndex < chromaSize) (nv21[ySize + chromaIndex * 2].toInt() and 0xFF) else 128
        val u = if (chromaIndex < chromaSize) (nv21[ySize + chromaIndex * 2 + 1].toInt() and 0xFF) else 128
        val c = (y - 16).coerceAtLeast(0)
        val d = u - 128
        val e = v - 128
        val r = ((298 * c + 409 * e + 128) shr 8).coerceIn(0, 255)
        val g = ((298 * c - 100 * d - 208 * e + 128) shr 8).coerceIn(0, 255)
        val b = ((298 * c + 516 * d + 128) shr 8).coerceIn(0, 255)
        pixels[row * width + col] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
      }
    }
    return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
  }

  /**
   * Writes an NV21 picture straight into a flexible-YUV codec input [image].
   *
   * This is the lossless encode path of the raw intermediate tier: no bitmap, no colour conversion,
   * the decoder's own samples go back out to the encoder.
   */
  fun fillImageFromNv21(image: Image, nv21: ByteArray, width: Int, height: Int) {
    val yPlane = image.planes[0]
    val uPlane = image.planes[1]
    val vPlane = image.planes[2]
    val yBuf = yPlane.buffer.duplicate().apply { clear() }
    val uBuf = uPlane.buffer.duplicate().apply { clear() }
    val vBuf = vPlane.buffer.duplicate().apply { clear() }
    val yRowStride = yPlane.rowStride
    val yPixelStride = yPlane.pixelStride
    val uvRowStride = uPlane.rowStride
    val uvPixelStride = uPlane.pixelStride
    val ySize = width * height

    for (row in 0 until height) {
      val rowStart = row * yRowStride
      val srcRow = row * width
      for (col in 0 until width) {
        val idx = rowStart + col * yPixelStride
        if (idx < yBuf.capacity()) yBuf.put(idx, nv21[srcRow + col])
      }
    }

    val chromaWidth = width / 2
    val chromaHeight = height / 2
    for (row in 0 until chromaHeight) {
      val rowStart = row * uvRowStride
      val srcRow = ySize + row * (chromaWidth * 2)
      for (col in 0 until chromaWidth) {
        val v = nv21[srcRow + col * 2]
        val u = nv21[srcRow + col * 2 + 1]
        val idx = rowStart + col * uvPixelStride
        if (idx < uBuf.capacity()) uBuf.put(idx, u)
        if (idx < vBuf.capacity()) vBuf.put(idx, v)
      }
    }
  }

  /**
   * Writes an NV21 picture into a plain codec input [buffer] (byte-buffer encoders that do not
   * expose a flexible YUV image), matching the store's own 4:2:0 layout.
   */
  fun fillBufferFromNv21(
    buffer: ByteBuffer,
    nv21: ByteArray,
    width: Int,
    height: Int,
    colorFormat: Int
  ) {
    buffer.clear()
    val needed = width * height * 3 / 2
    if (buffer.capacity() < needed) {
      throw ReverseException(
        "The video encoder's input buffer is too small (${buffer.capacity()} bytes for ${width}x$height).",
        retryable = true,
        code = ReverseErrorCode.UNSUPPORTED_COLOR_FORMAT
      )
    }
    val ySize = width * height
    val chromaSize = ySize / 4
    val u = ByteArray(chromaSize)
    val v = ByteArray(chromaSize)
    for (i in 0 until chromaSize) {
      val base = ySize + i * 2
      v[i] = if (base < nv21.size) nv21[base] else 128.toByte()
      u[i] = if (base + 1 < nv21.size) nv21[base + 1] else 128.toByte()
    }
    buffer.put(nv21, 0, ySize)
    when (colorFormat) {
      COLOR_PLANAR -> {
        buffer.put(u)
        buffer.put(v)
      }
      else -> {
        // NV12: interleaved U,V (semi planar, U first).
        val interleaved = ByteArray(chromaSize * 2)
        for (i in 0 until chromaSize) {
          interleaved[i * 2] = u[i]
          interleaved[i * 2 + 1] = v[i]
        }
        buffer.put(interleaved)
      }
    }
    buffer.position(0)
    buffer.limit(needed)
  }

  /**
   * Writes [pixels] (ARGB ints, `width * height`) into a codec input [image] (`YUV_420_888`).
   * BT.601 limited range, 4:2:0 - the representation a `COLOR_FormatYUV420Flexible` encoder expects.
   */
  fun fillImage(image: Image, pixels: IntArray, width: Int, height: Int) {
    val yPlane = image.planes[0]
    val uPlane = image.planes[1]
    val vPlane = image.planes[2]
    val yBuf = yPlane.buffer.duplicate().apply { clear() }
    val uBuf = uPlane.buffer.duplicate().apply { clear() }
    val vBuf = vPlane.buffer.duplicate().apply { clear() }
    val yRowStride = yPlane.rowStride
    val yPixelStride = yPlane.pixelStride
    val uvRowStride = uPlane.rowStride
    val uvPixelStride = uPlane.pixelStride

    for (row in 0 until height) {
      val rowStart = row * yRowStride
      val srcRow = row * width
      for (col in 0 until width) {
        val p = pixels[srcRow + col]
        val r = (p shr 16) and 0xFF
        val g = (p shr 8) and 0xFF
        val b = p and 0xFF
        val y = (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).coerceIn(0, 255)
        val idx = rowStart + col * yPixelStride
        if (idx < yBuf.capacity()) yBuf.put(idx, y.toByte())
      }
    }

    val chromaWidth = width / 2
    val chromaHeight = height / 2
    for (row in 0 until chromaHeight) {
      val rowStart = row * uvRowStride
      val srcRow = row * 2 * width
      val srcRowNext = (row * 2 + 1).coerceAtMost(height - 1) * width
      for (col in 0 until chromaWidth) {
        val c0 = col * 2
        val c1 = (col * 2 + 1).coerceAtMost(width - 1)
        var rSum = 0
        var gSum = 0
        var bSum = 0
        for (k in 0 until 4) {
          val p = when (k) {
            0 -> pixels[srcRow + c0]
            1 -> pixels[srcRow + c1]
            2 -> pixels[srcRowNext + c0]
            else -> pixels[srcRowNext + c1]
          }
          rSum += (p shr 16) and 0xFF
          gSum += (p shr 8) and 0xFF
          bSum += p and 0xFF
        }
        val r = rSum / 4
        val g = gSum / 4
        val b = bSum / 4
        val u = (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).coerceIn(0, 255)
        val v = (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).coerceIn(0, 255)
        val idx = rowStart + col * uvPixelStride
        if (idx < uBuf.capacity()) uBuf.put(idx, u.toByte())
        if (idx < vBuf.capacity()) vBuf.put(idx, v.toByte())
      }
    }
  }

  /**
   * Writes [pixels] into a plain codec input [buffer] for the byte-buffer color formats, used when
   * the chosen encoder does not expose a flexible YUV `Image` (older / vendor encoders).
   */
  fun fillBuffer(
    buffer: ByteBuffer,
    pixels: IntArray,
    width: Int,
    height: Int,
    colorFormat: Int
  ) {
    buffer.clear()
    val needed = when (colorFormat) {
      COLOR_PLANAR, COLOR_SEMI_PLANAR -> width * height * 3 / 2
      else -> width * height * 3 / 2
    }
    if (buffer.capacity() < needed) {
      throw ReverseException(
        "The video encoder's input buffer is too small (${buffer.capacity()} bytes for ${width}x$height).",
        retryable = true
      )
    }
    val y = ByteArray(width * height)
    val u = ByteArray(width * height / 4)
    val v = ByteArray(width * height / 4)
    for (row in 0 until height) {
      val srcRow = row * width
      val dstRow = row * width
      for (col in 0 until width) {
        val p = pixels[srcRow + col]
        val r = (p shr 16) and 0xFF
        val g = (p shr 8) and 0xFF
        val b = p and 0xFF
        y[dstRow + col] = ((((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).coerceIn(0, 255)).toByte()
      }
    }
    val chromaWidth = width / 2
    val chromaHeight = height / 2
    for (row in 0 until chromaHeight) {
      val srcRow = row * 2 * width
      val srcRowNext = (row * 2 + 1).coerceAtMost(height - 1) * width
      for (col in 0 until chromaWidth) {
        val c0 = col * 2
        val c1 = (col * 2 + 1).coerceAtMost(width - 1)
        var rSum = 0
        var gSum = 0
        var bSum = 0
        for (k in 0 until 4) {
          val p = when (k) {
            0 -> pixels[srcRow + c0]
            1 -> pixels[srcRow + c1]
            2 -> pixels[srcRowNext + c0]
            else -> pixels[srcRowNext + c1]
          }
          rSum += (p shr 16) and 0xFF
          gSum += (p shr 8) and 0xFF
          bSum += p and 0xFF
        }
        val r = rSum / 4
        val g = gSum / 4
        val b = bSum / 4
        val idx = row * chromaWidth + col
        u[idx] = ((((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).coerceIn(0, 255)).toByte()
        v[idx] = ((((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).coerceIn(0, 255)).toByte()
      }
    }
    buffer.put(y)
    when (colorFormat) {
      COLOR_PLANAR -> {
        buffer.put(u)
        buffer.put(v)
      }
      else -> {
        // NV12: interleaved U,V (semi planar, U first).
        val interleaved = ByteArray(u.size * 2)
        for (i in u.indices) {
          interleaved[i * 2] = u[i]
          interleaved[i * 2 + 1] = v[i]
        }
        buffer.put(interleaved)
      }
    }
    buffer.position(0)
    buffer.limit(needed)
  }
}

/**
 * Disk-backed frame store for one reversal.
 *
 * Every decoded picture is written to a private cache directory and read back in REVERSE order
 * during the encode pass, so a long clip never has to be held in RAM: peak memory is one decoded
 * frame (plus the codec's own buffers) regardless of clip length or resolution.
 *
 * Three tiers (see [ReverseFrameStorage]):
 *  - [ReverseFrameStorage.RAW_YUV420] - the decoder's own NV21 bytes appended to one `frames.yuv`
 *    file with a small in-memory index. Lossless, no image encode at all;
 *  - [ReverseFrameStorage.PNG] - lossless PNG per frame;
 *  - [ReverseFrameStorage.JPEG] - lossy fallback with an explicit quality, only used when neither
 *    lossless tier fits the device's free space (the caller reports that to the user).
 */
internal class ReverseFrameStore(
  private val dir: File,
  private val width: Int,
  private val height: Int,
  val storage: ReverseFrameStorage = ReverseFrameStorage.JPEG,
  /** JPEG quality; the lossless tiers ignore it. */
  val quality: Int = 92
) {
  private val files = ArrayList<File>()
  private val rawOffsets = ArrayList<Long>()
  private val rawLengths = ArrayList<Int>()
  private val ptsUs = ArrayList<Long>(1024)
  private var bytesWritten = 0L
  private var pendingFile: File? = null
  private var pendingStream: OutputStream? = null
  private var rawFile: File? = null
  private var rawWriter: OutputStream? = null
  private var rawReader: java.io.RandomAccessFile? = null

  private val isRaw: Boolean get() = storage == ReverseFrameStorage.RAW_YUV420

  val count: Int get() = if (isRaw) rawOffsets.size else files.size
  val totalBytes: Long get() = bytesWritten

  init {
    if (!dir.exists() && !dir.mkdirs()) {
      throw ReverseException(
        "Could not create the temporary frame directory ${dir.absolutePath} (${storage.label}).",
        retryable = true,
        code = ReverseErrorCode.STORAGE_FULL
      )
    }
  }

  /**
   * Appends one decoded picture for the raw tier. [nv21] must be `width * height * 3 / 2` bytes.
   */
  fun appendRaw(nv21: ByteArray, presentationTimeUs: Long) {
    check(isRaw) { "appendRaw is only valid for the raw tier (this store is ${storage.label})" }
    val file = rawFile ?: File(dir, "frames.yuv").also {
      rawFile = it
      rawWriter = java.io.BufferedOutputStream(FileOutputStream(it), 1 shl 20)
    }
    val writer = rawWriter ?: throw IllegalStateException("raw frame writer is closed")
    try {
      writer.write(nv21)
    } catch (e: java.io.IOException) {
      throw ReverseException(
        "Writing the temporary frame ${rawOffsets.size} failed: the device is out of storage.",
        e,
        retryable = false,
        code = ReverseErrorCode.STORAGE_FULL
      )
    }
    rawOffsets.add(bytesWritten)
    rawLengths.add(nv21.size)
    ptsUs.add(presentationTimeUs)
    bytesWritten += nv21.size
    if (bytesWritten > file.length() + (1 shl 20)) {
      // Keep the estimate honest for the log line even though the stream is buffered.
      runCatching { writer.flush() }
    }
  }

  /** Stream that receives the next image-tier frame. Call [finishFrame] when it is written. */
  fun beginFrame(index: Int): OutputStream {
    check(!isRaw) { "beginFrame is not used by the raw tier" }
    val extension = if (storage == ReverseFrameStorage.PNG) "png" else "jpg"
    val file = File(dir, String.format(Locale.US, "f_%06d.%s", index, extension))
    return FileOutputStream(file).also { stream ->
      pendingFile = file
      pendingStream = stream
    }
  }

  /** Commits the frame opened by [beginFrame]. Returns its size in bytes. */
  fun finishFrame(presentationTimeUs: Long): Long {
    val stream = pendingStream ?: throw IllegalStateException("finishFrame without beginFrame")
    val file = pendingFile ?: throw IllegalStateException("finishFrame without beginFrame")
    runCatching { stream.flush() }
    runCatching { stream.close() }
    pendingStream = null
    pendingFile = null
    if (!file.isFile || file.length() <= 0L) {
      throw ReverseException(
        "The intermediate frame ${file.name} was not written (the device may be out of storage).",
        retryable = false,
        code = ReverseErrorCode.STORAGE_FULL
      )
    }
    files.add(file)
    ptsUs.add(presentationTimeUs)
    bytesWritten += file.length()
    return file.length()
  }

  fun presentationTimesUs(): LongArray = ptsUs.toLongArray()

  /** Image file of the frame at [reverseIndex] (0 = the LAST decoded frame). Image tiers only. */
  fun frameFile(reverseIndex: Int): File {
    check(!isRaw) { "the raw tier stores no per-frame files" }
    val sourceIndex = files.size - 1 - reverseIndex
    if (sourceIndex < 0 || sourceIndex >= files.size) {
      throw IllegalStateException("frame index $reverseIndex out of range (${files.size} frames)")
    }
    return files[sourceIndex]
  }

  /** Raw picture bytes of the frame at [reverseIndex] (0 = the LAST decoded frame). Raw tier only. */
  fun rawFrame(reverseIndex: Int): ByteArray {
    check(isRaw) { "rawFrame is only valid for the raw tier (this store is ${storage.label})" }
    val sourceIndex = rawOffsets.size - 1 - reverseIndex
    if (sourceIndex < 0 || sourceIndex >= rawOffsets.size) {
      throw IllegalStateException("frame index $reverseIndex out of range (${rawOffsets.size} frames)")
    }
    val file = rawFile ?: throw IllegalStateException("no raw frame file was written")
    closeRawWriter()
    val reader = rawReader ?: java.io.RandomAccessFile(file, "r").also { rawReader = it }
    val bytes = ByteArray(rawLengths[sourceIndex])
    try {
      reader.seek(rawOffsets[sourceIndex])
      reader.readFully(bytes)
    } catch (e: java.io.IOException) {
      throw ReverseException(
        "Reading back the temporary frame $sourceIndex failed (${e.message ?: "I/O error"}).",
        e,
        retryable = true,
        code = ReverseErrorCode.STORAGE_FULL
      )
    }
    return bytes
  }

  private fun closeRawWriter() {
    val writer = rawWriter ?: return
    runCatching { writer.flush() }
    runCatching { writer.close() }
    rawWriter = null
  }

  fun discard() {
    runCatching { pendingStream?.close() }
    pendingStream = null
    pendingFile = null
    closeRawWriter()
    runCatching { rawReader?.close() }
    rawReader = null
    runCatching { dir.deleteRecursively() }
  }

  /** Frame size the store was created for (guards against a mid-stream resolution change). */
  val frameWidth: Int get() = width
  val frameHeight: Int get() = height
}
