package com.example.engine.retouch.core

/**
 * Master Retouch catalog: every visible tool, its category, range and the engine capability it maps to.
 *
 * Pure Kotlin (no Android imports) so the JVM test harness can verify catalog integrity.
 * The catalog is the single source of truth shared by the UI (labels/ranges), the state codec
 * (default / reset semantics) and the per-frame evaluation (which pass consumes which tool).
 *
 * A tool is "real" when changing its value changes the rendered frame through
 * [com.example.engine.retouch.video.RetouchFrameProcessor] -> RetouchStage. There are no
 * decorative entries here.
 */
enum class RetouchCategory(val id: String, val label: String) {
  SKIN("skin", "Skin"),
  FACE("face", "Face"),
  EYES_LIPS("eyes", "Eyes & Lips"),
  MAKEUP("makeup", "Makeup"),
  HAIR("hair", "Hair"),
  BODY("body", "Body"),
  RELIGHTING("lighting", "Relighting"),
  CLEANUP("cleanup", "Cleanup"),
  ADVANCED("advanced", "Advanced");

  companion object {
    fun fromId(id: String?): RetouchCategory? = entries.firstOrNull { it.id == id }
  }
}

/**
 * One retouch tool. Intensity values live in the persisted [com.example.engine.retouch.state.RetouchState]
 * per face; `styles` select named parameter bundles (makeup finishes, relighting presets),
 * `needsColor` tools carry an ARGB in the state, `needsBrush` tools paint strokes.
 */
data class RetouchToolSpec(
  val id: String,
  val category: RetouchCategory,
  val label: String,
  val defaultValue: Float = 0f,
  val min: Float = 0f,
  val max: Float = 1f,
  val signed: Boolean = false,
  val styles: List<String> = emptyList(),
  val needsColor: Boolean = false,
  val needsBrush: Boolean = false,
  val description: String,
) {
  fun clamp(v: Float): Float = v.coerceIn(min, max)
  fun isNeutral(v: Float): Boolean = kotlin.math.abs(v - defaultValue) < 0.001f
}

/** Makeup style ids (each maps to a real finish parameter bundle in MakeupEngine). */
object RetouchStyles {
  val FOUNDATION = listOf("natural", "matte", "soft", "full_coverage", "tone_match")
  val BLUSH = listOf("soft", "rose", "peach", "natural")
  val LIPSTICK = listOf("matte", "glossy", "natural", "tint", "custom")
  val EYESHADOW = listOf("natural", "smokey", "glitter")
}

object RetouchCatalog {

  private fun tool(
    id: String, category: RetouchCategory, label: String, description: String,
    signed: Boolean = false, styles: List<String> = emptyList(),
    needsColor: Boolean = false, needsBrush: Boolean = false,
  ) = RetouchToolSpec(
    id = id, category = category, label = label,
    defaultValue = 0f, min = if (signed) -1f else 0f, max = 1f, signed = signed,
    styles = styles, needsColor = needsColor, needsBrush = needsBrush, description = description,
  )

  val SKIN_TOOLS = listOf(
    tool("smooth", RetouchCategory.SKIN, "AI Skin Smooth", "Edge-aware frequency-separation smoothing inside the AI skin mask."),
    tool("blemish", RetouchCategory.SKIN, "Blemish Removal", "Suppresses high-frequency outlier spots while keeping pores."),
    tool("acne", RetouchCategory.SKIN, "Acne & Pimple", "Detects red high-frequency blobs inside the face and fills them from surrounding skin."),
    tool("pores", RetouchCategory.SKIN, "Pore Preservation", "Raises the high-frequency retention floor so pores survive smoothing."),
    tool("wrinkle", RetouchCategory.SKIN, "Wrinkle Reduction", "Directional high-frequency attenuation along dominant wrinkle orientation."),
    tool("texture_restore", RetouchCategory.SKIN, "Texture Restore", "Boosts the preserved high-frequency layer after smoothing."),
    tool("tone_even", RetouchCategory.SKIN, "Skin Tone Evenness", "Low-frequency chroma normalization toward the local skin mean."),
    tool("dark_circle", RetouchCategory.SKIN, "Dark Circles", "Under-eye band lift: brighten + desaturate the low-frequency layer."),
    tool("localized", RetouchCategory.SKIN, "Localized Correct", "Brush-masked low-frequency correction (brighten/even painted areas).", needsBrush = true),
    tool("adaptive", RetouchCategory.SKIN, "Adaptive Smooth", "Modulates smoothing strength by local texture variance."),
    tool("detail", RetouchCategory.SKIN, "Detail Recovery", "Unsharp re-injection of fine detail after heavy smoothing."),
    tool("natural", RetouchCategory.SKIN, "Natural Enhance", "Gentle combined LF+HF pass tuned to avoid plastic skin."),
    tool("low_freq", RetouchCategory.SKIN, "Low Frequency", "Direct control over the color/tone (low-frequency) correction layer."),
    tool("high_freq", RetouchCategory.SKIN, "High Frequency", "Direct control over the texture (high-frequency) preservation layer."),
  )

