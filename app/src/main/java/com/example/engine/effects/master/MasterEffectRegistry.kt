package com.example.engine.effects.master

import com.example.domain.model.EffectType
import com.example.engine.effects.BodyReshapeParams

/**
 * MASTER EFFECTS REGISTRY
 * =======================
 * Single source of truth for every effect the Effects feature offers. The registry is populated
 * ONLY with implementations that were verified against the actual renderers:
 *
 *  - [EffectProcessorKind.GPU_SHADER_POST_PROCESS]: the effect is listed in BOTH
 *    GpuCompositionRenderer.isPostProcessShaderEffect (the application gate) AND the
 *    applyEffect uEffectType mapping (the shader selector). The compositor loops every active
 *    post-process effect in timelineStartMs order, for preview AND export, on video and image
 *    textures alike. No effect is registered here on the strength of its enum entry alone.
 *
 *  - [EffectProcessorKind.CANVAS_PROCEDURAL_OVERLAY]: the effect is in
 *    GpuCompositionRenderer.isProceduralOverlayEffect and is drawn by
 *    VideoEffectRenderer.renderEffectsOnCanvas / VfxCatalogRenderer onto a canvas texture that is
 *    composited over the frame (preview + export).
 *
 *  - [EffectProcessorKind.POSE_MESH_WARP]: the effect is a BodyReshapeParams preset executed by
 *    BodyWarpStage at the ML Kit BlazePose landmark positions reported by ClipBodyTracker —
 *    never at fixed screen coordinates. Warp strengths scale with detection confidence.
 *
 *  - [EffectProcessorKind.BODY_SEGMENTATION_FX]: the effect is executed by BodyMaskFxStage over
 *    the REAL on-device person mask (SubjectCutoutStage.ensureMask -> ML Kit subject
 *    segmentation). If the segmentation model is unavailable the stage passes through and the
 *    panel reports the missing dependency — no fake masks, no rectangles.
 *
 *  - [EffectProcessorKind.POSE_CANVAS_OVERLAY]: the effect is drawn by BodyPoseCanvasStage from
 *    ACTUAL BlazePose landmarks / timestamp-keyed pose history (skeleton, trails, particles),
 *    mapped through the same clip placement the warp uses. Landmarks that were not detected are
 *    not drawn.
 *
 *  - [EffectProcessorKind.ML_SUBJECT_CUTOUT]: on-device ML Kit subject segmentation
 *    (SubjectMaskWorker -> SubjectCutoutStage) with deterministic masks on export.
 *
 *  - [EffectProcessorKind.TRACKING_PIPELINE_ROUTE]: not a processor at all — a card that routes
 *    the user to an existing, genuinely tracked flow (Motion Tracking). It is clearly labelled
 *    and never claims to render anything itself.
 *
 * Effects listed as [MasterEffectDefinition.worksOnImage] were verified against the image-texture
 * path of the compositor (the frame-scoped picture() helper declared inside
 * CompositionRenderGraph, which resolves clips through imageTextureId; the GPU and canvas
 * stages downstream are texture-agnostic).
 *
 * This module is INDEPENDENT from:
 *  - Color Grading (com.ahstudio.color + FilterCatalog looks) — untouched, separate state.
 *  - AI matting/AI Suite backends (com.example.ai) — only the on-device cutout is bridged, and
 *    only through its own public API.
 *  - ML Tracking (com.example.engine.ai) — EffectsEngine consumes tracking outcomes (pose warp,
 *    subject masks) but never reimplements tracking.
 */
object MasterEffectRegistry {

