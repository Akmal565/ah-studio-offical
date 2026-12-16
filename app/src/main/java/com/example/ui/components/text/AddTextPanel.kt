package com.example.ui.components.text

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FormatAlignCenter
import androidx.compose.material.icons.filled.FormatAlignLeft
import androidx.compose.material.icons.filled.FormatAlignRight
import androidx.compose.material.icons.filled.FormatBold
import androidx.compose.material.icons.filled.FormatItalic
import androidx.compose.material.icons.filled.FormatUnderlined
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.domain.model.TextClip
import com.example.engine.SelectedTrackElement
import com.example.engine.text.TextMotionCatalog
import com.example.engine.text.registry.RegisteredTextTemplate
import com.example.engine.text.registry.TextTemplateCatalog
import com.example.ui.StudioViewModel
import com.example.ui.theme.StudioSliderRow
import com.example.ui.theme.TextToolAccent
import com.example.ui.theme.TextToolAccentSoft
import com.example.ui.theme.TextToolChipIdle
import com.example.ui.theme.TextToolChipIdleBorder
import com.example.ui.theme.TextToolPanelFill
import com.example.util.FontManager
import com.example.util.FontOption
import java.util.UUID

enum class AddTextSubTool(val label: String, val tag: String) {
  TEMPLATES("Templates", "subtool_templates"),
  FONTS("Fonts", "subtool_fonts"),
  STYLES("Style", "subtool_styles"),
  ANIMATOR("Animate", "subtool_animator"),
  EFFECTS("Effects", "subtool_effects")
}

// DP-13: accent/chip/panel colors live in the central studio palette (ui/theme/Color.kt);
// the identical private copies this file used to declare are gone.
private val ColorSwatches = listOf(
  0xFFFFFFFF, 0xFF000000, 0xFFEF4444, 0xFFFACC15, 0xFF10B981,
  0xFF00E5FF, 0xFF3B82F6, 0xFF8B5CF6, 0xFFEC4899, 0xFFF97316
)

