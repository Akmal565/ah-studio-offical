package com.example.engine.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for the "MediaCodec$CodecException: Fatal error: name is not set" crash class.
 *
 * The guard's contract: identity resolution and failure diagnostics NEVER call an unprotected live
 * codec method - a half-initialized codec (configure failed fatally, codec service wedged) has no
 * name, and reading `codec.name` for logging used to throw a SECOND CodecException in exactly the
 * error paths that were supposed to recover.
 */
class MediaCodecGuardTest {

  @Test
  fun `resolveIdentity prefers the tracked selection-time name`() {
    val resolved = MediaCodecGuard.resolveIdentity(
      tracked = "OMX.qcom.video.encoder.avc",
      live = { "c2.android.avc.encoder" }
    )
    assertEquals("OMX.qcom.video.encoder.avc", resolved)
  }

  @Test
  fun `resolveIdentity falls back to the protected live read when untracked`() {
    val resolved = MediaCodecGuard.resolveIdentity(
      tracked = null,
      live = { "c2.mtk.avc.decoder" }
    )
    assertEquals("c2.mtk.avc.decoder", resolved)
  }

  @Test
  fun `resolveIdentity degrades to a marker when the live read throws`() {
    // The live getName() on a fatally-failed codec throws CodecException("name is not set") -
    // resolution must catch it, never propagate it.
    val resolved = MediaCodecGuard.resolveIdentity(
      tracked = null,
      live = { throw IllegalStateException("name is not set") }
    )
    assertEquals("unresolved-codec", resolved)
  }

  @Test
  fun `resolveIdentity treats blank names as missing`() {
    assertEquals("unresolved-codec", MediaCodecGuard.resolveIdentity("   ", { "  " }))
    assertEquals("tracked", MediaCodecGuard.resolveIdentity("tracked", { "  " }))
  }

  @Test
  fun `describe never throws and names the exception`() {
    val described = MediaCodecGuard.describe(IllegalStateException("Fatal error: name is not set"))
    assertTrue("must carry the class name", described.contains("IllegalStateException"))
    assertTrue("must carry the message", described.contains("name is not set"))
  }

  @Test
  fun `describe handles null and message-less throwables`() {
    assertEquals("<no error>", MediaCodecGuard.describe(null))
    val described = MediaCodecGuard.describe(RuntimeException())
    assertTrue(described.contains("RuntimeException"))
  }

  @Test
  fun `describe survives a throwing diagnosticInfo-style codec exception`() {
    // Some OEM CodecException objects are half-constructed; the enrichment must be defensive.
    val hostile = object : RuntimeException("boom") {
      override fun getLocalizedMessage(): String = throw IllegalStateException("name is not set")
    }
    val described = MediaCodecGuard.describe(hostile)
    assertTrue(described.contains("boom"))
  }
}
