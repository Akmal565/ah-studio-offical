package com.example.engine.composition.gpu

import android.opengl.GLES20
import android.util.Log
import com.ahstudio.face.gl.FullscreenQuad
import com.ahstudio.face.gl.GlUtil
import kotlin.contracts.contract
import kotlin.math.max

/**
 * Executes the mask-based Body Effects (Silhouette / Neon Outline / Glow / Pixelate / Blur /
 * Spotlight) in ONE full-screen shader pass over the clip texture, driven by the REAL on-device
 * person mask.
 *
 * The mask is NOT computed here: the stage asks the compositor's own [SubjectCutoutStage]
 * (ensureMask) for the clip's person mask, which is analysed off the GL thread from the clip's
 * texture readback and therefore lives in the texture's own UV space - rotation / crop /
 * keyframes / body warp all line up with zero extra maths, and export gets deterministic
 * per-bucket masks through the same cadence the AI cutout uses.
 *
 * Strict pass-through (returns [srcTex]) when there is no effect, the segmentation model is
 * unavailable, no mask exists yet (preview; a fresh one lands via the registry's onMaskReady
 * hook which re-renders the paused frame), or anything fails. Draft previews are consumed only
 * when [blocking] is false, so an export can never render an uncommitted draft.
 *
 * THE BLACK-FRAME RULE (the reported "Body Effects turn the playback preview black" bug): this
 * pass CLEARS its output framebuffer before drawing, so a draw that failed for any reason (GL
 * error raised anywhere in the pass, driver refusing the draw) must never hand back that cleared
 * texture — adopting it replaced the video frame with a fully black one while the frame still
 * counted as presented (every compositor watchdog stayed silent), and the old latch never fired
 * because GL errors do not throw. A failed pass therefore returns the ORIGINAL frame ([srcTex])
 * and counts a strike toward the 3-strike latch below — the same honest contract
 * [GpuCompositionRenderer.applyEffect] enforces for the post-process effect pass.
 */
class BodyMaskFxStage {

  private val quad = FullscreenQuad()
  private var program = 0
  /** GL failures must degrade to the original video, never to black: see [StrikeLatch]. */
  private val latch = StrikeLatch()
  /** Mask mode the stage was last armed for (see [apply]): a DIFFERENT selection re-arms. */
  private var lastArmedMode: com.example.engine.effects.master.BodyMaskMode? = null
  /** Selection epoch the latch was last armed with (see [Params.selectionEpoch]). */
  private var lastArmedEpoch: Long = Long.MIN_VALUE

  private var aPos = 0
  private var uTex = 0
  private var uMask = 0
  private var uMode = 0
  private var uColor = 0
  private var uIntensity = 0
  private var uTexel = 0
  private var uBlocks = 0
  private var uTime = 0
  private var uAspect = 0
  private var uMaskFromAlpha = 0
  private var uSourcePremultiplied = 0
  private val alphaFallbackLogged = mutableSetOf<String>()

  private val out = GlFramebuffer()

  /** One mask-FX draw request (committed effect or preview draft). */
  data class Params(
    val mode: com.example.engine.effects.master.BodyMaskMode,
    val colorArgb: Long,
    val intensity: Float,
    /**
     * Selection epoch of the draft registry at the time this frame's params were built
     * ([BodyEffectsDraftRegistry.selectionEpoch]). The 3-strike GL latch re-arms when this
     * advances — i.e. when the user taps a preset AGAIN, even the SAME one. Re-arming keyed
     * only on the mode left a same-preset re-tap permanently silent after a GL failure storm:
     * the latch exists to survive a broken-context storm, not to silence the user's explicit
     * retry. Committed-only frames carry [COMMITTED_EPOCH] and never re-arm the latch.
     */
    val selectionEpoch: Long = COMMITTED_EPOCH,
    /** Optional already-computed mask in the source texture's UV space. */
    val maskTextureId: Int = 0,
    /** Use the source texture's alpha as the mask (PNG/sticker/shape content, no person model). */
    val useSourceAlpha: Boolean = false,
    /** If person detection has no result, use source alpha instead of passing through. */
    val allowSourceAlphaFallback: Boolean = false,
    /** Source and destination use premultiplied alpha (Canvas/sticker/shape textures). */
    val sourcePremultiplied: Boolean = false,
  ) {
    companion object {
      /** Epoch value for params built from COMMITTED state (no live draft): never re-arms. */
      const val COMMITTED_EPOCH = Long.MIN_VALUE
    }
  }

