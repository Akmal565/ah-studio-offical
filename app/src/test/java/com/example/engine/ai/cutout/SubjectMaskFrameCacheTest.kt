package com.example.engine.ai.cutout

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test

class SubjectMaskFrameCacheTest {
  @Before fun clearBefore() = SubjectMaskFrameCache.clear()
  @After fun clearAfter() = SubjectMaskFrameCache.clear()

  @Test fun closestMaskIsReusedOnlyWithinTheRequestedTimeWindow() {
    val earlier = SubjectMaskPixels(2, 2, byteArrayOf(1, 2, 3, 4))
    val later = SubjectMaskPixels(2, 2, byteArrayOf(5, 6, 7, 8))
    SubjectMaskFrameCache.put("clip", 1_000_000L, earlier)
    SubjectMaskFrameCache.put("clip", 1_040_000L, later)

    val nearLater = SubjectMaskFrameCache.get("clip", 1_045_000L, 10_000L)
    assertEquals(1_040_000L, nearLater?.first)
    assertSame(later, nearLater?.second)
    assertNull(SubjectMaskFrameCache.get("clip", 1_100_001L, 50_000L))
  }

  @Test fun masksNeverCrossClipBoundariesAndExactLookupHasNoTolerance() {
    val pixels = SubjectMaskPixels(1, 1, byteArrayOf(127))
    SubjectMaskFrameCache.put("clip-a", 500_000L, pixels)

    assertNull(SubjectMaskFrameCache.get("clip-b", 500_000L, 50_000L))
    assertNull(SubjectMaskFrameCache.get("clip-a", 500_001L))
    assertSame(pixels, SubjectMaskFrameCache.get("clip-a", 500_000L)?.second)
  }
}
