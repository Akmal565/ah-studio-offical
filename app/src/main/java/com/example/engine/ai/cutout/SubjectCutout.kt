package com.example.engine.ai.cutout

import com.example.domain.model.VideoClip
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Per-clip background-removal settings. Whether removal is ON lives on the clip itself
 * ([com.example.domain.model.VideoClip.isBackgroundRemoved]); this holds the MATTE (how the mask is
 * refined) and the BACKGROUND (what is drawn behind the extracted subject).
 *
 * Both halves are real render inputs - every field below is bound to a uniform of the cutout pass
 * (`SubjectCutoutStage.CUT_FS`) that the LIVE PREVIEW and the EXPORT both run. There is no
 * one-frame-only effect, no UI-only colour switch: `out = mix(background(uv), foreground, matte)`.
 *
 * Matte controls:
 *  - [strength]   cut point of the confidence ramp (higher removes more of the uncertain edge);
 *  - [softness]   width of that ramp (feathering / anti-aliasing);
 *  - [expand]     negative contracts the mask, positive grows it (in analysis texels);
 *  - [hair]       thin-detail recovery (hair strands, fingers) - lifts low-confidence pixels;
 *  - [decontaminate] removes the old background's colour fringe from the subject's edge pixels.
 *
 * Background controls: [mode] selects what is drawn behind the subject, and the media fields
 * describe how that picture is placed. [bgUri] is a DURABLE project-relative reference
 * (`content://`, `file://` or a document id) - the picture itself is never copied into the project.
 */
data class BgRemoveParams(
  /** 0..1 - higher cuts tighter (removes more of the uncertain edge). */
  val strength: Float = 0.5f,
  /** 0..1 - edge feathering / anti-aliasing width. */
  val softness: Float = 0.35f,
  /** -1..1 - < 0 contracts the mask, > 0 expands it. */
  val expand: Float = 0f,
  /** 0..1 - thin-detail (hair / finger) recovery. */
  val hair: Float = 0.35f,
  /** 0..1 - edge colour decontamination (removes the removed background's fringe). */
  val decontaminate: Float = 0.35f,
  /** What replaces the removed background, see the MODE_* constants. */
  val mode: Int = MODE_TRANSPARENT,
  /** ARGB colour used when [mode] == [MODE_COLOR]. */
  val bgColor: Int = 0xFF000000.toInt(),
  /** ARGB second colour, the bottom of the gradient when [mode] == [MODE_GRADIENT]. */
  val bgColor2: Int = 0xFF101820.toInt(),
  /** Durable reference to the background image / video ([MODE_IMAGE] / [MODE_VIDEO]). */
  val bgUri: String? = null,
  /** How the background picture is fitted into the frame, see the FIT_* constants. */
  val bgFit: Int = FIT_COVER,
  /** 0.2..4 - independent background zoom. */
  val bgScale: Float = 1f,
  /** -1..1 - background offset as a fraction of the frame (x = right, y = down). */
  val bgOffsetX: Float = 0f,
  val bgOffsetY: Float = 0f,
  /** -180..180 degrees - background rotation around its centre. */
  val bgRotation: Float = 0f,
  /** 0..1 - background opacity (the original pixels show through below 1). */
  val bgOpacity: Float = 1f,
  /** 0..1 - how far the ORIGINAL background is blurred when [mode] == [MODE_BLUR]. */
  val blurAmount: Float = 0.35f,
  /**
   * Painted corrections: "restore" strokes force subject, "erase" strokes force background. Stored
   * as vectors (normalised coordinates + radius), never as a bitmap, so they save with the project
   * and are applied identically by the preview and the export.
   */
  val brush: List<CutoutBrushStroke> = emptyList(),
  /** 0..1 - edge softness of the brush once it is baked into the correction texture. */
  val brushHardness: Float = 0.4f,
  /** 0..1 - how strongly a stroke overrides the model's matte. */
  val brushOpacity: Float = 0.85f,
  /**
   * HOW the foreground is found.
   *
   *  - [METHOD_AUTO]    the on-device subject segmenter; a colour key is used only when no model can
   *                     run on this device (so the tool still works instead of doing nothing);
   *  - [METHOD_SUBJECT] the subject segmenter, always (people, pets, products - the salient subject);
   *  - [METHOD_COLOUR]  a colour key computed from the picture's own pixels: the right tool for a
   *                     plain white / black / green / blue background and for graphics, text,
   *                     logos, icons and stickers, where a person model has nothing to find.
   *
   * The method is part of the clip's settings, so it saves, undoes and exports with the timeline.
   */
  val method: Int = METHOD_AUTO,
  /** ARGB of the background colour [METHOD_COLOUR] removes. `0` = detect it from the picture border. */
  val keyColor: Int = 0,
  /** 0..1 - how far from [keyColor] a pixel may be and still count as background. */
  val keyTolerance: Float = 0.22f,
  /** 0..1 - width of the soft ramp around [keyTolerance] (anti-aliased edge, no jaggies). */
  val keySoftness: Float = 0.35f,
) {
  /** True when the matte comes from the picture's colours instead of the subject model. */
  val usesColorKey: Boolean get() = method == METHOD_COLOUR

  companion object {
    const val MODE_TRANSPARENT = 0
    const val MODE_COLOR = 1
    const val MODE_BLUR = 2
    const val MODE_GRADIENT = 3
    const val MODE_IMAGE = 4
    const val MODE_VIDEO = 5

    const val METHOD_AUTO = 0
    const val METHOD_SUBJECT = 1
    const val METHOD_COLOUR = 2

    val METHODS: List<Int> = listOf(METHOD_AUTO, METHOD_SUBJECT, METHOD_COLOUR)

    const val FIT_COVER = 0
    const val FIT_CONTAIN = 1
    const val FIT_STRETCH = 2

    val MODES: List<Int> = listOf(
      MODE_TRANSPARENT, MODE_BLUR, MODE_COLOR, MODE_GRADIENT, MODE_IMAGE, MODE_VIDEO,
    )

    /** True when [mode] needs an imported picture; the panel then shows the media picker. */
    fun needsMedia(mode: Int): Boolean = mode == MODE_IMAGE || mode == MODE_VIDEO

    /** True when [mode] draws something behind the subject (i.e. the background is "kept"). */
    fun replacesBackground(mode: Int): Boolean = mode != MODE_TRANSPARENT
  }

  /** A mode that needs media but has none cannot render a background; it behaves as transparent. */
  fun effectiveMode(): Int =
    if (needsMedia(mode) && bgUri.isNullOrBlank()) MODE_TRANSPARENT else mode
}