@Composable
fun AddTextPanel(
  viewModel: StudioViewModel,
  onClose: () -> Unit,
  modifier: Modifier = Modifier
) {
  val context = LocalContext.current
  val timeline by viewModel.timelineEngine.timeline.collectAsState()
  val selectedElement by viewModel.timelineEngine.selectedElement.collectAsState()
  val currentPosMs by viewModel.timelineEngine.currentPositionMs.collectAsState()

  val selectedClip = remember(selectedElement, timeline.textClips) {
    (selectedElement as? SelectedTrackElement.Text)?.let { sel ->
      timeline.textClips.find { it.id == sel.clipId }
    }
  }

  var draftId by remember { mutableStateOf(selectedClip?.id) }
  var textValue by remember { mutableStateOf(selectedClip?.text.orEmpty()) }
  var activeSubTool by remember { mutableStateOf(AddTextSubTool.TEMPLATES) }

  LaunchedEffect(selectedClip?.id) {
    if (selectedClip != null) {
      draftId = selectedClip.id
      textValue = selectedClip.text
    }
  }

  val currentClip = draftId?.let { id -> timeline.textClips.find { it.id == id } } ?: selectedClip

  fun commit(updated: TextClip) {
    viewModel.timelineEngine.updateTextClip(updated)
  }

  fun ensureClip(initialText: String = textValue): TextClip {
    currentClip?.let { return it }
    val newId = UUID.randomUUID().toString()
    val created = TextClip(
      id = newId,
      text = initialText,
      timelineStartMs = currentPosMs.coerceAtLeast(0L),
      durationMs = 3000L,
      fontSizeSp = 28f,
      textColor = 0xFFFFFFFF,
      strokeWidth = 0f,
      alignment = "Center",
      animationType = "None",
      animationIn = "None",
      animationOut = "None"
    )
    draftId = newId
    viewModel.timelineEngine.addTextClipObject(created)
    return created
  }

  fun discardBlankAndClose() {
    val clip = currentClip
    if (clip != null && clip.text.isBlank()) {
      viewModel.timelineEngine.deleteClips(setOf(clip.id))
    }
    onClose()
  }

  val panelBackground = Brush.verticalGradient(
    colors = listOf(Color(0xFF0A2B27), Color(0xFF0F263B))
  )

  Column(
    modifier = modifier
      .fillMaxWidth()
      .wrapContentHeight()
      .clip(RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
      .background(panelBackground)
      .border(1.dp, Color(0xFF164746), RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
      .padding(horizontal = 14.dp, vertical = 6.dp)
      .testTag("add_text_panel")
  ) {
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .padding(bottom = 4.dp),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically
    ) {
      IconButton(
        onClick = { discardBlankAndClose() },
        modifier = Modifier.size(32.dp).testTag("add_text_close_btn")
      ) {
        Icon(Icons.Default.Close, contentDescription = "Close", tint = Color.White, modifier = Modifier.size(20.dp))
      }
      Text("Text", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold)
      IconButton(
        onClick = {
          if (textValue.isBlank()) {
            discardBlankAndClose()
          } else {
            val clip = ensureClip(textValue)
            commit(clip.copy(text = textValue))
            onClose()
          }
        },
        modifier = Modifier.size(32.dp).testTag("add_text_confirm_btn")
      ) {
        Icon(Icons.Default.Check, contentDescription = "Confirm", tint = TextToolAccent, modifier = Modifier.size(20.dp))
      }
    }

    Surface(
      shape = RoundedCornerShape(10.dp),
      color = Color(0xFF071B20),
      border = androidx.compose.foundation.BorderStroke(1.dp, TextToolAccent),
      modifier = Modifier
        .fillMaxWidth()
        .height(48.dp)
        .padding(vertical = 2.dp)
    ) {
      Box(
        modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 6.dp),
        contentAlignment = Alignment.CenterStart
      ) {
        if (textValue.isEmpty()) {
          Text("Type text…", color = Color(0xFF64748B), fontSize = 14.sp)
        }
        BasicTextField(
          value = textValue,
          onValueChange = { newText ->
            textValue = newText
            val clip = currentClip
            if (clip != null) {
              commit(clip.copy(text = newText))
            } else if (newText.isNotBlank()) {
              ensureClip(newText)
            }
          },
          textStyle = TextStyle(color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
          cursorBrush = SolidColor(TextToolAccent),
          modifier = Modifier.fillMaxWidth().testTag("add_text_input_field")
        )
      }
    }

    Spacer(modifier = Modifier.height(4.dp))

    Row(
      modifier = Modifier
        .fillMaxWidth()
        .horizontalScroll(rememberScrollState())
        .padding(vertical = 2.dp),
      horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
      AddTextSubTool.values().forEach { tool ->
        val isSelected = activeSubTool == tool
        Surface(
          shape = RoundedCornerShape(16.dp),
          color = if (isSelected) TextToolAccent else TextToolChipIdle,
          border = androidx.compose.foundation.BorderStroke(1.dp, if (isSelected) TextToolAccentSoft else TextToolChipIdleBorder),
          modifier = Modifier.clickable { activeSubTool = tool }.testTag(tool.tag)
        ) {
          Text(
            text = tool.label,
            color = if (isSelected) Color(0xFF06221D) else Color.White,
            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
            fontSize = 12.sp,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
          )
        }
      }
    }

    Spacer(modifier = Modifier.height(4.dp))

    Box(modifier = Modifier.fillMaxWidth().heightIn(min = 168.dp, max = 280.dp)) {
      when (activeSubTool) {
        AddTextSubTool.TEMPLATES -> TemplatesSubToolView(
          currentClip = currentClip,
          onApplyTemplate = { tmpl ->
            val clip = currentClip ?: ensureClip()
            val updated = if (tmpl == null) {
              TextTemplateCatalog.resetStyle(clip)
            } else {
              TextTemplateCatalog.applyStyle(clip, tmpl.templateClip, keepText = true)
            }
            commit(updated)
          }
        )
        AddTextSubTool.FONTS -> FontsSubToolView(
          context = context,
          currentClip = currentClip,
          onSelectFont = { font ->
            val clip = currentClip ?: ensureClip()
            commit(
              clip.copy(
                fontFamily = font.id,
                customFontPath = font.filePath
              )
            )
          }
        )
        AddTextSubTool.STYLES -> StylesSubToolView(
          currentClip = currentClip,
          onUpdateClip = { commit(it) }
        )
        AddTextSubTool.ANIMATOR -> AnimateSubToolView(
          currentClip = currentClip,
          onUpdateClip = { commit(it) },
          onEnsureClip = { ensureClip() }
        )
        AddTextSubTool.EFFECTS -> TextEffectsGalleryView(
          currentClip = currentClip,
          onUpdateClip = { commit(it) },
          onEnsureClip = { ensureClip() }
        )
      }
    }
  }
}

// ------------------------------------------------------------------------------------------------
// 1. TEMPLATES SUB-TOOL (4-Column Grid, First option: "None", zero dummy/fake templates)
// ------------------------------------------------------------------------------------------------
@Composable
private fun TemplatesSubToolView(
  currentClip: TextClip?,
  onApplyTemplate: (RegisteredTextTemplate?) -> Unit
) {
  val installedTemplates = rememberInstalledTextTemplates()

  Column(modifier = Modifier.fillMaxSize()) {
    // Local template catalog loads as soon as Add Text opens; templates merge into
    // this same grid (cloud badge on their cards) while built-in ones stay tappable.
    TextTemplateSyncBar()
    TextTemplateGridViewport {
      TextTemplateCardGrid(
        templates = installedTemplates,
        selectedClip = currentClip,
        showNone = true,
        onNone = { onApplyTemplate(null) },
        onApply = { onApplyTemplate(it) },
        modifier = Modifier.fillMaxSize()
      )
    }
  }
}

@Composable
private fun FontsSubToolView(
  context: android.content.Context,
  currentClip: TextClip?,
  onSelectFont: (FontOption) -> Unit
) {
  var selectedCategory by remember { mutableStateOf(FontManager.FONT_CATEGORIES.first()) }
  var refreshTrigger by remember { mutableStateOf(0) }
  val fonts = remember(selectedCategory, refreshTrigger) {
    FontManager.fontsForCategory(context, selectedCategory)
  }

  val fontPickerLauncher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.OpenDocument()
  ) { uri: Uri? ->
    if (uri != null && FontManager.importFont(context, uri) != null) {
      selectedCategory = "Imported"
      refreshTrigger++
    }
  }

  Column(modifier = Modifier.fillMaxSize()) {
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .horizontalScroll(rememberScrollState())
        .padding(bottom = 8.dp),
      horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
      FontManager.FONT_CATEGORIES.forEach { cat ->
        val isSelected = selectedCategory == cat
        Surface(
          shape = RoundedCornerShape(16.dp),
          color = if (isSelected) TextToolAccent else TextToolChipIdle,
          border = androidx.compose.foundation.BorderStroke(1.dp, if (isSelected) TextToolAccentSoft else TextToolChipIdleBorder),
          modifier = Modifier.clickable { selectedCategory = cat }
        ) {
          Text(
            text = cat,
            color = if (isSelected) Color(0xFF06221D) else Color.White,
            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
            fontSize = 12.sp,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
          )
        }
      }
    }

    LazyVerticalGrid(
      columns = GridCells.Fixed(4),
      horizontalArrangement = Arrangement.spacedBy(8.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
      modifier = Modifier.fillMaxSize().testTag("fonts_grid")
    ) {
      item {
        Surface(
          shape = RoundedCornerShape(8.dp),
          color = Color(0xFF123B37),
          border = androidx.compose.foundation.BorderStroke(1.dp, TextToolAccent),
          modifier = Modifier
            .fillMaxWidth()
            .height(68.dp)
            .clickable { fontPickerLauncher.launch(FontManager.FONT_PICKER_MIME_TYPES) }
            .testTag("import_font_card")
        ) {
          Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier.padding(4.dp)
          ) {
            Icon(Icons.Default.Add, contentDescription = "Import font", tint = TextToolAccent, modifier = Modifier.size(18.dp))
            Text("Import", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
          }
        }
      }

      items(fonts, key = { "${it.category}:${it.id}:${it.filePath}" }) { font ->
        val isSelected = if (font.isCustom) {
          currentClip?.customFontPath == font.filePath
        } else {
          currentClip?.fontFamily == font.id && currentClip.customFontPath.isNullOrBlank()
        }
        Surface(
          shape = RoundedCornerShape(8.dp),
          color = if (isSelected) TextToolAccent.copy(alpha = 0.25f) else TextToolPanelFill,
          border = androidx.compose.foundation.BorderStroke(1.dp, if (isSelected) TextToolAccent else Color(0xFF1A4557)),
          modifier = Modifier
            .fillMaxWidth()
            .height(68.dp)
            .clickable { onSelectFont(font) }
        ) {
          Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(4.dp)) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
              Text(
                text = font.nativeSample.ifBlank { "Aa" },
                color = Color.White,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold
              )
              Text(
                text = font.name,
                color = Color(0xFFCBD5E1),
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center
              )
            }
          }
        }
      }
    }
  }
}