  // ---------------------------------------------------------------------------------------------
  // VIDEO EFFECTS — verified GPU post-process shaders (shared preview + export compositor pass).
  // ---------------------------------------------------------------------------------------------
  val videoEffects: List<MasterEffectDefinition> = listOf(
    gpu("video_glitch", "Glitch Scanline", EffectType.GLITCH, "Digital scanline glitch with colour tearing."),
    gpu("video_rgb_split", "RGB Split", EffectType.RGB_SPLIT, "Chromatic channel separation, VHS-style fringing."),
    gpu("video_vhs", "1998 VHS Tape", EffectType.VHS_VINTAGE, "Analog videotape look with tracking noise."),
    gpu("video_crt", "CRT Scanline", EffectType.CRT_TV, "Tube-TV scanlines with curved-glass shading."),
    gpu("video_glow", "Glow", EffectType.GLOW, "Soft bloom around bright areas."),
    gpu("video_halo_glow", "Halo Glow", EffectType.HALO_GLOW, "Wide halo bloom with a dreamy lift."),
    gpu("video_blur", "Blur", EffectType.BLUR, "Uniform gaussian-style blur."),
    gpu("video_soft_focus", "Soft Focus Dream", EffectType.SOFT_FOCUS, "Romantic soft-focus diffusion."),
    gpu("video_motion_blur", "Motion Blur", EffectType.MOTION_BLUR, "Directional blur streaks along on-screen motion."),
    gpu("video_sharpen", "Sharpen", EffectType.SHARPEN, "Detail enhancement with clarity micro-contrast."),
    gpu("video_mosaic", "Mosaic Pixelate", EffectType.MOSAIC, "Classic pixelated mosaic."),
    gpu("video_vignette", "Vignette Dark", EffectType.VIGNETTE, "Darkened frame edges drawing focus to the centre."),
    gpu("video_noise", "Noise Grain", EffectType.NOISE, "Animated film-grain noise."),
    gpu("video_distortion", "Barrel Distortion", EffectType.DISTORTION, "Lens-style barrel warp with breathing motion."),
    gpu("video_wave", "Wave Ripple", EffectType.WAVE, "Travelling sine-wave distortion."),
    gpu("video_shockwave", "Shockwave", EffectType.RIPPLE, "Expanding ripple shockwaves."),
    gpu("video_fisheye", "Fisheye Lens", EffectType.FISHEYE, "Ultra-wide bulge distortion."),
    gpu("video_mirror", "Kaleido Mirror", EffectType.MIRROR, "Horizontal kaleidoscope mirroring."),
    gpu("video_lens_flare", "Anamorphic Flare", EffectType.LENS_FLARE, "Horizontal anamorphic streak with ghost hexagons."),
    gpu("video_solar_flare", "Solar Burst", EffectType.SOLAR_FLARE, "Corner sun burst with radiant rays."),
    gpu("video_light_leak", "Vintage Light Leak", EffectType.LIGHT_LEAK, "Warm analog light leaking in from the frame edge."),
    gpu("video_golden_hour", "Golden Hour Glow", EffectType.GOLDEN_HOUR, "Low-sun golden warmth across the frame."),
    gpu("video_bokeh", "Bokeh Dreams", EffectType.BOKEH, "Drifting bokeh light circles."),
    gpu("video_prism", "Prism Rainbow", EffectType.PARTY_PRISM, "Party prism rainbow refraction."),
    gpu("video_flash", "White Flash", EffectType.FLASH, "Rhythmic white flash pulses."),
    gpu("video_strobe", "RGB Strobe", EffectType.STROBE, "Club strobe alternating white and cyan."),
    gpu("video_shake", "Camera Shake", EffectType.SHAKE, "Handheld camera shake with micro-rotation."),
    gpu("video_zoom_pulse", "Zoom Pulse", EffectType.ZOOM, "Slow rhythmic zoom pulsing."),
    gpu("video_spin", "360 Spin", EffectType.SPIN, "Continuous 360-degree spin."),
    gpu("video_acid", "Psychedelic Acid", EffectType.ACID_TRIP, "Psychedelic hue cycling and warping.")
  )

