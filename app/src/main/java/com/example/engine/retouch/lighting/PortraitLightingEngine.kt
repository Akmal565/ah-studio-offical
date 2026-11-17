package com.example.engine.retouch.lighting

import com.example.engine.retouch.video.LightingPlan
import kotlin.math.cos
import kotlin.math.sin

/**
 * Portrait Relighting engine.
 *
 * Relighting is computed from GEOMETRY, not from a color filter: the 468-point mesh is
 * rasterized into a depth proxy texture, the shader derives per-pixel surface normals from it
 * (finite differences), and a Lambert + Blinn lighting model adds the selected light. Where no
 * trained depth model exists (see RetouchModelManager), this mesh-depth proxy is the honest
 * substitute - real per-pixel normals on the actual detected face.
 *
 * Presets write concrete light configurations; direct tools (shadow/highlight/exposure/contrast/
 * temperature) apply tone adjustments masked to the face.
 */
object PortraitLightingEngine {

  /**
   * Build the frame's lighting plan. [tMs] is the CLIP-LOCAL media time (speed/trim/reverse
   * aware, derived by the stage via faceSourceTimeUs) - it drives the positional lights'
   * keyframe evaluation. The directional face-masked work keeps its legacy contract; the
   * positional lights are independent of it and are NOT restricted to the face mask.
   */
  fun build(
    params: Map<String, Float>,
    light: com.example.engine.retouch.state.RetouchLightingState,
    tMs: Long = 0L,
  ): LightingPlan? {
    val positional = RelightLights.buildAll(light.lights, tMs)
    val anyTool = params.values.any { it != 0f }
    if (!anyTool && positional.isEmpty()) return null

    fun v(id: String): Float = params[id] ?: 0f

    // Presets override the light configuration with their canonical values.
    var azimuth = light.azimuth
    var elevation = light.elevation
    var softness = light.softness
    var temperature = light.temperature
    var presetTemperature = 0f
    when {
      v("studio") > 0f -> { azimuth = 315f; elevation = 45f; softness = 0.35f }
      v("soft") > 0f -> { azimuth = 0f; elevation = 55f; softness = 0.9f }
      v("directional") > 0f -> { azimuth = 270f; elevation = 30f; softness = 0.15f }
      v("cinematic") > 0f -> { azimuth = 300f; elevation = 25f; softness = 0.3f; temperature = 0.35f }
      v("light_natural") > 0f -> { azimuth = 330f; elevation = 60f; softness = 0.75f; temperature = 0.05f }
      v("warm_light") > 0f -> { azimuth = 330f; elevation = 48f; softness = 0.72f; presetTemperature = 0.45f * v("warm_light") }
      v("cool_light") > 0f -> { azimuth = 30f; elevation = 52f; softness = 0.70f; presetTemperature = -0.45f * v("cool_light") }
      v("portrait_light") > 0f -> { azimuth = 315f; elevation = 42f; softness = 0.62f }
    }

    // Light direction in view space: azimuth around the view axis (0 = light from the right),
    // elevation above the horizon. z positive = toward the camera.
    val az = Math.toRadians(azimuth.toDouble())
    val el = Math.toRadians(elevation.toDouble())
    val dirX = (cos(el) * cos(az)).toFloat()
    val dirY = (-sin(el)).toFloat()
    val dirZ = (cos(el) * sin(az)).toFloat() * 0.6f + 0.55f

    val presetStrength = listOf(
      "studio", "soft", "directional", "cinematic", "light_natural",
      "warm_light", "cool_light", "portrait_light",
    ).maxOfOrNull { v(it) } ?: 0f
    val relight = (v("relighting") + presetStrength + v("relight_3d"))
      .coerceIn(0f, 1.5f)

    return LightingPlan(
      lightDirX = dirX, lightDirY = dirY, lightDirZ = dirZ,
      intensity = relight,
      softness = softness,
      temperature = temperature + v("light_temperature") + presetTemperature,
      shadowRecovery = v("shadow_recovery"),
      highlightControl = v("highlight_control"),
      relight3d = v("relight_3d"),
      backgroundBalance = v("background_balance"),
      faceExposure = (v("face_exposure") + v("bright_face") * 0.32f).coerceIn(-1f, 1f),
      portraitContrast = v("portrait_contrast"),
      fillLight = (v("face_light") + v("bright_face") * 0.38f).coerceIn(0f, 1.5f),
      lights = positional,
    )
  }

  /** Frontal fill contribution of the Face Light tool (added as a second light in the shader). */
  const val FILL_LIGHT_SCALE = 0.6f
}