  val FACE_TOOLS = listOf(
    tool("slim", RetouchCategory.FACE, "Face Slim", "Lateral pushes along the mesh cheek boundary."),
    tool("jawline", RetouchCategory.FACE, "Jawline Adjust", "Jaw-point reshaping from the mesh jaw region."),
    tool("cheekbone", RetouchCategory.FACE, "Cheekbone Enhance", "Lift + slight magnify at the mesh cheekbone points."),
    tool("chin", RetouchCategory.FACE, "Chin Shape", "Chin extend/shorten along the chin axis (signed).", signed = true),
    tool("forehead", RetouchCategory.FACE, "Forehead Adjust", "Forehead height change along the brow line (signed).", signed = true),
    tool("nose_slim", RetouchCategory.FACE, "Nose Slim", "Lateral narrowing at the mesh nose-bridge wings."),
    tool("nose_bridge", RetouchCategory.FACE, "Nose Bridge", "Bridge height shading + push (signed).", signed = true),
    tool("nose_tip", RetouchCategory.FACE, "Nose Tip", "Tip raise/lower along the nose axis (signed).", signed = true),
    tool("face_symmetry", RetouchCategory.FACE, "Face Symmetry", "Detects left/right mesh asymmetry and applies corrective mirrored pushes."),
    tool("face_width", RetouchCategory.FACE, "Face Width", "Temple-width pushes at the face boundary extremes (signed).", signed = true),
    tool("face_height", RetouchCategory.FACE, "Face Height", "Vertical stretch/compress of the face region (signed).", signed = true),
    tool("proportion", RetouchCategory.FACE, "Proportion", "Balanced combined reshape toward canonical facial proportions."),
    tool("cheek", RetouchCategory.FACE, "Cheek Adjust", "Cheek fullness in/out (signed).", signed = true),
    tool("contour", RetouchCategory.FACE, "Face Contour", "Boundary shading along the mesh face contour (makeup-style darkening)."),
  )

  val EYE_TOOLS = listOf(
    tool("brighten", RetouchCategory.EYES_LIPS, "Eye Brighten", "Sclera luminance lift inside the mesh eye region (iris excluded)."),
    tool("sharpen", RetouchCategory.EYES_LIPS, "Eye Sharpen", "Unsharp-mask detail boost inside the eye region."),
    tool("iris", RetouchCategory.EYES_LIPS, "Iris Enhance", "Saturation/contrast boost inside the estimated iris disc."),
    tool("size", RetouchCategory.EYES_LIPS, "Eye Size", "Radial magnify at the eye centers via the warp engine (signed).", signed = true),
    tool("eye_shape", RetouchCategory.EYES_LIPS, "Eye Shape", "Eye-corner lift/tilt pushes (signed).", signed = true),
    tool("bag_removal", RetouchCategory.EYES_LIPS, "Eye Bag Removal", "Under-eye low-frequency correction band."),
    tool("eyelid", RetouchCategory.EYES_LIPS, "Eyelid Correct", "Upper-lid crease shading adjustment (signed).", signed = true),
    tool("eye_symmetry", RetouchCategory.EYES_LIPS, "Eye Symmetry", "Balances brightness/shading between left and right eye."),
    tool("glow", RetouchCategory.EYES_LIPS, "Natural Eye Glow", "Soft screen-blend highlight around the eye region."),
    tool("iris_detail", RetouchCategory.EYES_LIPS, "Iris Detail", "High-frequency re-injection inside the iris disc."),
    tool("white_correction", RetouchCategory.EYES_LIPS, "Eye White Correct", "Neutralizes yellow/red cast in the sclera."),
    tool("eyelash", RetouchCategory.EYES_LIPS, "Eyelash Enhance", "Darkens high-frequency lashes along the upper-lid band."),
    tool("natural_eye", RetouchCategory.EYES_LIPS, "Natural Eye", "Subtle eye-brightening, iris definition and white correction as one restrained eye look."),
  )

