package com.example.engine.retouch.render

import android.graphics.Bitmap
import android.opengl.GLES20
import android.util.Log
import com.ahstudio.face.gl.FullscreenQuad
import com.example.engine.composition.gpu.GlFramebuffer
import com.example.engine.composition.gpu.GlShaderUtil
import com.example.engine.retouch.core.RetouchConfig
import com.example.engine.retouch.core.RetouchMaskBaker
import com.example.engine.retouch.mesh.RetouchFaceMesh
import java.util.concurrent.ConcurrentHashMap

/**
 * GL resources for the retouch passes (one instance per GL context, owned by RetouchStage):
 * shader programs, ping-pong framebuffers, baked mask/depth textures (row-flipped so they
 * sample at vUv), brush masks and the cleanup blend.
 *
 * All texture uploads are cached by content fingerprint so scrubbing/playing does not re-upload.
 */
class RetouchRenderEngine {

  private val quad = FullscreenQuad()

  // ---- programs --------------------------------------------------------------------------------

  private var skinProgram = 0
  private var blurProgram = 0
  private var beautyProgram = 0
  private var makeupProgram = 0
  private var hairProgram = 0
  private var lightProgram = 0
  private var cleanupProgram = 0
  private var splitProgram = 0
  private val uniformCache = HashMap<Int, HashMap<String, Int>>()

  /** Uniform locator shared with the stage's bind blocks (same GL context). */
  fun u(program: Int, name: String): Int {
    val map = uniformCache.getOrPut(program) { HashMap() }
    return map.getOrPut(name) { GLES20.glGetUniformLocation(program, name) }
  }

  fun location(program: Int, name: String): Int = u(program, name)

  /**
   * Per-program availability of the retouch shader set.
   *
   * WHY PER-PROGRAM: this used to be a single Boolean, and RetouchStage treated `false` as
   * "disable the whole retouch stack". One broken shader therefore silenced EVERY retouch
   * pass (skin presets included) while the panel kept showing the preset as applied - the
   * reported "preset selected, face never changes". A skin preset only needs SKIN (+BLUR for
   * the LF reference); makeup / hair / relighting must not be able to switch it off.
   */
  data class Programs(
    val skin: Boolean, val blur: Boolean, val beauty: Boolean, val makeup: Boolean,
    val hair: Boolean, val light: Boolean, val cleanup: Boolean, val split: Boolean = false,
  ) {
    val any: Boolean get() = skin || blur || beauty || makeup || hair || light || cleanup
    fun brokenNames(): List<String> = buildList {
      if (!skin) add("SKIN")
      if (!blur) add("BLUR")
      if (!beauty) add("BEAUTY")
      if (!makeup) add("MAKEUP")
      if (!hair) add("HAIR")
      if (!light) add("LIGHT")
      if (!cleanup) add("CLEANUP_BLEND")
    }
    /** True when the skin frequency-separation pass can run (it also needs the LF blur). */
    val skinRenderable: Boolean get() = skin && blur
  }

  @Volatile private var lastBrokenSignature: String? = null

  fun ensurePrograms(): Programs {
    // Thread-safety: compile() is GL work and must happen on the GL thread only, so there is
    // deliberately no lock here (a second GL thread would be a separate context = separate
    // engine anyway). The @Volatile signature only de-duplicates the failure log.
    if (skinProgram == 0) skinProgram = compile(RetouchShaders.SKIN_FS)
    if (blurProgram == 0) blurProgram = compile(RetouchShaders.BLUR_FS)
    if (beautyProgram == 0) beautyProgram = compile(RetouchShaders.BEAUTY_FS)
    if (makeupProgram == 0) makeupProgram = compile(RetouchShaders.MAKEUP_FS)
    if (hairProgram == 0) hairProgram = compile(RetouchShaders.HAIR_FS)
    if (lightProgram == 0) lightProgram = compile(RetouchShaders.LIGHT_FS)
    if (cleanupProgram == 0) cleanupProgram = compile(RetouchShaders.CLEANUP_BLEND_FS)
    if (splitProgram == 0) splitProgram = compile(RetouchShaders.SPLIT_COMPARE_FS)
    val p = Programs(
      skin = skinProgram != 0, blur = blurProgram != 0, beauty = beautyProgram != 0,
      makeup = makeupProgram != 0, hair = hairProgram != 0, light = lightProgram != 0,
      cleanup = cleanupProgram != 0, split = splitProgram != 0,
    )
    val broken = p.brokenNames()
    if (broken.isNotEmpty()) {
      // Name the failing program so a report pins the exact shader in one glance; log ONCE per
      // distinct failure set (a per-frame log would flood logcat during playback).
      val sig = broken.joinToString(",")
      if (sig != lastBrokenSignature) {
        lastBrokenSignature = sig
        Log.e(
          TAG,
          "SKIN_PROGRAMS_FAILED retouch shader programs failed to compile/link: $broken " +
            "(the OTHER passes keep rendering - see GlShaderUtil's info log above for the exact " +
            "GLSL line)",
        )
        com.example.diagnostics.CrashReport.breadcrumb("retouch: shader(s) failed to link: $broken")
      }
    } else if (lastBrokenSignature != null) {
      lastBrokenSignature = null
      Log.i(TAG, "SKIN_PROGRAMS_RECOVERED all retouch shader programs linked")
    }
    return p
  }

