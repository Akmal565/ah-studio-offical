package com.example.engine.preview

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.domain.model.ChromaKeySettings
import com.example.domain.model.Timeline
import com.example.domain.model.VideoClip
import com.example.engine.composition.ChromaKeyResolver
import com.example.engine.composition.gpu.EglCore
import com.example.engine.composition.gpu.OffscreenSurface
import com.example.engine.export.TestMp4Factory
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.nio.IntBuffer
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Exercises the real PreviewCompositor/GLES output surface, not a resolver-only preview contract. */
@RunWith(AndroidJUnit4::class)
class ChromaBackgroundLivePreviewInstrumentedTest {
  private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
  private lateinit var dir: File
  private lateinit var compositor: PreviewCompositor
  private lateinit var output: SurfaceTexture
  private val positionMs = AtomicLong(0L)
  private val presentedFrames = AtomicInteger(0)

  @Before
  fun setUp() {
    dir = File(context.cacheDir, "chroma-live-preview-${System.nanoTime()}").also { it.mkdirs() }
    output = SurfaceTexture(false).apply {
      setOnFrameAvailableListener({ presentedFrames.incrementAndGet() }, Handler(Looper.getMainLooper()))
    }
  }

  @After
  fun tearDown() {
    if (::compositor.isInitialized) {
      runCatching { compositor.detachSurface() }
      runCatching { compositor.release() }
    }
    runCatching { output.release() }
    runCatching { dir.deleteRecursively() }
  }

  private fun greenScreen(): File = TestMp4Factory.write(
    File(dir, "foreground-green-screen.mp4"),
    videoMs = 5_000L,
    audioMs = null,
    picture = TestMp4Factory.Picture.GREEN_SCREEN
  )

