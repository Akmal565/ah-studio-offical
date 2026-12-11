package com.ahstudio.captions.model

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL

/** A bounded, resumable transfer. Only a fully verified file is renamed into place. */
internal class WhisperModelDownload(
  private val url: String,
  private val expectedBytes: Long,
  private val verify: (File) -> Boolean,
  private val availableBytes: () -> Long,
  private val reserveBytes: Long = 64L * 1024 * 1024,
  private val maxAttempts: Int = 3,
  private val retryDelayMs: Long = 1_000,
  private val readTimeoutMs: Int = 45_000,
  private val connect: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection }
) {
  @Volatile private var connection: HttpURLConnection? = null
  fun interrupt() { connection?.disconnect() }

  suspend fun install(
    destination: File,
    onRetry: (Int, Int) -> Unit = { _, _ -> },
    progress: (Long, Long, Double) -> Unit
  ) {
    require(maxAttempts >= 1)
    for (attempt in 1..maxAttempts) {
      try {
        installOnce(destination, progress)
        return
      } catch (e: IOException) {
        currentCoroutineContext().ensureActive()
        if (attempt == maxAttempts) throw IOException(
          "Connection to the model server was interrupted. Check your internet and tap Retry.", e
        )
        onRetry(attempt + 1, maxAttempts)
        delay(retryDelayMs * attempt)
      }
    }
  }

  private suspend fun installOnce(destination: File, progress: (Long, Long, Double) -> Unit) {
    destination.parentFile?.mkdirs()
    val partial = File(destination.parentFile, destination.name + ".part")
    if (destination.isFile) {
      if (verify(destination)) return
      check(destination.delete()) { "Cannot remove the corrupt installed model." }
    }
    if (partial.length() > expectedBytes) check(partial.delete()) { "Cannot discard oversized partial download." }
    var offset = partial.length()
    if (offset == expectedBytes) {
      if (verify(partial)) {
        check(partial.renameTo(destination)) { "Unable to install verified model." }
        return
      }
      check(partial.delete()) { "Cannot discard corrupt partial download." }
      offset = 0L
    }
    check(availableBytes() >= expectedBytes - offset + reserveBytes) { "Not enough storage for Whisper Small and working space." }
    currentCoroutineContext().ensureActive()

    val conn = connect(URL(url))
    connection = conn
    try {
      conn.connectTimeout = 30_000
      conn.readTimeout = readTimeoutMs
      conn.instanceFollowRedirects = true
      conn.setRequestProperty("Accept-Encoding", "identity")
      if (offset > 0) conn.setRequestProperty("Range", "bytes=$offset-")
      val code = conn.responseCode
      if (offset > 0 && code == HttpURLConnection.HTTP_PARTIAL) {
        val range = conn.getHeaderField("Content-Range") ?: ""
        val match = Regex("bytes (\\d+)-(\\d+)/(\\d+)").matchEntire(range)
        if (match == null || match.groupValues[1].toLongOrNull() != offset ||
          match.groupValues[3].toLongOrNull() != expectedBytes ||
          match.groupValues[2].toLongOrNull() != expectedBytes - 1) {
          check(partial.delete()) { "Cannot discard an invalid partial download." }
          throw IOException("Server returned an invalid resume range; restarting.")
        }
      } else if (code == HttpURLConnection.HTTP_OK) {
        // Range not supported: discard the old partial before consuming the full response.
        offset = 0L
        check(availableBytes() + partial.length() >= expectedBytes + reserveBytes) { "Not enough storage to restart the model download." }
      } else if (code == 408 || code == 429 || code in 500..599) {
        throw IOException("Model server temporarily unavailable (HTTP $code).")
      } else {
        error("Model server returned HTTP $code. Check your connection or try again later.")
      }
      val started = System.nanoTime()
      var lastUpdate = started
      var bytes = offset
      progress(bytes, expectedBytes, 0.0)
      val output = try { RandomAccessFile(partial, "rw") } catch (e: IOException) {
        throw IllegalStateException("Cannot write the model file. Check device storage and retry.", e)
      }
      output.use { out ->
        try {
          out.setLength(offset)
          out.seek(offset)
        } catch (e: IOException) {
          throw IllegalStateException("Cannot prepare model storage. Free space and retry.", e)
        }
        conn.inputStream.buffered().use { input ->
          val buffer = ByteArray(64 * 1024)
          while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buffer)
            currentCoroutineContext().ensureActive()
            if (count < 0) break
            if (count == 0) continue
            check(bytes + count <= expectedBytes) { "Model download exceeded the expected size." }
            try { out.write(buffer, 0, count) } catch (e: IOException) {
              throw IllegalStateException("Cannot save the model. Free device storage and retry.", e)
            }
            bytes += count
            val now = System.nanoTime()
            if (now - lastUpdate >= 250_000_000L) {
              val seconds = (now - started) / 1_000_000_000.0
              progress(bytes, expectedBytes, (bytes - offset) / seconds.coerceAtLeast(0.001))
              lastUpdate = now
            }
          }
        }
        try { out.fd.sync() } catch (e: IOException) {
          throw IllegalStateException("Cannot save the model. Free device storage and retry.", e)
        }
      }
      currentCoroutineContext().ensureActive()
      if (bytes != expectedBytes) throw IOException("Download interrupted ($bytes of $expectedBytes bytes received).")
      progress(bytes, expectedBytes, 0.0)
      if (!verify(partial)) {
        partial.delete()
        error("Whisper Small checksum or model format verification failed. Retry the download.")
      }
      currentCoroutineContext().ensureActive()
      check(partial.renameTo(destination)) { "Unable to install verified model." }
    } finally {
      connection = null
      conn.disconnect()
    }
  }
}
