package com.example.engine.composition.gpu

import android.content.Context
import android.graphics.*
import android.opengl.GLES11Ext
import com.example.engine.ai.cutout.ClipCutoutEngine
import com.example.engine.ai.cutout.ClipCutoutMasks
import com.example.engine.ai.cutout.ClipCutoutRecord
import com.example.engine.ai.cutout.ClipCutoutRunner
import com.example.engine.ai.cutout.BgRemoveParams
import android.opengl.GLES20
import com.ahstudio.face.deformation.FaceWarpMapper
import android.opengl.Matrix
import android.util.Log
import com.example.domain.model.*
import com.example.engine.KeyframeInterpolator
import com.example.engine.ai.cutout.BgRemoveResolver
import com.example.engine.ai.cutout.SubjectCutoutRegistry
import com.example.engine.ai.cutout.SubjectMaskWorker
import com.example.engine.ai.cutout.CutoutStatus
import com.example.engine.crop.CropRenderTransformResolver
import com.example.engine.crop.resolvedCropForPresentation
import com.example.engine.crop.resolvedCropOf
import com.example.engine.composition.ChromaKeyResolver
import com.example.engine.composition.CompositionLookResolver
import com.example.engine.composition.ComposedFrame
import com.example.engine.composition.ProjectBackground
import com.example.engine.composition.TransitionPreviewMotion
import com.example.engine.composition.ComposedOverlay
import com.example.engine.composition.ComposedSticker
import com.example.engine.composition.ComposedText
import com.example.engine.composition.StickerDisplayMetrics
import com.example.engine.composition.StickerLayerRenderer
import com.example.engine.composition.VideoEffectRenderer
import com.example.engine.effects.ColorLookModel
import com.example.engine.effects.BodyWarpRegistry
import com.example.engine.retouch.RetouchEngineHost
import com.example.engine.effects.master.BodyEffectsDraftRegistry
import com.example.engine.effects.master.MasterEffectRegistry
import com.example.engine.text.Text3DGlRenderer
import com.example.engine.text.TextLayerRenderer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.max

/**
 * Production-Grade GPU Composition Renderer powered by Native C++ OpenGL ES 3.0 Engine.
 * Supports 1, 3, 10, 20, and 25+ simultaneous layers (Base Video, PIP Videos, Image Stickers,
 * Text Layers, Visual Effects) with 60 FPS performance, deterministic Z-ordering,
 * texture recycling, and premultiplied alpha blending.
 */
class GpuCompositionRenderer(private val context: Context) {
  private var nativeHandle: Long = 0L

  companion object {
    private const val TAG = "GpuCompositionRenderer"
    /** Shutter window (ms) over which a clip's on-screen motion is measured for Motion Blur. */
    private const val MOTION_BLUR_SHUTTER_MS = 33L
    /** Upper bound of the blur streak, as a fraction of the clip's texture. */
    private const val MOTION_BLUR_MAX = 0.12f

    /** UV rect of a picture that covers the whole frame (the common case for a still image). */

    /**
     * The clip's SOURCE aspect (width / height, swapped for a 90/270 container rotation).
     *
     * The preview and the export must agree on it: it decides the analysis grid of a still image's
     * persistent matte, so a mismatch would make the two paths disagree about the same clip's
     * validity signature (and reprocess it once each). This is the ONE definition both use.
     */
    fun clipSourceAspectOf(clip: VideoClip): Float {
      val w = if (clip.width > 0) clip.width else 1
      val h = if (clip.height > 0) clip.height else 1
      val transposed = ((clip.naturalRotation % 360) + 360) % 360 % 180 != 0
      val aw = if (transposed) h else w
      val ah = if (transposed) w else h
      if (aw <= 0 || ah <= 0) return 1f
      return aw.toFloat() / ah.toFloat()
    }

    fun isProceduralOverlayEffect(type: EffectType): Boolean {
      return when (type) {
        EffectType.FIRE_SPARK,
        EffectType.LASER_GRID, EffectType.BACKGROUND_NEON_GRID,
        EffectType.MANGA_LINE, EffectType.AI_MANGA_UNIVERSE,
        EffectType.BODY_AURA, EffectType.FIRE_AURA,
        EffectType.NEON_OUTLINE, EffectType.GLOW_EYES,
        EffectType.ANGEL_WINGS, EffectType.CYBER_WINGS,
        EffectType.LIGHTNING_BODY, EffectType.AI_SPEED_FORCE,
        EffectType.HEART_TRAIL, EffectType.FLORAL_CROWN,
        EffectType.CYBER_FACE, EffectType.CYBER_VISOR,
        EffectType.NEON_SPARKLE_CHEEKS, EffectType.DRAGON_FLAME,
        EffectType.MUSCLE_GLOW, EffectType.GHOST_CLONE,
        EffectType.FUNNY_BIG_EYES, EffectType.DARK_SHADOW_AURA,
        EffectType.DOUBLE_EXPOSURE,
        EffectType.CELEBRATE_CONFETTI, EffectType.CELEBRATE_FIREWORKS,
        EffectType.STAMP_ART,
        EffectType.SCREEN_SWAP_HOLO, EffectType.FACE_SWAP_AI,
        EffectType.AI_CYBERPUNK_CITY, EffectType.AI_BG_SWAP,
        EffectType.AI_PARTICLE_DISPERSE, EffectType.AI_NEON_TRAIL,
        EffectType.AI_SCI_FI_PORTAL, EffectType.AI_FREEZE_TIME,
        EffectType.AI_LIQUID_GOLD, EffectType.AI_GOLDEN_GOD,
        EffectType.AI_EXPANSION,
        EffectType.AI_FANTASY_KINGDOM,
        EffectType.AI_STYLE_MORPH, EffectType.AI_ANIME_WORLD,
        EffectType.ANIME_SILHOUETTE, EffectType.SKELETON_XRAY,
        EffectType.FACE_BEAUTY, EffectType.SLIM_SHAPE,
        EffectType.WATERCOLOR, EffectType.CHARCOAL_DRAW,
        EffectType.PASTEL_DREAM, EffectType.COLOR_POP_SPLASH,
        EffectType.Y2K_CHROME, EffectType.DIGICAM_2004,
        EffectType.OLD_PAPER_TEXTURE -> true
        else -> type.name.startsWith("VFX_BODY_") || type.name.startsWith("VFX_AI_") || type.name.startsWith("VFX_STICKER_")
      }
    }

    /**
     * The GPU shader constant for [effectType], or -1 when no shader is implemented for it.
     * Extracted verbatim from applyEffect so tests can prove that every registered Master
     * Effect maps to a real shader: the -1 path would draw an identity pass-through, which is
     * exactly the historic 'effect selected but nothing changes' failure mode.
     */
    fun shaderConstantFor(effectType: EffectType): Int = when (effectType) {
      // Soft Focus has its OWN diffusion branch — mapping it onto the blur shader made the
      // Blur and Soft Focus cards render pixel-identical thumbnails on device.
      EffectType.SOFT_FOCUS -> GpuShaders.EFFECT_SOFT_FOCUS

      // Unsharp-mask sharpen (its own branch — welding it onto the blur shader made the
      // Sharpen preset BLUR the frame: higher slider = stronger blur).
      EffectType.SHARPEN -> GpuShaders.EFFECT_SHARPEN

      // Blur (uniform resampling)
      EffectType.BLUR,
      EffectType.VFX_BLUR_1, EffectType.VFX_BLUR_3, EffectType.VFX_BLUR_8,
      EffectType.VFX_BLUR_9, EffectType.VFX_BLUR_10, EffectType.VFX_BLUR_11,
      EffectType.VFX_BLUR_12, EffectType.VFX_BLUR_13, EffectType.VFX_BLUR_15 -> GpuShaders.EFFECT_BLUR

      // Motion Blur
      EffectType.MOTION_BLUR, EffectType.VFX_VIRAL_1, EffectType.VFX_VIRAL_14,
      EffectType.VFX_BLUR_2, EffectType.VFX_BLUR_4, EffectType.VFX_BLUR_5,
      EffectType.VFX_BLUR_6, EffectType.VFX_BLUR_7, EffectType.VFX_BLUR_14 -> GpuShaders.EFFECT_MOTION_BLUR

      // Glow, Halo
      EffectType.GLOW, EffectType.HALO_GLOW,
      EffectType.VFX_LIGHT_4, EffectType.VFX_LIGHT_7, EffectType.VFX_LIGHT_14,
      EffectType.VFX_LIGHT_18, EffectType.VFX_LIGHT_19, EffectType.VFX_VIRAL_21,
      EffectType.VFX_VIRAL_22 -> GpuShaders.EFFECT_GLOW

      // Shake & Camera Shake
      EffectType.SHAKE, EffectType.CAMERA_MOVEMENT, EffectType.PARTY_CONFUSED,
      EffectType.VFX_VIRAL_6, EffectType.VFX_VIRAL_15, EffectType.VFX_GLITCH_14,
      EffectType.VFX_GLITCH_16, EffectType.VFX_GLITCH_19 -> GpuShaders.EFFECT_SHAKE

      // Zoom & Pulse
      EffectType.ZOOM, EffectType.SKATER_ZOOM, EffectType.VERTIGO_DOLLY, EffectType.WARP_SPEED,
      EffectType.VFX_VIRAL_12, EffectType.VFX_VIRAL_16, EffectType.VFX_VIRAL_17,
      EffectType.VFX_VIRAL_35, EffectType.VFX_3D_9 -> GpuShaders.EFFECT_ZOOM

      // Spin
      EffectType.SPIN, EffectType.VFX_VIRAL_20, EffectType.VFX_3D_8, EffectType.VFX_3D_15 -> GpuShaders.EFFECT_SPIN

      // Flash & Strobe - Strobe has its OWN shader constant: welding it to the flash branch made
      // "White Flash" and "RGB Strobe" pixel-identical in previews, exports and thumbnails.
      EffectType.FLASH, EffectType.VFX_VIRAL_11, EffectType.VFX_VIRAL_36,
      EffectType.VFX_LIGHT_16, EffectType.VFX_VIRAL_23 -> GpuShaders.EFFECT_FLASH
      EffectType.STROBE -> GpuShaders.EFFECT_STROBE

      // Glitch, CRT, VHS
      EffectType.GLITCH, EffectType.AI_GLITCH_REALITY,
      EffectType.VFX_GLITCH_1, EffectType.VFX_GLITCH_2, EffectType.VFX_GLITCH_3,
      EffectType.VFX_GLITCH_6, EffectType.VFX_GLITCH_7, EffectType.VFX_GLITCH_8,
      EffectType.VFX_GLITCH_9, EffectType.VFX_GLITCH_10, EffectType.VFX_GLITCH_11,
      EffectType.VFX_GLITCH_13, EffectType.VFX_GLITCH_17, EffectType.VFX_GLITCH_18,
      EffectType.VFX_GLITCH_20, EffectType.VFX_RETRO_10,
      EffectType.VFX_VIRAL_4, EffectType.VFX_VIRAL_30, EffectType.VFX_VIRAL_31 -> GpuShaders.EFFECT_GLITCH

      EffectType.CRT_TV, EffectType.VFX_RETRO_1 -> GpuShaders.EFFECT_CRT
      EffectType.VHS_VINTAGE -> GpuShaders.EFFECT_VHS

      // RGB Split
      EffectType.RGB_SPLIT, EffectType.VFX_VIRAL_5, EffectType.VFX_VIRAL_29,
      EffectType.VFX_GLITCH_12 -> GpuShaders.EFFECT_RGB_SPLIT

      // Distortion family. Barrel Distortion keeps EFFECT_DISTORTION; WAVE and FISHEYE get
      // their OWN branches — welding all three to one shader made the presets render
      // pixel-identical previews/exports/thumbnails (device-proven), and the gallery's
      // distinctness test correctly rejects that.
      EffectType.DISTORTION, EffectType.FUNNY_ALIEN_WARP, EffectType.VFX_GLITCH_4,
      EffectType.VFX_GLITCH_5, EffectType.VFX_GLITCH_15, EffectType.VFX_VIRAL_8,
      EffectType.VFX_VIRAL_9, EffectType.VFX_3D_2 -> GpuShaders.EFFECT_DISTORTION
      EffectType.WAVE -> GpuShaders.EFFECT_WAVE
      EffectType.FISHEYE -> GpuShaders.EFFECT_FISHEYE

      EffectType.RIPPLE -> GpuShaders.EFFECT_RIPPLE

      // Lens Flare & Solar Flare
      EffectType.LENS_FLARE, EffectType.VFX_LIGHT_2 -> GpuShaders.EFFECT_LENS_FLARE
      EffectType.SOLAR_FLARE -> GpuShaders.EFFECT_SOLAR_FLARE

      // Light Leak, Bokeh, Prism
      EffectType.LIGHT_LEAK,
      EffectType.VFX_LIGHT_1, EffectType.VFX_LIGHT_3, EffectType.VFX_LIGHT_5,
      EffectType.VFX_LIGHT_10, EffectType.VFX_LIGHT_17, EffectType.VFX_RETRO_7,
      EffectType.VFX_VIRAL_24 -> GpuShaders.EFFECT_LIGHT_LEAK

      // Golden Hour Glow (its own branch — it rendered pixel-identical to Vintage Light Leak
      // while both welded onto EFFECT_LIGHT_LEAK).
      EffectType.GOLDEN_HOUR -> GpuShaders.EFFECT_GOLDEN_HOUR

      EffectType.BOKEH -> GpuShaders.EFFECT_BOKEH
      EffectType.PARTY_PRISM -> GpuShaders.EFFECT_PRISM
      EffectType.VIGNETTE -> GpuShaders.EFFECT_VIGNETTE
      EffectType.NOISE -> GpuShaders.EFFECT_NOISE
      EffectType.THERMAL_CAMERA -> GpuShaders.EFFECT_THERMAL
      EffectType.BLUEPRINT_CAD -> GpuShaders.EFFECT_BLUEPRINT
      EffectType.ACID_TRIP -> GpuShaders.EFFECT_ACID_TRIP
      EffectType.POP_ART_POSTER -> GpuShaders.EFFECT_POP_ART
      EffectType.SEPIA_VINTAGE -> GpuShaders.EFFECT_SEPIA
      EffectType.POLAROID_VINTAGE -> GpuShaders.EFFECT_POLAROID
      EffectType.OIL_PAINTING -> GpuShaders.EFFECT_OIL_PAINTING
      EffectType.HALFTONE_DOT -> GpuShaders.EFFECT_HALFTONE
      EffectType.COMIC_SKETCH -> GpuShaders.EFFECT_COMIC
      EffectType.MIRROR -> GpuShaders.EFFECT_MIRROR
      EffectType.RIPPLE -> GpuShaders.EFFECT_RIPPLE
      // Tracked mosaic was silently invisible in the GPU preview AND the export: it was in
      // neither the post-process set nor the shader mapping (uEffectType = -1 identity).
      EffectType.MOSAIC -> GpuShaders.EFFECT_PIXELATE

      else -> -1
    }

    fun isPostProcessShaderEffect(type: EffectType): Boolean =
      // Single source of truth in VideoEffectRenderer: the same set also EXCLUDES those types
      // from the legacy ColorMatrix / MVP motion on this GPU path, so every effect is applied
      // exactly once (by its shader) instead of twice (matrix/MVP + shader).
      VideoEffectRenderer.hasGpuPostProcessShader(type)

    private const val FLOAT_SIZE_BYTES = 4
    private const val TRIANGLE_VERTICES_DATA_STRIDE_BYTES = 4 * FLOAT_SIZE_BYTES
    private const val POSITION_DATA_OFFSET = 0
    private const val TEXTURE_DATA_OFFSET = 2
    private const val STAB_MESH_COLS = 12
    private const val STAB_MESH_ROWS = 32
    private const val STAB_MESH_VERTEX_COUNT = STAB_MESH_COLS * STAB_MESH_ROWS * 6
    private const val MAX_UNTOUCHED_CACHE_FRAMES = 60
    /** Decode cap for chroma/background image bitmaps (matches PreviewCompositor.MAX_IMAGE_EDGE). */
    private const val MAX_IMAGE_EDGE = 1920
    /** Per-overlay full-viewport RGBA FBOs kept alive between frames (one per overlay clip id). */
    private const val MAX_OVERLAY_FBO_POOL = 24
    /** Above the base clip (z 0), below PIP overlays (z 100+). */
    private const val AR_OVERLAY_Z = 50
    private const val AR_OVERLAY_LAYER_ID = 0x41524F56L
  }

  // Full-screen quad geometry: (x, y, u, v)
  private val quadVertices = floatArrayOf(
    -1.0f, -1.0f,  0.0f, 0.0f,
     1.0f, -1.0f,  1.0f, 0.0f,
    -1.0f,  1.0f,  0.0f, 1.0f,
     1.0f,  1.0f,  1.0f, 1.0f
  )

  private val vertexBuffer: FloatBuffer = ByteBuffer
    .allocateDirect(quadVertices.size * FLOAT_SIZE_BYTES)
    .order(ByteOrder.nativeOrder())
    .asFloatBuffer()
    .apply {
      put(quadVertices)
      position(0)
    }

  /**
   * The full-screen quad cut into a grid (x, y, u, v per vertex, plain triangles) so a per-vertex curved warp
   * bends the picture smoothly instead of only moving four corners.
   */
  private val stabMeshBuffer: FloatBuffer = run {
    val cols = STAB_MESH_COLS
    val rows = STAB_MESH_ROWS
    val data = FloatArray(STAB_MESH_VERTEX_COUNT * 4)
    var o = 0
    fun put(ix: Int, iy: Int) {
      val x = -1f + 2f * ix / cols
      val y = -1f + 2f * iy / rows
      data[o++] = x; data[o++] = y; data[o++] = (x + 1f) * 0.5f; data[o++] = (y + 1f) * 0.5f
    }
    for (iy in 0 until rows) for (ix in 0 until cols) {
      put(ix, iy); put(ix + 1, iy); put(ix, iy + 1)
      put(ix + 1, iy); put(ix + 1, iy + 1); put(ix, iy + 1)
    }
    ByteBuffer.allocateDirect(data.size * FLOAT_SIZE_BYTES).order(ByteOrder.nativeOrder()).asFloatBuffer()
      .apply { put(data); position(0) }
  }

  // OpenGL Programs for OES conversion & post-process effects
  private var program2D = 0
  private var programOes = 0
  /** Main-video programs with the rolling-shutter row warp (see GpuShaders.STAB_VERTEX_SHADER); 0 = unavailable. */
  private var programStab2D = 0
  private var programStabOes = 0
  private var programTransition = 0
  private var programEffect = 0
  private var programBlit = 0

  // Framebuffers for OES conversion & multi-pass effect rendering
  private val fboMain2D = GlFramebuffer()
  private val colorGradeStage = ColorGradeStage()
  private val faceWarpStage = FaceWarpStage()
  private val bodyWarpStage = BodyWarpStage()
  private val faceBeautyStage = FaceBeautyStage()
  private val retouchStage = RetouchStage()
  private val overlayRetouchStage = RetouchStage()
  /** 1/s throttle for the SKIN_PREVIEW_RENDERED diagnostic (grep tag SkinRetouch). */
  @Volatile private var lastRetouchRenderLogAtMs = 0L
  /** Second instances so an overlay pass cannot release the main clip's textures mid-frame. */
  private val overlayFaceWarpStage = FaceWarpStage()
  private val overlayBodyWarpStage = BodyWarpStage()
  private val overlayFaceBeautyStage = FaceBeautyStage()
  private val arOverlayStage = ArOverlayStage()
  private val subjectCutoutStage = SubjectCutoutStage()
  /** Mask-based Body Effects (silhouette / outline / glow / pixelate / blur / spotlight). */
  private val bodyMaskFxStage = BodyMaskFxStage()
  private val overlayBodyMaskFxStage = BodyMaskFxStage()
  /** Sticker/shape mask outputs must stay alive until the whole layer list has been submitted. */
  private val rasterBodyMaskStages = mutableMapOf<String, BodyMaskFxStage>()
  /** Pose-based Body Effects (skeleton / neon skeleton / trails / particles). */
  private val bodyPoseCanvasStage = BodyPoseCanvasStage()
  private val fboTransitionA = GlFramebuffer()
  private val fboTransitionB = GlFramebuffer()
  private val shaderTransitions = ShaderTransitionCompositor()
  private val fboOverlayMap = mutableMapOf<String, GlFramebuffer>()
  /** Per-overlay FBO PAIR for the clip-targeted post-process effect ping-pong (applyLayerEffectStack). */
  private val fboOverlayFxMap = mutableMapOf<String, GlFramebuffer>()
  private val fboA = GlFramebuffer()
  private val fboB = GlFramebuffer()

  /**
   * Chroma-key background (image / video frame) for the layer currently being drawn. The keyed layers are
   * rendered to their own 2D textures, and the shader mixes this texture into everything the key removed,
   * so preview and export composite the replacement background exactly like they composite the key.
   */
  private var chromaBackgroundTextureId = 0
  /** Cache identity includes the foreground clip; a source switch must never reuse the previous frame. */
  private var chromaBackgroundCacheKey: String? = null
  private val chromaBackgroundFit = floatArrayOf(1f, 1f)
  /** Decoded chroma background images, keyed by URI; entries are dropped when the URI changes. */
  private val chromaBackgroundBitmaps = mutableMapOf<String, CachedTexture>()
  private val fboChromaBackground = GlFramebuffer()

  /**
   * Separate target for a background-removal clip's video background: the chroma key and the cutout
   * can both be active in one frame (on different layers), and sharing [fboChromaBackground] would
   * make whichever pass ran last win for BOTH layers.
   */
  private val fboCutoutBackground = GlFramebuffer()

  // Cached Text & Sticker textures with frame-access tracking
  internal data class CachedTexture(
    val texId: Int,
    val width: Int,
    val height: Int,
    val hash: Int,
    var lastFrameUsed: Long = 0L
  )

  private val textTextureCache = mutableMapOf<String, CachedTexture>()

  /** Real-mesh 3D text (created on first use, on the GL thread). */
  private var text3dGl: Text3DGlRenderer? = null

  /** The GPU mesh path draws the text itself, so it can't combine with per-character animators. */
  private fun usesMesh3D(clip: TextClip): Boolean =
    clip.is3D && clip.trueMesh3D && clip.depth3D > 0f && clip.textAnimators.none { it.enabled }
  private val shapeTextureCache = mutableMapOf<String, CachedTexture>()
  private val stickerTextureCache = mutableMapOf<String, CachedTexture>()
  private val imageTextureCache = mutableMapOf<String, CachedTexture>()
  private val proceduralEffectCache = mutableMapOf<String, CachedTexture>()
  private var proceduralBitmap: Bitmap? = null
  private var proceduralCanvas: Canvas? = null

  private var currentFrameCounter = 0L

  /**
   * The exact transform the main clip got this frame (single source of truth for everything that must stay
   * glued to the picture: AR overlay, face reshape). Null when the main picture came from the shader
   * transition path or there is no main clip.
   */
  private class MainGeometry(val placement: FaceWarpMapper.Placement, val opacity: Float)
  private var mainGeometry: MainGeometry? = null

  /** One visual layer's tracking time and the exact transform used to draw its source texture. */
  private data class BodyPoseTarget(
    val id: String,
    val sourceTimeUs: Long,
    val placement: FaceWarpMapper.Placement,
    val includeProjectWideEffects: Boolean = false,
  )

  /** Overlay placement and the two crop bounds: selected source window + crop-free target frame. */
  private data class OverlayDrawTransform(
    val matrix: FloatArray,
    val placement: FloatArray?,
    val cropClipFrameInverseMatrix: FloatArray?,
    val cropSourceInsets: FloatArray?
  )

  /**
   * Where the MAIN picture sits in the frame's UV space (`u0, v0, u1, v1`), recorded by the last
   * [processMainVideoTo2D] draw.
   *
   * A persistent (clip-level) still-image matte lives in the SOURCE picture's UV space, because that
   * is what makes it independent of the playhead. To composite it the pass needs to know which part
   * of the frame the picture occupies for THIS frame (fit, crop, keyframes, rotation, mirroring,
   * transition pose); this is the matrix the compositor actually drew with, reduced to that rect.
   */
  private var mainPlacement: FloatArray? = null

  // Reusable Matrix buffers
  private val mvpMatrix = FloatArray(16)
  private val texMatrix = FloatArray(16)
  private val cropMatrix = FloatArray(16)
  private val cropMatrixScratch = FloatArray(16)

  private var isInitialized = false
  private var currentViewportWidth = 0
  private var currentViewportHeight = 0

  // ---------------------------------------------------------------------------------------
  // PROJECT CANVAS BACKGROUND
  //
  // The canvas colour is a layer of the composition, not a Compose container behind it. It is a 1x1
  // premultiplied texture drawn with the lowest z-order in the frame, so:
  //   * a transparent cutout reveals the canvas (the reported "white canvas turned black" defect);
  //   * the letterbox around an aspect-fitted picture shows the canvas in the preview AND the export;
  //   * nothing the cutout does can change it - it is not the clip's texture and never enters
  //     SubjectCutoutStage.
  // Recreated only when the colour changes, which for a project is essentially never.
  // ---------------------------------------------------------------------------------------
  private var projectBackgroundTex = 0
  private var projectBackgroundArgb = Long.MIN_VALUE

  /**
   * True when [initGl] ran on a current context and compiled every MANDATORY program. The
   * thumbnail pipeline checks this right after building its offscreen session: a session whose
   * shaders did not compile must be torn down and retried, never silently drawn black.
   */
  val glProgramsReady: Boolean
    get() = isInitialized && program2D != 0 && programOes != 0 &&
      programTransition != 0 && programEffect != 0 && programBlit != 0

  /**
   * Set false to composite every frame with the Kotlin OpenGL path instead of the native C++ engine.
   * The export turns this off for a retry attempt after a black output, and it is turned off
   * automatically for the rest of the surface's life as soon as the native path fails to produce a
   * picture (see [disableNativeCompositor]).
   */
  var nativeCompositorEnabled: Boolean = true
  private var nativeCompositorFailure: String? = null

  /**
   * Set false to compose an active transition with the legacy single-texture path instead of the ES3
   * shader transition engine. The engine can report success while leaving the target blank, and its
   * output *replaces* the whole main picture, so a blank pass is a black frame. The export turns this
   * off when it retries after a black output.
   */
  var shaderTransitionsEnabled: Boolean = true

  /** Sticky: once the native compositor failed to produce a picture it is not trusted again here. */
  private fun disableNativeCompositor(reason: String) {
    if (nativeCompositorFailure == null) {
      nativeCompositorFailure = reason
      Log.e(TAG, "Native compositor disabled for this render surface: $reason; using the Kotlin compositor")
    }
    nativeCompositorEnabled = false
  }

  /** GL errors pending right now, drained so the next frame starts clean. Diagnostics only. */
  private fun drainGlErrors(): List<Int> {
    val errors = ArrayList<Int>(2)
    repeat(16) {
      val error = GLES20.glGetError()
      if (error == GLES20.GL_NO_ERROR) return errors
      errors += error
    }
    return errors
  }

