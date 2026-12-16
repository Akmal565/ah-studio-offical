package com.example.ui.components.export

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.media.MediaFormat
import com.example.domain.model.Resolution
import com.example.engine.export.ExportDimensionResolver
import com.example.engine.export.ExportState
import com.example.engine.export.ExportSurfaceSize
import com.example.engine.export.ProfessionalCodecCapabilities
import com.example.ui.StudioViewModel
import com.example.ui.components.formatDurationShort
import com.example.ui.theme.StudioBorder
import com.example.ui.theme.StudioSurfaceVariant
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import java.util.Locale

/**
 * The Export Settings bottom sheet (export redesign, spec section 4).
 *
 * A ~50%-screen-height sheet with rounded upper corners that opens when the editor's Export
 * button is tapped and hosts: the horizontally-scrollable resolution row, the frame-rate row
 * (24 / 30 / 60 / 120 FPS), the 1-50 Mbps bitrate slider with its numeric readout, the real
 * estimated-size / duration summary, and the full-width blue Export Now button.
 *
 * Everything functional here rides the EXISTING export pipeline:
 *  - the selections live on [StudioViewModel] (single source of truth; reopening the sheet
 *    during the same editing session restores the last selections),
 *  - Export Now builds [com.example.engine.export.ExportConfig] through
 *    [StudioViewModel.buildExportConfigFromSheet] (quality = CUSTOM + concrete Kbps, codec AUTO)
 *    and calls [StudioViewModel.startExport] — the same `ProfessionalExportEngine` /
 *    `AsyncFramePipelineEngine` chain the old settings page used, with the re-entrancy guard,
 *    preview suspension and gallery save intact,
 *  - progress is NOT shown here: [FloatingExportProgressOverlay] renders over the editor the
 *    moment the export starts. Device-encoder capability validation stays where it already is
 *    (the export planner degrades unsupported size/fps and the overlay shows the real note).
 */
