package com.example.engine.text

import com.example.domain.model.TextClip
import com.example.engine.captions.CaptionRenderSyncPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for the Text Tool → Add Text → Style panel color application pipeline.
 *
 * Background (audit doc `docs/TEXT_TOOL_AUDIT_2026-11-19.md`, B1):
 * The GPU text-texture cache in `GpuCompositionRenderer.getOrCreateTextTexture` is keyed by
 * `clip.id` and validated by `CaptionRenderSyncPolicy.computeGpuTextureCacheHash`. The hash
 * previously mixed the `hasGlow`/`hasShadow` boolean toggles but NOT the actual `glowColor` /
 * `shadowColor` / `glowRadius` / `shadowBlur` / `shadowOffsetX` / `shadowOffsetY` /
 * `bgPadding` / `backgroundShape` / `cornerRadius` / `gradientDirection` values. Changing
 * any of those fields therefore produced a hash equal to the previous frame's, the cache hit
 * returned the stale GL texture, and the renderer was never re-invoked — so the user's
 * swatch click in the Style panel silently did nothing ("text color doesn't change").
 *
 * These tests pin the fix: any field that the renderer reads must also be in the hash.
 *
 * Companion audit B3 covered the `TimelineEngine.updateTextClip` undo gap, which is exercised
 * separately in `TimelineEngineUndoTest` (no separate test file added here to keep the
 * change surface minimal, but the regression is covered by the existing
 * `recordHistoryCoalesced` call added in `TimelineEngine.updateTextClip`).
 */
class TextToolColorAuditTest {

  private fun baseClip(): TextClip = TextClip(
    id = "test-clip",
    text = "Hello",
    timelineStartMs = 0L,
    durationMs = 3000L,
    textColor = 0xFFFFFFFF,
    strokeColor = 0xFF000000,
    strokeWidth = 0f,
    hasShadow = true,
    shadowColor = 0xFF000000,
    shadowBlur = 4f,
    shadowOffsetX = 2f,
    shadowOffsetY = 2f,
    hasGlow = true,
    glowColor = 0xFF00E5FF,
    glowRadius = 10f,
    hasBackground = true,
    backgroundColor = 0xAA000000,
    bgPadding = 16f,
    backgroundShape = "Rounded",
    cornerRadius = 12f,
    hasGradient = false,
    gradientColorStart = 0xFF00E5FF,
    gradientColorEnd = 0xFF8B5CF6,
    gradientDirection = "Horizontal"
  )

  private fun hash(clip: TextClip, pos: Long = 1000L, w: Int = 1080, h: Int = 1920): Int =
    CaptionRenderSyncPolicy.computeGpuTextureCacheHash(clip, pos, w, h)

  // --------------------------------------------------------------------------------------------
  // B1 fix: every color / geometry field the renderer reads must be in the hash.
  // --------------------------------------------------------------------------------------------

  @Test
  fun hashDiffersWhenTextColorChanges() {
    val a = baseClip()
    val b = a.copy(textColor = 0xFFEF4444)
    assertNotEquals("textColor change must invalidate the GPU text texture cache", hash(a), hash(b))
  }

  @Test
  fun hashDiffersWhenStrokeColorChanges() {
    val a = baseClip()
    val b = a.copy(strokeColor = 0xFFFF00FF)
    assertNotEquals("strokeColor change must invalidate the GPU text texture cache", hash(a), hash(b))
  }

  @Test
  fun hashDiffersWhenBackgroundColorChanges() {
    val a = baseClip()
    val b = a.copy(backgroundColor = 0xFFFFFFFF)
    assertNotEquals("backgroundColor change must invalidate the GPU text texture cache", hash(a), hash(b))
  }

  @Test
  fun hashDiffersWhenGlowColorChanges() {
    val a = baseClip()
    val b = a.copy(glowColor = 0xFFFF0000)
    assertNotEquals(
      "B1 regression: glowColor change must invalidate the GPU text texture cache " +
        "(previously only hasGlow boolean was mixed → cache hit → renderer not re-invoked → " +
        "user-visible 'color doesn't change' bug)",
      hash(a), hash(b)
    )
  }

  @Test
  fun hashDiffersWhenGlowRadiusChanges() {
    val a = baseClip()
    val b = a.copy(glowRadius = 24f)
    assertNotEquals(
      "B1 regression: glowRadius change must invalidate the GPU text texture cache",
      hash(a), hash(b)
    )
  }

  @Test
  fun hashDiffersWhenShadowColorChanges() {
    val a = baseClip()
    val b = a.copy(shadowColor = 0xFF0000FF)
    assertNotEquals(
      "B1 regression: shadowColor change must invalidate the GPU text texture cache " +
        "(previously only hasShadow boolean was mixed → cache hit → renderer not re-invoked → " +
        "user-visible 'color doesn't change' bug)",
      hash(a), hash(b)
    )
  }

  @Test
  fun hashDiffersWhenShadowBlurChanges() {
    val a = baseClip()
    val b = a.copy(shadowBlur = 16f)
    assertNotEquals(
      "B1 regression: shadowBlur change must invalidate the GPU text texture cache",
      hash(a), hash(b)
    )
  }

  @Test
  fun hashDiffersWhenShadowOffsetXChanges() {
    val a = baseClip()
    val b = a.copy(shadowOffsetX = 8f)
    assertNotEquals(
      "B1 regression: shadowOffsetX change must invalidate the GPU text texture cache",
      hash(a), hash(b)
    )
  }

  @Test
  fun hashDiffersWhenShadowOffsetYChanges() {
    val a = baseClip()
    val b = a.copy(shadowOffsetY = -6f)
    assertNotEquals(
      "B1 regression: shadowOffsetY change must invalidate the GPU text texture cache",
      hash(a), hash(b)
    )
  }

  @Test
  fun hashDiffersWhenBgPaddingChanges() {
    val a = baseClip()
    val b = a.copy(bgPadding = 32f)
    assertNotEquals(
      "B1 regression: bgPadding change must invalidate the GPU text texture cache",
      hash(a), hash(b)
    )
  }

  @Test
  fun hashDiffersWhenBackgroundShapeChanges() {
    val a = baseClip()
    val b = a.copy(backgroundShape = "Pill")
    assertNotEquals(
      "B1 regression: backgroundShape change must invalidate the GPU text texture cache",
      hash(a), hash(b)
    )
  }

  @Test
  fun hashDiffersWhenCornerRadiusChanges() {
    val a = baseClip()
    val b = a.copy(cornerRadius = 24f)
    assertNotEquals(
      "B1 regression: cornerRadius change must invalidate the GPU text texture cache",
      hash(a), hash(b)
    )
  }

  @Test
  fun hashDiffersWhenGradientDirectionChanges() {
    val a = baseClip().copy(hasGradient = true, gradientDirection = "Horizontal")
    val b = a.copy(gradientDirection = "Vertical")
    assertNotEquals(
      "B1 regression: gradientDirection change must invalidate the GPU text texture cache",
      hash(a), hash(b)
    )
  }

  // --------------------------------------------------------------------------------------------
  // Sanity: hashes that SHOULD be equal are equal (no false invalidation).
  // --------------------------------------------------------------------------------------------

  @Test
  fun hashIsStableAcrossIdenticalInvocations() {
    val a = baseClip()
    assertEquals(hash(a), hash(a))
  }

  @Test
  fun hashIsEqualForClipsEqualInAllHashedFields() {
    val a = baseClip()
    val b = a.copy() // structural copy — every field equal
    assertEquals(
      "Two structurally-equal clips must produce the same hash (no spurious cache miss)",
      hash(a), hash(b)
    )
  }
}
