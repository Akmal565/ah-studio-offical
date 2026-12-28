package com.example.engine.retouch.core

/**
 * Preset configurations for the Retouch panel gallery cards.
 *
 * A preset TAP must EXECUTE, not just highlight: each catalog tool maps to the real engine
 * parameters its tap writes (through the SAME per-tool state fields the sliders use, so the
 * committed state saves, undoes, restores and exports identically). This is configuration data
 * only - there is no second engine here; every value flows through the existing
 * RetouchFrameProcessor -> RetouchStage evaluation.
 *
 * SKIN configurations are audited against the skin fragment shader (RetouchShaders.kt SKIN_FS):
 *  - uAdaptive only MODULATES the uSmooth keep factor  -> "Adaptive Smooth" pairs a smoothing
 *    base with the adaptive modulation (adaptive alone would be pixel-identical).
 *  - uPores only raises the HF retention floor OF the smoothing pass -> "Pore Preservation"
 *    pairs a smoothing base with the pore floor.
 *  - uHighFreq can only restore keep toward 1.0 -> "High Frequency" pairs a smoothing base with
 *    the preservation control (its real use: keep texture while smoothing).
 *  - uDetail/uRestore/uWrinkle/uToneEven/uDarkCircle/uSmooth/uBlemish/uAcne/uLowFreq/uNatural
 *    are self-sufficient.
 *
 * Pure Kotlin (no Android imports) so the JVM test harness can verify every preset resolves to
 * real catalog tools and really renders.
 */
object RetouchPresets {

  /**
   * One preset's real configuration.
   *  - [values]: toolId -> intensity written into the state (same fields the sliders write).
   *  - [colors]: toolId -> default ARGB for needsColor tools (cosmetic defaults; the user can
   *    still change the color with the existing swatches).
   *  - [hairColor]: default ARGB stored in the hair state when the preset needs one.
   *  - [armBrush]: brush-driven presets open the paint canvas so the user can stroke the area
   *    (the value alone cannot show anything without strokes - honest behaviour).
   *  - [selectOnly]: multipliers whose default IS neutral (Master Strength) - the tap selects
   *    the tool for slider adjustment without writing a fake value.
   */
  data class PresetConfig(
    val presetId: String,
    val values: Map<String, Float> = emptyMap(),
    val colors: Map<String, Long> = emptyMap(),
    val hairColor: Long? = null,
    val armBrush: Boolean = false,
    val selectOnly: Boolean = false,
    val note: String = "",
  )

  /** Standard cosmetic defaults for needsColor tools (documented, changeable via swatches). */
  private const val COLOR_FOUNDATION = 0xFFE3B79C
  private const val COLOR_BLUSH = 0xFFE08E9C
  private const val COLOR_LIPSTICK = 0xFFC2183C
  private const val COLOR_LIP_TINT = 0xFFD96A7A
  private const val COLOR_LIP = 0xFFC94F63
  private const val COLOR_LINER = 0xFF14161A
  private const val COLOR_SHADOW = 0xFF8A6D5C
  private const val COLOR_BROW = 0xFF4A3626
  private const val COLOR_CUSTOM = 0xFFE8A0B4
  private const val COLOR_HAIR = 0xFF3E2E22

  private fun cfg(
    presetId: String,
    vararg values: Pair<String, Float>,
    colors: Map<String, Long> = emptyMap(),
    hairColor: Long? = null,
    armBrush: Boolean = false,
    selectOnly: Boolean = false,
    note: String = "",
  ) = PresetConfig(presetId, linkedMapOf(*values), colors, hairColor, armBrush, selectOnly, note)

