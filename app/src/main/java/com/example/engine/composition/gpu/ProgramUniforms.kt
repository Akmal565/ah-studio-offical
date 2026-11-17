package com.example.engine.composition.gpu

import android.opengl.GLES20

/**
 * Caches `glGetUniformLocation` results per GL program so the render loop does not pay a
 * driver string-hash lookup on every uniform on every frame.  CapCut / Premiere Rush style:
 * locations are resolved once after the program is linked, then reused as plain `Int` fields
 * for the rest of the program's lifetime.
 *
 * Why this matters: the export render loop calls `glGetUniformLocation` ~50–90 times per layer
 * per frame (see `bindCommonUniforms` / `bindMaskUniforms` / `applyEffect` in
 * [GpuCompositionRenderer]). At 30 fps × N layers × 30 s of footage that is hundreds of
 * thousands of driver calls; on PowerVR / Mali drivers each call is 10–50 µs of pure overhead.
 * Caching collapses that to one resolution per program per context.
 *
 * Lifecycle:
 *  - Call [cache] once after `GlShaderUtil.createProgram(...)` returns a non-zero program.
 *  - Call [clear] on context loss (`onContextLost`) — the next render will rebuild the cache.
 *  - [get] returns -1 for uniforms the program does not expose (the same value the GL would
 *    return) so callers can keep using the existing `if (handle >= 0) { ... }` pattern.
 *
 * Thread safety: the render loop is single-threaded on the GL thread, so this is not
 * synchronised. Only the GL thread may touch a [ProgramUniforms] instance.
 */
class ProgramUniforms(val program: Int) {

    // String -> GL uniform location. Stored in a HashMap because the typical program declares
    // 30–50 uniforms; a SortedMap / binary search costs more than the lookup itself at that size.
    private val locations = HashMap<String, Int>(64)

    /** Returns the cached location, looking it up on first access. -1 if the program does not declare it. */
    fun location(name: String): Int {
        val cached = locations[name]
        if (cached != null) return cached
        val loc = if (program == 0) -1 else GLES20.glGetUniformLocation(program, name)
        locations[name] = loc
        return loc
    }

    fun clear() {
        locations.clear()
    }
}

/**
 * Convenience: maintains one [ProgramUniforms] per program ID, so callers can ask by program
 * without tracking instances themselves. The render thread is the only writer.
 */
object ProgramUniformCache {

    private val byProgram = HashMap<Int, ProgramUniforms>(8)

    /** Returns the [ProgramUniforms] for [program], creating one on first request. */
    fun forProgram(program: Int): ProgramUniforms {
        if (program == 0) return EMPTY
        return byProgram.getOrPut(program) { ProgramUniforms(program) }
    }

    /** Drop one program's cache (use after `glDeleteProgram`). */
    fun forget(program: Int) {
        byProgram.remove(program)
    }

    /** Drop everything (use after EGL context loss; every program will be recreated). */
    fun clearAll() {
        byProgram.clear()
    }

    private val EMPTY = ProgramUniforms(0)
}
