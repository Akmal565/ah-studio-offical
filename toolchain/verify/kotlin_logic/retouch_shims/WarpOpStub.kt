// LOCAL VERIFICATION ONLY - not part of the app. See RetouchHarnessStubs.kt.
//
// Shape of the shipping `com.ahstudio.face.deformation.WarpOp`, which the retouch render-plan
// data class carries. The real declaration lives next to the landmark engine, whose file this
// harness does not compile.
package com.ahstudio.face.deformation

import com.ahstudio.face.core.Vec2

enum class WarpType { MAGNIFY_EYE, SLIM_LATERAL, PUSH, SWIRL }

data class WarpOp(
  val type: WarpType,
  val center: Vec2,
  val radius: Float,
  val strength: Float,
  val dir: Vec2 = Vec2.ZERO,
)
