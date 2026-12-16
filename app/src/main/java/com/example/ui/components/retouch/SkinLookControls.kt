package com.example.ui.components.retouch

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.engine.retouch.core.RetouchCatalog
import com.example.engine.retouch.core.RetouchPanelFormat
import com.example.engine.retouch.core.RetouchSliderMapping
import com.example.engine.retouch.core.RetouchToolSpec
import com.example.engine.retouch.skin.SkinLookPanel
import com.example.engine.retouch.skin.SkinLookPresets
import com.example.engine.retouch.state.RetouchState
import com.example.ui.StudioViewModel
import com.example.ui.theme.TextSecondary
import kotlin.math.abs

/**
 * Skin Presets row + the ten adjustments of the selected preset.
 *
 * Lightweight by construction:
 *  - the card row is a [LazyRow] (only the visible cards compose/draw; the old
 *    `Row` + `horizontalScroll` composed all 17 recipe swatches inside the panel's vertical
 *    scroll, on every slider tick);
 *  - every number shown here comes from [SkinLookPanel] (slider position, readout, swatch),
 *    so this file holds NO control math and NO duplicated preset knowledge;
 *  - per-row lambdas are keyed so a slider tick does not rebuild the whole card list.
 *
 * Pure presentation: a card tap calls [onPick] (ViewModel.applySkinPreset), a slider calls
 * [onAdjust] (ViewModel.setSkinAdjustment). Both land on the per-face retouch state, which the
 * shared per-frame evaluation turns into the skin shader uniforms used by the live preview AND
 * the export - there is no separate preview-only effect and no local state here that could
 * disagree with the engine.
 */
