package com.example.engine.ai.cutout

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import kotlin.random.Random

/**
 * Real-file tests for the persistent matte store: the bytes that make background removal survive a
 * project reopen live here, so the failure modes are file failure modes — a missing file, a
 * truncated file, a file from another source, a stale file of a deleted clip.
 *
 * These tests drive the REAL read/write/prune code against a real temp directory; nothing about the
 * storage is mocked.
 */
class ClipCutoutStoreTest {

  private lateinit var dir: File
  private val logs = mutableListOf<String>()

  @Before
  fun setUp() {
    dir = File(System.getProperty("java.io.tmpdir"), "cutout-store-${System.nanoTime()}").apply { mkdirs() }
    logs.clear()
    ClipCutoutStore.logger = { logs.add(it) }
    ClipCutoutStore.initDirectory(dir)
    ClipCutoutStore.clear()
  }

  @After
  fun tearDown() {
    ClipCutoutStore.clear()
    ClipCutoutStore.logger = { runCatching { android.util.Log.w("ClipCutoutStore", it) }; Unit }
    dir.deleteRecursively()
  }

  private fun record(alpha: ByteArray, w: Int, h: Int, name: String = ClipCutoutStore.fileNameFor("img-1", "sig")) =
    ClipCutoutRecord(
      clipId = "img-1",
      matteFileName = name,
      analysisWidth = w,
      analysisHeight = h,
      engineVersion = ClipCutoutEngine.VERSION,
      state = CutoutProcessState.READY,
    )

  private fun matte(w: Int = 24, h: Int = 16): ByteArray {
    val rnd = Random(11)
    return ByteArray(w * h) { i ->
      // A subject blob with a soft band, like a real matte.
      val x = i % w
      val y = i / w
      val inX = x in 4..11
      val inY = y in 2..13
      when {
        inX && inY -> 255.toByte()
        (x == 3 || x == 12) && inY -> (rnd.nextInt(40, 220)).toByte()
        else -> 0
      }
    }
  }

  @Test
  fun writtenMatteReadsBackByteIdentical() {
    val alpha = matte()
    val rec = record(alpha, 24, 16)
    val written = ClipCutoutStore.writeMatteIn(dir, rec, alpha)
    assertTrue("write must report a real length", written > 0)
    val onDisk = File(dir, rec.matteFileName)
    assertTrue(onDisk.isFile)
    assertEquals(written.toLong(), onDisk.length())

    val complete = rec.copy(byteLength = written, magic = ClipCutoutStore.magicOf(alpha.let { ClipCutoutMatte.encode(it) }))
    val read = ClipCutoutStore.readMatteIn(dir, complete)
    assertNotNull(read)
    assertArrayEquals(alpha, read)
  }

  @Test
  fun aTruncatedFileIsRejectedSoTheClipReprocesses() {
    val alpha = matte()
    val rec = record(alpha, 24, 16)
    val written = ClipCutoutStore.writeMatteIn(dir, rec, alpha)
    // A half-written file is discovered on the NEXT process: drop the in-memory cache
    // (writeMatteIn caches what it wrote) so the read actually touches the damaged file.
    ClipCutoutStore.clear()
    val file = File(dir, rec.matteFileName)
    // Simulate a half-written / externally damaged file.
    file.writeBytes(file.readBytes().copyOf(file.readBytes().size / 2))
    val complete = rec.copy(byteLength = written)
    assertNull("a truncated matte must not be decoded", ClipCutoutStore.readMatteIn(dir, complete))
    assertTrue(logs.any { it.contains("reprocessing") })
  }

  @Test
  fun aSameLengthFileWithOtherContentIsRejectedByTheDigest() {
    val alpha = matte()
    val rec = record(alpha, 24, 16)
    val written = ClipCutoutStore.writeMatteIn(dir, rec, alpha)
    ClipCutoutStore.clear() // cold cache, as after a restart - the file must stand on its own
    val blob = ClipCutoutMatte.encode(alpha)
    // Swap a byte INSIDE the 64-byte fingerprint window: the cheap digest hashes the head of the
    // blob (plus its size), so a tail-only edit is invisible to it by design.
    val swapped = blob.copyOf().also { it[10] = (it[10] + 1).toByte() }
    File(dir, rec.matteFileName).writeBytes(swapped)
    val complete = rec.copy(byteLength = written, magic = ClipCutoutStore.magicOf(blob))
    assertNull(
      "a file whose digest does not match the project must be rejected",
      ClipCutoutStore.readMatteIn(dir, complete),
    )
  }

  @Test
  fun aMissingFileIsRejected() {
    val alpha = matte()
    val rec = record(alpha, 24, 16).copy(byteLength = 10, magic = "abc")
    assertNull(ClipCutoutStore.readMatteIn(dir, rec))
  }

  @Test
  fun rehostClippedNameKeepsTheFileStableAcrossDuplicateAndSplit() {
    val a = ClipCutoutStore.fileNameFor("img-1", "sig")
    val b = ClipCutoutStore.fileNameFor("img-1", "sig")
    assertEquals("the same source always maps to the same file", a, b)
    assertEquals("a different clip gets its own file", false, a == ClipCutoutStore.fileNameFor("img-2", "sig"))
    assertEquals("a different source gets its own file", false, a == ClipCutoutStore.fileNameFor("img-1", "sig2"))
    assertTrue("names are filesystem-safe", a.matches(Regex("^[A-Za-z0-9_.-]+$")))
  }

  @Test
  fun pruneDeletesOnlyClipsThatAreGone() {
    val alpha = matte()
    val keepClip = "img-keep"
    val dropClip = "img-drop"
    val keepRec = record(alpha, 24, 16, ClipCutoutStore.fileNameFor(keepClip, "s1")).copy(clipId = keepClip)
    val dropRec = record(alpha, 24, 16, ClipCutoutStore.fileNameFor(dropClip, "s2")).copy(clipId = dropClip)
    ClipCutoutStore.writeMatteIn(dir, keepRec, alpha)
    ClipCutoutStore.writeMatteIn(dir, dropRec, alpha)
    ClipCutoutStore.pruneIn(dir, setOf(keepClip))
    assertTrue(File(dir, keepRec.matteFileName).isFile)
    assertFalse("a deleted clip's matte must not linger", File(dir, dropRec.matteFileName).isFile)
  }

  @Test
  fun registryPublishesAndForgetsRecords() {
    val rec = record(matte(), 24, 16)
    ClipCutoutStore.publish(rec)
    assertNotNull(ClipCutoutStore.recordFor("img-1"))
    assertEquals(CutoutProcessState.READY, ClipCutoutStore.recordFor("img-1")!!.state)
    val epochBefore = ClipCutoutStore.epoch
    ClipCutoutStore.forgetClip("img-1")
    assertNull(ClipCutoutStore.recordFor("img-1"))
    assertTrue("forgetting a clip must invalidate GPU-side caches", ClipCutoutStore.epoch > epochBefore)
  }

  @Test
  fun updateReportsWhenTheClipSetChanged() {
    val a = record(matte(), 24, 16)
    assertTrue("first publish changes the set", ClipCutoutStore.update(mapOf("img-1" to a)))
    assertFalse("an identical set must not invalidate", ClipCutoutStore.update(mapOf("img-1" to a)))
    assertTrue("a different clip id changes the set", ClipCutoutStore.update(mapOf("img-2" to a)))
  }
}