  private fun redBackground(): File {
    val file = File(dir, "background-red.png")
    val bitmap = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(225, 24, 24)) }
    FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    bitmap.recycle()
    return file
  }

  private fun beginPreview(foreground: File, background: File) {
    val settings = ChromaKeySettings(
      enabled = true,
      backgroundType = ChromaKeyResolver.BACKGROUND_IMAGE,
      backgroundUri = android.net.Uri.fromFile(background).toString()
    )
    val clip = videoClip("live-keyed-clip", foreground, 0L, 5_000L, settings)
    attachTimeline(Timeline(videoClips = listOf(clip)))
  }

  private fun videoClip(id: String, file: File, startMs: Long, durationMs: Long, key: ChromaKeySettings) = VideoClip(
    id = id,
    uri = android.net.Uri.fromFile(file).toString(),
    name = file.name,
    isVideo = true,
    timelineStartMs = startMs,
    durationMs = durationMs,
    sourceStartMs = 0L,
    sourceEndMs = durationMs,
    sourceTotalDurationMs = durationMs,
    width = TestMp4Factory.W,
    height = TestMp4Factory.H,
    frameRate = TestMp4Factory.FPS.toFloat(),
    hasAudio = false,
    chromaKey = key
  )

  private fun attachTimeline(timeline: Timeline) {
    compositor = PreviewCompositor(
      context = context,
      positionMs = { positionMs.get() },
      isPlaying = { false },
      resolveUri = { it.uri }
    )
    compositor.updateTimeline(timeline)
    compositor.attachSurface(output, 480, 854)
  }

  private fun previewFrameAt(position: Long): Bitmap {
    val before = presentedFrames.get()
    positionMs.set(position)
    compositor.requestRender()
    val deadline = SystemClock.elapsedRealtime() + 12_000L
    while (presentedFrames.get() <= before && SystemClock.elapsedRealtime() < deadline) Thread.sleep(20)
    assertTrue("PreviewCompositor did not present a frame at ${position}ms", presentedFrames.get() > before)
    return captureOutputFrame()
  }

  /** Consume the compositor's real SurfaceTexture output and read it back from GLES. */
  private fun captureOutputFrame(): Bitmap {
    var egl: EglCore? = null
    var pbuffer: OffscreenSurface? = null
    val texture = IntArray(1)
    var program = 0
    try {
      egl = EglCore(null, EglCore.FLAG_TRY_GLES3)
      pbuffer = OffscreenSurface(egl, 480, 854).also { it.makeCurrent() }
      GLES20.glGenTextures(1, texture, 0)
      GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture[0])
      GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
      GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
      GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
      output.attachToGLContext(texture[0])
      program = buildOesProgram()
      output.updateTexImage()
      val texMatrix = FloatArray(16)
      output.getTransformMatrix(texMatrix)
      GLES20.glViewport(0, 0, 480, 854)
      GLES20.glClearColor(0f, 0f, 0f, 1f)
      GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
      drawOes(program, texture[0], texMatrix)
      val rgba = IntArray(480 * 854)
      GLES20.glReadPixels(0, 0, 480, 854, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, IntBuffer.wrap(rgba))
      val bitmap = Bitmap.createBitmap(480, 854, Bitmap.Config.ARGB_8888)
      for (y in 0 until 854) {
        bitmap.setPixels(rgba, (853 - y) * 480, 480, 0, y, 480, 1)
      }
      return bitmap
    } finally {
      runCatching { output.detachFromGLContext() }
      if (program > 0) GLES20.glDeleteProgram(program)
      if (texture[0] > 0) GLES20.glDeleteTextures(1, texture, 0)
      runCatching { pbuffer?.release() }
      runCatching { egl?.release() }
    }
  }

  private fun buildOesProgram(): Int {
    val vertex = """#version 100
attribute vec4 aPos; attribute vec2 aTex; uniform mat4 uTexMat; varying vec2 vTex;
void main(){ gl_Position=aPos; vTex=(uTexMat*vec4(aTex,0.0,1.0)).xy; }
"""
    val fragment = """#extension GL_OES_EGL_image_external : require
precision mediump float; uniform samplerExternalOES uTex; varying vec2 vTex;
void main(){ gl_FragColor=vec4(texture2D(uTex,vTex).rgb,1.0); }
"""
    fun shader(type: Int, source: String): Int {
      val id = GLES20.glCreateShader(type)
      GLES20.glShaderSource(id, source)
      GLES20.glCompileShader(id)
      val status = IntArray(1)
      GLES20.glGetShaderiv(id, GLES20.GL_COMPILE_STATUS, status, 0)
      check(status[0] == GLES20.GL_TRUE) { GLES20.glGetShaderInfoLog(id) }
      return id
    }
    val vs = shader(GLES20.GL_VERTEX_SHADER, vertex)
    val fs = shader(GLES20.GL_FRAGMENT_SHADER, fragment)
    val p = GLES20.glCreateProgram()
    GLES20.glAttachShader(p, vs)
    GLES20.glAttachShader(p, fs)
    GLES20.glLinkProgram(p)
    GLES20.glDeleteShader(vs)
    GLES20.glDeleteShader(fs)
    val status = IntArray(1)
    GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, status, 0)
    check(status[0] == GLES20.GL_TRUE) { GLES20.glGetProgramInfoLog(p) }
    return p
  }

  private fun drawOes(program: Int, textureId: Int, matrix: FloatArray) {
    val positions = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
    val coords = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
    GLES20.glUseProgram(program)
    val pos = GLES20.glGetAttribLocation(program, "aPos")
    val uv = GLES20.glGetAttribLocation(program, "aTex")
    GLES20.glEnableVertexAttribArray(pos)
    GLES20.glEnableVertexAttribArray(uv)
    GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, java.nio.FloatBuffer.wrap(positions))
    GLES20.glVertexAttribPointer(uv, 2, GLES20.GL_FLOAT, false, 0, java.nio.FloatBuffer.wrap(coords))
    GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "uTexMat"), 1, false, matrix, 0)
    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
    GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uTex"), 0)
    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    GLES20.glDisableVertexAttribArray(pos)
    GLES20.glDisableVertexAttribArray(uv)
  }

  private fun meanRgb(bitmap: Bitmap, xStart: Float, xEnd: Float): FloatArray {
    val x0 = (bitmap.width * xStart).toInt()
    val x1 = (bitmap.width * xEnd).toInt()
    val y0 = (bitmap.height * 0.25f).toInt()
    val y1 = (bitmap.height * 0.75f).toInt()
    val sums = FloatArray(3)
    var count = 0
    for (y in y0 until y1 step 3) for (x in x0 until x1 step 3) {
      val c = bitmap.getPixel(x, y)
      sums[0] += Color.red(c) / 255f
      sums[1] += Color.green(c) / 255f
      sums[2] += Color.blue(c) / 255f
      count++
    }
    return FloatArray(3) { sums[it] / count.coerceAtLeast(1) }
  }

  private fun assertRedBackground(bitmap: Bitmap, position: Long) {
    try {
      val bg = meanRgb(bitmap, 0.1f, 0.42f)
      val subject = meanRgb(bitmap, 0.58f, 0.9f)
      assertTrue("live preview background black/missing at ${position}ms: ${bg.contentToString()}",
        bg[0] > 0.4f && bg[1] < 0.4f && bg[2] < 0.4f)
      assertTrue("live preview keyed subject missing at ${position}ms: ${subject.contentToString()}",
        subject.sum() > 0.5f)
    } finally {
      bitmap.recycle()
    }
  }

  @Test
  fun live_preview_same_background_restarts_at_foreground_clip_change() {
    val foreground = greenScreen()
    val movingBackground = TestMp4Factory.write(
      File(dir, "moving-background.mp4"),
      videoMs = 5_000L,
      audioMs = null,
      picture = TestMp4Factory.Picture.COLORFUL
    )
    val settings = ChromaKeySettings(
      enabled = true,
      backgroundType = ChromaKeyResolver.BACKGROUND_VIDEO,
      backgroundUri = android.net.Uri.fromFile(movingBackground).toString()
    )
    val first = videoClip("first-keyed-clip", foreground, 0L, 5_000L, settings)
    val second = videoClip("second-keyed-clip", foreground, 5_000L, 5_000L, settings)
    attachTimeline(Timeline(videoClips = listOf(first, second)))

    val atStart = previewFrameAt(0L).also { assertTrue(meanRgb(it, 0.1f, 0.42f).sum() > 0.25f) }
    val nearFirstClipEnd = previewFrameAt(4_500L).also { assertTrue(meanRgb(it, 0.1f, 0.42f).sum() > 0.25f) }
    val newClipStart = previewFrameAt(5_000L).also { assertTrue(meanRgb(it, 0.1f, 0.42f).sum() > 0.25f) }
    try {
      val startColor = meanRgb(atStart, 0.1f, 0.42f)
      val lateColor = meanRgb(nearFirstClipEnd, 0.1f, 0.42f)
      val restartedColor = meanRgb(newClipStart, 0.1f, 0.42f)
      val movement = (0..2).fold(0f) { sum, i -> sum + kotlin.math.abs(startColor[i] - lateColor[i]) }
      val restartDelta = (0..2).fold(0f) { sum, i -> sum + kotlin.math.abs(startColor[i] - restartedColor[i]) }
      assertTrue("video background did not advance before clip switch (delta=$movement)", movement > 0.04f)
      assertTrue("same background URI did not resynchronize on the new foreground clip (delta=$restartDelta)",
        restartDelta < 0.2f)
    } finally {
      atStart.recycle()
      nearFirstClipEnd.recycle()
      newClipStart.recycle()
    }
  }

  @Test
  fun live_preview_background_survives_playback_pause_resume_and_seeking_after_three_seconds() {
    beginPreview(greenScreen(), redBackground())
    assertRedBackground(previewFrameAt(500L), 500L)
    assertRedBackground(previewFrameAt(3_200L), 3_200L)
    // Pause and resume at the identical timestamp; the compositor must retain/present the same keyed
    // background while the foreground picture and its timeline position are held.
    assertRedBackground(previewFrameAt(3_200L), 3_200L)
    assertRedBackground(previewFrameAt(1_000L), 1_000L) // backwards seek
    assertRedBackground(previewFrameAt(4_700L), 4_700L) // forward seek near clip end
  }
}
