package com.example.ui.components

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PersonRemove
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.engine.ai.cutout.BgRemoveCodec
import com.example.engine.ai.cutout.BgRemoveParams
import com.example.engine.ai.cutout.CutoutBrushTool
import com.example.engine.ai.cutout.CutoutStatus
import com.example.engine.ai.cutout.SubjectCutoutRegistry
import com.example.ui.StudioViewModel
import com.example.ui.theme.*
import kotlinx.coroutines.launch

/**
 * Remove Background panel: the on-device AI cutout, its matte refinement and everything that is
 * drawn behind the extracted subject.
 *
 * Every control here writes ONE value of [BgRemoveParams] through
 * [StudioViewModel.setBackgroundRemoval], which stores it on the clip (so it saves, undoes, redoes
 * and exports with the timeline) and the GPU compositor reads it back through
 * [SubjectCutoutRegistry]. The preview and the export run the same cutout pass, so what the panel
 * shows is what the encoder writes - no panel-only effect, no one-frame replacement bitmap.
 *
 * The matte controls (cut point, feather, expand/contract, hair recovery, edge decontamination) are
 * shader inputs of that pass; the background controls choose what is composited behind the subject
 * (transparent / blurred original / colour / gradient / imported image / imported video) and how
 * that picture is placed (fit, zoom, position, rotation, opacity).
 */