@Composable
private fun StylesSubToolView(
  currentClip: TextClip?,
  onUpdateClip: (TextClip) -> Unit
) {
  val clip = currentClip ?: return
  var colorTarget by remember { mutableStateOf("Text") }

  Column(
    modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
    verticalArrangement = Arrangement.spacedBy(10.dp)
  ) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(8.dp),
      verticalAlignment = Alignment.CenterVertically
    ) {
      AlignChip(Icons.Default.FormatAlignLeft, clip.alignment.equals("Left", true)) {
        onUpdateClip(clip.copy(alignment = "Left"))
      }
      AlignChip(Icons.Default.FormatAlignCenter, clip.alignment.equals("Center", true) || clip.alignment.isBlank()) {
        onUpdateClip(clip.copy(alignment = "Center"))
      }
      AlignChip(Icons.Default.FormatAlignRight, clip.alignment.equals("Right", true)) {
        onUpdateClip(clip.copy(alignment = "Right"))
      }
      Spacer(Modifier.weight(1f))
      StyleToggle(Icons.Default.FormatBold, clip.fontWeight >= 700) {
        onUpdateClip(clip.copy(fontWeight = if (clip.fontWeight >= 700) 400 else 700))
      }
      StyleToggle(Icons.Default.FormatItalic, clip.isItalic) {
        onUpdateClip(clip.copy(isItalic = !clip.isItalic))
      }
      StyleToggle(Icons.Default.FormatUnderlined, clip.isUnderline) {
        onUpdateClip(clip.copy(isUnderline = !clip.isUnderline))
      }
      StyleToggle(Icons.Default.TextFields, clip.isAllCaps) {
        onUpdateClip(clip.copy(isAllCaps = !clip.isAllCaps))
      }
    }

    // --- Style toggles for Shadow / Glow / Background (each wires to a real
    // TextClip property — these were previously missing from the Styles panel,
    // so the corresponding renderer code was never reachable from the UI). ---
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
      StyleToggleLabeled("Shadow", clip.hasShadow, Modifier.weight(1f)) {
        onUpdateClip(clip.copy(hasShadow = !clip.hasShadow))
      }
      StyleToggleLabeled("Glow", clip.hasGlow, Modifier.weight(1f)) {
        onUpdateClip(clip.copy(hasGlow = !clip.hasGlow))
      }
      StyleToggleLabeled("Bg", clip.hasBackground, Modifier.weight(1f)) {
        onUpdateClip(clip.copy(hasBackground = !clip.hasBackground))
      }
    }

    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
      listOf(0f to "None", 2f to "Thin", 4f to "Medium", 8f to "Heavy").forEach { (width, label) ->
        val on = clip.strokeWidth == width
        Surface(
          shape = RoundedCornerShape(8.dp),
          color = if (on) TextToolAccent else TextToolChipIdle,
          modifier = Modifier.weight(1f).height(30.dp).clickable { onUpdateClip(clip.copy(strokeWidth = width)) }
        ) {
          Box(contentAlignment = Alignment.Center) {
            Text(label, color = if (on) Color(0xFF06221D) else Color.White, fontSize = 11.sp)
          }
        }
      }
    }

    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically
    ) {
      Text("$colorTarget color", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
      Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
      ) {
        // Expanded color target list so the swatches below can recolour every
        // paintable channel of the text — not just Text + Stroke but also the
        // Shadow, Glow and Background fills that the new toggles above expose.
        listOf("Text", "Stroke", "Shadow", "Glow", "Bg").forEach { target ->
          val on = colorTarget == target
          Surface(
            shape = RoundedCornerShape(12.dp),
            color = if (on) TextToolAccent else TextToolChipIdle,
            modifier = Modifier.clickable { colorTarget = target }
          ) {
            Text(
              target,
              color = if (on) Color(0xFF06221D) else Color.White,
              fontSize = 11.sp,
              modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
            )
          }
        }
      }
    }

    Row(
      modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
      horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
      ColorSwatches.forEach { colorVal ->
        val currentChannelColor = when (colorTarget) {
          "Stroke" -> clip.strokeColor
          "Shadow" -> clip.shadowColor
          "Glow" -> clip.glowColor
          "Bg" -> clip.backgroundColor
          else -> clip.textColor
        }
        val isCurrent = currentChannelColor == colorVal
        Box(
          modifier = Modifier
            .size(32.dp)
            .clip(CircleShape)
            .background(Color(colorVal))
            .border(if (isCurrent) 2.5.dp else 1.dp, if (isCurrent) TextToolAccent else Color(0xFF475569), CircleShape)
            .clickable {
              val updated = when (colorTarget) {
                "Stroke" -> clip.copy(strokeColor = colorVal)
                "Shadow" -> clip.copy(shadowColor = colorVal)
                "Glow" -> clip.copy(glowColor = colorVal)
                "Bg" -> clip.copy(backgroundColor = colorVal)
                else -> clip.copy(textColor = colorVal)
              }
              onUpdateClip(updated)
            }
        )
      }
    }

    // Extended slider range (8f..300f) so users can scale text well beyond the
    // previous 96sp cap; the bounding box now follows the text at every size.
    CompactSlider("Size", clip.fontSizeSp, 8f..300f, "sp", "text_size_slider") {
      onUpdateClip(clip.copy(fontSizeSp = it))
    }
    CompactSlider("Opacity", clip.opacity * 100f, 0f..100f, "%", "color_adjustment_slider") {
      onUpdateClip(clip.copy(opacity = it / 100f))
    }

    Text("Look", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    Row(
      modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
      horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
      TextMotionCatalog.EFFECTS.forEach { effect ->
        val on = clip.effectStyle.equals(effect.key, true) ||
          (TextMotionCatalog.isNone(clip.effectStyle) && effect.key == "None")
        Chip(effect.label, on) { onUpdateClip(clip.copy(effectStyle = effect.key)) }
      }
    }

    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween
    ) {
      Text("3D", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
      Switch(
        checked = clip.is3D,
        onCheckedChange = { on ->
          onUpdateClip(if (on) clip.copy(is3D = true, depth3D = clip.depth3D.takeIf { it > 0f } ?: 12f) else clip.copy(is3D = false))
        }
      )
    }
    if (clip.is3D) {
      CompactSlider("Depth", clip.depth3D, 0f..60f, "px") {
        onUpdateClip(clip.copy(depth3D = it))
      }
    }
  }
}

