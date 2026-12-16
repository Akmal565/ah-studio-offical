package com.example.ui.components.retouch

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Brush
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Compare
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.Redo
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Undo
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.engine.retouch.core.RetouchBadges
import com.example.engine.retouch.core.RetouchBrushDefaults
import com.example.engine.retouch.core.RetouchCatalog
import com.example.engine.retouch.core.RetouchCategory
import com.example.engine.retouch.core.RetouchPanelFormat
import com.example.engine.retouch.core.RetouchSliderMapping
import com.example.engine.retouch.core.RetouchToolSpec
import com.example.engine.retouch.core.RetouchToolStores
import com.example.engine.retouch.core.RetouchThumbGrid
import com.example.engine.retouch.state.RetouchState
import com.example.engine.retouch.state.RetouchStroke
import com.example.ui.StudioViewModel
import com.example.ui.theme.TextSecondary

/**
 * Professional Retouch panel - design replicates the uploaded "Retouch Panel" HTML reference:
 * dark premium sheet (#111826) with the sky-blue accent (#38BDF8), a 40dp category tab row with
 * the cyan underline indicator, a compact 4-column tool gallery (64dp cards), ONE universal
 * adjustment slider with the numeric readout, and a bottom control bar (undo / redo /
 * hold-to-compare / brush / reset tool).
 *
 * Every control is wired to the REAL retouch engine (RetouchCatalog -> RetouchFrameProcessor ->
 * RetouchStage): the slider writes through the ViewModel into the timeline state and the GPU
 * pipeline previews it live; the export renders the identical parameter set. Face targeting is
 * shared with the preview overlay face chips (StudioViewModel.retouchSelectedFace).
 */

// --- Design tokens (from the uploaded reference) ---------------------------------------------
internal val PanelBg = Color(0xFF111826)
internal val PanelBgDeep = Color(0xFF0B0F17)
internal val PanelBorder = Color(0xFF1F2A40)
internal val CardBg = Color(0xFF151E30)
internal val CardSelectedBg = Color(0xFF1A344C) // #151E30 + cyan 14%
internal val Accent = Color(0xFF38BDF8)
internal val AccentSoft = Color(0xFF7DD3FC)
internal val TextPrimary = Color(0xFFF1F5F9)
// DP-13: the retouch package previously re-declared its own TextSecondary (same 0xFF94A3B8
// value); it now references the central studio palette token.
internal val TextBody = Color(0xFFCBD5E1)
internal val ControlDisabled = Color(0xFF475569)
internal val PillBorder = Color(0xFF2A3650)
internal val PillBg = Color(0xFF182133)
internal val BtnDarkText = Color(0xFF06121C)

