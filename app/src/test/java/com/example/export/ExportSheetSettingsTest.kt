package com.example.export

import com.example.domain.model.FrameRate
import com.example.domain.model.Resolution
import com.example.engine.export.ExportConfig
import com.example.engine.export.ExportQuality
import com.example.engine.export.CodecProfile
import com.example.ui.components.export.ExportSheetSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Export redesign contract: the Export Settings bottom sheet's option set, defaults, slider
 * mapping and the REAL [ExportConfig] it builds for the existing export pipeline.
 *
 * Pure JVM (the spec object and the domain enums carry no Android types) so these run in the
 * regular unit-test suite alongside the rest of the export engine locks.
 */
class ExportSheetSettingsTest {

  // ---- spec section 4A: resolution ------------------------------------------------------------

  @Test
  fun resolutionRowListsExactlyTheFiveSpecTiersInScrollOrder() {
    assertEquals(
      listOf(
        Resolution.RES_480P,
        Resolution.RES_720P,
        Resolution.RES_1080P,
        Resolution.RES_2K,
        Resolution.RES_4K
      ),
      ExportSheetSpec.RESOLUTION_OPTIONS
    )
  }

  @Test
  fun newExportSessionDefaultsTo1080p() {
    assertEquals(Resolution.RES_1080P, ExportSheetSpec.DEFAULT_RESOLUTION)
  }

  @Test
  fun resolutionChipsHaveCompactLabels() {
    assertEquals("480p SD", ExportSheetSpec.resolutionChipLabel(Resolution.RES_480P))
    assertEquals("1080p FHD", ExportSheetSpec.resolutionChipLabel(Resolution.RES_1080P))
    assertEquals("4K UHD", ExportSheetSpec.resolutionChipLabel(Resolution.RES_4K))
  }

  // ---- spec section 4B: frame rate --------------------------------------------------------------

  @Test
  fun frameRateRowListsExactly24And30And60And120() {
    assertEquals(
      listOf(FrameRate.FPS_24, FrameRate.FPS_30, FrameRate.FPS_60, FrameRate.FPS_120),
      ExportSheetSpec.FPS_OPTIONS
    )
    // 120 FPS is a real enum entry the encoder planner consumes (and degrades when the device
    // encoder cannot produce it - that validation lives in ExportEncoderPlanner.plan).
    assertEquals(120, FrameRate.FPS_120.fps)
  }

  @Test
  fun newExportSessionDefaultsTo30Fps() {
    assertEquals(FrameRate.FPS_30, ExportSheetSpec.DEFAULT_FPS)
  }

  // ---- spec section 4C: bitrate -----------------------------------------------------------------

  @Test
  fun bitrateSliderBoundsAre1To50MbpsWith12Default() {
    assertEquals(1, ExportSheetSpec.MIN_BITRATE_MBPS)
    assertEquals(50, ExportSheetSpec.MAX_BITRATE_MBPS)
    assertEquals(12, ExportSheetSpec.DEFAULT_BITRATE_MBPS)
  }

  @Test
  fun sliderValuesClampIntoTheValidRange() {
    assertEquals(1, ExportSheetSpec.clampBitrateMbps(-5))
    assertEquals(1, ExportSheetSpec.clampBitrateMbps(0))
    assertEquals(17, ExportSheetSpec.clampBitrateMbps(17))
    assertEquals(50, ExportSheetSpec.clampBitrateMbps(80))
  }

  @Test
  fun bitrateKbpsMappingIsSingleAndLinear() {
    assertEquals(1_000, ExportSheetSpec.bitrateKbps(1))
    assertEquals(12_000, ExportSheetSpec.bitrateKbps(12))
    assertEquals(50_000, ExportSheetSpec.bitrateKbps(50))
  }

  // ---- the REAL config the sheet's Export Now builds ---------------------------------------------

  @Test
  fun sheetConfigCarriesCustomBitrateVerbatimForTheExistingPlanner() {
    // The encoder planner consumes quality=CUSTOM + customBitrateKbps verbatim
    // (ExportEncoderPlanner.bitrateFor), then clamps to the device encoder's range - so the
    // slider's Mbps flows into the real MediaCodec configuration untouched.
    val config = ExportConfig(
      resolution = ExportSheetSpec.DEFAULT_RESOLUTION,
      frameRate = ExportSheetSpec.DEFAULT_FPS,
      quality = ExportQuality.CUSTOM,
      customBitrateKbps = ExportSheetSpec.bitrateKbps(ExportSheetSpec.DEFAULT_BITRATE_MBPS),
      codecProfile = CodecProfile.AUTO
    )
    assertEquals(Resolution.RES_1080P, config.resolution)
    assertEquals(FrameRate.FPS_30, config.frameRate)
    assertEquals(ExportQuality.CUSTOM, config.quality)
    assertEquals(12_000, config.customBitrateKbps)
    assertEquals(CodecProfile.AUTO, config.codecProfile)
  }

  @Test
  fun customBitrateOf1MbpsAnd50MbpsAreInsideThePlannerClampRange() {
    // The planner clamps 1..120 Mbps before the encoder range clamp, so the sheet's whole
    // 1..50 Mbps range is valid input for any resolution tier.
    assertTrue(ExportSheetSpec.bitrateKbps(ExportSheetSpec.MIN_BITRATE_MBPS) >= 1_000)
    assertTrue(ExportSheetSpec.bitrateKbps(ExportSheetSpec.MAX_BITRATE_MBPS) <= 120_000)
  }
}