@Composable
internal fun SkinWorkspaceSection(
  viewModel: StudioViewModel,
  clipId: String,
  faceKey: String,
  faceCount: Int,
  state: RetouchState,
  tools: List<RetouchToolSpec>,
  selectedToolId: String?,
  painting: Boolean,
  showApplyAll: Boolean,
  confirmResetAll: Boolean,
  onPickLook: (String) -> Unit,
  onClearLook: () -> Unit,
  onAdjustLook: (String, Float) -> Unit,
  onSelectTool: (id: String, armBrush: Boolean) -> Unit,
  onPaintingChange: (Boolean) -> Unit,
  onRequestResetAll: () -> Unit,
) {
  val face = state.faceState(faceKey)
  val activeId = face.skinLook
  // Recomputed only when the state that feeds them actually changes.
  val cards = remember(face) { SkinLookPanel.presetCards(face) }
  val rows = remember(face) { if (SkinLookPanel.hasActivePreset(face)) SkinLookPanel.sliderRows(face) else emptyList() }
  // Local "Applied all" banner state — the parent passes a fresh showApplyAll flag, but the
  // banner's transient "Applied all ✓" copy is a UX nicety owned here so a re-render of the
  // parent does not reset it. A new clip selection / new project would (the state lives in this
  // composition, which is keyed by clipId via the parent's remember(clipId)).
  var appliedAllBanner by remember { mutableStateOf(false) }

  Column(Modifier.fillMaxWidth().testTag("skin_preset_section")) {
    Row(
      Modifier
        .fillMaxWidth()
        .padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 4.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Text(
        "Skin Looks",
        color = TextPrimary,
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.weight(1f),
      )
      if (showApplyAll && !state.isIdentity()) {
        Text(
          if (appliedAllBanner) "Applied all" else "Apply to all",
          color = if (appliedAllBanner) Accent else TextBody,
          fontSize = 11.sp,
          fontWeight = FontWeight.Medium,
          modifier = Modifier
            .padding(end = 8.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (appliedAllBanner) CardSelectedBg else PillBg)
            .border(1.dp, if (appliedAllBanner) Accent else PillBorder, RoundedCornerShape(8.dp))
            .clickable {
              if (viewModel.applyRetouchToAllClips(clipId)) {
                appliedAllBanner = true
              }
            }
            .padding(horizontal = 8.dp, vertical = 2.dp)
            .testTag("retouch_apply_all"),
        )
      }
      if (activeId != null) {
        Text(
          "Clear",
          color = AccentSoft,
          fontSize = 11.sp,
          fontWeight = FontWeight.Medium,
          modifier = Modifier
            .testTag("skin_preset_clear")
            .clip(RoundedCornerShape(8.dp))
            .clickable { onClearLook() }
            .padding(horizontal = 6.dp, vertical = 2.dp),
        )
      }
      val canResetAll = !state.isIdentity() || confirmResetAll
      Text(
        if (confirmResetAll) "Sure?" else "Reset all",
        color = if (!canResetAll) ControlDisabled else Accent,
        fontSize = 11.5.sp,
        fontWeight = if (confirmResetAll) FontWeight.Bold else FontWeight.Medium,
        modifier = Modifier
          .clickable(enabled = canResetAll) { onRequestResetAll() }
          .padding(horizontal = 4.dp, vertical = 2.dp),
      )
    }

    // Stable key per preset id: the applied badge moves between existing cards instead of
    // re-creating every item on a slider tick.
    LazyRow(
      modifier = Modifier.fillMaxWidth().testTag("skin_preset_row"),
      contentPadding = PaddingValues(horizontal = 12.dp),
      horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      items(cards, key = { it.id }) { card ->
        SkinPresetCard(card = card, onClick = { onPickLook(card.id) })
      }
    }

    // One universal adjustment row per preset control: only visible when a preset is active, so
    // the panel never shows sliders that would write nothing.
    val preset = SkinLookPresets.byId(activeId)
    if (preset != null && rows.isNotEmpty()) {
      Column(
        Modifier
          .fillMaxWidth()
          .padding(top = 6.dp)
          .testTag("skin_preset_adjustments"),
      ) {
        Text(
          preset.label + " adjustments",
          color = TextSecondary, fontSize = 10.5.sp, fontWeight = FontWeight.Medium,
          modifier = Modifier.padding(bottom = 2.dp),
        )
        rows.forEach { row ->
          SkinAdjustRow(row = row, onAdjust = onAdjustLook)
        }
      }
    }

    // ---- Skin Tools horizontal LazyRow (replaces the 4-column vertical scroll gallery) ------
    Row(
      Modifier
        .fillMaxWidth()
        .padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 4.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Text(
        "Skin Tools",
        color = TextPrimary,
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.weight(1f),
      )
      Text(
        "Every frame tracked",
        color = TextSecondary,
        fontSize = 10.sp,
      )
    }

    LazyRow(
      Modifier
        .fillMaxWidth()
        .padding(bottom = 6.dp)
        .testTag("retouch_tool_gallery"),
      contentPadding = PaddingValues(horizontal = 12.dp),
      horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      items(tools, key = { it.id }) { tool ->
        ToolCard(
          spec = tool,
          selected = selectedToolId == tool.id,
          applied = toolIsApplied(state, faceKey, tool),
          modifier = Modifier.width(70.dp),
          onClick = {
            viewModel.applyRetouchPreset(clipId, faceKey, tool)
            onSelectTool(tool.id, tool.needsBrush)
          },
        )
      }
    }

    // ---- Selected Skin Tool universal slider + contextual brush controls --------------------
    val tool = selectedToolId?.let { RetouchCatalog.toolOf(it) }
    if (tool != null) {
      val engineValue = toolEngineValue(state, faceKey, tool)
      val sliderValue = RetouchSliderMapping.engineToSlider(tool, engineValue)
      Row(
        Modifier
          .fillMaxWidth()
          .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          tool.label + if (faceCount >= 2) " · " + RetouchPanelFormat.faceLabel(faceKey) else "",
          color = TextPrimary,
          fontSize = 13.sp,
          fontWeight = FontWeight.SemiBold,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f),
        )
        Text(
          RetouchSliderMapping.display(tool, engineValue),
          color = Accent,
          fontSize = 13.sp,
          fontWeight = FontWeight.Bold,
        )
      }
      Slider(
        value = sliderValue,
        onValueChange = { v -> applySliderValue(viewModel, clipId, faceKey, tool, v) },
        valueRange = 0f..100f,
        colors = SliderDefaults.colors(
          thumbColor = Accent, activeTrackColor = Accent, inactiveTrackColor = PillBorder,
        ),
        modifier = Modifier
          .fillMaxWidth()
          .padding(horizontal = 8.dp)
          .height(34.dp),
      )

      ContextualControls(
        viewModel = viewModel,
        clipId = clipId,
        faceKey = faceKey,
        state = state,
        tool = tool,
        painting = painting,
        onPaintingChange = onPaintingChange,
      )
    } else if (preset == null) {
      Row(
        Modifier
          .fillMaxWidth()
          .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          if (state.isIdentity()) "Tap a Skin Look or Skin Tool — tracks across every frame of the clip."
          else "Tap any Skin Look or Skin Tool to fine-tune across the whole timeline.",
          color = TextSecondary,
          fontSize = 10.5.sp,
        )
        Spacer(Modifier.weight(1f))
      }
    }
  }
}