  // ---------------------------------------------------------------------------------------------
  // COLOR & FILM — professional film-emulation looks. Real GPU shader branches (film RGB
  // curves, highlight roll-off, faded blacks, halation, grain, vignette) executed by the shared
  // preview/export compositor pass. Each look exposes its own parameter set through [params]
  // (color depth / highlights / shadows / grain …), persisted on EffectClip.paramsJson.
  // ---------------------------------------------------------------------------------------------
  val filmEffects: List<MasterEffectDefinition> = listOf(
    film(
      "film_kodak", "Kodak Film", EffectType.FILM_KODAK,
      "Kodak-inspired cinematic response: warm highlights, natural skin tones, soft roll-off, rich shadows, halation and organic grain.",
      listOf(
        EffectParamSpec("depth", "Color Depth", 0.55f),
        EffectParamSpec("highlights", "Highlights", 0.55f),
        EffectParamSpec("shadows", "Shadows", 0.5f),
        EffectParamSpec("grain", "Grain", 0.35f)
      )
    ),
    film(
      "film_fujifilm", "Fujifilm Film", EffectType.FILM_FUJIFILM,
      "Fujifilm-inspired colour science: natural green-cyan rendering, soft highlights, rich colour separation, fine grain.",
      listOf(
        EffectParamSpec("saturation", "Saturation", 0.5f),
        EffectParamSpec("shadow_tint", "Shadow Tint", 0.4f),
        EffectParamSpec("softness", "Highlight Softness", 0.5f),
        EffectParamSpec("grain", "Grain", 0.3f)
      )
    ),
    film(
      "film_cineprint", "CinePrint Look", EffectType.FILM_CINEPRINT,
      "Professional film-print appearance: rich contrast, deep cinematic shadows, smooth highlight compression, film halation.",
      listOf(
        EffectParamSpec("print", "Print Intensity", 0.55f),
        EffectParamSpec("halation", "Halation", 0.55f),
        EffectParamSpec("shadows", "Shadows", 0.5f),
        EffectParamSpec("grain", "Grain", 0.35f)
      )
    ),
    film(
      "film_vintage", "Vintage Film Stock", EffectType.FILM_VINTAGE_STOCK,
      "Classic analog film: faded blacks, warm vintage colours, reduced saturation, organic grain and vintage vignette.",
      listOf(
        EffectParamSpec("fading", "Fading", 0.45f),
        EffectParamSpec("warmth", "Warmth", 0.5f),
        EffectParamSpec("saturation", "Saturation", 0.35f),
        EffectParamSpec("grain", "Grain", 0.45f)
      )
    ),
    film(
      "film_ektachrome", "Ektachrome Look", EffectType.FILM_EKTACHROME,
      "Vibrant slide-film look: rich saturation, strong colour separation, crisp contrast, detailed highlights, deep shadows.",
      listOf(
        EffectParamSpec("vibrance", "Vibrance", 0.55f),
        EffectParamSpec("contrast", "Contrast", 0.5f),
        EffectParamSpec("shadows", "Shadows", 0.5f),
        EffectParamSpec("grain", "Grain", 0.25f)
      )
    )
  )