  /** GL errors consumed by [checkDrawErrors] during the current [render] call. */
  private val frameGlErrors = ArrayList<Int>(4)

  /** Detailed GL state snapshot of the FIRST failing draw this frame; null when the frame is clean. */
  private var frameGlErrorDetail: String? = null

  /** Draw sites that already logged a detailed failure (log once per site, not once per frame). */
  private val loggedGlErrorSites = HashSet<String>()

  /** Effect types whose failed post-process pass already logged its identity fallback (no per-frame spam). */
  private val loggedEffectPassFailures = HashSet<String>()
  /** One-shot diagnostics for the PER-LAYER effect passes (separate key space from the composite pass). */
  private val loggedLayerEffectFailures = HashSet<String>()

  /**
   * Targeted GL error check for one draw call. When the draw raised an error it records WHERE the
   * frame actually broke — thread, current EGL context, framebuffer binding + completeness, the
   * texture target/id that was sampled and the program's link/validate status — because a black
   * export carries no other evidence (every encoder-side statistic still looks correct).
   * The first failing site of a frame is kept and attached to the [RenderReport].
   *
   * @return TRUE when the draw raised at least one GL error, so the CALLER can treat the pass as
   *   failed instead of adopting whatever the pass's target now holds. Sites whose target was
   *   cleared before the draw (the main OES→2D pass, the compositor destinations, framebuffer 0
   *   before the final blit) MUST act on this: their texture after a failed draw is the cleared
   *   colour, i.e. a black frame that still looks valid to every statistic.
   */
  private fun checkDrawErrors(site: String, program: Int, textureTarget: Int, textureId: Int): Boolean {
    var error = GLES20.glGetError()
    if (error == GLES20.GL_NO_ERROR) return false
    val codes = ArrayList<Int>(2)
    while (error != GLES20.GL_NO_ERROR && codes.size < 16) {
      codes += error
      error = GLES20.glGetError()
    }
    frameGlErrors += codes
    val detail = describeGlFailure(site, program, textureTarget, textureId, codes)
    if (frameGlErrorDetail == null) frameGlErrorDetail = detail
    if (loggedGlErrorSites.add(site)) {
      Log.e(TAG, "GL draw failed: $detail")
    }
    return true
  }