@Composable
fun AiMattingToolPanel(
  viewModel: StudioViewModel,
  modifier: Modifier = Modifier,
  onClose: () -> Unit = {}
) {
  val timeline by viewModel.timelineEngine.timeline.collectAsState()
  val selectedIds by viewModel.timelineEngine.selectedClipIds.collectAsState()
  val selectedElement by viewModel.timelineEngine.selectedElement.collectAsState()
  val status by SubjectCutoutRegistry.status.collectAsState()
  val statusDetail by SubjectCutoutRegistry.statusDetail.collectAsState()
  val progress by SubjectCutoutRegistry.progress.collectAsState()

  val context = LocalContext.current
  val scope = rememberCoroutineScope()

  val cutClip = remember(timeline, selectedIds, selectedElement) { viewModel.getSelectedCutoutClip() }
  val isMainTrackClip = remember(timeline, cutClip?.id) { timeline.videoClips.any { it.id == cutClip?.id } }

  Column(
    modifier = modifier
      .fillMaxWidth()
      .background(StudioSurface)
      .padding(horizontal = 16.dp, vertical = 12.dp),
    verticalArrangement = Arrangement.spacedBy(10.dp)
  ) {
    // Header
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically
    ) {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(Icons.Default.PersonRemove, contentDescription = null, tint = StudioPrimary)
        Text(
          text = "Remove Background",
          style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold, color = TextPrimary)
        )
      }
      IconButton(onClick = onClose, modifier = Modifier.testTag("bg_remove_close")) {
        Icon(Icons.Default.Close, contentDescription = "Close", tint = TextSecondary)
      }
    }

    if (cutClip == null) {
      Text(
        "Select a video or photo clip on the timeline to remove its background.",
        fontSize = 12.sp,
        color = TextSecondary
      )
      return@Column
    }

    val enabled = cutClip.isBackgroundRemoved
    val params = remember(cutClip.bgRemove) { BgRemoveCodec.decode(cutClip.bgRemove) }
    val push: (Boolean, BgRemoveParams) -> Unit = { on, p -> viewModel.setBackgroundRemoval(cutClip.id, on, p) }

    // Media picker for an imported background image / video. The picked file is PERSISTED
    // (MediaPersistenceManager) so the reference in the project stays valid after a reboot.
    var pendingPickIsVideo by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(
      contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
      if (uri != null) {
        scope.launch {
          val persistentPath = runCatching {
            com.example.engine.media.MediaPersistenceManager.persistMedia(
              context = context,
              sourceUriString = uri.toString(),
              suggestedName = "Background"
            )
          }.getOrNull()
          val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull()
          val isVideo = pendingPickIsVideo || mime?.startsWith("video") == true
          if (persistentPath != null) {
            push(
              true,
              params.copy(
                bgUri = persistentPath,
                mode = if (isVideo) BgRemoveParams.MODE_VIDEO else BgRemoveParams.MODE_IMAGE
              )
            )
          }
        }
      }
    }

    Column(
      modifier = Modifier
        .fillMaxWidth()
        .verticalScroll(rememberScrollState())
        .testTag("bg_remove_panel_body"),
      verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
      // ---- main switch -------------------------------------------------------------------
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .clip(RoundedCornerShape(12.dp))
          .background(StudioSurfaceVariant)
          .padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
      ) {
        Column(modifier = Modifier.weight(1f)) {
          Text("Remove background", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
          Text("On-device AI, no green screen needed", fontSize = 11.sp, color = TextSecondary)
        }
        Switch(
          checked = enabled,
          onCheckedChange = { on -> push(on, params) },
          modifier = Modifier.testTag("bg_remove_switch"),
          colors = SwitchDefaults.colors(checkedThumbColor = StudioPrimary)
        )
      }

      if (!enabled) {
        // One tap: automatic removal with the neutral defaults (AUTO method, detected key colour).
        Button(
          onClick = { viewModel.autoRemoveBackground(cutClip.id) },
          colors = ButtonDefaults.buttonColors(containerColor = StudioPrimary, contentColor = Color.Black),
          shape = RoundedCornerShape(8.dp),
          modifier = Modifier.fillMaxWidth().height(38.dp).testTag("bg_remove_auto")
        ) {
          Text("Auto remove background", fontWeight = FontWeight.Bold, fontSize = 12.sp)
        }
      }

      if (enabled) {
        // ---- real processing state ------------------------------------------------------
        when (status) {
          CutoutStatus.WORKING -> Column(Modifier.fillMaxWidth()) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = StudioPrimary)
            val p = progress?.takeIf { it.clipId == cutClip.id }
            Text(
              if (p != null) {
                "Analysing frames - ${p.masksAnalysed} mask(s) computed, ${p.cacheHits} reused"
              } else {
                "Analysing frames on this device..."
              },
              fontSize = 10.5.sp,
              color = TextSecondary,
              modifier = Modifier.padding(top = 4.dp)
            )
          }
          CutoutStatus.UNAVAILABLE -> Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
          ) {
            Text(
              // The real reason the model could not run (missing model, timeout, unsupported
              // media), never a generic "something went wrong".
              statusDetail
                ?: "The on-device subject model could not run on this device. Retry once it is available.",
              fontSize = 11.sp,
              color = TextSecondary,
              modifier = Modifier.weight(1f)
            )
            TextButton(onClick = { viewModel.retryBackgroundRemoval() }) { Text("Retry") }
          }
          CutoutStatus.IDLE -> {}
        }

        // ---- how the foreground is found ------------------------------------------------
        SectionLabel("Subject type")
        Row(
          modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .testTag("bg_method_row"),
          horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
          BgChoiceChip("Auto", params.method == BgRemoveParams.METHOD_AUTO, "bg_method_auto") {
            push(true, params.copy(method = BgRemoveParams.METHOD_AUTO))
          }
          BgChoiceChip(
            "Human / object",
            params.method == BgRemoveParams.METHOD_SUBJECT,
            "bg_method_subject"
          ) { push(true, params.copy(method = BgRemoveParams.METHOD_SUBJECT)) }
          BgChoiceChip(
            "Colour background",
            params.method == BgRemoveParams.METHOD_COLOUR,
            "bg_method_colour"
          ) {
            val next = params.copy(method = BgRemoveParams.METHOD_COLOUR)
            push(true, next)
            viewModel.ensureKeyColour(cutClip, next)
          }
        }
        Text(
          when (params.method) {
            BgRemoveParams.METHOD_SUBJECT ->
              "On-device subject segmentation: people, pets, products, furniture, vehicles."
            BgRemoveParams.METHOD_COLOUR ->
              "Keys the picture against a background colour: plain white / black / green / blue, " +
                "graphics, logos, icons and type."
            else ->
              "Automatic: the on-device subject segmenter, with a colour key where no model can run."
          },
          fontSize = 10.5.sp,
          color = TextSecondary
        )

        if (params.method == BgRemoveParams.METHOD_COLOUR) {
          ColourRow("Key", params.keyColor, "bg_key_colour") {
            push(true, params.copy(keyColor = it))
          }
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
          ) {
            TextButton(
              onClick = { viewModel.ensureKeyColour(cutClip, params.copy(keyColor = 0)) },
              modifier = Modifier.testTag("bg_key_auto")
            ) { Text("Detect from image", fontSize = 11.sp) }
            Text(
              if (params.keyColor == 0) "auto" else "#%06X".format(params.keyColor and 0xFFFFFF),
              fontSize = 11.sp,
              color = TextSecondary,
              modifier = Modifier.testTag("bg_key_value")
            )
          }
          var tolerance by remember(cutClip.id, params.keyTolerance) { mutableStateOf(params.keyTolerance) }
          CutoutSlider("Key tolerance", tolerance, "bg_key_tolerance", hint = "How close to the key colour counts as background") {
            tolerance = it; push(true, params.copy(keyTolerance = it))
          }
          var keySoftness by remember(cutClip.id, params.keySoftness) { mutableStateOf(params.keySoftness) }
          CutoutSlider("Key softness", keySoftness, "bg_key_softness", hint = "Anti-aliasing of the cut edge") {
            keySoftness = it; push(true, params.copy(keySoftness = it))
          }
        }

        // ---- matte refinement -----------------------------------------------------------
        SectionLabel("Edge refinement")
        var strength by remember(cutClip.id, params.strength) { mutableStateOf(params.strength) }
        CutoutSlider(
          "Cut point", strength, "bg_cut_point",
          hint = "Higher removes more of the uncertain edge"
        ) { strength = it; push(true, params.copy(strength = it)) }

        var softness by remember(cutClip.id, params.softness) { mutableStateOf(params.softness) }
        CutoutSlider("Feather", softness, "bg_feather", hint = "Softness of the cut line") {
          softness = it; push(true, params.copy(softness = it))
        }

        var expand by remember(cutClip.id, params.expand) { mutableStateOf(params.expand) }
        SignedCutoutSlider("Expand / contract", expand, "bg_expand") {
          expand = it; push(true, params.copy(expand = it))
        }

        var hair by remember(cutClip.id, params.hair) { mutableStateOf(params.hair) }
        CutoutSlider("Hair detail", hair, "bg_hair", hint = "Keeps thin strands and fingers") {
          hair = it; push(true, params.copy(hair = it))
        }

        var decon by remember(cutClip.id, params.decontaminate) { mutableStateOf(params.decontaminate) }
        CutoutSlider("Edge decontamination", decon, "bg_decontaminate", hint = "Removes the old background's coloured fringe") {
          decon = it; push(true, params.copy(decontaminate = it))
        }

        // ---- brush corrections (restore / erase) -----------------------------------------
        SectionLabel("Brush corrections")
        val brushTool by viewModel.cutoutBrushTool.collectAsState()
        Row(
          modifier = Modifier.fillMaxWidth().testTag("bg_brush_modes"),
          horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
          BgChoiceChip("Off", brushTool.mode == CutoutBrushTool.MODE_OFF, "bg_brush_off") {
            viewModel.setCutoutBrushTool(CutoutBrushTool(CutoutBrushTool.MODE_OFF, brushTool.radius))
          }
          BgChoiceChip("Restore", brushTool.mode == CutoutBrushTool.MODE_RESTORE, "bg_brush_restore") {
            viewModel.setCutoutBrushTool(brushTool.copy(mode = CutoutBrushTool.MODE_RESTORE))
          }
          BgChoiceChip("Erase", brushTool.mode == CutoutBrushTool.MODE_ERASE, "bg_brush_erase") {
            viewModel.setCutoutBrushTool(brushTool.copy(mode = CutoutBrushTool.MODE_ERASE))
          }
        }
        if (brushTool.isArmed) {
          Text(
            if (brushTool.mode == CutoutBrushTool.MODE_ERASE) {
              "Paint on the preview to remove parts the model kept."
            } else {
              "Paint on the preview to bring back parts the model removed."
            },
            fontSize = 11.sp,
            color = StudioPrimary
          )
          var brushSize by remember(cutClip.id, brushTool.radius) { mutableStateOf(brushTool.radius) }
          ScaledCutoutSlider("Brush size", brushSize, 0.01f..0.2f, "bg_brush_size") {
            brushSize = it
            viewModel.setCutoutBrushTool(brushTool.copy(radius = it))
          }
        }
        var hardness by remember(cutClip.id, params.brushHardness) { mutableStateOf(params.brushHardness) }
        CutoutSlider("Brush hardness", hardness, "bg_brush_hardness") {
          hardness = it; push(true, params.copy(brushHardness = it))
        }
        var brushOpacity by remember(cutClip.id, params.brushOpacity) { mutableStateOf(params.brushOpacity) }
        CutoutSlider("Brush strength", brushOpacity, "bg_brush_strength") {
          brushOpacity = it; push(true, params.copy(brushOpacity = it))
        }
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(8.dp),
          verticalAlignment = Alignment.CenterVertically
        ) {
          Text(
            "${params.brush.size} stroke(s): " +
              "${params.brush.count { it.erase }} erase, ${params.brush.count { !it.erase }} restore",
            fontSize = 11.sp,
            color = TextSecondary,
            modifier = Modifier.weight(1f).testTag("bg_brush_count")
          )
          TextButton(
            onClick = { viewModel.undoCutoutBrushStroke(cutClip.id) },
            enabled = params.brush.isNotEmpty(),
            modifier = Modifier.testTag("bg_brush_undo")
          ) { Text("Undo", fontSize = 11.sp) }
          TextButton(
            onClick = { viewModel.clearCutoutBrush(cutClip.id) },
            enabled = params.brush.isNotEmpty(),
            modifier = Modifier.testTag("bg_brush_clear")
          ) { Text("Clear", fontSize = 11.sp) }
        }

        // ---- background -----------------------------------------------------------------
        SectionLabel("Background")
        Row(
          modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .testTag("bg_mode_row"),
          horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
          BgRemoveParams.MODES.forEach { mode ->
            val selected = params.mode == mode
            BgChoiceChip(
              label = modeLabel(mode),
              selected = selected,
              onClick = {
                if (BgRemoveParams.needsMedia(mode) && params.bgUri.isNullOrBlank()) {
                  // Picking a media mode without media opens the picker straight away: a chip that
                  // only highlighted itself would be a dead control.
                  pendingPickIsVideo = mode == BgRemoveParams.MODE_VIDEO
                  picker.launch(
                    PickVisualMediaRequest(
                      if (pendingPickIsVideo) ActivityResultContracts.PickVisualMedia.VideoOnly
                      else ActivityResultContracts.PickVisualMedia.ImageOnly
                    )
                  )
                } else {
                  push(true, params.copy(mode = mode))
                }
              }
            )
          }
        }

        when (params.mode) {
          BgRemoveParams.MODE_COLOR -> {
            ColourRow("Colour", params.bgColor, "bg_colour") { push(true, params.copy(bgColor = it)) }
          }
          BgRemoveParams.MODE_GRADIENT -> {
            // "Start" / "End" rather than top / bottom: the ramp is defined in the render space, which
            // the encoder flip mirrors - the two endpoint colours are what the user actually picks.
            ColourRow("Start", params.bgColor, "bg_gradient_start") { push(true, params.copy(bgColor = it)) }
            ColourRow("End", params.bgColor2, "bg_gradient_end") { push(true, params.copy(bgColor2 = it)) }
          }
          BgRemoveParams.MODE_BLUR -> {
            var blur by remember(cutClip.id, params.blurAmount) { mutableStateOf(params.blurAmount) }
            CutoutSlider("Blur strength", blur, "bg_blur") { blur = it; push(true, params.copy(blurAmount = it)) }
          }
          BgRemoveParams.MODE_IMAGE, BgRemoveParams.MODE_VIDEO -> {
            val isVideo = params.mode == BgRemoveParams.MODE_VIDEO
            Button(
              onClick = {
                pendingPickIsVideo = isVideo
                picker.launch(
                  PickVisualMediaRequest(
                    if (isVideo) ActivityResultContracts.PickVisualMedia.VideoOnly
                    else ActivityResultContracts.PickVisualMedia.ImageOnly
                  )
                )
              },
              colors = ButtonDefaults.buttonColors(containerColor = StudioPrimary, contentColor = Color.Black),
              shape = RoundedCornerShape(8.dp),
              modifier = Modifier.fillMaxWidth().height(38.dp).testTag("bg_pick_media")
            ) {
              Icon(Icons.Default.Upload, contentDescription = null, modifier = Modifier.size(16.dp))
              Spacer(modifier = Modifier.width(6.dp))
              Text(
                text = if (params.bgUri.isNullOrBlank()) {
                  "Pick background ${if (isVideo) "video" else "image"}"
                } else {
                  "Change background ${if (isVideo) "video" else "image"}"
                },
                fontWeight = FontWeight.Bold, fontSize = 12.sp
              )
            }
            if (!params.bgUri.isNullOrBlank()) {
              Text(
                "✓ ${params.bgUri!!.substringAfterLast("/")}",
                color = StudioPrimary, fontSize = 11.sp
              )
              // Placement of the imported picture.
              Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
              ) {
                listOf(
                  BgRemoveParams.FIT_COVER to "Cover",
                  BgRemoveParams.FIT_CONTAIN to "Contain",
                  BgRemoveParams.FIT_STRETCH to "Stretch",
                ).forEach { (fit, label) ->
                  BgChoiceChip(label, params.bgFit == fit, "bg_fit_$fit") { push(true, params.copy(bgFit = fit)) }
                }
              }
              var opacity by remember(cutClip.id, params.bgOpacity) { mutableStateOf(params.bgOpacity) }
              CutoutSlider("Background opacity", opacity, "bg_opacity") {
                opacity = it; push(true, params.copy(bgOpacity = it))
              }
              var scale by remember(cutClip.id, params.bgScale) { mutableStateOf(params.bgScale) }
              ScaledCutoutSlider("Background zoom", scale, 0.2f..4f, "bg_scale") {
                scale = it; push(true, params.copy(bgScale = it))
              }
              var offX by remember(cutClip.id, params.bgOffsetX) { mutableStateOf(params.bgOffsetX) }
              SignedCutoutSlider("Background X", offX, "bg_offset_x") {
                offX = it; push(true, params.copy(bgOffsetX = it))
              }
              var offY by remember(cutClip.id, params.bgOffsetY) { mutableStateOf(params.bgOffsetY) }
              SignedCutoutSlider("Background Y", offY, "bg_offset_y") {
                offY = it; push(true, params.copy(bgOffsetY = it))
              }
              var rotation by remember(cutClip.id, params.bgRotation) { mutableStateOf(params.bgRotation) }
              ScaledCutoutSlider("Background rotation", rotation, -180f..180f, "bg_rotation") {
                rotation = it; push(true, params.copy(bgRotation = it))
              }
            }
          }
          else -> {}
        }

        when {
          params.mode == BgRemoveParams.MODE_TRANSPARENT && isMainTrackClip ->
            Text(
              "Transparent: the removed area reveals the project canvas colour, exactly as it is in " +
                "the exported video. Pick a colour, gradient, image, video or blur to draw something " +
                "else there instead.",
              fontSize = 11.sp,
              color = TextSecondary
            )
          params.mode == BgRemoveParams.MODE_TRANSPARENT ->
            Text(
              "Transparent: the layer below this clip - or the project canvas - shows through the removed area.",
              fontSize = 11.sp,
              color = TextSecondary
            )
        }

        // ---- reset / reprocess ----------------------------------------------------------
        Row(
          modifier = Modifier.fillMaxWidth().testTag("bg_reset_row"),
          horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
          TextButton(
            onClick = { viewModel.reprocessBackgroundRemoval(cutClip.id) },
            modifier = Modifier.testTag("bg_reprocess")
          ) { Text("Reprocess", fontSize = 11.sp) }
          TextButton(
            onClick = { viewModel.resetBackgroundRemoval(cutClip.id) },
            modifier = Modifier.testTag("bg_reset")
          ) { Text("Reset to original", fontSize = 11.sp) }
        }
      }
    }
  }
}