/**
 * Compact text form stored on the clip so every setting saves, loads and undoes with the timeline.
 *
 * v2 format: `v2|strength|softness|mode|color|color2|uri|fit|scale|offX|offY|rotation|opacity|blur|expand|hair|decon|brush|brushHardness|brushOpacity`
 * (the URI is URL-encoded and the brush is its own `|`-free sub-format, so separators inside either
 * are safe). The four-field legacy form
 * (`strength,softness,mode,color`, written by older builds) still decodes to the same values, which
 * keeps already-saved projects working.
 *
 * Pure Kotlin (`java.net` only) so the JVM harness can execute it.
 */
object BgRemoveCodec {
  private const val V2_PREFIX = "v2|"
  private const val SEP = "|"

  fun encode(p: BgRemoveParams): String? {
    if (p == BgRemoveParams()) return null
    val uri = p.bgUri?.let { runCatching { java.net.URLEncoder.encode(it, "UTF-8") }.getOrNull() } ?: ""
    return buildString {
      append(V2_PREFIX)
      append(p.strength.fmt()).append(SEP)
      append(p.softness.fmt()).append(SEP)
      append(p.mode).append(SEP)
      append(p.bgColor).append(SEP)
      append(p.bgColor2).append(SEP)
      append(uri).append(SEP)
      append(p.bgFit).append(SEP)
      append(p.bgScale.fmt()).append(SEP)
      append(p.bgOffsetX.fmt()).append(SEP)
      append(p.bgOffsetY.fmt()).append(SEP)
      append(p.bgRotation.fmt()).append(SEP)
      append(p.bgOpacity.fmt()).append(SEP)
      append(p.blurAmount.fmt()).append(SEP)
      append(p.expand.fmt()).append(SEP)
      append(p.hair.fmt()).append(SEP)
      append(p.decontaminate.fmt()).append(SEP)
      append(CutoutBrushCodec.encode(p.brush) ?: "").append(SEP)
      append(p.brushHardness.fmt()).append(SEP)
      append(p.brushOpacity.fmt()).append(SEP)
      // Fields 19..22 were added with the segmentation METHOD / colour key. A project written
      // before it simply has none, which decodes to AUTO + a detected key: identical behaviour to
      // the build that wrote it, so old projects keep opening with the same look.
      append(p.method).append(SEP)
      append(p.keyColor).append(SEP)
      append(p.keyTolerance.fmt()).append(SEP)
      append(p.keySoftness.fmt())
    }
  }

