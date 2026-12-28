package com.example.engine.retouch.state

import com.example.engine.retouch.core.RetouchCategory
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Persisted Master Retouch state for ONE clip. Stored as JSON in `VideoClip.retouchJson`, so it
 * saves, restores, undoes/redoes, splits and exports with the timeline (same contract as
 * `colorGradeJson` / `faceReshape`).
 *
 * Every field has a default so legacy project JSON (without the field) decodes unchanged -
 * that is the backward-compatibility mechanism used by every other clip-embedded payload.
 *
 * Tool intensities are maps keyed by catalog tool id; an ABSENT key means "at default" and a
 * reset simply removes the key. Structural data (brush strokes, makeup colors/styles, light
 * configuration) lives in typed fields.
 */
@Serializable
data class RetouchState(
  val version: Int = CURRENT_VERSION,
  val enabled: Boolean = true,
  val masterIntensity: Float = 1f,
  val quality: String = "auto",
  /** One entry per face slot (stable key from FaceIdentityTracker, or [FACE_PRIMARY]). */
  val faces: Map<String, RetouchFaceState> = emptyMap(),
  /** Category processing order override (category ids). Empty = default order. */
  val order: List<String> = emptyList(),
  /** Advanced tools (sculpt_refine, mask_feather, temporal). Master strength is [masterIntensity]. */
  val advanced: Map<String, Float> = emptyMap(),
  /** Clip-level cleanup strokes (not per-face: removals are usually scene-level). */
  val cleanup: RetouchCleanupState = RetouchCleanupState(),
) {
  fun isIdentity(): Boolean =
    masterIntensity == 1f && quality == "auto" && order.isEmpty() &&
      advanced.values.all { it == 0f } &&
      faces.values.all { it.isIdentity() } && cleanup.isIdentity()

  /** State for [faceKey], creating/merging nothing when absent (read path). */
  fun faceState(faceKey: String): RetouchFaceState = faces[faceKey] ?: RetouchFaceState()

  fun withFaceState(faceKey: String, state: RetouchFaceState): RetouchState =
    copy(faces = if (state.isIdentity()) faces - faceKey else faces + (faceKey to state))

  fun numberOfEditedFaces(): Int = faces.count { !it.value.isIdentity() }

  fun editedCategories(): Set<RetouchCategory> {
    val out = HashSet<RetouchCategory>()
    faces.values.forEach { out.addAll(it.editedCategories()) }
    if (!cleanup.isIdentity()) out.add(RetouchCategory.CLEANUP)
    if (advanced.values.any { it != 0f } || order.isNotEmpty() || masterIntensity != 1f || quality != "auto") {
      out.add(RetouchCategory.ADVANCED)
    }
    return out
  }

  companion object {
    const val CURRENT_VERSION = 1
    /** Face slot used when the user edits without picking a specific detected face. */
    const val FACE_PRIMARY = "primary"
    /**
     * Multi-face targeting (spec section 9): the "All Faces" chip. A state entry stored under
     * this key is bound by [com.example.engine.retouch.video.RetouchFrameProcessor] to EVERY
     * detected face of the frame, after per-person keys and [FACE_PRIMARY] took their
     * precedence - so a preset applied to all faces still respects a per-face retouch the user
     * set on one person, and faces that enter the scene later pick the shared look up without
     * re-tapping.
     */
    const val FACE_ALL = "all"
    val DEFAULT = RetouchState()
  }
}