  // ---------------------------------------------------------------------------------------------
  // 3D & MOTION — genuine processing presets. Orbit = real perspective-projection post-process
  // shader (Motion3DMath is the CPU reference). Parallax = dedicated GPU depth stage over the
  // on-device subject mask (real fg/bg separation, never a fake zoom). The three tracking
  // presets are ROUTES into the real motion-tracking engine (LK optical flow + RANSAC
  // homography via PlaneTracker): Camera = full-frame camera path, Planar = homography corner
  // tracking with occlusion hold, Object = object lock + layer attach. Each route honestly
  // carries route3dMode so the panel preselects the right tracking mode.
  // ---------------------------------------------------------------------------------------------
  val motion3dEffects: List<MasterEffectDefinition> = listOf(
    MasterEffectDefinition(
      id = "m3d_camera_track", displayName = "3D Camera Tracking", category = MasterEffectCategory.MOTION_3D,
      processor = EffectProcessorKind.TRACKING_PIPELINE_ROUTE,
      worksOnVideo = true, worksOnImage = false,
      description = "Tracks the camera movement of the footage with the real planar tracker (feature points + RANSAC homography), with tracking quality, occlusion handling and manual correction — attach text/graphics that stay locked to the scene.",
      isRouteOnly = true, routeLabel = "Open 3D Camera Tracking", route3dMode = "camera"
    ),
    MasterEffectDefinition(
      id = "m3d_planar_track", displayName = "Planar Motion Tracking", category = MasterEffectCategory.MOTION_3D,
      processor = EffectProcessorKind.TRACKING_PIPELINE_ROUTE,
      worksOnVideo = true, worksOnImage = false,
      description = "Tracks flat surfaces (screens, walls, posters) with 4-corner homography tracking and attaches images, videos or text to the tracked surface — with smoothing, occlusion hold and correction controls.",
      isRouteOnly = true, routeLabel = "Open Planar Tracking", route3dMode = "planar"
    ),
    MasterEffectDefinition(
      id = "m3d_object_track", displayName = "3D Object Tracking", category = MasterEffectCategory.MOTION_3D,
      processor = EffectProcessorKind.TRACKING_PIPELINE_ROUTE,
      worksOnVideo = true, worksOnImage = false,
      description = "Tracks the selected object's position, scale and rotation with the real object tracker and attaches graphics that follow it as it moves.",
      isRouteOnly = true, routeLabel = "Open Object Tracking", route3dMode = "object"
    ),
    MasterEffectDefinition(
      id = "m3d_orbit", displayName = "3D Camera Orbit", category = MasterEffectCategory.MOTION_3D,
      processor = EffectProcessorKind.GPU_SHADER_POST_PROCESS, effectType = EffectType.M3D_ORBIT,
      worksOnVideo = true, worksOnImage = true,
      description = "Virtual camera orbiting around the frame with a real perspective projection (foreshortening + depth divide, not a plain zoom) — adjustable orbit angle, speed and camera distance.",
      params = listOf(
        EffectParamSpec("angle", "Orbit Angle", 0.5f),
        EffectParamSpec("speed", "Orbit Speed", 0.5f),
        EffectParamSpec("distance", "Camera Distance", 0.5f),
        EffectParamSpec("tilt", "Vertical Tilt", 0.15f)
      ),
      defaultIntensity = 0.85f
    ),
    MasterEffectDefinition(
      id = "m3d_parallax", displayName = "3D Parallax Depth", category = MasterEffectCategory.MOTION_3D,
      processor = EffectProcessorKind.GPU_DEPTH_STAGE, effectType = EffectType.M3D_PARALLAX,
      worksOnVideo = true, worksOnImage = true,
      description = "Splits the frame into foreground/background depth layers with the on-device subject mask and drives genuine 2.5D parallax between them — adjustable depth strength, edge refinement and camera drift.",
      params = listOf(
        EffectParamSpec("depth", "Depth Strength", 0.5f),
        EffectParamSpec("softness", "Edge Refinement", 0.35f),
        EffectParamSpec("drift", "Camera Drift", 0.5f)
      ),
      defaultIntensity = 0.85f
    )
  )

  // ---------------------------------------------------------------------------------------------
  // PHOTO EFFECTS — verified on image clips (GPU stylize shaders + canvas procedural overlays).
  // The compositor is texture-agnostic downstream of the texture source, and every entry below is
  // in the post-process gate or the procedural overlay set.
  // ---------------------------------------------------------------------------------------------
  val photoEffects: List<MasterEffectDefinition> = listOf(
    gpuImage("photo_polaroid", "Polaroid 1984", EffectType.POLAROID_VINTAGE, "Instant-film border fade and colour shift."),
    gpuImage("photo_sepia", "Sepia 1920", EffectType.SEPIA_VINTAGE, "Classic sepia monochrome."),
    gpuImage("photo_oil_paint", "Van Gogh Oil Paint", EffectType.OIL_PAINTING, "Brushed oil-paint stylisation."),
    gpuImage("photo_halftone", "Newspaper Halftone", EffectType.HALFTONE_DOT, "Printed-newspaper halftone dots."),
    gpuImage("photo_comic", "Marvel Comic Sketch", EffectType.COMIC_SKETCH, "Inked comic-book outlines and flats."),
    gpuImage("photo_thermal", "Predator Thermal", EffectType.THERMAL_CAMERA, "False-colour thermal-imaging look."),
    gpuImage("photo_blueprint", "Architectural Blueprint", EffectType.BLUEPRINT_CAD, "Blueprint linework on cyan ground."),
    gpuImage("photo_pop_art", "Andy Warhol Pop Art", EffectType.POP_ART_POSTER, "High-contrast pop-art posterisation."),
    canvasImage("photo_watercolor", "Watercolor Splash", EffectType.WATERCOLOR, "Soft watercolor washes and paper bleed."),
    canvasImage("photo_charcoal", "Charcoal Portrait", EffectType.CHARCOAL_DRAW, "Hand-drawn charcoal shading."),
    canvasImage("photo_pastel", "Soft Pastel Dream", EffectType.PASTEL_DREAM, "Gentle pastel chalk palette."),
    canvasImage("photo_color_pop", "Selective Color Pop", EffectType.COLOR_POP_SPLASH, "Selective colour splash against muted tones."),
    canvasImage("photo_y2k", "Y2K Chrome 2000s", EffectType.Y2K_CHROME, "Chrome gradients and 2000s sheen."),
    canvasImage("photo_digicam", "Digicam 2004", EffectType.DIGICAM_2004, "Early-digital-camera colour and grain."),
    canvasImage("photo_old_paper", "Worn Vintage Paper", EffectType.OLD_PAPER_TEXTURE, "Aged-paper texture with foxing."),
    canvasImage("photo_stamp", "Vintage Rubber Stamp", EffectType.STAMP_ART, "Inked rubber-stamp impression."),
    canvasImage("photo_manga", "Shonen Manga Ink", EffectType.MANGA_LINE, "Black-and-white manga ink style."),
    canvasImage("photo_double_exposure", "Double Exposure Silhouette", EffectType.DOUBLE_EXPOSURE, "Silhouetted double-exposure blend.")
  )