@Composable
fun ExportSettingsSheet(
  viewModel: StudioViewModel,
  visible: Boolean,
  onDismiss: () -> Unit,
  modifier: Modifier = Modifier
) {
  val timeline by viewModel.timelineEngine.timeline.collectAsState()
  val exportState by viewModel.videoExporter.exportState.collectAsState()

  val selectedResolution = viewModel.exportSheetResolution
  val selectedFps = viewModel.exportSheetFps
  val bitrateMbps = viewModel.exportSheetBitrateMbps

  val config = viewModel.buildExportConfigFromSheet()
  val estimatedBytes = androidx.compose.runtime.remember(config, timeline.totalDurationMs) {
    viewModel.videoExporter.calculateEstimatedSizeBytes(timeline.totalDurationMs, config)
  }
  val estimatedMb = String.format(Locale.US, "%.1f MB", estimatedBytes / (1024f * 1024f))
  val durationMs = timeline.totalDurationMs
  val exportBusy = exportState is ExportState.Rendering
  val canExport = durationMs > 0L && !exportBusy

  if (!visible) return

  Box(
    modifier = modifier
      .fillMaxSize()
      .testTag("export_settings_sheet_root")
  ) {
    // Scrim: dismisses the sheet, exactly like the X button.
    Box(
      modifier = Modifier
        .fillMaxSize()
        .background(Color(0xB3000000))
        .clickable(
          interactionSource = androidx.compose.foundation.interaction.MutableInteractionSource(),
          indication = null,
          onClickLabel = "Dismiss export settings",
          onClick = onDismiss
        )
    )

    // The sheet itself: full width, ~50% of the available height, rounded upper corners.
    Surface(
      modifier = Modifier
        .align(Alignment.BottomCenter)
        .fillMaxWidth()
        .fillMaxHeight(0.5f)
        .testTag("export_settings_sheet"),
      shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
      color = Color(0xFF101828),
      border = androidx.compose.foundation.BorderStroke(1.dp, StudioBorder)
    ) {
      Column(
        modifier = Modifier
          .fillMaxSize()
          .navigationBarsPadding()
      ) {
        // ---- Header: close left, centered title ------------------------------------------------
        Box(
          modifier = Modifier
            .fillMaxWidth()
            .height(52.dp)
        ) {
          IconButton(
            onClick = onDismiss,
            modifier = Modifier
              .align(Alignment.CenterStart)
              .padding(start = 6.dp)
              .size(40.dp)
              .testTag("export_sheet_close_btn")
          ) {
            Icon(
              Icons.Default.Close,
              contentDescription = "Close export settings",
              tint = TextSecondary,
              modifier = Modifier.size(20.dp)
            )
          }
          Text(
            text = "Export Settings",
            color = TextPrimary,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            modifier = Modifier.align(Alignment.Center)
          )
        }

        // ---- Scrollable settings body -----------------------------------------------------------
        Column(
          modifier = Modifier
            .weight(1f)
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
          verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
          SectionLabel("Resolution")

          // Horizontally scrollable resolution row (spec 4A). One selection; writes through the
          // ViewModel so reopening the sheet restores it.
          LazyRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
              .fillMaxWidth()
              .testTag("export_resolution_row")
          ) {
            items(ExportSheetSpec.RESOLUTION_OPTIONS) { res ->
              val selected = selectedResolution == res
              SheetChip(
                label = ExportSheetSpec.resolutionChipLabel(res),
                selected = selected,
                accent = Color(0xFF2563EB),
                onClick = { viewModel.setExportSheetResolution(res) },
                testTag = "export_resolution_${res.name}_btn"
              )
            }
          }

          // EX-09: the chips name the QUALITY tier ("1080p FHD"), but what the pipeline really
          // encodes is the codec the Auto profile resolves to on THIS device and the 16-pixel
          // aligned plan size (e.g. 1080 -> 1088) the surface encoder requires. Stating both here
          // is the honest, minimal correction - the label no longer implies the file carries the
          // chip's nominal dimensions, and the Auto codec choice is visible instead of hidden.
          val resolvedSize = androidx.compose.runtime.remember(selectedResolution, timeline.aspectRatio) {
            ExportDimensionResolver.resolve(selectedResolution, timeline.aspectRatio)
          }
          val codedSize = androidx.compose.runtime.remember(resolvedSize) {
            ExportSurfaceSize.align(resolvedSize.first, resolvedSize.second)
          }
          val resolvedCodecMime = androidx.compose.runtime.remember(config, resolvedSize) {
            ProfessionalCodecCapabilities.inspect(config, resolvedSize).effectiveMime
          }
          Text(
            text = "Encodes as ${codecLabelFor(resolvedCodecMime)} at " +
              "${codedSize.first}×${codedSize.second}" +
              (if (codedSize != resolvedSize) " (16-px encoder alignment)" else ""),
            color = TextSecondary,
            fontSize = 10.sp,
            modifier = Modifier.testTag("export_resolved_encoding_note")
          )

          SectionLabel("Frame Rate")

          Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
              .fillMaxWidth()
              .horizontalScroll(rememberScrollState())
          ) {
            ExportSheetSpec.FPS_OPTIONS.forEach { fps ->
              val selected = selectedFps == fps
              SheetChip(
                label = ExportSheetSpec.fpsChipLabel(fps),
                selected = selected,
                accent = Color(0xFF7C3AED),
                onClick = { viewModel.setExportSheetFps(fps) },
                testTag = "export_fps_${fps.name}_btn",
                modifier = Modifier.weight(1f, fill = false)
              )
            }
          }

          SectionLabel("Bitrate")

          Column {
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.SpaceBetween,
              verticalAlignment = Alignment.CenterVertically
            ) {
              Text(
                "Quality",
                color = TextSecondary,
                fontSize = 11.sp
              )
              Text(
                "$bitrateMbps Mbps",
                color = Color(0xFF60A5FA),
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.testTag("export_bitrate_value")
              )
            }
            Spacer(Modifier.height(4.dp))
            Slider(
              value = bitrateMbps.toFloat(),
              onValueChange = { viewModel.setExportSheetBitrateMbps(it.toInt()) },
              valueRange = ExportSheetSpec.MIN_BITRATE_MBPS.toFloat()..
                ExportSheetSpec.MAX_BITRATE_MBPS.toFloat(),
              steps = ExportSheetSpec.MAX_BITRATE_MBPS - ExportSheetSpec.MIN_BITRATE_MBPS - 1,
              colors = SliderDefaults.colors(
                thumbColor = Color(0xFF2563EB),
                activeTrackColor = Color(0xFF2563EB),
                inactiveTrackColor = StudioSurfaceVariant
              ),
              modifier = Modifier
                .fillMaxWidth()
                .testTag("export_bitrate_slider")
            )
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.SpaceBetween
            ) {
              Text("${ExportSheetSpec.MIN_BITRATE_MBPS} Mbps", color = TextSecondary, fontSize = 10.sp)
              Text("${ExportSheetSpec.MAX_BITRATE_MBPS} Mbps", color = TextSecondary, fontSize = 10.sp)
            }
          }

          HorizontalDivider()

          // ---- Summary: real estimate from the existing estimator --------------------------------
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
          ) {
            Column {
              Text("Estimated File Size", color = TextSecondary, fontSize = 11.sp)
              Text(
                estimatedMb,
                color = Color(0xFF60A5FA),
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.testTag("export_estimated_size")
              )
            }
            Column(horizontalAlignment = Alignment.End) {
              Text("Total Duration", color = TextSecondary, fontSize = 11.sp)
              Text(
                formatDurationShort(durationMs),
                color = TextPrimary,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.testTag("export_total_duration")
              )
            }
          }
        }

        // ---- Export Now -----------------------------------------------------------------------
        androidx.compose.material3.Button(
          onClick = {
            com.example.diagnostics.CrashReport.breadcrumb("export_sheet: export now clicked")
            // Spec order: validate -> build the real config -> dismiss the sheet -> start the
            // existing pipeline (startExport pauses the timeline, suspends the preview, guards
            // re-entrancy, saves to gallery and publishes progress to the floating overlay).
            onDismiss()
            viewModel.startExport(config)
          },
          enabled = canExport,
          colors = androidx.compose.material3.ButtonDefaults.buttonColors(
            containerColor = Color(0xFF2563EB),
            contentColor = Color.White,
            disabledContainerColor = Color(0xFF1F2A3C),
            disabledContentColor = Color(0xFF64748B)
          ),
          shape = RoundedCornerShape(14.dp),
          modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .height(52.dp)
            .testTag("export_now_button")
        ) {
          Text(
            text = if (exportBusy) "Export Running…" else "Export Now",
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold
          )
        }
      }
    }
  }
}