  private fun describeGlFailure(
    site: String,
    program: Int,
    textureTarget: Int,
    textureId: Int,
    codes: List<Int>
  ): String {
    val fbBinding = IntArray(1)
    GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, fbBinding, 0)
    val fbStatus = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
    var programState = "program=0"
    if (program > 0) {
      val linked = IntArray(1)
      GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0)
      // glValidateProgram checks the CURRENT sampler/texture state, so it names draw-time
      // failures (e.g. "samplers of different types point at the same texture unit") that a
      // successful link can never reveal.
      GLES20.glValidateProgram(program)
      val valid = IntArray(1)
      GLES20.glGetProgramiv(program, GLES20.GL_VALIDATE_STATUS, valid, 0)
      programState = "program=$program linked=${linked[0] == GLES20.GL_TRUE} validated=${valid[0] == GLES20.GL_TRUE}"
      if (valid[0] != GLES20.GL_TRUE) {
        val log = runCatching { GLES20.glGetProgramInfoLog(program) }.getOrNull()?.trim().orEmpty()
        if (log.isNotEmpty()) programState += " validateLog=\"$log\""
      }
    }
    // The queries above must not leave their own flags behind for the caller's error accounting.
    drainGlErrors()
    val eglContext = android.opengl.EGL14.eglGetCurrentContext()
    val contextDesc =
      if (eglContext == null || eglContext == android.opengl.EGL14.EGL_NO_CONTEXT) "NONE"
      else "0x${java.lang.Long.toHexString(eglContext.nativeHandle)}"
    val targetDesc = when (textureTarget) {
      GLES20.GL_TEXTURE_2D -> "2D"
      GLES11Ext.GL_TEXTURE_EXTERNAL_OES -> "OES"
      0 -> "none"
      else -> "0x${Integer.toHexString(textureTarget)}"
    }
    val errorsDesc = codes.joinToString(prefix = "[", postfix = "]") { "0x${Integer.toHexString(it)}" }
    return "site=$site errors=$errorsDesc thread=${Thread.currentThread().name} " +
      "eglContext=$contextDesc fbo=${fbBinding[0]} fboStatus=0x${Integer.toHexString(fbStatus)} " +
      "texture=$targetDesc#$textureId $programState"
  }

  fun initGl() {
    if (isInitialized) return

    // The persistent still-image matte lives in app storage; the stage gets a loader closure instead
    // of a file path so it never has to know where a project's assets are. Both the preview's and the
    // export's renderer wire the same loader, so both read byte-identical masks.
    subjectCutoutStage.clipMaskLoader = { record -> ClipCutoutRunner.readStoredMatte(context, record) }

    program2D = GlShaderUtil.createProgram(GpuShaders.VERTEX_SHADER, GpuShaders.buildFragmentShader(isOes = false))
    programOes = GlShaderUtil.createProgram(GpuShaders.VERTEX_SHADER, GpuShaders.buildFragmentShader(isOes = true))
    programStab2D = runCatching {
      GlShaderUtil.createProgram(GpuShaders.STAB_VERTEX_SHADER, GpuShaders.buildFragmentShader(isOes = false))
    }.getOrDefault(0)
    programStabOes = runCatching {
      GlShaderUtil.createProgram(GpuShaders.STAB_VERTEX_SHADER, GpuShaders.buildFragmentShader(isOes = true))
    }.getOrDefault(0)
    programTransition = GlShaderUtil.createProgram(GpuShaders.VERTEX_SHADER, GpuShaders.TRANSITION_FRAGMENT_SHADER)
    programEffect = GlShaderUtil.createProgram(GpuShaders.VERTEX_SHADER, GpuShaders.EFFECT_FRAGMENT_SHADER)
    programBlit = GlShaderUtil.createProgram(GpuShaders.ENCODER_BLIT_VERTEX_SHADER, GpuShaders.BLIT_FRAGMENT_SHADER)

    // A failed program must never fail silently: blitToSurface draws nothing when its program is 0,
    // which used to look exactly like the "healthy report, black export" defect class.
    val failedPrograms = buildList {
      if (program2D == 0) add("program2D")
      if (programOes == 0) add("programOes")
      if (programTransition == 0) add("programTransition")
      if (programEffect == 0) add("programEffect")
      if (programBlit == 0) add("programBlit")
      if (programStab2D == 0) add("programStab2D")
      if (programStabOes == 0) add("programStabOes")
    }
    if (failedPrograms.isNotEmpty()) {
      Log.e(TAG, "initGl: shader program creation failed for $failedPrograms - the affected " +
        "passes will be SKIPPED (identity fallback keeps the composed frame; the failure is " +
        "reported per frame via RenderReport.effectPassFailure), never silently drawn black")
    }

    isInitialized = true
  }

  /**
   * Main GPU composition entry point:
   * Converts OES video frames, prepares text/sticker/overlay textures, converts layer models into
   * native C++ layer representations, and renders the composed frame via NativeRenderBridge.
   *
   * @return what actually reached the destination surface; [RenderReport.drewNothing] means the frame
   *   is black and must not be handed to an encoder as if it were a real picture.
   */
  fun render(
    frame: ComposedFrame,
    mainTextureId: Int,
    isMainOes: Boolean,
    mainTexMatrix: FloatArray? = null,
    overlayTextures: Map<String, Int> = emptyMap(),
    overlayTexMatrices: Map<String, FloatArray> = emptyMap(),
    /** Actual texture type per overlay. Absent entries keep the old guess (a video clip is OES). */
    overlayIsOes: Map<String, Boolean> = emptyMap(),
    viewportWidth: Int,
    viewportHeight: Int,
    timelineAdjustments: VideoAdjustments = VideoAdjustments(),
    timelineFilter: FilterSettings = FilterSettings(),
    /** Project-wide chroma default. A clip's own [VideoClip.chromaKey] wins over it (ChromaKeyResolver). */
    chromaKey: ChromaKeySettings = ChromaKeySettings(),
    /** Decoded background video frame for a keyed main clip whose background is a video; null otherwise. */
    chromaBackgroundFrame: ChromaBackgroundFrame? = null,
    /**
     * Decoded background video frame for a background-removal clip whose replacement background is a
     * video. The extracted subject is composited over it inside the cutout pass, so a video behind a
     * removed background plays - and exports - exactly like a replacement image does.
     */
    cutoutBackgroundFrame: ChromaBackgroundFrame? = null,
    /**
     * The PROJECT canvas colour (ARGB), composited as the bottom-most layer of the frame.
     *
     * This is the fix for "applying background removal turns the project background black": the
     * canvas used to be only the Compose container behind this renderer's `TextureView`, which this
     * renderer overwrites completely. As a layer it is drawn before every clip, overlay, sticker and
     * text layer in BOTH the preview and the export, and it is never a parameter of the cutout
     * stage - so a clip's background removal cannot modify the project background.
     *
     * `null` keeps the historical behaviour (no canvas layer) for callers that composite a bare
     * frame, e.g. the effect thumbnail gallery. A colour with alpha 0 is skipped, so a genuinely
     * transparent canvas stays transparent for an alpha-preserving export.
     */
    canvasBackgroundColor: Long? = null,
    flipYForEncoder: Boolean = false,
    flipXForEncoder: Boolean = false,
    transitionBefore: TransitionSourceTexture? = null,
    transitionAfter: TransitionSourceTexture? = null,
    /** Export: background-removal masks are computed synchronously per frame so output is deterministic. */
    deterministicMasks: Boolean = false,
    /** Preview-only crop drafts are excluded from export even when the editor still has one open. */
    includeCropDrafts: Boolean = false,
    /**
     * Mask-identity key override for every subject-mask consumer (background removal + body mask
     * FX). Null keys masks by the frame's timeline position (preview/export: the picture changes
     * over time). A static-picture consumer (effect-thumbnail gallery: one tile, an animated
     * effect over it) pins this so the person mask is analysed ONCE for the whole frame loop
     * instead of once per 200 ms bucket — the animation clock is NOT affected.
     */
    maskFrameKeyUs: Long? = null
  ): RenderReport {
    if (viewportWidth <= 0 || viewportHeight <= 0) {
      return RenderReport(layersDrawn = 0, compositedTexture = 0, usedNativeCompositor = false, failure = "invalid viewport ${viewportWidth}x$viewportHeight")
    }

    if (!isInitialized) {
      initGl()
    }

    currentFrameCounter++
    mainGeometry = null
    mainPlacement = null
    frameGlErrors.clear()
    frameGlErrorDetail = null

    // TOUCH every image texture this frame actually binds — BEFORE any stage runs. The stale-cache
    // sweep (cleanStaleTextureCaches, every 30th frame) deletes entries untouched for 60 frames;
    // image textures are uploaded ONCE by both live consumers (preview compositor, export engine)
    // and then only SAMPLED, so nothing refreshed lastFrameUsed for them: the sweep deleted an
    // IN-USE texture and every later frame sampled the dangling id as an incomplete texture —
    // opaque black with NO GL error, so every black-frame gate saw a "clean" frame (the reported
    // "photo turns black after ~2 seconds of preview" and photo exports with black tails). The
    // consumer-side entries are additionally invalidated via [onImageTextureEvicted] when an
    // image is really evicted, so a re-shown image re-uploads instead of sampling a dead id.
    run {
      fun touch(texId: Int) {
        if (texId <= 0) return
        for (entry in imageTextureCache.values) {
          if (entry.texId == texId) entry.lastFrameUsed = currentFrameCounter
        }
        for (entry in chromaBackgroundBitmaps.values) {
          if (entry.texId == texId) entry.lastFrameUsed = currentFrameCounter
        }
      }
      touch(mainTextureId)
      overlayTextures.values.forEach(::touch)
      transitionBefore?.let { touch(it.textureId) }
      transitionAfter?.let { touch(it.textureId) }
      chromaBackgroundFrame?.let { touch(it.textureId) }
      cutoutBackgroundFrame?.let { touch(it.textureId) }
    }

    // Resolve the keying of every layer in this frame, and upload the background the keyed main clip needs.
    // A clip's own settings always win, so keying one layer never keys the others.
    val mainChromaKey = ChromaKeyResolver.settingsFor(frame.activeClip, chromaKey)
    prepareChromaBackground(
      mainChromaKey,
      chromaBackgroundFrame,
      viewportWidth,
      viewportHeight,
      ChromaKeyResolver.backgroundCacheKey(mainChromaKey, frame.activeClip)
    )

    // Initialize or resize native C++ OpenGL ES 3.0 renderer
    if (viewportWidth != currentViewportWidth || viewportHeight != currentViewportHeight || nativeHandle == 0L) {
      currentViewportWidth = viewportWidth
      currentViewportHeight = viewportHeight
      if (nativeHandle == 0L && NativeRenderBridge.isLoaded) {
        nativeHandle = NativeRenderBridge.init(viewportWidth, viewportHeight)
      } else if (nativeHandle != 0L) {
        NativeRenderBridge.resize(nativeHandle, viewportWidth, viewportHeight)
      }
    }

    val nativeLayers = mutableListOf<NativeLayer>()
    val bodyPoseTargets = mutableListOf<BodyPoseTarget>()
    /** Set when the main clip's OES→2D conversion failed this frame (see its black-frame gate). */
    var mainPassFailed = false

    // The PROJECT canvas goes in first, below everything. It is built here - before a single clip is
    // processed - precisely so that no stage in this frame (grade, effects, retouch, and above all
    // the background-removal pass) can touch, clear or replace it.
    projectBackgroundLayer(canvasBackgroundColor)?.let(nativeLayers::add)

    // Clip-local looks stay on their target. A thermal grade on the main clip must not
    // recolor a PIP, and keyframed intensity (not the clip's static slider) is what is drawn.
    val fxColorMatrix = VideoEffectRenderer.calculateEffectColorMatrix(
      effectClipsFor(frame, frame.activeClip?.id),
      frame.timelinePosMs,
      // GPU path: shader-backed effects run as real post-process passes below - including their
      // canvas-approximation matrix here applied every colour preset twice (~2x strength).
      excludeGpuShaderEffects = true
    )

    // 1. Process Main Base Video Clip
    // When both sides of an active transition are supplied (export path), render it with the
    // shader transition engine. Otherwise (or on any failure) fall through to the legacy path.
    val shaderTransitionTexId = renderShaderTransition(
      frame = frame,
      before = transitionBefore,
      after = transitionAfter,
      viewportWidth = viewportWidth,
      viewportHeight = viewportHeight,
      adjustments = timelineAdjustments,
      filter = timelineFilter,
      chromaKey = chromaKey,
      effectColorMatrix = fxColorMatrix,
      includeCropDrafts = includeCropDrafts
    )

    if (mainTextureId > 0 || shaderTransitionTexId > 0) {
      val main2dTexRaw = if (shaderTransitionTexId > 0) shaderTransitionTexId else processMainVideoTo2D(
        frame = frame,
        textureId = mainTextureId,
        isOes = isMainOes,
        customTexMatrix = mainTexMatrix,
        viewportWidth = viewportWidth,
        viewportHeight = viewportHeight,
        adjustments = timelineAdjustments,
        filter = timelineFilter,
        chromaKey = mainChromaKey,
        effectColorMatrix = fxColorMatrix,
        includeCropDrafts = includeCropDrafts
      )
      // The main OES→2D conversion FAILED (its black-frame gate returned 0 instead of the cleared
      // FBO texture). Every downstream stage passes a zero source through, so the frame has no
      // real video input this frame; the report must say so explicitly, otherwise a frame of
      // overlays-over-canvas (or plain canvas black) would still count as a presented picture.
      mainPassFailed = shaderTransitionTexId == 0 && mainTextureId > 0 && main2dTexRaw <= 0

      // Colour engine grade (no-op for clips without a grade)
      val gradedTexId = colorGradeStage.grade(
        clipId = frame.activeClip?.id,
        timeMs = frame.timelinePosMs,
        srcTex = main2dTexRaw,
        width = viewportWidth,
        height = viewportHeight
      )

      // Face Reshape sliders (Big Eyes / Slim Face / Jawline ...): mesh warp on the composed clip.
      // No-op for clips without reshape. The export path (deterministicMasks) waits for tracking
      // so exported frames are deterministic; the live preview never blocks the GL thread.
      val trackedBlocking = flipYForEncoder || deterministicMasks
      val faceTexId = faceWarpStage.apply(
        clip = frame.activeClip,
        timelinePosMs = frame.timelinePosMs,
        srcTex = gradedTexId,
        width = viewportWidth,
        height = viewportHeight,
        blocking = trackedBlocking,
        transform = frame.activeClipTransform,
        placementOverride = mainGeometry?.placement
      )

      val bodyClipId = frame.activeClip?.id
      if (bodyClipId != null && BodyWarpRegistry.paramsFor(bodyClipId, includeDraft = !trackedBlocking)?.isActive() == true) {
        subjectCutoutStage.ensureMask(
          clipId = bodyClipId,
          srcTex = faceTexId,
          analysisAspect = viewportWidth.toFloat() / max(1, viewportHeight),
          analysisRotation = 0,
          frameKeyUs = frame.timelinePosMs * 1000L,
          blocking = trackedBlocking,
        )
      }
      val bodyTexId = bodyWarpStage.apply(
        clip = frame.activeClip,
        timelinePosMs = frame.timelinePosMs,
        srcTex = faceTexId,
        width = viewportWidth,
        height = viewportHeight,
        blocking = trackedBlocking,
        transform = frame.activeClipTransform,
        placementOverride = mainGeometry?.placement
      )

      // Mask-based Body Effects (silhouette / outline / glow / pixelate / blur / spotlight) over
      // the REAL on-device person mask. No-op when the clip has no body mask effect; runs before
      // background removal so an active cutout cuts the final composited look.
      val bodyMaskTexId = bodyMaskFxStage.apply(
        clipId = frame.activeClip?.id,
        params = bodyMaskParamsFor(frame.activeClip?.id, frame, trackedBlocking),
        srcTex = bodyTexId,
        width = viewportWidth,
        height = viewportHeight,
        maskStage = subjectCutoutStage,
        frameKeyUs = frame.timelinePosMs * 1000L,
        blocking = trackedBlocking,
        maskKeyUs = maskFrameKeyUs,
      )

      val beautyTexId = faceBeautyStage.apply(
        clip = frame.activeClip,
        timelinePosMs = frame.timelinePosMs,
        srcTex = bodyMaskTexId,
        width = viewportWidth,
        height = viewportHeight,
        blocking = trackedBlocking,
        transform = frame.activeClipTransform,
        placementOverride = mainGeometry?.placement
      )

      // Master Retouch (skin / sculpt / eyes-lips / makeup / hair / lighting): one stage that
      // runs the full shared-evaluation stack. Pass-through when the clip has no retouch state.
      // Runs after the legacy face beauty and before the cutout so background removal cuts the
      // retouched pixels.
      val retouchTexId = retouchStage.apply(
        clip = frame.activeClip,
        timelinePosMs = frame.timelinePosMs,
        srcTex = beautyTexId,
        width = viewportWidth,
        height = viewportHeight,
        blocking = trackedBlocking,
        transform = frame.activeClipTransform,
        placementOverride = mainGeometry?.placement,
        maskStage = subjectCutoutStage
      )

      // Background removal (AI cutout): no-op for clips without it. Runs last so the mask is cut from
      // exactly what is displayed (after grade / FX / face / body / retouch).
      //
      // It is skipped when the chroma key already fills the background (solid colour / image / video):
      // the mask would cut the replacement background straight out again, i.e. the two tools would
      // silently cancel each other. With a transparent key both run, which is what the panels show.
      //
      // `mainCutoutParams` and `mainCutoutTransparent` are hoisted out of the branch because the
      // BASE LAYER below must know whether this frame's main texture is a cutout FBO carrying a real
      // matte (see the layer construction: it then needs PREMULTIPLIED blending and alpha
      // preservation, or the layer shader forces alpha to 1 and paints the matte's empty pixels as
      // opaque black over the project canvas).
      val mainCutoutParams = SubjectCutoutRegistry.paramsFor(frame.activeClip?.id)
      var mainCutoutTransparent = false
      val cutoutTexId = if (ChromaKeyResolver.replacesBackground(mainChromaKey)) {
        retouchTexId
      } else {
        val mainCutoutBg = resolveCutoutBackground(
          mainCutoutParams, cutoutBackgroundFrame, viewportWidth, viewportHeight
        )
        // STILL IMAGES resolve their cutout at CLIP level: one stored matte, valid at every timeline
        // position. Videos keep the per-frame segmenter (their subject moves). This single decision is
        // what makes background removal survive playback, scrubbing, trim, extension and reopen.
        val mainCutout = resolveClipCutout(
          clip = frame.activeClip,
          params = mainCutoutParams,
          blocking = deterministicMasks,
        )
        val mainCutoutRecord = mainCutout.record
        val applied = subjectCutoutStage.apply(
          clipId = frame.activeClip?.id,
          params = mainCutoutParams,
          srcTex = retouchTexId,
          width = viewportWidth,
          height = viewportHeight,
          analysisAspect = viewportWidth.toFloat() / max(1, viewportHeight),
          analysisRotation = 0,
          frameKeyUs = maskFrameKeyUs ?: (frame.timelinePosMs * 1000L),
          blocking = deterministicMasks,
          isBaseLayer = true,
          bgTextureId = mainCutoutBg.textureId,
          bgWidth = mainCutoutBg.width,
          bgHeight = mainCutoutBg.height,
          clipCutout = mainCutoutRecord,
          clipPlacement = mainPlacement,
        )
        // A pass-through (no mask yet, model unavailable, pass failed) leaves the source texture
        // untouched and must NOT change the base layer's blending.
        mainCutoutTransparent = mainCutoutParams?.mode == BgRemoveParams.MODE_TRANSPARENT &&
          applied > 0 && applied != retouchTexId
        applied
      }
      // Fallback when the cutout stage failed / returned no texture: keep the RETOUCHED frame,
      // never the pre-retouch one. Falling back to beautyTexId silently dropped the entire
      // Master Retouch output for every frame the cutout stage errored on - the retouch sliders
      // "stopped having an effect" while the tools stayed applied (overlay path already fell
      // back to its post-retouch texture; this is the matching main-layer fix).
      val main2dTexId = if (cutoutTexId > 0) cutoutTexId else retouchTexId
      // SKIN_PREVIEW_RENDERED: the retouch stage's output texture is what the display chain
      // presents (retouch changed the frame). Throttled to 1/s; grep tag SkinRetouch.
      if (retouchTexId != beautyTexId && retouchTexId > 0) {
        val nowMs = android.os.SystemClock.elapsedRealtime()
        if (nowMs - lastRetouchRenderLogAtMs > 1000L) {
          lastRetouchRenderLogAtMs = nowMs
          Log.i("SkinRetouch", "SKIN_PREVIEW_RENDERED clip=${frame.activeClip?.id} " +
            "t=${frame.timelinePosMs}ms tex=$retouchTexId presented-as-main-layer=true")
        }
      }

      // AR face filter (crown, glasses, ears ...). Drawn after the cutout so the mask cannot erase
      // parts that sit outside the subject (a crown above the head), and as its own layer so it
      // stays under PIP overlays, stickers and text.
      val arTexId = arOverlayStage.render(
        clip = frame.activeClip,
        timelinePosMs = frame.timelinePosMs,
        width = viewportWidth,
        height = viewportHeight,
        blocking = flipYForEncoder || deterministicMasks,
        transform = frame.activeClipTransform,
        placementOverride = mainGeometry?.placement
      )

      if (main2dTexId > 0) {
        frame.activeClip?.let { clip ->
          bodyPoseTargets += BodyPoseTarget(
            id = clip.id,
            sourceTimeUs = faceSourceTimeUs(clip, frame.timelinePosMs),
            placement = mainGeometry?.placement
              ?: faceClipPlacement(clip, frame.timelinePosMs, viewportWidth, viewportHeight, frame.activeClipTransform),
            // Legacy untargeted Body rows remain main-clip adjustments; they must not leak onto PIPs.
            includeProjectWideEffects = true,
          )
        }
        val baseLayer = NativeLayer(
          id = frame.activeClip?.id?.hashCode()?.toLong() ?: 1L,
          textureId = main2dTexId,
          type = NativeLayerType.BASE_VIDEO,
          isVisible = true,
          zOrder = frame.activeClip?.let { frame.visualZ(it.id) } ?: 0,
          opacity = 1.0f,
          // The base layer must honour the clip's blend mode: it was hardcoded NORMAL, so every
          // blend picked in the Mask & Blend panel for the main-track clip rendered (and exported)
          // as Normal - the blend looked dead on exactly the clip users apply it to.
          //
          // EXCEPT when the texture is this frame's transparent cutout. `CUT_FS` writes the base
          // layer PREMULTIPLIED (`uPremul = 1` -> `vec4(src * a, a)`), while the straight-alpha
          // NORMAL blend would multiply by `a` a second time and darken every matte edge. Worse,
          // `program2D` forces `color.a = 1.0` for a non-premultiplied layer, which turned the
          // matte's empty pixels into an opaque black quad - the black background that covered the
          // project canvas. PREMULTIPLIED blending + `preserveAlpha` is the only combination that
          // evaluates `out = src*a + canvas*(1-a)` for the main track.
          blendMode = if (mainCutoutTransparent) NativeBlendMode.PREMULTIPLIED
          else mapBlendMode(frame.activeClip?.blendMode),
          useCustomMatrix = false,
          // This is a processed RGBA FBO, not a raw decoder texture. Its clear areas,
          // clip opacity and mask must reveal the layer below, even for an ordinary video.
          preserveAlpha = true
        )
        nativeLayers.add(baseLayer)
        if (arTexId > 0) {
          val arMatrix = FloatArray(16)
          Matrix.setIdentityM(arMatrix, 0)
          nativeLayers.add(
            NativeLayer(
              id = AR_OVERLAY_LAYER_ID,
              textureId = arTexId,
              type = NativeLayerType.VIDEO,
              isVisible = true,
              zOrder = (frame.activeClip?.let { frame.visualZ(it.id) } ?: 0) + 1,
              // Follows the clip's keyframed opacity / fades / transition so the overlay never outlives the face.
              opacity = (mainGeometry?.opacity ?: 1.0f).coerceIn(0f, 1f),
              blendMode = NativeBlendMode.PREMULTIPLIED,
              useCustomMatrix = true,
              transformMatrix = arMatrix
            )
          )
        }
      }
    }

    // 2. Process PIP Overlays (Deterministically ordered)
    for (i in frame.activeOverlays.indices) {
      val overlay = frame.activeOverlays[i]
      val overlayTexId = overlayTextures[overlay.clip.id]
      if (overlayTexId != null && overlayTexId > 0) {
        val isOvOes = overlayIsOes[overlay.clip.id] ?: overlay.clip.isVideo
        val ovRawTexId = processOverlayVideoTo2D(
          overlay = overlay,
          textureId = overlayTexId,
          isOes = isOvOes,
          customTexMatrix = overlayTexMatrices[overlay.clip.id],
          viewportWidth = viewportWidth,
          viewportHeight = viewportHeight,
          chromaKey = ChromaKeyResolver.settingsFor(overlay.clip, chromaKey),
          effectColorMatrix = VideoEffectRenderer.calculateEffectColorMatrix(
            effectClipsFor(frame, overlay.clip.id),
            frame.timelinePosMs,
            excludeGpuShaderEffects = true
          ),
          timelinePosMs = frame.timelinePosMs,
          fallbackAdjustments = timelineAdjustments,
          fallbackFilter = timelineFilter
        )

        // UNIVERSAL EFFECTS (8-agent audit): post-process shader effects committed or drafted on
        // THIS overlay (video or image) now repaint the overlay's own texture instead of the
        // whole composite. The pass runs in texture space BEFORE the tracked stages, so the
        // existing transform/opacity/blend of the NativeLayer keeps carrying placement, scaling,
        // rotation and transparency untouched, and the effect can never leak into the main video.
        val ovLayerFxTex = applyLayerEffectStack(
          clipId = overlay.clip.id,
          effects = com.example.engine.composition.EffectTargetScoping
            .targetedAt(frame.activeEffects, overlay.clip.id)
            .filter { isPostProcessShaderEffect(it.effectType) },
          srcTexId = ovRawTexId,
          viewportWidth = viewportWidth,
          viewportHeight = viewportHeight,
        )

        val ovFxTex = applyTrackedEffects(
          clip = overlay.clip,
          frame = frame,
          srcTex = ovLayerFxTex,
          width = viewportWidth,
          height = viewportHeight,
          timelinePosMs = frame.timelinePosMs,
          blocking = flipYForEncoder || deterministicMasks,
          placement = fullBleedPlacement(viewportWidth, viewportHeight),
          face = overlayFaceWarpStage,
          body = overlayBodyWarpStage,
          beauty = overlayFaceBeautyStage,
          retouch = overlayRetouchStage,
          bodyMask = overlayBodyMaskFxStage,
          maskStage = subjectCutoutStage,
        )
        val ovSettled = settleOverlayTexture(overlay.clip.id, ovRawTexId, ovFxTex, viewportWidth, viewportHeight)

        // The overlay's draw matrix, evaluated ONCE per frame: the layer is drawn with it and the
        // clip-level matte is resampled through it, so the silhouette can never disagree with the
        // pixels it cuts.
        // Motion-transform effects (SHAKE/ZOOM/SPIN/...) targeted at this overlay: the main clip
        // applies its motion inside processMainVideoTo2D, but overlays never received any, so a
        // motion effect committed on an overlay did nothing. Computed from the overlay-TARGETED
        // effect clips only - project-wide and main-targeted motion keep moving only the main
        // clip, exactly as before - and folded into the draw matrix so the placement, the crop
        // matte and the silhouette all follow the motion.
        val ovMotion = VideoEffectRenderer.calculateMotionTransform(
          frame.activeEffects
            .filter { it.clip.targetClipId == overlay.clip.id }
            .map { it.clip },
          frame.timelinePosMs,
          excludeGpuShaderEffects = true
        )
        val ovDraw = overlayDrawMatrix(
          overlay, isOvOes, viewportWidth, viewportHeight, includeCropDrafts, ovMotion
        )
        val ovMatrix = ovDraw.matrix
        val ovPlacement = ovDraw.placement
        // Background removal for PIP / overlay clips. The overlay texture is the clip's raw frame
        // (rotation is applied later by the layer matrix), so analyse it with its raw aspect and
        // rotate it upright for the segmenter only.
        val ovRawW = if (overlay.clip.width > 0) overlay.clip.width else viewportWidth
        val ovRawH = if (overlay.clip.height > 0) overlay.clip.height else viewportHeight
        val overlayChroma = ChromaKeyResolver.settingsFor(overlay.clip, chromaKey)
        val ovParams = SubjectCutoutRegistry.paramsFor(overlay.clip.id)
        val ovCutoutTexId = if (ChromaKeyResolver.replacesBackground(overlayChroma)) {
          // Same rule as the main layer: a key that paints its own background is not masked away again.
          ovSettled
        } else {
          val ovCutoutBg = resolveCutoutBackground(
            ovParams,
            cutoutBackgroundFrame,
            viewportWidth,
            viewportHeight
          )
          // A still-image PIP gets the same clip-level treatment as the main layer: one stored matte
          // for the whole overlay, independent of the playhead. Its picture rect is resolved from the
          // overlay's own transform below, so a scaled / mirrored PIP keeps its silhouette aligned.
          val ovRecord = resolveOverlayClipCutout(overlay, ovParams, deterministicMasks)
          subjectCutoutStage.apply(
            clipId = overlay.clip.id,
            params = ovParams,
            srcTex = ovSettled,
            width = viewportWidth,
            height = viewportHeight,
            analysisAspect = ovRawW.toFloat() / max(1, ovRawH),
            analysisRotation = if (isOvOes) overlay.clip.naturalRotation else 0,
            frameKeyUs = overlay.sourcePosMs * 1000L,
            blocking = deterministicMasks,
            isBaseLayer = false,
            bgTextureId = ovCutoutBg.textureId,
            bgWidth = ovCutoutBg.width,
            bgHeight = ovCutoutBg.height,
            clipCutout = ovRecord,
            clipPlacement = ovPlacement,
          )
        }
        val ov2dTexId = if (ovCutoutTexId > 0) ovCutoutTexId else ovSettled
        if (ov2dTexId > 0) {
          bodyPoseTargets += BodyPoseTarget(
            id = overlay.clip.id,
            sourceTimeUs = overlay.sourcePosMs * 1000L,
            placement = FaceWarpMapper.Placement.fromRenderMatrix(
              viewportWidth = viewportWidth,
              viewportHeight = viewportHeight,
              naturalRotation = if (isOvOes) overlay.clip.naturalRotation else 0,
              mvp = ovMatrix,
            ),
          )
          val calculatedZ = frame.visualZ(overlay.clip.id)
          val overlayLayer = NativeLayer(
            id = overlay.clip.id.hashCode().toLong(),
            textureId = ov2dTexId,
            type = NativeLayerType.VIDEO,
            isVisible = true,
            zOrder = calculatedZ,
            opacity = overlay.opacity.coerceIn(0f, 1f),
            blendMode = mapBlendMode(overlay.blendMode),
            useCustomMatrix = true,
            transformMatrix = ovMatrix,
            preserveAlpha = true, // Processed RGBA: retain PNG, key and matte transparency.
            cropClipFrameInverseMatrix = ovDraw.cropClipFrameInverseMatrix,
            cropSourceInsets = ovDraw.cropSourceInsets
          )
          nativeLayers.add(overlayLayer)
        }
      }
    }

    // Each procedural effect has its own texture/order (never a hardcoded type band).
    val trackedBlocking = flipYForEncoder || deterministicMasks
    val proceduralOverlayEffects = frame.activeEffects.filter { isProceduralOverlayEffect(it.effectType) }
    fun addEffectTexture(cached: CachedTexture?, id: Long, z: Int) {
      if (cached == null || cached.texId <= 0) return
      cached.lastFrameUsed = currentFrameCounter
      val fxMatrix = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
      nativeLayers.add(NativeLayer(
        id = id, textureId = cached.texId, type = NativeLayerType.VIDEO,
        isVisible = true, zOrder = z, opacity = 1f,
        vScale = -1f, vOffset = 1f, blendMode = NativeBlendMode.PREMULTIPLIED,
        useCustomMatrix = true, transformMatrix = fxMatrix
      ))
    }
    for (effect in proceduralOverlayEffects) {
      val cached = getOrCreateProceduralEffectTexture(
        frame.copy(activeEffects = listOf(effect)), viewportWidth, viewportHeight,
        blocking = trackedBlocking,
        cacheKey = "effect:${effect.clip.id}:${effect.clip.targetClipId ?: "global"}",
      )
      addEffectTexture(cached, effect.clip.id.hashCode().toLong(), frame.visualZ(effect.clip.id))
    }
    // 3. Process Sticker Layers (Deterministically ordered)
    for (i in frame.activeStickers.indices) {
      val sticker = frame.activeStickers[i]
      val needsBodyBitmap = hasBodyPoseForTarget(
        frame, sticker.clip.id, blocking = trackedBlocking
      )
      if (!needsBodyBitmap) com.example.engine.effects.BodyLayerBitmapRegistry.remove(sticker.clip.id)
      val cached = getOrCreateStickerTexture(
        sticker.clip, viewportWidth, viewportHeight, refreshSnapshot = needsBodyBitmap
      )
      if (cached != null && cached.texId > 0) {
        cached.lastFrameUsed = currentFrameCounter
        val stickerTextureId = applyRasterBodyMask(
          clipId = sticker.clip.id,
          frame = frame,
          srcTex = cached.texId,
          width = cached.width,
          height = cached.height,
          blocking = trackedBlocking,
        )
        val isGraphicSticker = sticker.clip.badgeType == null && sticker.clip.elementId == null
        val scaleX: Float
        val scaleY: Float
        if (isGraphicSticker) {
          val ndc = StickerDisplayMetrics.ndcScale(viewportWidth, viewportHeight, sticker.scale)
          scaleX = ndc.first
          scaleY = ndc.second
        } else {
          val aspect = viewportWidth.toFloat() / max(1, viewportHeight)
          val stickerAspect = cached.width.toFloat() / max(1, cached.height)
          scaleY = ((cached.height.toFloat() / viewportHeight) * 2f * sticker.scale).coerceAtLeast(0.01f)
          scaleX = (scaleY * stickerAspect / aspect).coerceAtLeast(0.01f)
        }

        val stkMatrix = FloatArray(16)
        Matrix.setIdentityM(stkMatrix, 0)
        Matrix.translateM(stkMatrix, 0, sticker.posX, -sticker.posY, 0f)
        Matrix.rotateM(stkMatrix, 0, -sticker.rotation, 0f, 0f, 1f)
        Matrix.scaleM(stkMatrix, 0, scaleX, scaleY, 1f)
        // Real 3D animation (Advanced Animation panel): perspective rotate/depth via the w-divide.
        if (sticker.rotationX != 0f || sticker.rotationY != 0f || sticker.depthZ != 0f || sticker.perspective != 0f) {
          com.example.engine.gpu3d.Perspective3D.apply3D(
            stkMatrix, sticker.rotationX, sticker.rotationY, sticker.depthZ, sticker.perspective
          )
        }
        bodyPoseTargets += BodyPoseTarget(
          id = sticker.clip.id,
          sourceTimeUs = frame.timelinePosMs * 1000L,
          // The cached sticker texture is sprite-only; stkMatrix is the transform that places it.
          placement = FaceWarpMapper.Placement.fromRenderMatrix(
            viewportWidth = viewportWidth,
            viewportHeight = viewportHeight,
            naturalRotation = 0,
            mvp = stkMatrix,
          ),
        )

        val calculatedZ = frame.visualZ(sticker.clip.id)
        val stickerLayer = NativeLayer(
          id = sticker.clip.id.hashCode().toLong(),
          textureId = stickerTextureId,
          type = NativeLayerType.IMAGE_STICKER,
          isVisible = true,
          zOrder = calculatedZ,
          opacity = sticker.opacity.coerceIn(0f, 1f),
          vScale = -1.0f,
          vOffset = 1.0f,
          blendMode = NativeBlendMode.PREMULTIPLIED,
          useCustomMatrix = true,
          transformMatrix = stkMatrix
        )
        nativeLayers.add(stickerLayer)
      }
    }

    // 4. Process Text Layers (Deterministically ordered with highest Z-Order to guarantee visibility)
    for (i in frame.activeTexts.indices) {
      val text = frame.activeTexts[i]
      val cached = getOrCreateTextTexture(text.clip, text.currentPosMs, viewportWidth, viewportHeight)
      if (cached != null && cached.texId > 0) {
        cached.lastFrameUsed = currentFrameCounter

        // TextLayerRenderer draws text onto a full viewport bitmap at exact coordinates and scale.
        // Identity matrix maps the full-viewport texture 1:1 onto the GPU framebuffer.
        val txtMatrix = FloatArray(16)
        Matrix.setIdentityM(txtMatrix, 0)
        // Real 3D animation (Advanced Animation panel): rotated around the TEXT's own centre,
        // not the viewport centre, because the text position is baked into the bitmap.
        if (text.rotationX != 0f || text.rotationY != 0f || text.depthZ != 0f || text.perspective != 0f) {
          com.example.engine.gpu3d.Perspective3D.apply3DPivoted(
            txtMatrix, text.rotationX, text.rotationY, text.depthZ, text.perspective,
            text.posX.coerceIn(-1f, 1f), -text.posY.coerceIn(-1f, 1f)
          )
        }

        val calculatedZ = frame.visualZ(text.clip.id)
        val textLayer = NativeLayer(
          id = text.clip.id.hashCode().toLong(),
          textureId = cached.texId,
          type = NativeLayerType.TEXT,
          isVisible = true,
          zOrder = calculatedZ,
          opacity = 1.0f,
          vScale = -1.0f,
          vOffset = 1.0f,
          blendMode = NativeBlendMode.PREMULTIPLIED,
          useCustomMatrix = true,
          transformMatrix = txtMatrix
        )
        nativeLayers.add(textLayer)
      }
    }

    // Shape pixels use the same canvas rasterizer in preview, GPU export and canvas capture.
    for (shape in frame.activeShapes) {
      val hash = listOf(shape, viewportWidth, viewportHeight, frame.timelinePosMs.takeIf {
        shape.keyframes.isNotEmpty() || !shape.trackBindJson.isNullOrBlank()
      }).hashCode()
      val needsBodyBitmap = hasBodyPoseForTarget(frame, shape.id, blocking = trackedBlocking)
      if (!needsBodyBitmap) com.example.engine.effects.BodyLayerBitmapRegistry.remove(shape.id)
      var cached = shapeTextureCache[shape.id]
      val textureValid = cached != null && cached.hash == hash && cached.texId > 0
      val snapshotRequired = needsBodyBitmap &&
        (!textureValid || !com.example.engine.effects.BodyLayerBitmapRegistry.contains(shape.id))
      if (!textureValid || snapshotRequired) {
        val bitmap = obtainTextScratchBitmap(viewportWidth, viewportHeight)
        bitmap.eraseColor(android.graphics.Color.TRANSPARENT)
        com.example.engine.composition.ShapeLayerRenderer.draw(
          Canvas(bitmap), shape, frame.timelinePosMs, viewportWidth, viewportHeight
        )
        if (snapshotRequired) {
          // The tracker receives an owned, downsampled snapshot. The scratch bitmap can now be
          // reused by the next layer without invalidating ML Kit's input.
          com.example.engine.effects.BodyLayerBitmapRegistry.put(shape.id, bitmap)
        }
        if (!textureValid) {
          val tex = GlShaderUtil.uploadBitmapToTexture(bitmap, cached?.texId ?: 0,
            reuseStorage = cached?.let {
              it.texId > 0 && it.width == viewportWidth && it.height == viewportHeight
            } == true)
          cached = CachedTexture(tex, viewportWidth, viewportHeight, hash, currentFrameCounter)
          shapeTextureCache[shape.id] = cached
        }
      }
      val shapeTexture = cached ?: continue
      if (shapeTexture.texId <= 0) continue
      shapeTexture.lastFrameUsed = currentFrameCounter
      val shapeTextureId = applyRasterBodyMask(
        clipId = shape.id,
        frame = frame,
        srcTex = shapeTexture.texId,
        width = shapeTexture.width,
        height = shapeTexture.height,
        blocking = trackedBlocking,
      )
      bodyPoseTargets += BodyPoseTarget(
        id = shape.id,
        sourceTimeUs = frame.timelinePosMs * 1000L,
        // ShapeLayerRenderer bakes position/scale/rotation into this full-viewport bitmap.
        placement = fullBleedPlacement(viewportWidth, viewportHeight),
      )
      val shapeMatrix = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
      nativeLayers.add(NativeLayer(
        id = shape.id.hashCode().toLong(), textureId = shapeTextureId,
        type = NativeLayerType.IMAGE_STICKER, isVisible = true,
        zOrder = frame.visualZ(shape.id), opacity = 1f,
        vScale = -1f, vOffset = 1f, blendMode = NativeBlendMode.PREMULTIPLIED,
        useCustomMatrix = true, transformMatrix = shapeMatrix
      ))
    }

    // Pose overlays are separate transparent layers, one per target. The placement above maps the
    // detected source landmarks through that target's actual draw matrix; no main-clip texture or
    // placement is shared with another layer.
    val poseDrawsByTarget = buildBodyPoseDraws(frame, bodyPoseTargets, trackedBlocking)
    for ((targetId, draws) in poseDrawsByTarget) {
      val cached = getOrCreateProceduralEffectTexture(
        frame.copy(activeEffects = emptyList()), viewportWidth, viewportHeight,
        bodyPoseDraws = draws,
        blocking = trackedBlocking,
        cacheKey = "body_pose_overlay:$targetId",
      )
      addEffectTexture(
        cached,
        id = "body_pose:$targetId".hashCode().toLong(),
        z = frame.visualZ(targetId) + 2,
      )
    }

    val activeRasterIds = frame.activeStickers.map { it.clip.id }.toSet() + frame.activeShapes.map { it.id }
    rasterBodyMaskStages.keys.filter { it !in activeRasterIds }.forEach { id ->
      rasterBodyMaskStages.remove(id)?.release()
    }

    // 5. Clean up stale textures periodically
    if (currentFrameCounter % 30L == 0L) {
      cleanStaleTextureCaches()
    }

    // 6. Render via Native C++ OpenGL ES 3.0 Engine or Kotlin OpenGL ES Fallback Compositor
    // UNIVERSAL TARGETING (8-agent audit): the composite-wide post-process pass draws ONLY the
    // effects aimed at the whole frame - project-wide adjustment layers (no target) and the
    // active main clip's own effects (their historic composite-level behaviour is unchanged).
    // An effect committed or drafted on an OVERLAY must never repaint the composed frame here:
    // it would bleed over the main video and every other layer. Those run per-layer below
    // (applyLayerEffectStack) on the overlay's own texture, video or image alike.
    val postProcessEffects = com.example.engine.composition.EffectTargetScoping
      .compositeWide(frame.activeEffects, frame.activeClip?.id)
      .filter { isPostProcessShaderEffect(it.effectType) }
    val hasPostProcess = postProcessEffects.isNotEmpty()
    // GATE HOLE CLOSED (8-agent audit): a main VIDEO clip whose texture never arrived this frame
    // (decoder-budget eviction, the undecodable blacklist, a decode that raced the plan) used to
    // just omit the base layer — the frame then presented "overlays over canvas" with
    // layersDrawn > 0 and a valid composited texture, which the presentation gate accepted as a
    // real picture (dark canvas where the video should be). The video input is EXPECTED here:
    // without it the frame has no picture and must be reported as such (preview refuses to
    // present it; the export's black-frame guard counts it as content-free).
    val mainInputMissing = !mainPassFailed && shaderTransitionTexId == 0 &&
      mainTextureId <= 0 && frame.activeClip != null
    if (mainInputMissing && mainInputMissingLogged.compareAndSet(false, true)) {
      Log.w(TAG, "Main clip ${frame.activeClip?.id} (video or still image) contributed no texture; reporting the " +
        "frame as picture-less instead of presenting canvas/overlay-only output")
    }
    val drawableLayers = nativeLayers.count {
      // The canvas is not "a picture": a frame that carries ONLY the project background is still an
      // empty frame for the export's black-frame guard, which deliberately skips frames with no
      // content. Counting it would make a timeline gap on a black canvas look like a black frame.
      it.isVisible && it.textureId > 0 && it.id != ProjectBackground.LAYER_ID
    }

    // One composition attempt. The native compositor draws into its own offscreen target and hands
    // back a texture; the Kotlin compositor draws straight into [fboA]. Both paths must leave a real
    // picture behind - a black frame that reaches the encoder is the failure this avoids.
    var usedNativeCompositor = false
    var nativeAttempted = false
    // Fix #2 (REMOVE_BG_OVERLAY_AUDIT_2026-11-18.md, defect P2): when any visible layer is a
    // Remove-BG cutout in MODE_TRANSPARENT, the compositor destination must start transparent so
    // the matte's a=0 region composites as transparent instead of opaque black. The same condition
    // is re-evaluated on every attempt (the native retry path uses the same clear policy).
    val hasTransparentCutout = frameHasTransparentCutout(frame)
    // The canvas is a layer of this frame, so the destination only has to start transparent when
    // something in the frame really is transparent: a transparent-mode cutout, a transparent canvas,
    // or a transparent chroma key. Otherwise it starts opaque black, which is the safe fallback for
    // an MP4 encode if the canvas layer could not be built.
    val canvasIsTransparent = canvasBackgroundColor == null || ProjectBackground.isTransparent(canvasBackgroundColor)
    // Native FS2D does not yet expose either crop-window or crop-frame clip uniforms. Keep cropped
    // overlays on the Kotlin path so the selected source and fixed PIP bounds agree in preview/export.
    val hasCroppedOverlay = nativeLayers.any {
      it.cropClipFrameInverseMatrix != null || it.cropSourceInsets != null
    }
    fun composeOnce(): Pair<Int, String?> {
      fboA.setup(viewportWidth, viewportHeight)
      fboA.bind()
      GLES20.glViewport(0, 0, viewportWidth, viewportHeight)
      // Re-applied on every attempt: the native target clears itself transparent, and a retry must
      // start from the clear colour this frame actually wants.
      if ((chromaKey.enabled && chromaKey.backgroundType == "Transparent") ||
        hasTransparentCutout || canvasIsTransparent
      ) {
        GLES20.glClearColor(0.0f, 0.0f, 0.0f, 0.0f)
      } else {
        GLES20.glClearColor(0.0f, 0.0f, 0.0f, 1.0f)
      }
      GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

      // The native compositor only draws into its own offscreen target between begin/end; without
      // beginOffscreen it paints framebuffer 0 and endOffscreen() returns an empty texture (black output).
      if (nativeHandle != 0L && nativeCompositorEnabled && !hasCroppedOverlay) {
        nativeAttempted = true
        if (NativeRenderBridge.beginOffscreen(nativeHandle)) {
          // The native engine draws with its own programs and checks no GL state of its own:
          // endOffscreen() hands back the CLEARED target texture even when every native draw was
          // silently dropped, so the adoption below is gated like every other cleared-target pass.
          // Pending errors are drained first so the post-draw check is attributable to the native
          // draws (the same attribution rule the main pass and BodyMaskFxStage enforce).
          drainGlErrors()
          NativeRenderBridge.renderFrame(nativeHandle, nativeLayers)
          fboA.unbind()
          val nativeTexture = NativeRenderBridge.endOffscreen(nativeHandle)
          val nativeDrewClean = !checkDrawErrors("nativeCompositor", 0, GLES20.GL_TEXTURE_2D, nativeTexture)
          if (nativeTexture > 0 && nativeDrewClean) {
            usedNativeCompositor = true
            return nativeTexture to null
          }
          return fboA.getTextureId() to if (nativeTexture > 0)
            "the native compositor raised GL errors while drawing"
            else "the native compositor returned no texture"
        }
        fboA.unbind()
        return fboA.getTextureId() to "the native offscreen target could not be prepared"
      }

      val drew = renderNativeLayersKotlin(nativeLayers, viewportWidth, viewportHeight)
      fboA.unbind()
      // 0 (not the cleared fboA texture) when nothing was drawn, so the caller reports the frame as
      // empty instead of encoding a black picture that looks valid everywhere else.
      return if (drew) fboA.getTextureId() to null
      else 0 to "the Kotlin compositor drew nothing (program2D=${program2D > 0})"
    }

    var (currentInputTex, composeFailure) = composeOnce()
    val nativeFailure: String? = composeFailure
    if (nativeFailure != null && nativeAttempted) {
      // The native path left nothing drawable. Blitting its cleared target is what produced a fully
      // black export with no error (export-pipeline-audit R-2), so re-draw the very same layers with
      // the Kotlin compositor and keep using it for the rest of this render surface.
      disableNativeCompositor(nativeFailure)
      val (retryTex, retryFailure) = composeOnce()
      currentInputTex = retryTex
      composeFailure = retryFailure
    }
    // A composition that never produced a real picture must not ride the rest of the chain: the
    // post-process passes would run their (gated) shaders over black and the final blit would put
    // black on the surface. currentInputTex <= 0 is the existing honest signal for this.
    if (currentInputTex <= 0 && composeFailure != null && nativeAttempted) {
      Log.w(TAG, "Composition produced no picture this frame: $composeFailure")
    }

    // Post-process shader effects run over the composed frame, ping-ponging the output between
    // fboB and fboA. THE BLACK-FRAME RULE: the pass clears its output FBO BEFORE drawing, so a
    // draw that fails for any reason (effect shader program unavailable, GL error at draw time)
    // must NOT hand back that cleared texture - adopting it used to REPLACE the composed picture
    // with black while the frame still counted as presented (stats advanced, so every watchdog
    // stayed silent): the reported "applying an effect turns the playback preview black; None
    // brings the video back" bug. A failed pass keeps the composed frame instead - the same
    // honest identity fallback the player path uses (Media3EffectPipeline.FALLBACK_IDENTITY) -
    // and the skip is recorded in the RenderReport (effectPassFailure / glErrorDetail).
    var effectPassFailure: String? = null
    if (hasPostProcess && currentInputTex > 0) {
      GLES20.glDisable(GLES20.GL_BLEND)
      fboB.setup(viewportWidth, viewportHeight)
      var currentOutputFbo = fboB

      for (i in postProcessEffects.indices) {
        val effect = postProcessEffects[i]
        // Never draw into the texture the pass reads (GL feedback loop, undefined output). With
        // two framebuffers one advance always lands on the other texture.
        if (currentOutputFbo.getTextureId() == currentInputTex) {
          currentOutputFbo = if (currentOutputFbo == fboB) fboA else fboB
        }
        currentOutputFbo.bind()
        GLES20.glViewport(0, 0, viewportWidth, viewportHeight)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glDisable(GLES20.GL_BLEND)
        val drewEffect = applyEffect(
          effectType = effect.effectType,
          intensity = effect.intensity,
          timeSec = effect.timeInEffectMs / 1000f,
          inputTexId = currentInputTex,
          viewportWidth = viewportWidth,
          viewportHeight = viewportHeight
        )
        currentOutputFbo.unbind()
        if (drewEffect) {
          currentInputTex = currentOutputFbo.getTextureId()
        } else {
          val detail = "effect pass ${effect.effectType} drew nothing (programEffect=${
            if (programEffect != 0) "linked" else "MISSING"
          }, glDetail=${frameGlErrorDetail ?: "none"})"
          if (effectPassFailure == null) effectPassFailure = detail
          if (loggedEffectPassFailures.add(effect.effectType.name)) {
            Log.e(TAG, "$detail - keeping the un-effected composed frame instead of a black one")
          }
        }
        // The output slot advances on EVERY pass, successful or not: a failed draw leaves its
        // output FBO with garbage/clear content that must never be reused as-is either.
        currentOutputFbo = if (currentOutputFbo == fboB) fboA else fboB
      }
    }

    // 8. Final Blit Pass to Framebuffer 0 (MediaCodec encoder surface or display surface)
    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    GLES20.glViewport(0, 0, viewportWidth, viewportHeight)
    GLES20.glClearColor(0.0f, 0.0f, 0.0f, 1.0f)
    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
    GLES20.glDisable(GLES20.GL_BLEND)
    // FB0 was just CLEARED to opaque black: a blit that fails — or is skipped for a missing
    // program / dead texture — leaves the DESTINATION at its clear colour while the report still
    // says compositedTexture > 0. Presenting that buffer showed black with advancing stats (the
    // presented-black class behind the Body Effects preview bug); blitFailed travels in the
    // report so neither the preview compositor nor the export encoder mistakes the cleared
    // surface for a real picture.
    drainGlErrors()
    val blitFailed = !blitToSurface(currentInputTex, flipY = flipYForEncoder, flipX = flipXForEncoder)

    return RenderReport(
      layersDrawn = drawableLayers,
      compositedTexture = currentInputTex,
      usedNativeCompositor = usedNativeCompositor,
      failure = composeFailure,
      glErrors = frameGlErrors.toList() + drainGlErrors(),
      glErrorDetail = frameGlErrorDetail,
      effectPassFailure = effectPassFailure,
      mainTextureFailed = mainPassFailed || mainInputMissing,
      blitFailed = blitFailed
    )
  }

  /**
   * What one [render] call actually put on the destination surface. The exporter needs this: a frame
   * with no picture at all is *black*, and every encoder-side statistic (timestamps, sample sizes,
   * EOS) still looks perfect, so black output is invisible without it.
   *
   * @property layersDrawn how many layers carried a real texture into the composition
   * @property compositedTexture the texture that was blitted to the surface; <= 0 means nothing was
   * @property usedNativeCompositor whether the native C++ compositor produced this frame
   * @property failure why the first composition attempt had to be redone, if it did
   * @property glErrors GL errors raised during this frame (diagnostics; empty when clean)
   * @property glErrorDetail GL state snapshot of the first failing draw (site, thread, EGL context,
   *   framebuffer binding/completeness, texture target/id, program link/validate status)
   * @property effectPassFailure why a post-process effect pass was skipped, if one was. The skipped
   *   pass keeps the composed frame (identity fallback) instead of swapping in its cleared black
   *   output - the report carries the evidence that the picture is the UN-EFFECTED one, so callers
   *   (export validator, preview diagnostics) can tell "effect draw failed" apart from a clean frame.
   * @property mainTextureFailed the main clip's OES→2D conversion raised a GL error and returned 0
   *   (its black-frame gate): the frame has no real video input this frame and must not be counted
   *   as a presented picture even when overlay/text layers did draw.
   * @property blitFailed the final blit to the destination surface failed or was skipped: the
   *   surface keeps its cleared (opaque black) content and the frame must not be counted as
   *   presented even though `compositedTexture` names a real texture.
   */
  data class RenderReport(
    val layersDrawn: Int,
    val compositedTexture: Int,
    val usedNativeCompositor: Boolean,
    val failure: String? = null,
    val glErrors: List<Int> = emptyList(),
    val glErrorDetail: String? = null,
    val effectPassFailure: String? = null,
    val mainTextureFailed: Boolean = false,
    val blitFailed: Boolean = false
  ) {
    /**
     * True when the frame carries no picture: the destination keeps its cleared (black) content.
     * The main-pass and blit failures count here too — a frame whose video input or whose final
     * draw failed is exactly as empty to the viewer as a frame that drew nothing at all.
     */
    val drewNothing: Boolean get() = layersDrawn <= 0 || compositedTexture <= 0 ||
      mainTextureFailed || blitFailed

    fun describe(): String = buildString {
      append("layers=$layersDrawn texture=$compositedTexture compositor=")
      append(if (usedNativeCompositor) "native" else "kotlin")
      failure?.let { append(" failure=\"").append(it).append('"') }
      if (glErrors.isNotEmpty()) {
        append(" glErrors=").append(glErrors.joinToString(prefix = "[", postfix = "]") { "0x${Integer.toHexString(it)}" })
      }
      glErrorDetail?.let { append(" glErrorDetail={").append(it).append('}') }
      effectPassFailure?.let { append(" effectPassFailure={").append(it).append('}') }
      if (mainTextureFailed) append(" mainTextureFailed=true")
      if (blitFailed) append(" blitFailed=true")
    }
  }

  /**
   * Prepares the picture a chroma key composites over: a decoded image (decoded once and cached) or, for a
   * background video, the frame the host decoded for this timeline position. Leaves the texture id at 0 when
   * the key draws over transparency or a solid colour, so the shader falls back to those modes.
   *
   * Must run on the GL thread, before the keyed layers are drawn.
   */
  private fun prepareChromaBackground(
    settings: ChromaKeySettings?,
    frame: ChromaBackgroundFrame?,
    viewportWidth: Int,
    viewportHeight: Int,
    cacheKey: String?
  ) {
    val sameBackground = cacheKey != null && cacheKey == chromaBackgroundCacheKey
    val previousTextureId = if (sameBackground) chromaBackgroundTextureId else 0
    val previousFitX = chromaBackgroundFit[0]
    val previousFitY = chromaBackgroundFit[1]
    chromaBackgroundCacheKey = cacheKey
    chromaBackgroundTextureId = 0
    chromaBackgroundFit[0] = 1f
    chromaBackgroundFit[1] = 1f
    if (settings == null || !settings.enabled) return
    if (!ChromaKeyResolver.usesBackgroundMedia(settings)) return

    if (settings.backgroundType == ChromaKeyResolver.BACKGROUND_VIDEO) {
      val decoded = frame
      if (decoded == null || decoded.textureId <= 0) {
        // Transient background-video decode failure: HOLD the frame prepared for the previous
        // output frame instead of keying the subject over transparency (which the encoder then
        // flattens onto black). The preview shows the same held picture while its decoder catches
        // up, so this keeps preview and export in step instead of flashing a black background.
        if (previousTextureId > 0) {
          chromaBackgroundTextureId = previousTextureId
          chromaBackgroundFit[0] = previousFitX
          chromaBackgroundFit[1] = previousFitY
        }
        return
      }
      // The keyer samples one 2D texture, so a decoded video frame is normalised into a viewport-sized 2D
      // texture here - aspect-correct ("cover"), with the decoder's texture matrix applied. The result is
      // already framed for the screen, so the shader must not crop it again.
      val prepared = videoFrameTo2D(decoded, viewportWidth, viewportHeight)
      if (prepared <= 0) {
        if (previousTextureId > 0) {
          chromaBackgroundTextureId = previousTextureId
          chromaBackgroundFit[0] = previousFitX
          chromaBackgroundFit[1] = previousFitY
        }
        return
      }
      chromaBackgroundTextureId = prepared
      chromaBackgroundFit[0] = 1f
      chromaBackgroundFit[1] = 1f
      return
    }

    var textureId = 0
    var bgWidth = 0
    var bgHeight = 0
    if (frame != null && frame.textureId > 0) {
      // The caller already decoded and uploaded the image (preview image loader / export pre-loader);
      // reuse that texture instead of decoding the same file a second time.
      textureId = frame.textureId
      bgWidth = frame.width
      bgHeight = frame.height
    } else {
      val uri = settings.backgroundUri?.trim().orEmpty()
      if (uri.isEmpty()) return
      val cached = chromaBackgroundTexture(uri) ?: return
      textureId = cached.texId
      bgWidth = cached.width
      bgHeight = cached.height
    }

    if (textureId <= 0) return
    chromaBackgroundTextureId = textureId
    val fit = ChromaKeyResolver.coverFit(bgWidth, bgHeight, viewportWidth, viewportHeight)
    chromaBackgroundFit[0] = fit[0]
    chromaBackgroundFit[1] = fit[1]
  }

  /** Decoded + uploaded chroma background image for [uri]; Android rejects unknown schemes without throwing. */
  private fun chromaBackgroundTexture(uri: String): CachedTexture? {
    chromaBackgroundBitmaps[uri]?.let {
      it.lastFrameUsed = currentFrameCounter
      return it
    }
    // The export pre-loader uploads every chroma-key background image under its plain URI key
    // (AsyncFramePipelineEngine image pre-load -> uploadImageTexture). Reuse that already-decoded,
    // export-sized texture instead of decoding the FULL-SIZE bitmap again on the GL thread - the
    // second decode was both wasted work and an OOM risk on the render thread for large photos.
    imageTextureCache[uri]?.let { return it }
    val bitmap = try {
      val parsed = android.net.Uri.parse(uri)
      // Bound the decode (16-agent memory audit): this ran a FULL-resolution
      // BitmapFactory.decodeStream on the GL thread - a 12 MP photo was a 48 MB Java bitmap +
      // a 48 MB GPU texture, twice per distinct background, decoded ON THE RENDER THREAD. Cap
      // the edge like the preview image loader (MAX_IMAGE_EDGE) and decode EXIF-upright so a
      // portrait background photo matches what the player path shows.
      val boundsOpts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
      val boundsStream = when (parsed.scheme?.lowercase()) {
        "file" -> java.io.File(parsed.path ?: return null).inputStream()
        "content", "android.resource" -> context.contentResolver.openInputStream(parsed) ?: return null
        null, "" -> java.io.File(uri).inputStream()
        else -> context.contentResolver.openInputStream(parsed) ?: return null
      }
      boundsStream.use { android.graphics.BitmapFactory.decodeStream(it, null, boundsOpts) }
      var sample = 1
      while (maxOf(boundsOpts.outWidth, boundsOpts.outHeight) / (sample * 2) >= MAX_IMAGE_EDGE) sample *= 2
      val decodeOpts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
      // Open the decode stream AFTER the bounds pass (the early returns above used to leak the
      // first stream). The nested use keeps the stream OPEN while BitmapFactory reads it: the
      // previous `stream.use { BufferedInputStream(it) }` closed the underlying stream and
      // returned a wrapper over it, so decodeStream always hit "Stream Closed" and this GL-side
      // fallback could never produce a bitmap (silent missing chroma background).
      val stream = when (parsed.scheme?.lowercase()) {
        "file" -> java.io.File(parsed.path ?: return null).inputStream()
        "content", "android.resource" -> context.contentResolver.openInputStream(parsed) ?: return null
        null, "" -> java.io.File(uri).inputStream()
        else -> context.contentResolver.openInputStream(parsed) ?: return null
      }
      stream.use { s ->
        java.io.BufferedInputStream(s).use { buffered ->
          android.graphics.BitmapFactory.decodeStream(buffered, null, decodeOpts)
        }
      }
    } catch (t: Throwable) {
      Log.w(TAG, "Chroma background image could not be decoded: $uri", t)
      null
    } ?: return null
    val upright = runCatching {
      com.example.engine.media.ExifOrientation.toUpright(context, android.net.Uri.parse(uri), bitmap)
    }.getOrDefault(bitmap)
    val w = upright.width
    val h = upright.height
    val generation = upright.generationId
    val texId = uploadImageTexture("chroma_bg:$uri", upright)
    upright.recycle()
    if (texId <= 0) return null
    val entry = CachedTexture(texId, w, h, generation, currentFrameCounter)
    chromaBackgroundBitmaps[uri] = entry
    return entry
  }

  /**
   * The imported background of a background-removal clip for THIS frame, or [CutoutBackground.NONE].
   *
   * Images are decoded and cached by the compositor itself ([chromaBackgroundTexture] - the same
   * cache the chroma key uses, so the same picture is never uploaded twice). Videos arrive already
   * decoded by the caller ([cutoutBackgroundFrame]) and are normalised into their own FBO.
   */
  private fun resolveCutoutBackground(
    params: BgRemoveParams?,
    videoFrame: ChromaBackgroundFrame?,
    viewportWidth: Int,
    viewportHeight: Int
  ): CutoutBackground {
    if (!BgRemoveResolver.usesMedia(params)) return CutoutBackground.NONE
    val p = params!!
    return if (p.mode == BgRemoveParams.MODE_VIDEO) {
      val decoded = videoFrame ?: return CutoutBackground.NONE
      if (decoded.textureId <= 0) return CutoutBackground.NONE
      val tex = videoFrameTo2D(decoded, viewportWidth, viewportHeight, fboCutoutBackground)
      if (tex <= 0) CutoutBackground.NONE
      // The 2D normalisation already applied the cover fit, so the shader must not fit again
      // (only the user's own zoom / offset / rotation apply).
      else CutoutBackground(tex, 0, 0)
    } else {
      val uri = p.bgUri?.trim().orEmpty()
      if (uri.isEmpty()) return CutoutBackground.NONE
      val cached = chromaBackgroundTexture(uri) ?: return CutoutBackground.NONE
      CutoutBackground(cached.texId, cached.width, cached.height)
    }
  }

  /** A resolved imported background picture for the cutout pass. */
  private class CutoutBackground(val textureId: Int, val width: Int, val height: Int) {
    companion object {
      val NONE = CutoutBackground(0, 0, 0)
    }
  }

  /**
   * Normalises a decoded video frame into the viewport-sized 2D texture the keyer samples: the decoder's
   * texture matrix is applied, and the picture is scaled to *cover* the frame without distortion.
   *
   * @return the 2D texture id, or 0 when no shader program is available (the caller then keys to
   *   transparency rather than binding an OES texture to a `sampler2D`).
   */
  private fun videoFrameTo2D(
    decoded: ChromaBackgroundFrame,
    viewportWidth: Int,
    viewportHeight: Int,
    target: GlFramebuffer = fboChromaBackground
  ): Int {
    // The destination is 2D, but the sampler must match the source: OES frames need programOes.
    val program = if (decoded.isOes) programOes else program2D
    if (program == 0) return 0
    target.setup(viewportWidth, viewportHeight)
    target.bind()
    GLES20.glViewport(0, 0, viewportWidth, viewportHeight)
    GLES20.glClearColor(0f, 0f, 0f, 0f)
    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
    GLES20.glUseProgram(program)

    // Cover fit: enlarge the picture until it fills the frame (the same rule the image background uses,
    // applied to the geometry because this pass bakes the background into screen space). A rotated frame
    // swaps which screen axis the picture's own axes map to, exactly like the clip layer matrices do.
    val rotation = ((decoded.rotationDegrees % 360) + 360) % 360
    val isTransposed = rotation == 90 || rotation == 270
    val displayW = if (isTransposed) decoded.height else decoded.width
    val displayH = if (isTransposed) decoded.width else decoded.height
    val fit = ChromaKeyResolver.coverFit(displayW, displayH, viewportWidth, viewportHeight)
    val fitX = 1f / fit[0].coerceAtLeast(0.05f)
    val fitY = 1f / fit[1].coerceAtLeast(0.05f)
    val scaleX = if (isTransposed) fitY else fitX
    val scaleY = if (isTransposed) fitX else fitY
    Matrix.setIdentityM(mvpMatrix, 0)
    if (rotation != 0) {
      Matrix.rotateM(
        mvpMatrix,
        0,
        com.example.engine.export.ExportOrientationPolicy.glRotationDegrees(rotation.toFloat()),
        0f,
        0f,
        1f
      )
    }
    Matrix.scaleM(mvpMatrix, 0, scaleX, scaleY, 1f)
    if (decoded.texMatrix != null) {
      System.arraycopy(decoded.texMatrix, 0, texMatrix, 0, 16)
    } else {
      Matrix.setIdentityM(texMatrix, 0)
    }
    bindCommonUniforms(
      program = program,
      textureId = decoded.textureId,
      isOes = decoded.isOes,
      opacity = 1f,
      adjustments = VideoAdjustments(),
      filter = FilterSettings(),
      chromaKey = ChromaKeySettings(),
      viewportWidth = viewportWidth,
      viewportHeight = viewportHeight
    )
    drawQuad(program)
    checkDrawErrors(
      site = "chromaBackgroundTo2D",
      program = program,
      textureTarget = if (decoded.isOes) GLES11Ext.GL_TEXTURE_EXTERNAL_OES else GLES20.GL_TEXTURE_2D,
      textureId = decoded.textureId
    )
    fboChromaBackground.unbind()
    return target.getTextureId()
  }

  /**
   * Kotlin/OpenGL compositor for [layers]. @return false when nothing could be drawn (no shader
   * program, or no drawable layer), so the caller does not present the cleared - black - buffer as
   * if it were a composed frame.
   */
  private fun renderNativeLayersKotlin(
    layers: List<NativeLayer>,
    viewportWidth: Int,
    viewportHeight: Int
  ): Boolean {
    if (layers.isEmpty() || program2D == 0) return false
    GLES20.glUseProgram(program2D)
    // Pending errors from the frame's earlier stages are not this batch's failures: drain first so
    // the post-batch clean check below is attributable to the compositor's own draws.
    drainGlErrors()
    val errorsBefore = frameGlErrors.size

    val uniforms = ProgramUniformCache.forProgram(program2D)
    val uMVPMatrixHandle = uniforms.location("uMVPMatrix")
    val uTexMatrixHandle = uniforms.location("uTexMatrix")
    val uTextureHandle = uniforms.location("uTexture")
    val uOpacityHandle = uniforms.location("uOpacity")
    val uBrightnessHandle = uniforms.location("uBrightness")
    val uContrastHandle = uniforms.location("uContrast")
    val uSaturationHandle = uniforms.location("uSaturation")
    val uExposureHandle = uniforms.location("uExposure")
    val uTemperatureHandle = uniforms.location("uTemperature")
    val uTintHandle = uniforms.location("uTint")
    val uHighlightsHandle = uniforms.location("uHighlights")
    val uShadowsHandle = uniforms.location("uShadows")
    val uVignetteHandle = uniforms.location("uVignette")
    val uGrainHandle = uniforms.location("uGrain")
    val uSharpnessHandle = uniforms.location("uSharpness")
    val uClarityResetHandle = uniforms.location("uClarity")
    val uTexelSizeHandle = uniforms.location("uTexelSize")
    val uChromaEnabledHandle = uniforms.location("uChromaEnabled")
    val uBlurHandle = uniforms.location("uBlur")
    val uEffectParamHandle = uniforms.location("uEffectParam")
    val uCropClipEnabledHandle = uniforms.location("uCropClipEnabled")
    val uCropFrameInverseHandle = uniforms.location("uCropFrameInverseMatrix")
    val uCropClipViewportHandle = uniforms.location("uCropClipViewport")
    val uCropWindowEnabledHandle = uniforms.location("uCropWindowEnabled")
    val uCropWindowInsetsHandle = uniforms.location("uCropWindowInsets")

    if (uBrightnessHandle >= 0) GLES20.glUniform1f(uBrightnessHandle, 0f)
    if (uContrastHandle >= 0) GLES20.glUniform1f(uContrastHandle, 1f)
    if (uSaturationHandle >= 0) GLES20.glUniform1f(uSaturationHandle, 1f)
    if (uExposureHandle >= 0) GLES20.glUniform1f(uExposureHandle, 0f)
    if (uTemperatureHandle >= 0) GLES20.glUniform1f(uTemperatureHandle, 0f)
    if (uTintHandle >= 0) GLES20.glUniform1f(uTintHandle, 0f)
    if (uHighlightsHandle >= 0) GLES20.glUniform1f(uHighlightsHandle, 0f)
    if (uShadowsHandle >= 0) GLES20.glUniform1f(uShadowsHandle, 0f)
    if (uVignetteHandle >= 0) GLES20.glUniform1f(uVignetteHandle, 0f)
    if (uGrainHandle >= 0) GLES20.glUniform1f(uGrainHandle, 0f)
    if (uSharpnessHandle >= 0) GLES20.glUniform1f(uSharpnessHandle, 0f)
    if (uClarityResetHandle >= 0) GLES20.glUniform1f(uClarityResetHandle, 0f)
    if (uTexelSizeHandle >= 0) GLES20.glUniform2f(uTexelSizeHandle, 1.0f / max(1, viewportWidth), 1.0f / max(1, viewportHeight))
    if (uChromaEnabledHandle >= 0) GLES20.glUniform1i(uChromaEnabledHandle, 0)
    // This variant declares `uChromaBgTex` too. Assignment is unconditional (see
    // bindCommonUniforms): an unwritten sampler uniform defaults to unit 0, the unit this batch
    // binds every layer's texture to, and two samplers of different types on one unit is the
    // GL_INVALID_OPERATION (0x502) that blacked out the exports.
    uniforms.location("uChromaBgTex")
      .let { if (it >= 0) GLES20.glUniform1i(it, GpuTextureUnits.CHROMA_BG) }
    bindMaskUniforms(program2D, null)
    if (uBlurHandle >= 0) GLES20.glUniform1f(uBlurHandle, 0f)
    uniforms.location("uMotionVec").let { if (it >= 0) GLES20.glUniform2f(it, 0f, 0f) }
    if (uEffectParamHandle >= 0) GLES20.glUniform1f(uEffectParamHandle, 0f)

    val sortedLayers = layers.filter { it.isVisible && it.textureId > 0 }.sortedBy { it.zOrder }
    val uPremultiplyHandle = uniforms.location("uPremultiply")
    // Fix #1 (REMOVE_BG_OVERLAY_AUDIT_2026-11-18.md, defect P1): per-layer flag that lets an
    // overlay cutout's matte alpha through the program2D "video frames arrive with A=0" override.
    val uPreserveAlphaHandle = uniforms.location("uPreserveAlpha")
    if (uCropClipViewportHandle >= 0) {
      GLES20.glUniform2f(uCropClipViewportHandle, viewportWidth.toFloat(), viewportHeight.toFloat())
    }
    if (uCropClipEnabledHandle >= 0) GLES20.glUniform1f(uCropClipEnabledHandle, 0f)
    if (uCropWindowEnabledHandle >= 0) GLES20.glUniform1f(uCropWindowEnabledHandle, 0f)

    for (layer in sortedLayers) {
      // Always blend. Disabling blend on the first video layer wrote its RGB even when the
      // texture alpha was a fade, so a transparent clip still painted at full strength.
      GLES20.glEnable(GLES20.GL_BLEND)
      run {
        when (layer.blendMode) {
          NativeBlendMode.ADDITIVE -> GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE)
          NativeBlendMode.MULTIPLY -> GLES20.glBlendFunc(GLES20.GL_DST_COLOR, GLES20.GL_ONE_MINUS_SRC_ALPHA)
          NativeBlendMode.SCREEN -> GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_COLOR)
          NativeBlendMode.PREMULTIPLIED -> GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
          else -> {
            if (layer.type == NativeLayerType.TEXT || layer.type == NativeLayerType.IMAGE_STICKER) {
              GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            } else {
              GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            }
          }
        }
      }
      if (uPremultiplyHandle >= 0) {
        val premul = layer.blendMode == NativeBlendMode.PREMULTIPLIED ||
          layer.type == NativeLayerType.TEXT || layer.type == NativeLayerType.IMAGE_STICKER
        GLES20.glUniform1f(uPremultiplyHandle, if (premul) 1f else 0f)
      }
      // Fix #1: only let the cutout's alpha through when the layer explicitly requests it; the
      // default (0) keeps the historical "video frames arrive with A=0" override intact.
      if (uPreserveAlphaHandle >= 0) {
        GLES20.glUniform1f(uPreserveAlphaHandle, if (layer.preserveAlpha) 1f else 0f)
      }
      val cropClipInverse = layer.cropClipFrameInverseMatrix
        ?.takeIf { it.size >= 9 }
      if (cropClipInverse != null && uCropClipEnabledHandle >= 0 && uCropFrameInverseHandle >= 0) {
        GLES20.glUniformMatrix3fv(uCropFrameInverseHandle, 1, false, cropClipInverse, 0)
        GLES20.glUniform1f(uCropClipEnabledHandle, 1f)
      } else if (uCropClipEnabledHandle >= 0) {
        GLES20.glUniform1f(uCropClipEnabledHandle, 0f)
      }
      val cropInsets = layer.cropSourceInsets?.takeIf { it.size >= 4 }
      if (cropInsets != null && uCropWindowEnabledHandle >= 0 && uCropWindowInsetsHandle >= 0) {
        GLES20.glUniform4fv(uCropWindowInsetsHandle, 1, cropInsets, 0)
        GLES20.glUniform1f(uCropWindowEnabledHandle, 1f)
      } else if (uCropWindowEnabledHandle >= 0) {
        GLES20.glUniform1f(uCropWindowEnabledHandle, 0f)
      }

      val mMatrix = FloatArray(16)
      if (layer.useCustomMatrix && layer.transformMatrix != null) {
        System.arraycopy(layer.transformMatrix, 0, mMatrix, 0, 16)
      } else {
        Matrix.setIdentityM(mMatrix, 0)
        Matrix.translateM(mMatrix, 0, layer.posX, -layer.posY, 0f)
        Matrix.rotateM(mMatrix, 0, -layer.rotation, 0f, 0f, 1f)
        Matrix.scaleM(mMatrix, 0, layer.scaleX, layer.scaleY, 1f)
      }
      GLES20.glUniformMatrix4fv(uMVPMatrixHandle, 1, false, mMatrix, 0)

      val tMatrix = FloatArray(16)
      Matrix.setIdentityM(tMatrix, 0)
      if (layer.uOffset != 0f || layer.vOffset != 0f || layer.uScale != 1f || layer.vScale != 1f) {
        Matrix.translateM(tMatrix, 0, layer.uOffset, layer.vOffset, 0f)
        Matrix.scaleM(tMatrix, 0, layer.uScale, layer.vScale, 1f)
      }
      GLES20.glUniformMatrix4fv(uTexMatrixHandle, 1, false, tMatrix, 0)

      GLES20.glUniform1f(uOpacityHandle, layer.opacity.coerceIn(0f, 1f))

      GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
      GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, layer.textureId)
      GLES20.glUniform1i(uTextureHandle, 0)

      drawQuad(program2D)
      checkDrawErrors("kotlinCompositorLayer", program2D, GLES20.GL_TEXTURE_2D, layer.textureId)
    }

    if (uCropClipEnabledHandle >= 0) GLES20.glUniform1f(uCropClipEnabledHandle, 0f)
    if (uCropWindowEnabledHandle >= 0) GLES20.glUniform1f(uCropWindowEnabledHandle, 0f)
    GLES20.glDisable(GLES20.GL_BLEND)
    // "Had layers" is not "drew clean": a batch whose draws failed (the historically-proven 0x502
    // sampler conflict, a missing program, a driver refusal) leaves fboA at its CLEARED colour —
    // returning true adopted that black texture as the composed picture while the frame still
    // counted as presented (the same silent-black class the main pass and the effect pass were
    // already gated against). The caller reports 0 + a failure reason instead, so the preview
    // refuses to present the frame and the engine's watchdogs recover through the player path.
    val drewClean = frameGlErrors.size == errorsBefore
    return sortedLayers.isNotEmpty() && drewClean
  }

  /**
   * Effects that should hit [targetClipId]: project-wide adjustment layers (no target) plus
   * looks aimed at that clip. Intensity is the keyframed value from the composed frame.
   */
  private fun effectClipsFor(frame: ComposedFrame, targetClipId: String?): List<com.example.domain.model.EffectClip> =
    frame.activeEffects
      .filter { it.clip.targetClipId == null || it.clip.targetClipId == targetClipId }
      .map { it.clip.copy(intensity = it.intensity) }

  private fun hasBodyPoseForTarget(frame: ComposedFrame, clipId: String, blocking: Boolean): Boolean {
    if (BodyEffectsDraftRegistry.suppressesFor(clipId, blocking)) return false
    if (frame.activeEffects.any {
        it.clip.targetClipId == clipId &&
          MasterEffectRegistry.poseOverlayForType(it.effectType) != null
      }) return true
    return !blocking && BodyEffectsDraftRegistry.draftFor(clipId, blocking = false)
      ?.definition?.poseOverlay != null
  }

  /** Applies a mask to a sticker/shape texture without sharing its output FBO with another layer. */
  private fun applyRasterBodyMask(
    clipId: String,
    frame: ComposedFrame,
    srcTex: Int,
    width: Int,
    height: Int,
    blocking: Boolean,
  ): Int {
    if (srcTex <= 0) return srcTex
    val params = bodyMaskParamsFor(clipId, frame, blocking) ?: return srcTex
    val stage = rasterBodyMaskStages.getOrPut(clipId) { BodyMaskFxStage() }
    return stage.apply(
      clipId = clipId,
      params = params,
      srcTex = srcTex,
      width = width,
      height = height,
      maskStage = subjectCutoutStage,
      frameKeyUs = frame.timelinePosMs * 1000L,
      blocking = blocking,
    )
  }

  /**
   * The mask-FX body params for [clipId] this frame: the panel's draft wins in the preview
   * (drafts never reach export — see [BodyEffectsDraftRegistry]); otherwise the committed
   * EffectClip targeting the active clip supplies mode / colour / keyframed intensity.
   */
  private fun bodyMaskParamsFor(clipId: String?, frame: ComposedFrame, blocking: Boolean): BodyMaskFxStage.Params? {
    if (clipId == null || BodyEffectsDraftRegistry.suppressesFor(clipId, blocking)) return null
    val sticker = frame.activeStickers.firstOrNull { it.clip.id == clipId }?.clip
    val isShape = frame.activeShapes.any { it.id == clipId }
    val isRasterLayer = sticker != null || isShape
    val isCharacterSticker = sticker?.let {
      it.elementCategory?.equals("characters", ignoreCase = true) == true ||
        it.elementId?.startsWith("characters_", ignoreCase = true) == true ||
        it.category?.equals("characters", ignoreCase = true) == true
    } == true
    // Geometric shapes and generic sprites have no person segmenter to wait for: their real alpha
    // is the content mask. Character sprites try person segmentation first, then use alpha.
    val useSourceAlpha = isRasterLayer && !isCharacterSticker
    val allowSourceAlphaFallback = isRasterLayer
    BodyEffectsDraftRegistry.draftFor(clipId, blocking)?.let { draft ->
      val mode = draft.definition.maskMode ?: return null
      // The draft's selection epoch flows into the stage so a RE-TAP of the same preset
      // re-arms its 3-strike GL latch (the epoch advances on every user selection).
      return BodyMaskFxStage.Params(
        mode, draft.colorArgb ?: draft.definition.defaultColorArgb, draft.intensity,
        selectionEpoch = BodyEffectsDraftRegistry.selectionEpoch,
        useSourceAlpha = useSourceAlpha,
        allowSourceAlphaFallback = allowSourceAlphaFallback,
        sourcePremultiplied = isRasterLayer,
      )
    }
    val isMainClip = clipId == frame.activeClip?.id
    val composed = frame.activeEffects.firstOrNull {
      (it.clip.targetClipId == clipId || (isMainClip && it.clip.targetClipId == null)) &&
        MasterEffectRegistry.maskModeForType(it.effectType) != null
    } ?: return null
    val mode = MasterEffectRegistry.maskModeForType(composed.effectType) ?: return null
    val def = MasterEffectRegistry.bodyEffects.firstOrNull { it.effectType == composed.effectType } ?: return null
    return BodyMaskFxStage.Params(
      mode, composed.clip.colorArgb ?: def.defaultColorArgb, composed.intensity,
      useSourceAlpha = useSourceAlpha,
      allowSourceAlphaFallback = allowSourceAlphaFallback,
      sourcePremultiplied = isRasterLayer,
    )
  }

  /**
   * Gathers pose-canvas draws independently for every visual layer. A target with no pose effect
   * returns before asking the tracker, so ordinary frames do not pay for detection. The placement
   * supplied by the caller is the transform of that layer's source texture, not the main clip's.
   */
  private fun buildBodyPoseDraws(
    frame: ComposedFrame,
    targets: List<BodyPoseTarget>,
    blocking: Boolean,
  ): Map<String, List<BodyPoseCanvasStage.Draw>> {
    val source = BodyWarpRegistry.poseSource ?: return emptyMap()
    val spec = com.example.engine.effects.master.BodyPoseOverlaySpec
    val result = mutableMapOf<String, List<BodyPoseCanvasStage.Draw>>()
    for (target in targets) {
      if (BodyEffectsDraftRegistry.suppressesFor(target.id, blocking)) continue
      val draft = BodyEffectsDraftRegistry.draftFor(target.id, blocking)
      val requests = mutableListOf<Triple<com.example.engine.effects.master.BodyPoseOverlayKind, Long, Float>>()
      if (draft?.definition?.poseOverlay != null) {
        requests += Triple(
          draft.definition.poseOverlay!!,
          draft.colorArgb ?: draft.definition.defaultColorArgb,
          draft.intensity,
        )
      } else if (draft == null) {
        frame.activeEffects.forEach { composed ->
          val targeted = composed.clip.targetClipId == target.id ||
            (target.includeProjectWideEffects && composed.clip.targetClipId == null)
          if (!targeted) return@forEach
          val kind = MasterEffectRegistry.poseOverlayForType(composed.effectType) ?: return@forEach
          val definition = MasterEffectRegistry.bodyEffects.firstOrNull { it.effectType == composed.effectType }
            ?: return@forEach
          requests += Triple(kind, composed.clip.colorArgb ?: definition.defaultColorArgb, composed.intensity)
        }
      }
      if (requests.isEmpty()) continue
      val draws = ArrayList<BodyPoseCanvasStage.Draw>(requests.size)
      for ((kind, colorArgb, intensity) in requests) {
        val pose = source.poseAt(target.id, target.sourceTimeUs, blocking) ?: continue
        val confidenceGate = spec.confidenceGate(kind, pose) ?: continue
        draws += BodyPoseCanvasStage.Draw(
          kind = kind,
          colorArgb = colorArgb,
          intensity = intensity,
          pose = pose,
          history = source.poseHistory(target.id, spec.TRAIL_WINDOW_US * 2),
          nowUs = target.sourceTimeUs,
          placement = target.placement,
          confidenceGate = confidenceGate,
        )
      }
      if (draws.isNotEmpty()) result[target.id] = draws
    }
    return result
  }

  /** Pre-multiplies the clip-local crop affine in physical-pixel coordinates, converted to NDC. */
  private fun appendCropMatrix(
    matrix: FloatArray,
    crop: CropSettings,
    viewportWidth: Int,
    viewportHeight: Int,
    baseHalfWidthPx: Float,
    baseHalfHeightPx: Float,
    currentHalfWidthPx: Float,
    currentHalfHeightPx: Float,
    targetHalfWidthPx: Float,
    targetHalfHeightPx: Float
  ) {
    val transform = CropRenderTransformResolver.resolve(
      crop = crop,
      baseHalfWidthPx = baseHalfWidthPx,
      baseHalfHeightPx = baseHalfHeightPx,
      currentHalfWidthPx = currentHalfWidthPx,
      currentHalfHeightPx = currentHalfHeightPx,
      targetHalfWidthPx = targetHalfWidthPx,
      targetHalfHeightPx = targetHalfHeightPx
    ) ?: return
    val radians = Math.toRadians(transform.rotationDegrees.toDouble())
    val c = kotlin.math.cos(radians).toFloat()
    val s = kotlin.math.sin(radians).toFloat()
    val flipX = if (transform.flipHorizontal) -1f else 1f
    val flipY = if (transform.flipVertical) -1f else 1f
    val aspectX = viewportWidth.toFloat() / viewportHeight.coerceAtLeast(1)
    val aspectY = viewportHeight.toFloat() / viewportWidth.coerceAtLeast(1)

    Matrix.setIdentityM(cropMatrix, 0)
    // Pixel-space clockwise rotation mapped into the non-square NDC viewport. OpenGL's y axis is
    // up, while CropSettings uses screen-space clockwise-positive degrees.
    cropMatrix[0] = transform.zoom * c * flipX
    cropMatrix[1] = -transform.zoom * s * aspectX * flipX
    cropMatrix[4] = transform.zoom * s * aspectY * flipY
    cropMatrix[5] = transform.zoom * c * flipY
    cropMatrix[12] = transform.translationX * 2f / viewportWidth.coerceAtLeast(1)
    cropMatrix[13] = -transform.translationY * 2f / viewportHeight.coerceAtLeast(1)
    Matrix.multiplyMM(cropMatrixScratch, 0, matrix, 0, cropMatrix, 0)
    System.arraycopy(cropMatrixScratch, 0, matrix, 0, 16)
  }

  private fun processMainVideoTo2D(
    frame: ComposedFrame,
    textureId: Int,
    isOes: Boolean,
    customTexMatrix: FloatArray?,
    viewportWidth: Int,
    viewportHeight: Int,
    adjustments: VideoAdjustments,
    filter: FilterSettings,
    chromaKey: ChromaKeySettings,
    effectColorMatrix: android.graphics.ColorMatrix? = null,
    targetFbo: GlFramebuffer = fboMain2D,
    includeCropDrafts: Boolean = false
  ): Int {
    targetFbo.setup(viewportWidth, viewportHeight)
    targetFbo.bind()

    GLES20.glViewport(0, 0, viewportWidth, viewportHeight)
    GLES20.glClearColor(0.0f, 0.0f, 0.0f, 0.0f)
    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
    // Pending GL errors from the stages above (face/body warp, mask readbacks) must NOT be
    // attributed to THIS pass: the post-draw check below is the black-frame gate, so the queue
    // starts clean here (the same attribution rule BodyMaskFxStage.apply enforces).
    drainGlErrors()
    val clip = frame.activeClip
    // Warp stabilizer: screen-space correction (cancels measured camera shake) + zoom that hides the borders.
    val stabData = com.example.engine.ai.tracking.StabilizeCodec.decode(clip?.stabilize)
    val stabCorr = stabData?.let {
      com.example.engine.ai.tracking.StabilizeCodec.sample(it, frame.clipSourcePosMs * 1000L)
    }
    // Curved (per-row) rolling-shutter correction needs the subdivided-mesh program; otherwise the plain one.
    val rowProgram = if (isOes) programStabOes else programStab2D
    val useRowWarp = stabCorr != null && rowProgram > 0 &&
      com.example.engine.ai.tracking.StabilizeCodec.hasRowWarp(stabCorr)
    val program = when {
      useRowWarp -> rowProgram
      isOes -> programOes
      else -> program2D
    }
    GLES20.glUseProgram(program)
    // Cached uniform locations for this program (see ProgramUniformCache). One driver lookup
    // per name per program lifetime; the per-frame loop below reuses plain Int reads.
    val uniforms = ProgramUniformCache.forProgram(program)

    Matrix.setIdentityM(mvpMatrix, 0)
    Matrix.setIdentityM(stabOuterMatrix, 0)
    var rowQuadX = 0f
    var rowQuadY = 0f
    if (stabData != null && stabCorr != null) {
      val c = stabCorr
      val z = stabData.zoom * c.scale.coerceIn(0.8f, 1.25f)
      // With the row warp the shift/rotate is applied after it (in the shader), so it goes to its own matrix.
      val shiftTarget = if (useRowWarp) stabOuterMatrix else mvpMatrix
      Matrix.translateM(shiftTarget, 0, c.dx * 2f, -c.dy * 2f, 0f)
      Matrix.rotateM(shiftTarget, 0, -c.rotationDeg, 0f, 0f, 1f)
      if (useRowWarp) {
        // The warp acts on zoomed screen coordinates: x_screen = z * x_content, so a y^2 term scales by 1/z.
        rowQuadX = c.rsX2 / z
        rowQuadY = c.rsY2 / z
      }
      if (com.example.engine.ai.tracking.StabilizeCodec.hasWarp(c)) {
        // Rolling-shutter skew/stretch + perspective correction (acts on screen coordinates, before shift/rotate).
        com.example.engine.ai.tracking.StabilizeCodec.warpMatrix(c, stabWarpMatrix)
        if (!useRowWarp) {
          Matrix.multiplyMM(stabTmpMatrix, 0, mvpMatrix, 0, stabWarpMatrix, 0)
          System.arraycopy(stabTmpMatrix, 0, mvpMatrix, 0, 16)
        }
      }
      Matrix.scaleM(mvpMatrix, 0, z, z, 1f)
    }
    var keyframeBlur = 0f
    var keyframeEffectParam = 0f
    // On-screen half-extent of the picture (negative = mirrored), recorded for the clip-level matte.
    var fitScreenX = 1f
    var fitScreenY = 1f
    var cropSourceWindow: CropSettings? = null
    // Per-clip Adjust / Video Quality override; project-wide values are the fallback.
    // CompositionLookResolver is the single implementation of that rule, shared with the overlays,
    // the transition sides and the export caller.
    val baseAdjustments = CompositionLookResolver.adjustmentsFor(frame.activeClip, adjustments)
    var finalAdjustments = baseAdjustments
    var finalOpacity = 1.0f

    if (clip != null) {
      val kf = frame.activeClipTransform ?: KeyframeInterpolator.interpolate(clip, frame.timelinePosMs - clip.timelineStartMs)

      val naturalRot = if (isOes) clip.naturalRotation else 0
      val isRawTransposed = (naturalRot == 90 || naturalRot == 270)
      val rawW = if (clip.width > 0) clip.width else viewportWidth
      val rawH = if (clip.height > 0) clip.height else viewportHeight
      val effW = if (isRawTransposed) rawH else rawW
      val effH = if (isRawTransposed) rawW else rawH

      val cachedMain = imageTextureCache.values.find { it.texId == textureId }
      val displayW = cachedMain?.width ?: effW
      val displayH = cachedMain?.height ?: effH
      val displayAspect = displayW.toFloat() / max(1, displayH)
      val vpAspect = viewportWidth.toFloat() / max(1, viewportHeight)

      val screenFitX: Float
      val screenFitY: Float
      if (displayAspect > vpAspect) {
        screenFitX = 1.0f
        screenFitY = vpAspect / displayAspect
      } else {
        screenFitX = displayAspect / vpAspect
        screenFitY = 1.0f
      }
      fitScreenX = screenFitX
      fitScreenY = screenFitY

      val userScaleX = (if (clip.flipHorizontal) -clip.cropScale else clip.cropScale) * kf.scaleX
      val userScaleY = (if (clip.flipVertical) -clip.cropScale else clip.cropScale) * kf.scaleY

      val totalRot = ((naturalRot.toFloat() + clip.rotationDegrees.toFloat() + kf.rotation) % 360f + 360f) % 360f
      val isTransposed = (totalRot == 90f || totalRot == 270f)

      val localScaleX = (if (isTransposed) screenFitY else screenFitX) * userScaleX
      val localScaleY = (if (isTransposed) screenFitX else screenFitY) * userScaleY

      Matrix.translateM(mvpMatrix, 0, clip.cropOffsetX + kf.posX, -(clip.cropOffsetY + kf.posY), 0f)
      val cropSettings = resolvedCropOf(clip, includeDrafts = includeCropDrafts)
      cropSourceWindow = cropSettings?.takeIf { !it.isFullFrame }
      if (cropSettings != null) {
        val baseLocalX = if (isTransposed) screenFitY else screenFitX
        val baseLocalY = if (isTransposed) screenFitX else screenFitY
        val baseHalf = CropRenderTransformResolver.rotatedNdcHalfExtentsInPixels(
          baseLocalX, baseLocalY, totalRot, viewportWidth, viewportHeight
        )
        val currentHalf = CropRenderTransformResolver.rotatedNdcHalfExtentsInPixels(
          localScaleX, localScaleY, totalRot, viewportWidth, viewportHeight
        )
        appendCropMatrix(
          matrix = mvpMatrix,
          crop = cropSettings,
          viewportWidth = viewportWidth,
          viewportHeight = viewportHeight,
          baseHalfWidthPx = baseHalf.first,
          baseHalfHeightPx = baseHalf.second,
          currentHalfWidthPx = currentHalf.first,
          currentHalfHeightPx = currentHalf.second,
          targetHalfWidthPx = viewportWidth * 0.5f,
          targetHalfHeightPx = viewportHeight * 0.5f
        )
      }
      Matrix.rotateM(mvpMatrix, 0, com.example.engine.export.ExportOrientationPolicy.glRotationDegrees(totalRot), 0f, 0f, 1f)
      Matrix.scaleM(mvpMatrix, 0, localScaleX, localScaleY, 1f)
      // Real 3D animation (Advanced Animation panel): perspective rotate/depth via the w-divide.
      if (kf.has3D) {
        com.example.engine.gpu3d.Perspective3D.apply3D(
          mvpMatrix, kf.rotationX, kf.rotationY, kf.depthZ, kf.perspective
        )
      }

      if (clip.motionBlurEnabled) {
        // Real shutter blur: how far the clip moved on screen during the shutter window, expressed in the
        // clip's own texture space so the shader can smear along the actual motion path.
        val relMs = frame.timelinePosMs - clip.timelineStartMs
        val prev = KeyframeInterpolator.interpolate(clip, (relMs - MOTION_BLUR_SHUTTER_MS).coerceAtLeast(0L))
        val wx = kf.posX - prev.posX
        val wy = -(kf.posY - prev.posY)
        val rad = Math.toRadians(totalRot.toDouble())
        val lx = (wx * kotlin.math.cos(rad) - wy * kotlin.math.sin(rad)).toFloat()
        val ly = (wx * kotlin.math.sin(rad) + wy * kotlin.math.cos(rad)).toFloat()
        pendingMotionVecX = (lx / (2f * max(0.05f, kotlin.math.abs(localScaleX)))).coerceIn(-MOTION_BLUR_MAX, MOTION_BLUR_MAX)
        pendingMotionVecY = (ly / (2f * max(0.05f, kotlin.math.abs(localScaleY)))).coerceIn(-MOTION_BLUR_MAX, MOTION_BLUR_MAX)
      }

      finalOpacity *= kf.opacity
      keyframeBlur = kf.blur
      keyframeEffectParam = kf.effectParam
      finalAdjustments = baseAdjustments.copy(
        brightness = (baseAdjustments.brightness + kf.brightness).coerceIn(-1f, 1f),
        contrast = (baseAdjustments.contrast * kf.contrast).coerceAtLeast(0f),
        saturation = (baseAdjustments.saturation * kf.saturation).coerceAtLeast(0f)
      )
    }

    if (frame.activeEffects.isNotEmpty()) {
      val motion = VideoEffectRenderer.calculateMotionTransform(effectClipsFor(frame, clip?.id), frame.timelinePosMs, excludeGpuShaderEffects = true)
      Matrix.scaleM(mvpMatrix, 0, motion.scaleX, motion.scaleY, 1f)
      Matrix.rotateM(mvpMatrix, 0, -motion.rotation, 0f, 0f, 1f)
      Matrix.translateM(mvpMatrix, 0, motion.translationX * 2f, -motion.translationY * 2f, 0f)
      finalOpacity *= motion.alpha
    }

    if (customTexMatrix != null) {
      System.arraycopy(customTexMatrix, 0, texMatrix, 0, 16)
    } else {
      Matrix.setIdentityM(texMatrix, 0)
      if (!isOes) {
        Matrix.translateM(texMatrix, 0, 0f, 1f, 0f)
        Matrix.scaleM(texMatrix, 0, 1f, -1f, 1f)
      }
    }

    var transitionClipStart = -1f
    var transitionClipEnd = -1f
    if (frame.activeTransition != null) {
      val tr = frame.activeTransition
      val p = tr.progress.coerceIn(0f, 1f)
      val incoming = clip?.id == tr.clipAfter.id
      val pose = TransitionPreviewMotion.resolve(tr.type, p, incoming)
      finalOpacity = (finalOpacity * pose.opacity).coerceIn(0f, 1f)
      if (pose.translateX != 0f || pose.translateY != 0f) {
        Matrix.translateM(mvpMatrix, 0, pose.translateX * 2f, -pose.translateY * 2f, 0f)
      }
      if (pose.scale != 1f) {
        Matrix.scaleM(mvpMatrix, 0, pose.scale, pose.scale, 1f)
      }
      if (pose.rotationDeg != 0f) {
        Matrix.rotateM(mvpMatrix, 0, pose.rotationDeg, 0f, 0f, 1f)
      }
      if (pose.extraBlur > 0f) {
        keyframeBlur = (keyframeBlur + pose.extraBlur).coerceIn(0f, 1f)
      }
      if (pose.brightness != 0f || pose.temperature != 0f || pose.flash > 0f) {
        finalAdjustments = finalAdjustments.copy(
          brightness = (finalAdjustments.brightness + pose.brightness + pose.flash * 0.85f).coerceIn(-1f, 1f),
          exposure = (finalAdjustments.exposure + pose.flash * 0.5f).coerceIn(-1f, 1f),
          temperature = (finalAdjustments.temperature + pose.temperature).coerceIn(-1f, 1f)
        )
      }
      if (pose.clipStart != null && pose.clipEnd != null) {
        transitionClipStart = pose.clipStart
        transitionClipEnd = pose.clipEnd
      }
    }

    val effectiveFilter = CompositionLookResolver.filterFor(clip, filter)
    bindCommonUniforms(
      program = program,
      textureId = textureId,
      isOes = isOes,
      opacity = finalOpacity,
      adjustments = finalAdjustments,
      filter = effectiveFilter,
      chromaKey = chromaKey,
      viewportWidth = viewportWidth,
      viewportHeight = viewportHeight,
      blur = keyframeBlur,
      effectParam = keyframeEffectParam,
      effectColorMatrix = effectColorMatrix,
      mask = clip?.let {
        com.example.engine.ai.OverlayTrackCodec.applyToMask(
          it.mask,
          it.motionTrackJson,
          frame.clipSourcePosMs * 1000L
        )
      },
      grainSeed = (frame.clipSourcePosMs % 10000L).toFloat() / 1000f,
      isBaseLayer = true,
      // A still image's letterbox must stay transparent so the project canvas (drawn underneath as
      // its own layer) shows through it. `isOes` is the reliable discriminator: a video always
      // arrives through SurfaceTexture, whose whole frame carries A=0.
      preserveAlpha = !isOes && clip?.isVideo == false
    )

    val uCropWindowEnabledHandle = uniforms.location("uCropWindowEnabled")
    val uCropWindowInsetsHandle = uniforms.location("uCropWindowInsets")
    val mainCrop = cropSourceWindow
    if (mainCrop != null && uCropWindowEnabledHandle >= 0 && uCropWindowInsetsHandle >= 0) {
      GLES20.glUniform4f(
        uCropWindowInsetsHandle,
        mainCrop.left,
        mainCrop.top,
        mainCrop.right,
        mainCrop.bottom
      )
      GLES20.glUniform1f(uCropWindowEnabledHandle, 1f)
    } else if (uCropWindowEnabledHandle >= 0) {
      GLES20.glUniform1f(uCropWindowEnabledHandle, 0f)
    }

    val scissorTransition = transitionClipStart >= 0f && transitionClipEnd > transitionClipStart
    if (scissorTransition) {
      val x = (transitionClipStart * viewportWidth).toInt().coerceIn(0, viewportWidth)
      val right = (transitionClipEnd * viewportWidth).toInt().coerceIn(0, viewportWidth)
      GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
      GLES20.glScissor(x, 0, (right - x).coerceAtLeast(0), viewportHeight)
    }
    var drawFailed: Boolean
    try {
      if (useRowWarp) {
        uniforms.location("uWarpMatrix").let {
          if (it >= 0) GLES20.glUniformMatrix4fv(it, 1, false, stabWarpMatrix, 0)
        }
        uniforms.location("uOuterMatrix").let {
          if (it >= 0) GLES20.glUniformMatrix4fv(it, 1, false, stabOuterMatrix, 0)
        }
        uniforms.location("uRowQuad").let {
          if (it >= 0) GLES20.glUniform2f(it, rowQuadX, rowQuadY)
        }
        drawGeometry(program, stabMeshBuffer, GLES20.GL_TRIANGLES, STAB_MESH_VERTEX_COUNT)
      } else {
        drawQuad(program)
      }
    } finally {
      if (scissorTransition) GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
      // This GL program is reused for intermediate overlay copies and the final compositor; do not
      // let one frame's main-clip crop mask leak into those unrelated draws.
      if (uCropWindowEnabledHandle >= 0) GLES20.glUniform1f(uCropWindowEnabledHandle, 0f)
    }
    // THE BLACK-FRAME GATE. `targetFbo` was cleared to transparent black before the draw, so a
    // main OES→2D pass that failed for any reason (sampler conflict, deleted decoder texture,
    // driver refusing the draw) must NOT return its texture: the whole downstream chain (grade →
    // face → body → mask FX → retouch → cutout) would process the CLEARED BLACK frame and the
    // composited result would be presented as a normal frame — renderedFrames advanced, every
    // watchdog stayed silent. This was the last ungated full-frame adoption on the preview path
    // and the final root-cause layer of the reported "selecting a Body Effects preset turns the
    // playback preview black; None does not restore it" bug: the first body draft is what
    // ACTIVATES the GPU compositor, so this pass runs for the first time exactly at that tap.
    // Returning 0 makes the caller report an honest empty frame (the compositor then refuses to
    // present it and the engine's watchdogs recover through the player path).
    drawFailed = checkDrawErrors(
      site = "mainVideoTo2D",
      program = program,
      textureTarget = if (isOes) GLES11Ext.GL_TEXTURE_EXTERNAL_OES else GLES20.GL_TEXTURE_2D,
      textureId = textureId
    )
    if (targetFbo === fboMain2D && clip != null) {
      val finalMvp = FloatArray(16)
      if (useRowWarp) {
        Matrix.multiplyMM(stabTmpMatrix, 0, stabOuterMatrix, 0, stabWarpMatrix, 0)
        Matrix.multiplyMM(finalMvp, 0, stabTmpMatrix, 0, mvpMatrix, 0)
      } else System.arraycopy(mvpMatrix, 0, finalMvp, 0, 16)
      mainGeometry = MainGeometry(
        FaceWarpMapper.Placement.fromRenderMatrix(
          viewportWidth, viewportHeight, if (isOes) clip.naturalRotation else 0, finalMvp
        ),
        finalOpacity.coerceIn(0f, 1f)
      )
      // Where the picture's pixels landed this frame, for the clip-level (still image) matte. This
      // is derived from the SAME matrix that was just used to draw the clip, so a fitted, cropped,
      // keyframed, rotated or mirrored photo samples its stored matte exactly where its pixels are.
      // The quad is +-1 and the fit / crop / rotation are already inside `finalMvp`
      // (`localScaleX = screenFitX * userScaleX`), so the corners to transform are the quad's own.
      mainPlacement = ClipCutoutMasks.placementOf(finalMvp, 1f, 1f)
    }
    targetFbo.unbind()

    // 0 (not the cleared texture) when the draw failed: see THE BLACK-FRAME GATE above.
    return if (drawFailed) 0 else targetFbo.getTextureId()
  }

  /**
   * Resolves the PERSISTENT cutout of [clip] for the frame being rendered.
   *
   * A video returns `record = null` and keeps the per-frame segmenter (its subject really does change
   * every frame). A still image returns the stored record — the same record at every timeline
   * position — after making sure it exists: asynchronously in the preview (the first frames show the
   * untouched picture while the matte is produced) and synchronously for the export
   * ([blocking] = true), so an exported frame is never a pass-through.
   *
   * The rect/mirror pair describes where the picture sits on screen for THIS frame (fit, crop,
   * keyframes, rotation, transition pose); the stored matte lives in the picture's own UV space, so it
   * is resampled through that rect instead of being stretched over the whole viewport.
   */
  private fun resolveClipCutout(
    clip: VideoClip?,
    params: BgRemoveParams?,
    blocking: Boolean,
  ): ResolvedClipCutout {
    if (clip == null || params == null || !ClipCutoutEngine.isClipLevel(clip)) return ResolvedClipCutout.NONE
    // A colour-keyed picture has no stored matte to resolve: the shader derives the matte from the
    // pixels themselves, so it needs neither the segmenter nor a file.
    if (params.usesColorKey) return ResolvedClipCutout.NONE
    // AUTO with no usable model on this device: the colour-key path takes over (see
    // SubjectCutoutStage.apply), so there is nothing to wait for here either.
    if (params.method == BgRemoveParams.METHOD_AUTO && !SubjectMaskWorker.isAvailable &&
      SubjectCutoutRegistry.status.value == CutoutStatus.UNAVAILABLE
    ) {
      return ResolvedClipCutout.NONE
    }
    val aspect = viewportAspectOf(clip)
    val (aw, ah) = ClipCutoutEngine.analysisSize(aspect)
    val record = if (blocking) {
      ClipCutoutRunner.ensureBlocking(context, clip, params, aw, ah)
    } else {
      ClipCutoutRunner.ensure(context, clip, params, aw, ah)
    } ?: return ResolvedClipCutout.NONE
    // The stored matte describes the PICTURE; where the picture sits on screen is a separate fact
    // that was just measured from the draw matrix. Mirroring / rotation are therefore already
    // encoded in the placement affine and must not be applied a second time here.
    return ResolvedClipCutout(record, mainPlacement)
  }

  /**
   * Same rule for a PIP / overlay still image.
   *
   * A PIP does not fill the frame: it is a quad of `overlay.scaleX/scaleY` at `posX/posY` with its own
   * rotation. The picture's extent on screen is therefore that quad, expressed in frame UV — this is
   * what the stored matte is resampled through, so the silhouette of a small, rotated photo stays on
   * the photo instead of being stretched over the frame.
   */
  private fun resolveOverlayClipCutout(
    overlay: ComposedOverlay,
    params: BgRemoveParams?,
    blocking: Boolean,
  ): ClipCutoutRecord? {
    val clip = overlay.clip
    if (params == null || !ClipCutoutEngine.isClipLevel(clip)) return null
    // Same rule as the main layer: a colour key needs no stored matte, and AUTO with no usable model
    // is handled by the shader's colour-key path instead of a segmenter that cannot run.
    if (params.usesColorKey) return null
    if (params.method == BgRemoveParams.METHOD_AUTO && !SubjectMaskWorker.isAvailable &&
      SubjectCutoutRegistry.status.value == CutoutStatus.UNAVAILABLE
    ) {
      return null
    }
    val aspect = viewportAspectOf(clip)
    val (aw, ah) = ClipCutoutEngine.analysisSize(aspect)
    val record = if (blocking) {
      ClipCutoutRunner.ensureBlocking(context, clip, params, aw, ah)
    } else {
      ClipCutoutRunner.ensure(context, clip, params, aw, ah)
    } ?: return null
    return record
  }

  /**
   * The project canvas as the bottom-most layer of the frame, or null when this frame has no canvas
   * (a bare compositing call) or the canvas colour is fully transparent (an alpha export must keep
   * those pixels transparent rather than paint them).
   *
   * The layer is a full-screen quad (identity matrix, +-1 NDC) sampling a 1x1 premultiplied texture,
   * blended with `GL_ONE, GL_ONE_MINUS_SRC_ALPHA`. That is the same convention every other
   * premultiplied layer in this renderer uses, so there is exactly one alpha convention in the frame.
   */
  private fun projectBackgroundLayer(canvasArgb: Long?): NativeLayer? {
    if (canvasArgb == null || ProjectBackground.isTransparent(canvasArgb)) return null
    val texture = projectBackgroundTexture(canvasArgb)
    if (texture <= 0) return null
    return NativeLayer(
      id = ProjectBackground.LAYER_ID,
      textureId = texture,
      type = NativeLayerType.BASE_VIDEO,
      isVisible = true,
      zOrder = ProjectBackground.Z_ORDER,
      opacity = 1f,
      blendMode = NativeBlendMode.PREMULTIPLIED,
      useCustomMatrix = false,
    )
  }

  /**
   * A 1x1 RGBA texture holding the canvas colour, premultiplied. Re-uploaded only when the colour
   * changes, so a static project pays one 4-byte upload in its lifetime.
   *
   * `GL_UNPACK_ALIGNMENT` is forced to 1 for the upload and restored afterwards: a 4-byte row is
   * already aligned, but the value is process-wide GL state and the cutout pass relies on the same
   * discipline (a stray setting here would corrupt the next mask upload).
   */
  private fun projectBackgroundTexture(argb: Long): Int {
    if (projectBackgroundTex != 0 && projectBackgroundArgb == argb) return projectBackgroundTex
    if (projectBackgroundTex == 0) {
      val ids = IntArray(1)
      GLES20.glGenTextures(1, ids, 0)
      projectBackgroundTex = ids[0]
      if (projectBackgroundTex == 0) return 0
      GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, projectBackgroundTex)
      GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
      GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
      GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
      GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    } else {
      GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, projectBackgroundTex)
    }
    val bytes = ProjectBackground.premultipliedRgbaBytes(argb)
    val buffer = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
    buffer.put(bytes)
    buffer.position(0)
    GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
    GLES20.glTexImage2D(
      GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 1, 1, 0,
      GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buffer
    )
    GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 4)
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
    projectBackgroundArgb = argb
    return projectBackgroundTex
  }

  /**
   * Fix #2 (REMOVE_BG_OVERLAY_AUDIT_2026-11-18.md, defect P2): true when any visible layer on this
   * frame is a Remove-BG cutout in [BgRemoveParams.MODE_TRANSPARENT] - i.e. the user asked for the
   * background to be transparent rather than colour / blur / image / video.
   *
   * The compositor destination (`fboA`) is cleared to opaque black by default, so a transparent-mode
   * cutout's matte `a=0` region composites as `out = src.rgb * 0 + (0,0,0,1) * 1 = (0,0,0,1)` -
   * opaque black instead of transparent. When this returns true the caller clears `fboA` to
   * `(0,0,0,0)` so the matte's `a=0` region composites as transparent instead.
   *
   * This is the right outcome for an overlay (the main track below shows through the matte's
   * `a=0` region) and for the MAIN track since the project canvas became a layer of the frame
   * (`projectBackgroundLayer`): the matte's empty pixels now reveal the canvas colour instead of
   * the clear colour. For MP4/H.264 exports the encoder strips alpha, so the canvas has to be
   * really drawn underneath - which is exactly why it is a layer and not a Compose container.
   *
   * `SubjectCutoutRegistry.paramsFor(clipId)` returns null when Remove BG is disabled for the
   * clip (the clip is not in the registry's params map), so the null-check doubles as the
   * `isBackgroundRemoved` check.
   *
   * Note: the base-layer premultiply mismatch (defect P10) is fixed at the layer construction - a
   * main-track clip whose cutout produced this frame's texture in MODE_TRANSPARENT is drawn with
   * `NativeBlendMode.PREMULTIPLIED` and `preserveAlpha = true`, so the compositor evaluates
   * `out = src*a + canvas*(1-a)` instead of forcing the matte's alpha to 1.
   */
  private fun frameHasTransparentCutout(frame: ComposedFrame): Boolean {
    if (SubjectCutoutRegistry.paramsFor(frame.activeClip?.id)?.mode == BgRemoveParams.MODE_TRANSPARENT) {
      return true
    }
    return frame.activeOverlays.any { overlay ->
      SubjectCutoutRegistry.paramsFor(overlay.clip.id)?.mode == BgRemoveParams.MODE_TRANSPARENT
    }
  }

  /**
   * Inverts an MVP's planar x/y/w homography. A full 4x4 inverse fails for Perspective3D layers
   * because the compositor intentionally drops clip-space z; crop-frame clipping only needs the
   * inverse mapping from screen NDC back to the original z=0 layer quad.
   */
  private fun inversePlanarHomography(mvp: FloatArray): FloatArray? {
    if (mvp.size < 16) return null
    val a = mvp[0].toDouble()
    val b = mvp[4].toDouble()
    val c = mvp[12].toDouble()
    val d = mvp[1].toDouble()
    val e = mvp[5].toDouble()
    val f = mvp[13].toDouble()
    val g = mvp[3].toDouble()
    val h = mvp[7].toDouble()
    val i = mvp[15].toDouble()

    val inv00 = e * i - f * h
    val inv01 = c * h - b * i
    val inv02 = b * f - c * e
    val inv10 = f * g - d * i
    val inv11 = a * i - c * g
    val inv12 = c * d - a * f
    val inv20 = d * h - e * g
    val inv21 = b * g - a * h
    val inv22 = a * e - b * d
    val determinant = a * inv00 + b * inv10 + c * inv20
    if (!determinant.isFinite() || kotlin.math.abs(determinant) < 1e-12) return null

    // mat3 uniforms are column-major; the values above are the row-major adjugate.
    val inverse = floatArrayOf(
      (inv00 / determinant).toFloat(), (inv10 / determinant).toFloat(), (inv20 / determinant).toFloat(),
      (inv01 / determinant).toFloat(), (inv11 / determinant).toFloat(), (inv21 / determinant).toFloat(),
      (inv02 / determinant).toFloat(), (inv12 / determinant).toFloat(), (inv22 / determinant).toFloat()
    )
    return inverse.takeIf { values -> values.all { value -> value.isFinite() } }
  }

  /**
   * The matrix an overlay layer is drawn with, its crop-free target-frame inverse (when cropped),
   * and the frame-to-picture affine its clip-level matte is resampled through.
   *
   * These all come from ONE evaluation, so the stored matte and the crop clip can never be placed
   * with a different fit, scale, rotation or mirror than the pixels actually use.
   */
  private fun overlayDrawMatrix(
    overlay: ComposedOverlay,
    isOes: Boolean,
    viewportWidth: Int,
    viewportHeight: Int,
    includeCropDrafts: Boolean,
    motion: VideoEffectRenderer.EffectMotionTransform? = null
  ): OverlayDrawTransform {
    val clip = overlay.clip
    val naturalRot = if (isOes) clip.naturalRotation else 0
    val isRawTransposed = (naturalRot == 90 || naturalRot == 270)
    val rawW = if (clip.width > 0) clip.width else viewportWidth
    val rawH = if (clip.height > 0) clip.height else viewportHeight
    val displayW = if (isRawTransposed) rawH else rawW
    val displayH = if (isRawTransposed) rawW else rawH
    val displayAspect = displayW.toFloat() / max(1, displayH)
    val vpAspect = viewportWidth.toFloat() / max(1, viewportHeight)

    val screenFitX: Float
    val screenFitY: Float
    if (displayAspect > vpAspect) {
      screenFitX = 1.0f
      screenFitY = vpAspect / displayAspect
    } else {
      screenFitX = displayAspect / vpAspect
      screenFitY = 1.0f
    }

    val flipX = if (clip.flipHorizontal) -clip.cropScale else clip.cropScale
    val flipY = if (clip.flipVertical) -clip.cropScale else clip.cropScale

    // The Flip Tool / Rotate ops commit rotationDegrees on the clip itself, NOT on its
    // keyframes. The main-clip path above already composes `clip.rotationDegrees + kf.rotation`
    // (line ~1860); the overlay path used `overlay.rotation` (keyframe rotation) ONLY, so a
    // Flip-Tool rotate on an overlay was silently dropped whenever the compositor drew it.
    // Adding `clip.rotationDegrees` here makes the overlay matrix match the main-clip matrix
    // (naturalRot + clip.rotationDegrees + kf.rotation), so preview/export agree and the
    // Flip Tool's rotate left/right/180/reset work for overlays as well as for the main clip.
    val totalRot = ((naturalRot.toFloat() + clip.rotationDegrees.toFloat() + overlay.rotation) % 360f + 360f) % 360f
    val isTransposed = (totalRot == 90f || totalRot == 270f)

    val baseScaleX = screenFitX * overlay.scaleX * 0.5f * flipX
    val baseScaleY = screenFitY * overlay.scaleY * 0.5f * flipY
    val localScaleX = if (isTransposed) baseScaleY else baseScaleX
    val localScaleY = if (isTransposed) baseScaleX else baseScaleY
    val (tx, ty) = com.example.engine.ai.TrackingCoordinateSpace.exportTranslationNdc(
      overlay.posX,
      overlay.posY
    )
    val crop = resolvedCropOf(clip, includeDrafts = includeCropDrafts)
      ?.takeIf { !it.isFullFrame }

    fun buildMatrix(applyCrop: Boolean): FloatArray {
      val matrix = FloatArray(16)
      Matrix.setIdentityM(matrix, 0)
      Matrix.translateM(matrix, 0, tx, ty, 0f)
      if (applyCrop && crop != null) {
        val baseLocalX = (if (isTransposed) screenFitY else screenFitX) * overlay.scaleX * 0.5f
        val baseLocalY = (if (isTransposed) screenFitX else screenFitY) * overlay.scaleY * 0.5f
        val currentLocalX = if (isTransposed) baseScaleY else baseScaleX
        val currentLocalY = if (isTransposed) baseScaleX else baseScaleY
        val baseHalf = CropRenderTransformResolver.rotatedNdcHalfExtentsInPixels(
          baseLocalX, baseLocalY, totalRot, viewportWidth, viewportHeight
        )
        val currentHalf = CropRenderTransformResolver.rotatedNdcHalfExtentsInPixels(
          currentLocalX, currentLocalY, totalRot, viewportWidth, viewportHeight
        )
        appendCropMatrix(
          matrix = matrix,
          crop = crop,
          viewportWidth = viewportWidth,
          viewportHeight = viewportHeight,
          baseHalfWidthPx = baseHalf.first,
          baseHalfHeightPx = baseHalf.second,
          currentHalfWidthPx = currentHalf.first,
          currentHalfHeightPx = currentHalf.second,
          targetHalfWidthPx = baseHalf.first,
          targetHalfHeightPx = baseHalf.second
        )
      }
      Matrix.rotateM(
        matrix, 0,
        com.example.engine.export.ExportOrientationPolicy.glRotationDegrees(totalRot),
        0f, 0f, 1f,
      )
      Matrix.scaleM(matrix, 0, localScaleX, localScaleY, 1f)
      // Real 3D animation (Advanced Animation panel): perspective rotate/depth via the w-divide.
      if (overlay.rotationX != 0f || overlay.rotationY != 0f || overlay.depthZ != 0f || overlay.perspective != 0f) {
        com.example.engine.gpu3d.Perspective3D.apply3D(
          matrix, overlay.rotationX, overlay.rotationY, overlay.depthZ, overlay.perspective
        )
      }
      // Motion-transform effects targeted at this overlay (SHAKE/ZOOM/SPIN/...): composed around
      // the overlay's OWN centre (tx, ty in NDC) so the layer spins/zooms/shakes in place
      // instead of orbiting the frame centre. Folded into BOTH buildMatrix evaluations so the
      // drawn quad, the crop clip-frame inverse and the clip-level matte never disagree. The
      // op order mirrors the main clip's motion block in processMainVideoTo2D.
      if (motion != null &&
        (motion.scaleX != 1f || motion.scaleY != 1f || motion.rotation != 0f ||
          motion.translationX != 0f || motion.translationY != 0f)
      ) {
        val motionM = FloatArray(16)
        Matrix.setIdentityM(motionM, 0)
        Matrix.scaleM(motionM, 0, motion.scaleX, motion.scaleY, 1f)
        Matrix.rotateM(motionM, 0, -motion.rotation, 0f, 0f, 1f)
        Matrix.translateM(motionM, 0, motion.translationX * 2f, -motion.translationY * 2f, 0f)
        val toCenter = FloatArray(16)
        Matrix.setIdentityM(toCenter, 0)
        Matrix.translateM(toCenter, 0, tx, ty, 0f)
        val fromCenter = FloatArray(16)
        Matrix.setIdentityM(fromCenter, 0)
        Matrix.translateM(fromCenter, 0, -tx, -ty, 0f)
        val a = FloatArray(16)
        Matrix.multiplyMM(a, 0, toCenter, 0, motionM, 0)
        val aroundCenter = FloatArray(16)
        Matrix.multiplyMM(aroundCenter, 0, a, 0, fromCenter, 0)
        val withMotion = FloatArray(16)
        Matrix.multiplyMM(withMotion, 0, aroundCenter, 0, matrix, 0)
        System.arraycopy(withMotion, 0, matrix, 0, 16)
      }
      return matrix
    }

    // The cropped source is still transformed with the full crop matrix. The inverse of this
    // crop-free frame clips that expanded source quad back to the original overlay target while
    // retaining only the selected area inside it. This also handles rotated and 3D overlays.
    val frameInverse = if (crop != null) {
      inversePlanarHomography(buildMatrix(applyCrop = false))
    } else null
    val matrix = buildMatrix(applyCrop = crop != null)
    return OverlayDrawTransform(
      matrix = matrix,
      placement = ClipCutoutMasks.placementOf(matrix, 1f, 1f),
      cropClipFrameInverseMatrix = frameInverse,
      cropSourceInsets = crop?.let { floatArrayOf(it.left, it.top, it.right, it.bottom) }
    )
  }

  /** The clip's SOURCE aspect (width / height), which is what the stored matte was built for. */
  private fun viewportAspectOf(clip: VideoClip): Float = clipSourceAspectOf(clip)

  /** What the compositor will do with a clip's cutout for this frame. */
  private class ResolvedClipCutout(
    val record: ClipCutoutRecord?,
    val placement: FloatArray?,
  ) {
    companion object {
      val NONE = ResolvedClipCutout(null, null)
    }
  }

  /**
   * Renders the active transition with real clip A + clip B pixels through the shader transition
   * engine. Returns the viewport-sized 2D texture holding the blended result, or 0 when this path
   * does not apply (no transition, missing source, ES2 context, engine failure) so the caller uses
   * its legacy single-texture behaviour.
   */
  private fun renderShaderTransition(
    frame: ComposedFrame,
    before: TransitionSourceTexture?,
    after: TransitionSourceTexture?,
    viewportWidth: Int,
    viewportHeight: Int,
    adjustments: VideoAdjustments,
    filter: FilterSettings,
    chromaKey: ChromaKeySettings,
    effectColorMatrix: android.graphics.ColorMatrix?,
    includeCropDrafts: Boolean
  ): Int {
    val tr = frame.activeTransition ?: return 0
    if (tr.type == TransitionType.NONE || before == null || after == null) return 0
    if (before.textureId <= 0 || after.textureId <= 0) return 0
    if (!shaderTransitionsEnabled || !shaderTransitions.isAvailable()) return 0

    val pos = frame.timelinePosMs
    val frameA = frame.copy(
      activeClip = tr.clipBefore,
      clipSourcePosMs = tr.clipBefore.timelineToSourceMs(pos),
      activeTransition = null,
      activeClipTransform = null
    )
    val frameB = frame.copy(
      activeClip = tr.clipAfter,
      clipSourcePosMs = tr.clipAfter.timelineToSourceMs(pos),
      activeTransition = null,
      activeClipTransform = null
    )
    val texA = processMainVideoTo2D(
      frameA, before.textureId, before.isOes, before.texMatrix,
      viewportWidth, viewportHeight, adjustments, filter,
      ChromaKeyResolver.settingsFor(tr.clipBefore, chromaKey), effectColorMatrix,
      targetFbo = fboTransitionA,
      includeCropDrafts = includeCropDrafts
    )
    val texB = processMainVideoTo2D(
      frameB, after.textureId, after.isOes, after.texMatrix,
      viewportWidth, viewportHeight, adjustments, filter,
      ChromaKeyResolver.settingsFor(tr.clipAfter, chromaKey), effectColorMatrix,
      targetFbo = fboTransitionB,
      includeCropDrafts = includeCropDrafts
    )
    if (texA <= 0 || texB <= 0) return 0

    fboMain2D.setup(viewportWidth, viewportHeight)
    val ok = shaderTransitions.render(
      type = tr.type,
      progress = tr.progress,
      texA = texA,
      texB = texB,
      width = viewportWidth,
      height = viewportHeight,
      outputFbo = fboMain2D.getFboId()
    )
    return if (ok) fboMain2D.getTextureId() else 0
  }

  /**
   * Motion Blur for PIP / overlay clips: same shutter-window measurement as the main clip, using the overlay's
   * own keyframes. Result goes to [pendingMotionVecX]/[pendingMotionVecY] (consumed by the next bindCommonUniforms).
   */
  private fun computeOverlayMotionVector(
    overlay: ComposedOverlay,
    timelinePosMs: Long,
    viewportWidth: Int,
    viewportHeight: Int
  ) {
    val clip = overlay.clip
    val relMs = timelinePosMs - clip.timelineStartMs
    val prev = KeyframeInterpolator.interpolate(clip, (relMs - MOTION_BLUR_SHUTTER_MS).coerceAtLeast(0L))

    val naturalRot = if (clip.isVideo) clip.naturalRotation else 0
    val rawTransposed = naturalRot == 90 || naturalRot == 270
    val rawW = if (clip.width > 0) clip.width else viewportWidth
    val rawH = if (clip.height > 0) clip.height else viewportHeight
    val dispAspect = (if (rawTransposed) rawH else rawW).toFloat() / max(1, if (rawTransposed) rawW else rawH)
    val vpAspect = viewportWidth.toFloat() / max(1, viewportHeight)
    val fitX = if (dispAspect > vpAspect) 1f else dispAspect / vpAspect
    val fitY = if (dispAspect > vpAspect) vpAspect / dispAspect else 1f

    val totalRot = ((naturalRot.toFloat() + clip.rotationDegrees.toFloat() + overlay.rotation) % 360f + 360f) % 360f
    val transposed = totalRot == 90f || totalRot == 270f
    val baseX = fitX * overlay.scaleX * 0.5f * clip.cropScale
    val baseY = fitY * overlay.scaleY * 0.5f * clip.cropScale
    val localScaleX = if (transposed) baseY else baseX
    val localScaleY = if (transposed) baseX else baseY

    val wx = overlay.posX - prev.posX
    val wy = -(overlay.posY - prev.posY)
    val rad = Math.toRadians(totalRot.toDouble())
    val lx = (wx * kotlin.math.cos(rad) - wy * kotlin.math.sin(rad)).toFloat()
    val ly = (wx * kotlin.math.sin(rad) + wy * kotlin.math.cos(rad)).toFloat()
    pendingMotionVecX = (lx / (2f * max(0.05f, kotlin.math.abs(localScaleX)))).coerceIn(-MOTION_BLUR_MAX, MOTION_BLUR_MAX)
    pendingMotionVecY = (ly / (2f * max(0.05f, kotlin.math.abs(localScaleY)))).coerceIn(-MOTION_BLUR_MAX, MOTION_BLUR_MAX)
  }

  private fun processOverlayVideoTo2D(
    overlay: ComposedOverlay,
    textureId: Int,
    isOes: Boolean,
    customTexMatrix: FloatArray? = null,
    viewportWidth: Int,
    viewportHeight: Int,
    chromaKey: ChromaKeySettings,
    effectColorMatrix: android.graphics.ColorMatrix? = null,
    /** Timeline time of this frame; needed to sample the overlay's previous keyframe state for Motion Blur. */
    timelinePosMs: Long = overlay.clip.timelineStartMs,
    /**
     * Project-wide look used when the overlay has no clip-local one. The preview resolves an
     * overlay's look as `clip.adjustments ?: timeline.adjustments` / `clip.filter ?:
     * timeline.filter`; export used to fall back to a bare neutral / NONE, so an overlay with no
     * clip-local look was graded in the editor and exported ungraded.
     */
    fallbackAdjustments: VideoAdjustments = VideoAdjustments(),
    fallbackFilter: FilterSettings = FilterSettings()
  ): Int {
    val fbo = fboOverlayMap.getOrPut(overlay.clip.id) { GlFramebuffer() }
    fbo.setup(viewportWidth, viewportHeight)
    fbo.bind()

    GLES20.glViewport(0, 0, viewportWidth, viewportHeight)
    GLES20.glClearColor(0.0f, 0.0f, 0.0f, 0.0f)
    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

    val program = if (isOes) programOes else program2D
    GLES20.glUseProgram(program)

    Matrix.setIdentityM(mvpMatrix, 0)
    if (customTexMatrix != null) {
      System.arraycopy(customTexMatrix, 0, texMatrix, 0, 16)
    } else {
      Matrix.setIdentityM(texMatrix, 0)
      if (!isOes) {
        Matrix.translateM(texMatrix, 0, 0f, 1f, 0f)
        Matrix.scaleM(texMatrix, 0, 1f, -1f, 1f)
      }
    }

    if (overlay.clip.motionBlurEnabled) {
      computeOverlayMotionVector(overlay, timelinePosMs, viewportWidth, viewportHeight)
    }

    // Preview resolves an overlay's look as `clip.adjustments ?: timeline.adjustments`, so the
    // export must use the same fallback instead of a bare neutral VideoAdjustments.
    val overlayBase = CompositionLookResolver.adjustmentsFor(overlay.clip, fallbackAdjustments)
    val overlayAdj = overlayBase.copy(
      brightness = (overlayBase.brightness + overlay.brightness).coerceIn(-1f, 1f),
      contrast = (overlayBase.contrast * overlay.contrast).coerceAtLeast(0f),
      saturation = (overlayBase.saturation * overlay.saturation).coerceAtLeast(0f)
    )

    bindCommonUniforms(
      program = program,
      textureId = textureId,
      isOes = isOes,
      opacity = 1.0f,
      adjustments = overlayAdj,
      filter = CompositionLookResolver.filterFor(overlay.clip, fallbackFilter),
      chromaKey = chromaKey,
      viewportWidth = viewportWidth,
      viewportHeight = viewportHeight,
      blur = overlay.blur,
      effectParam = overlay.effectParam,
      effectColorMatrix = effectColorMatrix,
      mask = com.example.engine.ai.OverlayTrackCodec.applyToMask(
        overlay.clip.mask,
        overlay.clip.motionTrackJson,
        overlay.sourcePosMs * 1000L
      ),
      grainSeed = (overlay.sourcePosMs % 10000L).toFloat() / 1000f,
      // Contract (bindCommonUniforms): true only for the main picture. An overlay must never bake
      // the shared chroma background texture - it would move and scale with the overlay's matrix.
      isBaseLayer = false,
      preserveAlpha = !isOes && !overlay.clip.isVideo
    )

    drawQuad(program)
    checkDrawErrors(
      site = "overlayVideoTo2D",
      program = program,
      textureTarget = if (isOes) GLES11Ext.GL_TEXTURE_EXTERNAL_OES else GLES20.GL_TEXTURE_2D,
      textureId = textureId
    )
    fbo.unbind()

    return fbo.getTextureId()
  }

  private fun getOrCreateTextTexture(
    clip: TextClip,
    currentPosMs: Long,
    viewportWidth: Int,
    viewportHeight: Int
  ): CachedTexture? {
    val hash = com.example.engine.captions.CaptionRenderSyncPolicy.computeGpuTextureCacheHash(
      clip = clip,
      currentPosMs = currentPosMs,
      viewportWidth = viewportWidth,
      viewportHeight = viewportHeight
    )

    val cached = textTextureCache[clip.id]
    if (cached != null && cached.hash == hash && cached.texId > 0) {
      return cached
    }

    // True 3D: mesh pipeline renders straight into a texture; on any failure fall through to Canvas.
    if (usesMesh3D(clip)) {
      val renderer = text3dGl ?: Text3DGlRenderer(context).also { text3dGl = it }
      val reuse = if (cached != null) cached.texId else 0
      val meshTex = renderer.render(clip, currentPosMs, viewportWidth, viewportHeight, reuse)
      if (meshTex > 0) {
        val entry = CachedTexture(meshTex, viewportWidth, viewportHeight, hash, currentFrameCounter)
        textTextureCache[clip.id] = entry
        return entry
      }
    }

    // Animated text re-rasterises on (almost) every frame: reuse one scratch bitmap instead of
    // allocating a fresh full-viewport ARGB bitmap each time.
    val scratch = obtainTextScratchBitmap(viewportWidth, viewportHeight)
    val bitmap = TextLayerRenderer.renderToBitmap(
      clip = clip,
      currentPosMs = currentPosMs,
      width = viewportWidth,
      height = viewportHeight,
      context = context,
      reuse = scratch
    ) ?: return null

    val oldTexId = if (cached != null && cached.hash != hash) cached.texId else 0
    // Same size as the previous upload for this clip -> reuse the texture storage (glTexSubImage2D)
    // instead of reallocating a multi-megabyte texture every animated frame.
    val reuseTexId = cached?.takeIf {
      it.texId > 0 && it.width == bitmap.width && it.height == bitmap.height
    }?.texId ?: 0
    val texId = GlShaderUtil.uploadBitmapToTexture(
      bitmap,
      if (reuseTexId != 0) reuseTexId else oldTexId,
      reuseStorage = reuseTexId != 0
    )
    // The bitmap belongs to this renderer when it is the scratch one; never recycle that.
    if (bitmap !== textScratchBitmap) bitmap.recycle()

    if (texId == 0) return null
    val entry = CachedTexture(texId, bitmap.width, bitmap.height, hash, currentFrameCounter)
    textTextureCache[clip.id] = entry
    return entry
  }

  /** Single scratch bitmap reused for every text layer of the current viewport size. */
  private var textScratchBitmap: Bitmap? = null

  /**
   * Returns the reusable text bitmap for this viewport size (allocating it on the first frame or
   * after a size change). No clearing here: [TextLayerRenderer.renderToBitmap] clears the bitmap it
   * is handed, and clearing twice would memset a full-screen ARGB buffer twice per text frame.
   */
  private fun obtainTextScratchBitmap(width: Int, height: Int): Bitmap {
    val targetW = max(width, 64)
    val targetH = max(height, 64)
    val current = textScratchBitmap
    if (current != null && !current.isRecycled && current.width == targetW && current.height == targetH) {
      return current
    }
    current?.recycle()
    val fresh = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
    textScratchBitmap = fresh
    return fresh
  }

  private fun getOrCreateStickerTexture(
    clip: StickerClip,
    viewportWidth: Int,
    viewportHeight: Int,
    refreshSnapshot: Boolean = false,
  ): CachedTexture? {
    // Sprite pixels depend on the asset/element data and both viewport dimensions, not on the
    // sticker's screen transform (that transform is applied by stkMatrix below).
    val hash = listOf(
      clip.emojiOrAsset, clip.badgeType, clip.elementId, clip.elementCategory,
      clip.elementData, clip.customColor, clip.secondaryColor, clip.category,
      viewportWidth, viewportHeight,
    ).hashCode()
    val cached = stickerTextureCache[clip.id]
    val textureValid = cached != null && cached.hash == hash && cached.texId > 0
    // A static sprite needs only one owned snapshot. Re-rasterise when the sprite changes or the
    // registry entry is absent; do not allocate/copy a full sprite on every playback frame.
    val snapshotRequired = refreshSnapshot &&
      (!textureValid || !com.example.engine.effects.BodyLayerBitmapRegistry.contains(clip.id))
    if (textureValid && !snapshotRequired) return cached

    val isBadge = clip.badgeType != null
    val isElement = clip.elementId != null
    val targetWidth: Int
    val targetHeight: Int
    if (isBadge) {
      targetWidth = (160f * (viewportWidth.toFloat() / 600f)).toInt().coerceIn(128, 384)
      targetHeight = (targetWidth * 0.42f).toInt().coerceIn(54, 160)
    } else if (isElement) {
      targetWidth = (80f * (viewportWidth.toFloat() / 600f)).toInt().coerceIn(64, 256)
      targetHeight = targetWidth
    } else {
      val sprite = StickerDisplayMetrics.spriteTextureSizePx(viewportWidth, viewportHeight)
      targetWidth = sprite
      targetHeight = sprite
    }

    val bitmap = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    StickerLayerRenderer.drawSprite(
      canvas = canvas,
      clip = clip,
      width = targetWidth,
      height = targetHeight,
      opacity = 1f
    )
    if (snapshotRequired) {
      // The registry returns owned copies to ML Kit, so this scratch bitmap can be recycled after
      // the copy/upload without invalidating an in-flight detector.
      com.example.engine.effects.BodyLayerBitmapRegistry.put(clip.id, bitmap)
    }

    if (textureValid) {
      // Only the CPU snapshot was missing; the existing GPU texture is still current.
      bitmap.recycle()
      cached!!.lastFrameUsed = currentFrameCounter
      return cached
    }

    val oldTexId = cached?.texId ?: 0
    val texId = GlShaderUtil.uploadBitmapToTexture(bitmap, oldTexId)
    bitmap.recycle()

    if (texId == 0) return null
    val entry = CachedTexture(texId, targetWidth, targetHeight, hash, currentFrameCounter)
    stickerTextureCache[clip.id] = entry
    return entry
  }

  fun uploadImageTexture(id: String, bitmap: Bitmap): Int {
    val existing = imageTextureCache[id]
    if (existing != null && existing.hash == bitmap.generationId && existing.width == bitmap.width && existing.height == bitmap.height) {
      existing.lastFrameUsed = currentFrameCounter
      return existing.texId
    }
    // Re-uploading a same-size bitmap (e.g. one extracted frame per export frame on the
    // retriever fallback path) goes into the existing texture storage instead of reallocating it.
    val reuse = existing != null && existing.texId > 0 &&
      existing.width == bitmap.width && existing.height == bitmap.height
    val texId = GlShaderUtil.uploadBitmapToTexture(bitmap, existing?.texId ?: 0, reuseStorage = reuse)
    val entry = CachedTexture(texId, bitmap.width, bitmap.height, bitmap.generationId, currentFrameCounter)
    imageTextureCache[id] = entry
    return texId
  }

  /**
   * Invoked when [cleanStaleTextureCaches] deletes an image texture. Consumers (preview
   * compositor, export engine) cache the texture id on their side and upload each image only
   * once; without this notification their entry would keep sampling the deleted (incomplete →
   * black) texture. Call on the GL thread only.
   */
  var onImageTextureEvicted: ((id: String) -> Unit)? = null

  /** One-shot diagnostic for the main-input-missing verdict (see render()). */
  private val mainInputMissingLogged = java.util.concurrent.atomic.AtomicBoolean(false)

  internal fun getOrCreateProceduralEffectTexture(
    frame: ComposedFrame,
    viewportWidth: Int,
    viewportHeight: Int,
    bodyPoseDraws: List<BodyPoseCanvasStage.Draw> = emptyList(),
    blocking: Boolean = false,
    cacheKey: String = "procedural_overlay_fx",
  ): CachedTexture? {
    val overlayEffects = frame.activeEffects.filter { isProceduralOverlayEffect(it.effectType) }
    if ((overlayEffects.isEmpty() && bodyPoseDraws.isEmpty()) || viewportWidth <= 0 || viewportHeight <= 0) return null

    val timeStep = frame.timelinePosMs / 33L
    // Use ordered mixing rather than XOR: equal values in two different fields must not cancel
    // each other. ComposedEffect includes its persisted target id, intensity, colour and timing;
    // BodyPose includes every landmark, including the eye joints used by the eye presets.
    var hash = listOf(timeStep, viewportWidth.toLong(), viewportHeight.toLong()).hashCode()
    for (eff in overlayEffects) {
      hash = 31 * hash + eff.hashCode()
    }
    for (d in bodyPoseDraws) {
      hash = 31 * hash + d.kind.hashCode()
      hash = 31 * hash + d.colorArgb.hashCode()
      hash = 31 * hash + d.intensity.toRawBits()
      hash = 31 * hash + d.confidenceGate.toRawBits()
      hash = 31 * hash + d.pose.hashCode()
      hash = 31 * hash + d.history.hashCode()
      hash = 31 * hash + d.nowUs.hashCode()
      val placement = d.placement
      hash = 31 * hash + listOf(
        placement.viewportWidth, placement.viewportHeight, placement.naturalRotation
      ).hashCode()
      hash = 31 * hash + placement.totalRotation.toRawBits()
      hash = 31 * hash + placement.localScaleX.toRawBits()
      hash = 31 * hash + placement.localScaleY.toRawBits()
      hash = 31 * hash + placement.translateX.toRawBits()
      hash = 31 * hash + placement.translateY.toRawBits()
      hash = 31 * hash + (placement.mvp?.contentHashCode() ?: 0)
    }

    val key = cacheKey
    val cached = proceduralEffectCache[key]
    // Pose drawings depend on eye landmarks, intensity, colour, placement and history as
    // well as the clock. Redraw them rather than reuse an incomplete signature at a paused
    // playhead (texture storage is still reused below).
    if (bodyPoseDraws.isEmpty() && cached != null && cached.hash == hash && cached.width == viewportWidth && cached.height == viewportHeight) {
      cached.lastFrameUsed = currentFrameCounter
      return cached
    }

    val currentBmp = proceduralBitmap
    val bmp = if (currentBmp != null && !currentBmp.isRecycled && currentBmp.width == viewportWidth && currentBmp.height == viewportHeight) {
      currentBmp.eraseColor(0)
      currentBmp
    } else {
      currentBmp?.recycle()
      val newBmp = Bitmap.createBitmap(viewportWidth, viewportHeight, Bitmap.Config.ARGB_8888)
      proceduralBitmap = newBmp
      proceduralCanvas = Canvas(newBmp)
      newBmp
    }
    val canvas = proceduralCanvas ?: Canvas(bmp)

    VideoEffectRenderer.renderEffectsOnCanvas(
      canvas = canvas,
      activeEffects = overlayEffects.map { it.clip },
      currentPosMs = frame.timelinePosMs,
      width = viewportWidth,
      height = viewportHeight
    )

    // Pose-based Body Effects drawn from the ACTUAL tracking results the renderer gathered.
    if (bodyPoseDraws.isNotEmpty()) {
      bodyPoseCanvasStage.render(canvas, bodyPoseDraws, viewportWidth, viewportHeight)
    }

    val oldTexId = cached?.texId ?: 0
    // The procedural overlay is redrawn every ~33 ms step at the same viewport size: keep the
    // texture storage and upload into it instead of reallocating the full-viewport texture.
    val reuseStorage = cached != null && cached.texId > 0 && cached.width == bmp.width && cached.height == bmp.height
    val texId = GlShaderUtil.uploadBitmapToTexture(bmp, if (reuseStorage) cached.texId else oldTexId, reuseStorage)

    if (texId == 0) return null
    val entry = CachedTexture(texId, viewportWidth, viewportHeight, hash, currentFrameCounter)
    proceduralEffectCache[key] = entry
    return entry
  }

  private fun cleanStaleTextureCaches() {
    val staleShapes = shapeTextureCache.filter {
      currentFrameCounter - it.value.lastFrameUsed > MAX_UNTOUCHED_CACHE_FRAMES
    }
    for ((id, texture) in staleShapes) {
      GLES20.glDeleteTextures(1, intArrayOf(texture.texId), 0)
      shapeTextureCache.remove(id)
    }
    val textToDel = textTextureCache.filter { currentFrameCounter - it.value.lastFrameUsed > MAX_UNTOUCHED_CACHE_FRAMES }
    for ((id, tex) in textToDel) {
      if (tex.texId > 0) {
        GLES20.glDeleteTextures(1, intArrayOf(tex.texId), 0)
      }
      textTextureCache.remove(id)
    }

    val stickerToDel = stickerTextureCache.filter { currentFrameCounter - it.value.lastFrameUsed > MAX_UNTOUCHED_CACHE_FRAMES }
    for ((id, tex) in stickerToDel) {
      if (tex.texId > 0) {
        GLES20.glDeleteTextures(1, intArrayOf(tex.texId), 0)
      }
      stickerTextureCache.remove(id)
    }

    val fxToDel = proceduralEffectCache.filter { currentFrameCounter - it.value.lastFrameUsed > MAX_UNTOUCHED_CACHE_FRAMES }
    for ((id, tex) in fxToDel) {
      if (tex.texId > 0) {
        GLES20.glDeleteTextures(1, intArrayOf(tex.texId), 0)
      }
      proceduralEffectCache.remove(id)
    }

    // imageTextureCache and chromaBackgroundBitmaps previously had NO eviction at all: one GPU
    // texture per distinct image for the whole session (project switch scaled it linearly). The
    // stale-filter eviction below reuses the same untouched-frame budget as the other caches —
    // and render() touches every image texture the frame binds, so an entry can only reach this
    // sweep when NO frame has used it for 60 rendered frames. On eviction the consumer is told:
    // the preview compositor and the export engine upload each image ONCE and cache the texture
    // id on their side; without this callback their entry would keep pointing at the deleted
    // texture and the next appearance of that image would sample an incomplete (black) texture.
    val imgToDel = imageTextureCache.filter { currentFrameCounter - it.value.lastFrameUsed > MAX_UNTOUCHED_CACHE_FRAMES }
    for ((id, tex) in imgToDel) {
      if (tex.texId > 0) {
        GLES20.glDeleteTextures(1, intArrayOf(tex.texId), 0)
      }
      imageTextureCache.remove(id)
      onImageTextureEvicted?.invoke(id)
    }
    val chromaToDel = chromaBackgroundBitmaps.filter { currentFrameCounter - it.value.lastFrameUsed > MAX_UNTOUCHED_CACHE_FRAMES }
    for ((id, tex) in chromaToDel) {
      if (tex.texId > 0) {
        GLES20.glDeleteTextures(1, intArrayOf(tex.texId), 0)
      }
      chromaBackgroundBitmaps.remove(id)
    }

    // Cap the per-overlay FBO pool: every entry holds a full-viewport RGBA framebuffer and the
    // map previously grew without bound (deleted only on release / context loss).
    while (fboOverlayMap.size > MAX_OVERLAY_FBO_POOL) {
      val eldestId = fboOverlayMap.keys.firstOrNull() ?: break
      fboOverlayMap.remove(eldestId)?.release()
    }
    // Same cap for the per-layer effect ping-pong pair (2 FBOs per effected overlay, full-viewport
    // RGBA each). Entries are only created for overlays with an ACTIVE effect stack, but the map
    // still grows across a long session with many effected overlays - bound it like the sibling
    // pool above (eldest eviction, same hazard class that pool already lives with).
    while (fboOverlayFxMap.size > MAX_OVERLAY_FBO_POOL) {
      val eldestId = fboOverlayFxMap.keys.firstOrNull() ?: break
      fboOverlayFxMap.remove(eldestId)?.release()
    }
  }

  /**
   * Maps the Mask & Blend panel's blend-mode names onto the fixed-function GL blend modes the
   * compositor supports (native bridge and the Kotlin fallback share [NativeBlendMode]).
   *
   * Multiply / Screen / Add map exactly. The remaining panel modes have no fixed-function GL
   * equivalent, so they ride the equivalence classes of compositing over the BLACK canvas -
   * the case the base layer always draws (native output clears to black): Darken, Overlay,
   * Color Burn, Soft Light, Hard Light and Color Dodge all collapse to black (= MULTIPLY) and
   * Lighten, Difference and Exclusion to the source (= SCREEN), which makes every chip on the
   * base layer mathematically exact; on PIP overlays they are the closest direction-correct
   * approximation fixed-function GL can express. Before this mapping only screen / multiply /
   * add existed and every other chip silently rendered as Normal - the reported
   * "blend modes do nothing" bug.
   */
  private fun mapBlendMode(modeStr: String?): NativeBlendMode {
    if (modeStr.isNullOrBlank()) return NativeBlendMode.NORMAL
    return when (modeStr.trim().lowercase()) {
      "screen", "lighten", "difference", "exclusion" -> NativeBlendMode.SCREEN
      "multiply", "darken", "overlay", "color burn", "soft light", "hard light", "color dodge" ->
        NativeBlendMode.MULTIPLY
      "add", "additive" -> NativeBlendMode.ADDITIVE
      "premultiplied" -> NativeBlendMode.PREMULTIPLIED
      else -> NativeBlendMode.NORMAL
    }
  }

  /** Texture-space motion-blur vector for the next [bindCommonUniforms] call; consumed (reset) by it. */
  private val stabWarpMatrix = FloatArray(16)
  private val stabOuterMatrix = FloatArray(16)
  private val stabTmpMatrix = FloatArray(16)
  private var pendingMotionVecX = 0f
  private var pendingMotionVecY = 0f

  private fun bindCommonUniforms(
    program: Int,
    textureId: Int,
    isOes: Boolean,
    opacity: Float,
    adjustments: VideoAdjustments,
    filter: FilterSettings,
    chromaKey: ChromaKeySettings,
    viewportWidth: Int,
    viewportHeight: Int,
    blur: Float = 0f,
    effectParam: Float = 0f,
    effectColorMatrix: android.graphics.ColorMatrix? = null,
    mask: MaskSettings? = null,
    /** Grain seed (seconds-ish). Preview seeds from the frame's presentation time, export from
     *  the clip's source time; both feed the same shader expression. */
    grainSeed: Float = 0f,
    /**
     * True for the main picture, false for a PIP / overlay layer. Only the main picture fills the frame,
     * so only it can draw an image / video behind the key: an overlay texture is positioned later by its
     * layer matrix, and a background baked into it would move and scale with the overlay.
     */
    isBaseLayer: Boolean = true,
    /**
     * Keep the source's own alpha instead of forcing it to 1.
     *
     * Only a STILL IMAGE can be drawn this way: its texture carries a real alpha channel (the fitted
     * picture is opaque, the letterbox around it is transparent), so preserving it lets the project
     * canvas show through the letterbox instead of painting it black. A SurfaceTexture video frame
     * arrives with A=0 across the whole picture and must keep the opaque override.
     */
    preserveAlpha: Boolean = false
  ) {
    // Cached uniform locations (see ProgramUniformCache): one driver lookup per name per
    // program lifetime, then plain Int reads for the rest of the render loop. The render
    // thread is the only writer so this is not synchronised.
    val uniforms = ProgramUniformCache.forProgram(program)
    val uMVPMatrixHandle = uniforms.location("uMVPMatrix")
    val uTexMatrixHandle = uniforms.location("uTexMatrix")
    val uTextureHandle = uniforms.location("uTexture")
    val uOpacityHandle = uniforms.location("uOpacity")
    val uBlurHandle = uniforms.location("uBlur")
    val uEffectParamHandle = uniforms.location("uEffectParam")

    GLES20.glUniformMatrix4fv(uMVPMatrixHandle, 1, false, mvpMatrix, 0)
    GLES20.glUniformMatrix4fv(uTexMatrixHandle, 1, false, texMatrix, 0)
    GLES20.glUniform1f(uOpacityHandle, opacity)
    val uPremultiplyHandle = uniforms.location("uPremultiply")
    if (uPremultiplyHandle >= 0) GLES20.glUniform1f(uPremultiplyHandle, 0f)
    uniforms.location("uPreserveAlpha").let {
      if (it >= 0) GLES20.glUniform1f(it, if (preserveAlpha) 1f else 0f)
    }
    if (uBlurHandle >= 0) GLES20.glUniform1f(uBlurHandle, blur)
    if (uEffectParamHandle >= 0) GLES20.glUniform1f(uEffectParamHandle, effectParam)
    val uMotionVecHandle = uniforms.location("uMotionVec")
    if (uMotionVecHandle >= 0) GLES20.glUniform2f(uMotionVecHandle, pendingMotionVecX, pendingMotionVecY)
    pendingMotionVecX = 0f
    pendingMotionVecY = 0f

    val target = if (isOes) GLES11Ext.GL_TEXTURE_EXTERNAL_OES else GLES20.GL_TEXTURE_2D
    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    GLES20.glBindTexture(target, textureId)
    GLES20.glUniform1i(uTextureHandle, 0)

    val uBrightnessHandle = uniforms.location("uBrightness")
    val uContrastHandle = uniforms.location("uContrast")
    val uSaturationHandle = uniforms.location("uSaturation")
    val uExposureHandle = uniforms.location("uExposure")
    val uTemperatureHandle = uniforms.location("uTemperature")
    val uTintHandle = uniforms.location("uTint")
    val uHighlightsHandle = uniforms.location("uHighlights")
    val uShadowsHandle = uniforms.location("uShadows")
    val uWhitesHandle = uniforms.location("uWhites")
    val uBlacksHandle = uniforms.location("uBlacks")
    val uFadeHandle = uniforms.location("uFade")
    val uAutoEnhanceHandle = uniforms.location("uAutoEnhance")
    val uHdrBoostHandle = uniforms.location("uHdrBoost")
    val uColorFixHandle = uniforms.location("uColorFix")
    val uDenoiseHandle = uniforms.location("uDenoise")
    val uGlowHandle = uniforms.location("uGlow")
    val uVignetteHandle = uniforms.location("uVignette")
    val uGrainHandle = uniforms.location("uGrain")
    val uSharpnessHandle = uniforms.location("uSharpness")
    val uClarityHandle = uniforms.location("uClarity")
    val uTexelSizeHandle = uniforms.location("uTexelSize")

    // ---- Look uniforms -----------------------------------------------------------------
    // Every value below is resolved by ColorLookModel — the SAME resolver the live preview
    // calls. Before this, the export path recomputed the look inline and had drifted from the
    // preview: Highlights/Shadows used Rec.601 luma with 0.0/0.5/1.0 masks (preview: Rec.709
    // with 0.0/0.6 and 0.4/1.0) and sharpening ran at 4.0x the preview's gain. Resolving both
    // from one object is what makes the exported frame match the preview.
    //
    // The preset is selected with ColorLookModel.presetMatrix, the same rule the preview uses:
    // this path used to test only `filter.enabled`, so a NONE / zero-intensity look still
    // uploaded an identity uColorMatrix on export while the preview uploaded none.
    val filterMatrix = ColorLookModel.presetMatrix(filter)?.let { android.graphics.ColorMatrix(it) }
    val finalMatrix = when {
      filterMatrix != null && effectColorMatrix != null -> {
        val combined = android.graphics.ColorMatrix(filterMatrix)
        combined.postConcat(effectColorMatrix)
        combined
      }
      filterMatrix != null -> filterMatrix
      effectColorMatrix != null -> effectColorMatrix
      else -> null
    }
    val glPair = finalMatrix?.let { ColorLookModel.filterGlMatrix(it.array) }
    val look = ColorLookModel.effective(
      adjustments = adjustments,
      filter = filter,
      filterMatrix = glPair?.first,
      filterOffset = glPair?.second
    )

    if (uBrightnessHandle >= 0) GLES20.glUniform1f(uBrightnessHandle, look.brightness)
    if (uContrastHandle >= 0) GLES20.glUniform1f(uContrastHandle, look.contrast)
    if (uSaturationHandle >= 0) GLES20.glUniform1f(uSaturationHandle, look.saturation)
    if (uExposureHandle >= 0) GLES20.glUniform1f(uExposureHandle, look.exposure)
    if (uTemperatureHandle >= 0) GLES20.glUniform1f(uTemperatureHandle, look.temperature)
    if (uTintHandle >= 0) GLES20.glUniform1f(uTintHandle, look.tint)
    if (uHighlightsHandle >= 0) GLES20.glUniform1f(uHighlightsHandle, look.highlights)
    if (uShadowsHandle >= 0) GLES20.glUniform1f(uShadowsHandle, look.shadows)
    if (uWhitesHandle >= 0) GLES20.glUniform1f(uWhitesHandle, look.whites)
    if (uBlacksHandle >= 0) GLES20.glUniform1f(uBlacksHandle, look.blacks)
    if (uFadeHandle >= 0) GLES20.glUniform1f(uFadeHandle, look.fade)
    if (uAutoEnhanceHandle >= 0) GLES20.glUniform1f(uAutoEnhanceHandle, look.autoEnhance)
    if (uHdrBoostHandle >= 0) GLES20.glUniform1f(uHdrBoostHandle, look.hdrBoost)
    if (uColorFixHandle >= 0) GLES20.glUniform1f(uColorFixHandle, look.colorFix)
    if (uDenoiseHandle >= 0) GLES20.glUniform1f(uDenoiseHandle, look.denoise)
    if (uGlowHandle >= 0) GLES20.glUniform1f(uGlowHandle, look.glow)
    if (uVignetteHandle >= 0) GLES20.glUniform1f(uVignetteHandle, look.vignette)
    if (uGrainHandle >= 0) GLES20.glUniform1f(uGrainHandle, look.grain)
    val uGrainSeedHandle = uniforms.location("uGrainSeed")
    if (uGrainSeedHandle >= 0) GLES20.glUniform1f(uGrainSeedHandle, grainSeed)
    if (uSharpnessHandle >= 0) GLES20.glUniform1f(uSharpnessHandle, look.sharpness)
    if (uClarityHandle >= 0) GLES20.glUniform1f(uClarityHandle, look.clarity)
    if (uTexelSizeHandle >= 0) GLES20.glUniform2f(uTexelSizeHandle, 1.0f / max(1, viewportWidth), 1.0f / max(1, viewportHeight))

    val uChromaEnabledHandle = uniforms.location("uChromaEnabled")
    if (uChromaEnabledHandle >= 0) {
      if (chromaKey.enabled) {
        val color = chromaKey.targetColor.toInt()
        val r = Color.red(color) / 255f
        val g = Color.green(color) / 255f
        val b = Color.blue(color) / 255f

        GLES20.glUniform1i(uChromaEnabledHandle, 1)
        val keyLoc = uniforms.location("uChromaKeyColor").let { if (it >= 0) it else uniforms.location("uKeyColor") }
        if (keyLoc >= 0) {
          GLES20.glUniform3f(keyLoc, r, g, b)
        }
        GLES20.glUniform1f(uniforms.location("uChromaSimilarity"), chromaKey.similarity)
        GLES20.glUniform1f(uniforms.location("uChromaSmoothness"), max(0.001f, chromaKey.smoothness))
        GLES20.glUniform1f(uniforms.location("uChromaSpill"), chromaKey.spillSuppression)
        GLES20.glUniform1f(uniforms.location("uChromaEdge"), chromaKey.edgeControl)
        GLES20.glUniform1f(
          uniforms.location("uChromaFgOpacity"),
          chromaKey.foregroundOpacity.coerceIn(0f, 1f)
        )

        // Background: 0 transparent, 1 solid colour, 2 image / video frame (already a 2D texture).
        val requestedMode = ChromaKeyResolver.backgroundModeId(chromaKey)
        val wantsTexture = isBaseLayer && requestedMode == ChromaKeyResolver.BACKGROUND_MODE_TEXTURE
        val bgMode = when {
          wantsTexture && chromaBackgroundTextureId > 0 -> ChromaKeyResolver.BACKGROUND_MODE_TEXTURE
          wantsTexture -> {
            // No background texture available: a transparent key is honest, a black frame is not.
            0
          }
          // Overlays must not sample the main layer's background texture; fall back to transparency.
          !isBaseLayer && requestedMode == ChromaKeyResolver.BACKGROUND_MODE_TEXTURE -> 0
          else -> requestedMode
        }
        GLES20.glUniform1i(uniforms.location("uChromaBgType"), bgMode)
        val bgColor = chromaKey.backgroundColor.toInt()
        val bgR = Color.red(bgColor) / 255f
        val bgG = Color.green(bgColor) / 255f
        val bgB = Color.blue(bgColor) / 255f
        val bgA = Color.alpha(bgColor) / 255f
        GLES20.glUniform4f(uniforms.location("uChromaBgColor"), bgR, bgG, bgB, bgA)
        GLES20.glUniform2f(
          uniforms.location("uChromaBgFit"),
          chromaBackgroundFit[0],
          chromaBackgroundFit[1]
        )
      } else {
        GLES20.glUniform1i(uChromaEnabledHandle, 0)
      }
    }

    // Sampler units are assigned UNCONDITIONALLY, never inside the feature branch above.
    //
    // `uChromaBgTex` is declared by every variant of this fragment shader, including the OES one,
    // and it is referenced by the `uChromaBgType == 2` branch, so the driver keeps it as an active
    // sampler even when `uChromaEnabled` is 0. An unwritten sampler keeps its default value, which
    // is 0 — and on a video frame unit 0 already holds the picture sampler, declared as
    // `samplerExternalOES`. A `sampler2D` and a `samplerExternalOES` resolving to the same texture
    // unit is GL_INVALID_OPERATION (0x502) on the draw call, and a rejected draw is a black frame:
    // that was the all-black export with `glErrors=[0x502]`. Assigning unit 2 here, on every pass,
    // keeps each sampler type on its own unit no matter which features are switched on.
    val bgTexHandle = uniforms.location("uChromaBgTex")
    if (bgTexHandle >= 0) {
      val bgTexture =
        if (chromaKey.enabled && ChromaKeyResolver.backgroundModeId(chromaKey) == ChromaKeyResolver.BACKGROUND_MODE_TEXTURE) {
          chromaBackgroundTextureId
        } else {
          0
        }
      GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + GpuTextureUnits.CHROMA_BG)
      GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, bgTexture)
      GLES20.glUniform1i(bgTexHandle, GpuTextureUnits.CHROMA_BG)
    }
    GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + GpuTextureUnits.PICTURE)

    bindMaskUniforms(program, mask)

    val uColorMatrixHandle = uniforms.location("uColorMatrix")
    val uColorOffsetHandle = uniforms.location("uColorOffset")
    val uUseColorMatrixHandle = uniforms.location("uUseColorMatrix")

    if (uUseColorMatrixHandle >= 0) {
      if (glPair != null) {
        if (uColorMatrixHandle >= 0) GLES20.glUniformMatrix4fv(uColorMatrixHandle, 1, false, glPair.first, 0)
        if (uColorOffsetHandle >= 0) GLES20.glUniform4fv(uColorOffsetHandle, 1, glPair.second, 0)
        GLES20.glUniform1i(uUseColorMatrixHandle, 1)
      } else {
        GLES20.glUniform1i(uUseColorMatrixHandle, 0)
      }
    }
  }

  private fun bindMaskUniforms(program: Int, mask: MaskSettings?) {
    val uniforms = ProgramUniformCache.forProgram(program)
    val enabledLoc = uniforms.location("uMaskEnabled")
    if (enabledLoc < 0) return
    val enabled = GpuMaskUniforms.isEnabled(mask)
    GLES20.glUniform1i(enabledLoc, if (enabled) 1 else 0)
    if (!enabled || mask == null) return
    val shapeLoc = uniforms.location("uMaskShape")
    if (shapeLoc >= 0) GLES20.glUniform1i(shapeLoc, GpuMaskUniforms.shapeId(mask))
    val posLoc = uniforms.location("uMaskPos")
    if (posLoc >= 0) GLES20.glUniform2f(posLoc, mask.posX, mask.posY)
    val sizeLoc = uniforms.location("uMaskSize")
    if (sizeLoc >= 0) GLES20.glUniform2f(sizeLoc, mask.width, mask.height)
    val rotLoc = uniforms.location("uMaskRotation")
    if (rotLoc >= 0) GLES20.glUniform1f(rotLoc, mask.rotation)
    val featherLoc = uniforms.location("uMaskFeather")
    if (featherLoc >= 0) GLES20.glUniform1f(featherLoc, mask.feather)
    val opacityLoc = uniforms.location("uMaskOpacity")
    if (opacityLoc >= 0) GLES20.glUniform1f(opacityLoc, mask.opacity)
    val invLoc = uniforms.location("uMaskInverted")
    if (invLoc >= 0) GLES20.glUniform1i(invLoc, if (mask.isInverted) 1 else 0)
  }

  private fun drawQuad(program: Int) = drawGeometry(program, vertexBuffer, GLES20.GL_TRIANGLE_STRIP, 4)

  private fun drawGeometry(program: Int, buffer: FloatBuffer, mode: Int, vertexCount: Int) {
    GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
    val aPositionHandle = GLES20.glGetAttribLocation(program, "aPosition")
    val aTextureCoordHandle = GLES20.glGetAttribLocation(program, "aTextureCoord")

    if (aPositionHandle >= 0) {
      buffer.position(POSITION_DATA_OFFSET)
      GLES20.glVertexAttribPointer(
        aPositionHandle, 2, GLES20.GL_FLOAT, false,
        TRIANGLE_VERTICES_DATA_STRIDE_BYTES, buffer
      )
      GLES20.glEnableVertexAttribArray(aPositionHandle)
    }

    if (aTextureCoordHandle >= 0) {
      buffer.position(TEXTURE_DATA_OFFSET)
      GLES20.glVertexAttribPointer(
        aTextureCoordHandle, 2, GLES20.GL_FLOAT, false,
        TRIANGLE_VERTICES_DATA_STRIDE_BYTES, buffer
      )
      GLES20.glEnableVertexAttribArray(aTextureCoordHandle)
    }

    GLES20.glDrawArrays(mode, 0, vertexCount)

    if (aPositionHandle >= 0) GLES20.glDisableVertexAttribArray(aPositionHandle)
    if (aTextureCoordHandle >= 0) GLES20.glDisableVertexAttribArray(aTextureCoordHandle)
  }

  fun onContextLost() {
    isInitialized = false
    loggedGlErrorSites.clear()
    loggedEffectPassFailures.clear()
    // Uniform location cache is per-program; on context loss every program is recreated so the
    // cached locations are stale (they point at the old, deleted program names). Drop the cache;
    // the next initGl + bindCommonUniforms / bindMaskUniforms / applyEffect will rebuild it.
    ProgramUniformCache.clearAll()
    colorGradeStage.onContextLost()
    faceWarpStage.onContextLost()
    bodyWarpStage.onContextLost()
    faceBeautyStage.onContextLost()
    retouchStage.onContextLost()
    overlayRetouchStage.onContextLost()
    overlayFaceWarpStage.onContextLost()
    overlayBodyWarpStage.onContextLost()
    overlayFaceBeautyStage.onContextLost()
    arOverlayStage.onContextLost()
    subjectCutoutStage.onContextLost()
    bodyMaskFxStage.onContextLost()
    overlayBodyMaskFxStage.onContextLost()
    rasterBodyMaskStages.values.forEach { it.onContextLost() }
    rasterBodyMaskStages.clear()
    shapeTextureCache.clear()
    textTextureCache.clear()
    stickerTextureCache.clear()
    imageTextureCache.clear()
    proceduralEffectCache.clear()
    text3dGl?.onContextLost()
    proceduralBitmap?.recycle()
    proceduralBitmap = null
    proceduralCanvas = null
    textScratchBitmap?.recycle()
    textScratchBitmap = null
    fboOverlayMap.clear()
    fboOverlayFxMap.clear()
    // The canvas texture is GL state: on context loss the name is dead and must be re-created, and
    // forcing the colour key to MIN_VALUE makes the next frame re-upload instead of trusting a
    // handle that no longer exists.
    projectBackgroundTex = 0
    projectBackgroundArgb = Long.MIN_VALUE
    fboChromaBackground.release()
    chromaBackgroundBitmaps.clear()
    fboCutoutBackground.release()
    fboTransitionA.release()
    fboTransitionB.release()
    shaderTransitions.onContextLost()
    if (nativeHandle != 0L) {
      NativeRenderBridge.onContextLost(nativeHandle)
    }
  }

  fun release() {
    colorGradeStage.release()
    faceWarpStage.release()
    bodyWarpStage.release()
    faceBeautyStage.release()
    retouchStage.release()
    overlayRetouchStage.release()
    overlayFaceWarpStage.release()
    overlayBodyWarpStage.release()
    overlayFaceBeautyStage.release()
    arOverlayStage.release()
    subjectCutoutStage.release()
    bodyMaskFxStage.release()
    overlayBodyMaskFxStage.release()
    rasterBodyMaskStages.values.forEach { it.release() }
    rasterBodyMaskStages.clear()
    com.example.engine.effects.BodyLayerBitmapRegistry.clear()
    fboChromaBackground.release()
    fboCutoutBackground.release()
    fboMain2D.release()
    fboTransitionA.release()
    fboTransitionB.release()
    shaderTransitions.release()
    fboA.release()
    fboB.release()

    for (fbo in fboOverlayMap.values) {
      fbo.release()
    }
    fboOverlayMap.clear()

    for (fbo in fboOverlayFxMap.values) {
      fbo.release()
    }
    fboOverlayFxMap.clear()

    val texturesToDelete = mutableListOf<Int>()
    // Chroma background textures too: the old bare chromaBackgroundBitmaps.clear() above
    // (without this loop) leaked up to 33 MB of GL texture per 4K background for the life of
    // the EGL context — invalidateAll() deletes them correctly, release() did not.
    for (c in chromaBackgroundBitmaps.values) texturesToDelete.add(c.texId)
    for (s in shapeTextureCache.values) texturesToDelete.add(s.texId)
    for (t in textTextureCache.values) texturesToDelete.add(t.texId)
    for (s in stickerTextureCache.values) texturesToDelete.add(s.texId)
    for (i in imageTextureCache.values) texturesToDelete.add(i.texId)
    for (fx in proceduralEffectCache.values) texturesToDelete.add(fx.texId)
    if (projectBackgroundTex != 0) texturesToDelete.add(projectBackgroundTex)

    if (texturesToDelete.isNotEmpty()) {
      GLES20.glDeleteTextures(texturesToDelete.size, texturesToDelete.toIntArray(), 0)
    }
    text3dGl?.release()
    text3dGl = null
    shapeTextureCache.clear()
    textTextureCache.clear()
    stickerTextureCache.clear()
    imageTextureCache.clear()
    proceduralEffectCache.clear()
    chromaBackgroundBitmaps.clear()
    projectBackgroundTex = 0
    projectBackgroundArgb = Long.MIN_VALUE
    proceduralBitmap?.recycle()
    proceduralBitmap = null
    proceduralCanvas = null
    textScratchBitmap?.recycle()
    textScratchBitmap = null

    if (program2D != 0) {
      GLES20.glDeleteProgram(program2D)
      program2D = 0
    }
    if (programOes != 0) {
      GLES20.glDeleteProgram(programOes)
      programOes = 0
    }
    if (programTransition != 0) {
      GLES20.glDeleteProgram(programTransition)
      programTransition = 0
    }
    if (programEffect != 0) {
      GLES20.glDeleteProgram(programEffect)
      programEffect = 0
    }
    if (programBlit != 0) {
      GLES20.glDeleteProgram(programBlit)
      programBlit = 0
    }
    if (programStab2D != 0) {
      GLES20.glDeleteProgram(programStab2D)
      programStab2D = 0
    }
    if (programStabOes != 0) {
      GLES20.glDeleteProgram(programStabOes)
      programStabOes = 0
    }

    // GL program names are small integers the driver RECYCLES: a later re-initGl() on this
    // instance could bind a NEW program while ProgramUniformCache still handed out the OLD
    // program's cached uniform locations (wrong uniform writes, no guaranteed GL error).
    // Drop the cache together with the programs.
    ProgramUniformCache.clearAll()
    isInitialized = false
    if (nativeHandle != 0L) {
      NativeRenderBridge.release(nativeHandle)
      nativeHandle = 0L
    }
    Log.d(TAG, "GpuCompositionRenderer & Native Engine cleanly released")
  }

  /**
   * Same effect chain as the main clip: face mesh, body pose warp, face beauty.
   * Each layer uses its own stage instances so textures are not released out from under another layer.
   */
  private fun applyTrackedEffects(
    clip: VideoClip,
    frame: ComposedFrame,
    srcTex: Int,
    width: Int,
    height: Int,
    timelinePosMs: Long,
    blocking: Boolean,
    placement: com.ahstudio.face.deformation.FaceWarpMapper.Placement,
    face: FaceWarpStage,
    body: BodyWarpStage,
    beauty: FaceBeautyStage,
    retouch: RetouchStage,
    bodyMask: BodyMaskFxStage? = null,
    maskStage: SubjectCutoutStage? = null,
  ): Int {
    val faceTex = face.apply(
      clip = clip,
      timelinePosMs = timelinePosMs,
      srcTex = srcTex,
      width = width,
      height = height,
      blocking = blocking,
      placementOverride = placement
    )
    if (BodyWarpRegistry.paramsFor(clip.id, includeDraft = !blocking)?.let { p ->
        p.reshape > 0.001f || p.waist > 0.001f || p.legs > 0.001f || p.shoulders > 0.001f || p.proportions > 0.001f
      } == true || RetouchEngineHost.stateOf(clip.id)?.faces?.values?.any { f ->
        f.body.values.any { it > 0.001f }
      } == true) {
      maskStage?.ensureMask(
        clipId = clip.id,
        srcTex = faceTex,
        analysisAspect = width.toFloat() / height.coerceAtLeast(1),
        analysisRotation = 0,
        frameKeyUs = timelinePosMs * 1000L,
        blocking = blocking,
      )
    }
    val bodyTex = body.apply(
      clip = clip,
      timelinePosMs = timelinePosMs,
      srcTex = faceTex,
      width = width,
      height = height,
      blocking = blocking,
      placementOverride = placement
    )
    // Use the same draft/committed resolver as the main clip, including export.
    val maskTex = if (bodyMask != null && maskStage != null) {
      bodyMask.apply(
        clipId = clip.id,
        params = bodyMaskParamsFor(clip.id, frame, blocking),
        srcTex = bodyTex,
        width = width,
        height = height,
        maskStage = maskStage,
        frameKeyUs = timelinePosMs * 1000L,
        blocking = blocking,
      )
    } else bodyTex
    return beauty.apply(
      clip = clip,
      timelinePosMs = timelinePosMs,
      srcTex = maskTex,
      width = width,
      height = height,
      blocking = blocking,
      placementOverride = placement
    ).let { beautyTex ->
      // Master Retouch for overlay clips (same chain, own stage instance).
      retouch.apply(
        clip = clip,
        timelinePosMs = timelinePosMs,
        srcTex = beautyTex,
        width = width,
        height = height,
        blocking = blocking,
        placementOverride = placement
      )
    }
  }

  /** Copies an effect-stage texture back into the overlay's own framebuffer before the next overlay reuses the stage. */
  private fun settleOverlayTexture(clipId: String, rawTex: Int, processed: Int, width: Int, height: Int): Int {
    if (processed <= 0 || processed == rawTex) return if (rawTex > 0) rawTex else processed
    val fbo = fboOverlayMap[clipId] ?: return processed
    if (fbo.getTextureId() == processed) return processed
    fbo.bind()
    GLES20.glViewport(0, 0, width, height)
    GLES20.glDisable(GLES20.GL_BLEND)
    // A failed settle blit leaves the overlay FBO at its previous/cleared content — returning it
    // would swap a working (gated) stage output for stale or black pixels. Keep the stage output
    // instead: it is the one texture this frame actually drew.
    val settled = blitToSurface(processed, flipY = false)
    fbo.unbind()
    return if (settled) fbo.getTextureId() else processed
  }

  /**
   * Draws [textureId] over the CURRENTLY BOUND framebuffer. Returns TRUE only when the quad was
   * actually drawn and raised no GL error — FALSE means the destination kept its previous or
   * cleared content, and the caller must NOT count the frame as presented (that unconditional
   * adoption was the presented-black class behind the Body Effects preview bug).
   */
  private fun blitToSurface(textureId: Int, flipY: Boolean, flipX: Boolean = false): Boolean {
    if (programBlit == 0 || textureId <= 0) return false
    GLES20.glUseProgram(programBlit)

    val uniforms = ProgramUniformCache.forProgram(programBlit)
    val uMVPMatrixHandle = uniforms.location("uMVPMatrix")
    val uTexMatrixHandle = uniforms.location("uTexMatrix")
    val uFlipYHandle = uniforms.location("uFlipY")
    val uFlipXHandle = uniforms.location("uFlipX")
    val uTextureHandle = uniforms.location("uTexture")

    val identity = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    if (uMVPMatrixHandle >= 0) GLES20.glUniformMatrix4fv(uMVPMatrixHandle, 1, false, identity, 0)
    if (uTexMatrixHandle >= 0) GLES20.glUniformMatrix4fv(uTexMatrixHandle, 1, false, identity, 0)
    if (uFlipYHandle >= 0) GLES20.glUniform1i(uFlipYHandle, if (flipY) 1 else 0)
    if (uFlipXHandle >= 0) GLES20.glUniform1i(uFlipXHandle, if (flipX) 1 else 0)

    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
    if (uTextureHandle >= 0) GLES20.glUniform1i(uTextureHandle, 0)

    drawQuad(programBlit)
    val clean = !checkDrawErrors("blitToSurface", programBlit, GLES20.GL_TEXTURE_2D, textureId)
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
    return clean
  }

  /**
   * Applies the POST-PROCESS effect stack that targets ONE clip to that clip's own texture, so a
   * Video/Photo effect committed (or drafted) on an image or an overlay renders on that layer
   * only - the same shader programs, uniforms and failure contract the composite-wide pass uses.
   *
   * The pass ping-pongs between the clip's own two FBOs (never fboA/fboB - the composite-wide
   * pass claims those later in the same frame). THE BLACK-FRAME RULE, per-layer: the output FBO
   * is cleared to TRANSPARENT black before the draw (the layer may be a PNG), and a draw that
   * fails must not hand back that cleared texture - the previous (un-effected) layer texture is
   * kept instead and the failure is logged, exactly like the composite pass keeps the composed
   * frame when one of its effect draws fails.
   */
  private fun applyLayerEffectStack(
    clipId: String,
    effects: List<com.example.engine.composition.ComposedEffect>,
    srcTexId: Int,
    viewportWidth: Int,
    viewportHeight: Int
  ): Int {
    if (effects.isEmpty() || srcTexId <= 0 || programEffect == 0) return srcTexId
    var currentInput = srcTexId
    GLES20.glDisable(GLES20.GL_BLEND)
    for (effect in effects) {
      val ping = fboOverlayFxMap.getOrPut("$clipId\u0000fx0") { GlFramebuffer() }
      val pong = fboOverlayFxMap.getOrPut("$clipId\u0000fx1") { GlFramebuffer() }
      // Never draw into the texture the pass reads (GL feedback loop, undefined output): the
      // input is either the overlay's processOverlayVideoTo2D texture (fboOverlayMap) or the
      // OTHER member of this pair, so one advance always lands on a different texture.
      val outputFbo = if (currentInput == ping.getTextureId()) pong else ping
      outputFbo.setup(viewportWidth, viewportHeight)
      outputFbo.bind()
      GLES20.glViewport(0, 0, viewportWidth, viewportHeight)
      GLES20.glClearColor(0.0f, 0.0f, 0.0f, 0.0f)
      GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
      GLES20.glDisable(GLES20.GL_BLEND)
      val drewEffect = applyEffect(
        effectType = effect.effectType,
        intensity = effect.intensity,
        timeSec = effect.timeInEffectMs / 1000f,
        inputTexId = currentInput,
        viewportWidth = viewportWidth,
        viewportHeight = viewportHeight
      )
      outputFbo.unbind()
      if (drewEffect) {
        currentInput = outputFbo.getTextureId()
      } else {
        val detail = "layer effect ${effect.effectType} on clip $clipId drew nothing (programEffect=${
          if (programEffect != 0) "linked" else "MISSING"
        }, glDetail=${frameGlErrorDetail ?: "none"})"
        if (loggedLayerEffectFailures.add(effect.effectType.name)) {
          Log.e(TAG, "$detail - keeping the un-effected layer instead of a cleared one")
        }
        // currentInput stays on the last good texture: a failed draw leaves its output FBO with
        // cleared content that must never be adopted as the layer.
      }
    }
    return currentInput
  }

  /**
   * Runs one post-process shader effect over [inputTexId] into the CURRENTLY BOUND framebuffer.
   *
   * Returns TRUE when the effect quad was actually drawn (the program exists and the draw raised
   * no GL error). FALSE means the destination kept its cleared content - the caller must NOT
   * adopt it as the frame (that adoption was the black-preview bug this contract fixes); the
   * composed frame is kept instead and the failure is reported.
   */
  private fun applyEffect(
    effectType: EffectType,
    intensity: Float,
    timeSec: Float,
    inputTexId: Int,
    viewportWidth: Int,
    viewportHeight: Int
  ): Boolean {
    if (programEffect == 0) return false
    val errorsBefore = frameGlErrors.size
    GLES20.glUseProgram(programEffect)

    val uniforms = ProgramUniformCache.forProgram(programEffect)
    val uMVPMatrixHandle = uniforms.location("uMVPMatrix")
    val uTexMatrixHandle = uniforms.location("uTexMatrix")
    val uTextureHandle = uniforms.location("uTexture")
    val uEffectTypeHandle = uniforms.location("uEffectType")
    val uIntensityHandle = uniforms.location("uIntensity")
    val uTimeHandle = uniforms.location("uTime")
    val uTexelSizeHandle = uniforms.location("uTexelSize")

    val identity = FloatArray(16)
    Matrix.setIdentityM(identity, 0)
    if (uMVPMatrixHandle >= 0) GLES20.glUniformMatrix4fv(uMVPMatrixHandle, 1, false, identity, 0)
    if (uTexMatrixHandle >= 0) GLES20.glUniformMatrix4fv(uTexMatrixHandle, 1, false, identity, 0)

    val glEffectType = shaderConstantFor(effectType)

    if (uEffectTypeHandle >= 0) GLES20.glUniform1i(uEffectTypeHandle, glEffectType)
    if (uIntensityHandle >= 0) GLES20.glUniform1f(uIntensityHandle, intensity)
    if (uTimeHandle >= 0) GLES20.glUniform1f(uTimeHandle, timeSec)
    if (uTexelSizeHandle >= 0) GLES20.glUniform2f(uTexelSizeHandle, 1.0f / max(1, viewportWidth), 1.0f / max(1, viewportHeight))

    GLES20.glDisable(GLES20.GL_BLEND)
    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, inputTexId)
    if (uTextureHandle >= 0) GLES20.glUniform1i(uTextureHandle, 0)

    drawQuad(programEffect)
    checkDrawErrors("postProcessEffect", programEffect, GLES20.GL_TEXTURE_2D, inputTexId)
    // The draw is honest only when it raised no GL error: a failing draw leaves the destination
    // cleared, which the caller must never present as the frame.
    return frameGlErrors.size == errorsBefore
  }

  fun invalidateClip(clipId: String) {
    textTextureCache.remove(clipId)?.let {
      if (it.texId > 0) {
        GLES20.glDeleteTextures(1, intArrayOf(it.texId), 0)
      }
    }
    stickerTextureCache.remove(clipId)?.let {
      if (it.texId > 0) {
        GLES20.glDeleteTextures(1, intArrayOf(it.texId), 0)
      }
    }
    imageTextureCache.remove(clipId)?.let {
      if (it.texId > 0) {
        GLES20.glDeleteTextures(1, intArrayOf(it.texId), 0)
      }
    }
  }

  fun invalidateAll() {
    for ((_, texture) in shapeTextureCache) {
      if (texture.texId > 0) GLES20.glDeleteTextures(1, intArrayOf(texture.texId), 0)
    }
    shapeTextureCache.clear()
    for ((_, item) in textTextureCache) {
      if (item.texId > 0) GLES20.glDeleteTextures(1, intArrayOf(item.texId), 0)
    }
    textTextureCache.clear()
    for ((_, item) in stickerTextureCache) {
      if (item.texId > 0) GLES20.glDeleteTextures(1, intArrayOf(item.texId), 0)
    }
    stickerTextureCache.clear()
    for ((_, item) in imageTextureCache) {
      if (item.texId > 0) GLES20.glDeleteTextures(1, intArrayOf(item.texId), 0)
    }
    imageTextureCache.clear()
    for ((_, item) in proceduralEffectCache) {
      if (item.texId > 0) GLES20.glDeleteTextures(1, intArrayOf(item.texId), 0)
    }
    proceduralEffectCache.clear()
    for ((_, texture) in chromaBackgroundBitmaps) {
      if (texture.texId > 0) GLES20.glDeleteTextures(1, intArrayOf(texture.texId), 0)
    }
    chromaBackgroundBitmaps.clear()
    for ((_, fbo) in fboOverlayMap) {
      fbo.release()
    }
    fboOverlayMap.clear()
    for ((_, fbo) in fboOverlayFxMap) {
      fbo.release()
    }
    fboOverlayFxMap.clear()
  }
}