  // ---------------------------------------------------------------------------------------------
  // BODY EFFECTS — the ACTIVE preset set. Every preset executes a REAL tracked/segmented
  // processor: BodyMaskFxStage over the on-device person mask, or BodyPoseCanvasStage from
  // ACTUAL BlazePose landmarks/history. Never fixed screen coordinates, never fake overlays.
  //
  // The previous catalog (5 reshape presets, the Motion-Tracking route card, 6 mask modes and
  // 4 pose overlays) was REMOVED from the active catalog. Its EffectType constants survive in
  // [EffectType] purely as persistence codes (old projects keep decoding) and its rendering
  // branches stay in the stages as shared code, but nothing registers them any more — see
  // [legacyBodyEffectTypes] for the stale-segment cleanup that runs when a new preset commits.
  // ---------------------------------------------------------------------------------------------
  val bodyEffects: List<MasterEffectDefinition> = listOf(
    // ---- Segmentation-mask FX (BodyMaskFxStage over the real on-device person mask) --------
    mask(
      "body_glowing_double", "Glowing Double", EffectType.BODY_GLOWING_DOUBLE,
      BodyMaskMode.GHOST_DOUBLE, 0xFF7DD3FC, 0.85f,
      "A luminous ghost double of the detected person, offset from the real segmentation silhouette."
    ),
    mask(
      "body_hand_drawn", "Hand Drawn", EffectType.BODY_HAND_DRAWN,
      BodyMaskMode.HAND_DRAWN, 0xFFFEF3C7, 0.9f,
      "An animated hand-drawn ink outline tracing the detected person's real mask edge."
    ),
    mask(
      "body_electric_border", "Electric Border", EffectType.BODY_ELECTRIC_BORDER,
      BodyMaskMode.ELECTRIC_BORDER, 0xFF38BDF8, 0.9f,
      "Animated electric arcs running along the detected person's outline."
    ),
    mask(
      "body_electric_burn", "Electric Burn", EffectType.BODY_ELECTRIC_BURN,
      BodyMaskMode.ELECTRIC_BURN, 0xFFFB923C, 0.9f,
      "An electric-burning ember edge eating into the detected person from the mask boundary."
    ),
    mask(
      "body_flash_glassing", "Flash Glassing", EffectType.BODY_FLASH_GLASSING,
      BodyMaskMode.FLASH_GLASSING, 0xFFE0F2FE, 0.9f,
      "A glass-like flash with shatter streaks laid over the detected person."
    ),

    // ---- Pose-canvas overlays (BodyPoseCanvasStage from real BlazePose landmarks/history) ----
    pose(
      "body_flame_eyes", "Flame Eyes", EffectType.BODY_FLAME_EYES,
      BodyPoseOverlayKind.FLAME_EYES, 0xFFF97316, 0.9f,
      "Animated flames burning from the detected eye landmarks."
    ),
    pose(
      "body_butterfly_dreams", "Butterfly Dreams", EffectType.BODY_BUTTERFLY_DREAMS,
      BodyPoseOverlayKind.BUTTERFLY_DREAMS, 0xFFC084FC, 0.9f,
      "Butterflies orbiting the tracked body, wings flapping on the frame clock."
    ),
    pose(
      "body_streamer_stroke", "Streamer Stroke", EffectType.BODY_STREAMER_STROKE,
      BodyPoseOverlayKind.STREAMER_STROKE, 0xFF34D399, 0.9f,
      "Ribbon streamer strokes following the tracked body movement."
    ),
    pose(
      "body_struck", "Struck", EffectType.BODY_STRUCK,
      BodyPoseOverlayKind.STRUCK, 0xFFFDE047, 0.9f,
      "An impact burst with speed lines pulsing at the tracked subject."
    ),
    pose(
      "body_lightning_eyes", "Lightning Eyes", EffectType.BODY_LIGHTNING_EYES,
      BodyPoseOverlayKind.LIGHTNING_EYES, 0xFF60A5FA, 0.9f,
      "Jagged lightning flickering around the detected eye landmarks."
    )
  )

