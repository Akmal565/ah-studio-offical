package com.example.ui.components.export

import com.example.domain.model.FrameRate
import com.example.domain.model.Resolution

/**
 * The Export Settings bottom sheet's option set, defaults and pure mappings.
 *
 * ONE pure-Kotlin source of truth so the sheet composable stays a thin renderer and the JVM
 * test suite can lock the spec's contract (50% sheet, horizontal resolution row, 24/30/60/120
 * FPS, 1-50 Mbps slider, 1080p / 30 fps / 12 Mbps defaults) without an Android device:
 *
 *  - the option lists are exactly what the sheet renders (order matters: the resolution row
 *    scrolls left-to-right from 480p to 4K);
 *  - [bitrateKbps] is the single Mbps -> Kbps mapping the sheet writes into
 *    [com.example.engine.export.ExportConfig.customBitrateKbps] (with quality = CUSTOM, which
 *    the encoder planner consumes verbatim and clamps to the device's encoder range);
 *  - the vertical / square [Resolution] variants are intentionally NOT options here: the sheet
 *    picks the QUALITY tier and the export pipeline sizes the picture from the project's
 *    aspect ratio (portrait / landscape / square preserved by ExportDimensionResolver).
 */
object ExportSheetSpec {

  /** The five horizontal resolution tiers, in scroll order (spec section 4A). */
  val RESOLUTION_OPTIONS: List<Resolution> = listOf(
    Resolution.RES_480P,
    Resolution.RES_720P,
    Resolution.RES_1080P,
    Resolution.RES_2K,
    Resolution.RES_4K
  )

  /** Frame-rate options (spec section 4B). 120 FPS is validated by the encoder planner, which
     *  degrades the plan and flags it in the UI when the device encoder cannot produce it. */
  val FPS_OPTIONS: List<FrameRate> = listOf(
    FrameRate.FPS_24,
    FrameRate.FPS_30,
    FrameRate.FPS_60,
    FrameRate.FPS_120
  )

  /** Default selection for a NEW export session (spec: 1080p / 30 fps / 12 Mbps). */
  val DEFAULT_RESOLUTION: Resolution = Resolution.RES_1080P
  val DEFAULT_FPS: FrameRate = FrameRate.FPS_30
  const val DEFAULT_BITRATE_MBPS = 12

  /** Bitrate slider bounds, Mbps (spec section 4C). */
  const val MIN_BITRATE_MBPS = 1
  const val MAX_BITRATE_MBPS = 50

  /** Clamps a raw slider value into the valid Mbps range. */
  fun clampBitrateMbps(value: Int): Int = value.coerceIn(MIN_BITRATE_MBPS, MAX_BITRATE_MBPS)

  /** The single Mbps -> Kbps mapping written into [com.example.engine.export.ExportConfig.customBitrateKbps]. */
  fun bitrateKbps(mbps: Int): Int = clampBitrateMbps(mbps) * 1000

  /** Compact chip label for the resolution row (fits a horizontally-scrolling chip). */
  fun resolutionChipLabel(resolution: Resolution): String = when (resolution) {
    Resolution.RES_480P -> "480p SD"
    Resolution.RES_720P -> "720p HD"
    Resolution.RES_1080P -> "1080p FHD"
    Resolution.RES_2K -> "2K QHD"
    Resolution.RES_4K -> "4K UHD"
    Resolution.RES_VERTICAL_2K -> "Vertical 2K"
    Resolution.RES_VERTICAL_4K -> "Vertical 4K"
    Resolution.RES_SQUARE_2K -> "Square 2K"
  }

  /** Chip label for a frame-rate option, e.g. "30 FPS". */
  fun fpsChipLabel(fps: FrameRate): String = "${fps.fps} FPS"
}
