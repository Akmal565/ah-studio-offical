package com.ahstudio.face.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Regression tests for the AR Face Filters Reset pipeline.
 *
 * Background (audit doc `docs/AR_FILTERS_RESET_AUDIT_2026-11-19.md`, B1):
 * The top "Reset" button in `ArEffectSelectorPanel.kt:92-103` only called
 * `viewModel.selectArFilter(null)` which clears the UI selection state
 * (`_activeArFilter`), but did NOT call `viewModel.removeArFilterFromClip()`
 * which would actually clear the timeline's `arOverlay` field, `_arApplied`,
 * and `ArOverlayRegistry`. The user reported "the AR filter is selected but
 * cannot be removed from the video" — the panel showed no selection but the
 * GL compositor kept drawing the filter on every frame because
 * `ArOverlayRegistry.paramsFor(clip.id)` still returned the params.
 *
 * The fix adds an `else { removeArFilterFromClip(); reset sliders }` branch
 * to `selectArFilter(filter)`, so both the Reset button AND the tap-to-
 * deselect card path now actually clear the timeline. These tests pin the
 * data-layer contract the fix depends on:
 *
 *  1. `ArOverlayCodec.encode(null)` returns null and `decode(null)` returns
 *     null (so `commitArOverlay(clipId, null)` writes null to the timeline
 *     AND `_arApplied.value - clipId` correctly removes the entry).
 *  2. `ArOverlayCodec.encode` round-trips through `decode` for any params.
 *  3. `ArOverlayRegistry.update(map - clipId)` makes `paramsFor(clipId)`
 *     return null (so the GPU stage short-circuits at `render` L68).
 *  4. `ArOverlayRegistry.update(emptyMap())` makes `paramsFor(any)` return null.
 *
 * The full chain (`selectArFilter(null)` → `removeArFilterFromClip()` →
 * `commitArOverlay(clip.id, null)` → `ArOverlayRegistry.update`) requires
 * a `StudioViewModel` instance which is JVM-test-incompatible (Android
 * dependencies), so these tests pin the pure-Kotlin codec + registry layer
 * that the chain depends on.
 */
class ArFilterResetPipelineTest {

  @Test
  fun encodeReturnsNullForNullParams() {
    assertNull("encode(null) must return null so commitArOverlay writes null to the timeline", ArOverlayCodec.encode(null))
  }

  @Test
  fun encodeReturnsNullForBlankFilterId() {
    val p = ArOverlayParams(filterId = "", scale = 1f, offsetY = 0f, opacity = 1f)
    assertNull(
      "encode(blank filterId) must return null — ArOverlayCodec.encode guards against blank ids",
      ArOverlayCodec.encode(p),
    )
  }

  @Test
  fun decodeReturnsNullForNullInput() {
    assertNull(ArOverlayCodec.decode(null))
  }

  @Test
  fun decodeReturnsNullForBlankInput() {
    assertNull(ArOverlayCodec.decode(""))
    assertNull(ArOverlayCodec.decode("   "))
  }

  @Test
  fun encodeDecodeRoundTripsForValidParams() {
    val original = ArOverlayParams(filterId = "cat_ears", scale = 1.2f, offsetY = 0.1f, opacity = 0.8f)
    val encoded = ArOverlayCodec.encode(original)
    assertNotNull("encode(valid params) must return non-null JSON", encoded)
    val decoded = ArOverlayCodec.decode(encoded)
    assertNotNull("decode(encoded) must return non-null params", decoded)
    assertEquals(original.filterId, decoded!!.filterId)
    assertEquals(original.scale, decoded.scale, 0.001f)
    assertEquals(original.offsetY, decoded.offsetY, 0.001f)
    assertEquals(original.opacity, decoded.opacity, 0.001f)
  }

  @Test
  fun encodeDecodeRoundTripsForDefaultParams() {
    val original = ArOverlayParams(filterId = "mosaic")
    val encoded = ArOverlayCodec.encode(original)
    assertNotNull(encoded)
    val decoded = ArOverlayCodec.decode(encoded)
    assertNotNull(decoded)
    assertEquals("mosaic", decoded!!.filterId)
    assertEquals(1f, decoded.scale, 0.001f)
    assertEquals(0f, decoded.offsetY, 0.001f)
    assertEquals(1f, decoded.opacity, 0.001f)
  }