  private fun compile(fs: String): Int = runCatching {
    GlShaderUtil.createProgram(RetouchShaders.VERTEX, fs)
  }.getOrDefault(0)

  // ---- framebuffers ------------------------------------------------------------------------------

  private val fboA = GlFramebuffer()
  private val fboB = GlFramebuffer()
  private val fboWork = GlFramebuffer()
  private val fboSplit = GlFramebuffer()
  /** Half-res ping-pong for the skin pass's face-relative LF reference (BLUR_FS H+V). */
  private val fboBlurH = GlFramebuffer()
  private val fboBlurV = GlFramebuffer()

  // ---- baked texture caches ------------------------------------------------------------------------

  class MaskTextures(
    val tex1: Int,
    val tex2: Int,
    val tex3: Int,
    val depth: Int,
    /** Fraction (0..1) of mask texels whose skin channel is above the shader's zone gate. */
    val skinCoverage: Float = 0f,
    /** Fraction (0..1) of the FACE's own texels (inside its bbox) that carry skin weight. */
    val faceCoverage: Float = 0f,
  )

  private class MaskCacheEntry(val mesh: RetouchFaceMesh, val masks: MaskTextures)

  /**
   * Baked mask textures, PROXIMITY-cached per face slot (RetouchMaskKeys contract).
   *
   * One entry per faceKey: the masks of the most recent geometry within tolerance. A face that
   * stays still (or jitters sub-pixel) never re-bakes; a face that moves more than
   * [RetouchMaskKeys.GEOMETRY_TOLERANCE] re-bakes so the masks FOLLOW the face. Access-ordered
   * so the faces currently on screen are never the entries evicted.
   */
  private val maskCache = LinkedHashMap<String, MaskCacheEntry>(16, 0.75f, true)