  /** SKIN presets - each its own processing configuration (see the shader audit above). */
  val SKIN: Map<String, PresetConfig> = mapOf(
    "smooth" to cfg("smooth", "smooth" to 0.55f,
      note = "edge-aware frequency-separation smoothing inside the skin mask"),
    "blemish" to cfg("blemish", "blemish" to 0.65f,
      note = "high-frequency outlier suppression, pores kept"),
    "acne" to cfg("acne", "acne" to 0.65f,
      note = "red-blob desaturation + local HF flatten"),
    // uPores is the HF retention floor OF the smoothing pass - it needs a smoothing base to
    // protect; the preset applies both (its real use: smooth while keeping pores).
    "pores" to cfg("pores", "smooth" to 0.45f, "pores" to 0.6f,
      note = "smoothing base + raised pore-retention floor (uPores alone is pixel-identical)"),
    "wrinkle" to cfg("wrinkle", "wrinkle" to 0.6f,
      note = "directional HF attenuation along wrinkle orientation"),
    "texture_restore" to cfg("texture_restore", "smooth" to 0.4f, "texture_restore" to 0.65f,
      note = "restores the preserved HF layer after smoothing (uRestore lifts the keep floor)"),
    "tone_even" to cfg("tone_even", "tone_even" to 0.6f,
      note = "low-frequency chroma normalization toward local skin mean"),
    "dark_circle" to cfg("dark_circle", "dark_circle" to 0.65f,
      note = "under-eye band lift on the mask's under-eye channel"),
    "localized" to cfg("localized", "localized" to 0.6f, armBrush = true,
      note = "brush-masked low-frequency correction - needs painted strokes"),
    // uAdaptive modulates the smoothing keep factor by local texture variance - it needs a
    // smoothing base to modulate; the preset applies both (adaptive alone is pixel-identical).
    "adaptive" to cfg("adaptive", "smooth" to 0.5f, "adaptive" to 0.7f,
      note = "smoothing modulated by local texture variance (uAdaptive alone is pixel-identical)"),
    "detail" to cfg("detail", "smooth" to 0.35f, "detail" to 0.7f,
      note = "unsharp re-injection of fine detail after moderate smoothing"),
    "natural" to cfg("natural", "natural" to 0.55f,
      note = "gentle combined LF+HF pass, anti-plastic"),
    "low_freq" to cfg("low_freq", "low_freq" to 0.5f,
      note = "direct color/tone layer normalization"),
    // uHighFreq can only pull keep back toward 1.0 - paired with its smoothing base (keep
    // texture while smoothing); alone it is pixel-identical.
    "high_freq" to cfg("high_freq", "smooth" to 0.45f, "high_freq" to 0.7f,
      note = "smoothing base + direct HF preservation control"),
  )