@Composable
fun RetouchPanel(
  viewModel: StudioViewModel,
  modifier: Modifier = Modifier,
  onClose: () -> Unit,
) {
  val timeline by viewModel.timelineEngine.timeline.collectAsState()
  val playhead by viewModel.timelineEngine.currentPositionMs.collectAsState()
  val canUndo by viewModel.timelineEngine.canUndo.collectAsState()
  val canRedo by viewModel.timelineEngine.canRedo.collectAsState()
  val faceKey by viewModel.retouchSelectedFace.collectAsState()
  val comparingClips by viewModel.retouchCompareClips.collectAsState()
  val splitClips by viewModel.retouchSplitClips.collectAsState()

  val clip = remember(timeline, playhead) { viewModel.getSelectedRetouchClip() }
  val toastContext = LocalContext.current
  var category by remember { mutableStateOf(RetouchCategory.SKIN) }
  // Each category keeps its own last-selected tool (design ref behaviour). Keyed to the clip:
  // switching clips resets the selection (audit E19 - the old panel kept the previous clip's
  // tool highlighted, and its slider then edited THAT tool on the NEW clip's state).
  var toolByCategory by remember(clip?.id) { mutableStateOf(mapOf<RetouchCategory, String>()) }
  var painting by remember { mutableStateOf(false) }
  var confirmResetAll by remember { mutableStateOf(false) }

  val currentClipId = clip?.id ?: ""
  DisposableEffect(currentClipId) {
    onDispose {
      viewModel.setRetouchCompare(currentClipId, false)
      viewModel.setRetouchSplitPreview(currentClipId, false)
    }
  }
  LaunchedEffect(clip?.id) {
    painting = false; confirmResetAll = false
    // Fix (retouch audit B2, MEDIUM): reset the selected face on clip switch. The ViewModel's
    // _retouchSelectedFace is a singleton StateFlow — on a new clip the stale key (e.g. "face_3"
    // selected on the previous clip) matched no detected face, and retouchPresetAlias only
    // rescues exactly-one-face frames, so in a 2+-face scene every edit landed in an orphan
    // faces["face_3"] entry that rendered NOTHING ("applied but nothing changes"). Primary is
    // the largest face on any clip, so it is always a valid default.
    viewModel.selectRetouchFace(com.example.engine.retouch.state.RetouchState.FACE_PRIMARY)
    // SKIN PRESETS FIX (reveal on open / clip switch): the panel edits the timeline-SELECTED
    // clip while the live preview renders the clip under the PLAYHEAD. When the selection is
    // stale (tapped earlier, then scrubbed away) the two diverge and every preset tap / slider
    // edit is written to an invisible clip - the reported "skin presets selected but the
    // preview never changes" bug. Seek onto the edited clip the moment the panel opens or the
    // edited clip changes, so what the user retouches is what they see. No-op when the clip is
    // already on screen (revealClipForLookPreview checks first).
    viewModel.revealClipForLookPreview(clip)
  }
  LaunchedEffect(confirmResetAll) {
    if (confirmResetAll) {
      kotlinx.coroutines.delay(3000)
      confirmResetAll = false
    }
  }

  val state = if (clip != null) viewModel.retouchStateOf(clip.id) else RetouchState()
  val comparing = clip != null && clip.id in comparingClips
  // CRASH FIX (real-device, no-log class): the face count used to be computed DURING
  // COMPOSITION, which kicked the whole ML detection stack the instant the panel opened.
  // On some real devices that native stack dies with an abort SIGNAL (no Java exception,
  // no crash log) and the app simply closes at open. The panel now opens with zero
  // detection work; the count fills in asynchronously once the panel is settled, and
  // RetouchSourceInstaller/ClipMeshTracker additionally guard the stack itself.
  var faceCount by remember { mutableStateOf(0) }
  LaunchedEffect(clip?.id, playhead) {
    kotlinx.coroutines.delay(120)
    faceCount = runCatching { viewModel.retouchDetectedFaceKeys(clip?.id ?: "").size }.getOrDefault(0)
  }

  Column(
    modifier
      .fillMaxWidth()
      .background(PanelBg)
  ) {
    // ---- header: back / title / Apply -------------------------------------------------------
    Row(
      Modifier
        .fillMaxWidth()
        .height(52.dp)
        .padding(horizontal = 6.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      IconButton(onClick = {
        viewModel.setRetouchCompare(clip?.id ?: "", false)
        viewModel.setRetouchSplitPreview(clip?.id ?: "", false)
        onClose()
      }) {
        Icon(Icons.Default.ChevronLeft, contentDescription = "Back", tint = TextPrimary, modifier = Modifier.size(22.dp))
      }
      Column(Modifier.weight(1f)) {
        Text(
          "Retouch",
          color = TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
          modifier = Modifier.fillMaxWidth(),
          textAlign = TextAlign.Center,
        )
        // SKIN PRESETS FIX (which-clip indicator): the panel edits the timeline-SELECTED clip,
        // which can legitimately differ from the clip under the playhead. Name the edited clip
        // here, so an off-screen target is always visible in the UI instead of silently
        // swallowing edits ("selected but nothing changes" can no longer hide WHERE the edit
        // landed).
        Text(
          clip?.name?.takeIf { it.isNotBlank() } ?: "No clip selected",
          color = TextSecondary, fontSize = 9.5.sp, fontWeight = FontWeight.Medium,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.fillMaxWidth(),
          textAlign = TextAlign.Center,
        )
      }
      Box(
        Modifier
          .padding(end = 6.dp)
          .height(32.dp)
          .clip(RoundedCornerShape(16.dp))
          .background(Accent)
          .clickable {
            viewModel.setRetouchCompare(clip?.id ?: "", false)
            viewModel.setRetouchSplitPreview(clip?.id ?: "", false)
            onClose()
          }
          .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
      ) {
        Text("Apply", color = BtnDarkText, fontSize = 13.sp, fontWeight = FontWeight.Bold)
      }
    }

    if (clip == null) {
      Box(
        Modifier.fillMaxWidth().height(120.dp),
        contentAlignment = Alignment.Center,
      ) {
        Text("Select a clip to retouch", color = TextSecondary, fontSize = 12.sp)
      }
      return@Column
    }

    // ---- category navigation (40dp, cyan underline indicator) --------------------------------
    Row(
      Modifier
        .fillMaxWidth()
        .horizontalScroll(rememberScrollState())
        .testTag("retouch_category_tabs")
        .height(40.dp)
        .padding(horizontal = 6.dp),
      verticalAlignment = Alignment.Bottom,
    ) {
      RetouchCatalog.PANEL_CATEGORIES.forEach { cat ->
        val selected = category == cat
        Column(
          Modifier
            .width(IntrinsicSize.Min)
            .clickable { category = cat; painting = false }
            .height(40.dp)
            .padding(horizontal = 12.dp),
        ) {
          Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            Text(
              cat.label,
              color = if (selected) Accent else TextSecondary,
              fontSize = 13.sp,
              fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            )
          }
          Box(
            Modifier
              .fillMaxWidth()
              .height(2.dp)
              .background(if (selected) Accent else Color.Transparent)
          )
        }
      }
    }

    // ---- scrollable middle: gallery + universal adjustment + contextual controls -------------
    Column(
      Modifier
        .fillMaxWidth()
        .weight(1f)
        .verticalScroll(rememberScrollState())
    ) {
      val selectedToolId = toolByCategory[category]
      val tools = RetouchCatalog.toolsOf(category)

      if (category == RetouchCategory.RELIGHTING) {
        // Lightweight Relighting workspace: ONE horizontal preset row (no duplicate 4-column
        // preset grid), inline tone slider when a tone preset is selected, compact light chips,
        // and two lightweight sub-tabs for the selected light.
        RelightWorkspaceSection(
          viewModel = viewModel,
          clipId = clip.id,
          faceKey = faceKey,
          state = state,
          selectedToolId = selectedToolId,
          onSelectTool = { id ->
            toolByCategory = toolByCategory + (category to id)
            painting = false
          },
          confirmResetAll = confirmResetAll,
          onRequestResetAll = {
            if (confirmResetAll) {
              confirmResetAll = false
              viewModel.resetAllRetouch(clip.id)
            } else confirmResetAll = true
          },
        )
      } else if (category == RetouchCategory.SKIN) {
        // Lightweight Skin workspace: NO 4-column vertical scroll gallery and NO 10-slider
        // vertical stack. One horizontal LazyRow for Skin Looks (with a compact pill selector +
        // single active slider), one horizontal LazyRow for the 14 Skin Tools (retouch_tool_gallery)
        // + universal adjustment slider, and multi-clip "Apply to all" integration.
        SkinWorkspaceSection(
          viewModel = viewModel,
          clipId = clip.id,
          faceKey = faceKey,
          faceCount = faceCount,
          state = state,
          tools = tools,
          selectedToolId = selectedToolId,
          painting = painting,
          showApplyAll = timeline.videoClips.size > 1,
          confirmResetAll = confirmResetAll,
          onPickLook = { id ->
            val applied = viewModel.applySkinPreset(clip.id, faceKey, id)
            // Multi-face targeting affordance (skin-presets audit B5 follow-up): in a 2+ face
            // scene the user's FACE_PRIMARY selection binds to the LARGEST detected face only
            // (RetouchFrameProcessor.kt:64-70). Without this toast a user who expected the
            // preset to apply to ALL faces, or to a smaller face, would see "preset does
            // nothing for the face I care about" with no explanation. The toast is fired
            // exactly once per successful apply when faceCount >= 2, naming the targeted face.
            if (applied && faceCount >= 2) {
              val label = com.example.engine.retouch.core.RetouchPanelFormat.faceLabel(faceKey)
              android.widget.Toast.makeText(
                toastContext,
                "Applied to $label. Tap a face chip to target a different person.",
                android.widget.Toast.LENGTH_SHORT,
              ).show()
            }
          },
          onClearLook = { viewModel.clearSkinPreset(clip.id, faceKey) },
          onAdjustLook = { key, value -> viewModel.setSkinAdjustment(clip.id, faceKey, key, value) },
          onSelectTool = { id, armBrush ->
            toolByCategory = toolByCategory + (category to id)
            painting = armBrush
          },
          onPaintingChange = { painting = it },
          onRequestResetAll = {
            if (confirmResetAll) {
              confirmResetAll = false
              viewModel.resetAllRetouch(clip.id)
            } else confirmResetAll = true
          },
        )
      } else {
        // Visual preset gallery: four columns; every tool shows its UNIQUE procedural demo
        // thumbnail (RetouchThumbs - vector drawn, zero bitmap decoding) with the name below
        // (up to two lines). The gallery scrolls internally inside a bounded window so the
        // adjustment slider below stays reachable (design reference behaviour).
        Column(
          Modifier
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .heightIn(max = 196.dp)
            .verticalScroll(rememberScrollState())
            .testTag("retouch_tool_gallery"),
          verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          tools.chunked(4).forEach { rowTools ->
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
              rowTools.forEach { tool ->
                ToolCard(
                  spec = tool,
                  selected = selectedToolId == tool.id,
                  applied = toolIsApplied(state, faceKey, tool),
                  modifier = Modifier.weight(1f),
                  onClick = {
                    // PRESET FIX: a tap EXECUTES the preset's real engine configuration
                    // immediately (live preview + committed state + undo step) instead of only
                    // highlighting the card. Tapping an applied preset selects it for slider
                    // fine-tuning; brush-driven presets arm the paint canvas because their value
                    // alone cannot show anything without strokes.
                    viewModel.applyRetouchPreset(clip.id, faceKey, tool)
                    toolByCategory = toolByCategory + (category to tool.id)
                    painting = tool.needsBrush
                  },
                )
              }
              repeat(4 - rowTools.size) { Spacer(Modifier.weight(1f)) }
            }
          }
        }

        // Universal adjustment panel.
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
              color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
              maxLines = 1, overflow = TextOverflow.Ellipsis,
              modifier = Modifier.weight(1f),
            )
            Text(
              if (confirmResetAll) "Sure?" else "Reset all",
              color = if (confirmResetAll) Accent else TextSecondary,
              fontSize = 12.sp,
              modifier = Modifier
                .padding(end = 12.dp)
                .clickable {
                  if (confirmResetAll) {
                    confirmResetAll = false
                    viewModel.resetAllRetouch(clip.id)
                  } else confirmResetAll = true
                },
            )
            Text(
              RetouchSliderMapping.display(tool, engineValue),
              color = Accent, fontSize = 13.sp, fontWeight = FontWeight.Bold,
            )
          }
          Slider(
            value = sliderValue,
            onValueChange = { v ->
              applySliderValue(viewModel, clip.id, faceKey, tool, v)
            },
            valueRange = 0f..100f,
            colors = SliderDefaults.colors(
              thumbColor = Accent, activeTrackColor = Accent, inactiveTrackColor = PillBorder,
            ),
            modifier = Modifier
              .fillMaxWidth()
              .padding(horizontal = 8.dp)
              .height(36.dp),
          )

          ContextualControls(
            viewModel = viewModel,
            clipId = clip.id,
            faceKey = faceKey,
            state = state,
            tool = tool,
            painting = painting,
            onPaintingChange = { painting = it },
          )
        } else {
          Row(
            Modifier
              .fillMaxWidth()
              .padding(horizontal = 16.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Text(
              if (state.isIdentity()) "Pick a tool and drag its slider - every control drives the real engine."
              else "Tap a card to fine-tune. Changes preview live and export identically.",
              color = TextSecondary, fontSize = 11.sp,
              modifier = Modifier.weight(1f),
            )
            Text(
              if (confirmResetAll) "Sure?" else "Reset all",
              color = if (state.isIdentity() && !confirmResetAll) ControlDisabled else Accent,
              fontSize = 12.sp,
              modifier = Modifier
                .padding(start = 12.dp)
                .clickable(enabled = !state.isIdentity() || confirmResetAll) {
                  if (confirmResetAll) {
                    confirmResetAll = false
                    viewModel.resetAllRetouch(clip.id)
                  } else confirmResetAll = true
                },
            )
          }
        }
      }
      Spacer(Modifier.height(4.dp))
    }

    // ---- bottom control bar -------------------------------------------------------------------
    val selectedToolId = toolByCategory[category]
    val tool = selectedToolId?.let { RetouchCatalog.toolOf(it) }
    Row(
      Modifier
        .fillMaxWidth()
        .background(PanelBgDeep)
        .padding(horizontal = 8.dp, vertical = 2.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween,
    ) {
      IconButton(enabled = canUndo, onClick = { viewModel.timelineEngine.undo() }) {
        Icon(Icons.Default.Undo, "Undo", tint = if (canUndo) TextBody else ControlDisabled, modifier = Modifier.size(20.dp))
      }
      IconButton(enabled = canRedo, onClick = { viewModel.timelineEngine.redo() }) {
        Icon(Icons.Default.Redo, "Redo", tint = if (canRedo) TextBody else ControlDisabled, modifier = Modifier.size(20.dp))
      }
      // Hold to compare: while pressed the retouch stack is bypassed and the ORIGINAL frame is shown.
      Row(
        Modifier
          .height(44.dp)
          .clip(RoundedCornerShape(22.dp))
          .background(PillBg)
          .border(1.dp, PillBorder, RoundedCornerShape(22.dp))
          .pointerInput(clip.id) {
            awaitPointerEventScope {
              while (true) {
                val event = awaitPointerEvent()
                when (event.type) {
                  androidx.compose.ui.input.pointer.PointerEventType.Press ->
                    viewModel.setRetouchCompare(clip.id, true)
                  androidx.compose.ui.input.pointer.PointerEventType.Release,
                  androidx.compose.ui.input.pointer.PointerEventType.Exit ->
                    viewModel.setRetouchCompare(clip.id, false)
                  else -> Unit
                }
                event.changes.forEach { it.consume() }
              }
            }
          }
          .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Icon(
          Icons.Default.Visibility, contentDescription = null,
          tint = if (comparing) Accent else TextPrimary, modifier = Modifier.size(18.dp),
        )
        Text(
          if (comparing) "Original" else "Hold to compare",
          color = if (comparing) Accent else TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
        )
      }
      // Fix (retouch audit UI A1, HIGH): the Before/After split-face compare was a fully built
      // dead feature — the engine (RetouchEngineHost.setSplitPreview + the overlay's split line,
      // draggable handle and labels in RetouchPreviewOverlay) and the ViewModel plumbing
      // (setRetouchSplitPreview / setRetouchSplitPosition) existed, but NO UI element ever
      // called setRetouchSplitPreview(..., true), so the whole overlay was unreachable. This
      // toggle turns it on/off; the existing DisposableEffect + LaunchedEffect already turn it
      // off on panel close and clip change.
      val splitActive = clip.id in splitClips
      Row(
        Modifier
          .height(44.dp)
          .clip(RoundedCornerShape(22.dp))
          .background(if (splitActive) CardSelectedBg else PillBg)
          .border(1.dp, if (splitActive) Accent else PillBorder, RoundedCornerShape(22.dp))
          .clickable {
            viewModel.setRetouchSplitPreview(clip.id, !splitActive)
            if (splitActive) viewModel.setRetouchCompare(clip.id, false)
          }
          .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        Icon(
          Icons.Default.Compare, contentDescription = "Split compare",
          tint = if (splitActive) Accent else TextPrimary, modifier = Modifier.size(18.dp),
        )
        Text(
          if (splitActive) "Split on" else "Split",
          color = if (splitActive) Accent else TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
        )
      }
      IconButton(
        enabled = tool?.needsBrush == true,
        onClick = { painting = !painting },
      ) {
        Icon(
          Icons.Default.Brush, "Brush and mask",
          tint = if (tool?.needsBrush == true) (if (painting) Accent else TextBody) else ControlDisabled,
          modifier = Modifier.size(20.dp),
        )
      }
      // Fix (retouch audit UI, MEDIUM): the redesigned Relighting workspace routes EVERY look
      // preset through applyRelightLookToLight — i.e. into a positional RelightSource — so the
      // face-level lighting.intensities never contain the look key. isToolEdited (face state)
      // and isLightLookActive (also face state) both returned false, leaving this bottom-bar
      // reset PERMANENTLY DISABLED exactly when its deleteRelightLight branch was written to
      // fire. The bound-light existence now enables it.
      val canResetTool = tool != null && (
        isToolEdited(state, faceKey, tool) ||
          (tool.category == RetouchCategory.RELIGHTING &&
            (com.example.engine.retouch.core.RetouchPresets.isLightLookActive(state, faceKey, tool.id) ||
              viewModel.relightLightsOf(clip.id, faceKey).any { it.lookId == tool.id }))
        )
      IconButton(
        enabled = canResetTool,
        onClick = {
          if (tool != null && tool.category == RetouchCategory.RELIGHTING &&
            com.example.engine.retouch.core.RetouchPresets.lightLookProfileFor(tool.id) != null
          ) {
            val boundLight = viewModel.relightLightsOf(clip.id, faceKey)
              .firstOrNull { it.id == viewModel.selectedRelightLightId && it.lookId == tool.id }
              ?: viewModel.relightLightsOf(clip.id, faceKey).firstOrNull { it.lookId == tool.id }
            if (boundLight != null) {
              viewModel.deleteRelightLight(clip.id, faceKey, boundLight.id)
            } else {
              resetCurrentTool(viewModel, clip.id, faceKey, tool)
            }
          } else {
            resetCurrentTool(viewModel, clip.id, faceKey, tool)
          }
        },
      ) {
        Icon(
          Icons.Default.Refresh, "Reset this tool",
          tint = if (canResetTool) TextBody else ControlDisabled,
          modifier = Modifier.size(20.dp),
        )
      }
    }
  }
}