  fun masksFor(mesh: RetouchFaceMesh, edge: Int): MaskTextures? {
    synchronized(maskCache) {
      maskCache[mesh.faceKey]?.let { entry ->
        if (RetouchMaskKeys.isSameGeometry(entry.mesh, mesh)) return entry.masks
      }
    }
    return try {
      val fingerprint = geometryBookkeepingHash(mesh)
      val bake = RetouchMaskBaker.bake(mesh, edge, fingerprint)
      val depth = RetouchMaskBaker.bakeDepth(mesh, edge)
      val t1 = uploadRgba(bake.tex1, edge, edge)
      val t2 = uploadRgba(bake.tex2, edge, edge)
      val t3 = uploadRgba(RetouchMaskBaker.bakeSupport(mesh, edge, fingerprint), edge, edge)
      val td = uploadLuminance(depth, edge, edge)
      // SKIN_MASK_COVERAGE is measured BEFORE the MaskTextures object is built, so the values
      // carried into the cache entry are the ones that were actually computed (the previous
      // version constructed MaskTextures with not-yet-initialised locals - a Kotlin compile
      // error, and a real one: `val tex` used variables declared further down).
      // Runs once per fresh geometry bake (the mask cache serves repeats), so this is the
      // honest "the skin mask contains valid pixels" evidence, not a per-frame cost.
      var skinPx = 0
      var underEyePx = 0
      val total = edge * edge
      for (i in 0 until total) {
        if (bake.tex1[i * 4].toInt() and 0xFF > 96) skinPx++
        if (bake.tex1[i * 4 + 3].toInt() and 0xFF > 96) underEyePx++
      }
      val skinCoverage = skinPx.toFloat() / total
      // Coverage of the FACE itself is the meaningful number: a 200-px face in a 1080p frame
      // covers ~1% of the mask texture, so frame-wide coverage reads as "empty" even when the
      // face is perfectly masked. Count only texels inside the face bbox.
      val inside = mesh.bounds
      var inBox = 0
      var inBoxSkin = 0
      for (y in 0 until edge) {
        val my = (y + 0.5f) / edge
        for (x in 0 until edge) {
          val mx = (x + 0.5f) / edge
          // bounds are normalized, y-down; mask texture rows are y-up (retouchMaskAffine).
          if (mx < inside[0] || mx > inside[2] || (1f - my) < inside[1] || (1f - my) > inside[3]) continue
          inBox++
          if (bake.tex1[(y * edge + x) * 4].toInt() and 0xFF > 96) inBoxSkin++
        }
      }
      val faceCoverage = if (inBox == 0) 0f else inBoxSkin.toFloat() / inBox
      val tex = MaskTextures(t1, t2, t3, td, skinCoverage, faceCoverage)
      Log.i(
        "SkinRetouch",
        "SKIN_MASK_COVERAGE face=${mesh.faceKey} skin=$skinPx/$total " +
          "(${"%.1f".format(skinCoverage * 100f)}% of texture) " +
          "face=$inBoxSkin/$inBox (${"%.1f".format(faceCoverage * 100f)}% of bbox) " +
          "underEye=$underEyePx edge=$edge",
      )
      if (faceCoverage < 0.05f) {
        Log.w(
          "SkinRetouch",
          "SKIN_MASK_EMPTY face=${mesh.faceKey} face_coverage=${"%.1f".format(faceCoverage * 100f)}% " +
            "- the mask carries no skin inside the detected face, so the skin pass will be a " +
            "pass-through this frame",
        )
      }
      synchronized(maskCache) {
        maskCache[mesh.faceKey]?.let { entry ->
          if (RetouchMaskKeys.isSameGeometry(entry.mesh, mesh)) {
            // A concurrent insert won (cannot happen GL-thread-only, but stay safe):
            // drop our duplicate uploads and reuse the cached textures.
            deleteTex(tex)
            return entry.masks
          }
          deleteTex(entry.masks) // geometry moved on: the old masks are superseded
        }
        maskCache[mesh.faceKey] = MaskCacheEntry(mesh, tex)
        while (maskCache.size > MAX_MASK_CACHE) {
          val it = maskCache.entries.iterator()
          if (!it.hasNext()) break
          val e = it.next(); deleteTex(e.value.masks); it.remove()
        }
      }
      tex
    } catch (t: Throwable) {
      Log.w(TAG, "mask bake failed", t)
      null
    }
  }

  /** Stable content hash of the mesh geometry (cache bookkeeping in MaskBake.fingerprint only).
   *  DP-06: mixed through the shared [com.example.engine.retouch.core.RetouchFingerprint]
   *  primitive (4096 quantization kept). */
  private fun geometryBookkeepingHash(mesh: RetouchFaceMesh): Long {
    var h = com.example.engine.retouch.core.RetouchFingerprint.hasher()
    fun mix(v: Int) { h = com.example.engine.retouch.core.RetouchFingerprint.mix(h, v) }
    mix(mesh.faceKey.hashCode())
    mix(if (mesh.isApproximate) 1 else 0)
    for (i in 0 until mesh.vertexCount) {
      mix((mesh.vx(i) * 4096f).toInt()); mix((mesh.vy(i) * 4096f).toInt()); mix((mesh.vz(i) * 4096f).toInt())
    }
    return h
  }

  private fun deleteTex(t: MaskTextures) {
    listOf(t.tex1, t.tex2, t.tex3, t.depth).forEach { if (it != 0) GLES20.glDeleteTextures(1, intArrayOf(it), 0) }
  }

  /** Brush masks: keyed by caller-provided cache key (clip|category|epoch). Single-channel masks. */
  private val brushCache = ConcurrentHashMap<String, Int>()

