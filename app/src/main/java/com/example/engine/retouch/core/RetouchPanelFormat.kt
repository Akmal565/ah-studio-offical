package com.example.engine.retouch.core

/**
 * Display helpers for the retouch UI (face slot labels, swatch palettes).
 *
 * These used to live inside `RetouchPanel.kt` as private functions and as a `when` over tool
 * ids, which made them unreachable for tests and easy to duplicate: the preview overlay had its
 * OWN copy of the "face_2 -> Face 2" rule, and the colour-swatch palette was a hardcoded block
 * inside the composable (also re-deriving the same tool ids the catalog already knows).
 *
 * Pure Kotlin (no Android imports) for the same reason as the rest of `core`: the rule is
 * executable in JVM tests instead of only on a device.
 */
object RetouchPanelFormat {

  /** "primary"/blank -> "Face 1"; "all" -> "All Faces"; "face_2" -> "Face 2"; any other key -> capitalized. */
  fun faceLabel(faceKey: String): String = when {
    faceKey.isBlank() || faceKey == com.example.engine.retouch.state.RetouchState.FACE_PRIMARY -> "Face 1"
    faceKey == com.example.engine.retouch.state.RetouchState.FACE_ALL -> "All Faces"
    faceKey.startsWith("face_") -> faceKey.removePrefix("face_").let { "Face ${it.replaceFirstChar { c -> c.uppercase() }}" }
    else -> faceKey.replaceFirstChar { it.uppercase() }
  }

  /**
   * Default colour-swatch palette for a colour tool, derived from the CATALOG metadata (label and
   * category) rather than a second id table in the UI. Falls back to a neutral two-swatch palette
   * so a colour tool can never render an empty swatch row.
   */
  fun paletteFor(tool: RetouchToolSpec): List<Long> = when {
    tool.category == RetouchCategory.HAIR -> HAIR_PALETTE
    tool.id == "eyeliner" -> LINER_PALETTE
    tool.id == "eyeshadow" -> SHADOW_PALETTE
    tool.id == "eyebrow_color" -> BROW_PALETTE
    tool.id == "foundation" -> FOUNDATION_PALETTE
    tool.id == "blush" -> BLUSH_PALETTE
    tool.category == RetouchCategory.EYES_LIPS || tool.id in LIP_IDS -> LIP_PALETTE
    else -> DEFAULT_PALETTE
  }

  private val LIP_IDS = setOf("lipstick", "lip_tint", "lip_color")

  private val HAIR_PALETTE = listOf(0xFF3E2A1EL, 0xFF1E1E24L, 0xFF6E4A2EL)
  private val LINER_PALETTE = listOf(0xFF101010L, 0xFF2E2A38L, 0xFF3E2A1EL)
  private val SHADOW_PALETTE = listOf(0xFF6B4A6EL, 0xFF2E2438L, 0xFFB08C5AL, 0xFFD8C8E8L)
  private val BROW_PALETTE = listOf(0xFF2E1E14L, 0xFF4A3426L, 0xFF6E5240L)
  private val FOUNDATION_PALETTE = listOf(0xFFF5D6BEL, 0xFFE8C4A8L, 0xFFD4A88AL, 0xFFB8866AL)
  private val BLUSH_PALETTE = listOf(0xFFF4A0A0L, 0xFFE56B7EL, 0xFFF7B98AL, 0xFFEFB8C8L)
  private val LIP_PALETTE = listOf(0xFFB03050L, 0xFFD45A6EL, 0xFF8C2236L, 0xFFE8909EL, 0xFF6E1B2EL)
  private val DEFAULT_PALETTE = listOf(0xFFB03050L, 0xFFE8C4A8L)
}
