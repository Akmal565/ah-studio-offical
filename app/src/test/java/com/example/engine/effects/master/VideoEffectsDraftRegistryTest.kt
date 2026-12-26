package com.example.engine.effects.master

import com.example.domain.model.EffectType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the preview-only draft bridge for Video/Photo GPU effect tap-previews — the same contract
 * the Body draft registries have:
 *
 *  - a draft is visible ONLY to the preview compositor for the clip it targets;
 *  - `blocking = true` consumers (the export pipeline, deterministic paths) NEVER see a draft, so
 *    an export always renders committed effects only;
 *  - the registry is the source of truth the playback engine's compositor-activation gate mirrors
 *    (`isActive`), so a cleared draft cannot keep forcing the GPU preview on.
 */
class VideoEffectsDraftRegistryTest {

  private fun definition(
    id: String = "video_glitch",
    type: EffectType? = EffectType.GLITCH,
    category: MasterEffectCategory = MasterEffectCategory.VIDEO,
    routeOnly: Boolean = false,
  ) = MasterEffectDefinition(
    id = id,
    displayName = id,
    category = category,
    processor = EffectProcessorKind.GPU_SHADER_POST_PROCESS,
    effectType = type,
    worksOnVideo = true,
    worksOnImage = false,
    description = "test",
    isRouteOnly = routeOnly,
  )

  @Test
  fun `empty by default`() {
    assertFalse(VideoEffectsDraftRegistry.isActive)
    assertNull(VideoEffectsDraftRegistry.activeClipId)
    assertNull(VideoEffectsDraftRegistry.draftFor("clip-1", blocking = false))
  }

  @Test
  fun `set makes the draft visible to the preview path for its clip`() {
    val def = definition()
    VideoEffectsDraftRegistry.set(VideoEffectsDraft("clip-1", def, 0.7f, 0xFF00FF00L))
    try {
      assertTrue(VideoEffectsDraftRegistry.isActive)
      assertEquals("clip-1", VideoEffectsDraftRegistry.activeClipId)
      val seen = VideoEffectsDraftRegistry.draftFor("clip-1", blocking = false)
      assertEquals(def.id, seen?.definition?.id)
      assertEquals(0.7f, seen?.intensity)
      assertEquals(0xFF00FF00L, seen?.colorArgb)
    } finally {
      VideoEffectsDraftRegistry.clear()
    }
  }

  @Test
  fun `blocking consumers never see the draft (export isolation)`() {
    VideoEffectsDraftRegistry.set(VideoEffectsDraft("clip-1", definition(), 0.7f))
    try {
      assertNull(VideoEffectsDraftRegistry.draftFor("clip-1", blocking = true))
      assertNull(VideoEffectsDraftRegistry.draftFor(null, blocking = false))
    } finally {
      VideoEffectsDraftRegistry.clear()
    }
  }

  @Test
  fun `draft is scoped to its target clip`() {
    VideoEffectsDraftRegistry.set(VideoEffectsDraft("clip-1", definition(), 0.7f))
    try {
      assertNull(VideoEffectsDraftRegistry.draftFor("clip-2", blocking = false))
    } finally {
      VideoEffectsDraftRegistry.clear()
    }
  }

  @Test
  fun `route-only cards never preview through the draft bridge`() {
    VideoEffectsDraftRegistry.set(
      VideoEffectsDraft("clip-1", definition(id = "route", type = null, routeOnly = true), 1f)
    )
    try {
      assertNull(VideoEffectsDraftRegistry.draftFor("clip-1", blocking = false))
    } finally {
      VideoEffectsDraftRegistry.clear()
    }
  }