  /**
   * Resolves the painted-brush mask texture for [key].
   *
   * Fix (retouch audit, GPU A1, CRITICAL): the cache lookup MUST happen before the null-mask
   * check. The stage's fast path calls `brushFor(key, null, 0)` whenever [brushMaskReady] says
   * the mask is already uploaded — with the old guard order that call returned 0 on EVERY
   * fast-path frame, so painted masks (Localized Correct / Custom Makeup / Hair Color) rendered
   * for exactly one frame (the slow-path upload frame) and then vanished: `uUseBrush` collapsed
   * to 0 in SKIN_FS, the hair pass early-out, and the makeup channel mask went black. Cleanup is
   * immune only because it passes fresh bytes every frame, which pins the guard order as the bug.
   */
  fun brushFor(key: String, mask: ByteArray?, edge: Int): Int {
    brushCache[key]?.let { return it }
    if (mask == null) return 0
    require(mask.size >= edge * edge) { "brush mask must be single-channel edge*edge" }
    if (brushCache.size > MAX_BRUSH_CACHE) {
      val it = brushCache.entries.iterator()
      if (it.hasNext()) { val e = it.next(); GLES20.glDeleteTextures(1, intArrayOf(e.value), 0); it.remove() }
    }
    val tex = uploadLuminanceBytes(mask, edge, edge)
    brushCache[key] = tex
    return tex
  }

  fun brushMaskReady(key: String): Boolean = brushCache.containsKey(key)

  fun uploadBrushMaskAsync(key: String, mask: ByteArray, edge: Int): Boolean {
    // Called on the GL thread with a mask prepared off-thread; upload is cheap.
    if (brushCache.containsKey(key)) return true
    val tex = uploadLuminanceBytes(mask, edge, edge)
    brushCache[key] = tex
    return true
  }

  // ---- uploads (row-flipped so CPU top-left buffers sample at vUv) ---------------------------------