@Composable
private fun SkinPresetCard(card: SkinLookPanel.PresetCard, onClick: () -> Unit) {
  Column(
    Modifier
      .width(84.dp)
      .clip(RoundedCornerShape(10.dp))
      .background(if (card.selected) CardSelectedBg else CardBg)
      .border(1.dp, if (card.selected) Accent else PanelBorder, RoundedCornerShape(10.dp))
      .clickable(onClick = onClick)
      .padding(horizontal = 6.dp, vertical = 6.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    Box(Modifier.fillMaxWidth().height(30.dp), contentAlignment = Alignment.Center) {
      // Each card previews its own recipe: the swatch is derived from the preset's real
      // warmth / brightness / tint / saturation by SkinLookPanel (never a shared placeholder).
      Box(
        Modifier
          .size(22.dp)
          .clip(CircleShape)
          .background(Color(0xFF000000.toInt() or card.swatchRgb)),
      )
      if (card.applied) {
        Box(
          Modifier
            .align(Alignment.TopEnd)
            .size(12.dp)
            .clip(CircleShape)
            .background(Accent),
          contentAlignment = Alignment.Center,
        ) {
          Icon(Icons.Default.Check, contentDescription = "Applied", tint = BtnDarkText, modifier = Modifier.size(8.dp))
        }
      }
    }
    Text(
      card.label,
      color = if (card.selected) TextPrimary else TextBody,
      fontSize = 9.5.sp, lineHeight = 10.5.sp,
      fontWeight = if (card.selected) FontWeight.SemiBold else FontWeight.Medium,
      maxLines = 2, overflow = TextOverflow.Ellipsis,
      textAlign = TextAlign.Center,
      modifier = Modifier.fillMaxWidth().padding(top = 3.dp),
    )
  }
}

@Composable
private fun SkinAdjustRow(row: SkinLookPanel.SliderRow, onAdjust: (String, Float) -> Unit) {
  Row(verticalAlignment = Alignment.CenterVertically) {
    Text(
      row.label,
      color = TextBody, fontSize = 11.sp,
      maxLines = 1, overflow = TextOverflow.Ellipsis,
      modifier = Modifier.width(104.dp),
    )
    Slider(
      value = row.slider,
      onValueChange = { v -> onAdjust(row.key, SkinLookPanel.sliderToValue(row.key, v)) },
      valueRange = 0f..SkinLookPanel.SLIDER_MAX,
      colors = SliderDefaults.colors(
        thumbColor = Accent, activeTrackColor = Accent, inactiveTrackColor = PillBorder,
      ),
      modifier = Modifier
        .weight(1f)
        .height(30.dp)
        .testTag("skin_adjust_${row.key}"),
    )
    Text(
      row.readout,
      color = Accent, fontSize = 10.5.sp, fontWeight = FontWeight.Bold,
      textAlign = TextAlign.End,
      modifier = Modifier.width(38.dp),
    )
  }
}