/** Per-face retouch parameters. Category maps: toolId -> intensity. */
@Serializable
data class RetouchFaceState(
  val skin: Map<String, Float> = emptyMap(),
  val face: Map<String, Float> = emptyMap(),
  val eyes: Map<String, Float> = emptyMap(),
  val lips: Map<String, Float> = emptyMap(),
  /** Eyes & Lips color tools (toolId -> ARGB), e.g. "color" -> lip color. */
  val colors: Map<String, Long> = emptyMap(),
  /** Painted brush strokes per toolId ("localized" skin, "custom" makeup, "hair", "body"). */
  val strokes: Map<String, List<RetouchStroke>> = emptyMap(),
  val makeup: RetouchMakeupState = RetouchMakeupState(),
  val hair: RetouchHairState = RetouchHairState(),
  val body: Map<String, Float> = emptyMap(),
  val lighting: RetouchLightingState = RetouchLightingState(),
  /**
   * Active SKIN LOOK preset id (natural / smooth / soft / fair / warm / golden / rosy / bright /
   * fresh), or null when no skin preset is applied. A skin look is ONE mutually exclusive preset
   * per face - the configured effect plus the user's [skinAdjust] overrides are evaluated by
   * [com.example.engine.retouch.skin.SkinLookPresets] and rendered by the shared skin pass, so
   * preview and export consume exactly the same values.
   */
  val skinLook: String? = null,
  /**
   * User overrides for the active skin look's adjustments (keys from
   * [com.example.engine.retouch.skin.SkinLookPresets.ADJUSTMENT_KEYS]). An ABSENT key means "use
   * the preset's configured value", so a preset tap never stores a wall of defaults and the
   * effective value always reads back correctly after a project reload.
   */
  val skinAdjust: Map<String, Float> = emptyMap(),
) {
  /**
   * Serve-strength decay (2026-12-28, BUG-B mask-drift fix): during playback the retouch stage
   * can be served a mesh from the nearest-hold window (analyzed for a moment up to the hold
   * window away from the frame on screen). This returns a copy with every STRENGTH value scaled
   * by [scale] so a lagging mask fades instead of sitting at full strength off the face.
   * Identity/style fields (styles, colours, brush strokes) are NOT strengths and stay intact;
   * scale >= 1 returns `this` untouched (the common paused/export path).
   */
  fun decayed(scale: Float): RetouchFaceState {
    if (scale >= 0.999f) return this
    fun Map<String, Float>.scaled() = if (isEmpty()) this else entries.associate { (k, v) -> k to v * scale }
    return copy(
      skin = skin.scaled(),
      face = face.scaled(),
      eyes = eyes.scaled(),
      lips = lips.scaled(),
      body = body.scaled(),
      makeup = makeup.copy(intensities = makeup.intensities.scaled()),
      hair = hair.copy(intensities = hair.intensities.scaled()),
      lighting = lighting.copy(intensities = lighting.intensities.scaled()),
      // The look's intensity override scales like every other strength; ABSENT keys keep the
      // preset-recipe semantics for untouched knobs, so only an explicitly written intensity
      // is scaled.
      skinAdjust = skinAdjust.scaled(),
    )
  }

  fun isIdentity(): Boolean =
    skin.values.all { it == 0f } && face.values.all { it == 0f } &&
      eyes.values.all { it == 0f } && lips.values.all { it == 0f } && colors.isEmpty() &&
      strokes.values.all { it.isEmpty() } &&
      makeup.isIdentity() && hair.isIdentity() &&
      body.values.all { it == 0f } && lighting.isIdentity() &&
      // A selected skin look is part of the state even at intensity 0 (dragging the Intensity
      // slider to 0 must not silently forget the preset). At 0 the skin engine returns NO plan
      // ([com.example.engine.retouch.skin.SkinRetouchEngine.buildForFace]), so the frame is a
      // byte-exact pass-through - "intensity 0 = original" holds through the render path, not
      // by deleting the user's selection.
      skinLook == null

  fun categoryMap(category: RetouchCategory): Map<String, Float> = when (category) {
    RetouchCategory.SKIN -> skin
    RetouchCategory.FACE -> face
    RetouchCategory.EYES_LIPS -> eyes + lips
    RetouchCategory.BODY -> body
    else -> emptyMap()
  }

  fun editedCategories(): Set<RetouchCategory> {
    val out = HashSet<RetouchCategory>()
    // A skin LOOK preset is a skin edit even though it writes no per-tool value: the export
    // prewarm (RetouchStateCodec.requiresFaceTracking -> ExportTrackingPrewarm) must warm face
    // tracking for it, exactly like a slider edit. Without this a preset-only clip would export
    // through the un-warmed (inline, blocking) detection path.
    if (skin.values.any { it != 0f } || skinLook != null) out.add(RetouchCategory.SKIN)
    if (face.values.any { it != 0f }) out.add(RetouchCategory.FACE)
    if (eyes.values.any { it != 0f } || lips.values.any { it != 0f }) out.add(RetouchCategory.EYES_LIPS)
    if (!makeup.isIdentity()) out.add(RetouchCategory.MAKEUP)
    if (!hair.isIdentity()) out.add(RetouchCategory.HAIR)
    if (body.values.any { it != 0f }) out.add(RetouchCategory.BODY)
    if (!lighting.isIdentity()) out.add(RetouchCategory.RELIGHTING)
    return out
  }
}