  fun decode(s: String?): BgRemoveParams {
    if (s.isNullOrBlank()) return BgRemoveParams()
    if (s.startsWith(V2_PREFIX)) return decodeV2(s.removePrefix(V2_PREFIX))
    return decodeLegacy(s)
  }

  private fun decodeLegacy(s: String): BgRemoveParams {
    val v = s.split(',').map { it.trim() }
    val d = BgRemoveParams()
    return BgRemoveParams(
      strength = v.getOrNull(0)?.toFloatOrNull()?.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: d.strength,
      softness = v.getOrNull(1)?.toFloatOrNull()?.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: d.softness,
      mode = v.getOrNull(2)?.toIntOrNull()?.coerceIn(0, 2) ?: d.mode,
      bgColor = v.getOrNull(3)?.toIntOrNull() ?: d.bgColor,
    )
  }

  private fun decodeV2(body: String): BgRemoveParams {
    val v = body.split(SEP)
    val d = BgRemoveParams()
    fun f(i: Int, lo: Float, hi: Float, def: Float): Float {
      val raw = v.getOrNull(i)?.toFloatOrNull() ?: return def
      // "NaN" / "Infinity" parse fine but would poison every uniform they reach.
      return if (raw.isFinite()) raw.coerceIn(lo, hi) else def
    }

    fun n(i: Int, def: Int): Int = v.getOrNull(i)?.toIntOrNull() ?: def
    val rawUri = v.getOrNull(5)?.takeIf { it.isNotEmpty() }
    val uri = rawUri?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrNull() ?: it }
    return BgRemoveParams(
      strength = f(0, 0f, 1f, d.strength),
      softness = f(1, 0f, 1f, d.softness),
      mode = n(2, d.mode).let { if (it in BgRemoveParams.MODES) it else d.mode },
      bgColor = n(3, d.bgColor),
      bgColor2 = n(4, d.bgColor2),
      bgUri = uri,
      bgFit = n(6, d.bgFit).coerceIn(BgRemoveParams.FIT_COVER, BgRemoveParams.FIT_STRETCH),
      bgScale = f(7, 0.2f, 4f, d.bgScale),
      bgOffsetX = f(8, -1f, 1f, d.bgOffsetX),
      bgOffsetY = f(9, -1f, 1f, d.bgOffsetY),
      bgRotation = f(10, -180f, 180f, d.bgRotation),
      bgOpacity = f(11, 0f, 1f, d.bgOpacity),
      blurAmount = f(12, 0f, 1f, d.blurAmount),
      expand = f(13, -1f, 1f, d.expand),
      hair = f(14, 0f, 1f, d.hair),
      decontaminate = f(15, 0f, 1f, d.decontaminate),
      // Fields 16..18 were added with the brush: a project written before it simply has none, which
      // decodes to "no strokes, default softness" instead of failing.
      brush = CutoutBrushCodec.decode(v.getOrNull(16)),
      brushHardness = f(17, 0f, 1f, d.brushHardness),
      brushOpacity = f(18, 0f, 1f, d.brushOpacity),
      // Absent in a project saved before the method existed -> AUTO, i.e. what that project did.
      method = n(19, d.method).let { if (it in BgRemoveParams.METHODS) it else d.method },
      keyColor = n(20, d.keyColor),
      keyTolerance = f(21, 0f, 1f, d.keyTolerance),
      keySoftness = f(22, 0f, 1f, d.keySoftness),
    )
  }

  /** Stable, short representation used as the mask/background cache key (never a bitmap). */
  fun cacheKey(p: BgRemoveParams): String = encode(p) ?: "default"

  /**
   * `Float.toString` is the shortest text that parses back to the SAME float, so a project round
   * trip (and therefore an undo/redo or a reopen) is exact. NaN / infinity never reach the file.
   */
  private fun Float.fmt(): String = if (isFinite()) toString() else "0.0"
}

enum class CutoutStatus {
  IDLE,
  /** A mask is being computed in the background. */
  WORKING,
  /** The on-device model could not run (e.g. not downloaded yet); frames pass through untouched. */
  UNAVAILABLE
}

/** Real, countable progress of the segmentation work the compositor has done for a clip. */
data class CutoutProgress(
  val clipId: String,
  /** Masks the on-device model produced for this clip in this session. */
  val masksAnalysed: Int,
  /** Frames that reused a cached mask instead of running the model again. */
  val cacheHits: Int,
)

