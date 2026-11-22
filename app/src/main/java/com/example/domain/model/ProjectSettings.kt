package com.example.domain.model

enum class AspectRatio(val label: String, val ratio: Float, val iconDesc: String) {
  RATIO_9_16("9:16", 9f / 16f, "TikTok / Reels / Shorts"),
  RATIO_16_9("16:9", 16f / 9f, "YouTube / Landscape"),
  RATIO_1_1("1:1", 1f, "Instagram Square"),
  RATIO_4_5("4:5", 4f / 5f, "Instagram Portrait"),
  RATIO_4_3("4:3", 4f / 3f, "Standard Landscape (4:3)"),
  RATIO_3_4("3:4", 3f / 4f, "Classic Portrait"),
  RATIO_21_9("21:9", 21f / 9f, "Cinematic Ultrawide (21:9)"),
  CUSTOM("Custom", 1f, "Freeform");

  companion object {
    fun resolveEffectiveDimensions(width: Int, height: Int, rotationDegrees: Int = 0): Pair<Int, Int> {
      if (width <= 0 || height <= 0) return Pair(1920, 1080)
      val isRotated90or270 = (rotationDegrees % 180 != 0)
      return if (isRotated90or270 && width > height) {
        Pair(height, width)
      } else {
        Pair(width, height)
      }
    }

    fun fromDimensions(width: Int, height: Int, rotationDegrees: Int = 0): AspectRatio {
      if (width <= 0 || height <= 0) return RATIO_16_9
      val (effWidth, effHeight) = resolveEffectiveDimensions(width, height, rotationDegrees)
      val targetRatio = effWidth.toFloat() / effHeight.toFloat()
      val standardRatios = listOf(
        RATIO_9_16,
        RATIO_16_9,
        RATIO_1_1,
        RATIO_4_5,
        RATIO_4_3,
        RATIO_3_4,
        RATIO_21_9
      )
      return standardRatios.minByOrNull { kotlin.math.abs(it.ratio - targetRatio) } ?: RATIO_16_9
    }
  }
}

enum class Resolution(
  val label: String,
  val width: Int,
  val height: Int,
  val category: String = "Standard"
) {
  RES_480P("480p SD", 480, 854, "Standard"),
  RES_720P("720p HD", 720, 1280, "Standard"),
  RES_1080P("Full HD (1080p)", 1080, 1920, "Standard"),
  RES_2K("2K QHD (1440p)", 1440, 2560, "Professional"),
  RES_4K("4K UHD (2160p)", 2160, 3840, "Ultra HD"),
  RES_VERTICAL_2K("Vertical 2K (1440×2560)", 1440, 2560, "Vertical Pro"),
  RES_VERTICAL_4K("Vertical 4K (2160×3840)", 2160, 3840, "Vertical Ultra"),
  RES_SQUARE_2K("Square 2K (2048×2048)", 2048, 2048, "Square Pro")
}

enum class FrameRate(val fps: Int) {
  FPS_24(24),
  FPS_25(25),
  FPS_30(30),
  FPS_50(50),
  FPS_60(60)
}

enum class ExportQuality(
  val label: String,
  val bitrateMultiplier: Float,
  val description: String = ""
) {
  DRAFT("Draft", 0.5f, "Fast preview rendering"),
  STANDARD("Standard", 1.0f, "Balanced quality"),
  HIGH("High", 1.6f, "High-quality export"),
  ULTRA("Ultra", 2.4f, "Maximum quality, optimized for 4K / 2K"),
  CUSTOM("Custom", 2.0f, "Pro manual bitrate");

  companion object {
    val LOW get() = DRAFT
    val MEDIUM get() = STANDARD
  }
}

/**
 * Bitrate preset for the minimal Export Settings page.
 *
 * Each preset maps to a concrete Mbps value PER [Resolution] — the table below mirrors the
 * encoder's base bitrate ladder in [com.example.engine.export.ExportEncoderPlanner.bitrateFor]
 * (480p=2.5, 720p=5, 1080p=10, 2K=18, 4K=35 Mbps) scaled by the multiplier the legacy
 * ExportQuality ladder used (0.5 / 1.0 / 1.6 / 2.4), so the new preset chips produce the same
 * real encoder bitrate the old quality chips produced at the same (resolution × quality)
 * combination — just with a clear Mbps label instead of an abstract quality word. The page
 * writes [mbpsToKbps] into [ExportConfig.customBitrateKbps] with [ExportQuality.CUSTOM], which
 * [bitrateFor] then takes verbatim — no engine math changes, no duplicate path.
 *
 * Only the five horizontal resolutions the page exposes are tabled; the vertical / square
 * variants keep the same horizontal bitrate (the encoder sizes the picture to the chosen
 * Resolution's width/height, so the preset value applies at export time without a special case).
 */
enum class BitratePreset(
  val label: String,
  /** Multiplier applied to each resolution's base Mbps (matches the legacy ExportQuality ladder). */
  private val multiplier: Float
) {
  LOW("Low", 0.5f),
  MEDIUM("Medium", 1.0f),
  HIGH("High", 1.6f),
  ULTRA("Ultra", 2.4f);

  /** Real Mbps for a given [Resolution] at this preset — what the chip displays and what is written
   *  into [ExportConfig.customBitrateKbps] (multiplied by 1000). */
  fun mbpsFor(resolution: Resolution): Int {
    val baseMbps = when (resolution) {
      Resolution.RES_480P -> 2.5f
      Resolution.RES_720P -> 5.0f
      Resolution.RES_1080P -> 10.0f
      Resolution.RES_2K, Resolution.RES_VERTICAL_2K -> 18.0f
      Resolution.RES_4K, Resolution.RES_VERTICAL_4K -> 35.0f
      Resolution.RES_SQUARE_2K -> 22.0f
    }
    // Round to nearest integer Mbps for a clean chip label; the encoder still receives a clean
    // Kbps value (e.g. 16 Mbps -> 16000 Kbps) and bitrateFor() clamps to the encoder's range.
    return (baseMbps * multiplier).let { Math.round(it) }.coerceAtLeast(1)
  }

  /** Kbps value written into [ExportConfig.customBitrateKbps]. */
  fun kbpsFor(resolution: Resolution): Int = mbpsFor(resolution) * 1000

  /** Display label for the chip including the concrete Mbps value, e.g. "High · 16 Mbps". */
  fun chipLabel(resolution: Resolution): String = "$label · ${mbpsFor(resolution)} Mbps"

  companion object {
    /** Sensible default for a freshly-opened page: matches the legacy "High" quality at the
     *  project's resolution, so the initial selection mirrors today's pre-redesign behaviour. */
    val DEFAULT get() = HIGH
  }
}

