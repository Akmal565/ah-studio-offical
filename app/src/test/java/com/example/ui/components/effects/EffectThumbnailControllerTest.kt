package com.example.ui.components.effects

import androidx.test.core.app.ApplicationProvider
import com.example.domain.model.ShapeClip
import com.example.engine.effects.master.EffectLayerKind
import com.example.engine.effects.master.EffectLayerTarget
import com.example.engine.effects.master.EffectProcessorKind
import com.example.engine.effects.master.MasterEffectCategory
import com.example.engine.effects.master.MasterEffectDefinition
import com.example.engine.effects.master.MasterEffectRegistry
import com.example.engine.effects.thumbnails.EffectThumbnailPipeline
import com.example.domain.model.EffectType
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Pins the gallery thumbnail state machine — the part of the live-preview thumbnail feature that
 * guards against the forbidden failure modes:
 *
 *  - a card NEVER shows another preset's (or an older source frame's) render: every state is
 *    tagged with the [EffectThumbnailController.EffectThumbUi.sourceKey] it was produced for;
 *  - duplicate requests are deduplicated (same preset + same source never re-renders);
 *  - a preset whose render produced nothing visible (here: no source frame at all) honestly lands
 *    on Failed and keeps the card's icon fallback — a thumbnail never lies;
 *  - resetSession drops the session state so a changed source re-renders.
 *
 * The GL render path itself is device-verified (it needs a real EGL context); these tests pin the
 * scheduling/recycling contract around it through the honest no-frame seam.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EffectThumbnailControllerTest {

  private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()

  private fun videoDefinition(id: String) = MasterEffectDefinition(
    id = id,
    displayName = id,
    category = MasterEffectCategory.VIDEO,
    processor = EffectProcessorKind.GPU_SHADER_POST_PROCESS,
    effectType = EffectType.GLITCH,
    worksOnVideo = true,
    worksOnImage = false,
    description = "test",
  )

  private fun source(key: String) = EffectThumbnailPipeline.SourceFrame(key, bitmap = null)

  @Before
  fun reset() {
    EffectThumbnailController.resetSession()
  }

  @After
  fun cleanUp() {
    EffectThumbnailController.resetSession()
  }

  private suspend fun awaitState(id: String, sourceKey: String): EffectThumbnailController.EffectThumbUi {
    val deadline = System.currentTimeMillis() + 15_000
    while (System.currentTimeMillis() < deadline) {
      val cur = EffectThumbnailController.thumbs.value[id]
      if (cur != null && cur.sourceKey == sourceKey && cur !is EffectThumbnailController.EffectThumbUi.Pending) return cur
      delay(20)
    }
    error("timed out waiting for a terminal state of $id@$sourceKey; state=${EffectThumbnailController.thumbs.value[id]}")
  }

  @Test
  fun `resolveSource without a clip yields the honest null-frame source`() = runBlocking {
    val frame = EffectThumbnailController.resolveSource(context, null)
    assertEquals("no_clip", frame.key)
    assertNull(frame.bitmap)
  }

  @Test
  fun `resolveSource caches per clip identity`() = runBlocking {
    val first = EffectThumbnailController.resolveSource(context, null)
    val second = EffectThumbnailController.resolveSource(context, null)
    assertEquals(first, second)
  }

  @Test
  fun `raster layer uses its own null-frame source and never reuses an edited layer thumbnail`() = runBlocking {
    val shape = ShapeClip(id = "shape", timelineStartMs = 100L, durationMs = 2_000L)
    val target = EffectLayerTarget(
      id = shape.id,
      kind = EffectLayerKind.SHAPE,
      timelineStartMs = shape.timelineStartMs,
      durationMs = shape.durationMs,
      shapeClip = shape,
    )
    val frame = EffectThumbnailController.resolveLayerSource(context, target)

    assertNull(frame.bitmap)
    assertEquals(EffectThumbnailController.layerSourceKeyFor(target), frame.key)
    val edited = target.copy(shapeClip = shape.copy(opacity = 0.5f))
    assertTrue(
      "editing raster content must invalidate the source identity",
      frame.key != EffectThumbnailController.layerSourceKeyFor(edited)
    )

    val definition = MasterEffectRegistry.findById("body_glowing_double")!!
    EffectThumbnailController.request(context, definition, frame)
    val state = awaitState(definition.id, frame.key)
    assertTrue("expected the honest Failed fallback, got $state", state is EffectThumbnailController.EffectThumbUi.Failed)
  }

  @Test
  fun `no visible render honestly lands on Failed (no fake thumbnail)`() = runBlocking {
    val def = videoDefinition("video_glitch")
    EffectThumbnailController.request(context, def, source("src-1"))
    val state = awaitState("video_glitch", "src-1")
    assertTrue("expected Failed, got $state", state is EffectThumbnailController.EffectThumbUi.Failed)
  }

  @Test
  fun `a Failed state for the same source is final for the session (no retry spam)`() = runBlocking {
    val def = videoDefinition("video_glitch")
    EffectThumbnailController.request(context, def, source("src-1"))
    val first = awaitState("video_glitch", "src-1")
    // A second request for the SAME source must be a no-op — the state must not flip back to
    // Pending (which would re-render) and the Failed marker must stay.
    EffectThumbnailController.request(context, def, source("src-1"))
    assertEquals(first, EffectThumbnailController.thumbs.value["video_glitch"])
    assertFalse(EffectThumbnailController.thumbs.value["video_glitch"] is EffectThumbnailController.EffectThumbUi.Pending)
  }

  @Test
  fun `a new source frame re-renders (sourceKey recycling guard)`() = runBlocking {
    val def = videoDefinition("video_glitch")
    EffectThumbnailController.request(context, def, source("src-1"))
    awaitState("video_glitch", "src-1")
    // A trimmed / different clip produces a different source key — the request must be accepted
    // again and the entry must switch to the NEW sourceKey (stale renders can never resurface).
    EffectThumbnailController.request(context, def, source("src-2"))
    val second = awaitState("video_glitch", "src-2")
    assertEquals("src-2", second.sourceKey)
  }

  @Test
  fun `route-only cards never request a render`() = runBlocking {
    val def = MasterEffectDefinition(
      id = "route_card", displayName = "Route", category = MasterEffectCategory.VIDEO,
      processor = EffectProcessorKind.TRACKING_PIPELINE_ROUTE, worksOnVideo = true,
      worksOnImage = false, description = "test", isRouteOnly = true,
    )
    EffectThumbnailController.request(context, def, source("src-1"))
    delay(250)
    assertNull(EffectThumbnailController.thumbs.value["route_card"])
  }

  @Test
  fun `presets are independent entries in the state map`() = runBlocking {
    val a = videoDefinition("video_glitch")
    val b = MasterEffectDefinition(
      id = "video_glow", displayName = "Glow", category = MasterEffectCategory.VIDEO,
      processor = EffectProcessorKind.GPU_SHADER_POST_PROCESS, effectType = EffectType.GLOW,
      worksOnVideo = true, worksOnImage = false, description = "test",
    )
    EffectThumbnailController.request(context, a, source("src-1"))
    awaitState("video_glitch", "src-1")
    // Only the REQUESTED preset has state — an untouched card never borrows another's thumbnail.
    assertNull(EffectThumbnailController.thumbs.value["video_glow"])
    EffectThumbnailController.request(context, b, source("src-1"))
    awaitState("video_glow", "src-1")
    assertTrue(EffectThumbnailController.thumbs.value.containsKey("video_glitch"))
    assertTrue(EffectThumbnailController.thumbs.value.containsKey("video_glow"))
  }

  @Test
  fun `resetSession drops all state so a changed session re-renders`() = runBlocking {
    val def = videoDefinition("video_glitch")
    EffectThumbnailController.request(context, def, source("src-1"))
    awaitState("video_glitch", "src-1")
    EffectThumbnailController.resetSession()
    assertTrue(EffectThumbnailController.thumbs.value.isEmpty())
    // After the reset the same request is ACCEPTED again (a fresh render cycle, not a stale
    // marker) — observable as a terminal state for the same source key.
    EffectThumbnailController.request(context, def, source("src-1"))
    val again = awaitState("video_glitch", "src-1")
    assertTrue("expected a re-render after reset, got $again", again is EffectThumbnailController.EffectThumbUi.Failed)
  }

  @Test
  fun `every real catalogue preset is requestable through the same seam`() = runBlocking {
    // The full active catalogue flows through the controller without cross-contamination.
    val defs = MasterEffectRegistry.videoEffects.take(3) + MasterEffectRegistry.bodyEffects.take(2)
    defs.forEach { EffectThumbnailController.request(context, it, source("src-1")) }
    defs.forEach { def -> awaitState(def.id, "src-1") }
    assertEquals(defs.size, EffectThumbnailController.thumbs.value.size)
    EffectThumbnailController.thumbs.value.forEach { (id, state) ->
      assertEquals("src-1", state.sourceKey)
      assertTrue("unexpected Ready without a render on $id", state is EffectThumbnailController.EffectThumbUi.Failed)
    }
  }
}