@Serializable
data class RetouchMakeupState(
  /** toolId -> style id (e.g. "foundation" -> "matte"). */
  val styles: Map<String, String> = emptyMap(),
  /** toolId -> ARGB color. */
  val colors: Map<String, Long> = emptyMap(),
  /** toolId -> intensity. */
  val intensities: Map<String, Float> = emptyMap(),
) {
  fun isIdentity(): Boolean = styles.isEmpty() && colors.isEmpty() && intensities.values.all { it == 0f }
  fun intensityOf(toolId: String): Float = intensities[toolId] ?: 0f
  fun colorOf(toolId: String): Long? = colors[toolId]
  fun styleOf(toolId: String): String? = styles[toolId]
}

@Serializable
data class RetouchHairState(
  val intensities: Map<String, Float> = emptyMap(),
  val colorArgb: Long? = null,
  /** Mask epoch: bumped whenever the hair strokes change so baked masks are invalidated. */
  val maskEpoch: Long = 0L,
) {
  fun isIdentity(): Boolean = intensities.values.all { it == 0f } && colorArgb == null
}

/** A painted stroke in normalized frame coordinates (x,y pairs, 0..1, y down). */
@Serializable
data class RetouchStroke(
  val points: List<Float> = emptyList(),
  val radius: Float = 0.04f,
  val mode: String = MODE_REMOVE,
  val epoch: Long = 0L,
) {
  fun isValid(): Boolean = points.size >= 2 && points.size % 2 == 0
  fun pointCount(): Int = points.size / 2

  companion object {
    const val MODE_REMOVE = "remove"
    const val MODE_SELECT = "select"
  }
}

@Serializable
data class RetouchLightingState(
  val intensities: Map<String, Float> = emptyMap(),
  /** Light direction in degrees; azimuth 0 = from camera right, elevation 0 = horizontal. */
  val azimuth: Float = 315f,
  val elevation: Float = 40f,
  val softness: Float = 0.5f,
  val temperature: Float = 0f,
  val shadow: Float = 0.3f,
  val highlight: Float = 0.3f,
  /**
   * Independent positional light sources rendered by the shared relighting pass (preview AND
   * export). Each light keeps its own geometry, look and keyframes; editing one light never
   * touches another. Empty = legacy behavior (directional face-masked lighting only).
   */
  val lights: List<RelightSource> = emptyList(),
) {
  // Audit E8: the dead `radius` (no uRadius uniform) and never-written `preset` fields were
  // removed. Old JSON carrying those keys still decodes (ignoreUnknownKeys = true).
  //
  // Fix (retouch audit B1, HIGH): isIdentity() previously compared only `intensities` and the
  // positional `lights` — the six manual face-level scalars the Relighting workspace's
  // "Light Softness" / "Light Range" sliders write (softness/elevation, plus azimuth /
  // temperature / shadow / highlight) were invisible to it. `withFaceState` then REMOVED the
  // face as "identity", the whole state collapsed to identity, encode() returned null, and the
  // slider snapped back on any clip that had no lighting intensity or positional light — the
  // exact "slider moves then snaps back" defect. Every scalar is now compared against its
  // default, so a face carrying ONLY manual light scalars survives as a real edited face.
  fun isIdentity(): Boolean =
    intensities.values.all { it == 0f } &&
      azimuth == 315f && elevation == 40f && softness == 0.5f &&
      temperature == 0f && shadow == 0.3f && highlight == 0.3f &&
      lights.all { it.isIdentity() && !it.enabled }
  fun intensityOf(toolId: String): Float = intensities[toolId] ?: 0f
  fun enabledLights(): List<RelightSource> = lights.filter { it.enabled }
}

