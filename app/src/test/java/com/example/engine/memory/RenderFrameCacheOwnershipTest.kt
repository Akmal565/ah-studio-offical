package com.example.engine.memory

import android.graphics.Bitmap
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * SHARED-BITMAP OWNERSHIP REGRESSION (20-agent memory audit, Agent 10):
 *
 * RenderFrameCache.clear() used to recycle() its bitmaps — but ProxyMediaEngine stores the
 * SAME instances in its own cache and hands them to the UI. onTrimMemory -> trimAll -> clear()
 * therefore invalidated bitmaps that were still being drawn ("Canvas: trying to use a recycled
 * bitmap" crashes during scrub/trim). The cache must only DROP references; pixel memory is
 * GC-managed once every consumer is done.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RenderFrameCacheOwnershipTest {

  @Test
  fun clearDropsReferencesWithoutRecyclingSharedBitmaps() {
    val cache = RenderFrameCache(maxCacheSizeMb = 1)
    val shared = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
    cache.put("frame", shared)
    assertTrue(cache.get("frame") === shared)

    cache.clear()

    assertNull(cache.get("frame"))
    assertFalse("clear() must never recycle a bitmap another owner may still be drawing", shared.isRecycled)
  }

  @Test
  fun overflowEvictionDoesNotRecycleLiveBitmaps() {
    val cache = RenderFrameCache(maxCacheSizeMb = 1)
    val first = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888) // 1 MB
    cache.put("a", first)
    // Second 1 MB entry overflows the 1 MB cap and triggers the internal clear().
    cache.put("b", Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888))

    assertNull(cache.get("a"))
    assertFalse("overflow eviction must not recycle evicted bitmaps", first.isRecycled)
  }
}
