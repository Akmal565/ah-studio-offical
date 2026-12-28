package com.example.engine.retouch.video

import com.ahstudio.face.deformation.WarpOp
import com.example.engine.retouch.mesh.RetouchFaceMesh

/**
 * Per-frame retouch render plans. Pure data: the category engines compute these from
 * (RetouchState, detected geometry) and the GL stage consumes them. Because the SAME builder
 * runs for preview and export, preview/export parity is structural, not tested-by-luck.
 */
data class FrameRetouchPlan(
  val clipId: String,
  val timelinePosMs: Long,
  val masterIntensity: Float,
  val maskFeather: Float,
  val order: List<String>,
  val faces: List<FaceRetouchPlan>,
  val cleanup: CleanupPlan?,
  val notes: List<String> = emptyList(),
  /** Ambient positional lights with no owning face plan this frame (no detected face, or every
   *  detected face bound to a different slot). Face-anchored lights ride along and are resolved
   *  by the stage against the fallback face anchor, so relighting shows across the whole clip. */
  val manualLighting: LightingPlan? = null,
) {
  val isEmpty: Boolean get() = faces.all { it.isInactive } && cleanup == null && manualLighting == null
}

data class FaceRetouchPlan(
  val faceKey: String,
  val mesh: RetouchFaceMesh,
  /** Warp ops (normalized frame space, y down) executed through the existing FaceWarpPass. */
  val warpOps: List<WarpOp>,
  val skin: SkinPlan?,
  val beauty: BeautyPlan?,
  val makeup: MakeupPlan?,
  val hair: HairPlan?,
  val lighting: LightingPlan?,
) {
  val isInactive: Boolean
    get() = warpOps.isEmpty() && skin == null && beauty == null && makeup == null && hair == null && lighting == null
}

/** Frequency-separation skin pass uniforms (all values are final shader inputs). */
data class SkinPlan(
  val smooth: Float,
  val blemish: Float,
  val acne: Float,
  val poreKeep: Float,
  val wrinkle: Float,
  val textureRestore: Float,
  val toneEven: Float,
  val darkCircle: Float,
  val adaptive: Float,
  val detail: Float,
  val lowFreq: Float,
  val highFreq: Float,
  /** Natural Enhance: gentle combined LF+HF pass tuned to avoid plastic skin. */
  val natural: Float,
  /** Painted localized-correction mask slot index; -1 = none. */
  val brushMaskIndex: Int,
  val localized: Float,
  // ---- SKIN LOOK PRESETS (Natural / Smooth / Soft / Fair / Warm / Golden / Rosy / Bright /
  // Fresh) + their ten adjustments. All default to 0 = no look, so every existing construction
  // site and every stored project renders exactly as before.
  /** Overall preset intensity: cross-fades the skin-confined tone grade (0 = pass-through). */
  val lookAmount: Float = 0f,
  /** Skin brightness lift (0..1), highlight protected. */
  val toneBrightness: Float = 0f,
  /** Exposure in stops (-1..1). */
  val toneExposure: Float = 0f,
  /** Contrast around mid-grey (-1..1). */
  val toneContrast: Float = 0f,
  /** Saturation around luma (-1..1). */
  val toneSaturation: Float = 0f,
  /** Preset warmth - amber red/blue balance (-1..1). */
  val toneWarmth: Float = 0f,
  /** User temperature offset, additive with [toneWarmth] in the shader (-1..1). */
  val toneTemperature: Float = 0f,
  /** Green/magenta balance (-1..1, + = magenta). */
  val toneTint: Float = 0f,
  /** Skin tone: -1 pale/cool <-> +1 tan/warm chroma, luma preserved (-1..1). */
  val toneSkinTone: Float = 0f,
) {
  /**
   * True when this skin plan actually asks the shader to change pixels - the frequency-separation
   * tools OR the skin-look grade. Used by the export guard, which must throw when an ACTIVE skin
   * effect cannot be rendered, and must NOT throw for an export whose only retouch is makeup /
   * hair / beauty / lighting.
   */
  val rendersSkin: Boolean
    // Negative brightness is a real grade too (darkening) - the `> 0f` here used to report a
    // darkened skin plan as "not rendering skin", mis-accounting the export guard.
    get() = !isEmptyLookOnly || lookAmount > 0f || toneBrightness != 0f ||
      toneExposure != 0f || toneContrast != 0f || toneSaturation != 0f || toneWarmth != 0f ||
      toneTemperature != 0f || toneTint != 0f || toneSkinTone != 0f

  /** True when the plan only carries a skin look at 0 intensity (nothing to render). */
  val isEmptyLookOnly: Boolean
    get() = lookAmount <= 0f &&
      smooth == 0f && blemish == 0f && acne == 0f && poreKeep == 0f && wrinkle == 0f &&
      textureRestore == 0f && toneEven == 0f && darkCircle == 0f && adaptive == 0f &&
      detail == 0f && lowFreq == 0f && highFreq == 0f && natural == 0f && localized == 0f
}