/** One keyframe sample for a relight property: value at timeline position [tMs]. */
@Serializable
data class RelightKeyframe(val tMs: Long, val value: Float)

/**
 * One positional light source of the relighting system.
 *
 * COORDINATE CONTRACT (single source of truth, shared by the shader, the stage and the UI
 * handles): every stored coordinate is in normalized frame space with y pointing UP
 * (GL vUv space, origin bottom-left). The UI overlay converts from its y-down screen space
 * on the way in and on the way out.
 *
 * Positioning modes:
 *  - [MODE_FACE]: the light is anchored to the tracked face. [offsetX]/[offsetY] are the
 *    offset from the face center in FACE-WIDTH units (1.0 = one face width), so the light
 *    scales and follows the face across frames while the spread can extend well beyond the
 *    facial boundary. Face tracking never restricts the light mask - the offset only anchors
 *    the center.
 *  - [MODE_MANUAL]: [x]/[y] are absolute normalized frame coordinates; the light never moves
 *    with the face.
 *
 * Geometry: effective half-extents are [radius] * [spreadX] (horizontal) and [radius] *
 * [spreadY] (vertical) in normalized-frame units, rotated by [rotation] degrees. [radius]
 * resizes the ellipse around its center without moving it; [spreadX]/[spreadY] stretch the
 * axes independently. [feather] softens the outer boundary, [falloff] shapes how fast the
 * intensity decays from the center toward the edge.
 */
@Serializable
data class RelightSource(
  val id: String,
  val name: String = "Light",
  val enabled: Boolean = true,
  val mode: String = MODE_FACE,
  /** Manual mode: absolute position, normalized frame space, y up (vUv space). */
  val x: Float = 0.5f,
  val y: Float = 0.5f,
  /** Face mode: offset from the face center in face-width units (x right, y up). */
  val offsetX: Float = 0f,
  val offsetY: Float = 0.35f,
  /** Base radius as a fraction of the frame's smaller dimension (0.03..0.95). */
  val radius: Float = 0.32f,
  /** Independent axis multipliers on [radius] (0.05..3.0). 1/1 = circle. */
  val spreadX: Float = 1f,
  val spreadY: Float = 1f,
  /** Ellipse rotation in degrees, screen space, clockwise. */
  val rotation: Float = 0f,
  /** Outer boundary softness 0..1 (0.02 hard edge .. 1 fully soft). */
  val feather: Float = 0.45f,
  /** Interior decay shaping 0..1 (0 = wide plateau, 1 = fast falloff to the edge). */
  val falloff: Float = 0.5f,
  /** Strength 0..1.5 (1 = full). */
  val intensity: Float = 0.7f,
  /** Warm/cool tint -1..1 (applied on top of [colorArgb]). */
  val temperature: Float = 0f,
  /** Light color as ARGB long (alpha ignored). Default neutral white. */
  val colorArgb: Long = 0xFFFFFFL,
  /**
   * The look preset ([com.example.engine.retouch.core.RetouchPresets.LIGHT_LOOK_TOOLS] id) that
   * last configured this light, or "" when the light is purely manual. This is what BINDS the
   * preset gallery to the positional light: with a light selected, a look preset reconfigures
   * THIS source (the draggable circle) instead of the face-level look blob, and the gallery
   * badge reads this field so the tapped card stays checked.
   */
  val lookId: String = "",
  /** Keyframes per property id ([KEY_RADIUS], [KEY_INTENSITY], ...). Evaluated at frame time. */
  val keyframes: Map<String, List<RelightKeyframe>> = emptyMap(),
) {
  // "Identity" = renders nothing. A light with intensity > 0 always renders, even at every
  // other default, so it must never be treated as identity (it would be dropped from the
  // project JSON by RetouchStateCodec.encode). A disabled light with intensity > 0 still
  // counts: its configuration must survive save/reopen (the user only switched it off).
  fun isIdentity(): Boolean = intensity == 0f && keyframes.isEmpty()

  fun isValid(): Boolean = id.isNotBlank() && radius > 0f && spreadX > 0f && spreadY > 0f

  fun displayName(index: Int): String = if (name.isNotBlank()) name else "Light ${index + 1}"

  companion object {
    const val MODE_FACE = "face"
    const val MODE_MANUAL = "manual"
    const val DEFAULT_COLOR = 0xFFFFFFL
    // Keyframe property ids (the animatable parameters).
    const val KEY_POS_X = "x"
    const val KEY_POS_Y = "y"
    const val KEY_RADIUS = "radius"
    const val KEY_SPREAD_X = "spreadX"
    const val KEY_SPREAD_Y = "spreadY"
    const val KEY_INTENSITY = "intensity"
    const val KEY_ROTATION = "rotation"
    const val KEY_FEATHER = "feather"
    const val KEY_TEMPERATURE = "temperature"
    val ANIMATABLE_KEYS = listOf(
      KEY_POS_X, KEY_POS_Y, KEY_RADIUS, KEY_SPREAD_X, KEY_SPREAD_Y,
      KEY_INTENSITY, KEY_ROTATION, KEY_FEATHER, KEY_TEMPERATURE,
    )
    /** Hard caps shared by the engine, the shader and the UI (shader array size = MAX_LIGHTS). */
    const val MAX_LIGHTS = 6
  }
}