@Composable
private fun SectionLabel(text: String) {
  Text(
    text = text,
    color = TextSecondary,
    fontSize = 11.sp,
    fontWeight = FontWeight.Bold
  )
}

/** EX-09: friendly label for the video mime the encoder planner actually resolves (null = none). */
private fun codecLabelFor(mime: String?): String = when (mime) {
  MediaFormat.MIMETYPE_VIDEO_HEVC -> "H.265 (HEVC)"
  MediaFormat.MIMETYPE_VIDEO_AVC -> "H.264 (AVC)"
  MediaFormat.MIMETYPE_VIDEO_VP9 -> "VP9 (WebM)"
  null -> "no supported codec"
  else -> mime
}

/** One selectable option chip of the sheet (resolution / frame-rate rows). */
@Composable
private fun SheetChip(
  label: String,
  selected: Boolean,
  accent: Color,
  onClick: () -> Unit,
  testTag: String,
  modifier: Modifier = Modifier
) {
  Surface(
    shape = RoundedCornerShape(12.dp),
    color = if (selected) accent.copy(alpha = 0.20f) else StudioSurfaceVariant,
    border = androidx.compose.foundation.BorderStroke(
      width = if (selected) 1.5.dp else 1.dp,
      color = if (selected) accent else StudioBorder
    ),
    modifier = modifier
      .clickable(onClick = onClick)
      .testTag(testTag)
  ) {
    Text(
      text = label,
      color = if (selected) accent else TextPrimary,
      fontSize = 12.sp,
      fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
      maxLines = 1,
      modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
    )
  }
}

@Composable
private fun HorizontalDivider() {
  Box(
    modifier = Modifier
      .fillMaxWidth()
      .height(1.dp)
      .background(StudioBorder)
  )
}
