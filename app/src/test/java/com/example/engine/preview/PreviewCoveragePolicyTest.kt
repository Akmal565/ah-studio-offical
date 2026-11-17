package com.example.engine.preview

import com.ahstudio.color.core.ColorState
import com.ahstudio.color.core.LutState
import com.ahstudio.color.serialize.ColorStateCodec
import com.ahstudio.face.deformation.DeformationCodec
import com.ahstudio.face.deformation.DeformationParams
import com.example.domain.model.EffectClip
import com.example.domain.model.FilterSettings
import com.example.domain.model.FilterType
import com.example.domain.model.Timeline
import com.example.domain.model.VideoAdjustments
import com.example.domain.model.VideoClip
import com.example.engine.effects.BodyReshapeCodec
import com.example.engine.effects.BodyReshapeParams
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the widened preview/export parity rule: every effect the plain player path cannot draw
 * must flip [PreviewCompositionPolicy.requiresCompositor] (through [PreviewCoveragePolicy]), so
 * applying it from the effects panel is visible in the live preview immediately — not only in
 * the export. Chroma key / background removal keep their own (already tested) rule.
 */
class PreviewCoveragePolicyTest {

  private fun clip(id: String) =
    VideoClip(id = id, uri = "file:///$id.mp4", name = id)

  @Test
  fun aPlainProjectStaysOnThePlayerPath() {
    assertFalse(PreviewCoveragePolicy.requiresComposition(Timeline(videoClips = listOf(clip("a")))))
  }

  @Test
  fun faceAndBodyReshapeRequireComposition() {
    val faceJson = DeformationCodec.encode(DeformationParams(eyeEnlarge = 0.4f))
    assertTrue(
      PreviewCoveragePolicy.requiresComposition(
        Timeline(videoClips = listOf(clip("a").copy(faceReshape = faceJson)))
      )
    )
    val bodyJson = BodyReshapeCodec.encode(BodyReshapeParams(waist = 0.5f))
    assertTrue(
      PreviewCoveragePolicy.requiresComposition(
        Timeline(videoClips = listOf(clip("a").copy(bodyReshape = bodyJson)))
      )
    )
  }

  @Test
  fun aClearedFaceReshapeDoesNotForceTheCompositor() {
    // clearCategory writes an all-zero DeformationParams JSON (not null) — it must not
    // keep the compositor switched on forever.
    val cleared = DeformationCodec.encode(DeformationParams())
    assertFalse(
      PreviewCoveragePolicy.requiresComposition(
        Timeline(videoClips = listOf(clip("a").copy(faceReshape = cleared)))
      )
    )
  }

  @Test
  fun arOverlaysRequireComposition() {
    assertTrue(
      PreviewCoveragePolicy.requiresComposition(
        Timeline(videoClips = listOf(clip("a").copy(arOverlay = "{}")))
      )
    )
  }

  @Test
  fun aColourGradeBeyondALutRequiresComposition() {
    val gradeJson = ColorStateCodec.encode(ColorState(exposure = 0.5f))
    assertTrue(
      PreviewCoveragePolicy.requiresComposition(
        Timeline(videoClips = listOf(clip("a").copy(colorGradeJson = gradeJson)))
      )
    )
  }

  @Test
  fun aLutOnlyGradeStaysOnThePlayerPath() {
    val lutOnly = ColorStateCodec.encode(ColorState(lut = LutState(lutId = "teal_orange")))
    assertFalse(
      PreviewCoveragePolicy.requiresComposition(
        Timeline(videoClips = listOf(clip("a").copy(colorGradeJson = lutOnly)))
      )
    )
  }

  @Test
  fun aClipLocalLookOnAnOverlayRequiresComposition() {
    val overlay = clip("o").copy(
      adjustments = VideoAdjustments(brightness = 0.2f),
      filter = FilterSettings(type = com.example.domain.model.FilterType.GLOW)
    )
    assertTrue(PreviewCoveragePolicy.requiresComposition(Timeline(overlayClips = listOf(overlay))))
  }

  // -------------------------------------------------------------------------------------
  // Main-track / project-level looks. The Media3 player path's only success signal for a look
  // graph is a non-throwing setVideoEffects - on the reported device it silently presented no
  // graded frame, so a filter became visible only after another tool activated the compositor.
  // An explicitly set look must therefore render in the compositor (the export renderer), like
  // the overlay-lane look always did.
  // -------------------------------------------------------------------------------------

  @Test
  fun aMainTrackFilterRequiresComposition() {
    assertTrue(
      PreviewCoveragePolicy.requiresComposition(
        Timeline(videoClips = listOf(clip("a").copy(filter = FilterSettings(type = FilterType.GLOW))))
      )
    )
  }

  @Test
  fun aMainTrackColourAdjustmentRequiresComposition() {
    assertTrue(
      PreviewCoveragePolicy.requiresComposition(
        Timeline(videoClips = listOf(clip("a").copy(adjustments = VideoAdjustments(brightness = 0.3f))))
      )
    )
  }