@Serializable
data class RetouchCleanupState(
  val intensities: Map<String, Float> = emptyMap(),
  val strokes: List<RetouchStroke> = emptyList(),
  /** When true, stroke coordinates are stored relative to the face box so cleanup tracks the face. */
  val bindToFace: Boolean = false,
  /** Bumped whenever strokes change; invalidates baked fill caches. */
  val epoch: Long = 0L,
) {
  fun isIdentity(): Boolean = intensities.values.all { it == 0f } && strokes.isEmpty()
  fun intensityOf(toolId: String): Float = intensities[toolId] ?: 0f
}

/**
 * JSON codec for [RetouchState] (kotlinx-serialization, versioned like ColorStateCodec).
 * Pure Kotlin: safe to call from JVM tests and from PreviewCoveragePolicy.
 */
object RetouchStateCodec {
  const val VERSION = RetouchState.CURRENT_VERSION

  private val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = false
    isLenient = true
  }

  fun encode(state: RetouchState): String? = if (state.isIdentity()) null else json.encodeToString(state)

  fun decode(raw: String?): RetouchState {
    if (raw.isNullOrBlank()) return RetouchState()
    return runCatching {
      migrate(json.decodeFromString<RetouchState>(raw))
    }.getOrDefault(RetouchState())
  }

  fun migrate(state: RetouchState): RetouchState = when {
    state.version > VERSION -> state // future: refuse or best-effort; accept for forward reads
    else -> state.copy(version = VERSION)
  }

  /** Cheap content fingerprint for per-frame caches (masks, fills, plans). */
  fun fingerprint(state: RetouchState): Long {
    var h = 1125899906842597L
    fun mix(v: Int) { h = h * 31 + v }
    mix(state.version); mix(if (state.enabled) 1 else 0)
    mix((state.masterIntensity * 1000).toInt())
    mix(state.quality.hashCode())
    mix(state.order.hashCode())
    state.faces.entries.sortedBy { it.key }.forEach { (k, f) ->
      mix(k.hashCode())
      f.skin.entries.forEach { mix(it.key.hashCode()); mix((it.value * 1000).toInt()) }
      f.face.entries.forEach { mix(it.key.hashCode()); mix((it.value * 1000).toInt()) }
      f.eyes.entries.forEach { mix(it.key.hashCode()); mix((it.value * 1000).toInt()) }
      f.lips.entries.forEach { mix(it.key.hashCode()); mix((it.value * 1000).toInt()) }
      f.colors.forEach { mix(it.key.hashCode()); mix(it.value.hashCode()) }
      f.strokes.forEach { (k, list) -> mix(k.hashCode()); list.forEach { s -> mix(s.hashCode()) } }
      f.body.entries.forEach { mix(it.key.hashCode()); mix((it.value * 1000).toInt()) }
      f.makeup.styles.forEach { mix(it.key.hashCode()); mix(it.value.hashCode()) }
      f.makeup.colors.forEach { mix(it.key.hashCode()); mix(it.value.hashCode()) }
      f.makeup.intensities.forEach { mix(it.key.hashCode()); mix((it.value * 1000).toInt()) }
      f.hair.intensities.forEach { mix(it.key.hashCode()); mix((it.value * 1000).toInt()) }
      mix(f.hair.colorArgb?.hashCode() ?: 0); mix(f.hair.maskEpoch.toInt())
      f.lighting.intensities.forEach { mix(it.key.hashCode()); mix((it.value * 1000).toInt()) }
      mix((f.lighting.azimuth * 10).toInt()); mix((f.lighting.elevation * 10).toInt())
      mix((f.lighting.softness * 100).toInt()); mix((f.lighting.temperature * 100).toInt())
      mix((f.lighting.shadow * 100).toInt()); mix((f.lighting.highlight * 100).toInt())
      // Positional relight sources are render inputs: geometry, look, color and keyframes all
      // participate, so any light edit invalidates the per-frame plan caches.
      f.lighting.lights.forEach { l ->
        mix(l.id.hashCode()); mix(l.name.hashCode())
        mix(if (l.enabled) 1 else 0); mix(l.mode.hashCode())
        mix((l.x * 10000).toInt()); mix((l.y * 10000).toInt())
        mix((l.offsetX * 10000).toInt()); mix((l.offsetY * 10000).toInt())
        mix((l.radius * 10000).toInt()); mix((l.spreadX * 10000).toInt()); mix((l.spreadY * 10000).toInt())
        mix((l.rotation * 10).toInt()); mix((l.feather * 1000).toInt())
        mix((l.falloff * 1000).toInt()); mix((l.intensity * 1000).toInt())
        mix((l.temperature * 1000).toInt()); mix(l.colorArgb.hashCode())
        l.keyframes.forEach { (k, frames) ->
          mix(k.hashCode()); frames.forEach { mix(it.tMs.hashCode()); mix((it.value * 10000).toInt()) }
        }
      }
      // Skin-look preset + its adjustments are render inputs: they must participate in the
      // fingerprint or a preset/adjustment change would be served the previous cached plan.
      mix(f.skinLook?.hashCode() ?: 0)
      f.skinAdjust.entries.sortedBy { it.key }.forEach { mix(it.key.hashCode()); mix((it.value * 1000).toInt()) }
    }
    mix(state.cleanup.epoch.toInt())
    mix(if (state.cleanup.bindToFace) 1 else 0)
    state.cleanup.strokes.forEach { mix(it.hashCode()) }
    state.cleanup.intensities.forEach { mix(it.key.hashCode()); mix((it.value * 1000).toInt()) }
    state.advanced.forEach { mix(it.key.hashCode()); mix((it.value * 1000).toInt()) }
    return h
  }

  /** True when the clip's retouch JSON needs face tracking warmed for export. */
  fun requiresFaceTracking(raw: String?): Boolean {
    val s = decode(raw)
    if (!s.enabled || s.isIdentity()) return false
    return s.editedCategories().any {
      it != RetouchCategory.CLEANUP && it != RetouchCategory.ADVANCED
    }
  }

  /** True when the clip's retouch JSON needs body pose warmed for export. */
  fun requiresBodyTracking(raw: String?): Boolean {
    val s = decode(raw)
    if (!s.enabled || s.isIdentity()) return false
    return s.faces.values.any { f -> f.body.values.any { it != 0f } }
  }
}