// --- tool cards -------------------------------------------------------------------------------

/**
 * Visual preset card (gallery spec): a UNIQUE procedural demo thumbnail per tool (RetouchThumbs),
 * the tool name below it (up to two lines), and three DISTINCT states -
 *  - Normal:   subtle dark card border;
 *  - Selected: cyan border + tinted card (the tool the user is currently adjusting);
 *  - Applied:  small cyan check badge on the thumbnail (the tool has a non-neutral intensity).
 * Selected and applied are independent: an applied tool that is also currently selected shows both.
 * The thumbnail is vector-drawn per frame - no bitmap decode, no allocation churn while scrolling.
 */
@Composable
internal fun ToolCard(
  spec: RetouchToolSpec,
  selected: Boolean,
  applied: Boolean,
  modifier: Modifier = Modifier,
  onClick: () -> Unit,
) {
  Column(
    modifier
      .clip(RoundedCornerShape(12.dp))
      .background(if (selected) CardSelectedBg else CardBg)
      .border(1.dp, if (selected) Accent else PanelBorder, RoundedCornerShape(12.dp))
      .clickable(onClick = onClick)
      .padding(3.dp),
  ) {
    Box(
      Modifier
        .fillMaxWidth()
        // The card MUST use the painter's own grid ratio (RetouchThumbGrid.ASPECT_RATIO); the
        // old hardcoded 1.5f was 4% off the 100:64 grid and stretched every thumbnail.
        .aspectRatio(RetouchThumbGrid.ASPECT_RATIO)
        .clip(RoundedCornerShape(9.dp)),
    ) {
      Canvas(Modifier.fillMaxSize()) { drawRetouchThumb(RetouchThumbs.forTool(spec)) }
      if (applied) {
        Box(
          Modifier
            .align(Alignment.TopEnd)
            .padding(top = 3.dp, end = 3.dp)
            .size(13.dp)
            .clip(CircleShape)
            .background(Accent),
          contentAlignment = Alignment.Center,
        ) {
          Icon(
            Icons.Default.Check, contentDescription = "Applied",
            tint = BtnDarkText, modifier = Modifier.size(9.dp),
          )
        }
      }
    }
    Text(
      spec.label,
      color = if (selected) TextPrimary else TextBody,
      fontSize = 9.5.sp, lineHeight = 10.5.sp,
      fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
      maxLines = 2, overflow = TextOverflow.Ellipsis,
      textAlign = TextAlign.Center,
      modifier = Modifier.fillMaxWidth().padding(top = 3.dp, start = 1.dp, end = 1.dp),
    )
  }
}