  @Test
  fun `a later set replaces the earlier draft (tap A then tap B)`() {
    val a = definition(id = "video_glitch", type = EffectType.GLITCH)
    val b = definition(id = "video_acid", type = EffectType.ACID_TRIP)
    VideoEffectsDraftRegistry.set(VideoEffectsDraft("clip-1", a, 0.5f))
    VideoEffectsDraftRegistry.set(VideoEffectsDraft("clip-1", b, 0.9f))
    try {
      assertEquals(b.id, VideoEffectsDraftRegistry.draftFor("clip-1", blocking = false)?.definition?.id)
      assertEquals(0.9f, VideoEffectsDraftRegistry.draftFor("clip-1", blocking = false)?.intensity)
    } finally {
      VideoEffectsDraftRegistry.clear()
    }
  }

  @Test
  fun `clear empties the registry (the delete-effect or X restore path)`() {
    VideoEffectsDraftRegistry.set(VideoEffectsDraft("clip-1", definition(), 0.7f))
    VideoEffectsDraftRegistry.clear()
    assertFalse(VideoEffectsDraftRegistry.isActive)
    assertNull(VideoEffectsDraftRegistry.activeClipId)
    assertNull(VideoEffectsDraftRegistry.draftFor("clip-1", blocking = false))
  }

  @Test
  fun `clear without a draft is a no-op`() {
    VideoEffectsDraftRegistry.clear()
    assertFalse(VideoEffectsDraftRegistry.isActive)
  }

  @Test
  fun `onDraftChanged fires on set and clear`() {
    var changes = 0
    VideoEffectsDraftRegistry.onDraftChanged = { changes++ }
    try {
      VideoEffectsDraftRegistry.set(VideoEffectsDraft("clip-1", definition(), 0.7f))
      VideoEffectsDraftRegistry.clear()
      assertEquals(2, changes)
    } finally {
      VideoEffectsDraftRegistry.onDraftChanged = null
      VideoEffectsDraftRegistry.clear()
    }
  }

  // --- None TAP-PREVIEW suppression (the "NONE does not restore" audit finding) ---------------

  @Test
  fun `suppress hides the committed category for its clip`() {
    VideoEffectsDraftRegistry.suppress("clip-1", MasterEffectCategory.VIDEO)
    try {
      // The registry counts as ACTIVE (the compositor-activation gate must stay on while the
      // suppression is previewed) and names the suppressed clip.
      assertTrue(VideoEffectsDraftRegistry.isActive)
      assertEquals("clip-1", VideoEffectsDraftRegistry.activeClipId)
      assertEquals(MasterEffectCategory.VIDEO, VideoEffectsDraftRegistry.suppressedCategoryFor("clip-1"))
      // A different clip sees nothing.
      assertNull(VideoEffectsDraftRegistry.suppressedCategoryFor("clip-2"))
    } finally {
      VideoEffectsDraftRegistry.clear()
    }
  }

  @Test
  fun `a new draft replaces the None suppression`() {
    VideoEffectsDraftRegistry.suppress("clip-1", MasterEffectCategory.PHOTO)
    VideoEffectsDraftRegistry.set(VideoEffectsDraft("clip-1", definition(), 0.7f))
    try {
      assertNull(VideoEffectsDraftRegistry.suppressedCategoryFor("clip-1"))
      assertTrue(VideoEffectsDraftRegistry.draftFor("clip-1", blocking = false) != null)
    } finally {
      VideoEffectsDraftRegistry.clear()
    }
  }

  @Test
  fun `clear also drops the suppression`() {
    VideoEffectsDraftRegistry.suppress("clip-1", MasterEffectCategory.VIDEO)
    VideoEffectsDraftRegistry.clear()
    assertFalse(VideoEffectsDraftRegistry.isActive)
    assertNull(VideoEffectsDraftRegistry.suppressedCategoryFor("clip-1"))
  }

  @Test
  fun `blocking consumers never see the suppression (export isolation)`() {
    VideoEffectsDraftRegistry.suppress("clip-1", MasterEffectCategory.VIDEO)
    try {
      assertNull(VideoEffectsDraftRegistry.draftFor("clip-1", blocking = true))
      assertNull(VideoEffectsDraftRegistry.draftFor("clip-1", blocking = false))
    } finally {
      VideoEffectsDraftRegistry.clear()
    }
  }
}
