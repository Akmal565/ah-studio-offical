package com.example.domain.model

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.ui.graphics.vector.ImageVector
import com.example.ui.EditorToolbarTab
import com.example.ui.components.navigation.NavItemColorTheme
import com.example.ui.components.navigation.NavItemThemes

data class EditorToolItem(
  val id: String,
  val name: String,
  val actionKey: String,
  val category: String,
  val order: Int,
  val isActive: Boolean = true
) {
  val mappedTab: EditorToolbarTab?
    get() = when (actionKey.uppercase()) {
      "TOOL_FILTERS", "TOOL_LUT_PRESETS" -> EditorToolbarTab.FILTERS
      "TOOL_EFFECTS" -> EditorToolbarTab.EFFECTS
      "TOOL_VIDEO_EFFECTS" -> EditorToolbarTab.EFFECTS_VIDEO
      "TOOL_BODY_EFFECTS" -> EditorToolbarTab.EFFECTS_BODY
      "TOOL_PHOTO_EFFECTS" -> EditorToolbarTab.EFFECTS_PHOTO
      "TOOL_AI_FX" -> EditorToolbarTab.EFFECTS_AI
      "TOOL_ANIMATIONS", "TOOL_MOTION_PRESETS" -> EditorToolbarTab.ANIMATIONS
      "TOOL_ADVANCED_ANIMATION", "TOOL_ADVANCED_ANIMATIONS" -> EditorToolbarTab.ADVANCED_ANIMATION
      // Keyframes: the same panel body, opened directly from the main bottom toolbar.
      "TOOL_KEYFRAMES" -> EditorToolbarTab.KEYFRAMES
      "TOOL_COLOR_GRADE" -> EditorToolbarTab.COLOR_GRADE
      "TOOL_AR_EFFECTS" -> EditorToolbarTab.AR_EFFECTS
      "TOOL_MOTION_TRACKING" -> EditorToolbarTab.MOTION_TRACKING
      "TOOL_TRANSITIONS" -> EditorToolbarTab.TRANSITIONS
      "TOOL_TEXT" -> EditorToolbarTab.TEXT
      "TOOL_AUDIO_MUSIC", "TOOL_SFX", "TOOL_VOICE_TTS" -> EditorToolbarTab.AUDIO
      "TOOL_STICKERS", "TOOL_EMOJIS" -> EditorToolbarTab.STICKERS
      "TOOL_OVERLAYS" -> EditorToolbarTab.OVERLAY
      "TOOL_MASKS", "TOOL_BLEND_PRESETS" -> EditorToolbarTab.MASK
      "TOOL_FRAMES" -> EditorToolbarTab.CANVAS
      "TOOL_CANVAS" -> EditorToolbarTab.CANVAS
      "TOOL_BACKGROUNDS", "TOOL_BACKGROUND" -> EditorToolbarTab.BACKGROUND
      "TOOL_CHROMA_PRESETS", "TOOL_CHROMA" -> EditorToolbarTab.CHROMA
      "TOOL_SHAPES" -> EditorToolbarTab.ELEMENTS
      "TOOL_AI_TOOLS" -> EditorToolbarTab.AI
      "TOOL_AI_EFFECTS" -> EditorToolbarTab.AI_MATTING
      "TOOL_FACE_EFFECTS", "TOOL_BEAUTY_RETOUCH", "TOOL_RETOUCH" -> EditorToolbarTab.AR_EFFECTS
      "TOOL_MASTER_RETOUCH" -> EditorToolbarTab.RETOUCH
      // The reverse tool's panel is opened by its dedicated nav button; the action-key mapping
      // keeps the tab reachable through the tool registry too (remote/plugin tool lists and
      // EditorToolsReachabilityTest's "every tab reachable from an action key" contract).
      "TOOL_REVERSE" -> EditorToolbarTab.REVERSE
      "TOOL_COLOR_PRESETS", "TOOL_ADJUST" -> EditorToolbarTab.ADJUST
      "TOOL_VIDEO_QUALITY" -> EditorToolbarTab.VIDEO_QUALITY
      "TOOL_SPEED" -> EditorToolbarTab.SPEED
      "TOOL_CROP" -> EditorToolbarTab.CROP
      "TOOL_TRIM" -> EditorToolbarTab.TRIM
      "TOOL_EDIT" -> EditorToolbarTab.EDIT
      "TOOL_VOLUME" -> EditorToolbarTab.VOLUME
      // Audio Effects tool: its own panel; never shares the Audio or Volume tab.
      "TOOL_AUDIO_EFFECTS" -> EditorToolbarTab.AUDIO_EFFECTS
      // Flip Tools: its own panel; never shares the Edit (Transform) panel.
      "TOOL_FLIP" -> EditorToolbarTab.FLIP
      "TOOL_MEDIA" -> EditorToolbarTab.MEDIA
      "TOOL_SMART", "TOOL_SMART_TOOLS" -> EditorToolbarTab.SMART
      "TOOL_TRENDING_PACKS", "TOOL_EFFECT_PACKS", "TOOL_ASSET_PACKS", "TOOL_VIDEO_TEMPLATES" -> EditorToolbarTab.ASSET_STORE
      else -> when (category.lowercase()) {
        "filters", "color" -> EditorToolbarTab.FILTERS
        "animation" -> EditorToolbarTab.ANIMATIONS
        "transitions" -> EditorToolbarTab.TRANSITIONS
        "text" -> EditorToolbarTab.TEXT
        "audio" -> EditorToolbarTab.AUDIO
        "stickers" -> EditorToolbarTab.STICKERS
        "layers" -> EditorToolbarTab.OVERLAY
        "canvas" -> EditorToolbarTab.CANVAS
        "cutout" -> EditorToolbarTab.CHROMA
        "graphics" -> EditorToolbarTab.ELEMENTS
        "ai" -> EditorToolbarTab.AI
        "adjust" -> EditorToolbarTab.ADJUST
        "packs", "templates" -> EditorToolbarTab.ASSET_STORE
        else -> null
      }
    }

  val icon: ImageVector
    get() = when (actionKey.uppercase()) {
      // Audio Effects: the professional equalizer glyph (material Icons.Default.GraphicEq).
      "TOOL_AUDIO_EFFECTS" -> Icons.Default.GraphicEq
      // Flip Tools: the horizontal/vertical mirror glyph (same family as the panel's controls).
      "TOOL_FLIP" -> Icons.Default.Flip
      "TOOL_FILTERS" -> Icons.Default.ColorLens
      "TOOL_EFFECTS" -> Icons.Default.MovieFilter
      "TOOL_ANIMATIONS" -> Icons.Default.Animation
      "TOOL_ADVANCED_ANIMATION", "TOOL_ADVANCED_ANIMATIONS" -> Icons.Default.AutoFixHigh
      "TOOL_KEYFRAMES" -> Icons.Default.Diamond
      "TOOL_COLOR_GRADE" -> Icons.Default.Palette
      "TOOL_AR_EFFECTS" -> Icons.Default.Face
      "TOOL_FACE_EFFECTS" -> Icons.Default.FaceRetouchingNatural
      "TOOL_MASTER_RETOUCH" -> Icons.Default.Spa
      "TOOL_AI_EFFECTS" -> Icons.Default.PersonRemove
      "TOOL_MOTION_TRACKING" -> Icons.Default.TrackChanges
      "TOOL_TRANSITIONS" -> Icons.Default.Transform
      "TOOL_TEXT" -> Icons.Default.Edit
      "TOOL_AUDIO_MUSIC" -> Icons.Default.MusicNote
      "TOOL_SFX" -> Icons.Default.GraphicEq
      "TOOL_VOICE_TTS" -> Icons.Default.Mic
      "TOOL_VIDEO_TEMPLATES" -> Icons.Default.DashboardCustomize
      "TOOL_STICKERS" -> Icons.Default.EmojiEmotions
      "TOOL_EMOJIS" -> Icons.Default.Mood
      "TOOL_OVERLAYS" -> Icons.Default.Layers
      "TOOL_MASKS" -> Icons.Default.LayersClear
      "TOOL_FRAMES" -> Icons.Default.CropSquare
      "TOOL_BACKGROUNDS" -> Icons.Default.Texture
      "TOOL_LUT_PRESETS" -> Icons.Default.Palette
      "TOOL_CHROMA_PRESETS", "TOOL_CHROMA" -> Icons.Default.FilterFrames
      "TOOL_BLEND_PRESETS" -> Icons.Default.Blender
      "TOOL_SHAPES" -> Icons.Default.Category
      "TOOL_AI_TOOLS" -> Icons.Default.AutoAwesome
      "TOOL_BEAUTY_RETOUCH" -> Icons.Default.FaceRetouchingNatural
      "TOOL_MOTION_PRESETS" -> Icons.Default.SlowMotionVideo
      "TOOL_COLOR_PRESETS" -> Icons.Default.Tune
      "TOOL_EXPORT_PRESETS" -> Icons.Default.FileDownload
      "TOOL_TRENDING_PACKS" -> Icons.Default.LocalFireDepartment
      "TOOL_ASSET_PACKS" -> Icons.Default.Download
      "TOOL_EDIT" -> Icons.Default.Edit
      "TOOL_CROP" -> Icons.Default.Crop
      "TOOL_TRIM" -> Icons.Default.ContentCut
      "TOOL_SPEED" -> Icons.Default.Speed
      "TOOL_VOLUME" -> Icons.Default.VolumeUp
      "TOOL_MEDIA" -> Icons.Default.VideoLibrary
      "TOOL_BACKGROUND" -> Icons.Default.Texture
      "TOOL_ADVANCED_ANIMATIONS" -> Icons.Default.AutoFixHigh
      "TOOL_RETOUCH" -> Icons.Default.FaceRetouchingNatural
      "TOOL_VIDEO_QUALITY" -> Icons.Default.HighQuality
      "TOOL_CANVAS" -> Icons.Default.AspectRatio
      "TOOL_SMART", "TOOL_SMART_TOOLS" -> Icons.Default.GraphicEq
      "TOOL_ADJUST" -> Icons.Default.Tune
      else -> when (category.lowercase()) {
        "filters" -> Icons.Default.ColorLens
        "animation" -> Icons.Default.Animation
        "transitions" -> Icons.Default.Transform
        "text" -> Icons.Default.TextFields
        "audio" -> Icons.Default.MusicNote
        "stickers" -> Icons.Default.EmojiEmotions
        "layers" -> Icons.Default.Layers
        "canvas" -> Icons.Default.CropSquare
        "cutout" -> Icons.Default.FilterFrames
        "graphics" -> Icons.Default.Category
        "ai" -> Icons.Default.AutoAwesome
        "adjust", "color" -> Icons.Default.Tune
        "packs", "templates" -> Icons.Default.Download
        else -> Icons.Default.Build
      }
    }

  val theme: NavItemColorTheme
    get() = when (category.lowercase()) {
      "filters", "color" -> NavItemThemes.Filters
      "animation" -> NavItemThemes.Animations
      "transitions" -> NavItemThemes.Transitions
      "text" -> if (actionKey.contains("TEMPLATE", ignoreCase = true)) NavItemThemes.TextTemplate else NavItemThemes.AddText
      "audio" -> NavItemThemes.Audio
      "stickers" -> NavItemThemes.Stickers
      "layers" -> NavItemThemes.Overlay
      "ai" -> NavItemThemes.AI
      "graphics" -> NavItemThemes.Elements
      // Flip Tools joins the Edit (transform) visual family; a NEW category key, so no existing
      // tool's theme is touched.
      "transform" -> NavItemThemes.Edit
      else -> NavItemThemes.DefaultSlate
    }
}