// --- contextual controls (shown only when relevant) --------------------------------------------

@Composable
internal fun ContextualControls(
  viewModel: StudioViewModel,
  clipId: String,
  faceKey: String,
  state: RetouchState,
  tool: RetouchToolSpec,
  painting: Boolean,
  onPaintingChange: (Boolean) -> Unit,
) {
  Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
    // Makeup finishes.
    if (tool.styles.isNotEmpty()) {
      Row(
        Modifier
          .fillMaxWidth()
          .horizontalScroll(rememberScrollState())
          .padding(vertical = 2.dp),
      ) {
        val currentStyle = state.faceState(faceKey).makeup.styleOf(tool.id)
        tool.styles.forEach { style ->
          val selected = currentStyle == style
          Text(
            style.replace('_', ' '),
            color = if (selected) Accent else TextSecondary,
            fontSize = 10.sp,
            modifier = Modifier
              .padding(end = 6.dp)
              .clip(RoundedCornerShape(8.dp))
              .background(if (selected) CardSelectedBg else CardBg)
              .border(1.dp, if (selected) Accent else PanelBorder, RoundedCornerShape(8.dp))
              .clickable {
                viewModel.setRetouchMakeupStyle(clipId, faceKey, tool.id, style)
                if (state.faceState(faceKey).makeup.intensityOf(tool.id) == 0f) {
                  viewModel.setRetouchTool(clipId, faceKey, tool.category, tool.id, RetouchBrushDefaults.STYLE_ARM_INTENSITY)
                }
              }
              .padding(horizontal = 8.dp, vertical = 4.dp),
          )
        }
      }
    }

    // Colour swatches for colour tools (real ARGB values written into the engine state).
    if (tool.needsColor) {
      Row(
        Modifier
          .fillMaxWidth()
          .horizontalScroll(rememberScrollState())
          .padding(vertical = 2.dp),
      ) {
        val palette = RetouchPanelFormat.paletteFor(tool)
        val selectedColor = currentColorOf(state, faceKey, tool)
        palette.forEach { argb ->
          val isSelected = selectedColor == argb
          Box(
            Modifier
              .padding(end = 8.dp)
              .size(22.dp)
              .clip(CircleShape)
              .background(Color(argb))
              .border(
                if (isSelected) 2.dp else 1.dp,
                if (isSelected) Accent else PanelBorder, CircleShape,
              )
              .clickable {
                viewModel.setRetouchColor(clipId, faceKey, colorStoreOf(tool), tool.id, argb)
                // Fix (retouch audit C1, MEDIUM): parity with the style-chip branch above — a
                // colour tap on a neutral colour tool previously wrote ONLY the ARGB, and every
                // colour engine (Makeup/Hair/EyeLip) gates its render on intensity > 0. The
                // result was persisted-but-invisible state: no pixels, no applied badge, and the
                // user had to know to also drag the intensity slider. Arm at STYLE_ARM_INTENSITY
                // exactly like the style chips do.
                val face = state.faceState(faceKey)
                val neutral = when (tool.category) {
                  RetouchCategory.HAIR -> (face.hair.intensities[tool.id] ?: 0f) == 0f
                  else -> face.makeup.intensityOf(tool.id) == 0f &&
                    face.eyes[tool.id] == null && face.lips[tool.id] == null
                }
                if (neutral) {
                  viewModel.setRetouchTool(clipId, faceKey, tool.category, tool.id, RetouchBrushDefaults.STYLE_ARM_INTENSITY)
                }
              }
          )
        }
      }
    }

    // Brush painting for painted tools.
    if (tool.needsBrush && painting) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
          "Paint over the canvas, then tap Done",
          color = TextBody, fontSize = 10.sp,
          modifier = Modifier.weight(1f),
        )
        Text(
          "Done",
          color = Accent, fontSize = 11.sp, fontWeight = FontWeight.Bold,
          modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable { onPaintingChange(false) }
            .padding(horizontal = 10.dp, vertical = 4.dp),
        )
        Text(
          "Clear",
          color = TextSecondary, fontSize = 10.sp,
          modifier = Modifier
            .padding(start = 10.dp)
            .clickable {
              if (tool.category == RetouchCategory.CLEANUP) {
                viewModel.setRetouchCleanupStrokes(clipId, emptyList())
              } else {
                viewModel.clearRetouchStrokes(clipId, faceKey, tool.id)
              }
            },
        )
      }
      // CRASH FIX: this write used to run DURING COMPOSITION, calling commitRetouch ->
      // refreshCurrentFrame (player/GL work) mid-composition and looping the panel into a
      // recomposition crash. Side effects belong in an effect.
      // Fix (retouch audit D, MEDIUM): the arm moved from "canvas open" to "first stroke". The
      // old effect committed BRUSH_ARM_INTENSITY the moment painting started (and tapping a
      // brush card auto-arms), so closing the panel without painting left intensity 0.8 with
      // ZERO strokes — the tool showed the applied badge for a visibly no-op edit and pushed a
      // spurious undo entry. The arm now rides the stroke commit (both paths below), so state
      // is only written when the user actually paints.
      if (painting) {
        // Painting context header: no state commit on open, just the controls.
        Row(
          Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Text(
            "Paint on the box below — strokes apply to every frame",
            color = TextSecondary, fontSize = 10.sp,
            modifier = Modifier.weight(1f),
          )
          Text(
            "Done",
            color = Accent, fontSize = 11.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier
              .clip(RoundedCornerShape(8.dp))
              .clickable { onPaintingChange(false) }
              .padding(horizontal = 10.dp, vertical = 4.dp),
          )
          Text(
            "Clear",
            color = TextSecondary, fontSize = 10.sp,
            modifier = Modifier
              .padding(start = 10.dp)
              .clickable {
                if (tool.category == RetouchCategory.CLEANUP) {
                  viewModel.setRetouchCleanupStrokes(clipId, emptyList())
                } else {
                  viewModel.clearRetouchStrokes(clipId, faceKey, tool.id)
                }
              },
          )
        }
        val cleanupBrush = tool.category == RetouchCategory.CLEANUP
        BrushCanvas(
          strokes = if (cleanupBrush) state.cleanup.strokes
                    else state.faceState(faceKey).strokes[tool.id].orEmpty(),
          onStrokeFinished = { points ->
            val firstStroke = if (cleanupBrush) state.cleanup.strokes.isEmpty()
              else state.faceState(faceKey).strokes[tool.id].orEmpty().isEmpty()
            if (cleanupBrush) {
              // Fix (retouch audit UI, CRITICAL): append VM-side via addRetouchCleanupStroke.
              // The old `setRetouchCleanupStrokes(state.cleanup.strokes + stroke)` pattern read a
              // stale snapshot — BrushCanvas captures onStrokeFinished in pointerInput(Unit), so
              // the lambda held the FIRST composition's stroke list forever and every new stroke
              // erased all previous ones (engine state, JSON, undo, canvas).
              viewModel.addRetouchCleanupStroke(
                clipId,
                RetouchStroke(points = points, radius = RetouchBrushDefaults.STROKE_RADIUS, mode = tool.id),
              )
              if (firstStroke) {
                viewModel.setRetouchCleanupIntensity(clipId, tool.id, RetouchBrushDefaults.BRUSH_ARM_INTENSITY)
              }
            } else {
              viewModel.addRetouchStroke(
                clipId, faceKey, tool.id,
                RetouchStroke(points = points, radius = RetouchBrushDefaults.STROKE_RADIUS),
              )
              if (firstStroke) {
                viewModel.setRetouchTool(clipId, faceKey, tool.category, tool.id, RetouchBrushDefaults.BRUSH_ARM_INTENSITY)
              }
            }
          },
          modifier = Modifier
            .fillMaxWidth()
            .height(110.dp)
            .padding(vertical = 4.dp),
        )
        // Paint-canvas usage hint (kept small; the overlay-on-preview mount is a follow-up).
        Text(
          "CapCut-style on-preview painting is planned; strokes here map to the full frame.",
          color = ControlDisabled, fontSize = 9.sp,
          modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
        )
      }
    }

    // Cleanup face binding (track the stroke with the detected face).
    if (tool.category == RetouchCategory.CLEANUP && tool.needsBrush) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Track face", color = TextSecondary, fontSize = 10.sp)
        Switch(
          checked = state.cleanup.bindToFace,
          onCheckedChange = { viewModel.setRetouchCleanupBindToFace(clipId, it) },
          colors = SwitchDefaults.colors(checkedTrackColor = Accent),
          modifier = Modifier.padding(start = 4.dp),
        )
        Spacer(Modifier.weight(1f))
      }
    }

    // Advanced: honest engine description for the master control.
    if (tool.category == RetouchCategory.ADVANCED && tool.id == "master") {
      Text(
        "All controls drive the shared GPU evaluation used by BOTH the preview and the export. " +
          "Face geometry comes from the on-device 468-point face mesh. Unavailable trained models " +
          "(depth, relighting, inpainting, skin/hair segmentation) are replaced by documented " +
          "classical algorithms - see the project model report.",
        color = TextSecondary, fontSize = 9.sp, lineHeight = 12.sp,
        modifier = Modifier.padding(vertical = 4.dp),
      )
    }
  }
}

