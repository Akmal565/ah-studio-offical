package com.example.engine.export

import com.example.domain.model.ExportQuality
import com.example.domain.model.FrameRate
import com.example.domain.model.Resolution
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the CapCut-style export presets: what each one resolves to, that High Quality never REDUCES
 * a project canvas (the spec forbids silently lowering resolution or frame rate), and that the
 * panel's preset auto-detection round-trips.
 */
class ExportPresetsTest {

  // ------------------------------------------------------------------- Fast

  @Test
  fun fastIs720p30CompatibleH264() {
    val config = ExportPreset.FAST.configFor(Resolution.RES_4K, FrameRate.FPS_60)
    assertEquals(Resolution.RES_720P, config.resolution)
    assertEquals(FrameRate.FPS_30, config.frameRate)
    // "Compatible H.264 encoding" is an explicit codec choice, not the auto heuristic.
    assertEquals(CodecProfile.H264_AVC, config.codecProfile)
    // No unnecessarily expensive encoding on the Fast path.
    assertEquals(ExportQuality.STANDARD, config.quality)
  }

  // ------------------------------------------------------------- Recommended

  @Test
  fun recommendedIs1080p30Balanced() {
    val config = ExportPreset.RECOMMENDED.configFor(Resolution.RES_720P, FrameRate.FPS_25)
    assertEquals(Resolution.RES_1080P, config.resolution)
    assertEquals(FrameRate.FPS_30, config.frameRate)
    assertEquals(CodecProfile.AUTO, config.codecProfile)
    assertEquals(ExportQuality.HIGH, config.quality)
  }

  // ------------------------------------------------------------ High Quality

  @Test
  fun highQualityKeepsLargeProjectCanvasAndFps() {
    val config = ExportPreset.HIGH_QUALITY.configFor(Resolution.RES_4K, FrameRate.FPS_60)
    // Never silently reduce: a 4K project stays 4K, project fps is preserved.
    assertEquals(Resolution.RES_4K, config.resolution)
    assertEquals(FrameRate.FPS_60, config.frameRate)
    assertEquals(ExportQuality.ULTRA, config.quality)
  }

  @Test
  fun highQualityUpgradesSmallCanvasTo1080pNeverDown() {
    assertEquals(Resolution.RES_1080P, ExportPreset.atLeastFullHd(Resolution.RES_480P))
    assertEquals(Resolution.RES_1080P, ExportPreset.atLeastFullHd(Resolution.RES_720P))
    assertEquals(Resolution.RES_1080P, ExportPreset.atLeastFullHd(Resolution.RES_1080P))
    assertEquals(Resolution.RES_2K, ExportPreset.atLeastFullHd(Resolution.RES_2K))
    assertEquals(Resolution.RES_VERTICAL_4K, ExportPreset.atLeastFullHd(Resolution.RES_VERTICAL_4K))
    assertEquals(Resolution.RES_SQUARE_2K, ExportPreset.atLeastFullHd(Resolution.RES_SQUARE_2K))
  }

  @Test
  fun highQualityShortSideIsNeverBelow1080() {
    for (resolution in Resolution.values()) {
      val resolved = ExportPreset.atLeastFullHd(resolution)
      val shortSide = minOf(resolved.width, resolved.height)
      assertTrue(
        "High Quality must never resolve below 1080p, got $resolved for project $resolution",
        shortSide >= 1080
      )
    }
  }

  // ----------------------------------------------------------------- Custom

  @Test
  fun customPreservesTheProjectResolutionAndFrameRate() {
    val config = ExportPreset.CUSTOM.configFor(Resolution.RES_VERTICAL_2K, FrameRate.FPS_50)
    assertEquals(Resolution.RES_VERTICAL_2K, config.resolution)
    assertEquals(FrameRate.FPS_50, config.frameRate)
  }

  // ----------------------------------------------------------------- detect

  @Test
  fun detectRoundTripsEachPreset() {
    for (preset in listOf(ExportPreset.FAST, ExportPreset.RECOMMENDED, ExportPreset.HIGH_QUALITY)) {
      val projectRes = if (preset == ExportPreset.HIGH_QUALITY) Resolution.RES_4K else Resolution.RES_1080P
      val projectFps = if (preset == ExportPreset.HIGH_QUALITY) FrameRate.FPS_60 else FrameRate.FPS_30
      val config = preset.configFor(projectRes, projectFps)
      assertEquals(preset, ExportPreset.detect(config, projectRes, projectFps))
    }
  }

  @Test
  fun detectReturnsCustomForArbitraryManualSettings() {
    val manual = ExportConfig(
      resolution = Resolution.RES_2K,
      frameRate = FrameRate.FPS_25,
      quality = ExportQuality.DRAFT,
      customBitrateKbps = 7_500,
      codecProfile = CodecProfile.H265_HEVC
    )
    assertEquals(ExportPreset.CUSTOM, ExportPreset.detect(manual, Resolution.RES_2K, FrameRate.FPS_25))
  }

  @Test
  fun detectIsNotFooledByAMismatchedFps() {
    // A 1080p project exported at 60 FPS is NOT the Recommended preset (30 FPS) even if the user
    // then re-picks 1080p/High/Auto by hand: the panel must show Custom, not a false preset match.
    val config = ExportPreset.RECOMMENDED.configFor(Resolution.RES_1080P, FrameRate.FPS_30)
      .copy(frameRate = FrameRate.FPS_60)
    assertNotEquals(ExportPreset.RECOMMENDED, ExportPreset.detect(config, Resolution.RES_1080P, FrameRate.FPS_30))
  }
}