/**
 * Process-wide bridge between the editor UI and the GL compositor.
 * Preview and export both read the same registry, so what you see is what you export.
 */
object SubjectCutoutRegistry {
  @Volatile private var params: Map<String, BgRemoveParams> = emptyMap()

  /** Bumped whenever the set of cut-out clips changes, so stale masks are never reused. */
  @Volatile var epoch: Int = 0
    private set

  private val _status = MutableStateFlow(CutoutStatus.IDLE)
  val status: StateFlow<CutoutStatus> = _status.asStateFlow()

  private val _statusDetail = MutableStateFlow<String?>(null)

  /** Why the segmenter is [CutoutStatus.UNAVAILABLE], in words the panel can show. Null otherwise. */
  val statusDetail: StateFlow<String?> = _statusDetail.asStateFlow()

  private val _progress = MutableStateFlow<CutoutProgress?>(null)

  /** Countable progress of the last clip that was segmented (real numbers, never a fake bar). */
  val progress: StateFlow<CutoutProgress?> = _progress.asStateFlow()

  /** Invoked off the GL thread with a clip id when a fresh mask is ready (paused preview should re-render). */
  @Volatile var onMaskReady: ((String) -> Unit)? = null

  /**
   * The ONE rule that turns a timeline into the compositor's parameter map: a clip is a cutout when
   * `isBackgroundRemoved` is set, and its settings are its own encoded [VideoClip.bgRemove].
   *
   * The preview hydrates this from [com.example.ui.StudioViewModel]; the export hydrates it from
   * [com.example.engine.export.AsyncFramePipelineEngine]. Sharing the rule is what makes "what you
   * see is what you export" a property of the architecture rather than of one call site: an export
   * started without the editor (share sheet, background service, a device test) still composites the
   * same cutout the preview showed, instead of silently writing the untouched picture.
   *
   * @return the map that was installed, so a caller can diff it against what it had before.
   */
  fun hydrateFrom(clips: Iterable<VideoClip>): Map<String, BgRemoveParams> {
    val fromTimeline = clips
      .filter { it.isBackgroundRemoved }
      .associate { it.id to BgRemoveCodec.decode(it.bgRemove) }
    update(fromTimeline)
    return fromTimeline
  }

  fun update(newParams: Map<String, BgRemoveParams>) {
    if (newParams.keys != params.keys) {
      epoch++
      // A fresh enable/disable is the user's retry: give the model another chance.
      _status.value = CutoutStatus.IDLE
    }
    params = newParams
  }

  fun paramsFor(clipId: String?): BgRemoveParams? = clipId?.let { params[it] }

  fun isActive(clipId: String): Boolean = params.containsKey(clipId)

  fun setStatus(s: CutoutStatus, detail: String? = null) {
    _statusDetail.value = if (s == CutoutStatus.UNAVAILABLE) detail else null
    _status.value = s
  }

  /**
   * Publishes how much real segmentation work this clip has cost. Called from the GL thread; keeps
   * one entry so the panel shows the clip the user is actually looking at.
   */
  fun noteWork(clipId: String, masksAnalysed: Int, cacheHits: Int) {
    val current = _progress.value
    if (current != null && current.clipId == clipId &&
      current.masksAnalysed == masksAnalysed && current.cacheHits == cacheHits
    ) {
      return
    }
    _progress.value = CutoutProgress(clipId, masksAnalysed, cacheHits)
  }

  private val _clipCutoutStates = MutableStateFlow<Map<String, CutoutClipState>>(emptyMap())

  /** Per-clip processing state of the PERSISTENT still-image cutout, for the Remove Background panel. */
  val clipCutoutStates: StateFlow<Map<String, CutoutClipState>> = _clipCutoutStates.asStateFlow()

