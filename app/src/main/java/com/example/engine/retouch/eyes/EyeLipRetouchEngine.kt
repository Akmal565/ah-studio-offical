package com.example.engine.retouch.eyes

import com.ahstudio.face.core.Vec2
import com.ahstudio.face.deformation.WarpOp
import com.ahstudio.face.deformation.WarpType
import com.example.engine.retouch.face.FaceSculptEngine
import com.example.engine.retouch.mesh.RetouchFaceMesh
import com.example.engine.retouch.video.BeautyPlan
import kotlin.math.abs

/**
 * Eyes & Lips retouch engine: color/shading work inside the REAL mesh eye/lip/teeth regions
 * (executed by the beauty shader) plus the geometric tools (eye size/shape, lip plump/shape)
 * translated into warp ops appended to the sculpt op list.
 */
object EyeLipRetouchEngine {

  fun build(
    mesh: RetouchFaceMesh,
    eyeParams: Map<String, Float>,
    lipParams: Map<String, Float>,
    lipColor: Long?,
  ): Pair<BeautyPlan?, List<WarpOp>> {
    val eyesActive = eyeParams.values.any { it != 0f }
    // Fix (retouch audit A7, LOW): the dead "color" key never existed in state — the catalog's
    // lip colour tool id is "lip_color" (stored in fs.lips and fs.colors under that id), so the
    // colour-only-lips branch could never trigger. Match the real key so a user who only picks a
    // lip colour (intensity stays 0) still gets a lip render.
    val lipsActive = lipParams.values.any { it != 0f } || lipColor != null
    if (!eyesActive && !lipsActive) return null to emptyList()

    fun e(id: String): Float = eyeParams[id] ?: 0f
    fun l(id: String): Float = lipParams[id] ?: 0f

    val naturalEye = e("natural_eye")
    val plan = BeautyPlan(
      // Natural Eye is a restrained multi-channel recipe, not a generic overlay: all of these
      // values are processed by the real eye/sclera/iris masks in BEAUTY_FS.
      eyeBrighten = (e("brighten") + naturalEye * 0.18f).coerceAtMost(1f),
      eyeSharpen = (e("sharpen") + naturalEye * 0.08f).coerceAtMost(1f),
      irisEnhance = (e("iris") + naturalEye * 0.10f).coerceAtMost(1f),
      irisDetail = e("iris_detail"),
      eyeWhiteCorrect = (e("white_correction") + naturalEye * 0.10f).coerceAtMost(1f),
      eyeBag = e("bag_removal"),
      eyelid = e("eyelid"),
      eyeSymmetry = e("eye_symmetry"),
      eyeGlow = e("glow"),
      eyelash = e("eyelash"),
      teethWhiten = e("whitening"),
      teethBrighten = e("brightening"),
      teethDetail = e("teeth_detail"),
      teethNatural = e("natural_tone"),
      lipColorR = 0f, lipColorG = 0f, lipColorB = 0f,
      lipColorAmount = if (lipColor != null) l("lip_color") else 0f,
      lipSmooth = l("lip_smooth"),
      lipDefinition = l("definition"),
      lipGloss = l("gloss"),
      lipBrightness = l("lip_brightness"),
      lipSymmetry = l("lip_symmetry"),
    ).let { p ->
      if (lipColor != null) {
        val r = ((lipColor shr 16) and 0xFF) / 255f
        val g = ((lipColor shr 8) and 0xFF) / 255f
        val b = (lipColor and 0xFF) / 255f
        p.copy(lipColorR = r, lipColorG = g, lipColorB = b)
      } else p
    }

    val ops = ArrayList<WarpOp>()
    val iod = FaceSculptEngine.interOcular(mesh) ?: (mesh.width() * 0.38f)
    val eyes = mesh.irisDiscs()

    // Eye size (signed): radial magnify/shrink at the detected eye centers.
    val size = e("size")
    if (abs(size) > 0.001f && eyes.isNotEmpty()) {
      eyes.forEach { (c, _) ->
        ops += WarpOp(WarpType.MAGNIFY_EYE, c, iod * 0.85f, size * 0.30f)
      }
    }
    // Eye shape (signed): corner lift (+) / droop (-) at the outer corners.
    val shape = e("eye_shape")
    if (abs(shape) > 0.001f && eyes.size >= 2) {
      val b = mesh.bounds
      eyes.forEach { (c, _) ->
        val outerIsLeft = c.x < (b[0] + b[2]) * 0.5f
        ops += WarpOp(WarpType.PUSH, Vec2(c.x + if (outerIsLeft) -iod * 0.28f else iod * 0.28f, c.y),
          iod * 0.35f, abs(shape) * 0.025f, Vec2(0f, if (shape > 0) -1f else 1f))
      }
    }
    // Lip plump: outward radial pushes at the lip polygon extremes.
    val plump = l("plump")
    if (plump > 0.001f) {
      val lb = mesh.regionBounds(RetouchFaceMesh.REGION_MOUTH) ?: mesh.bounds
      val cx = (lb[0] + lb[2]) * 0.5f
      val w = lb[2] - lb[0]
      ops += WarpOp(WarpType.PUSH, Vec2(lb[0], (lb[1] + lb[3]) * 0.5f), iod * 0.4f, plump * 0.03f, Vec2(-1f, 0f))
      ops += WarpOp(WarpType.PUSH, Vec2(lb[2], (lb[1] + lb[3]) * 0.5f), iod * 0.4f, plump * 0.03f, Vec2(1f, 0f))
      ops += WarpOp(WarpType.PUSH, Vec2(cx, lb[3]), iod * 0.35f, plump * 0.025f, Vec2(0f, 1f))
      ops += WarpOp(WarpType.PUSH, Vec2(cx, lb[1]), iod * 0.35f, plump * 0.02f, Vec2(0f, -1f))
    }
    // Lip shape (signed): cupid's bow lift / corner rounding.
    val lipShape = l("lip_shape")
    if (abs(lipShape) > 0.001f) {
      val lb = mesh.regionBounds(RetouchFaceMesh.REGION_MOUTH) ?: mesh.bounds
      val cy = (lb[1] + lb[3]) * 0.5f
      val dir = if (lipShape > 0) -1f else 1f
      ops += WarpOp(WarpType.PUSH, Vec2((lb[0] + lb[2]) * 0.5f, lb[1]), iod * 0.4f, abs(lipShape) * 0.022f, Vec2(0f, dir))
      ops += WarpOp(WarpType.PUSH, Vec2((lb[0] + lb[2]) * 0.5f, lb[3]), iod * 0.4f, abs(lipShape) * 0.022f, Vec2(0f, -dir))
    }

    return plan to FaceSculptEngine.prioritize(ops, 8)
  }
}