@Composable
internal fun AnimateSubToolView(
  currentClip: TextClip?,
  onUpdateClip: (TextClip) -> Unit,
  onEnsureClip: () -> TextClip
) {
  // The Animate panel shows ONLY the preset gallery: category chips + live preset cards.
  // The old Duration slider and the per-animator (ADD ANIMATOR) section under the presets
  // are gone - duration now lives behind the small settings gear on the selected preset,
  // as one thin 1..100% line inside the grid.
  //
  // NO verticalScroll here either: the gallery is itself a LazyVerticalGrid and the panel's
  // single vertical scroller; wrapping it in another scrollable container hands the grid
  // infinite max-height constraints and crashes at measure time ("Vertically scrollable
  // component was measured with an infinity maximum height constraints").
  TextAnimateGalleryView(
    currentClip = currentClip,
    onApplyIn = { key ->
      val clip = currentClip ?: onEnsureClip()
      onUpdateClip(
        clip.copy(
          animationType = key,
          animationIn = key,
          keyframes = emptyList(),
          animDurationMs = clip.animDurationMs.coerceAtMost(clip.durationMs.coerceAtLeast(100L))
        )
      )
    },
    onApplyOut = { key ->
      val clip = currentClip ?: onEnsureClip()
      onUpdateClip(
        clip.copy(
          animationOut = key,
          keyframes = emptyList(),
          animDurationMs = clip.animDurationMs.coerceAtMost(clip.durationMs.coerceAtLeast(100L))
        )
      )
    },
    onApplyCombo = { inKey, outKey ->
      val clip = currentClip ?: onEnsureClip()
      onUpdateClip(
        clip.copy(
          animationType = inKey,
          animationIn = inKey,
          animationOut = outKey,
          keyframes = emptyList(),
          animDurationMs = clip.animDurationMs.coerceAtMost(clip.durationMs.coerceAtLeast(100L))
        )
      )
    },
    onDurationPercent = { percent ->
      // 1..100% of the clip duration -> TextClip.animDurationMs (engine minimum 100ms,
      // never longer than the clip so entry and exit windows never conflict).
      val clip = currentClip ?: onEnsureClip()
      val clipDur = clip.durationMs.coerceAtLeast(100L)
      val safePercent = percent.coerceIn(1, 100)
      val targetMs = ((clipDur * safePercent) / 100L).coerceIn(100L, clipDur)
      onUpdateClip(clip.copy(animDurationMs = targetMs))
    }
  )
}