/** Where tapping a toolbar tool leads. Resolved once so the toolbar, "More" dialog and tests agree. */
sealed interface EditorToolRoute {
  data object Split : EditorToolRoute
  data object Export : EditorToolRoute
  data object TextMenu : EditorToolRoute
  data object EditMenu : EditorToolRoute
  /** Swaps the selected clip's source media through the system photo/video picker. */
  data object ReplaceMedia : EditorToolRoute
  data class Panel(val tab: EditorToolbarTab) : EditorToolRoute
  data object None : EditorToolRoute
}

/**
 * Tools that must not appear in the navigation bar / "More" list. AI Suite is reached from Edit Tools,
 * asset packs from the Asset Store tool and emojis from Stickers. TOOL_CAPTIONS is pinned hidden
 * because the Gemini subtitle panel it used to open was removed from the app entirely.
 *
 * Most of the legacy Effects family is still pinned hidden (Light Effects, Particle Effects,
 * Film / VHS, 3D Effects, Blur Presets, Glitch Presets and the remote "AI Effects" row): their
 * dedicated panels remain removed from the editor, so those rows would only linger as dead buttons.
 * TOOL_EFFECTS and TOOL_BODY_EFFECTS are NO longer in this block — they were rebuilt as the real
 * Master Effects feature (Effects navigation + the four category panels) and resolve to live tabs.
 * The block is applied on both the action key and the normalized name so a remote (Firestore) row
 * can never resurface dead panels, while the kept "Remove BG" tool — which shares TOOL_AI_EFFECTS
 * with the old "AI Effects" row — stays visible because its name does not match.
 */
