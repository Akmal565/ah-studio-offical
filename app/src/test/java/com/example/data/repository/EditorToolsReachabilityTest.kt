package com.example.data.repository

import com.example.domain.model.EditorToolItem
import com.example.domain.model.EditorToolRoute
import com.example.domain.model.isHiddenFromNavigation
import com.example.domain.model.navigationTools
import com.example.domain.model.resolveRoute
import com.example.ui.EditorToolbarTab
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorToolsReachabilityTest {
  private val repo = EditorToolsRepository()

  @Test
  fun defaultToolsExposeBackgroundFaceAndAdvancedAnimation() {
    val tabs = repo.getDefaultEditorTools().mapNotNull { it.mappedTab }.toSet()
    assertTrue(EditorToolbarTab.BACKGROUND in tabs)
    assertTrue(EditorToolbarTab.AR_EFFECTS in tabs)
    assertTrue(EditorToolbarTab.ADVANCED_ANIMATION in tabs)
    assertTrue(EditorToolbarTab.AI_MATTING in tabs)
  }

  @Test
  fun flipToolIsRegisteredReachableAndLastInTheRequiredSet() {
    val tools = repo.getDefaultEditorTools()
    val flip = tools.first { it.actionKey == "TOOL_FLIP" }
    assertEquals("Flip", flip.name)
    assertEquals(EditorToolbarTab.FLIP, flip.mappedTab)
    assertTrue("Flip tool must be navigable", !flip.isHiddenFromNavigation)
    assertEquals(
      com.example.domain.model.EditorToolRoute.Panel(EditorToolbarTab.FLIP),
      flip.resolveRoute()
    )
    // Flip is appended after the original toolbar. Replace Media was added after Flip, so the
    // maximum order belongs to Replace Media — Flip stays immediately before that last tool.
    val replace = tools.first { it.actionKey == "TOOL_REPLACE_MEDIA" }
    val afterFlip = tools.filter { it.order > flip.order }.map { it.actionKey }
    assertEquals(listOf("TOOL_REPLACE_MEDIA"), afterFlip)
    assertEquals(tools.maxOf { it.order }, replace.order)
  }

  @Test
  fun cropToolRoutesToItsOwnPanelWithoutReplacingTrim() {
    val tools = repo.getDefaultEditorTools()
    val crop = tools.first { it.actionKey == "TOOL_CROP" }
    assertEquals(EditorToolbarTab.CROP, crop.mappedTab)
    assertEquals(com.example.domain.model.EditorToolRoute.Panel(EditorToolbarTab.CROP), crop.resolveRoute())
    assertTrue("Crop and Trim are separate toolbar routes", crop.mappedTab != EditorToolbarTab.TRIM)
    assertEquals(EditorToolbarTab.TRIM, tool("TOOL_TRIM").mappedTab)
    assertEquals(com.example.domain.model.EditorToolRoute.Panel(EditorToolbarTab.TRIM), tool("TOOL_TRIM").resolveRoute())
  }

  @Test
  fun requiredToolsIncludeFlipForLegacyRemoteLists() {
    val remote = listOf(EditorToolItem("tool_text", "Text", "TOOL_TEXT", "text", 1, true))
    val merged = repo.withRequiredTools(remote)
    assertTrue(merged.any { it.actionKey == "TOOL_FLIP" && it.mappedTab == EditorToolbarTab.FLIP })
  }

  @Test
  fun remoteListMissingToolsStillGetsRequiredTools() {
    val remote = listOf(EditorToolItem("tool_text", "Text", "TOOL_TEXT", "text", 1, true))
    val merged = repo.withRequiredTools(remote)
    val tabs = merged.mapNotNull { it.mappedTab }.toSet()
    assertTrue(EditorToolbarTab.BACKGROUND in tabs)
    assertTrue(EditorToolbarTab.AR_EFFECTS in tabs)
    assertTrue(EditorToolbarTab.ADVANCED_ANIMATION in tabs)
    assertTrue(EditorToolbarTab.AI_MATTING in tabs)
    assertTrue(EditorToolbarTab.CROP in tabs)
    assertEquals(remote.first(), merged.first())
  }

  @Test
  fun mergingTwiceDoesNotDuplicate() {
    val once = repo.withRequiredTools(repo.getDefaultEditorTools())
    assertEquals(once, repo.withRequiredTools(once))
  }

  @Test
  fun everyEditorTabWithAPanelHasAToolMapping() {
    val actionKeys = listOf(
      "TOOL_COLOR_GRADE", "TOOL_AR_EFFECTS", "TOOL_ADVANCED_ANIMATION", "TOOL_FACE_EFFECTS",
      "TOOL_BACKGROUND", "TOOL_AI_EFFECTS", "TOOL_OVERLAYS", "TOOL_CHROMA",
      "TOOL_AUDIO_MUSIC", "TOOL_STICKERS", "TOOL_SHAPES", "TOOL_TRANSITIONS", "TOOL_MASKS"
    )
    for (key in actionKeys) {
      assertTrue(key, EditorToolItem("x", "x", key, "general", 0).mappedTab != null)
    }
  }

  @Test
  fun defaultToolbarIncludesOverlayPanel() {
    val overlay = repo.getDefaultEditorTools().first { it.actionKey == "TOOL_OVERLAYS" }
    assertEquals(EditorToolbarTab.OVERLAY, overlay.mappedTab)
  }

  private fun tool(key: String, name: String = key, category: String = "general", order: Int = 0, active: Boolean = true, id: String = "id_$key") =
    EditorToolItem(id, name, key, category, order, active)

  @Test
  fun everyToolbarTabIsReachableFromAnActionKey() {
    val keys = listOf(
      "TOOL_MEDIA", "TOOL_OVERLAYS", "TOOL_EDIT", "TOOL_TRIM", "TOOL_AUDIO_MUSIC", "TOOL_VOLUME", "TOOL_TEXT",
      "TOOL_SHAPES", "TOOL_STICKERS", "TOOL_FILTERS", "TOOL_TRANSITIONS", "TOOL_ADJUST",
      "TOOL_SPEED", "TOOL_COLOR_GRADE", "TOOL_CHROMA", "TOOL_AI_TOOLS", "TOOL_CANVAS",
      "TOOL_BACKGROUND", "TOOL_VIDEO_QUALITY", "TOOL_ANIMATIONS", "TOOL_MASKS",
      "TOOL_AI_EFFECTS", "TOOL_TRENDING_PACKS", "TOOL_MOTION_TRACKING", "TOOL_ADVANCED_ANIMATION",
      "TOOL_AR_EFFECTS", "TOOL_SMART",
      // Master Effects: navigation + the four category panels.
      "TOOL_EFFECTS", "TOOL_VIDEO_EFFECTS", "TOOL_BODY_EFFECTS", "TOOL_PHOTO_EFFECTS", "TOOL_AI_FX",
      // Master Retouch panel.
      "TOOL_MASTER_RETOUCH",
      // Frame-level reverse tool panel (dedicated nav button + registry key).
      "TOOL_REVERSE",
      // Audio Effects tool: its own tab + its own panel.
      "TOOL_AUDIO_EFFECTS",
      // Flip Tools: its own tab + its own panel.
      "TOOL_FLIP", "TOOL_CROP",
      // Keyframes: relocated to the main bottom toolbar (same panel body as Advanced Animation).
      "TOOL_KEYFRAMES"
    )
    val reached = keys.mapNotNull { tool(it).mappedTab }.toSet()
    assertEquals(EditorToolbarTab.values().toSet(), reached)
  }

  @Test
  fun keyframesToolSitsRightAfterFiltersInTheMainToolbar() {
    val nav = repo.getDefaultEditorTools().navigationTools()
    val names = nav.map { it.name }
    val filters = names.indexOf("Filters")
    assertEquals(listOf("Audio", "Text", "Overlay", "Effects", "Transitions", "Filters", "Keyframes", "Adjust"),
      names.subList(names.indexOf("Audio"), filters + 3))
    assertEquals("Keyframes", nav[filters + 1].name)
    val keyframes = nav[filters + 1]
    assertEquals("TOOL_KEYFRAMES", keyframes.actionKey)
    assertEquals(EditorToolbarTab.KEYFRAMES, keyframes.mappedTab)
    assertTrue(!keyframes.isHiddenFromNavigation)
    assertEquals(EditorToolRoute.Panel(EditorToolbarTab.KEYFRAMES), keyframes.resolveRoute())
    // Exactly one Keyframes entry and one panel route.
    assertEquals(1, nav.count { it.mappedTab == EditorToolbarTab.KEYFRAMES })
  }

  @Test
  fun legacyKeyframePinsStillBlockDeadRemoteRows() {
    // A remote (Firestore) row carrying the pre-relocation keys can never resurface a dead panel.
    assertTrue(tool("TOOL_KEYFRAME", "Keyframes").isHiddenFromNavigation)
    assertTrue(tool("TOOL_KEYFRAME_PRESETS", "Keyframes").isHiddenFromNavigation)
    assertTrue(tool("X", "x", id = "tool_keyframe").isHiddenFromNavigation)
    assertTrue(tool("X", "Keyframes").isHiddenFromNavigation)
    // Pro Motion (Advanced Animation) stays reachable.
    assertTrue(!repo.getDefaultEditorTools().first { it.actionKey == "TOOL_ADVANCED_ANIMATION" }.isHiddenFromNavigation)
  }

  @Test
  fun effectsToolIsVisibleAndRoutesToTheEffectsNavigation() {
    val repo = EditorToolsRepository()
    val effects = repo.getDefaultEditorTools().first { it.actionKey == "TOOL_EFFECTS" }
    assertTrue("Effects tool must be navigable", !effects.isHiddenFromNavigation)
    assertEquals(EditorToolbarTab.EFFECTS, effects.mappedTab)
    assertEquals(
      com.example.domain.model.EditorToolRoute.Panel(EditorToolbarTab.EFFECTS),
      effects.resolveRoute()
    )
  }

  @Test
  fun everyPanelToolHasADedicatedIcon() {
    val fallback = tool("TOOL_UNKNOWN_KEY", category = "nothing").icon
    listOf("TOOL_BACKGROUND", "TOOL_VIDEO_QUALITY", "TOOL_SMART", "TOOL_RETOUCH", "TOOL_ADVANCED_ANIMATIONS", "TOOL_CROP")
      .forEach { assertTrue(it, tool(it, category = "nothing").icon != fallback) }
  }

  @Test
  fun routingUsesActionKeyBeforeName() {
    assertEquals(EditorToolRoute.TextMenu, tool("TOOL_TEXT", "Text").resolveRoute())
    assertEquals(EditorToolRoute.Panel(EditorToolbarTab.FILTERS), tool("TOOL_FILTERS", "Text Filters").resolveRoute())
    assertEquals(EditorToolRoute.Panel(EditorToolbarTab.FILTERS), tool("TOOL_FILTERS", "Effects").resolveRoute())
    assertEquals(EditorToolRoute.Panel(EditorToolbarTab.AR_EFFECTS), tool("TOOL_AR_EFFECTS", "AR Effects").resolveRoute())
    assertEquals(EditorToolRoute.EditMenu, tool("TOOL_EDIT").resolveRoute())
    assertEquals(EditorToolRoute.Export, tool("TOOL_EXPORT_PRESETS", "Export").resolveRoute())
    assertEquals(EditorToolRoute.Panel(EditorToolbarTab.ASSET_STORE), tool("TOOL_VIDEO_TEMPLATES").resolveRoute())
    assertEquals(EditorToolRoute.Panel(EditorToolbarTab.SMART), tool("TOOL_SMART").resolveRoute())
  }

  @Test
  fun routingFallsBackToNameIdAndCategoryForRemoteTools() {
    assertEquals(EditorToolRoute.TextMenu, tool("", "Text", id = "tool_text").resolveRoute())
    assertEquals(EditorToolRoute.None, tool("CUSTOM", "Effects").resolveRoute())
    assertEquals(EditorToolRoute.Panel(EditorToolbarTab.OVERLAY), tool("CUSTOM", "Overlay").resolveRoute())
    assertEquals(EditorToolRoute.Panel(EditorToolbarTab.AUDIO), tool("CUSTOM", "Sounds", category = "audio").resolveRoute())
    assertEquals(EditorToolRoute.None, tool("CUSTOM", "Mystery", category = "other").resolveRoute())
  }

  @Test
  fun hiddenToolsAreNotNavigable() {
    assertTrue(tool("TOOL_AI_TOOLS", "AI Suite").isHiddenFromNavigation)
    assertTrue(tool("tool_ai_tools".uppercase(), "x").isHiddenFromNavigation)
    assertTrue(tool("TOOL_EMOJIS").isHiddenFromNavigation)
    assertTrue(tool("X", "Asset Packs").isHiddenFromNavigation)
    assertTrue(!tool("TOOL_TEXT", "Text").isHiddenFromNavigation)
  }

  @Test
  fun navigationToolsDedupesSortsAndDropsInactive() {
    val list = listOf(
      tool("TOOL_FILTERS", "Filters", order = 5),
      tool("TOOL_LUT_PRESETS", "LUTs", order = 6),
      tool("TOOL_TEXT", "Text", order = 1),
      tool("TOOL_STICKERS", "Stickers", order = 3, active = false),
      tool("TOOL_AI_TOOLS", "AI Suite", order = 2),
      tool("TOOL_CUSTOM_FX", "Fx", order = 4),
      tool("", "Custom A", category = "unknown", order = 7),
      tool("", "Custom B", category = "unknown", order = 8)
    )
    assertEquals(listOf("Text", "Fx", "Filters", "Custom A", "Custom B"), list.navigationTools().map { it.name })
  }

  @Test
  fun defaultToolbarHasNoDuplicatePanelsAndExportIsPresent() {
    val nav = repo.getDefaultEditorTools().navigationTools()
    val tabs = nav.mapNotNull { it.mappedTab }
    assertEquals(tabs.size, tabs.toSet().size)
    assertTrue(nav.any { it.resolveRoute() == EditorToolRoute.Export })
  }

  @Test
  fun geminiCaptionsToolPanelIsFullyRemoved() {
    // The Gemini subtitle panel ("Gemini AI Subtitle Studio") was removed end to end:
    // no CAPTIONS toolbar tab, no default tool row and no TOOL_CAPTIONS mapping remains.
    assertTrue(EditorToolbarTab.values().none { it.name == "CAPTIONS" })
    assertTrue(repo.getDefaultEditorTools().none { it.actionKey == "TOOL_CAPTIONS" })
    assertTrue(repo.getDefaultEditorTools().none { it.name.equals("Captions", ignoreCase = true) })
    // Even a remote (Firestore) tool row carrying TOOL_CAPTIONS can never appear again.
    assertTrue(tool("TOOL_CAPTIONS", "Captions").isHiddenFromNavigation)
    assertTrue(tool("X", "x", id = "tool_captions").isHiddenFromNavigation)
  }
}
