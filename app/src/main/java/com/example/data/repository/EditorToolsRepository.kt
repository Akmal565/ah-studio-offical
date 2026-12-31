package com.example.data.repository

import com.example.domain.model.EditorToolItem
import com.example.domain.model.isHiddenFromNavigation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

class EditorToolsRepository {

  /**
   * Tools whose panels exist in the editor but that a legacy remote tool list might not have included.
   * They are always appended so every panel stays reachable from the main toolbar.
   */
  private fun requiredLocalTools(): List<EditorToolItem> = listOf(
    EditorToolItem("tool_background", "Background", "TOOL_BACKGROUND", "canvas", 100, true),
    EditorToolItem("tool_face_effects", "Face & Retouch", "TOOL_FACE_EFFECTS", "ai", 101, true),
    EditorToolItem("tool_advanced_animation", "Pro Motion", "TOOL_ADVANCED_ANIMATION", "animation", 102, true),
    EditorToolItem("tool_remove_bg", "Remove BG", "TOOL_AI_EFFECTS", "ai", 103, true),
    EditorToolItem("tool_master_retouch", "Retouch", "TOOL_MASTER_RETOUCH", "retouch", 104, true),
    // Crop has a dedicated crop-window panel and never shares the source-time Trim tool.
    EditorToolItem("tool_crop", "Crop", "TOOL_CROP", "transform", 105, true),
    // Audio Effects: brand-new tool with its own panel. Appended after the pre-existing tools.
    EditorToolItem("tool_audio_effects", "Audio Effects", "TOOL_AUDIO_EFFECTS", "audio", 106, true),
    // Flip Tools: brand-new dedicated transform panel (flip H/V + rotate left/right/180 + reset).
    EditorToolItem("tool_flip", "Flip", "TOOL_FLIP", "transform", 107, true),
    EditorToolItem("tool_replace_media", "Replace Media", "TOOL_REPLACE_MEDIA", "transform", 108, true)
  )

  /**
   * Appends [requiredLocalTools] that the given list does not already cover (by action key or target
   * tab). Rows hidden from navigation are dropped first and do NOT count as coverage: the remote
   * "AI Effects" row shares TOOL_AI_EFFECTS with the local "Remove BG" tool, so without this the
   * hidden remote row would suppress the only visible path to the AI matting panel.
   */
  internal fun withRequiredTools(items: List<EditorToolItem>): List<EditorToolItem> {
    val visible = items.filter { !it.isHiddenFromNavigation }
    val keys = visible.map { it.actionKey.uppercase().trim() }.toSet()
    val tabs = visible.mapNotNull { it.mappedTab }.toSet()
    val maxOrder = items.maxOfOrNull { it.order } ?: 0
    val extra = requiredLocalTools().filter { req ->
      req.actionKey.uppercase() !in keys && req.mappedTab !in tabs
    }.mapIndexed { i, req -> req.copy(order = maxOrder + 1 + i) }
    return visible + extra
  }

  /**
   * Emits the editor toolbar instantly. The toolbar is fully local — the same clean,
   * distinct set of tools on every launch. (Previously this stream could be overridden
   * by a remote Firestore 'editor_tools' collection; that cloud override is removed.)
   */
  fun getEditorToolsStream(): Flow<List<EditorToolItem>> {
    return flowOf(withRequiredTools(getDefaultEditorTools()))
  }

  /**
   * Primary Fallback providing a clean, distinct set of 1-per-category tools
   * with zero duplicates and instant UI rendering.
   */
  fun getDefaultEditorTools(): List<EditorToolItem> {
    return listOf(
      EditorToolItem("tool_audio", "Audio", "TOOL_AUDIO_MUSIC", "audio", 1, true),
      EditorToolItem("tool_text", "Text", "TOOL_TEXT", "text", 2, true),
      EditorToolItem("tool_overlays", "Overlay", "TOOL_OVERLAYS", "layers", 3, true),
      // Master Effects: category navigation (Video / Body / Photo / AI Effects panels).
      EditorToolItem("tool_effects", "Effects", "TOOL_EFFECTS", "effects", 4, true),
      EditorToolItem("tool_transitions", "Transitions", "TOOL_TRANSITIONS", "transitions", 5, true),
      EditorToolItem("tool_filters", "Filters", "TOOL_FILTERS", "filters", 6, true),
      // Keyframes: the existing Advanced Animation keyframes panel, promoted to the main toolbar.
      EditorToolItem("tool_keyframes", "Keyframes", "TOOL_KEYFRAMES", "animation", 7, true),
      EditorToolItem("tool_adjust", "Adjust", "TOOL_ADJUST", "adjust", 8, true),
      EditorToolItem("tool_stickers", "Stickers", "TOOL_STICKERS", "stickers", 9, true),
      EditorToolItem("tool_animations", "Animations", "TOOL_ANIMATIONS", "animation", 10, true),
      EditorToolItem("tool_motion_tracking", "Tracking", "TOOL_MOTION_TRACKING", "animation", 11, true),
      EditorToolItem("tool_canvas", "Canvas", "TOOL_CANVAS", "canvas", 12, true),
      EditorToolItem("tool_chroma", "Chroma Key", "TOOL_CHROMA", "cutout", 13, true),
      EditorToolItem("tool_masks", "Mask", "TOOL_MASKS", "layers", 14, true),
      EditorToolItem("tool_ai", "AI Suite", "TOOL_AI_TOOLS", "ai", 17, true),
      EditorToolItem("tool_elements", "Elements", "TOOL_SHAPES", "graphics", 18, true),
      // "Asset Store" tool removed: it had no real backend catalog (was an empty shell).
      EditorToolItem("tool_export", "Export", "TOOL_EXPORT_PRESETS", "export", 20, true)
    ).let { withRequiredTools(it) }
  }
}