private fun modeLabel(mode: Int): String = when (mode) {
  BgRemoveParams.MODE_TRANSPARENT -> "Transparent"
  BgRemoveParams.MODE_BLUR -> "Blur"
  BgRemoveParams.MODE_COLOR -> "Colour"
  BgRemoveParams.MODE_GRADIENT -> "Gradient"
  BgRemoveParams.MODE_IMAGE -> "Image"
  else -> "Video"
}

@Composable
private fun SectionLabel(text: String) {
  Text(
    text,
    fontSize = 11.sp,
    color = TextSecondary,
    fontWeight = FontWeight.Bold,
    modifier = Modifier.padding(top = 2.dp)
  )
}

@Composable
private fun CutoutSlider(
  label: String,
  value: Float,
  tag: String,
  hint: String? = null,
  onChange: (Float) -> Unit
) {
  Column(modifier = Modifier.fillMaxWidth()) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
      Text(label, fontSize = 12.sp, color = TextSecondary)
      Text("${(value * 100).toInt()}%", fontSize = 12.sp, color = TextSecondary)
    }
    Slider(
      value = value,
      onValueChange = onChange,
      valueRange = 0f..1f,
      modifier = Modifier.testTag(tag),
      colors = SliderDefaults.colors(thumbColor = StudioPrimary, activeTrackColor = StudioPrimary)
    )
    if (hint != null) Text(hint, fontSize = 10.sp, color = TextSecondary.copy(alpha = 0.75f))
  }
}