private val removedEffectToolActionKeys: Set<String> = setOf(
  "TOOL_LIGHT_EFFECTS",
  "TOOL_PARTICLE_EFFECTS",
  "TOOL_FILM_VHS",
  "TOOL_3D_EFFECTS",
  "TOOL_BLUR_PRESETS",
  "TOOL_GLITCH_PRESETS"
)

private val removedEffectToolNames: Set<String> = setOf(
  "lighteffects",
  "particleeffects",
  "filmvhs",
  "filmvhsassets",
  "3deffects",
  "blurpresets",
  "glitchpresets",
  "aieffects"
)

/**
 * Legacy keyframe tool keys (pre-relocation). These pins stop a remote (Firestore) "Keyframes"
 * row carrying the old keys from resurfacing a dead panel. The live Keyframes tool uses
 * TOOL_KEYFRAMES and is exempt (see [isHiddenFromNavigation]).
 */
private val removedKeyframeToolActionKeys: Set<String> = setOf(
  "TOOL_KEYFRAME",
  "TOOL_KEYFRAME_PRESETS"
)

private val removedKeyframeToolNames: Set<String> = setOf(
  "keyframes",
  "keyframepresets"
)

private fun normalizedToolName(name: String): String =
  name.trim().lowercase().filter { it.isLetterOrDigit() }