  @Test
  fun decodeClampsOutOfRangeValuesToDefaults() {
    val encoded = "cat_ears|10.0|5.0|2.0"
    val decoded = ArOverlayCodec.decode(encoded)
    assertNotNull(decoded)
    assertEquals("cat_ears", decoded!!.filterId)
    // scale clamped to [0.2, 4.0]
    assertEquals(4f, decoded.scale, 0.001f)
    // offsetY clamped to [-2.0, 2.0]
    assertEquals(2f, decoded.offsetY, 0.001f)
    // opacity clamped to [0.1, 1.0]
    assertEquals(1f, decoded.opacity, 0.001f)
  }

  @Test
  fun decodeFallsBackToDefaultsForMalformedNumbers() {
    val encoded = "cat_ears|not_a_number|also_bad|invalid"
    val decoded = ArOverlayCodec.decode(encoded)
    assertNotNull(decoded)
    assertEquals("cat_ears", decoded!!.filterId)
    assertEquals(1f, decoded.scale, 0.001f)
    assertEquals(0f, decoded.offsetY, 0.001f)
    assertEquals(1f, decoded.opacity, 0.001f)
  }

  @Test
  fun registryUpdateRemovingClipMakesParamsForReturnNull() {
    // Simulate the chain after `selectArFilter(null)` -> `removeArFilterFromClip()` ->
    // `commitArOverlay(clip.id, null)` -> `_arApplied.value = _arApplied.value - clipId`
    // -> `ArOverlayRegistry.update(_arApplied.value)`.
    val clipId = "clip-1"
    val params = ArOverlayParams(filterId = "cat_ears", scale = 1.2f, offsetY = 0.1f, opacity = 0.8f)
    ArOverlayRegistry.update(mapOf(clipId to params))
    assertNotNull("after applying, paramsFor must return the params", ArOverlayRegistry.paramsFor(clipId))

    // The removal chain: `_arApplied.value = _arApplied.value - clipId` produces an empty map
    // when only this clip had a filter. `ArOverlayRegistry.update(emptyMap())` makes
    // paramsFor return null — so the GPU stage short-circuits at render L68.
    ArOverlayRegistry.update(emptyMap())
    assertNull(
      "after removal, paramsFor must return null so the GPU stage short-circuits at render L68 " +
        "and the AR layer is not added to the compositor's layer list",
      ArOverlayRegistry.paramsFor(clipId),
    )
  }

  @Test
  fun registryUpdatePreservingOtherClipsMakesParamsForReturnNullOnlyForRemovedClip() {
    // Multi-clip scenario: user has applied AR filters to two clips, removes one via Reset.
    val clipA = "clip-A"
    val clipB = "clip-B"
    val paramsA = ArOverlayParams(filterId = "cat_ears")
    val paramsB = ArOverlayParams(filterId = "dog_nose")
    ArOverlayRegistry.update(mapOf(clipA to paramsA, clipB to paramsB))

    // Simulate `_arApplied.value = _arApplied.value - clipA` then `update(_arApplied.value)`
    ArOverlayRegistry.update(mapOf(clipB to paramsB))

    assertNull(
      "removed clip's params must be null (the user's Reset worked on this clip)",
      ArOverlayRegistry.paramsFor(clipA),
    )
    assertNotNull(
      "other clips must keep their filters (Reset operates on the selected clip only)",
      ArOverlayRegistry.paramsFor(clipB),
    )
  }

  @Test
  fun registryClearMakesParamsForReturnNullForAllClips() {
    val clipId = "clip-1"
    ArOverlayRegistry.update(mapOf(clipId to ArOverlayParams(filterId = "mosaic")))
    ArOverlayRegistry.clear()
    assertNull(ArOverlayRegistry.paramsFor(clipId))
    assertNull(ArOverlayRegistry.paramsFor("any-other-clip"))
  }

  @Test
  fun registryParamsForReturnsNullForNullOrBlankClipId() {
    ArOverlayRegistry.update(mapOf("clip-1" to ArOverlayParams(filterId = "mosaic")))
    assertNull("paramsFor(null) must return null (defensive, never throws)", ArOverlayRegistry.paramsFor(null))
    assertNull("paramsFor(blank) must return null (defensive, never throws)", ArOverlayRegistry.paramsFor(""))
  }
}