/** -1..1 control shown as a centred slider (contract on the left, expand on the right). */
@Composable
private fun SignedCutoutSlider(label: String, value: Float, tag: String, onChange: (Float) -> Unit) {
  Column(modifier = Modifier.fillMaxWidth()) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
      Text(label, fontSize = 12.sp, color = TextSecondary)
      Text(
        if (value >= 0f) "+${(value * 100).toInt()}" else "${(value * 100).toInt()}",
        fontSize = 12.sp, color = TextSecondary
      )
    }
    Slider(
      value = value,
      onValueChange = onChange,
      valueRange = -1f..1f,
      modifier = Modifier.testTag(tag),
      colors = SliderDefaults.colors(thumbColor = StudioPrimary, activeTrackColor = StudioPrimary)
    )
  }
}

/** A control on its own range (zoom, rotation) with a readable readout. */
@Composable
private fun ScaledCutoutSlider(
  label: String,
  value: Float,
  range: ClosedFloatingPointRange<Float>,
  tag: String,
  onChange: (Float) -> Unit
) {
  Column(modifier = Modifier.fillMaxWidth()) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
      Text(label, fontSize = 12.sp, color = TextSecondary)
      Text(
        if (range.endInclusive > 10f) "${value.toInt()}°" else "${(value * 100).toInt()}%",
        fontSize = 12.sp, color = TextSecondary
      )
    }
    Slider(
      value = value.coerceIn(range.start, range.endInclusive),
      onValueChange = onChange,
      valueRange = range,
      modifier = Modifier.testTag(tag),
      colors = SliderDefaults.colors(thumbColor = StudioPrimary, activeTrackColor = StudioPrimary)
    )
  }
}