  /** FACE / EYES & LIPS / MAKEUP / HAIR / BODY / RELIGHTING / CLEANUP / ADVANCED presets. */
  val OTHER: Map<String, PresetConfig> = mapOf(
    // Face sculpt (mesh warp ops - self-sufficient).
    "slim" to cfg("slim", "slim" to 0.6f),
    "jawline" to cfg("jawline", "jawline" to 0.6f),
    "cheekbone" to cfg("cheekbone", "cheekbone" to 0.6f),
    "chin" to cfg("chin", "chin" to 0.4f),
    "forehead" to cfg("forehead", "forehead" to 0.4f),
    "nose_slim" to cfg("nose_slim", "nose_slim" to 0.6f),
    "nose_bridge" to cfg("nose_bridge", "nose_bridge" to 0.4f),
    "nose_tip" to cfg("nose_tip", "nose_tip" to 0.4f),
    "face_symmetry" to cfg("face_symmetry", "face_symmetry" to 0.6f),
    "face_width" to cfg("face_width", "face_width" to 0.4f),
    "face_height" to cfg("face_height", "face_height" to 0.4f),
    "proportion" to cfg("proportion", "proportion" to 0.6f),
    "cheek" to cfg("cheek", "cheek" to 0.4f),
    "contour" to cfg("contour", "contour" to 0.55f),
    // Eyes & Lips (self-sufficient beauty passes).
    "brighten" to cfg("brighten", "brighten" to 0.6f),
    "sharpen" to cfg("sharpen", "sharpen" to 0.55f),
    "iris" to cfg("iris", "iris" to 0.6f),
    "size" to cfg("size", "size" to 0.4f),
    "eye_shape" to cfg("eye_shape", "eye_shape" to 0.4f),
    "bag_removal" to cfg("bag_removal", "bag_removal" to 0.6f),
    "eyelid" to cfg("eyelid", "eyelid" to 0.4f),
    "eye_symmetry" to cfg("eye_symmetry", "eye_symmetry" to 0.6f),
    "glow" to cfg("glow", "glow" to 0.55f),
    "iris_detail" to cfg("iris_detail", "iris_detail" to 0.55f),
    "white_correction" to cfg("white_correction", "white_correction" to 0.6f),
    "eyelash" to cfg("eyelash", "eyelash" to 0.6f),
    "natural_eye" to cfg("natural_eye", "natural_eye" to 0.65f,
      note = "restrained eye brightening + iris definition + sclera correction"),
    "whitening" to cfg("whitening", "whitening" to 0.6f),
    "brightening" to cfg("brightening", "brightening" to 0.55f),
    "teeth_detail" to cfg("teeth_detail", "teeth_detail" to 0.6f),
    "natural_tone" to cfg("natural_tone", "natural_tone" to 0.6f),
    "lip_color" to cfg("lip_color", "lip_color" to 0.65f, colors = mapOf("lip_color" to COLOR_LIP)),
    "plump" to cfg("plump", "plump" to 0.5f),
    "lip_shape" to cfg("lip_shape", "lip_shape" to 0.4f),
    "lip_smooth" to cfg("lip_smooth", "lip_smooth" to 0.6f),
    "definition" to cfg("definition", "definition" to 0.55f),
    "gloss" to cfg("gloss", "gloss" to 0.55f),
    "lip_brightness" to cfg("lip_brightness", "lip_brightness" to 0.4f),
    "lip_symmetry" to cfg("lip_symmetry", "lip_symmetry" to 0.6f),
    // Makeup (color presets ship a real cosmetic default; swatches can change it).
    "foundation" to cfg("foundation", "foundation" to 0.55f,
      colors = mapOf("foundation" to COLOR_FOUNDATION)),
    "blush" to cfg("blush", "blush" to 0.55f, colors = mapOf("blush" to COLOR_BLUSH)),
    "lipstick" to cfg("lipstick", "lipstick" to 0.65f, colors = mapOf("lipstick" to COLOR_LIPSTICK)),
    "lip_tint" to cfg("lip_tint", "lip_tint" to 0.55f, colors = mapOf("lip_tint" to COLOR_LIP_TINT)),
    "eyeliner" to cfg("eyeliner", "eyeliner" to 0.6f, colors = mapOf("eyeliner" to COLOR_LINER)),
    "eyeshadow" to cfg("eyeshadow", "eyeshadow" to 0.55f, colors = mapOf("eyeshadow" to COLOR_SHADOW)),
    "eyebrow_shape" to cfg("eyebrow_shape", "eyebrow_shape" to 0.55f),
    "eyebrow_color" to cfg("eyebrow_color", "eyebrow_color" to 0.6f,
      colors = mapOf("eyebrow_color" to COLOR_BROW)),
    "contouring" to cfg("contouring", "contouring" to 0.55f),
    "highlighting" to cfg("highlighting", "highlighting" to 0.55f),
    "face_glow" to cfg("face_glow", "face_glow" to 0.5f),
    "nose_contour" to cfg("nose_contour", "nose_contour" to 0.55f),
    "cheek_contour" to cfg("cheek_contour", "cheek_contour" to 0.55f),
    "makeup_custom" to cfg("makeup_custom", "makeup_custom" to 0.65f,
      colors = mapOf("makeup_custom" to COLOR_CUSTOM), armBrush = true),
    "natural_makeup" to cfg("natural_makeup", "natural_makeup" to 0.62f,
      colors = mapOf("foundation" to COLOR_FOUNDATION, "blush" to COLOR_BLUSH, "lip_tint" to COLOR_LIP_TINT),
      note = "translucent foundation + cheek tint + lip stain on separate semantic masks"),
    // Hair (color presets store the hair-state color; hair_color also paints).
    "hair_smooth" to cfg("hair_smooth", "hair_smooth" to 0.6f),
    "flyaway" to cfg("flyaway", "flyaway" to 0.6f),
    "volume" to cfg("volume", "volume" to 0.5f),
    "shine" to cfg("shine", "shine" to 0.55f),
    "hair_color" to cfg("hair_color", "hair_color" to 0.6f, hairColor = COLOR_HAIR, armBrush = true),
    "hairline" to cfg("hairline", "hairline" to 0.4f),
    "grey_coverage" to cfg("grey_coverage", "grey_coverage" to 0.65f, hairColor = COLOR_BROW),
    "density" to cfg("density", "density" to 0.55f),
    "frizz" to cfg("frizz", "frizz" to 0.6f),
    "detail_recovery" to cfg("detail_recovery", "detail_recovery" to 0.6f),
    "root_color" to cfg("root_color", "root_color" to 0.6f, hairColor = COLOR_HAIR),
    "highlight" to cfg("highlight", "highlight" to 0.55f),
    // Body (pose-guided warp; honest skip note when no pose is detected).
    "body_slim" to cfg("body_slim", "body_slim" to 0.5f),
    "waist" to cfg("waist", "waist" to 0.5f),
    "shoulders" to cfg("shoulders", "shoulders" to 0.4f),
    "arm_slim" to cfg("arm_slim", "arm_slim" to 0.5f),
    "leg_length" to cfg("leg_length", "leg_length" to 0.5f),
    "height_adjust" to cfg("height_adjust", "height_adjust" to 0.45f),
    "posture" to cfg("posture", "posture" to 0.5f),
    "neck" to cfg("neck", "neck" to 0.4f),
    "body_proportion" to cfg("body_proportion", "body_proportion" to 0.5f),
    "hip" to cfg("hip", "hip" to 0.4f),
    "leg_shape" to cfg("leg_shape", "leg_shape" to 0.5f),
    "arm_shape" to cfg("arm_shape", "arm_shape" to 0.4f),
    "curve" to cfg("curve", "curve" to 0.5f),
    "shoulder_adjust" to cfg("shoulder_adjust", "shoulder_adjust" to 0.4f),
    "custom" to cfg("custom", "custom" to 0.5f, armBrush = true),
    // Relighting (master strength + light presets are self-sufficient grades).
    "relighting" to cfg("relighting", "relighting" to 0.6f),
    "face_light" to cfg("face_light", "face_light" to 0.6f),
    "shadow_recovery" to cfg("shadow_recovery", "shadow_recovery" to 0.6f),
    "highlight_control" to cfg("highlight_control", "highlight_control" to 0.4f),
    "studio" to cfg("studio", "studio" to 0.7f),
    "soft" to cfg("soft", "soft" to 0.7f),
    "directional" to cfg("directional", "directional" to 0.7f),
    "cinematic" to cfg("cinematic", "cinematic" to 0.7f),
    "light_natural" to cfg("light_natural", "light_natural" to 0.6f),
    "relight_3d" to cfg("relight_3d", "relight_3d" to 0.6f),
    "background_balance" to cfg("background_balance", "background_balance" to 0.6f),
    "face_exposure" to cfg("face_exposure", "face_exposure" to 0.4f),
    "portrait_contrast" to cfg("portrait_contrast", "portrait_contrast" to 0.4f),
    "light_temperature" to cfg("light_temperature", "light_temperature" to 0.4f),
    "warm_light" to cfg("warm_light", "warm_light" to 0.65f),
    "cool_light" to cfg("cool_light", "cool_light" to 0.65f),
    "bright_face" to cfg("bright_face", "bright_face" to 0.55f),
    "portrait_light" to cfg("portrait_light", "portrait_light" to 0.65f),
    // Cleanup: auto tools work strokeless; brush tools arm the paint canvas.
    "remove_objects" to cfg("remove_objects", "remove_objects" to 0.7f, armBrush = true),
    "face_spots" to cfg("face_spots", "face_spots" to 0.7f,
      note = "automatic red-blob detection + fill (no strokes needed)"),
    "stray_hair" to cfg("stray_hair", "stray_hair" to 0.7f,
      note = "automatic thin-structure detection + fill (no strokes needed)"),
    "background_distraction" to cfg("background_distraction", "background_distraction" to 0.7f, armBrush = true),
    "inpainting" to cfg("inpainting", "inpainting" to 0.7f, armBrush = true),
    "object_eraser" to cfg("object_eraser", "object_eraser" to 0.7f, armBrush = true),
    "smart_select" to cfg("smart_select", "smart_select" to 0.7f, armBrush = true),
    "content_fill" to cfg("content_fill", "content_fill" to 0.7f, armBrush = true),
    "detail_reconstruction" to cfg("detail_reconstruction", "detail_reconstruction" to 0.6f),
    "background_repair" to cfg("background_repair", "background_repair" to 0.7f, armBrush = true),
    "local_removal" to cfg("local_removal", "local_removal" to 0.7f, armBrush = true),
    "brush" to cfg("brush", armBrush = true, selectOnly = true,
      note = "mask-only brush: combine with a fill tool"),
    // Advanced: Master Strength default (100%) IS neutral - select-only.
    "master" to cfg("master", selectOnly = true, note = "global multiplier; default 100% is neutral"),
    "sculpt_refine" to cfg("sculpt_refine", "sculpt_refine" to 0.5f,
      note = "warp falloff refinement (combines with active warp tools)"),
    "mask_feather" to cfg("mask_feather", "mask_feather" to 0.4f),
    "temporal" to cfg("temporal", "temporal" to 0.5f),
  )

