package com.example.engine.preview

import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import com.example.domain.model.EffectClip
import com.example.domain.model.EffectType
import com.example.domain.model.VideoClip
import com.example.engine.composition.ComposedEffect
import com.example.engine.composition.ComposedFrame
import com.example.engine.composition.ComposedOverlay
import com.example.engine.effects.master.MasterEffectCategory
import com.example.engine.effects.master.MasterEffectRegistry
import com.example.engine.effects.master.VideoEffectsDraft
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The tap-preview draft merge rule (8-agent Effects Engine audit): a Video/Photo draft resolves
 * against EVERY visible media layer - the main clip AND each visible overlay. Before the fix the
 * merge only ever consulted the MAIN clip's id, so tapping an effect with an overlay selected
 * (video or image) silently showed nothing, and None never restored the committed effect.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VideoEffectDraftMergeTest {

  private val mainClip = VideoClip(id = "v1", name = "Main", uri = "u1", durationMs = 4000L, timelineStartMs = 0L)
  private val overlayClip = VideoClip(
    id = "ov1", name = "Overlay image", uri = "file://overlay.png",
    durationMs = 4000L, timelineStartMs = 1000L, isVideo = false
  )

  @Before
  fun cleanRegistry() {
    com.example.engine.effects.master.VideoEffectsDraftRegistry.clear()
  }

  private fun overlay() = ComposedOverlay(
    clip = overlayClip,
    sourcePosMs = 0L,
    posX = 0f, posY = 0f, scaleX = 0.5f, scaleY = 0.5f,
    rotation = 0f, opacity = 1f, blendMode = "Normal"
  )

  private fun frame(
    posMs: Long = 2000L,
    activeClip: VideoClip? = mainClip,
    overlays: List<ComposedOverlay> = emptyList(),
    effects: List<ComposedEffect> = emptyList()
  ): ComposedFrame = ComposedFrame(
    timelinePosMs = posMs,
    activeClip = activeClip,
    clipSourcePosMs = 0L,
    activeOverlays = overlays,
    activeTexts = emptyList(),
    activeStickers = emptyList(),
    activeTransition = null,
    activeEffects = effects,
    colorMatrix = ColorMatrix(),
    colorFilter = ColorMatrixColorFilter(ColorMatrix())
  )

  private fun committed(id: String, target: String?, type: EffectType = EffectType.GLITCH) =
    ComposedEffect(
      clip = EffectClip(id = id, effectType = type, targetClipId = target),
      effectType = type,
      intensity = 0.9f,
      timeInEffectMs = 0L,
      progress = 0f
    )

  private fun glitch() = MasterEffectRegistry.findById("video_glitch")!!

  private fun merge(
    frame: ComposedFrame,
    draftFor: (String) -> VideoEffectsDraft? = { null },
    suppressedFor: (String) -> MasterEffectCategory? = { null }
  ): ComposedFrame = VideoEffectDraftMerge.merge(frame, draftFor, suppressedFor)

  @Test
  fun overlayDraftMergesWithTheOverlayWindowAndTarget() {
    val draft = VideoEffectsDraft(clipId = "ov1", definition = glitch(), intensity = 0.7f)
    val merged = merge(
      frame(overlays = listOf(overlay())),
      draftFor = { id -> if (id == "ov1") draft else null }
    )

    val synthetic = merged.activeEffects.single { it.clip.id.startsWith("draft_") }
    assertEquals("the draft must target the overlay, not the main clip", "ov1", synthetic.clip.targetClipId)
    assertEquals("the synthetic window follows the HOST clip's window", 1000L, synthetic.clip.timelineStartMs)
    assertEquals(4000L, synthetic.clip.durationMs)
    assertEquals(0.7f, synthetic.intensity, 0.001f)
    assertEquals("timeInEffect advances from the overlay's own start", 1000L, synthetic.timeInEffectMs)
  }

  @Test
  fun mainDraftKeepsItsHistoricFrameWideReplacementScope() {
    // The main clip's draft branch is a 1:1 extraction of the pre-fix behaviour: a main draft
    // replaces EVERY same-category effect in the frame (including overlay-targeted ones).
    val draft = VideoEffectsDraft(clipId = "v1", definition = glitch(), intensity = 0.6f)
    val merged = merge(
      frame(
        overlays = listOf(overlay()),
        effects = listOf(
          committed("committed_ov", target = "ov1"),
          committed("committed_main", target = "v1")
        )
      ),
      draftFor = { id -> if (id == "v1") draft else null }
    )
    val ids = merged.activeEffects.map { it.clip.id }
    assertEquals(listOf("draft_video_glitch_v1"), ids)
    assertEquals("the main draft targets the main clip", "v1", merged.activeEffects.single().clip.targetClipId)
  }

  @Test
  fun overlayDraftReplacesOnlyTheOverlaySameCategoryCommittedEffect() {
    val draft = VideoEffectsDraft(clipId = "ov1", definition = glitch(), intensity = 0.7f)
    val merged = merge(
      frame(
        overlays = listOf(overlay()),
        effects = listOf(
          committed("committed_ov", target = "ov1"),
          committed("committed_main", target = "v1")
        )
      ),
      draftFor = { id -> if (id == "ov1") draft else null }
    )

    val ids = merged.activeEffects.map { it.clip.id }
    assertTrue(
      "the overlay's committed effect is replaced by the draft",
      ids.contains("draft_video_glitch_ov1")
    )
    assertTrue(
      "a main-clip draft commit must survive an overlay draft (different target)",
      ids.contains("committed_main")
    )
    assertTrue(!ids.contains("committed_ov"))
  }

  @Test
  fun noneSuppressionOnOverlayHidesOnlyTheOverlayEffect() {
    val merged = merge(
      frame(
        overlays = listOf(overlay()),
        effects = listOf(
          committed("committed_ov", target = "ov1"),
          committed("committed_main", target = "v1")
        )
      ),
      suppressedFor = { id -> if (id == "ov1") MasterEffectCategory.VIDEO else null }
    )

    val ids = merged.activeEffects.map { it.clip.id }
    assertTrue(
      "None on an overlay must NOT hide the main picture's own effect",
      ids.contains("committed_main")
    )
    assertTrue(!ids.contains("committed_ov"))
    assertTrue("no synthetic draft while suppressing", merged.activeEffects.none { it.clip.id.startsWith("draft_") })
  }

  @Test
  fun noneSuppressionOnMainKeepsItsHistoricFrameWideScope() {
    val merged = merge(
      frame(
        overlays = listOf(overlay()),
        effects = listOf(
          committed("committed_ov", target = "ov1"),
          committed("committed_main", target = "v1")
        )
      ),
      suppressedFor = { id -> if (id == "v1") MasterEffectCategory.VIDEO else null }
    )

    assertTrue(
      "main-clip suppression keeps the historic behaviour: every same-category effect is hidden",
      merged.activeEffects.isEmpty()
    )
  }

  @Test
  fun overlayDraftMergesEvenWithoutAnActiveMainClip() {
    // Overlay-only stretch of the timeline (the main track has a gap): the old merge returned
    // early on the missing main clip, so an overlay draft could never preview there.
    val draft = VideoEffectsDraft(clipId = "ov1", definition = glitch(), intensity = 0.5f)
    val merged = merge(
      frame(activeClip = null, overlays = listOf(overlay())),
      draftFor = { id -> if (id == "ov1") draft else null }
    )
    assertTrue(merged.activeEffects.any { it.clip.id.startsWith("draft_") && it.clip.targetClipId == "ov1" })
  }

  @Test
  fun draftForAnInvisibleClipLeavesTheFrameUntouched() {
    val draft = VideoEffectsDraft(clipId = "ghost", definition = glitch(), intensity = 0.5f)
    val original = frame(overlays = listOf(overlay()))
    val merged = merge(
      original,
      draftFor = { id -> if (id == "ghost") draft else null }
    )
    assertSame("no candidate matches the ghost draft - frame unchanged", original, merged)
  }

  @Test
  fun emptyFrameIsReturnedUnchanged() {
    val original = frame(activeClip = null)
    assertSame(original, merge(original))
  }

  @Test
  fun overlayImageDraftCarriesThePhotoCategoryColour() {
    // PHOTO category effects target image clips: the synthetic clip must carry the colour the
    // panel drafted, exactly like the committed EffectClip does.
    val sepia = MasterEffectRegistry.findById("photo_sepia")!!
    val draft = VideoEffectsDraft(clipId = "ov1", definition = sepia, intensity = 0.8f, colorArgb = 0xFF112233)
    val merged = merge(
      frame(overlays = listOf(overlay())),
      draftFor = { id -> if (id == "ov1") draft else null }
    )
    val synthetic = merged.activeEffects.single { it.clip.id.startsWith("draft_") }
    assertEquals(0xFF112233, synthetic.clip.colorArgb)
    assertNull("no committed same-category effect existed to replace", merged.activeEffects.firstOrNull {
      it.clip.id != synthetic.clip.id && it.clip.targetClipId == "ov1"
    })
  }
}
