package com.example.engine.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for the pure import media-kind classifier. Guards the Photo "Not Selected" root
 * cause: a persisted file:// path has NO content mime, so the extension decides — and the old
 * 4-extension whitelist silently turned HEIC/AVIF/GIF/BMP photos into video clips.
 */
class MediaKindClassifierTest {

  @Test fun `persisted file paths with camera-default extensions classify as images`() {
    for (name in listOf(
      "clip_1_IMG1234.heic", "clip_2_photo.heif", "clip_3_pic.avif",
      "clip_4_anim.gif", "clip_5_scan.bmp", "clip_6_raw.dng"
    )) {
      assertTrue(name, MediaKindClassifier.looksLikeImage(name, ""))
    }
  }

  @Test fun `legacy whitelist still classifies`() {
    for (name in listOf("clip_1.jpg", "clip_2.JPEG", "clip_3.PNG", "clip_4.webp")) {
      assertTrue(name, MediaKindClassifier.looksLikeImage(name, ""))
    }
  }

  @Test fun `content mime wins when present`() {
    assertTrue(MediaKindClassifier.looksLikeImage("stored_blob", "image/heic"))
    assertFalse(MediaKindClassifier.looksLikeImage("stored.mp4", "video/mp4"))
  }

  @Test fun `videos never classify as images`() {
    for (name in listOf("clip_1.mp4", "clip_2.MOV", "clip_3.mkv", "clip_4.webm", "clip_5.3gp")) {
      assertFalse(name, MediaKindClassifier.looksLikeImage(name, ""))
    }
  }

  @Test fun `query strings and unknown extensions do not claim image`() {
    assertFalse(MediaKindClassifier.looksLikeImage("clip_1.mp4?token=abc", ""))
    assertFalse(MediaKindClassifier.looksLikeImage("noext", ""))
    assertFalse(MediaKindClassifier.looksLikeImage("", ""))
  }

  @Test fun `image mime mapping`() {
    assertEquals("image/heic", MediaKindClassifier.imageMimeFor("x/a_b.heic"))
    assertEquals("image/avif", MediaKindClassifier.imageMimeFor("x/y.AVIF"))
    assertEquals("image/jpeg", MediaKindClassifier.imageMimeFor("x/z.jpg"))
    assertNull(MediaKindClassifier.imageMimeFor("x/v.mp4"))
    assertNull(MediaKindClassifier.imageMimeFor("x/noext"))
  }
}