  private val byId: Map<String, PresetConfig> = SKIN + OTHER

  /** The preset's real configuration, or null for unknown ids (never fabricated). */
  fun configFor(toolId: String): PresetConfig? = byId[toolId]

  /**
   * Skin-preset REPLACE semantics (single active look per face): before the new skin preset's
   * values are applied, every OTHER skin-preset's intensity keys are removed from the face
   * state, so the previous look's applied badge genuinely disappears from the gallery and the
   * UI stays synchronized with the engine state. Brush-driven skin work ("localized", painted
   * strokes) is preserved - it is orthogonal to the look. Non-skin categories are untouched.
   *
   * Pure Kotlin: the ViewModel applies this before [applyToState]; the JVM tests lock that
   * (a) the previous preset's keys are gone, (b) the new preset's keys are present, (c) brush
   * values survive, (d) applying the same look twice is idempotent.
   */
  fun replaceSkinLook(
    state: com.example.engine.retouch.state.RetouchState,
    faceKey: String,
    config: PresetConfig,
  ): com.example.engine.retouch.state.RetouchState {
    val newSkinKeys = config.values.keys.filter { RetouchCatalog.toolOf(it)?.category == RetouchCategory.SKIN }
    if (newSkinKeys.isEmpty()) return state
    val fs0 = state.faceState(faceKey)
    if (fs0.skin.isEmpty()) return state
    val keepBrush = fs0.skin.filterKeys { id ->
      val spec = RetouchCatalog.toolOf(id)
      spec != null && spec.needsBrush
    }
    val replaced = keepBrush + config.values.filterKeys { id ->
      RetouchCatalog.toolOf(id)?.category == RetouchCategory.SKIN
    }.mapValues { (id, v) -> (RetouchCatalog.toolOf(id) ?: return@mapValues v).clamp(v) }
    if (replaced == fs0.skin) return state
    return state.withFaceState(faceKey, fs0.copy(skin = replaced))
  }

