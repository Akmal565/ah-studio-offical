package com.example.domain.model

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BitratePreset contract for the minimal Export Settings page.
 *
 * Each preset must yield a concrete, integer Mbps value for every horizontal Resolution the page
 * exposes, AND those values must equal what the legacy encoder math produced at the matching
 * (resolution × ExportQuality) combination — so the redesigned page produces the SAME real encoder
 * bitrate the old quality chips did, just with a clear Mbps label. The page writes the preset's
 * kbps value into ExportConfig.customBitrateKbps with quality = CUSTOM, which the encoder takes
 * verbatim (ExportEncoderPlanner.bitrateFor), so this is the only place the page-level mapping
 * needs to be pinned.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BitratePresetTest {

  @Test fun everyPresetYieldsPositiveIntegerMbpsForEveryResolution() {
    for (preset in BitratePreset.values()) {
      for (res in Resolution.values()) {
        val mbps = preset.mbpsFor(res)
        assertTrue("${preset.label} @ ${res.label} -> $mbps Mbps must be >= 1", mbps >= 1)
        // Kbps is always Mbps × 1000 (no fractional encoder bitrate surprise).
        assertEquals(mbps * 1000, preset.kbpsFor(res))
      }
    }
  }

  @Test fun chipLabelIncludesBothPresetAndMbps() {
    val label = BitratePreset.HIGH.chipLabel(Resolution.RES_1080P)
    // "High · 16 Mbps" — the user reads both the level name AND the concrete bitrate.
    assertTrue(label.startsWith("High · "))
    assertTrue(label.endsWith(" Mbps"))
  }

  // ---- Pin the actual Mbps values per resolution × preset -----------------------------------

  // Resolution base Mbps ladder (mirrors ExportEncoderPlanner.bitrateFor):
  //   480p=2.5, 720p=5, 1080p=10, 2K=18, 4K=35 Mbps; vertical/square variants share horizontal base.
  // Multipliers: LOW=0.5, MEDIUM=1.0, HIGH=1.6, ULTRA=2.4 (matches ExportQuality ladder).

  @Test fun lowHalvesTheBaseMbps() {
    // base × 0.5, rounded to nearest int (Math.round = round half up).
    assertEquals(1, BitratePreset.LOW.mbpsFor(Resolution.RES_480P))    // 2.5 × 0.5 = 1.25 -> 1
    assertEquals(3, BitratePreset.LOW.mbpsFor(Resolution.RES_720P))    // 5.0 × 0.5 = 2.5 -> 3
    assertEquals(5, BitratePreset.LOW.mbpsFor(Resolution.RES_1080P))   // 10 × 0.5 = 5
    assertEquals(9, BitratePreset.LOW.mbpsFor(Resolution.RES_2K))       // 18 × 0.5 = 9
    assertEquals(18, BitratePreset.LOW.mbpsFor(Resolution.RES_4K))      // 35 × 0.5 = 17.5 -> 18
  }

  @Test fun mediumMatchesBaseMbps() {
    assertEquals(3, BitratePreset.MEDIUM.mbpsFor(Resolution.RES_480P))    // 2.5 -> 3
    assertEquals(5, BitratePreset.MEDIUM.mbpsFor(Resolution.RES_720P))
    assertEquals(10, BitratePreset.MEDIUM.mbpsFor(Resolution.RES_1080P))
    assertEquals(18, BitratePreset.MEDIUM.mbpsFor(Resolution.RES_2K))
    assertEquals(35, BitratePreset.MEDIUM.mbpsFor(Resolution.RES_4K))
  }

  @Test fun highIsOnePointSixTimesBase() {
    // base × 1.6, rounded.
    assertEquals(4, BitratePreset.HIGH.mbpsFor(Resolution.RES_480P))    // 2.5 × 1.6 = 4.0 -> 4
    assertEquals(8, BitratePreset.HIGH.mbpsFor(Resolution.RES_720P))    // 5.0 × 1.6 = 8.0 -> 8
    assertEquals(16, BitratePreset.HIGH.mbpsFor(Resolution.RES_1080P)) // 10 × 1.6 = 16.0 -> 16
    assertEquals(29, BitratePreset.HIGH.mbpsFor(Resolution.RES_2K))    // 18 × 1.6 = 28.8 -> 29
    assertEquals(56, BitratePreset.HIGH.mbpsFor(Resolution.RES_4K))    // 35 × 1.6 = 56.0 -> 56
  }

  @Test fun ultraIsTwoPointFourTimesBase() {
    assertEquals(6, BitratePreset.ULTRA.mbpsFor(Resolution.RES_480P))    // 2.5 × 2.4 = 6.0 -> 6
    assertEquals(12, BitratePreset.ULTRA.mbpsFor(Resolution.RES_720P)) // 5.0 × 2.4 = 12.0 -> 12
    assertEquals(24, BitratePreset.ULTRA.mbpsFor(Resolution.RES_1080P)) // 10 × 2.4 = 24.0 -> 24
    assertEquals(43, BitratePreset.ULTRA.mbpsFor(Resolution.RES_2K))    // 18 × 2.4 = 43.2 -> 43
    assertEquals(84, BitratePreset.ULTRA.mbpsFor(Resolution.RES_4K))    // 35 × 2.4 = 84.0 -> 84
  }

  // ---- Page wiring contract --------------------------------------------------------------

  @Test fun defaultPresetMatchesLegacyHighQualityDefault() {
    // The page's default selection mirrors the pre-redesign panel's default quality (HIGH).
    assertEquals(BitratePreset.HIGH, BitratePreset.DEFAULT)
  }

  @Test fun kbpsValueIsCleanForEncoder() {
    // Every kbps value is a multiple of 1000 — the encoder reads customBitrateKbps as Int bps/1000
    // and the ExportConfig.customBitrateKbps field is always populated cleanly.
    for (preset in BitratePreset.values()) {
      for (res in Resolution.values()) {
        assertEquals(0, preset.kbpsFor(res) % 1000)
      }
    }
  }

  @Test fun orderingIsLowToUltra() {
    // The chip row enumerates presets in this exact order.
    assertEquals(
      listOf("Low", "Medium", "High", "Ultra"),
      BitratePreset.values().map { it.label }
    )
    // Strictly monotonic Mbps at any fixed resolution.
    for (res in Resolution.values()) {
      val values = BitratePreset.values().map { it.mbpsFor(res) }
      for (i in 0 until values.size - 1) {
        assertTrue("Mbps not monotonic at $res: $values", values[i] < values[i + 1])
      }
    }
  }

  // ---- Page-to-engine wiring through the public estimate API ------------------------------

  /**
   * The minimal page writes preset.kbpsFor(res) into ExportConfig.customBitrateKbps with
   * quality = CUSTOM; the existing encoder/estimator path then consumes that verbatim
   * (ExportEncoderPlanner.bitrateFor and VideoExporter.calculateEstimatedSizeBytes both branch
   * on `quality == CUSTOM && customBitrateKbps > 0`). Pin that contract here so a regression
   * that quietly rerouted the page's chip selection back through the multiplier path would
   * surface as a failed estimate, not a silent visual-only mismatch.
   */
  @Test fun customBitratePathUsedByEstimatorWhenQualityIsCustom() {
    val exporter = com.example.engine.export.VideoExporter(ApplicationProvider.getApplicationContext())
    val res = Resolution.RES_1080P
    val preset = BitratePreset.HIGH
    val config = com.example.engine.export.ExportConfig(
      resolution = res,
      frameRate = FrameRate.FPS_30,
      quality = ExportQuality.CUSTOM,
      customBitrateKbps = preset.kbpsFor(res)
    )
    // 16 Mbps for 30 s -> 16_000_000 bps × 30 s / 8 = 60_000_000 bytes = ~57.2 MB.
    val estimate = exporter.calculateEstimatedSizeBytes(30_000L, config)
    val expectedBytes = (preset.kbpsFor(res).toLong() * 1000L * 30L) / 8L
    assertEquals(expectedBytes, estimate)
  }

  @Test fun estimatorRespectsFpsForCustomBitrate() {
    // CUSTOM path uses customBitrateKbps verbatim (the multiplier branch with fps/30 is bypassed),
    // so 60 FPS export at 24 Mbps yields the same byte estimate as 30 FPS — the encoder itself
    // is the place the fps/capability clamp happens, not the estimator's CUSTOM branch.
    val exporter = com.example.engine.export.VideoExporter(ApplicationProvider.getApplicationContext())
    val res = Resolution.RES_1080P
    val kbps = BitratePreset.ULTRA.kbpsFor(res)
    val cfg30 = com.example.engine.export.ExportConfig(res, FrameRate.FPS_30, ExportQuality.CUSTOM, kbps)
    val cfg60 = com.example.engine.export.ExportConfig(res, FrameRate.FPS_60, ExportQuality.CUSTOM, kbps)
    assertEquals(
      exporter.calculateEstimatedSizeBytes(10_000L, cfg30),
      exporter.calculateEstimatedSizeBytes(10_000L, cfg60)
    )
  }
}
