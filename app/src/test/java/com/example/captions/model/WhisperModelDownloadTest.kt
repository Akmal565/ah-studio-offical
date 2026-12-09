package com.ahstudio.captions.model

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

/** Real local HTTP bytes, no model or network access required. */
class WhisperModelDownloadTest {
  private val payload = ByteArray(32_000) { (it * 31).toByte() }
  private fun digest(file: File): List<Byte> = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toList()
  private fun valid(file: File): Boolean = file.isFile && file.length() == payload.size.toLong() &&
    digest(file) == MessageDigest.getInstance("SHA-256").digest(payload).toList()

  private fun withServer(handler: (String?, com.sun.net.httpserver.HttpExchange) -> Unit, block: (String, File) -> Unit) {
    val dir = Files.createTempDirectory("whisper-download-test").toFile()
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/model") { exchange -> handler(exchange.requestHeaders.getFirst("Range"), exchange) }
    server.start()
    try { block("http://127.0.0.1:${server.address.port}/model", File(dir, "model.bin")) }
    finally { server.stop(0); dir.deleteRecursively() }
  }

  private fun downloader(url: String, space: Long = 100_000): WhisperModelDownload =
    WhisperModelDownload(url, payload.size.toLong(), ::valid, { space }, reserveBytes = 0)

  @Test fun firstDownloadAndAlreadyInstalledDoNotRedownload() = runBlocking {
    val requests = AtomicInteger()
    withServer({ _, exchange ->
      requests.incrementAndGet()
      exchange.sendResponseHeaders(200, payload.size.toLong())
      exchange.responseBody.use { it.write(payload) }
    }) { url, file ->
      val seen = mutableListOf<Long>()
      runBlocking { downloader(url).install(file) { n, _, _ -> seen += n } }
      assertTrue(valid(file)); assertFalse(File(file.parentFile, "model.bin.part").exists())
      assertEquals(payload.size.toLong(), seen.last())
      runBlocking { downloader(url).install(file) { _, _, _ -> fail("installed file must not download") } }
      assertEquals(1, requests.get())
    }
  }

  @Test fun partialFileResumesAfterRestart() {
    var range: String? = null
    withServer({ header, exchange ->
      range = header
      val start = 10_000
      exchange.responseHeaders.add("Content-Range", "bytes $start-${payload.size - 1}/${payload.size}")
      exchange.sendResponseHeaders(206, (payload.size - start).toLong())
      exchange.responseBody.use { it.write(payload, start, payload.size - start) }
    }) { url, file ->
      File(file.parentFile, "model.bin.part").writeBytes(payload.copyOfRange(0, 10_000))
      runBlocking { downloader(url).install(file) { _, _, _ -> } }
      assertEquals("bytes=10000-", range)
      assertTrue(valid(file))
    }
  }

  @Test fun serverIgnoringRangeRestartsInsteadOfAppending() {
    withServer({ _, exchange ->
      exchange.sendResponseHeaders(200, payload.size.toLong())
      exchange.responseBody.use { it.write(payload) }
    }) { url, file ->
      File(file.parentFile, "model.bin.part").writeBytes(payload.copyOfRange(0, 10_000))
      runBlocking { downloader(url).install(file) { _, _, _ -> } }
      assertTrue(valid(file))
    }
  }

  @Test fun interruptedTransferKeepsPartialForRetry() {
    withServer({ _, exchange ->
      exchange.sendResponseHeaders(200, payload.size.toLong())
      try { exchange.responseBody.use { it.write(payload, 0, 1000) } } catch (_: Exception) { }
    }) { url, file ->
      assertTrue(runCatching { runBlocking { downloader(url).install(file) { _, _, _ -> } } }.isFailure)
      assertFalse(file.exists())
      assertTrue(File(file.parentFile, "model.bin.part").length() in 1 until payload.size.toLong())
    }
  }

  @Test fun badChecksumNeverInstallsAndBadPartialIsDiscarded() {
    withServer({ _, exchange ->
      val corrupt = ByteArray(payload.size)
      exchange.sendResponseHeaders(200, corrupt.size.toLong())
      exchange.responseBody.use { it.write(corrupt) }
    }) { url, file ->
      assertTrue(runCatching { runBlocking { downloader(url).install(file) { _, _, _ -> } } }.isFailure)
      assertFalse(file.exists()); assertFalse(File(file.parentFile, "model.bin.part").exists())
    }
  }

  @Test fun insufficientStorageFailsBeforeNetworkRequest() {
    val requests = AtomicInteger()
    withServer({ _, exchange -> requests.incrementAndGet(); exchange.close() }) { url, file ->
      assertTrue(runCatching { runBlocking { downloader(url, 1).install(file) { _, _, _ -> } } }.isFailure)
      assertEquals(0, requests.get()); assertFalse(file.exists())
    }
  }

  @Test fun invalidResumeRangeIsNotAppendedOrInstalled() {
    withServer({ _, exchange ->
      exchange.responseHeaders.add("Content-Range", "bytes 0-${payload.size - 1}/${payload.size}")
      exchange.sendResponseHeaders(206, payload.size.toLong())
      try { exchange.responseBody.use { it.write(payload) } } catch (_: Exception) { }
    }) { url, file ->
      val partial = File(file.parentFile, "model.bin.part")
      partial.writeBytes(payload.copyOfRange(0, 10_000))
      assertTrue(runCatching { runBlocking { downloader(url).install(file) { _, _, _ -> } } }.isFailure)
      assertFalse(partial.exists()); assertFalse(file.exists())
    }
  }
  @Test fun cancellationKeepsPartialAndRetryResumes() {
    withServer({ header, exchange ->
      try {
        val offset = header?.removePrefix("bytes=")?.removeSuffix("-")?.toIntOrNull() ?: 0
        if (offset > 0) {
          exchange.responseHeaders.add("Content-Range", "bytes $offset-${payload.size - 1}/${payload.size}")
          exchange.sendResponseHeaders(206, (payload.size - offset).toLong())
          exchange.responseBody.use { it.write(payload, offset, payload.size - offset) }
        } else {
          exchange.sendResponseHeaders(200, payload.size.toLong())
          exchange.responseBody.use {
            it.write(payload, 0, 16_000); it.flush(); Thread.sleep(1_500)
            it.write(payload, 16_000, payload.size - 16_000)
          }
        }
      } catch (_: Exception) { exchange.close() }
    }) { url, file ->
      runBlocking {
        val transfer = downloader(url)
        val job = launch(Dispatchers.IO) { transfer.install(file) { _, _, _ -> } }
        val partial = File(file.parentFile, "model.bin.part")
        withTimeout(5_000) { while (partial.length() == 0L) delay(10) }
        job.cancel(); transfer.interrupt(); job.join()
        assertFalse(file.exists()); assertTrue("partial length ${partial.length()}", partial.length() in 1..payload.size.toLong())
        downloader(url).install(file) { _, _, _ -> }
        assertTrue(valid(file))
      }
    }
  }

}