  /** Mirrors one clip's persistent-result state. Called by [ClipCutoutRunner] off the GL thread. */
  fun noteClipCutout(record: ClipCutoutRecord) {
    if (record.clipId.isBlank()) return
    val state = CutoutClipState(
      clipId = record.clipId,
      state = record.state,
      matteBytes = record.byteLength,
      analysisWidth = record.analysisWidth,
      analysisHeight = record.analysisHeight,
      modelId = record.modelId.ifBlank { record.modelVersion },
      failure = record.failure,
      processedAtMs = record.processedAtMs,
    )
    if (_clipCutoutStates.value[record.clipId] == state) return
    _clipCutoutStates.value = _clipCutoutStates.value + (record.clipId to state)
    // The panel's global status must reflect the real engine state: a clip-level failure is as
    // relevant to the user as a per-frame one.
    when (record.state) {
      CutoutProcessState.READY, CutoutProcessState.PROCESSING, CutoutProcessState.PENDING ->
        if (_status.value == CutoutStatus.UNAVAILABLE && SubjectMaskWorker.isAvailable) setStatus(CutoutStatus.IDLE)
      CutoutProcessState.UNAVAILABLE -> if (!SubjectMaskWorker.isAvailable) setStatus(CutoutStatus.UNAVAILABLE, record.failure)
      else -> Unit
    }
  }

  /** Lets the panel's Retry button clear an UNAVAILABLE state. */
  fun retry() {
    epoch++
    _statusDetail.value = null
    _status.value = CutoutStatus.IDLE
  }

  fun clear() {
    params = emptyMap()
    _clipCutoutStates.value = emptyMap()
    epoch++
    _statusDetail.value = null
    _status.value = CutoutStatus.IDLE
    _progress.value = null
    onMaskReady = null
  }
}

/**
 * Where a cut-out clip's background media comes from, and how the frame planner / decoders should
 * treat it.
 *
 * This mirrors [com.example.engine.composition.ChromaKeyResolver] on purpose: the chroma key already
 * solves "draw an imported picture behind the subject" (image textures + a decoded video frame fed
 * through a synthetic stand-in clip), and background removal must reproduce that behaviour with the
 * very same plumbing instead of inventing a second media path.
 *
 * Pure Kotlin (domain models only) so the JVM harness can execute it.
 */
object BgRemoveResolver {

  /** Stable id of the synthetic clip that carries a background-removal image / video. Never on the timeline. */
  const val BACKGROUND_CLIP_ID = "cutout_background"

  /** How long one loop of a background video is assumed to be when its real duration is unknown. */
  const val BACKGROUND_VIDEO_LOOP_MS = 60_000L

  /** True when the params ask for an imported picture (image or video) as the new background. */
  fun usesMedia(params: BgRemoveParams?): Boolean {
    val p = params ?: return false
    return BgRemoveParams.needsMedia(p.mode) && !p.bgUri.isNullOrBlank()
  }

  fun isVideoBackground(params: BgRemoveParams?): Boolean =
    usesMedia(params) && params!!.mode == BgRemoveParams.MODE_VIDEO

  fun isImageBackground(params: BgRemoveParams?): Boolean =
    usesMedia(params) && params!!.mode == BgRemoveParams.MODE_IMAGE

  /**
   * A stand-in clip for the background media: never added to the timeline, it only gives the frame
   * planner, the decoders and the export pre-loader one common description of "this picture, at
   * this time" (exactly what the chroma key does with its own background clip).
   */
  fun backgroundClip(params: BgRemoveParams?): VideoClip? {
    if (!usesMedia(params)) return null
    val uri = params!!.bgUri!!.trim()
    if (uri.isEmpty()) return null
    val isVideo = params.mode == BgRemoveParams.MODE_VIDEO
    val duration = if (isVideo) BACKGROUND_VIDEO_LOOP_MS else 1L
    return VideoClip(
      id = BACKGROUND_CLIP_ID,
      uri = uri,
      name = "Background",
      isVideo = isVideo,
      timelineStartMs = 0L,
      durationMs = duration,
      sourceStartMs = 0L,
      sourceEndMs = duration,
      width = 0,
      height = 0,
      hasAudio = false,
    )
  }

  /** Source time to sample the background video at, looping it over the clip's duration. */
  fun backgroundSourceMs(
    params: BgRemoveParams?,
    timelinePosMs: Long,
    loopMs: Long = BACKGROUND_VIDEO_LOOP_MS,
  ): Long {
    if (!isVideoBackground(params)) return 0L
    val loop = if (loopMs > 0L) loopMs else BACKGROUND_VIDEO_LOOP_MS
    return timelinePosMs.coerceAtLeast(0L) % loop
  }

  /**
   * Image URIs the export pre-loader must have as GPU textures, for every clip that shows an
   * imported background image. Without this an export would draw the subject over black for the
   * first frames of each clip (the preview loads images lazily; an exporter cannot).
   */
  fun imageBackgroundUris(clips: List<VideoClip>, paramsOf: (String) -> BgRemoveParams?): List<String> {
    val uris = LinkedHashSet<String>()
    for (clip in clips) {
      if (!clip.isBackgroundRemoved) continue
      val p = paramsOf(clip.id) ?: BgRemoveCodec.decode(clip.bgRemove)
      if (isImageBackground(p)) p.bgUri?.trim()?.takeIf { it.isNotEmpty() }?.let(uris::add)
    }
    return uris.toList()
  }

