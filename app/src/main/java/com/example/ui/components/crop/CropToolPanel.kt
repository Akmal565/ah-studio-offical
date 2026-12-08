package com.example.ui.components.crop

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FitScreen
import androidx.compose.material.icons.filled.Flip
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.domain.model.CropCanvasMode
import com.example.domain.model.CropGeometry
import com.example.domain.model.CropPreset
import com.example.domain.model.CropSettings
import com.example.domain.model.TrackType
import com.example.domain.model.VideoClip
import com.example.engine.crop.CropDraftRegistry
import com.example.engine.timeline.TimelineTrackLocks
import com.example.ui.StudioViewModel
import com.example.ui.theme.AmberAccent
import com.example.ui.theme.CyanAccent
import com.example.ui.theme.GreenAccent
import com.example.ui.theme.StudioBorder
import com.example.ui.theme.StudioSurface
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary

/**
 * Per-clip crop-window editor. The source-time Trim panel remains a separate tool and is never
 * mounted from this route. Gestures/preset changes are preview-only until Apply creates one
 * CROP_EDIT history entry.
 */
@Composable
fun CropToolPanel(
  viewModel: StudioViewModel,
  modifier: Modifier = Modifier,
  onClose: () -> Unit = { viewModel.setActiveToolbarTab(null) }
) {
  val timeline by viewModel.timelineEngine.timeline.collectAsState()
  val selectedElement by viewModel.timelineEngine.selectedElement.collectAsState()
  val selectedClipIds by viewModel.timelineEngine.selectedClipIds.collectAsState()
  val playheadMs by viewModel.timelineEngine.currentPositionMs.collectAsState()
  val activeProjectId by viewModel.activeProjectId.collectAsState()
  val draftVersion by CropDraftRegistry.version.collectAsState()
  val configuration = LocalConfiguration.current
  val context = LocalContext.current

  val targetClip = remember(timeline, selectedElement, selectedClipIds, playheadMs) {
    viewModel.getSelectedCropClip()
  }
  var workingCrop by remember(activeProjectId, targetClip?.id, targetClip?.crop) {
    mutableStateOf(
      targetClip?.let { (CropDraftRegistry.draftFor(it.id) ?: it.crop ?: CropSettings()).normalized() }
        ?: CropSettings()
    )
  }
  LaunchedEffect(draftVersion, targetClip?.id) {
    targetClip?.let { clip -> CropDraftRegistry.draftFor(clip.id)?.let { workingCrop = it.normalized() } }
  }

  // Never leave preview-only state behind when the tool is dismissed or its target changes.
  // While the tool is open, the preview renders the FULL source frame with the crop window drawn
  // on it (CropEditSession), so the frame the user drags on the video screen is the real window.
  DisposableEffect(activeProjectId, targetClip?.id) {
    targetClip?.let { viewModel.beginCropEditSession(it.id) }
    onDispose {
      targetClip?.let {
        viewModel.endCropEditSession()
        viewModel.cancelCropDraft(it.id)
      }
    }
  }

  if (targetClip == null) {
    Column(
      modifier = modifier
        .fillMaxWidth()
        .background(StudioSurface)
        .padding(18.dp)
        .testTag("crop_no_target"),
      verticalArrangement = Arrangement.spacedBy(10.dp),
      horizontalAlignment = Alignment.CenterHorizontally
    ) {
      Text("Select a video or photo clip to crop.", color = TextSecondary)
      OutlinedButton(onClick = onClose) { Text("Close") }
    }
    return
  }

  val clip = targetClip
  val (frameWidth, frameHeight) = cropFrameDimensions(clip)
  val deviceAspect = if (configuration.screenHeightDp > 0) {
    configuration.screenWidthDp.toFloat() / configuration.screenHeightDp.toFloat()
  } else CropPreset.FALLBACK_5_8_ASPECT
  val selectedPreset = CropPreset.byId(workingCrop.presetId) ?: CropPreset.CUSTOM
  val lockedAspect = selectedPreset.resolvedAspect(deviceAspect)
  val trackType = if (timeline.videoClips.any { it.id == clip.id }) TrackType.MAIN_VIDEO else TrackType.OVERLAY
  val locked = clip.isLocked || TimelineTrackLocks.isLocked(timeline, trackType, clip.trackIndex)
  val baselineCrop = clip.crop?.normalized() ?: CropSettings()
  val isDirty = workingCrop.normalized() != baselineCrop

  fun publish(next: CropSettings) {
    val normalized = next.normalized()
    workingCrop = normalized
    viewModel.updateCropDraft(clip.id, normalized)
  }

  Column(
    modifier = modifier
      .fillMaxWidth()
      .background(StudioSurface)
      .verticalScroll(rememberScrollState())
      .padding(horizontal = 14.dp, vertical = 9.dp)
      .testTag("crop_tool_panel"),
    verticalArrangement = Arrangement.spacedBy(8.dp)
  ) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically
    ) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Default.FitScreen, contentDescription = null, tint = CyanAccent, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Column {
          Text("Crop & Frame", color = TextPrimary, fontWeight = FontWeight.Bold, fontSize = 15.sp)
          Text(
            text = clip.name.ifBlank { if (clip.isVideo) "Video clip" else "Photo clip" } +
              if (locked) " · Locked" else "",
            color = if (locked) AmberAccent else TextSecondary,
            fontSize = 11.sp,
            maxLines = 1
          )
        }
      }
      IconButton(onClick = {
        viewModel.cancelCropDraft(clip.id)
        onClose()
      }, modifier = Modifier.testTag("crop_close")) {
        Icon(Icons.Default.Close, contentDescription = "Cancel crop", tint = TextSecondary)
      }
    }

    // The crop window itself is edited ON the video preview (CropPreviewFrameOverlay); this panel
    // only carries the settings. The old in-panel thumbnail editor was removed so the panel is a
    // compact settings sheet instead of a second, already-zoomed picture.
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically
    ) {
      Text("Aspect", color = TextSecondary, fontWeight = FontWeight.SemiBold, fontSize = 11.sp)
      Text("Drag frame, edge, or pinch on video preview", color = TextSecondary, fontSize = 10.sp)
    }
    Row(
      modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
      horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
      CropPreset.PANEL_ORDER.forEach { preset ->
        FilterChip(
          selected = selectedPreset == preset,
          onClick = {
            if (!locked) {
              publish(CropGeometry.applyPreset(workingCrop, frameWidth, frameHeight, preset, deviceAspect))
            }
          },
          label = { Text(preset.label, fontSize = 11.sp) },
          enabled = !locked,
          modifier = Modifier.testTag("crop_preset_${preset.id}")
        )
      }
    }

    Row(verticalAlignment = Alignment.CenterVertically) {
      Text("Rotate", color = TextSecondary, fontSize = 11.sp, modifier = Modifier.width(48.dp))
      Slider(
        value = workingCrop.rotationDegrees,
        onValueChange = { value ->
          if (!locked) {
            val next = CropGeometry.refitForRotation(
              crop = workingCrop,
              frameWidth = frameWidth,
              frameHeight = frameHeight,
              newRotationDegrees = value,
              aspect = lockedAspect,
              presetId = selectedPreset.id
            )
            publish(next)
          }
        },
        valueRange = -CropSettings.MAX_ROTATION..CropSettings.MAX_ROTATION,
        enabled = !locked,
        colors = SliderDefaults.colors(
          thumbColor = CyanAccent,
          activeTrackColor = CyanAccent,
          inactiveTrackColor = StudioBorder
        ),
        modifier = Modifier.weight(1f).testTag("crop_rotation_slider")
      )
      Text("${workingCrop.rotationDegrees.toInt()}°", color = CyanAccent, fontSize = 11.sp, modifier = Modifier.width(34.dp))
    }

    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(8.dp),
      verticalAlignment = Alignment.CenterVertically
    ) {
      OutlinedButton(
        onClick = { publish(workingCrop.copy(flipHorizontal = !workingCrop.flipHorizontal)) },
        enabled = !locked,
        modifier = Modifier.weight(1f).testTag("crop_flip_horizontal"),
        border = BorderStroke(1.dp, if (workingCrop.flipHorizontal) CyanAccent else StudioBorder),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = if (workingCrop.flipHorizontal) CyanAccent else TextPrimary),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 5.dp)
      ) {
        Icon(Icons.Default.Flip, contentDescription = null, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(5.dp))
        Text("Flip H", fontSize = 11.sp)
      }
      OutlinedButton(
        onClick = { publish(workingCrop.copy(flipVertical = !workingCrop.flipVertical)) },
        enabled = !locked,
        modifier = Modifier.weight(1f).testTag("crop_flip_vertical"),
        border = BorderStroke(1.dp, if (workingCrop.flipVertical) CyanAccent else StudioBorder),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = if (workingCrop.flipVertical) CyanAccent else TextPrimary),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 5.dp)
      ) {
        Icon(Icons.Default.Flip, contentDescription = null, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(5.dp))
        Text("Flip V", fontSize = 11.sp)
      }
      FilterChip(
        selected = workingCrop.canvasMode == CropCanvasMode.FIT,
        onClick = { if (!locked) publish(workingCrop.copy(canvasMode = CropCanvasMode.FIT)) },
        enabled = !locked,
        label = { Text("Fit", fontSize = 11.sp) },
        modifier = Modifier.testTag("crop_canvas_fit")
      )
      FilterChip(
        selected = workingCrop.canvasMode == CropCanvasMode.FILL,
        onClick = { if (!locked) publish(workingCrop.copy(canvasMode = CropCanvasMode.FILL)) },
        enabled = !locked,
        label = { Text("Fill", fontSize = 11.sp) },
        modifier = Modifier.testTag("crop_canvas_fill")
      )
    }

    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      OutlinedButton(
        onClick = { if (!locked) publish(CropSettings()) },
        enabled = !locked,
        modifier = Modifier.weight(1f).testTag("crop_original_button"),
        border = BorderStroke(1.dp, StudioBorder),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = TextPrimary),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 7.dp)
      ) {
        Icon(Icons.Default.Restore, contentDescription = null, modifier = Modifier.size(15.dp))
        Spacer(Modifier.width(5.dp))
        Text("Original", fontSize = 11.sp)
      }
      Button(
        onClick = {
          if (!viewModel.applyCropDraft(clip.id, workingCrop)) {
            android.widget.Toast.makeText(context, "This track is locked", android.widget.Toast.LENGTH_SHORT).show()
          }
        },
        enabled = !locked && isDirty,
        modifier = Modifier.weight(1f).testTag("crop_apply_button"),
        colors = ButtonDefaults.buttonColors(containerColor = GreenAccent, contentColor = Color.Black),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 7.dp)
      ) {
        Text("Apply", fontWeight = FontWeight.Bold, fontSize = 12.sp)
      }
    }
  }
}

private fun cropFrameDimensions(clip: VideoClip): Pair<Float, Float> {
  val width = clip.width.coerceAtLeast(1).toFloat()
  val height = clip.height.coerceAtLeast(1).toFloat()
  val rotation = ((clip.naturalRotation + clip.rotationDegrees) % 360 + 360) % 360
  return if (rotation % 180 != 0) height to width else width to height
}