// --- value mapping (engine <-> 0..100 slider) ---------------------------------------------------
// Unsigned tools: slider 0..100 == engine 0..1. Signed tools: slider 50 is neutral, the readout
// shows -100..+100. Master strength: engine 0..2 with 1.0 neutral (slider 50).

internal fun toolEngineValue(state: RetouchState, faceKey: String, tool: RetouchToolSpec): Float =
  if (RetouchSliderMapping.isMaster(tool)) state.masterIntensity
  else toolIntensity(state, faceKey, tool)

private fun isToolEdited(state: RetouchState, faceKey: String, tool: RetouchToolSpec): Boolean =
  RetouchSliderMapping.isEdited(tool, toolEngineValue(state, faceKey, tool))

internal fun applySliderValue(
  viewModel: StudioViewModel,
  clipId: String,
  faceKey: String,
  tool: RetouchToolSpec,
  slider: Float,
) {
  // ONE control law (RetouchSliderMapping): the thumb position, the readout and the value
  // written back all come from the same object, so they cannot drift apart.
  val engine = RetouchSliderMapping.sliderToEngine(tool, slider)
  when {
    RetouchSliderMapping.isMaster(tool) -> viewModel.setRetouchMaster(clipId, engine)
    tool.category == RetouchCategory.ADVANCED ->
      viewModel.setRetouchAdvanced(clipId, tool.id, engine)
    tool.category == RetouchCategory.CLEANUP ->
      viewModel.setRetouchCleanupIntensity(clipId, tool.id, engine)
    else -> viewModel.setRetouchTool(clipId, faceKey, tool.category, tool.id, engine)
  }
}