  /**
   * EffectTypes of the REMOVED legacy Body Effects presets. They are no longer registered, but
   * old saved projects may still carry EffectClips with them; committing any new Body preset
   * (or removing the category) sweeps these stale segments off the clip so deleted presets can
   * never reappear on the timeline. Shared rendering code and unrelated categories are untouched.
   */
  val legacyBodyEffectTypes: List<EffectType> = listOf(
    EffectType.BODY_OUTLINE,
    EffectType.BODY_GLOW,
    EffectType.BODY_SKELETON,
    EffectType.BODY_NEON_SKELETON,
    EffectType.BODY_SILHOUETTE,
    EffectType.BODY_PIXELATE,
    EffectType.BODY_BLUR,
    EffectType.BODY_SPOTLIGHT,
    EffectType.BODY_POSE_TRAIL,
    EffectType.BODY_PARTICLE_TRAIL,
  )

  // ---------------------------------------------------------------------------------------------
  // AI EFFECTS — only genuinely available, verified implementations. The on-device subject
  // matting runs with no backend configured; anything cloud-based is NOT registered and the
  // panel shows an honest setup state instead.
  // ---------------------------------------------------------------------------------------------
  val aiEffects: List<MasterEffectDefinition> = listOf(
    MasterEffectDefinition(
      id = "ai_bg_remove",
      displayName = "AI Background Removal",
      category = MasterEffectCategory.AI,
      processor = EffectProcessorKind.ML_SUBJECT_CUTOUT,
      worksOnVideo = true,
      worksOnImage = true,
      description = "On-device subject segmentation (ML Kit). Removes the background behind the detected person; runs on video and photo clips with no API key."
    )
  )

  // ---------------------------------------------------------------------------------------------

  fun forCategory(category: MasterEffectCategory): List<MasterEffectDefinition> = when (category) {
    MasterEffectCategory.VIDEO -> videoEffects
    MasterEffectCategory.COLOR_FILM -> filmEffects
    MasterEffectCategory.MOTION_3D -> motion3dEffects
    MasterEffectCategory.BODY -> bodyEffects
    MasterEffectCategory.PHOTO -> photoEffects
    MasterEffectCategory.AI -> aiEffects
  }

  fun findById(id: String): MasterEffectDefinition? =
    forCategory(MasterEffectCategory.VIDEO).find { it.id == id }
      ?: forCategory(MasterEffectCategory.COLOR_FILM).find { it.id == id }
      ?: forCategory(MasterEffectCategory.MOTION_3D).find { it.id == id }
      ?: forCategory(MasterEffectCategory.BODY).find { it.id == id }
      ?: forCategory(MasterEffectCategory.PHOTO).find { it.id == id }
      ?: forCategory(MasterEffectCategory.AI).find { it.id == id }

  /** The mask shader mode a Body EffectType executes, or null when it is not a mask FX. */
  fun maskModeForType(type: EffectType): BodyMaskMode? =
    bodyEffects.firstOrNull { it.effectType == type }?.maskMode

  /** The pose-canvas drawing a Body EffectType executes, or null when it is not a pose overlay. */
  fun poseOverlayForType(type: EffectType): BodyPoseOverlayKind? =
    bodyEffects.firstOrNull { it.effectType == type }?.poseOverlay