@Composable
private fun Chip(label: String, selected: Boolean, onClick: () -> Unit) {
  Surface(
    shape = RoundedCornerShape(16.dp),
    color = if (selected) TextToolAccent else TextToolChipIdle,
    border = androidx.compose.foundation.BorderStroke(1.dp, if (selected) TextToolAccentSoft else TextToolChipIdleBorder),
    modifier = Modifier.clickable(onClick = onClick)
  ) {
    Text(
      label,
      color = if (selected) Color(0xFF06221D) else Color.White,
      fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
      fontSize = 12.sp,
      modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
    )
  }
}

@Composable
private fun CompactSlider(
  label: String,
  value: Float,
  range: ClosedFloatingPointRange<Float>,
  unit: String,
  tag: String? = null,
  onChange: (Float) -> Unit
) {
  StudioSliderRow(
    label = label,
    value = value,
    range = range,
    valueText = "${value.toInt()}$unit",
    onChange = onChange,
    sliderHeight = 28.dp,
    accent = TextToolAccent,
    inactiveTrack = Color(0xFF1E3A3A),
    tag = tag,
    labelColor = Color(0xFFCBD5E1),
    labelFontSize = 12.sp,
    labelFills = true,
    valueColor = Color.White,
    valueFontSize = 12.sp,
    valueFontWeight = FontWeight.SemiBold,
  )
}

