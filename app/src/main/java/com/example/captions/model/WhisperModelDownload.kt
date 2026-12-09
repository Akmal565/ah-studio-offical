package com.ahstudio.captions.model

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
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
  private val connect: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection }
) {
  @Volatile private var connection: HttpURLConnection? = null
  fun interrupt() { connection?.disconnect() }

  suspend fun install(destination: File, progress: (Long, Long, Double) -> Unit) {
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
      conn.connectTimeout = 20_000
      conn.readTimeout = 20_000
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
          error("Server returned an invalid resume range. Retry to restart the download.")
        }
      } else if (code == HttpURLConnection.HTTP_OK) {
        // Range not supported: discard the old partial before consuming the full response.
        offset = 0L
        check(availableBytes() + partial.length() >= expectedBytes + reserveBytes) { "Not enough storage to restart the model download." }
      } else {
        error("Model server returned HTTP $code.")
      }
      val started = System.nanoTime()
      var lastUpdate = started
      var bytes = offset
      progress(bytes, expectedBytes, 0.0)
      RandomAccessFile(partial, "rw").use { out ->
        out.setLength(offset)
        out.seek(offset)
        conn.inputStream.buffered().use { input ->
          val buffer = ByteArray(64 * 1024)
          while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buffer)
            currentCoroutineContext().ensureActive()
            if (count < 0) break
            if (count == 0) continue
            check(bytes + count <= expectedBytes) { "Model download exceeded the expected size." }
            out.write(buffer, 0, count)
            bytes += count
            val now = System.nanoTime()
            if (now - lastUpdate >= 250_000_000L) {
              val seconds = (now - started) / 1_000_000_000.0
              progress(bytes, expectedBytes, (bytes - offset) / seconds.coerceAtLeast(0.001))
              lastUpdate = now
            }
          }
        }
        out.fd.sync()
      }
      currentCoroutineContext().ensureActive()
      check(bytes == expectedBytes) { "Download interrupted ($bytes of $expectedBytes bytes received)." }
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
