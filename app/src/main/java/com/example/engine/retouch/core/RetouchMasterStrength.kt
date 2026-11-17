package com.example.engine.retouch.core

import com.ahstudio.face.deformation.WarpOp
import com.example.engine.effects.BodyReshapeParams

/** Shared scaling for retouch outputs that are not bound as ordinary shader intensity uniforms. */
object RetouchMasterStrength {
  fun scale(value: Float, master: Float): Float = value * master.coerceIn(0f, 2f)

  /** Warp displacement is encoded in WarpOp.strength, so it must be scaled before mapping. */
  fun scale(ops: List<WarpOp>, master: Float): List<WarpOp> {
    val amount = master.coerceIn(0f, 2f)
    if (amount <= 0.001f) return emptyList()
    return ops.map { it.copy(strength = it.strength * amount) }
  }

  /** Pose-driven body channels share the same global intensity as face retouch. */
  fun scale(params: BodyReshapeParams, master: Float): BodyReshapeParams {
    val amount = master.coerceIn(0f, 2f)
    return params.copy(
      reshape = params.reshape * amount,
      waist = params.waist * amount,
      legs = params.legs * amount,
      shoulders = params.shoulders * amount,
      proportions = params.proportions * amount,
    )
  }
}