val EditorToolItem.isHiddenFromNavigation: Boolean
  get() = if (isMainKeyframesTool) false else isLegacyHiddenFromNavigation

/** The bottom-toolbar Keyframes tool (relocated from Advanced Animation). Never hidden by the pins. */
private val EditorToolItem.isMainKeyframesTool: Boolean
  get() = id == "tool_keyframes" && actionKey.trim().uppercase() == "TOOL_KEYFRAMES"

private val EditorToolItem.isLegacyHiddenFromNavigation: Boolean
  get() = id == "tool_asset_packs" || id == "tool_ai_tools" || id == "tool_emojis" || id == "tool_captions" ||
    id == "tool_keyframe" ||
    actionKey.trim().uppercase().let {
      it == "TOOL_ASSET_PACKS" || it == "TOOL_AI_TOOLS" || it == "TOOL_EMOJIS" || it == "TOOL_CAPTIONS" ||
        it in removedEffectToolActionKeys || it in removedKeyframeToolActionKeys
    } ||
    normalizedToolName(name) in removedEffectToolNames ||
    normalizedToolName(name) in removedKeyframeToolNames ||
    name.contains("Asset Pack", ignoreCase = true) ||
    name.contains("Assets Pack", ignoreCase = true) ||
    name.trim().equals("AI Tools", ignoreCase = true) ||
    name.trim().equals("Emojis", ignoreCase = true)

/**
 * The action key is authoritative. Names and ids are only a fallback for remote tools that carry no
 * usable action key, so a tool such as "Text Filters" is never hijacked by the Text menu.
 */
fun EditorToolItem.resolveRoute(): EditorToolRoute {
  val action = actionKey.trim().uppercase()
  return when {
    action.contains("SPLIT") -> EditorToolRoute.Split
    action == "TOOL_REPLACE_MEDIA" -> EditorToolRoute.ReplaceMedia
    action == "TOOL_EXPORT_PRESETS" -> EditorToolRoute.Export
    action == "TOOL_TEXT" -> EditorToolRoute.TextMenu
    action == "TOOL_EDIT" -> EditorToolRoute.EditMenu
    action == "TOOL_OVERLAYS" -> EditorToolRoute.Panel(EditorToolbarTab.OVERLAY)
    action.isNotBlank() && hasKeyedPanel(action) -> EditorToolRoute.Panel(mappedTab!!)
    id.equals("tool_overlays", true) || name.trim().equals("Overlay", true) || name.trim().equals("Overlays", true) ->
      EditorToolRoute.Panel(EditorToolbarTab.OVERLAY)
    id.equals("tool_text", true) || name.trim().equals("Text", true) -> EditorToolRoute.TextMenu
    else -> mappedTab?.let { EditorToolRoute.Panel(it) } ?: EditorToolRoute.None
  }
}

private fun EditorToolItem.hasKeyedPanel(upperAction: String): Boolean =
  mappedTab != null && copy(category = "").mappedTab != null && upperAction.startsWith("TOOL_")

/**
 * Active, visible tools in display order with duplicates removed (same target panel, same action key
 * or same label). Shared by the bottom toolbar and the "More" dialog.
 */
fun List<EditorToolItem>.navigationTools(): List<EditorToolItem> {
  val seenTabs = mutableSetOf<EditorToolbarTab>()
  val seenActions = mutableSetOf<String>()
  val seenNames = mutableSetOf<String>()
  return filter { it.isActive && !it.isHiddenFromNavigation }
    .sortedBy { it.order }
    .filter { tool ->
      val nameNorm = tool.name.lowercase().trim()
      val action = tool.actionKey.uppercase().trim()
      val tab = tool.mappedTab
      when {
        nameNorm in seenNames -> false
        tab != null -> seenTabs.add(tab)
        action.isNotBlank() -> seenActions.add(action)
        else -> true
      }.also { keep -> if (keep) seenNames.add(nameNorm) }
    }
}