  val TEETH_TOOLS = listOf(
    tool("whitening", RetouchCategory.EYES_LIPS, "Teeth Whitening", "Desaturate + brighten + de-red inside the teeth region of the mouth polygon."),
    tool("brightening", RetouchCategory.EYES_LIPS, "Teeth Brighten", "Pure luminance lift in the teeth region."),
    tool("teeth_detail", RetouchCategory.EYES_LIPS, "Teeth Detail", "Preserves/reinjects teeth micro-texture during whitening."),
    tool("natural_tone", RetouchCategory.EYES_LIPS, "Natural Tone", "Bounds whitening so teeth keep a natural warm white."),
  )

  val LIP_TOOLS = listOf(
    tool("lip_color", RetouchCategory.EYES_LIPS, "Lip Color", "Luminance-preserving recolor inside the mesh lip polygon.", needsColor = true),
    tool("plump", RetouchCategory.EYES_LIPS, "Lip Plump", "Outward radial pushes at the lip boundary."),
    tool("lip_shape", RetouchCategory.EYES_LIPS, "Lip Shape", "Cupid's-bow / corner reshaping pushes (signed).", signed = true),
    tool("lip_smooth", RetouchCategory.EYES_LIPS, "Lip Smooth", "Frequency-separation smoothing inside the lips."),
    tool("definition", RetouchCategory.EYES_LIPS, "Lip Definition", "Edge high-frequency boost along the lip border."),
    tool("gloss", RetouchCategory.EYES_LIPS, "Lip Gloss", "Specular streak highlight on the lower lip."),
    tool("lip_brightness", RetouchCategory.EYES_LIPS, "Lip Brightness", "Luminance lift inside the lips (signed).", signed = true),
    tool("lip_symmetry", RetouchCategory.EYES_LIPS, "Lip Symmetry", "Balances color/shading between left and right lip halves."),
  )

  val MAKEUP_TOOLS = listOf(
    tool("foundation", RetouchCategory.MAKEUP, "Foundation", "Face-region foundation layer with finish styles + skin-tone matching.", styles = RetouchStyles.FOUNDATION, needsColor = true),
    tool("blush", RetouchCategory.MAKEUP, "Blush", "Cheek radial gradient layers.", styles = RetouchStyles.BLUSH, needsColor = true),
    tool("lipstick", RetouchCategory.MAKEUP, "Lipstick", "Lip color layer with finish styles.", styles = RetouchStyles.LIPSTICK, needsColor = true),
    tool("lip_tint", RetouchCategory.MAKEUP, "Lip Tint", "Low-opacity gradient lip stain.", needsColor = true),
    tool("eyeliner", RetouchCategory.MAKEUP, "Eyeliner", "Upper-lid rim darkening following the mesh eye contour.", needsColor = true),
    tool("eyeshadow", RetouchCategory.MAKEUP, "Eyeshadow", "Lid-band gradient with natural/smokey/glitter finishes.", styles = RetouchStyles.EYESHADOW, needsColor = true),
    tool("eyebrow_shape", RetouchCategory.MAKEUP, "Brow Shape", "Brow-region grooming pushes at the mesh eyebrows."),
    tool("eyebrow_color", RetouchCategory.MAKEUP, "Brow Color", "Brow-region recolor with texture preservation.", needsColor = true),
    tool("contouring", RetouchCategory.MAKEUP, "Contouring", "Face-boundary shading bands from the mesh contour."),
    tool("highlighting", RetouchCategory.MAKEUP, "Highlighting", "T-zone / cheekbone highlight discs."),
    tool("face_glow", RetouchCategory.MAKEUP, "Face Glow", "Soft overall luminous glow inside the face."),
    tool("nose_contour", RetouchCategory.MAKEUP, "Nose Contour", "Nose-side shading strips from the mesh nose region."),
    tool("cheek_contour", RetouchCategory.MAKEUP, "Cheek Contour", "Under-cheekbone shading arcs."),
    tool("makeup_custom", RetouchCategory.MAKEUP, "Custom Makeup", "User-painted makeup layer with color + opacity.", needsColor = true, needsBrush = true),
    tool("natural_makeup", RetouchCategory.MAKEUP, "Natural Makeup", "Balanced translucent foundation, cheek tint and lip stain over semantic face regions."),
  )

