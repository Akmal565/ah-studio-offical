package com.example.engine.gpu3d

import android.opengl.Matrix
import com.example.engine.KeyframeInterpolator

/**
 * Real 3D perspective support for the existing GPU composition pipeline.
 *
 * The layer vertex shader evaluates `gl_Position = uMVPMatrix * aPosition` and the GL rasterizer
 * performs the perspective divide by w automatically, so a genuine perspective camera costs
 * nothing more than premultiplying a projection onto the layer's model matrix:
 *
 *     p' = P * T(0,0,depth) * Rx * Ry * (layer model matrix) * p
 *
 * with
 *
 *     P = [ 1  0  0     0  ]
 *         [ 0  1  0     0  ]
 *         [ 0  0  0     0  ]
 *         [ 0  0 -1/d    1  ]
 *
 * For a vertex on the z=0 plane this maps w'=1 and x'/y' UNCHANGED, so layers without a 3D
 * animation render bit-identically to the legacy pipeline. Rotated or displaced vertices get a
 * true foreshortening divide (z toward the viewer => magnified, z away => shrunk) exactly like
 * a camera at distance [d]. This is the same model Android's Camera/graphicsLayer cameraDistance
 * uses, shared by preview and export because both render through GpuCompositionRenderer.
 */
object Perspective3D {

  /**
   * Premultiplies the perspective projection [P] (camera at distance [cameraDist]) onto [m].
   * [m] must be a 16-float column-major matrix; it is modified in place.
   */
  fun apply(m: FloatArray, cameraDist: Float) {
    val d = cameraDist.coerceIn(0.5f, 50f)
    val p = FloatArray(16)
    Matrix.setIdentityM(p, 0)
    // z' = 0: layers composite in painter's order (no depth test), so the clip-space z is
    // dropped entirely - nothing can ever z-clip, even at maximum depth/rotation.
    p[10] = 0f
    // w' = 1 - z/d  (the actual perspective divide)
    p[14] = -1f / d
    val out = FloatArray(16)
    Matrix.multiplyMM(out, 0, p, 0, m, 0)
    System.arraycopy(out, 0, m, 0, 16)
  }

  /**
   * Full 3D transform for a layer whose model matrix already positions/scales/rotates it:
   * rotate about X, rotate about Y, translate in Z, then apply the perspective camera.
   * No-op when the transform carries no 3D component (zero cost for legacy content).
   */
  fun apply3D(
    m: FloatArray,
    rotationXDeg: Float,
    rotationYDeg: Float,
    depthZ: Float,
    cameraDist: Float
  ) {
    val has3D = rotationXDeg != 0f || rotationYDeg != 0f || depthZ != 0f || cameraDist != 0f
    if (!has3D) return
    if (rotationXDeg != 0f) Matrix.rotateM(m, 0, rotationXDeg, 1f, 0f, 0f)
    if (rotationYDeg != 0f) Matrix.rotateM(m, 0, rotationYDeg, 0f, 1f, 0f)
    if (depthZ != 0f) Matrix.translateM(m, 0, 0f, 0f, depthZ)
    apply(m, if (cameraDist != 0f) cameraDist else KeyframeInterpolator.DEFAULT_3D_CAMERA)
  }

  /**
   * 3D transform around an arbitrary pivot (used by text layers, whose texture is a full-viewport
   * bitmap with the text baked in at [pivotXNdc, pivotYNdc]): p' = T(pivot) * R3D * T(-pivot) * p.
   */
  fun apply3DPivoted(
    m: FloatArray,
    rotationXDeg: Float,
    rotationYDeg: Float,
    depthZ: Float,
    cameraDist: Float,
    pivotXNdc: Float,
    pivotYNdc: Float
  ) {
    val has3D = rotationXDeg != 0f || rotationYDeg != 0f || depthZ != 0f || cameraDist != 0f
    if (!has3D) return
    Matrix.translateM(m, 0, pivotXNdc, pivotYNdc, 0f)
    if (rotationXDeg != 0f) Matrix.rotateM(m, 0, rotationXDeg, 1f, 0f, 0f)
    if (rotationYDeg != 0f) Matrix.rotateM(m, 0, rotationYDeg, 0f, 1f, 0f)
    Matrix.translateM(m, 0, -pivotXNdc, -pivotYNdc, 0f)
    if (depthZ != 0f) Matrix.translateM(m, 0, 0f, 0f, depthZ)
    apply(m, if (cameraDist != 0f) cameraDist else KeyframeInterpolator.DEFAULT_3D_CAMERA)
  }
}