  /** True when [type] is one of the clip-based (EffectType-carrying) Body Effects. */
  fun isClipBodyEffectType(type: EffectType): Boolean =
    bodyEffects.any { it.effectType == type }

  /** The registry category [type] belongs to, or null when it is outside the active catalogue. */
  fun categoryForType(type: EffectType): MasterEffectCategory? = when {
    videoEffects.any { it.effectType == type } -> MasterEffectCategory.VIDEO
    filmEffects.any { it.effectType == type } -> MasterEffectCategory.COLOR_FILM
    motion3dEffects.any { it.effectType == type } -> MasterEffectCategory.MOTION_3D
    photoEffects.any { it.effectType == type } -> MasterEffectCategory.PHOTO
    bodyEffects.any { it.effectType == type } -> MasterEffectCategory.BODY
    aiEffects.any { it.effectType == type } -> MasterEffectCategory.AI
    else -> null
  }

  /** Searches the ACTIVE category's registered effects by real display name or stable id. */
  fun search(category: MasterEffectCategory, query: String): List<MasterEffectDefinition> {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return forCategory(category)
    return forCategory(category).filter {
      it.displayName.lowercase().contains(q) || it.id.contains(q)
    }
  }

  private fun gpu(id: String, name: String, type: EffectType, description: String) =
    MasterEffectDefinition(
      id = id, displayName = name, category = MasterEffectCategory.VIDEO,
      processor = EffectProcessorKind.GPU_SHADER_POST_PROCESS, effectType = type,
      worksOnVideo = true, worksOnImage = true, description = description
    )

  /** A Color & Film look: GPU post-process shader + its own parameter set (EffectParamSpec list). */
  private fun film(
    id: String,
    name: String,
    type: EffectType,
    description: String,
    params: List<EffectParamSpec>
  ) = MasterEffectDefinition(
    id = id, displayName = name, category = MasterEffectCategory.COLOR_FILM,
    processor = EffectProcessorKind.GPU_SHADER_POST_PROCESS, effectType = type,
    worksOnVideo = true, worksOnImage = true, description = description,
    params = params,
    defaultIntensity = 0.85f
  )

  private fun gpuImage(id: String, name: String, type: EffectType, description: String) =
    MasterEffectDefinition(
      id = id, displayName = name, category = MasterEffectCategory.PHOTO,
      processor = EffectProcessorKind.GPU_SHADER_POST_PROCESS, effectType = type,
      worksOnVideo = true, worksOnImage = true, description = description
    )

  private fun canvasImage(id: String, name: String, type: EffectType, description: String) =
    MasterEffectDefinition(
      id = id, displayName = name, category = MasterEffectCategory.PHOTO,
      processor = EffectProcessorKind.CANVAS_PROCEDURAL_OVERLAY, effectType = type,
      worksOnVideo = true, worksOnImage = true, description = description
    )

  private fun mask(
    id: String,
    name: String,
    type: EffectType,
    mode: BodyMaskMode,
    color: Long,
    intensity: Float,
    description: String
  ) = MasterEffectDefinition(
    id = id, displayName = name, category = MasterEffectCategory.BODY,
    processor = EffectProcessorKind.BODY_SEGMENTATION_FX, effectType = type,
    worksOnVideo = true, worksOnImage = false,
    maskMode = mode,
    defaultColorArgb = color,
    supportsColor = mode == BodyMaskMode.SILHOUETTE || mode == BodyMaskMode.NEON_OUTLINE ||
      mode == BodyMaskMode.GLOW || mode == BodyMaskMode.GHOST_DOUBLE ||
      mode == BodyMaskMode.HAND_DRAWN || mode == BodyMaskMode.ELECTRIC_BORDER,
    defaultIntensity = intensity,
    description = "$description Rendered by BodyMaskFxStage over the on-device person segmentation mask."
  )