  val HAIR_TOOLS = listOf(
    tool("hair_smooth", RetouchCategory.HAIR, "Hair Smooth", "Edge-aware smoothing inside the hair mask."),
    tool("flyaway", RetouchCategory.HAIR, "Flyaway Removal", "Suppresses small high-frequency strands near the hair boundary."),
    tool("volume", RetouchCategory.HAIR, "Hair Volume", "Root-anchored strand-fullness shaping inside the hair mask."),
    tool("shine", RetouchCategory.HAIR, "Hair Shine", "Specular band boost along the hair flow."),
    tool("hair_color", RetouchCategory.HAIR, "Hair Color", "Luminance-preserving recolor inside the brush/color-seeded hair mask.", needsColor = true, needsBrush = true),
    tool("hairline", RetouchCategory.HAIR, "Hairline Correct", "Hairline push/soften (signed).", signed = true),
    tool("grey_coverage", RetouchCategory.HAIR, "Grey Coverage", "Chroma boost toward the target color on low-saturation strands.", needsColor = true),
    tool("density", RetouchCategory.HAIR, "Density Enhance", "Boundary densification shading."),
    tool("frizz", RetouchCategory.HAIR, "Frizz Reduction", "Micro-texture suppression inside the hair mask."),
    tool("detail_recovery", RetouchCategory.HAIR, "Detail Recovery", "Strand high-frequency re-injection."),
    tool("root_color", RetouchCategory.HAIR, "Root Color", "Top-anchored gradient recolor at the roots.", needsColor = true),
    tool("highlight", RetouchCategory.HAIR, "Hair Highlight", "Natural highlight streaks generated from the luminance field."),
  )

  val BODY_TOOLS = listOf(
    tool("body_slim", RetouchCategory.BODY, "Body Slim", "Pose-guided torso slimming through the body warp channels."),
    tool("waist", RetouchCategory.BODY, "Waist Adjust", "Waist-width channel of the body warp engine."),
    tool("shoulders", RetouchCategory.BODY, "Shoulder Width", "Shoulder-width channel (signed).", signed = true),
    tool("arm_slim", RetouchCategory.BODY, "Arm Slim", "Lateral pushes along the pose arm segments."),
    tool("leg_length", RetouchCategory.BODY, "Leg Length", "Leg-length channel of the body warp engine."),
    tool("height_adjust", RetouchCategory.BODY, "Height Adjust", "Pose-anchored leg-lengthening pushes at tracked knees and ankles."),
    tool("posture", RetouchCategory.BODY, "Posture Correct", "Shoulder-line leveling warp from pose landmarks."),
    tool("neck", RetouchCategory.BODY, "Neck Adjust", "Neck length/slim ops at the pose neck points (signed).", signed = true),
    tool("body_proportion", RetouchCategory.BODY, "Body Proportion", "Balanced head/shoulder/hip proportion warp."),
    tool("hip", RetouchCategory.BODY, "Hip Adjust", "Hip-width pushes at the pose hip points (signed).", signed = true),
    tool("leg_shape", RetouchCategory.BODY, "Leg Shape", "Calf/thigh shaping pushes along the leg segments."),
    tool("arm_shape", RetouchCategory.BODY, "Arm Shape", "Arm curvature shaping (signed).", signed = true),
    tool("curve", RetouchCategory.BODY, "Body Curve", "Waist-hip differential curve shaping."),
    tool("shoulder_adjust", RetouchCategory.BODY, "Shoulder Slope", "Shoulder slope angle correction (signed).", signed = true),
    tool("custom", RetouchCategory.BODY, "Custom Reshape", "User-placed push points (strokes interpreted as direction handles).", needsBrush = true),
  )