  @Test
  fun aProjectLevelFilterRequiresComposition() {
    // The Filters tools write the project-level look when no clip is targeted; the compositor
    // consumes it via CompositionLookResolver.timelineFallback.
    assertTrue(
      PreviewCoveragePolicy.requiresComposition(
        Timeline(videoClips = listOf(clip("a")), filter = FilterSettings(type = FilterType.GLOW))
      )
    )
  }

  @Test
  fun projectLevelColourAdjustmentsRequireComposition() {
    assertTrue(
      PreviewCoveragePolicy.requiresComposition(
        Timeline(videoClips = listOf(clip("a")), adjustments = VideoAdjustments(saturation = 1.5f))
      )
    )
  }

  @Test
  fun aMainTrackDefaultResetStaysOnThePlayerPath() {
    // A reset writes the defaults back onto the clip - that is not a look, and it must release
    // the compositor again (same rule the overlay term has always used).
    assertFalse(
      PreviewCoveragePolicy.requiresComposition(
        Timeline(videoClips = listOf(clip("a").copy(adjustments = VideoAdjustments(), filter = FilterSettings())))
      )
    )
  }

  @Test
  fun aDisabledOrZeroIntensityMainTrackFilterStaysOnThePlayerPath() {
    assertFalse(
      PreviewCoveragePolicy.requiresComposition(
        Timeline(videoClips = listOf(clip("a").copy(filter = FilterSettings(type = FilterType.GLOW, enabled = false))))
      )
    )
    assertFalse(
      PreviewCoveragePolicy.requiresComposition(
        Timeline(videoClips = listOf(clip("a").copy(filter = FilterSettings(type = FilterType.GLOW, intensity = 0f))))
      )
    )
  }

  @Test
  fun anOverlayCarryingOnlyDefaultLookValuesStaysOnThePlayerPath() {
    // A reset writes the defaults back onto the clip — that is not a look.
    val overlay = clip("o").copy(
      adjustments = VideoAdjustments(),
      filter = FilterSettings()
    )
    assertFalse(PreviewCoveragePolicy.requiresComposition(Timeline(overlayClips = listOf(overlay))))
  }

  @Test
  fun trackedEffectClipsRequireComposition() {
    assertTrue(
      PreviewCoveragePolicy.requiresComposition(
        Timeline(effectClips = listOf(EffectClip(id = "fx1")))
      )
    )
  }

  // -------------------------------------------------------------------------------------
  // Mask & Blend. The shape mask is a fragment-shader uniform block and blending is a GL
  // blend-func — neither exists in the Media3 player graph, so both must flip the preview
  // to the GPU compositor (they already rendered correctly in the export). A reset
  // (shape None / blend Normal) releases the compositor again, like every look term.
  // -------------------------------------------------------------------------------------

  @Test
  fun anEnabledShapeMaskRequiresComposition() {
    val masked = clip("a").copy(
      mask = com.example.domain.model.MaskSettings(
        shape = com.example.domain.model.MaskShape.CIRCLE,
        enabled = true
      )
    )
    assertTrue(PreviewCoveragePolicy.requiresComposition(Timeline(videoClips = listOf(masked))))
  }

  @Test
  fun anEnabledMaskOnAnOverlayRequiresComposition() {
    val masked = clip("o").copy(
      mask = com.example.domain.model.MaskSettings(
        shape = com.example.domain.model.MaskShape.RECTANGLE,
        enabled = true
      )
    )
    assertTrue(PreviewCoveragePolicy.requiresComposition(Timeline(overlayClips = listOf(masked))))
  }

  @Test
  fun aDisabledOrNoneShapeMaskStaysOnThePlayerPath() {
    // The Mask & Blend panel writes enabled=false when the user taps None; defaults written
    // back by a reset must not keep the compositor switched on forever.
    assertFalse(PreviewCoveragePolicy.requiresComposition(Timeline(videoClips = listOf(clip("a")))))
    val none = clip("a").copy(
      mask = com.example.domain.model.MaskSettings(
        shape = com.example.domain.model.MaskShape.CIRCLE,
        enabled = false
      )
    )
    assertFalse(PreviewCoveragePolicy.requiresComposition(Timeline(videoClips = listOf(none))))
  }

  @Test
  fun aNonNormalBlendModeRequiresComposition() {
    assertTrue(
      PreviewCoveragePolicy.requiresComposition(
        Timeline(videoClips = listOf(clip("a").copy(blendMode = "Darken")))
      )
    )
    assertTrue(
      PreviewCoveragePolicy.requiresComposition(
        Timeline(overlayClips = listOf(clip("o").copy(blendMode = "screen")))
      )
    )
  }

  @Test
  fun aNormalBlendModeStaysOnThePlayerPath() {
    assertFalse(
      PreviewCoveragePolicy.requiresComposition(
        Timeline(videoClips = listOf(clip("a").copy(blendMode = "normal")))
      )
    )
  }
}
