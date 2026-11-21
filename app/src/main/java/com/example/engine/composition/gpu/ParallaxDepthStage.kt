package com.example.engine.composition.gpu

import android.opengl.GLES20
import com.example.domain.model.VideoClip
import com.example.engine.effects.motion3d.Motion3DMath

/**
 * 3D Parallax Depth — the GPU depth stage behind the "3D Parallax Depth" preset
 * (EffectType.M3D_PARALLAX, processor GPU_DEPTH_STAGE).
 *
 * Genuine 2.5D depth processing, not a simulated zoom: the frame is split into two real depth
 * layers with the ON-DEVICE subject segmentation mask (the same per-clip matte texture the
 * SubjectCutoutStage / BodyMaskFxStage consume — brush-refined by the user where they chose to),
 * and a slow virtual camera drift moves the BACKGROUND layer against the anchored FOREGROUND
 * layer. Where the mask is empty (no subject detected / cutout unavailable) the stage is an
 * honest pass-through — it never fakes depth with a global warp.
 *
 * Stage contract (same as every compositor stage): [apply] returns the input texture unchanged
 * when there is nothing to do (no params, no mask, GL unavailable, or a fatal program error —
 * the stage latches itself off rather than spewing GL errors per frame), and otherwise returns
 * a new texture holding the composited parallax frame.
 *
 * Preview/export parity: the parameters come from the SAME EffectClip.paramsJson both paths
 * resolve (the renderer looks the effect up in the evaluated frame's activeEffects — committed
 * clips for export, the synthetic draft clip while the panel is previewing), so the preview is
 * pixel-consistent with the export.
 *
 * @param timeSec      time within the effect window (drives the camera drift phase)
 * @param params       spec-ordered [depth, softness, drift] — from the effect's paramsJson
 */
class ParallaxDepthStage {

  private val tag = "ParallaxDepthStage"

  @Volatile
  private var disabled = false

  private var program = 0
  private var fbo: GlFramebuffer? = null
  private var uniformCache: ProgramUniformCache? = null

  // Uniform locations (resolved lazily, cached)
  private var uMVPMatrix = -1
  private var uTexMatrix = -1
  private var uColorTex = -1
  private var uMaskTex = -1
  private var uBgOffset = -1
  private var uSoftness = -1
  private var uIntensity = -1

  private fun ensureProgram(): Boolean {
    if (program != 0) return true
    if (disabled) return false
    val vert = GpuShaders.VERTEX_SHADER
    val frag = """
      precision mediump float;
      varying vec2 vTextureCoord;
      uniform sampler2D uColorTex;
      uniform sampler2D uMaskTex;
      uniform vec2 uBgOffset;
      uniform float uSoftness;
      uniform float uIntensity;
      void main() {
        vec2 uv = vTextureCoord;
        float rawMatte = texture2D(uMaskTex, uv).r;
        // Edge refinement: feather the matte (identical maths to Motion3DMath.refineMatte).
        float lo = uSoftness * 0.35;
        float hi = 1.0 - uSoftness * 0.35;
        float t = clamp((rawMatte - lo) / max(0.0001, hi - lo), 0.0, 1.0);
        float matte = mix(rawMatte, t * t * (3.0 - 2.0 * t), step(0.001, uSoftness));
        // Foreground anchored at uv; background sampled through the camera-drift offset.
        vec2 bgUv = clamp(uv + uBgOffset, vec2(0.0), vec2(1.0));
        vec3 fg = texture2D(uColorTex, uv).rgb;
        vec3 bg = texture2D(uColorTex, bgUv).rgb;
        vec3 parallax = mix(bg, fg, matte);
        gl_FragColor = vec4(clamp(mix(fg, parallax, uIntensity), 0.0, 1.0), 1.0);
      }
    """.trimIndent()
    program = GlShaderUtil.createProgram(vert, frag)
    if (program == 0) {
      android.util.Log.w(tag, "ParallaxDepthStage program compile failed; stage disabled")
      disabled = true
      return false
    }
    val uniforms = ProgramUniformCache.forProgram(program)
    uniformCache = uniforms
    uMVPMatrix = uniforms.location("uMVPMatrix")
    uTexMatrix = uniforms.location("uTexMatrix")
    uColorTex = uniforms.location("uColorTex")
    uMaskTex = uniforms.location("uMaskTex")
    uBgOffset = uniforms.location("uBgOffset")
    uSoftness = uniforms.location("uSoftness")
    uIntensity = uniforms.location("uIntensity")
    return true
  }