  val LIGHTING_TOOLS = listOf(
    tool("relighting", RetouchCategory.RELIGHTING, "AI Relighting", "Master relight strength over mesh-derived normals."),
    tool("face_light", RetouchCategory.RELIGHTING, "Face Light", "Frontal fill light on the face region."),
    tool("shadow_recovery", RetouchCategory.RELIGHTING, "Shadow Recovery", "Lifts crushed shadows inside the face mask."),
    tool("highlight_control", RetouchCategory.RELIGHTING, "Highlight Control", "Compresses/blows down highlights inside the face mask (signed).", signed = true),
    tool("studio", RetouchCategory.RELIGHTING, "Studio Light", "Preset: three-point studio configuration."),
    tool("soft", RetouchCategory.RELIGHTING, "Soft Light", "Preset: large soft frontal source."),
    tool("directional", RetouchCategory.RELIGHTING, "Directional", "Preset: hard side light at 45°."),
    tool("cinematic", RetouchCategory.RELIGHTING, "Cinematic", "Preset: low-key warm key + cool rim."),
    tool("light_natural", RetouchCategory.RELIGHTING, "Natural", "Preset: gentle daylight correction."),
    tool("relight_3d", RetouchCategory.RELIGHTING, "3D Relight", "Depth/normal-driven relight strength (uses the mesh depth proxy)."),
    tool("background_balance", RetouchCategory.RELIGHTING, "Background Balance", "Matches background luminance to the retouched face."),
    tool("face_exposure", RetouchCategory.RELIGHTING, "Face Exposure", "Exposure offset limited to the face mask (signed).", signed = true),
    tool("portrait_contrast", RetouchCategory.RELIGHTING, "Portrait Contrast", "Contrast S-curve inside the face mask (signed).", signed = true),
    tool("light_temperature", RetouchCategory.RELIGHTING, "Light Temp", "Warm/cool tint of the added light (signed).", signed = true),
    tool("warm_light", RetouchCategory.RELIGHTING, "Warm Light", "Warm portrait-light look with a real illumination tint and face-local light contribution."),
    tool("cool_light", RetouchCategory.RELIGHTING, "Cool Light", "Cool portrait-light look with a real illumination tint and face-local light contribution."),
    tool("bright_face", RetouchCategory.RELIGHTING, "Bright Face", "Combines face-local exposure lift with frontal fill light."),
    tool("portrait_light", RetouchCategory.RELIGHTING, "Portrait Light", "Soft directional portrait illumination shaped by the face depth proxy."),
  )

  val CLEANUP_TOOLS = listOf(
    tool("remove_objects", RetouchCategory.CLEANUP, "Remove Objects", "Brush-masked pyramid content-aware fill (C++).", needsBrush = true),
    tool("face_spots", RetouchCategory.CLEANUP, "Remove Face Spots", "Automatic high-frequency red-blob detection inside the face + fill."),
    tool("stray_hair", RetouchCategory.CLEANUP, "Stray Hair", "Thin-structure detection + boundary fill near the hair/face border."),
    tool("background_distraction", RetouchCategory.CLEANUP, "BG Distraction", "Fill inside the background region (person mask complement).", needsBrush = true),
    tool("inpainting", RetouchCategory.CLEANUP, "AI Inpainting", "Iterative diffusion + pyramid structure fill of the painted mask.", needsBrush = true),
    tool("object_eraser", RetouchCategory.CLEANUP, "Object Eraser", "Quick tap-to-erase with automatic local mask growth.", needsBrush = true),
    tool("smart_select", RetouchCategory.CLEANUP, "Smart Select", "Tap point grows a color-consistent region mask (flood select).", needsBrush = true),
    tool("content_fill", RetouchCategory.CLEANUP, "Content-Aware Fill", "Fill with boundary patch blending.", needsBrush = true),
    tool("detail_reconstruction", RetouchCategory.CLEANUP, "Detail Reconstruction", "Re-injects boundary texture into filled regions."),
    tool("background_repair", RetouchCategory.CLEANUP, "Background Repair", "Feathered fill pass for background areas.", needsBrush = true),
    tool("local_removal", RetouchCategory.CLEANUP, "Local Removal", "Small-radius precise removal strokes.", needsBrush = true),
    tool("brush", RetouchCategory.CLEANUP, "Cleanup Brush", "Manual cleanup brush (mask-only; combine with a fill tool).", needsBrush = true),
  )

  val ADVANCED_TOOLS = listOf(
    tool("master", RetouchCategory.ADVANCED, "Master Strength", "Global multiplier over every retouch effect."),
    tool("sculpt_refine", RetouchCategory.ADVANCED, "Sculpt Refine", "Warp falloff refinement (tighter/softer deform edges)."),
    tool("mask_feather", RetouchCategory.ADVANCED, "Mask Feather", "Global feather over all retouch region masks."),
    tool("temporal", RetouchCategory.ADVANCED, "Temporal Smooth", "Frame-to-frame stabilization of retouch masks/landmarks in video."),
  )