  /**
   * Relighting LOOK presets - mutually exclusive (CapCut contract: one light look at a time).
   * Device report 2026-11-06: tapping every light card accumulated ALL of their intensities in
   * one lighting state ("SB preset add hoty Han" - all presets add into one blob), and the old
   * renderer drew that pile as a visible brightened disc. The direct tone tools (face exposure,
   * contrast, shadow/highlight, background balance, fill light, temperature) stay additive -
   * they are independent grades, not looks.
   */
  val LIGHT_LOOK_TOOLS: Set<String> = setOf(
    "studio", "soft", "directional", "cinematic", "light_natural", "relight_3d",
    "warm_light", "cool_light", "portrait_light",
  )

  /**
   * Relighting REPLACE semantics: before a light-look preset's values are applied, every OTHER
   * look's intensity key is removed from the face's lighting state (the previous card's badge
   * clears). Non-look lighting keys and other categories are untouched. No-op for configs that
   * carry no look key. Pure Kotlin, JVM-locked in RetouchPresetsTest.
   */
  fun replaceLightLook(
    state: com.example.engine.retouch.state.RetouchState,
    faceKey: String,
    config: PresetConfig,
  ): com.example.engine.retouch.state.RetouchState {
    val newLookKeys = config.values.keys.filter { it in LIGHT_LOOK_TOOLS }
    if (newLookKeys.isEmpty()) return state
    val fs0 = state.faceState(faceKey)
    if (fs0.lighting.intensities.isEmpty()) return state
    val staleLookKeys = LIGHT_LOOK_TOOLS - newLookKeys.toSet()
    val cleaned = fs0.lighting.intensities.filterKeys { it !in staleLookKeys }
    if (cleaned == fs0.lighting.intensities) return state
    return state.withFaceState(
      faceKey,
      fs0.copy(lighting = fs0.lighting.copy(intensities = cleaned)),
    )
  }