private fun resetCurrentTool(viewModel: StudioViewModel, clipId: String, faceKey: String, tool: RetouchToolSpec?) {
  if (tool == null) return
  // RESET IS SYMMETRIC WITH THE PRESET TAP: a preset configuration can write the primary tool
  // PLUS supporting keys (e.g. Adaptive Smooth = smooth + adaptive); resetting only the primary
  // left the base behind. resetRetouchPreset clears every key the preset wrote (one commit) and
  // falls back to per-tool semantics for tools without a configuration (advanced/cleanup).
  viewModel.resetRetouchPreset(clipId, faceKey, tool)
}

/**
 * The "applied" badge contract for the gallery cards - see [RetouchBadges.galleryCardApplied],
 * which owns the decision (pure Kotlin, JVM-tested) so this file stays a renderer.
 */
internal fun toolIsApplied(
  state: RetouchState,
  faceKey: String,
  tool: RetouchToolSpec,
  selectedLightLookId: String? = null,
): Boolean = RetouchBadges.galleryCardApplied(state, faceKey, tool, selectedLightLookId)

/** The tool's stored value, read through the ONE store dispatch ([RetouchToolStores]). */
private fun toolIntensity(state: RetouchState, faceKey: String, tool: RetouchToolSpec): Float =
  RetouchToolStores.intensityOf(state, faceKey, tool)