  /**
   * Background zoom/offset/rotation as the shader wants it: `uv = rotate((uv - 0.5 - offset) /
   * scale, rotation) + 0.5` in the background picture's own space, with the fit ratio folded in.
   *
   * @return [scaleX, scaleY, offsetX, offsetY, rotationDegrees] - always finite, scale >= 0.05.
   */
  fun backgroundTransform(
    params: BgRemoveParams?,
    bgWidth: Int,
    bgHeight: Int,
    viewportWidth: Int,
    viewportHeight: Int,
  ): FloatArray {
    val p = params ?: BgRemoveParams()
    val fit = fitScales(p.bgFit, bgWidth, bgHeight, viewportWidth, viewportHeight)
    // `bgScale` is the user's ZOOM: > 1 crops in (the sampler shows less of the picture), so it
    // DIVIDES the fit ratio. Multiplying would have made the zoom slider reverse direction.
    val zoom = p.bgScale.coerceIn(0.2f, 4f)
    val sx = (fit[0] / zoom).coerceIn(0.05f, 20f)
    val sy = (fit[1] / zoom).coerceIn(0.05f, 20f)
    return floatArrayOf(
      sx,
      sy,
      p.bgOffsetX.coerceIn(-1f, 1f),
      p.bgOffsetY.coerceIn(-1f, 1f),
      p.bgRotation.coerceIn(-180f, 180f),
    )
  }

  /**
   * Fit ratio for the background picture over the frame, as the UV window the sampler walks:
   * `p = (uv - 0.5) / scale + 0.5`, so scale < 1 shows MORE of the picture (letterbox / crop the
   * other way) and scale > 1 shows less.
   *  - COVER: fills the frame, crops the longer side (never distorts);
   *  - CONTAIN: shows the whole picture, letterboxes it;
   *  - STRETCH: fills the frame exactly, aspect is not preserved.
   */
  fun fitScales(
    fit: Int,
    bgWidth: Int,
    bgHeight: Int,
    viewportWidth: Int,
    viewportHeight: Int,
  ): FloatArray {
    if (bgWidth <= 0 || bgHeight <= 0 || viewportWidth <= 0 || viewportHeight <= 0) {
      return floatArrayOf(1f, 1f)
    }
    val bgAspect = bgWidth.toFloat() / bgHeight.toFloat()
    val vpAspect = viewportWidth.toFloat() / viewportHeight.toFloat()
    val wide = bgAspect > vpAspect
    // Derivation: the picture is drawn W_p x H_p inside the frame. Sampling is
    // p = (uv - 0.5) * (W_f / W_p) + 0.5, so the shader's divisor is s = W_p / W_f. With H_p = W_p /
    // bgAspect and W_f / H_f = vpAspect, a "cover" fit (one axis exactly fills, the other overflows)
    // gives s = bgAspect / vpAspect on the overflowing axis, and "contain" (one axis fills, the
    // other leaves bars) gives s = vpAspect / bgAspect on the letterboxed axis.
    return when (fit) {
      BgRemoveParams.FIT_STRETCH -> floatArrayOf(1f, 1f)
      BgRemoveParams.FIT_CONTAIN -> if (wide) {
        // Wider than the frame: the width fits exactly, bars top/bottom keep the picture whole.
        floatArrayOf(1f, vpAspect / bgAspect)
      } else {
        // Taller than the frame: the height fits, bars left/right.
        floatArrayOf(bgAspect / vpAspect, 1f)
      }
      else -> if (wide) {
        // COVER: the height fills, the width overflows -> crop left/right.
        floatArrayOf(bgAspect / vpAspect, 1f)
      } else {
        // COVER: the width fills, the height overflows -> crop top/bottom.
        floatArrayOf(1f, vpAspect / bgAspect)
      }
    }
  }

  /** True when the cut-out clips in [clips] need at least one imported background picture. */
  fun anyUsesMedia(clips: List<VideoClip>, paramsOf: (String) -> BgRemoveParams?): Boolean =
    clips.any { it.isBackgroundRemoved && usesMedia(paramsOf(it.id) ?: BgRemoveCodec.decode(it.bgRemove)) }
}