  /**
   * TRUE when the face's lighting state IS this look preset: the config's keys are present at
   * their configured values AND no other look key is set. The "applied" badge contract for the
   * Relighting gallery - ONE light card checks at a time, mirroring [isSkinLookActive].
   */
  fun isLightLookActive(
    state: com.example.engine.retouch.state.RetouchState,
    faceKey: String,
    toolId: String,
  ): Boolean {
    if (toolId !in LIGHT_LOOK_TOOLS) return false
    val config = configFor(toolId) ?: return false
    val intensities = state.faceState(faceKey).lighting.intensities
    if (intensities.isEmpty()) return false
    for ((key, value) in config.values) {
      val spec = RetouchCatalog.toolOf(key) ?: return false
      val current = intensities[key] ?: return false
      if (kotlin.math.abs(current - spec.clamp(value)) > 0.01f) return false
    }
    for (other in LIGHT_LOOK_TOOLS) {
      if (other == toolId) continue
      if ((intensities[other] ?: 0f) > 0.001f) return false
    }
    return true
  }

  /**
   * Per-light LOOK profile - the "presets connect to the added light" contract. Tapping a look
   * with a positional light selected reconfigures THAT light (geometry, softness, strength,
   * temperature, color) instead of writing the face-level intensity blob, so the circle the
   * user drags on the preview IS the preset they tapped. Every value stays inside the light
   * editor's slider clamps (radius 0.03..0.95, spread 0.05..3, feather >= 0.02,
   * intensity <= 1.5, temperature -1..1, rotation -180..180).
   */
  data class LightLookProfile(
    val radius: Float,
    val spreadX: Float,
    val spreadY: Float,
    val rotation: Float,
    val feather: Float,
    val falloff: Float,
    val intensity: Float,
    val temperature: Float,
    val colorArgb: Long,
  )