  private fun pose(
    id: String,
    name: String,
    type: EffectType,
    kind: BodyPoseOverlayKind,
    color: Long,
    intensity: Float,
    description: String
  ) = MasterEffectDefinition(
    id = id, displayName = name, category = MasterEffectCategory.BODY,
    processor = EffectProcessorKind.POSE_CANVAS_OVERLAY, effectType = type,
    worksOnVideo = true, worksOnImage = false,
    poseOverlay = kind,
    defaultColorArgb = color,
    defaultIntensity = intensity,
    description = "$description Rendered by BodyPoseCanvasStage from the real BlazePose tracking."
  )
}

/** The categories exposed by the Effects feature, in navigation order. */
enum class MasterEffectCategory(val title: String) {
  VIDEO("Video Effects"),
  COLOR_FILM("Color & Film"),
  MOTION_3D("3D & Motion"),
  BODY("Body Effects"),
  PHOTO("Photo Effects"),
  AI("AI Effects")
}

/** Which real processor executes the effect. Documented per definition — never a generic handler. */
enum class EffectProcessorKind(val label: String) {
  GPU_SHADER_POST_PROCESS("GPU shader post-process (shared preview/export compositor stage)"),
  CANVAS_PROCEDURAL_OVERLAY("Canvas procedural overlay (shared preview/export compositor stage)"),
  POSE_MESH_WARP("ML Kit BlazePose mesh warp (BodyWarpStage)"),
  BODY_SEGMENTATION_FX("On-device person-mask FX (BodyMaskFxStage over the ML Kit subject mask)"),
  POSE_CANVAS_OVERLAY("BlazePose landmark overlay (BodyPoseCanvasStage from real tracking)"),
  ML_SUBJECT_CUTOUT("ML Kit on-device subject segmentation (SubjectCutoutStage)"),
  TRACKING_PIPELINE_ROUTE("Routes to the Motion Tracking pipeline (no rendering here)"),
  GPU_DEPTH_STAGE("GPU depth stage (ParallaxDepthStage composites fg/bg depth layers over the on-device subject mask)")
}

/**
 * One registered, verified effect.
 *
 * @param id            Stable registry id — the identity used by search, persistence keys and tests.
 * @param effectType    The legacy EffectType that carries the persisted timeline clip, or null for
 *                      non-clip effects (body presets persist as BodyReshapeParams, AI matting as
 *                      the clip's background-removal flags).
 * @param bodyPreset    For POSE_MESH_WARP entries: the codec params scaled by user intensity.
 * @param isRouteOnly   True for cards that route to another (already real) feature instead of
 *                      committing an effect themselves.
 */
data class MasterEffectDefinition(
  val id: String,
  val displayName: String,
  val category: MasterEffectCategory,
  val processor: EffectProcessorKind,
  val effectType: EffectType? = null,
  val worksOnVideo: Boolean,
  val worksOnImage: Boolean,
  val description: String,
  val bodyPreset: BodyReshapeParams? = null,
  val isRouteOnly: Boolean = false,
  val routeLabel: String? = null,
  /** For BODY_SEGMENTATION_FX entries: the mask shader mode BodyMaskFxStage executes. */
  val maskMode: BodyMaskMode? = null,
  /** For POSE_CANVAS_OVERLAY entries: the landmark drawing BodyPoseCanvasStage executes. */
  val poseOverlay: BodyPoseOverlayKind? = null,
  /** Default ARGB tint for colour-capable effects (silhouette / outline / glow / neon). */
  val defaultColorArgb: Long = 0xFFFFFFFF,
  /** True when the Effects panel shows colour swatches for this effect. */
  val supportsColor: Boolean = false,
  /** Default strength (0..1) a newly committed effect starts at when the definition tunes one. */
  val defaultIntensity: Float? = null,
  /**
   * Per-preset adjustment parameters (Color & Film: color depth / highlights / shadows / grain …).
   * Rendered as sliders in the Effects panel; committed values persist on EffectClip.paramsJson
   * through [EffectParamsCodec] and reach the GPU shader as uEffectParams.
   */
  val params: List<EffectParamSpec> = emptyList(),
  /**
   * For TRACKING_PIPELINE_ROUTE entries: which 3D tracking mode the Motion Tracking panel should
   * preselect when the card routes there ("camera" = full-frame camera path, "planar" = homography
   * corner tracking, "object" = object lock + attach). null = plain tracking panel entry.
   */
  val route3dMode: String? = null
)