  fun uploadRgba(data: ByteArray, w: Int, h: Int): Int {
    val flipped = ByteArray(data.size)
    val row = w * 4
    for (y in 0 until h) System.arraycopy(data, y * row, flipped, (h - 1 - y) * row, row)
    val tex = IntArray(1)
    GLES20.glGenTextures(1, tex, 0)
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[0])
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE,
      java.nio.ByteBuffer.wrap(flipped))
    return tex[0]
  }

  fun uploadLuminance(data: FloatArray, w: Int, h: Int): Int {
    val bytes = ByteArray(w * h)
    for (i in bytes.indices) bytes[i] = (data[i].coerceIn(0f, 1f) * 255f).toInt().toByte()
    return uploadLuminanceBytes(bytes, w, h)
  }

  /** Single-channel byte mask upload, row-flipped (CPU top-left -> GL v-up). */
  fun uploadLuminanceBytes(data: ByteArray, w: Int, h: Int): Int {
    val flipped = ByteArray(data.size)
    for (y in 0 until h) System.arraycopy(data, y * w, flipped, (h - 1 - y) * w, w)
    val tex = IntArray(1)
    GLES20.glGenTextures(1, tex, 0)
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[0])
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, w, h, 0, GLES20.GL_LUMINANCE,
      GLES20.GL_UNSIGNED_BYTE, java.nio.ByteBuffer.wrap(flipped))
    return tex[0]
  }

  // ---- pass dispatch -------------------------------------------------------------------------------

  /**
   * TEXTURE-FEEDBACK GUARD (the "skin preset selected but the face is unchanged" root cause).
   *
   * Every retouch pass renders into one of two ping-pong FBOs and samples the previous pass's
   * texture on unit 0. The stage's pass layout was written assuming a FIXED alternation
   * skin(A) -> beauty(B) -> makeup(A) -> hair(B) -> light(A), which only holds when ALL five
   * passes run for a face. As soon as one category is absent the alternation collapses onto the
   * same FBO:
   *   - skin + makeup          -> makeup samples fboA while rendering INTO fboA,
   *   - skin + relighting      -> light  samples fboA while rendering INTO fboA,
   *   - 4th/2nd face in a scene -> the next face's skin pass inherits the previous face's fboA.
   * Sampling the texture that is currently the colour attachment is UNDEFINED in GLES: drivers
   * either return the stale/undefined contents (the effect silently disappears - exactly the
   * reported class) or produce garbage/black frames. Real users hit it constantly because a
   * skin preset is usually combined with a light/makeup tool, and multi-face clips hit it from
   * the second face onwards.
   *
   * The target is therefore resolved per pass: never the texture we are about to sample.
   */
  private fun resolveTarget(out: GlFramebuffer, inputTex: Int): GlFramebuffer {
    if (inputTex <= 0) return out
    if (out.getTextureId() != inputTex) return out
    // The requested target IS the input. Pick the other ping-pong buffer; if both hold the
    // input (cannot happen with two distinct buffers + srcTex, but stay safe) use the work FBO.
    val alt = if (out === fboA) fboB else fboA
    if (alt.getTextureId() != inputTex) return alt
    return fboWork
  }

  fun drawPass(
    program: Int,
    inputTex: Int,
    requestedOut: GlFramebuffer,
    width: Int,
    height: Int,
    bindUniforms: () -> Unit,
  ): Int {
    val out = resolveTarget(requestedOut, inputTex)
    out.setup(width, height)
    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, out.getFboId())
    GLES20.glViewport(0, 0, width, height)
    GLES20.glDisable(GLES20.GL_BLEND)
    GLES20.glUseProgram(program)
    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, inputTex)
    GLES20.glUniform1i(u(program, "uTex"), 0)
    bindUniforms()
    quad.draw(GLES20.glGetAttribLocation(program, "aPos"))
    return out.getTextureId()
  }

  fun fboA() = fboA
  fun fboB() = fboB
  fun fboWork() = fboWork
  fun fboSplit() = fboSplit
  fun fboBlurH() = fboBlurH
  fun fboBlurV() = fboBlurV
  fun skinP() = skinProgram
  fun blurP() = blurProgram
  fun beautyP() = beautyProgram
  fun makeupP() = makeupProgram
  fun hairP() = hairProgram
  fun lightP() = lightProgram
  fun cleanupP() = cleanupProgram
  fun splitP() = splitProgram

  /** Reads the current texture back into a Bitmap for CPU cleanup work (SubjectCutout pattern). */
  /**
   * REAL input/output pixel difference (not a texture-id comparison).
   *
   * The stage used to report `changed = outTex != srcTex`, which only proves a new texture was
   * allocated - a pass that rendered identical pixels still reported a change, so neither the
   * pill nor the logs could ever prove a preset touched a face pixel.
   *
   * This reads both textures back on a small grid (the SAME grid for both, so the comparison is
   * exact) and returns honest statistics. Two regions are reported:
   *
   *  - **face**: the UV rect of the detected face bbox (optionally narrowed to a sub-rect), which
   *    is the measurement that answers "did the preset change THIS face?";
   *  - **full frame**: every cell of the grid, which answers "did anything at all move?" and
   *    catches an effect leaking outside the face.
   *
   * ISOLATION (this is diagnostic code running inside the live frame loop, so it must be
   * invisible to the caller): it saves and restores the current program, the framebuffer
   * binding, the viewport, GL_ACTIVE_TEXTURE, the texture binding of *every* unit it touches,
   * and the GL_BLEND enable state, and it uses its own framebuffer so no composition target is
   * ever written. Any failure returns null (caller reports "measurement unavailable") instead of
   * claiming a change.
   *
   * Cost: grid*grid pixels read back per call, throttled by the caller (48x48 for preview,
   * 96x96 for export).
   */
  class PixelDiff(
    /** Mean absolute difference per channel over the FACE region, 0..255 levels. */
    val meanAbs: Float,
    /** Peak absolute difference over the FACE region, 0..255 levels. */
    val peakAbs: Int,
    /** Fraction (0..1) of FACE-region sampled pixels that moved past [CHANGED_PIXEL_LEVELS]. */
    val changedFraction: Float,
    /** Number of sampled pixels in the face region. */
    val samples: Int,
    /** Same statistics over the whole frame (catches spill outside the face). */
    val frameMeanAbs: Float = 0f,
    val framePeakAbs: Int = 0,
    val frameChangedFraction: Float = 0f,
    /** True when the FACE region was actually measured (false = full-frame numbers only). */
    val faceRegionMeasured: Boolean = false,
  ) {
    /**
     * A pass only counts as changing the face when the FACE REGION was actually sampled and moved.
     *
     * `faceRegionMeasured` is part of the verdict on purpose: without it, a missing face rect
     * would silently fall back to full-frame statistics, so a change in the background, a logo or
     * a hair edge could be reported as "the preset changed the face". Full-frame numbers are
     * reported separately ([frameMeanAbs]/[framePeakAbs]) for spill detection and never
     * substitute for the face measurement.
     */
    val changed: Boolean
      get() = faceRegionMeasured && peakAbs > CHANGED_PIXEL_LEVELS && changedFraction > 0f

    /** Visible-effect verdict used by the audit/logs (mean above the visibility floor). */
    val visiblyEffective: Boolean get() = changed && meanAbs >= VISIBLE_CHANGE_MEAN

    /** True when a face region was requested but could not be sampled -> report unavailable. */
    val measurementUnavailable: Boolean get() = !faceRegionMeasured

    override fun toString(): String =
      if (!faceRegionMeasured) {
        "face[UNAVAILABLE] frame[mean=%.2f peak=%d changedPx=%.1f%%]".format(
          frameMeanAbs, framePeakAbs, frameChangedFraction * 100f,
        )
      } else {
        "face[mean=%.2f peak=%d changedPx=%.1f%% n=%d] frame[mean=%.2f peak=%d changedPx=%.1f%%]".format(
          meanAbs, peakAbs, changedFraction * 100f, samples,
          frameMeanAbs, framePeakAbs, frameChangedFraction * 100f,
        )
      }
  }

  /**
   * @param faceRect normalized (l, t, r, b) in **top-down** frame space, or null to measure the
   *   whole frame only. Values are clamped; a degenerate rect falls back to full-frame.
   */
  fun pixelDiff(
    aTex: Int,
    bTex: Int,
    width: Int,
    height: Int,
    grid: Int = 48,
    faceRect: FloatArray? = null,
  ): PixelDiff? {
    if (aTex <= 0 || bTex <= 0 || width <= 0 || height <= 0) return null
    if (aTex == bTex) return PixelDiff(0f, 0, 0f, 0, faceRegionMeasured = faceRect != null)
    val g = grid.coerceIn(8, 128)

    // ---- save every piece of GL state this routine touches --------------------------------
    // NOTE ON BLEND: GL_BLEND is a CAPABILITY, not an integer setting. `glGetIntegerv(GL_BLEND)`
    // is not a valid query for it on GLES and returns garbage/0 on many drivers, which made the
    // old restore disable blending that the caller had enabled. `glIsEnabled` is the correct
    // query.
    val prevProgram = IntArray(1)
    val prevFbo = IntArray(1)
    val prevViewport = IntArray(4)
    val prevActiveTex = IntArray(1)
    val prevBlendEnabled = GLES20.glIsEnabled(GLES20.GL_BLEND)  // Boolean, not Int
    GLES20.glGetIntegerv(GLES20.GL_CURRENT_PROGRAM, prevProgram, 0)
    GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, prevFbo, 0)
    GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, prevViewport, 0)
    GLES20.glGetIntegerv(GLES20.GL_ACTIVE_TEXTURE, prevActiveTex, 0)
    val prevTexOnUnit0 = IntArray(1)
    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    GLES20.glGetIntegerv(GLES20.GL_TEXTURE_BINDING_2D, prevTexOnUnit0, 0)
    // Vertex-array state: quad.draw() calls glEnableVertexAttribArray/glDisableVertexAttribArray
    // and rebinds GL_ARRAY_BUFFER. A caller that had an attribute array enabled (or any VAO bound
    // through a buffer) would otherwise find its own attribute state changed when we return.
    val prevArrayBuffer = IntArray(1)
    GLES20.glGetIntegerv(GLES20.GL_ARRAY_BUFFER_BINDING, prevArrayBuffer, 0)
    val prevEnabledAttribs = BooleanArray(MAX_TRACKED_ATTRIBS)
    val attribQuery = IntArray(1)
    for (i in 0 until MAX_TRACKED_ATTRIBS) {
      GLES20.glGetVertexAttribiv(i, GLES20.GL_VERTEX_ATTRIB_ARRAY_ENABLED, attribQuery, 0)
      prevEnabledAttribs[i] = attribQuery[0] != 0
    }

    return try {
      val a = sampleGrid(aTex, g) ?: return null
      val b = sampleGrid(bTex, g) ?: return null

      // ---- full-frame statistics ---------------------------------------------------------
      val frame = stats(a, b, 0, 0, g - 1, g - 1, g)
        ?: return null

      // ---- face-region statistics --------------------------------------------------------
      // STRICT: no face rect (or a degenerate one) means the face was NOT measured. The
      // full-frame result is never substituted into the face fields - the caller must report
      // "measurement unavailable" instead of a success it did not observe.
      var face: Diff? = null
      if (faceRect != null && faceRect.size >= 4) {
        val l = faceRect[0].coerceIn(0f, 1f)
        val t = faceRect[1].coerceIn(0f, 1f)
        val r = faceRect[2].coerceIn(0f, 1f)
        val bo = faceRect[3].coerceIn(0f, 1f)
        // grid row 0 is the BOTTOM of the texture (glReadPixels is y-up); frame space is y-down.
        val x0 = Math.floor((l * (g - 1)).toDouble()).toInt().coerceIn(0, g - 1)
        val x1 = Math.ceil((r * (g - 1)).toDouble()).toInt().coerceIn(0, g - 1)
        val y0 = Math.floor(((1f - bo) * (g - 1)).toDouble()).toInt().coerceIn(0, g - 1)
        val y1 = Math.ceil(((1f - t) * (g - 1)).toDouble()).toInt().coerceIn(0, g - 1)
        if (x1 > x0 && y1 > y0) face = stats(a, b, x0, y0, x1, y1, g)
      }
      PixelDiff(
        meanAbs = face?.mean ?: 0f, peakAbs = face?.peak ?: 0,
        changedFraction = face?.changedFraction ?: 0f, samples = face?.samples ?: 0,
        frameMeanAbs = frame.mean, framePeakAbs = frame.peak,
        frameChangedFraction = frame.changedFraction,
        faceRegionMeasured = face != null,
      )
    } catch (t: Throwable) {
      Log.w(TAG, "pixelDiff failed - reporting measurement unavailable", t)
      null
    } finally {
      // ---- restore, in reverse order, everything we changed ------------------------------
      GLES20.glUseProgram(prevProgram[0])
      GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, prevFbo[0])
      GLES20.glViewport(prevViewport[0], prevViewport[1], prevViewport[2], prevViewport[3])
      // Attributes first (quad.draw enabled/disabled one and bound a VBO), then the buffers.
      for (i in 0 until MAX_TRACKED_ATTRIBS) {
        if (prevEnabledAttribs[i]) GLES20.glEnableVertexAttribArray(i)
        else GLES20.glDisableVertexAttribArray(i)
      }
      GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, prevArrayBuffer[0])
      GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
      GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, prevTexOnUnit0[0])
      GLES20.glActiveTexture(prevActiveTex[0])
      // Correct capability restore (see the note where this was captured).
      if (prevBlendEnabled) GLES20.glEnable(GLES20.GL_BLEND) else GLES20.glDisable(GLES20.GL_BLEND)
    }
  }

  private class Diff(
    val mean: Float,
    val peak: Int,
    val changedFraction: Float,
    val samples: Int,
  )

  /** Statistics of |a-b| over the inclusive grid rect [x0..x1] x [y0..y1]. */
  private fun stats(a: IntArray, b: IntArray, x0: Int, y0: Int, x1: Int, y1: Int, g: Int): Diff? {
    if (x1 < x0 || y1 < y0) return null
    var sum = 0L
    var peak = 0
    var changedPx = 0
    var pixels = 0
    var channels = 0
    for (y in y0..y1) {
      for (x in x0..x1) {
        val i = y * g + x
        if (i !in a.indices || i >= b.size) continue
        var moved = false
        for (c in 0..2) {
          val shift = c * 8
          val d = kotlin.math.abs((a[i] ushr shift and 0xFF) - (b[i] ushr shift and 0xFF))
          sum += d.toLong()
          if (d > peak) peak = d
          if (d > CHANGED_PIXEL_LEVELS) moved = true
          channels++
        }
        if (moved) changedPx++
        pixels++
      }
    }
    if (pixels == 0) return null
    return Diff(
      mean = if (channels == 0) 0f else sum.toFloat() / channels,
      peak = peak,
      changedFraction = changedPx.toFloat() / pixels,
      samples = pixels,
    )
  }

  /** Copies a texture into [fboWork] at grid resolution and reads it back as ARGB ints. */
  private fun sampleGrid(tex: Int, grid: Int): IntArray? {
    fboWork.setup(grid, grid)
    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboWork.getFboId())
    GLES20.glViewport(0, 0, grid, grid)
    GLES20.glDisable(GLES20.GL_BLEND)
    val p = cleanupProgram
    if (p == 0) return null
    GLES20.glUseProgram(p)
    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
    GLES20.glUniform1i(u(p, "uTex"), 0)
    GLES20.glUniform1i(u(p, "uFilled"), 0)
    GLES20.glUniform1i(u(p, "uMask"), 0)
    // uIntensity 0 makes CLEANUP_BLEND_FS an exact identity copy of uTex (m < 0.004 -> src).
    GLES20.glUniform1f(u(p, "uIntensity"), 0f)
    quad.draw(GLES20.glGetAttribLocation(p, "aPos"))
    val buf = java.nio.ByteBuffer.allocateDirect(grid * grid * 4)
    GLES20.glReadPixels(0, 0, grid, grid, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
    buf.rewind()
    val out = IntArray(grid * grid)
    for (i in out.indices) {
      val r = buf.get().toInt() and 0xFF
      val gg = buf.get().toInt() and 0xFF
      val b = buf.get().toInt() and 0xFF
      val a = buf.get().toInt() and 0xFF
      out[i] = (a shl 24) or (r shl 16) or (gg shl 8) or b
    }
    return out
  }

  fun readBack(tex: Int, width: Int, height: Int, fbo: GlFramebuffer): Bitmap? {
    return try {
      fbo.setup(width, height)
      GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo.getFboId())
      GLES20.glViewport(0, 0, width, height)
      GLES20.glDisable(GLES20.GL_BLEND)
      // Blit the source texture into the FBO with the cleanup program (identity copy).
      val p = cleanupProgram
      GLES20.glUseProgram(p)
      GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
      GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
      GLES20.glUniform1i(u(p, "uTex"), 0)
      GLES20.glUniform1i(u(p, "uFilled"), 0)
      GLES20.glUniform1i(u(p, "uMask"), 0)
      GLES20.glUniform1f(u(p, "uIntensity"), 0f)
      quad.draw(GLES20.glGetAttribLocation(p, "aPos"))
      val buf = java.nio.ByteBuffer.allocateDirect(width * height * 4)
      GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
      buf.rewind()
      val pixels = IntArray(width * height)
      for (y in 0 until height) {
        val srcY = height - 1 - y // GL bottom-up -> bitmap top-down
        for (x in 0 until width) {
          val o = (srcY * width + x) * 4
          val r = buf.get(o).toInt() and 0xFF
          val g = buf.get(o + 1).toInt() and 0xFF
          val b = buf.get(o + 2).toInt() and 0xFF
          pixels[y * width + x] = android.graphics.Color.argb(255, r, g, b)
        }
      }
      Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    } catch (t: Throwable) {
      Log.w(TAG, "readBack failed", t)
      null
    }
  }

  private var zeroTex = 0

  /** 1x1 transparent-black texture for passes without face masks (e.g. manual-only lights). */
  fun dummyZeroTex(): Int {
    if (zeroTex != 0) return zeroTex
    zeroTex = uploadRgba(byteArrayOf(0, 0, 0, 0), 1, 1)
    return zeroTex
  }

  fun onContextLost() {
    skinProgram = 0; blurProgram = 0; beautyProgram = 0; makeupProgram = 0; hairProgram = 0; lightProgram = 0; cleanupProgram = 0; splitProgram = 0
    if (zeroTex != 0) {
      GLES20.glDeleteTextures(1, intArrayOf(zeroTex), 0)
      zeroTex = 0
    }
    uniformCache.clear()
    lastBrokenSignature = null
    synchronized(maskCache) { maskCache.clear() }
    brushCache.clear()
    fboA.release()
    fboB.release()
    fboWork.release()
    fboSplit.release()
    fboBlurH.release()
    fboBlurV.release()
  }

  fun release() = onContextLost()

  companion object {
    private const val TAG = "RetouchRenderEngine"
    private const val MAX_MASK_CACHE = 12
    private const val MAX_BRUSH_CACHE = 16

    /**
     * Per-channel 0..255 delta above which a sampled pixel counts as "really changed".
     *
     * LIVES IN THE COMPANION ON PURPOSE: [PixelDiff] is a nested (static) class and cannot see
     * an instance property of the enclosing engine - referencing one from there is a compile
     * error ("unresolved reference"), which is exactly what the first version of this patch did.
     */
    const val CHANGED_PIXEL_LEVELS = 2

    /** Mean delta on the comparison grid above which a pass is called visibly effective. */
    const val VISIBLE_CHANGE_MEAN = 0.35f

    /**
     * How many vertex attribute slots [pixelDiff] saves/restores. The stage only ever uses a
     * handful (position + texcoord), and GLES 2 guarantees at least 8, so 8 is the safe bound.
     */
    const val MAX_TRACKED_ATTRIBS = 8
  }
}