  val ALL_TOOLS: List<RetouchToolSpec> =
    SKIN_TOOLS + FACE_TOOLS + EYE_TOOLS + TEETH_TOOLS + LIP_TOOLS +
      MAKEUP_TOOLS + HAIR_TOOLS + BODY_TOOLS + LIGHTING_TOOLS + CLEANUP_TOOLS + ADVANCED_TOOLS

  private val byId: Map<String, RetouchToolSpec> = ALL_TOOLS.associateBy { it.id }

  fun toolOf(id: String): RetouchToolSpec? = byId[id]

  fun toolsOf(category: RetouchCategory): List<RetouchToolSpec> = ALL_TOOLS.filter { it.category == category }

  /** Panel gallery order: the 9 master categories. */
  val PANEL_CATEGORIES: List<RetouchCategory> = RetouchCategory.entries.toList()

  /**
   * Default processing order (also the dependency graph order in RetouchEngineRegistry):
   * cleanup first (fills holes before beauty work), then skin, sculpt, eyes/lips, makeup,
   * hair, body, lighting last (light grades the retouched surface).
   */
  val DEFAULT_ORDER: List<RetouchCategory> = listOf(
    RetouchCategory.CLEANUP, RetouchCategory.SKIN, RetouchCategory.FACE, RetouchCategory.EYES_LIPS,
    RetouchCategory.MAKEUP, RetouchCategory.HAIR, RetouchCategory.BODY, RetouchCategory.RELIGHTING,
  )
}

/**
 * Engine-wide configuration: quality policy, cache budgets and capability limits.
 * Values are conservative defaults; the RetouchManager tightens them on low-memory devices.
 */
object RetouchConfig {

  /**
   * Default Advanced > Temporal Smooth strength (2026-12-28, 20-agent audit): landmark/mask
   * stabilization used to default OFF, so a fresh install rendered raw per-frame meshes while
   * the smoother stack sat unused. 0.5 gives meaningful stabilization with a bounded (<=1 frame
   * at 30fps) group delay; an explicit Advanced slider value always wins.
   */
  const val DEFAULT_TEMPORAL = 0.5f
  /** Analysis resolution used for mesh/mask work (matches the face tracking stack). */
  const val ANALYSIS_LONG_SIDE = 640

  /** Region/makeup mask texture edge (baked on CPU from the 468-point mesh). */
  const val MASK_TEXTURE_EDGE = 256

  /**
   * Mask feather used when the user never touched the Advanced > Mask Feather slider.
   * A hard (0) default made every retouch mask show a visible boundary ring around the face;
   * CapCut-grade retouch blends the region edge out smoothly by default.
   */
  const val DEFAULT_MASK_FEATHER = 0.65f

  /** Max warp ops per face per pass (the FaceWarpPass hardware limit is 16). */
  const val MAX_WARP_OPS = 16

  /** Max makeup feature layers composited per face in one pass. */
  const val MAX_MAKEUP_LAYERS = 12

  /** Preview freshness window for held tracking results (mirrors ClipFaceTracker). */
  const val PREVIEW_HOLD_MS = 250L

  /** Export blocking timeout per lookup (mirrors ClipFaceTracker.EXPORT_TIMEOUT_MS). */
  const val EXPORT_TIMEOUT_MS = 20_000L

  /** Cached inpaint results kept per clip (LRU). */
  const val CLEANUP_CACHE_ENTRIES = 6

  /** Quality tiers: analysis cadence in ms and whether segmentation passes run. */
  enum class Quality(val cadenceMs: Long, val segmentation: Boolean, val label: String) {
    LOW(100L, false, "Performance"),
    MEDIUM(66L, true, "Balanced"),
    HIGH(33L, true, "Quality"),
    AUTO(66L, true, "Auto");
  }
}

/** Report of what a single processing run actually applied (no synthetic success flags). */
data class RetouchResult(
  val clipId: String,
  val timelinePosMs: Long,
  val appliedCategories: List<RetouchCategory>,
  val faceKeys: List<String>,
  val notes: List<String> = emptyList(),
)