/**
 * State store a colour tool's swatch writes into. Hair colour tools MUST write the hair store
 * (fs.hair.colorArgb is what HairRetouchEngine reads) - they previously went to the makeup
 * store where nothing consumed them, which made every hair colour swatch a dead control.
 */
private fun colorStoreOf(tool: RetouchToolSpec): String =
  RetouchToolStores.colorStoreOf(tool)

private fun currentColorOf(state: RetouchState, faceKey: String, tool: RetouchToolSpec): Long? {
  val fs = state.faceState(faceKey)
  return when (colorStoreOf(tool)) {
    RetouchToolStores.STORE_LIPS -> fs.colors[tool.id]
    RetouchToolStores.STORE_HAIR -> fs.hair.colorArgb
    else -> fs.makeup.colorOf(tool.id)
  }
}

// --- brush canvas --------------------------------------------------------------------------------

/**
 * Brush canvas: paints normalized strokes over a frame-shaped canvas. The strokes are stored in
 * full-frame normalized coordinates and composited by the retouch stage, so what is painted here
 * is exactly what the engine applies.
 */
@Composable
private fun BrushCanvas(
  strokes: List<RetouchStroke>,
  onStrokeFinished: (List<Float>) -> Unit,
  modifier: Modifier = Modifier,
) {
  var live by remember { mutableStateOf<List<Float>>(emptyList()) }
  var drawing by remember { mutableStateOf(false) }
  Box(
    modifier
      .clip(RoundedCornerShape(10.dp))
      .background(Color(0xFF101B2A))
      .border(1.dp, PanelBorder, RoundedCornerShape(10.dp))
      .pointerInput(Unit) {
        awaitPointerEventScope {
          while (true) {
            val event = awaitPointerEvent()
            val sz = size
            when (event.type) {
              androidx.compose.ui.input.pointer.PointerEventType.Press -> {
                // CRASH FIX: synthetic/cancelled events can arrive with an EMPTY change list -
                // event.changes.first() threw NoSuchElementException and killed the panel.
                val p = event.changes.firstOrNull()?.position
                if (p != null) {
                  drawing = true
                  live = listOf(p.x / sz.width, p.y / sz.height)
                }
              }
              androidx.compose.ui.input.pointer.PointerEventType.Move -> if (drawing) {
                val p = event.changes.firstOrNull()?.position
                if (p != null) live = live + listOf(p.x / sz.width, p.y / sz.height)
              }
              androidx.compose.ui.input.pointer.PointerEventType.Release -> {
                if (drawing && live.size >= 4) onStrokeFinished(live)
                drawing = false
                live = emptyList()
              }
              else -> Unit
            }
            event.changes.forEach { if (event.type != androidx.compose.ui.input.pointer.PointerEventType.Release) it.consume() }
          }
        }
      }
  ) {
    Canvas(Modifier.fillMaxSize()) {
      fun drawStroke(points: List<Float>) {
        if (points.size < 4) return
        val path = Path()
        for (i in points.indices step 2) {
          val x = points[i] * size.width
          val y = points[i + 1] * size.height
          if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(path, Accent.copy(alpha = 0.45f), style = Stroke(width = 16f))
      }
      strokes.forEach { drawStroke(it.points) }
      drawStroke(live)
    }
    if (strokes.isEmpty() && live.isEmpty()) {
      Text(
        "Drag here to paint the area to retouch",
        color = TextSecondary, fontSize = 10.sp,
        modifier = Modifier.align(Alignment.Center).padding(8.dp),
      )
    }
  }
}

