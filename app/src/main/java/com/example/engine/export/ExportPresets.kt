package com.example.engine.export

import com.example.domain.model.ExportQuality
import com.example.domain.model.FrameRate
import com.example.domain.model.Resolution

/**
 * One-tap export presets (CapCut-style) on top of the existing [ExportConfig] knobs.
 *
 * A preset is only a *default maker*: it resolves to a full [ExportConfig] that the user can still
 * see and change in the export panel (every preset switch is mirrored in the visible resolution /
 * frame-rate / quality / codec chips, so no setting ever changes silently). Selecting any manual
 * chip in the panel simply switches the selection back to [CUSTOM].
 *
 * Design rules (from the export-performance spec):
 *  - [FAST] trades size for speed: 720p / 30 FPS / compatible H.264 / standard bitrate. It never
 *    enables expensive encoder options - this is the "export it now" path.
 *  - [RECOMMENDED] is the balanced default: 1080p / 30 FPS, auto codec (the planner picks hardware
 *    H.264 below 4K, HEVC only for very large canvases), high bitrate. It matches what the panel
 *    already defaulted to, so existing users keep their expected output.
 *  - [HIGH_QUALITY] is quality-focused but never silently changes the canvas: it keeps the project
 *    resolution when the project is already >= 1080p (and bumps smaller projects UP to 1080p, never
 *    down) and keeps the project frame rate. Only the bitrate multiplier is raised (Ultra).
 *  - [CUSTOM] is the pre-existing manual path: the user picks resolution, frame rate and bitrate.
 */
enum class ExportPreset(
  val label: String,
  val description: String
) {
  FAST(
    "Fast",
    "720p · 30 FPS · H.264 — quickest export"
  ),
  RECOMMENDED(
    "Recommended",
    "1080p · 30 FPS · Auto codec — balanced speed & quality"
  ),
  HIGH_QUALITY(
    "High Quality",
    "Project resolution (≥1080p) · Ultra bitrate — keeps project frame rate"
  ),
  CUSTOM(
    "Custom",
    "Manual resolution, frame rate, codec and bitrate"
  );

  /** The [ExportConfig] this preset resolves to for a project shot at [projectResolution]/[projectFps]. */
  fun configFor(projectResolution: Resolution, projectFps: FrameRate): ExportConfig = when (this) {
    FAST -> ExportConfig(
      resolution = Resolution.RES_720P,
      frameRate = FrameRate.FPS_30,
      quality = ExportQuality.STANDARD,
      customBitrateKbps = 5_000,
      codecProfile = CodecProfile.H264_AVC
    )
    RECOMMENDED -> ExportConfig(
      resolution = Resolution.RES_1080P,
      frameRate = FrameRate.FPS_30,
      quality = ExportQuality.HIGH,
      customBitrateKbps = 12_000,
      codecProfile = CodecProfile.AUTO
    )
    HIGH_QUALITY -> ExportConfig(
      resolution = atLeastFullHd(projectResolution),
      frameRate = projectFps,
      quality = ExportQuality.ULTRA,
      customBitrateKbps = 24_000,
      codecProfile = CodecProfile.AUTO
    )
    CUSTOM -> ExportConfig(
      resolution = projectResolution,
      frameRate = projectFps,
      quality = ExportQuality.HIGH,
      customBitrateKbps = 12_000,
      codecProfile = CodecProfile.AUTO
    )
  }

  companion object {
    /**
     * Quality-focused resolution helper: keeps the project canvas when it is already 1080p-class or
     * bigger, and upgrades smaller canvases UP to 1080p. It never returns a resolution below 1080p,
     * and it never *reduces* a project canvas (vertical / square / 2K / 4K pass through untouched).
     */
    fun atLeastFullHd(resolution: Resolution): Resolution = when (resolution) {
      Resolution.RES_480P, Resolution.RES_720P -> Resolution.RES_1080P
      else -> resolution
    }

    /**
     * Detects which preset (if any) the given [config] already matches, so the panel can show the
     * honest selection instead of always starting on "Custom".
     */
    fun detect(config: ExportConfig, projectResolution: Resolution, projectFps: FrameRate): ExportPreset {
      for (preset in values()) {
        if (preset == CUSTOM) continue
        if (preset.configFor(projectResolution, projectFps) == config) return preset
      }
      return CUSTOM
    }
  }
}