/** Eyes / lips / teeth pass uniforms. */
data class BeautyPlan(
  val eyeBrighten: Float,
  val eyeSharpen: Float,
  val irisEnhance: Float,
  val irisDetail: Float,
  val eyeWhiteCorrect: Float,
  val eyeBag: Float,
  val eyelid: Float,
  val eyeSymmetry: Float,
  val eyeGlow: Float,
  val eyelash: Float,
  val teethWhiten: Float,
  val teethBrighten: Float,
  val teethDetail: Float,
  val teethNatural: Float,
  val lipColorR: Float, val lipColorG: Float, val lipColorB: Float,
  val lipColorAmount: Float,
  val lipSmooth: Float,
  val lipDefinition: Float,
  val lipGloss: Float,
  val lipBrightness: Float,
  val lipSymmetry: Float,
)

/** One compositing layer of the makeup pass. */
data class MakeupLayer(
  /** MaskBake channel (0..7) or >=8 for the painted custom-mask slot. */
  val maskChannel: Int,
  val r: Float, val g: Float, val b: Float,
  val opacity: Float,
  val blendMode: Int,   // 0 normal 1 multiply 2 overlay 3 softlight 4 screen 5 color
  val finish: Int,      // 0 matte 1 satin 2 gloss
  val gradient: Int,    // 0 flat 1 radial-cheek 2 top-anchored 3 lip-band 4 lid-band 5 t-zone
  val matteHF: Float,
  /** Chroma transfer from the underlying skin (skin-tone matching). 0 = none. */
  val chromaTransfer: Float,
)

data class MakeupPlan(val layers: List<MakeupLayer>, val customMaskIndex: Int)

/** Hair pass plan: color work inside the brush/color-seeded hair mask. */
data class HairPlan(
  val targetR: Float, val targetG: Float, val targetB: Float,
  val colorAmount: Float,
  val smooth: Float,
  val flyaway: Float,
  val shine: Float,
  val greyCoverage: Float,
  val rootColorR: Float, val rootColorG: Float, val rootColorB: Float, val rootColor: Float,
  val highlight: Float,
  val density: Float,
  val frizz: Float,
  val detail: Float,
  /** Volume: root-anchored strand-fullness shaping (darkens strand pixels vs the local mean). */
  val volume: Float = 0f,
  /** Brush-mask slot index; -1 = no painted mask (color tools then use the full hair-color seed). */
  val brushMaskIndex: Int,
)

/**
 * One resolved positional relight source (frame-time evaluated by RelightLights: keyframes
 * applied, values clamped). Pure Kotlin so the JVM harness can verify the geometry math that
 * the shader mirrors.
 *
 * Coordinates are normalized frame space with y pointing UP (GL vUv space). Manual lights
 * carry their absolute [x]/[y]; face-anchored lights carry [offsetX]/[offsetY] in face-width
 * units from the face center and the stage resolves them against the per-frame tracked mesh -
 * face tracking only anchors the CENTER, it never restricts the light mask.
 */
data class PositionalLight(
  val id: String,
  val bindFace: Boolean,
  val x: Float,
  val y: Float,
  val offsetX: Float,
  val offsetY: Float,
  /** Base radius as a fraction of the frame's smaller dimension. */
  val radius: Float,
  /** Independent horizontal/vertical multipliers on the base radius. */
  val spreadX: Float,
  val spreadY: Float,
  /** Ellipse rotation in degrees (screen space). */
  val rotationDeg: Float,
  val intensity: Float,
  val feather: Float,
  val falloff: Float,
  val temperature: Float,
  val colorR: Float,
  val colorG: Float,
  val colorB: Float,
  /** Resolved center (vUv space) - filled by the stage for face-anchored lights. */
  val resolvedX: Float = x,
  val resolvedY: Float = y,
) {
  fun isActive(): Boolean = intensity > 0.001f
}

/** Relighting pass uniforms (normals come from the mesh depth proxy texture). */
data class LightingPlan(
  val lightDirX: Float, val lightDirY: Float, val lightDirZ: Float,
  val intensity: Float,
  val softness: Float,
  val temperature: Float,
  val shadowRecovery: Float,
  val highlightControl: Float,
  val relight3d: Float,
  val backgroundBalance: Float,
  val faceExposure: Float,
  val portraitContrast: Float,
  /** Frontal fill light strength (Face Light tool). */
  val fillLight: Float = 0f,
  /** Independent positional light sources (see [PositionalLight]). */
  val lights: List<PositionalLight> = emptyList(),
)

/** Clip-level cleanup (CPU content-aware fill executed by the stage via RetouchNative). */
data class CleanupPlan(
  val strokesEpoch: Long,
  val intensity: Float,
  val bindToFace: Boolean,
  /** Additional auto-detected spot boxes (normalized) from the face-spot detector. */
  val autoSpots: List<FloatArray> = emptyList(),
)
