package com.example.ui

/**
 * XC-14 (incremental god-class extraction, wave 1): the top-level UI state models that used to
 * live at the top of [StudioViewModel] (6.7k lines) now live in their own file. Pure type
 * declarations, same package `com.example.ui`, so every existing reference (`AppScreen`,
 * `EditorToolbarTab`, `ProjectSaveStatus`, `ProjectSaveState`, `StabilizeAnalysisState`)
 * resolves unchanged - no caller was edited and no behavior changed.
 *
 * What was extracted: these five declarations. What remains in StudioViewModel: all engine
 * wiring, tool state and command logic (the full split is deliberately NOT attempted here).
 */

enum class ProjectSaveStatus {
  SAVED,
  SAVING,
  UNSAVED
}

data class ProjectSaveState(
  val status: ProjectSaveStatus = ProjectSaveStatus.SAVED,
  val lastSavedTimeMs: Long = System.currentTimeMillis()
)

enum class AppScreen {
  HOME,
  PROJECTS,
  EDITOR,
  TEMPLATES,
  CREATOR,
  NOTIFICATIONS,
  ACCOUNT,
  AI_SUITE,
  EXPORTED_LIBRARY,
  SETTINGS
}

enum class EditorToolbarTab {
  MEDIA,
  OVERLAY,
  EDIT,
  CROP,
  TRIM,
  AUDIO,
  VOLUME,
  TEXT,
  ELEMENTS,
  STICKERS,
  FILTERS,
  TRANSITIONS,
  ADJUST,
  SPEED,
  COLOR_GRADE,
  CHROMA,
  AI,
  CANVAS,
  BACKGROUND,
  VIDEO_QUALITY,
  ANIMATIONS,
  MASK,
  AI_MATTING,
  ASSET_STORE,
  MOTION_TRACKING,
  ADVANCED_ANIMATION,
  KEYFRAMES,
  AR_EFFECTS,
  RETOUCH,
  SMART,
  // Master Effects feature: one navigation panel + one panel per category (single-open state machine).
  EFFECTS,
  EFFECTS_VIDEO,
  EFFECTS_BODY,
  EFFECTS_PHOTO,
  EFFECTS_AI,
  /** Real frame-level reverse tool (see ReverseToolPanel / VideoReverseEngine). */
  REVERSE,
  /**
   * Audio Effects tool (Audio Filters / Character Voice). Its own tab, so it can never be reached
   * through, or replace, the existing Audio / Volume panels.
   */
  AUDIO_EFFECTS,
  /**
   * Flip Tools (flip horizontal / vertical, rotate left / right / 180, reset transform). Its own
   * tab and panel; never shares or replaces the Edit (Transform) panel's buttons.
   */
  FLIP
}

data class StabilizeAnalysisState(
  val clipId: String? = null,
  val running: Boolean = false,
  val progress: Float = 0f,
  val message: String = ""
)