  fun apply(
    clipId: String?,
    params: Params?,
    srcTex: Int,
    width: Int,
    height: Int,
    maskStage: SubjectCutoutStage,
    frameKeyUs: Long,
    blocking: Boolean,
    /**
     * Mask-identity key override. [frameKeyUs] drives BOTH the uTime animation clock and the
     * mask cache bucket; a consumer whose PICTURE is static across frames (the effect-thumbnail
     * gallery renders one tile for the whole loop) pins [maskKeyUs] so the person mask is
     * analysed ONCE for the whole sequence instead of once per 200 ms bucket, while uTime keeps
     * advancing. Null keeps the historical behaviour (mask keyed by [frameKeyUs]).
     */
    maskKeyUs: Long? = null,
  ): Int {
    // A NEW user selection re-arms the stage: the 3-strike latch exists to survive a broken GL
    // context storm, not to permanently silence every preset the user taps AFTER a transient
    // failure. Re-arm fires when the preset CHANGES (mode) or when a NEW draft selection epoch
    // arrives (re-tapping the SAME preset). Committed-only frames (no draft) never re-arm:
    // their epoch stays COMMITTED_EPOCH, so a latch earned during playback holds until the
    // user actually interacts again.
    if (reArmNeeded(lastArmedMode, lastArmedEpoch, params)) {
      lastArmedMode = params?.mode
      lastArmedEpoch = params?.selectionEpoch ?: BodyMaskFxStage.Params.COMMITTED_EPOCH
      latch.onSelectionChanged()
    }
    if (latch.disabled || stageInactive(params, clipId, srcTex, width, height)) return srcTex

    val prevFbo = IntArray(1); GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, prevFbo, 0)
    val prevViewport = IntArray(4); GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, prevViewport, 0)
    val prevProgram = IntArray(1); GLES20.glGetIntegerv(GLES20.GL_CURRENT_PROGRAM, prevProgram, 0)
    val prevActive = IntArray(1); GLES20.glGetIntegerv(GLES20.GL_ACTIVE_TEXTURE, prevActive, 0)
    GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
    val prevTex1 = IntArray(1); GLES20.glGetIntegerv(GLES20.GL_TEXTURE_BINDING_2D, prevTex1, 0)
    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    val prevTex0 = IntArray(1); GLES20.glGetIntegerv(GLES20.GL_TEXTURE_BINDING_2D, prevTex0, 0)
    val prevVao = GlEsCompat.currentVao()
    val prevArrayBuf = IntArray(1); GLES20.glGetIntegerv(GLES20.GL_ARRAY_BUFFER_BINDING, prevArrayBuf, 0)
    val blendWasOn = GLES20.glIsEnabled(GLES20.GL_BLEND)
    val depthWasOn = GLES20.glIsEnabled(GLES20.GL_DEPTH_TEST)
    val scissorWasOn = GLES20.glIsEnabled(GLES20.GL_SCISSOR_TEST)

    return try {
      ensureGl()
      GlEsCompat.bindVao(0)
      GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
      GLES20.glDisable(GLES20.GL_BLEND)
      GLES20.glDisable(GLES20.GL_DEPTH_TEST)
      GLES20.glDisable(GLES20.GL_SCISSOR_TEST)

      // Pending GL errors from earlier draws in this frame must NOT be attributed to this pass:
      // the post-draw check below is the black-frame gate, so the queue starts clean.
      drainPendingGlErrors()

      // Resolve the mask in the source texture's own UV space. Rasterised layers can use their
      // real alpha directly; media layers use the on-device person mask when available. The
      // optional alpha fallback is deliberately explicit: it is used only by callers for effects
      // that are allowed to work without person detection (and for shape/sticker content masks).
      var maskFromAlpha = params.maskTextureId <= 0 && params.useSourceAlpha
      val maskTex = when {
        params.maskTextureId > 0 -> params.maskTextureId
        params.useSourceAlpha -> srcTex
        else -> {
          val hasMask = maskStage.ensureMask(
            clipId = clipId,
            srcTex = srcTex,
            analysisAspect = width.toFloat() / max(1, height),
            analysisRotation = 0,
            frameKeyUs = maskKeyUs ?: frameKeyUs,
            blocking = blocking,
          )
          if (!hasMask) {
            if (!params.allowSourceAlphaFallback) {
              Log.w(TAG, "Body mask unavailable for layer $clipId; keeping the original texture")
              return srcTex
            }
            maskFromAlpha = true
            if (alphaFallbackLogged.add(clipId)) {
              Log.i(TAG, "Body mask unavailable for layer $clipId; using its real alpha mask")
            }
            srcTex
          } else {
            maskStage.latestMaskTexture(clipId).also { tex ->
              if (tex <= 0) {
                Log.w(TAG, "Body mask texture missing for layer $clipId; keeping the original texture")
                return srcTex
              }
            }
          }
        }
      }
      if (maskTex <= 0) return srcTex

      out.setup(width, height)
      GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, out.getFboId())
      GLES20.glViewport(0, 0, width, height)
      GLES20.glClearColor(0f, 0f, 0f, 0f)
      GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

      GLES20.glUseProgram(program)
      GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
      GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, srcTex)
      GLES20.glUniform1i(uTex, 0)
      GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
      GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTex)
      GLES20.glUniform1i(uMask, 1)
      GLES20.glUniform1f(uMaskFromAlpha, if (maskFromAlpha) 1f else 0f)
      GLES20.glUniform1f(
        uSourcePremultiplied, if (params.sourcePremultiplied) 1f else 0f
      )

      GLES20.glUniform1i(uMode, params.mode.ordinal)
      val c = params.colorArgb
      GLES20.glUniform3f(
        uColor,
        ((c shr 16) and 0xFF) / 255f,
        ((c shr 8) and 0xFF) / 255f,
        (c and 0xFF) / 255f
      )
      val intensity = params.intensity.coerceIn(0f, 1f)
      GLES20.glUniform1f(uIntensity, intensity)
      GLES20.glUniform2f(uTexel, 1f / width, 1f / height)
      // Block count for pixelation: higher intensity = bigger blocks (fewer cells across).
      val blocks = (96f - intensity * 56f).coerceIn(28f, 96f)
      val blockAspect = width.toFloat() / max(1, height)
      GLES20.glUniform2f(uBlocks, if (blockAspect >= 1f) blocks else blocks * blockAspect,
        if (blockAspect >= 1f) blocks / blockAspect else blocks)
      // Animation clock for the animated mask modes: the frame's timeline position in seconds.
      // The same timeline position always produces the same phase in preview AND export.
      GLES20.glUniform1f(uTime, frameKeyUs.coerceAtLeast(0L) / 1_000_000f)
      GLES20.glUniform1f(uAspect, blockAspect)

      quad.draw(aPos)

      // THE BLACK-FRAME GATE. `out` was cleared to (0,0,0,0) before the draw, so anything short
      // of a verified-clean pass must NOT be adopted: a silent GL error (GL_INVALID_OPERATION at
      // draw time, a sampler conflict, a driver refusing the draw) leaves the cleared BLACK
      // texture in place, and returning it replaced the composed video frame with black while
      // the frame still counted as presented. GL errors do not throw, so the catch block below
      // can never see them — the explicit check is the only honest failure signal. A failed
      // pass keeps the ORIGINAL video frame and counts one strike toward the latch.
      val drawError = GLES20.glGetError()
      if (drawError != GLES20.GL_NO_ERROR) {
        val extra = drainPendingGlErrors()
        latch.onFailure()
        val codes = extra.joinToString(prefix = "", postfix = "") { String.format(" 0x%x", it) }
        Log.e(
          TAG,
          String.format(
            "Body mask FX pass raised GL error 0x%x%s; passing the ORIGINAL frame through " +
              "instead of the cleared black output (strike %d/3%s)",
            drawError, codes, latch.strikes, if (latch.disabled) " - stage disabled until the next selection" else ""
          )
        )
        return srcTex
      }

      GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
      GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
      GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
      GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
      latch.onSuccess()
      out.getTextureId()
    } catch (t: Throwable) {
      Log.e(TAG, "Body mask FX failed; passing frames through", t)
      latch.onFailure()
      srcTex
    } finally {
      GlEsCompat.bindVao(prevVao)
      GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, prevArrayBuf[0])
      GLES20.glUseProgram(prevProgram[0])
      GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
      GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, prevTex1[0])
      GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
      GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, prevTex0[0])
      GLES20.glActiveTexture(prevActive[0])
      GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, prevFbo[0])
      GLES20.glViewport(prevViewport[0], prevViewport[1], prevViewport[2], prevViewport[3])
      if (blendWasOn) GLES20.glEnable(GLES20.GL_BLEND)
      if (depthWasOn) GLES20.glEnable(GLES20.GL_DEPTH_TEST)
      if (scissorWasOn) GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
    }
  }

  private fun ensureGl() {
    if (program != 0) return
    program = GlUtil.createProgram(VS, FS)
    aPos = GLES20.glGetAttribLocation(program, "aPos")
    uTex = GLES20.glGetUniformLocation(program, "uTex")
    uMask = GLES20.glGetUniformLocation(program, "uMask")
    uMode = GLES20.glGetUniformLocation(program, "uMode")
    uColor = GLES20.glGetUniformLocation(program, "uColor")
    uIntensity = GLES20.glGetUniformLocation(program, "uIntensity")
    uTexel = GLES20.glGetUniformLocation(program, "uTexel")
    uBlocks = GLES20.glGetUniformLocation(program, "uBlocks")
    uTime = GLES20.glGetUniformLocation(program, "uTime")
    uAspect = GLES20.glGetUniformLocation(program, "uAspect")
    uMaskFromAlpha = GLES20.glGetUniformLocation(program, "uMaskFromAlpha")
    uSourcePremultiplied = GLES20.glGetUniformLocation(program, "uSourcePremultiplied")
  }

  /** GL errors pending right now, drained so a failure check is attributable to its own pass. */
  private fun drainPendingGlErrors(): List<Int> {
    val codes = ArrayList<Int>(4)
    repeat(16) {
      val error = GLES20.glGetError()
      if (error == GLES20.GL_NO_ERROR) return codes
      codes += error
    }
    return codes
  }

  fun onContextLost() {
    program = 0
    latch.onContextRestored()
    out.release()
  }

  fun release() {
    out.release()
    if (program != 0) { GLES20.glDeleteProgram(program); program = 0 }
  }

  /**
   * The pure 3-strike decision the stage renders with (JVM-testable, no GL): three CONSECUTIVE
   * pass failures disable the stage so a broken GPU path degrades to the ORIGINAL VIDEO instead
   * of black frames; any success or a new user selection (see [onSelectionChanged]) re-arms it,
   * and a context restore resets the whole state machine.
   */
  internal class StrikeLatch(private val maxStrikes: Int = 3) {
    var strikes: Int = 0
      private set
    var disabled: Boolean = false
      private set

    fun onFailure() {
      strikes++
      if (strikes >= maxStrikes) disabled = true
    }

    fun onSuccess() {
      strikes = 0
    }

    /** A NEW user selection is an explicit retry: the latch must never silence it. */
    fun onSelectionChanged() {
      strikes = 0
      disabled = false
    }

    /** The GL context was rebuilt (EglCore recreation): every invalid resource is gone. */
    fun onContextRestored() {
      strikes = 0
      disabled = false
    }
  }

  internal companion object {
    const val TAG = "BodyMaskFxStage"

    /**
     * The re-arm rule of [apply]: a preset CHANGE or a NEW selection epoch (re-tap) re-arms the
     * 3-strike latch; a committed-only frame stream (params present with [Params.COMMITTED_EPOCH])
     * does not, so a latch earned during playback holds until the user actually interacts again.
     */
    fun reArmNeeded(previousMode: com.example.engine.effects.master.BodyMaskMode?, previousEpoch: Long, params: Params?): Boolean =
      params?.mode != previousMode || (params != null && params.selectionEpoch != previousEpoch)

    /**
     * The pass-through gate of [apply]: no effect selected (None / suppression), a zeroed
     * intensity, an unknown clip, an invalid source texture or an invalid viewport renders the
     * ORIGINAL frame untouched. Pinning it as a pure function keeps "None restores the original
     * video" provable without a GL context. The contract restores the nullability smart casts
     * the inline condition used to give [apply]: when this returns false, the params and the
     * clip id are usable as non-null values.
     */
    @OptIn(kotlin.contracts.ExperimentalContracts::class)
    fun stageInactive(params: Params?, clipId: String?, srcTex: Int, width: Int, height: Int): Boolean {
      contract {
        returns(false) implies (params != null && clipId != null)
      }
      return params == null || params.intensity <= 0f || clipId == null ||
        srcTex <= 0 || width <= 0 || height <= 0
    }

    const val VS = """
      attribute vec2 aPos;
      varying vec2 vUv;
      void main() { vUv = aPos * 0.5 + 0.5; gl_Position = vec4(aPos, 0.0, 1.0); }
    """

    /**
     * One shader, eleven modes (order = BodyMaskMode.ordinal):
     *  0 SILHOUETTE       flat colour fill of the person region
     *  1 NEON_OUTLINE     edge ring from the mask (dilate - erode) + soft outer halo
     *  2 GLOW             soft luminous glow over/around the silhouette + mild inner brighten
     *  3 PIXELATE         blocky sampling inside the person region only
     *  4 BLUR             ring-blur inside the person region only (background keeps detail)
     *  5 SPOTLIGHT        person stays bright, surroundings dim
     *  6 GHOST_DOUBLE     luminous offset double of the person (uTime drives the drift)
     *  7 HAND_DRAWN       animated ink sketch of the person's mask edge (wobble on uTime)
     *  8 ELECTRIC_BORDER  flickering electric arcs along the mask edge
     *  9 ELECTRIC_BURN    burning ember edge eating into the person region
     * 10 FLASH_GLASSING   glass flash + shatter streaks over the person region
     */
    const val FS = """
      precision highp float;
      varying vec2 vUv;
      uniform sampler2D uTex;
      uniform sampler2D uMask;
      uniform int uMode;
      uniform vec3 uColor;
      uniform float uIntensity;
      uniform vec2 uTexel;
      uniform vec2 uBlocks;
      uniform float uTime;
      uniform float uAspect;
      uniform float uMaskFromAlpha;
      uniform float uSourcePremultiplied;

      const int EDGE_TAPS = 12;
      const int WIDE_TAPS = 10;

      vec2 ringOffset(int i, int count, float radius) {
        float ang = 6.2831853 / float(count) * float(i);
        return vec2(cos(ang), sin(ang)) * radius;
      }

      // ---- deterministic noise helpers for the animated modes (no external state) ----------
      float hash21(vec2 p) {
        p = fract(p * vec2(233.34, 851.73));
        p += dot(p, p + 23.45);
        return fract(p.x * p.y);
      }

      float vnoise(vec2 p) {
        vec2 i = floor(p); vec2 f = fract(p);
        vec2 u = f * f * (3.0 - 2.0 * f);
        return mix(mix(hash21(i), hash21(i + vec2(1.0, 0.0)), u.x),
                   mix(hash21(i + vec2(0.0, 1.0)), hash21(i + vec2(1.0, 1.0)), u.x), u.y);
      }

      // Value noise sampled in ASPECT-CORRECTED space so arcs/burns are not stretched.
      float anoise(vec2 uv) { return vnoise(vec2(uv.x * uAspect, uv.y) * 7.0); }

      float maskChannel(vec2 uv) {
        vec4 sampleMask = texture2D(uMask, clamp(uv, 0.0, 1.0));
        return uMaskFromAlpha > 0.5 ? sampleMask.a : sampleMask.r;
      }

      float maskAt(vec2 uv) { return smoothstep(0.35, 0.62, maskChannel(uv)); }

      // Sticker/shape textures and their destination layers use premultiplied alpha. All effect
      // branches above work in straight space, so multiply RGB by the layer alpha once here.
      // Video masks keep the historical shader output unchanged.
      vec4 preservePremultipliedAlpha(vec4 color) {
        if (uSourcePremultiplied > 0.5) color.rgb *= color.a;
        return color;
      }

      // Bitmap uploads and Canvas rasterisation are premultiplied. Effect math is clearer and
      // correct in straight space; convert back only when writing the premultiplied layer output.
      vec4 sourceSample(vec2 uv) {
        vec4 sampleSource = texture2D(uTex, clamp(uv, 0.0, 1.0));
        if (uSourcePremultiplied > 0.5) {
          if (sampleSource.a > 0.0001) sampleSource.rgb /= sampleSource.a;
          else sampleSource.rgb = vec3(0.0);
        }
        return sampleSource;
      }

      // The mask edge: difference between a dilated and an eroded sample over [radius] texels.
      float maskEdge(vec2 uv, float radius) {
        float dmin = maskAt(uv); float dmax = dmin;
        for (int i = 0; i < EDGE_TAPS; i++) {
          float mm = maskAt(uv + ringOffset(i, EDGE_TAPS, radius) * uTexel);
          dmin = min(dmin, mm); dmax = max(dmax, mm);
        }
        return clamp(dmax - dmin, 0.0, 1.0);
      }

      void main() {
        vec4 src = sourceSample(vUv);
        float raw = maskChannel(vUv);
        // Clean the confidence mask: solid interior, softly feathered edge.
        float m = smoothstep(0.35, 0.62, raw);

        if (uMode == 0) {
          gl_FragColor = preservePremultipliedAlpha(vec4(mix(src.rgb, uColor, m * uIntensity), src.a));
          return;
        }

        if (uMode == 1) {
          // Outline: difference between the dilated and eroded mask over a tight ring.
          float dmin = m; float dmax = m; float g = 0.0;
          for (int i = 0; i < EDGE_TAPS; i++) {
            float mm = smoothstep(0.35, 0.62, maskChannel(vUv + ringOffset(i, EDGE_TAPS, 2.6) * uTexel));
            dmin = min(dmin, mm); dmax = max(dmax, mm);
          }
          for (int i = 0; i < WIDE_TAPS; i++) {
            g += smoothstep(0.35, 0.62, maskChannel(vUv + ringOffset(i, WIDE_TAPS, 9.0) * uTexel));
          }
          g /= float(WIDE_TAPS);
          float edge = clamp(dmax - dmin, 0.0, 1.0);
          float halo = clamp(g - m, 0.0, 1.0);
          vec3 neon = uColor * (edge * 1.35 + halo * 0.55);
          gl_FragColor = preservePremultipliedAlpha(vec4(src.rgb + neon * uIntensity, src.a));
          return;
        }

        if (uMode == 2) {
          // Glow: wide blurred mask, additive over the frame, plus a gentle inner lift.
          float g = 0.0;
          for (int i = 0; i < WIDE_TAPS; i++) {
            g += smoothstep(0.35, 0.62, maskChannel(vUv + ringOffset(i, WIDE_TAPS, 8.0) * uTexel));
          }
          g /= float(WIDE_TAPS);
          float halo = clamp(g - m * 0.35, 0.0, 1.0);
          vec3 lift = src.rgb * (0.30 * m);
          gl_FragColor = preservePremultipliedAlpha(vec4(src.rgb + uColor * (halo * 0.85 + m * 0.30) * uIntensity + lift * uIntensity, src.a));
          return;
        }

        if (uMode == 3) {
          vec2 cell = uBlocks * uTexel;
          vec2 cellUv = (floor(vUv / cell) + 0.5) * cell;
          vec3 px = sourceSample(cellUv).rgb;
          gl_FragColor = preservePremultipliedAlpha(vec4(mix(src.rgb, px, m * uIntensity), src.a));
          return;
        }

        if (uMode == 4) {
          // Ring blur weighted by the tap's own mask so person colours stay inside the person.
          vec3 acc = src.rgb; float wsum = 1.0;
          for (int i = 0; i < EDGE_TAPS; i++) {
            vec2 off = ringOffset(i, EDGE_TAPS, 1.0);
            vec2 uv = clamp(vUv + off * 5.0 * uTexel, 0.0, 1.0);
            float w = smoothstep(0.35, 0.62, maskChannel(uv));
            acc += sourceSample(uv).rgb * w;
            wsum += w;
            vec2 uv2 = clamp(vUv + off * 10.0 * uTexel, 0.0, 1.0);
            float w2 = smoothstep(0.35, 0.62, maskChannel(uv2)) * 0.6;
            acc += sourceSample(uv2).rgb * w2;
            wsum += w2;
          }
          vec3 blurred = acc / wsum;
          gl_FragColor = preservePremultipliedAlpha(vec4(mix(src.rgb, blurred, m * uIntensity), src.a));
          return;
        }

        if (uMode == 6) {
          // Glowing Double: a luminous ghost copy of the person, sampled from an offset mask
          // position so it hugs the real silhouette, drifting on the frame clock. The real
          // person stays untouched; the double is additive light beside them.
          float drift = sin(uTime * 2.1) * 3.5 * uTexel.x;
          float rise = cos(uTime * 1.4) * 3.0 * uTexel.y;
          float gm = maskAt(vUv + vec2(drift, rise));
          // Widen the ghost so it reads as a separate luminous body, then keep only the band
          // that does not overlap the real person (outside = halo, inside = soft double).
          float wide = 0.0;
          for (int i = 0; i < WIDE_TAPS; i++) {
            wide += maskAt(vUv + vec2(drift, rise) + ringOffset(i, WIDE_TAPS, 7.0) * uTexel);
          }
          wide /= float(WIDE_TAPS);
          float ghost = clamp(wide * 1.15 - m * 0.55, 0.0, 1.0);
          // Chromatic split: sample the frame where the ghost body sits.
          vec3 gc = sourceSample(clamp(vUv + vec2(drift, rise) * 2.4, 0.0, 1.0)).rgb;
          vec3 tint = uColor * (0.65 + 0.35 * sin(uTime * 3.3 + gm * 9.0));
          vec3 glow = mix(gc, tint, 0.55) * ghost;
          gl_FragColor = preservePremultipliedAlpha(vec4(src.rgb + glow * uIntensity * 1.35, src.a));
          return;
        }

        if (uMode == 7) {
          // Hand Drawn: an ink outline of the mask edge with a wobbly sketch offset animated
          // on the clock — two slightly different wobble phases double-struck like pencil passes.
          float wob = anoise(vUv * 3.0 + vec2(uTime * 0.9, -uTime * 0.7)) - 0.5;
          float wob2 = anoise(vUv * 5.0 - vec2(uTime * 1.3, uTime * 0.5)) - 0.5;
          vec2 juv = vUv + vec2(wob, wob2) * 4.5 * uTexel;
          float e1 = maskEdge(juv, 2.2);
          float e2 = maskEdge(vUv + vec2(wob2, wob) * 3.0 * uTexel, 3.4);
          float ink = clamp(max(e1, e2 * 0.7), 0.0, 1.0);
          // Dash the stroke so it reads hand-drawn rather than neon.
          float dash = step(0.35, fract((vUv.x + vUv.y) * 90.0 + uTime * 0.6));
          vec3 paper = vec3(1.0) - src.rgb;
          vec3 inkCol = uColor * ink * (0.55 + 0.45 * dash);
          gl_FragColor = preservePremultipliedAlpha(vec4(src.rgb + inkCol * uIntensity + paper * ink * 0.08 * uIntensity, src.a));
          return;
        }

        if (uMode == 8) {
          // Electric Border: crackling arcs hugging the mask edge — noise-displaced edge band
          // whose brightness flickers on a fast clock. Background is untouched.
          float e = maskEdge(vUv, 2.4);
          float arcN = anoise(vUv * 4.0 + vec2(0.0, uTime * 3.1));
          float flicker = 0.55 + 0.45 * sin(uTime * 23.0 + arcN * 40.0);
          float band = smoothstep(0.12, 0.75, e * (0.6 + 0.8 * arcN));
          float halo = 0.0;
          for (int i = 0; i < WIDE_TAPS; i++) {
            halo += maskAt(vUv + ringOffset(i, WIDE_TAPS, 6.0) * uTexel);
          }
          halo = clamp(halo / float(WIDE_TAPS) - m, 0.0, 1.0) * 0.35;
          vec3 hot = uColor * (band * (0.9 + 0.6 * flicker) + halo * flicker);
          vec3 white = vec3(1.0) * band * flicker * 0.45;
          gl_FragColor = preservePremultipliedAlpha(vec4(src.rgb + (hot + white) * uIntensity, src.a));
          return;
        }

        if (uMode == 9) {
          // Electric Burn: an ember front that eats inward from the mask edge. The burn line
          // walks with time (noise-modulated), embers glow, and the char darkens the person.
          float inward = clamp(vnoise(vec2(vUv.x * uAspect, vUv.y) * 9.0) * 0.7 + 0.3, 0.0, 1.0);
          float burnFront = fract(uTime * 0.35) * 0.85 + 0.05;
          // Signed distance proxy: 0 at the edge, 1 deep inside the person.
          float inside = m;
          float ringR = 26.0;
          float dmin = inside;
          for (int i = 0; i < EDGE_TAPS; i++) {
            dmin = min(dmin, maskAt(vUv + ringOffset(i, EDGE_TAPS, ringR) * uTexel));
          }
          float edgeDist = inside - dmin; // ~0 at the boundary, larger inside
          float depth = clamp(edgeDist * 3.2, 0.0, 1.0);
          float front = m * (1.0 - smoothstep(0.0, 0.22 + 0.25 * inward, abs(depth - burnFront)));
          float embers = pow(vnoise(vec2(vUv.x * uAspect, vUv.y) * 24.0 + uTime * 2.0), 2.0);
          vec3 ember = mix(vec3(1.0, 0.55, 0.1), vec3(1.0, 0.15, 0.02), embers);
          vec3 burn = ember * (front * 1.25 + front * embers * 1.8) + uColor * front * 0.35;
          vec3 charred = src.rgb * (1.0 - 0.5 * front * uIntensity);
          gl_FragColor = preservePremultipliedAlpha(vec4(charred + burn * uIntensity, src.a));
          return;
        }

        if (uMode == 10) {
          // Flash Glassing: a glass sheen over the person region with shatter streak lines and
          // a travelling specular flash. Deterministic in time; background untouched.
          vec2 dir = normalize(vec2(0.8 + 0.2 * sin(uTime * 0.6), 1.0));
          float sweep = fract(uTime * 0.45);
          float line = dot(vUv, dir);
          float flash = (1.0 - smoothstep(0.0, 0.06, abs(line - sweep))) + 0.5 * (1.0 - smoothstep(0.0, 0.02, abs(line - fract(sweep + 0.5))));
          // Shatter streaks: thin bright cracks at hashed angles inside the person.
          float cracks = 0.0;
          for (int i = 0; i < 5; i++) {
            float fi = float(i);
            vec2 cdir = normalize(vec2(hash21(vec2(fi, 1.0)) - 0.5, hash21(vec2(fi, 7.0)) - 0.5));
            float d = abs(dot(vUv - vec2(hash21(vec2(fi, 3.0)), hash21(vec2(fi, 5.0))), vec2(-cdir.y, cdir.x)));
            cracks += (1.0 - smoothstep(0.0, 0.0035, d)) * step(hash21(vec2(fi, 11.0)), 0.85);
          }
          cracks = clamp(cracks, 0.0, 1.0);
          vec3 glassy = src.rgb * (0.92 + 0.20 * m);
          vec3 sheen = vec3(0.85, 0.93, 1.0) * (flash * 0.55 + cracks * 0.85);
          gl_FragColor = preservePremultipliedAlpha(vec4(mix(src.rgb, glassy, m * uIntensity) + sheen * m * uIntensity, src.a));
          return;
        }

        // Spotlight: dim everything that is not the person.
        float soft = max(m, smoothstep(0.35, 0.9, raw) * 0.25);
        float dim = mix(1.0 - 0.75 * uIntensity, 1.0, soft);
        gl_FragColor = preservePremultipliedAlpha(vec4(src.rgb * dim, src.a));
      }
    """
  }
}