  val LIGHT_LOOK_PROFILES: Map<String, LightLookProfile> = mapOf(
    // soft box from the front, wide and gentle
    "studio" to LightLookProfile(0.34f, 0.9f, 0.9f, 20f, 0.55f, 0.5f, 1.1f, 0.12f, 0xFFE9D5B8),
    "soft" to LightLookProfile(0.62f, 1.4f, 1.4f, 0f, 0.9f, 0.25f, 0.75f, 0.05f, 0xFFFFFFL),
    "directional" to LightLookProfile(0.26f, 0.55f, 0.55f, -35f, 0.35f, 0.7f, 1.2f, -0.08f, 0xFFD0E4FF),
    "cinematic" to LightLookProfile(0.22f, 0.5f, 0.5f, 40f, 0.4f, 0.75f, 1.25f, 0.2f, 0xFFFFD9A0),
    "light_natural" to LightLookProfile(0.55f, 1.2f, 1.2f, 0f, 0.75f, 0.35f, 0.8f, 0f, 0xFFFFFFL),
    "relight_3d" to LightLookProfile(0.3f, 0.8f, 0.8f, -60f, 0.5f, 0.6f, 1.15f, -0.05f, 0xFFB8C6FF),
    "warm_light" to LightLookProfile(0.45f, 1f, 1f, 0f, 0.6f, 0.45f, 1f, 0.45f, 0xFFE9D5B8),
    "cool_light" to LightLookProfile(0.45f, 1f, 1f, 0f, 0.6f, 0.45f, 1f, -0.45f, 0xFFD0E4FF),
    "portrait_light" to LightLookProfile(0.38f, 0.85f, 0.85f, 25f, 0.65f, 0.5f, 0.95f, 0.08f, 0xFFFFC4D0),
  )

  /** The light profile for a look tool id, or null for unknown ids (never fabricated). */
  fun lightLookProfileFor(toolId: String): LightLookProfile? = LIGHT_LOOK_PROFILES[toolId]

  /**
   * Applies a preset configuration to [state] EXACTLY like the corresponding slider setters do
   * (same fields, same clamping), as ONE transaction: the caller commits once -> one undo step,
   * one preview refresh. Pure Kotlin.
   */
  fun applyToState(
    state: com.example.engine.retouch.state.RetouchState,
    faceKey: String,
    config: PresetConfig,
  ): com.example.engine.retouch.state.RetouchState {
    var out = state
    for ((toolId, value) in config.values) {
      val spec = RetouchCatalog.toolOf(toolId) ?: continue
      // ONE write path (RetouchToolStores) shared with the slider setter, so a preset and a
      // slider can never disagree about WHICH store a tool lives in.
      out = when (spec.category) {
        RetouchCategory.CLEANUP, RetouchCategory.ADVANCED -> RetouchToolStores.writeClipLevel(out, spec, value)
        else -> RetouchToolStores.write(out, faceKey, spec, value)
      }
    }
    var fs = out.faceState(faceKey)
    // Skin exclusivity (2026-12-28, 20-agent audit): a gallery SKIN preset and the SkinLook row
    // are the SAME engine rendered from two state namespaces that used to ADD together in
    // SkinRetouchEngine.buildForFace (manual + look clamped at 1.0) - gallery "smooth" (0.55)
    // + look "Smooth Skin" (~0.70) reached full texture-wipe strength at defaults, one of the
    // reported "solid painted surface" paths. The namespaces are now mutually exclusive:
    // applying a gallery SKIN preset clears the look row. Painted brush strokes survive (they
    // are orthogonal work - the same rule replaceSkinLook applies to looks).
    val touchesSkin = config.values.keys.any { RetouchCatalog.toolOf(it)?.category == RetouchCategory.SKIN }
    if (touchesSkin && (fs.skinLook != null || fs.skinAdjust.isNotEmpty())) {
      fs = fs.copy(skinLook = null, skinAdjust = emptyMap())
    }
    if (config.colors.isNotEmpty()) {
      val lips = config.colors.filterKeys { it == "lip_color" }
      val makeup = config.colors.filterKeys { RetouchCatalog.toolOf(it)?.category == RetouchCategory.MAKEUP }
      if (lips.isNotEmpty()) fs = fs.copy(colors = fs.colors + lips)
      if (makeup.isNotEmpty()) fs = fs.copy(makeup = fs.makeup.copy(colors = fs.makeup.colors + makeup))
    }
    config.hairColor?.let { c -> fs = fs.copy(hair = fs.hair.copy(colorArgb = c)) }
    return out.withFaceState(faceKey, fs)
  }