@Composable
private fun AlignChip(icon: ImageVector, selected: Boolean, onClick: () -> Unit) {
  Surface(
    shape = RoundedCornerShape(8.dp),
    color = if (selected) TextToolAccent else TextToolChipIdle,
    modifier = Modifier.size(32.dp).clickable(onClick = onClick)
  ) {
    Box(contentAlignment = Alignment.Center) {
      Icon(icon, contentDescription = null, tint = if (selected) Color(0xFF06221D) else Color.White, modifier = Modifier.size(16.dp))
    }
  }
}

@Composable
private fun StyleToggle(icon: ImageVector, selected: Boolean, onClick: () -> Unit) {
  Surface(
    shape = RoundedCornerShape(8.dp),
    color = if (selected) TextToolAccent else TextToolChipIdle,
    modifier = Modifier.size(32.dp).clickable(onClick = onClick)
  ) {
    Box(contentAlignment = Alignment.Center) {
      Icon(icon, contentDescription = null, tint = if (selected) Color(0xFF06221D) else Color.White, modifier = Modifier.size(16.dp))
    }
  }
}

/**
 * Wide labeled toggle for the Shadow / Glow / Background style switches in the
 * Styles panel. Visually mirrors the stroke-width chips so the whole row reads
 * as one consistent group of binary style controls.
 */
@Composable
private fun StyleToggleLabeled(
  label: String,
  selected: Boolean,
  modifier: Modifier = Modifier,
  onClick: () -> Unit
) {
  Surface(
    shape = RoundedCornerShape(8.dp),
    color = if (selected) TextToolAccent else TextToolChipIdle,
    border = androidx.compose.foundation.BorderStroke(1.dp, if (selected) TextToolAccentSoft else TextToolChipIdleBorder),
    modifier = modifier.height(30.dp).clickable(onClick = onClick)
  ) {
    Box(contentAlignment = Alignment.Center) {
      Text(
        label,
        color = if (selected) Color(0xFF06221D) else Color.White,
        fontSize = 11.sp,
        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
      )
    }
  }
}