/** A row of real colour choices: the selected one is written into the clip's params. */
@Composable
private fun ColourRow(label: String, current: Int, tag: String, onPick: (Int) -> Unit) {
  Row(
    modifier = Modifier.fillMaxWidth(),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(8.dp)
  ) {
    Text(label, fontSize = 12.sp, color = TextSecondary, modifier = Modifier.width(52.dp))
    Row(
      modifier = Modifier.horizontalScroll(rememberScrollState()).testTag(tag),
      horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      BG_PALETTE.forEach { (argb, name) ->
        val selected = current == argb
        Box(
          modifier = Modifier
            .size(26.dp)
            .clip(CircleShape)
            .background(Color(argb))
            .border(
              width = if (selected) 2.dp else 1.dp,
              color = if (selected) StudioPrimary else TextSecondary.copy(alpha = 0.4f),
              shape = CircleShape
            )
            .clickable { onPick(argb) }
            .testTag("${tag}_$name")
        )
      }
    }
  }
}

/** Background colours offered by the panel (all real: the pick writes bgColor / bgColor2). */
private val BG_PALETTE: List<Pair<Int, String>> = listOf(
  0xFF000000.toInt() to "black",
  0xFFFFFFFF.toInt() to "white",
  0xFF101820.toInt() to "night",
  0xFF00B140.toInt() to "green",
  0xFF1E3A8A.toInt() to "navy",
  0xFF7C3AED.toInt() to "violet",
  0xFFEF4444.toInt() to "coral",
  0xFFF59E0B.toInt() to "amber",
  0xFF14B8A6.toInt() to "teal",
  0xFFF8FAFC.toInt() to "cloud",
)

@Composable
private fun BgChoiceChip(
  label: String,
  selected: Boolean,
  tag: String = "bg_chip_$label",
  onClick: () -> Unit
) {
  val borderColor = if (selected) StudioPrimary else TextSecondary.copy(alpha = 0.35f)
  Row(
    modifier = Modifier
      .clip(RoundedCornerShape(50))
      .border(1.dp, borderColor, RoundedCornerShape(50))
      .background(if (selected) StudioPrimary.copy(alpha = 0.15f) else Color.Transparent)
      .clickable(onClick = onClick)
      .testTag(tag)
      .padding(horizontal = 12.dp, vertical = 7.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(6.dp)
  ) {
    Text(
      label,
      fontSize = 12.sp,
      color = if (selected) TextPrimary else TextSecondary,
      fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal
    )
  }
}
