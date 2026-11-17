package com.example.engine.composition.gpu

import android.opengl.GLES20
import android.opengl.GLES30

/**
 * ES 2/3 helpers for compositor stages. Export used to create a GLES2 context while
 * colour / VFX / warp stages called VAO APIs unconditionally, which can throw or
 * corrupt GL state on a strict ES2 driver.
 *
 * The decision reads the CURRENTLY BOUND context (`glGetString(GL_VERSION)`), not a shared
 * static: multiple contexts live at once (preview compositor thread, export thread, the
 * swatch renderer's private pbuffer), and they can run different GL levels side by side. A
 * thread-local probe is the only answer that is right for every one of them - a static flag
 * set by the last-created context made the swatch thread use VAOs on an ES2 context (and the
 * other way round) whenever two contexts overlapped.
 *
 * Fallback is ES2 (no VAOs) when the version cannot be read: skipping VAOs is safe in an ES3
 * context, using them on an ES2 driver is not.
 */
object GlEsCompat {
  private val VERSION_REGEX = Regex("""OpenGL ES[-CM ]*(\d+)""")

  fun isEs3(): Boolean {
    val v = runCatching { GLES20.glGetString(GLES20.GL_VERSION) }.getOrNull() ?: return false
    val major = VERSION_REGEX.find(v)?.groupValues?.get(1)?.toIntOrNull() ?: return false
    return major >= 3
  }

  fun currentVao(): Int {
    if (!isEs3()) return 0
    val prev = IntArray(1)
    GLES30.glGetIntegerv(GLES30.GL_VERTEX_ARRAY_BINDING, prev, 0)
    GLES20.glGetError()
    return prev[0]
  }

  fun bindVao(vao: Int) {
    if (!isEs3()) return
    GLES30.glBindVertexArray(vao)
  }

  fun genVao(): Int {
    if (!isEs3()) return 0
    val v = IntArray(1)
    GLES30.glGenVertexArrays(1, v, 0)
    return v[0]
  }

  fun deleteVao(vao: Int) {
    if (vao == 0 || !isEs3()) return
    runCatching { GLES30.glDeleteVertexArrays(1, intArrayOf(vao), 0) }
  }
}