  /**
   * TRUE when the face's skin map IS this preset's look: every value key the config writes is
   * present at (almost) exactly the config value, and no OTHER non-brush skin key is set. This
   * is the "applied" badge contract for the gallery cards - ONE skin preset card shows a check
   * (the active look), never a pile of per-component badges. It replaces the intensity-based
   * badge for the SKIN category only, because preset configurations SHARE value keys (e.g.
   * "adaptive" writes smooth=0.5 + adaptive=0.7, which also lit the bare "smooth" card and
   * made one tap produce multiple checkmarks - the reported screenshot bug).
   *
   * Manual slider edits keep working: the moment a value drifts from the config (or an extra
   * key is set) the badge clears - the state is then no longer the preset, which is the truth
   * the UI must show. Brush-driven skin work (painted strokes) does not break the badge.
   * Pure Kotlin.
   */
  fun isSkinLookActive(
    state: com.example.engine.retouch.state.RetouchState,
    faceKey: String,
    toolId: String,
  ): Boolean {
    val config = configFor(toolId) ?: return false
    val spec = RetouchCatalog.toolOf(toolId) ?: return false
    if (spec.category != RetouchCategory.SKIN || config.selectOnly) return false
    val skin = state.faceState(faceKey).skin
    if (skin.isEmpty()) return false
    for ((key, value) in config.values) {
      val keySpec = RetouchCatalog.toolOf(key) ?: return false
      if (keySpec.category != RetouchCategory.SKIN) return false
      val current = skin[key] ?: return false
      if (kotlin.math.abs(current - keySpec.clamp(value)) > 0.01f) return false
    }
    for (key in skin.keys) {
      val keySpec = RetouchCatalog.toolOf(key) ?: continue
      if (keySpec.category != RetouchCategory.SKIN) continue
      if (keySpec.needsBrush) continue
      if (key !in config.values) return false
    }
    return true
  }

  /**
   * The RESET half of a preset tap: removes EVERY value the configuration writes (all tool
   * intensities it touches, the default colors it shipped, the hair color) - symmetric with
   * [applyToState], so "apply preset -> adjust slider -> Reset" returns the state to identity
   * instead of leaving the preset's supporting keys behind. Unknown tool ids change nothing
   * (the caller falls back to the per-tool reset). Pure Kotlin.
   */
  fun removePreset(
    state: com.example.engine.retouch.state.RetouchState,
    faceKey: String,
    toolId: String,
  ): com.example.engine.retouch.state.RetouchState {
    val config = configFor(toolId) ?: return state
    var out = state
    // ONE removal path (RetouchToolStores), symmetric with applyToState above.
    for (key in config.values.keys + config.colors.keys) {
      val spec = RetouchCatalog.toolOf(key) ?: continue
      out = when (spec.category) {
        RetouchCategory.CLEANUP, RetouchCategory.ADVANCED -> RetouchToolStores.removeClipLevel(out, spec)
        else -> RetouchToolStores.remove(out, faceKey, spec)
      }
    }
    var fs = out.faceState(faceKey)
    if (config.hairColor != null) fs = fs.copy(hair = fs.hair.copy(colorArgb = null))
    // Skin exclusivity (reset half): resetting a gallery SKIN preset must not leave the
    // SkinLook row rendering - the reset used to clear only the gallery keys while the active
    // look kept rendering underneath ("preset reset but the effect is still on").
    val touchesSkin = config.values.keys.any { RetouchCatalog.toolOf(it)?.category == RetouchCategory.SKIN }
    if (touchesSkin && (fs.skinLook != null || fs.skinAdjust.isNotEmpty())) {
      fs = fs.copy(skinLook = null, skinAdjust = emptyMap())
    }
    return out.withFaceState(faceKey, fs)
  }
}
