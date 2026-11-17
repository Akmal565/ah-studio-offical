package com.example.engine.effects.thumbnails

import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Pins the blank-frame guard that closes the "blank black asset card" failure class: a GL
 * composite that lost the source picture comes back as a near-uniform black frame, which the
 * mean-diff visibility check alone cannot distinguish from a real (dark) render. The guard must
 * reject exactly the empty frames — and nothing else — so the card keeps its honest fallback.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EffectThumbnailPipelineBlankGuardTest {

  private val w = 64
  private val h = 80

  private fun bitmap(fill: (x: Int, y: Int) -> Int): Bitmap {
    val pixels = IntArray(w * h)
    for (y in 0 until h) for (x in 0 until w) pixels[y * w + x] = fill(x, y)
    return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
      setPixels(pixels, 0, w, 0, 0, w, h)
    }
  }

  @Test
  fun `uniform black is blank`() {
    val bmp = bitmap { _, _ -> 0xFF000000.toInt() }
    assertTrue(bmp.isBlankFrame())
  }

  @Test
  fun `near-black with a few dim pixels is still blank (buffer untouched by a failed readback)`() {
    // What an all-but-untouched framebuffer looks like: cleared black plus rounding noise.
    val bmp = bitmap { x, y -> if (x == 0 && y == 0) 0xFF101010.toInt() else 0xFF000000.toInt() }
    assertTrue(bmp.isBlankFrame())
  }

  @Test
  fun `a dark scene with real content is NOT blank`() {
    // A dim but real picture: mean ~24, brightest pixel ~64 — well under any effect's stroke
    // brightness, but clearly a photograph rather than an empty framebuffer.
    val bmp = bitmap { x, y ->
      val base = 12 + (x * 40 / w) + (y * 8 / h)
      (0xFF shl 24) or (base shl 16) or (base shl 8) or base
    }
    assertFalse(bmp.isBlankFrame())
  }

  @Test
  fun `an effect frame with bright strokes is NOT blank`() {
    // Body effects draw bright overlays (glows, arcs, flames) on any scene: the brightest pixel
    // alone must keep the frame valid even over a very dark source.
    val bmp = bitmap { x, y ->
      if (y == h / 2 && x in 8 until w - 8) 0xFFFFE066.toInt() // bright stroke
      else 0xFF050505.toInt()                                   // near-black scene
    }
    assertFalse(bmp.isBlankFrame())
  }

  @Test
  fun `degenerate 1x1 black pixel counts as blank`() {
    val single = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
    single.eraseColor(android.graphics.Color.BLACK)
    assertTrue(single.isBlankFrame())
  }

  @Test
  fun `cache self-heal deletes a blank cached entry (treated as a miss)`() {
    val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    // Build a real-looking cache entry by hand (one blank frame) under a well-formed key.
    val key = "test-blank-entry"
    val entry = java.io.File(context.cacheDir, "effect_thumbs/$key").apply { mkdirs() }
    val frame = java.io.File(entry, "f_000.jpg")
    val black = bitmap { _, _ -> 0xFF000000.toInt() }
    frame.outputStream().use { black.compress(Bitmap.CompressFormat.JPEG, 88, it) }
    java.io.File(entry, "meta.txt").writeText("preset=body_test\nanimated=false\nfps=0\ncount=1\nw=$w\nh=$h\n")

    val loaded = EffectThumbnailPipeline.loadCachedForTest(context, key)

    assertTrue("a blank cached entry must not be served", loaded == null)
    assertFalse("the blank entry must be deleted for re-render", entry.exists())
  }

  @Test
  fun `cache load still serves a real rendered entry`() {
    val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    val key = "test-real-entry"
    val entry = java.io.File(context.cacheDir, "effect_thumbs/$key").apply { mkdirs() }
    val frame = java.io.File(entry, "f_000.jpg")
    // A real frame: gradient with bright content — passes the same guard the render path uses.
    val real = bitmap { x, y ->
      val v = (40 + x * 180 / w + y * 20 / h).coerceAtMost(255)
      (0xFF shl 24) or (v shl 16) or (v shl 8) or v
    }
    frame.outputStream().use { real.compress(Bitmap.CompressFormat.JPEG, 88, it) }
    java.io.File(entry, "meta.txt").writeText("preset=body_test\nanimated=false\nfps=0\ncount=1\nw=$w\nh=$h\n")

    val loaded = EffectThumbnailPipeline.loadCachedForTest(context, key)

    assertTrue(loaded != null)
    assertEquals(1, loaded!!.frameFiles.size)
    entry.deleteRecursively()
  }
}