  /**
   * Applies the parallax composite.
   *
   * @param clip       the host clip (only used for logging)
   * @param timeSec    effect-local time in seconds (drift phase)
   * @param srcTex     the graded color texture to process
   * @param maskTex    the on-device subject mask texture (0 = unavailable → pass-through)
   * @param params     spec-ordered [depthStrength, edgeSoftness, drift] (null/empty → pass-through)
   * @param intensity  the committed effect intensity (0..1 mix toward the parallax result)
   */
  fun apply(
    clip: VideoClip?,
    timeSec: Float,
    srcTex: Int,
    maskTex: Int,
    params: FloatArray?,
    intensity: Float,
    width: Int,
    height: Int
  ): Int {
    if (disabled || program == 0 && !ensureProgram()) return srcTex
    if (srcTex <= 0 || maskTex <= 0 || params == null || params.size < 3) return srcTex
    val fboRef = fbo ?: GlFramebuffer().also { fbo = it }
    try {
      fboRef.setup(width, height)
      fboRef.bind()
      GLES20.glViewport(0, 0, width, height)
      GLES20.glClearColor(0f, 0f, 0f, 1f)
      GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
      GLES20.glDisable(GLES20.GL_BLEND)
      GLES20.glUseProgram(program)

      val identity = FloatArray(16)
      android.opengl.Matrix.setIdentityM(identity, 0)
      uniformCache?.let { u ->
        if (uMVPMatrix >= 0) GLES20.glUniformMatrix4fv(uMVPMatrix, 1, false, identity, 0)
        if (uTexMatrix >= 0) GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, identity, 0)
        val depth = params[0].coerceIn(0f, 1f)
        val softness = params[1].coerceIn(0f, 1f)
        val drift = params[2].coerceIn(0f, 1f)
        val (du, dv) = Motion3DMath.parallaxOffset(timeSec, depth, drift)
        if (uBgOffset >= 0) GLES20.glUniform2f(uBgOffset, du, dv)
        if (uSoftness >= 0) GLES20.glUniform1f(uSoftness, softness)
        if (uIntensity >= 0) GLES20.glUniform1f(uIntensity, intensity.coerceIn(0f, 1f))
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, srcTex)
        if (uColorTex >= 0) GLES20.glUniform1i(uColorTex, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTex)
        if (uMaskTex >= 0) GLES20.glUniform1i(uMaskTex, 1)
      }
      drawQuad(program)
      val err = GLES20.glGetError()
      if (err != GLES20.GL_NO_ERROR) {
        android.util.Log.w(tag, "ParallaxDepthStage GL error 0x${Integer.toHexString(err)}; passing through")
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        return srcTex
      }
      GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
      GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
      GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
      return fboRef.getTextureId()
    } catch (t: Throwable) {
      android.util.Log.w(tag, "ParallaxDepthStage failed; passing through", t)
      disabled = true
      return srcTex
    }
  }

  private fun drawQuad(programId: Int) {
    // Self-contained full-screen quad with the same (x, y, u, v) layout the renderer uses, so
    // the stage has no coupling to GpuCompositionRenderer internals.
    val vertices = floatArrayOf(
      -1.0f, -1.0f, 0.0f, 0.0f,
      1.0f, -1.0f, 1.0f, 0.0f,
      -1.0f, 1.0f, 0.0f, 1.0f,
      1.0f, 1.0f, 1.0f, 1.0f
    )
    val buffer = java.nio.ByteBuffer
      .allocateDirect(vertices.size * 4)
      .order(java.nio.ByteOrder.nativeOrder())
      .asFloatBuffer()
      .apply { put(vertices); position(0) }
    GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
    val stride = 4 * 4
    val aPosition = GLES20.glGetAttribLocation(programId, "aPosition")
    if (aPosition >= 0) {
      buffer.position(0)
      GLES20.glVertexAttribPointer(aPosition, 2, GLES20.GL_FLOAT, false, stride, buffer)
      GLES20.glEnableVertexAttribArray(aPosition)
    }
    val aTexCoord = GLES20.glGetAttribLocation(programId, "aTextureCoord")
    if (aTexCoord >= 0) {
      buffer.position(2)
      GLES20.glVertexAttribPointer(aTexCoord, 2, GLES20.GL_FLOAT, false, stride, buffer)
      GLES20.glEnableVertexAttribArray(aTexCoord)
    }
    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    if (aPosition >= 0) GLES20.glDisableVertexAttribArray(aPosition)
    if (aTexCoord >= 0) GLES20.glDisableVertexAttribArray(aTexCoord)
  }

  fun release() {
    if (program != 0) {
      GLES20.glDeleteProgram(program)
      program = 0
    }
    fbo?.release()
    fbo = null
  }

  fun onContextLost() {
    program = 0
    uniformCache = null
    fbo?.release()
    fbo = null
  }
}
