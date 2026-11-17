package com.example.engine.retouch

import com.example.engine.retouch.core.RetouchCategory
import com.example.engine.retouch.core.RetouchProcessor
import com.example.engine.retouch.state.RetouchFaceState

/**
 * The nine retouch processors registered with the engine registry. Each declares its dependency
 * edges (which categories must evaluate first) and an honest isActive check over the face state.
 * The actual plan builders live in the category engine objects these adapters wrap.
 */

class CleanupRetouchProcessor : RetouchProcessor {
  override val category = RetouchCategory.CLEANUP
  override val dependencies = emptyList<RetouchCategory>()
  override fun isActive(state: RetouchFaceState) = false // clip-level (RetouchState.cleanup); kept for graph completeness
}

class SkinRetouchProcessor : RetouchProcessor {
  override val category = RetouchCategory.SKIN
  override val dependencies = listOf(RetouchCategory.CLEANUP)
  override fun isActive(state: RetouchFaceState) = state.skin.values.any { it != 0f }
}

class FaceSculptProcessor : RetouchProcessor {
  override val category = RetouchCategory.FACE
  override val dependencies = listOf(RetouchCategory.CLEANUP, RetouchCategory.SKIN)
  override fun isActive(state: RetouchFaceState) = state.face.values.any { it != 0f }
}

class EyeLipRetouchProcessor : RetouchProcessor {
  override val category = RetouchCategory.EYES_LIPS
  override val dependencies = listOf(RetouchCategory.FACE)
  override fun isActive(state: RetouchFaceState) =
    state.eyes.values.any { it != 0f } || state.lips.values.any { it != 0f } || state.colors.isNotEmpty()
}

class MakeupRetouchProcessor : RetouchProcessor {
  override val category = RetouchCategory.MAKEUP
  override val dependencies = listOf(RetouchCategory.EYES_LIPS)
  override fun isActive(state: RetouchFaceState) = !state.makeup.isIdentity()
}

class HairRetouchProcessor : RetouchProcessor {
  override val category = RetouchCategory.HAIR
  override val dependencies = listOf(RetouchCategory.MAKEUP)
  override fun isActive(state: RetouchFaceState) = !state.hair.isIdentity()
}

class BodyRetouchProcessor : RetouchProcessor {
  override val category = RetouchCategory.BODY
  override val dependencies = listOf(RetouchCategory.HAIR)
  override fun isActive(state: RetouchFaceState) = state.body.values.any { it != 0f }
}

class LightingRetouchProcessor : RetouchProcessor {
  override val category = RetouchCategory.RELIGHTING
  override val dependencies = listOf(RetouchCategory.BODY)
  override fun isActive(state: RetouchFaceState) = !state.lighting.isIdentity()
}

/** Advanced has no own pass; its tools modulate the others (master intensity, feather, order). */
class AdvancedRetouchProcessor : RetouchProcessor {
  override val category = RetouchCategory.ADVANCED
  override val dependencies = listOf(RetouchCategory.RELIGHTING)
  override fun isActive(state: RetouchFaceState) = false
}
