package com.example.engine.retouch.lighting

import com.example.engine.retouch.core.RetouchCatalog
import com.example.engine.retouch.core.RetouchPresets

/**
 * The Relighting workspace's 18 presets, data-driven and JVM-testable. Every entry maps to a
 * REAL engine tool id ([RetouchCatalog]): LOOK presets carry a
 * [RetouchPresets.LIGHT_LOOK_PROFILES] positional-light profile (the tap reconfigures ONE
 * [com.example.engine.retouch.state.RelightSource]); TONE presets carry the face-light grade's
 * real [RetouchPresets.configFor] value. Nothing is invented or duplicated - the catalog only
 * BINDS the required preset names to the existing engine configurations.
 *
 * Preview parameters (zone/lift/tint) describe the region and direction the tool really
 * renders so the UI thumbnails are genuine parameter-driven previews, not decoration.
 */
object RelightPresetCatalog {

  enum class Kind { LOOK, TONE }

  /** Region/direction a TONE grade draws in its preview (mirrors the real face-mask grades). */
  enum class ToneZone { FACE, FACE_TOP, FACE_BOTTOM, FACE_SPLIT, BACKGROUND, DIRECTIONAL }

  data class Spec(
    val toolId: String,
    val label: String,
    val kind: Kind,
    val toneZone: ToneZone = ToneZone.FACE,
    val toneLift: Float = 0f, // + brighten / - darken, from the tool's real preset value
    val tint: Long = 0xFFFFFFL,
  )

  /** The 18 presets in the EXACT required order. */
  val PRESETS: List<Spec> = listOf(
    Spec("relighting", "AI Relighting", Kind.TONE, ToneZone.DIRECTIONAL, 0.6f),
    Spec("face_light", "Face Relight", Kind.TONE, ToneZone.FACE, 0.6f),
    Spec("shadow_recovery", "Shadow Recovery", Kind.TONE, ToneZone.FACE_BOTTOM, 0.6f),
    Spec("highlight_control", "Highlight Control", Kind.TONE, ToneZone.FACE_TOP, -0.4f),
    Spec("studio", "Studio Light", Kind.LOOK),
    Spec("soft", "Soft Light", Kind.LOOK),
    Spec("directional", "Directional Light", Kind.LOOK),
    Spec("cinematic", "Cinematic", Kind.LOOK),
    Spec("light_natural", "Natural Light", Kind.LOOK),
    Spec("relight_3d", "3D Light", Kind.LOOK),
    Spec("background_balance", "Background Light", Kind.TONE, ToneZone.BACKGROUND, 0.6f),
    Spec("face_exposure", "Face Exposure", Kind.TONE, ToneZone.FACE, 0.4f),
    Spec("portrait_contrast", "Portrait Contrast", Kind.TONE, ToneZone.FACE_SPLIT, 0.4f),
    Spec("light_temperature", "Light Temp", Kind.TONE, ToneZone.FACE, 0.4f, 0xFFE9D5B8),
    Spec("warm_light", "Warm Light", Kind.LOOK),
    Spec("cool_light", "Cool Light", Kind.LOOK),
    Spec("bright_face", "Bright Light", Kind.TONE, ToneZone.FACE, 0.55f),
    Spec("portrait_light", "Portrait Light", Kind.LOOK),
  )

  /** The look profile of a LOOK preset straight from the engine, or null for TONE ids. */
  fun profileOf(toolId: String) = RetouchPresets.lightLookProfileFor(toolId)

  /** Sanity: every preset binds to a real catalog tool with a real configuration. JVM-tested. */
  fun allBound(): Boolean = PRESETS.all { spec ->
    val tool = RetouchCatalog.toolOf(spec.toolId) ?: return@all false
    when (spec.kind) {
      Kind.LOOK -> profileOf(spec.toolId) != null
      Kind.TONE -> RetouchPresets.configFor(spec.toolId)?.values?.containsKey(spec.toolId) == true ||
        tool.defaultValue != 0f
    }
  }
}
