package com.example.ui.components.export

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.example.R
import com.example.diagnostics.CrashReport
import com.example.engine.export.ExportState
import com.example.ui.AppScreen
import com.example.ui.StudioViewModel
import com.example.ui.components.formatDurationShort
import com.example.ui.components.template.SaveAsTemplateDialog
import com.example.ui.theme.AmberAccent
import com.example.ui.theme.GreenAccent
import com.example.ui.theme.RedAccent
import com.example.ui.theme.StudioBorderLight
import com.example.ui.theme.StudioSurface
import com.example.ui.theme.StudioSurfaceVariant
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.TextTertiary
import java.util.Locale

/**
 * The floating export progress overlay (export redesign, spec section 4 / phase 4).
 *
 * Replaces the old standalone export progress page: the export now runs while the user stays
 * in the editor, and THIS composable draws the live state centered over the editor content.
 * Every value comes from the real pipeline through [StudioViewModel.videoExporter]'s
 * [ExportState] — the same `ProfessionalExportEngine` 200 ms tick the old page consumed
 * (encoder frame counters + phase fractions; no timers, no simulated percentages):
 *
 *  - Rendering: compact floating card — circular progress ring with the REAL AH Video Studio
 *    launcher icon inside, the raw reported percentage below it, the pipeline's own stage
 *    label, the frame counter, the honest plan-degraded note, and Cancel / Minimize.
 *  - Success: completion card — Saved-to-Gallery banner (the save already happened in
 *    [StudioViewModel.startExport]), Open / Share / Publish-as-Template / App-Library / Done.
 *  - Error: the actual failure reason (never a generic message), Retry (re-runs the pipeline
 *    with the sheet's current config) and Close.
 *
 * Back press while a render runs minimizes the overlay (the editor top-bar's export button,
 * which already carries the live mini progress ring, restores it); back on a terminal result
 * dismisses it and resumes the editor preview the export suspended.
 */
private const val TAG = "ExportOverlay"

@Composable
fun FloatingExportProgressOverlay(
  viewModel: StudioViewModel,
  modifier: Modifier = Modifier
) {
  val context = LocalContext.current
  val state by viewModel.videoExporter.exportState.collectAsState()
  val minimized by viewModel.exportOverlayMinimized.collectAsState()
  val timeline by viewModel.timelineEngine.timeline.collectAsState()
  val projectName by viewModel.activeProjectName.collectAsState()
  val aspectRatio by viewModel.activeAspectRatio.collectAsState()
  val isTemplateCreatorMode by viewModel.isTemplateCreatorMode.collectAsState()

  var showSaveAsTemplateDialog by remember { mutableStateOf(false) }

  // A new render resets any previous minimize. This is NOT done here as a LaunchedEffect on
  // `state`: the state object is a fresh copy every 200 ms tick, so the effect re-ran on every
  // tick and undid a minimize within 200 ms (the Hide button and back-press were effectively
  // dead). The reset happens once per run, inside StudioViewModel.startExport.

  BackHandler(enabled = state !is ExportState.Idle) {
    when (state) {
      is ExportState.Rendering -> viewModel.minimizeExportOverlay()
      else -> viewModel.dismissExportResultAndResumeEditor()
    }
  }

  val visible = state !is ExportState.Idle && !minimized
  AnimatedVisibility(
    visible = visible,
    enter = fadeIn(tween(180)) + scaleIn(initialScale = 0.92f, animationSpec = tween(180)),
    exit = fadeOut(tween(150)) + scaleOut(targetScale = 0.94f, animationSpec = tween(150)),
    modifier = modifier
  ) {
    Box(
      modifier = Modifier
        .fillMaxSize()
        .background(Color(0x8C000000))
        .clickable(
          interactionSource = androidx.compose.foundation.interaction.MutableInteractionSource(),
          indication = null,
          onClickLabel = null,
          onClick = { /* blocks editor interaction while the export state is on screen */ }
        )
        .testTag("export_progress_overlay"),
      contentAlignment = Alignment.Center
    ) {
      when (val s = state) {
        is ExportState.Rendering -> RenderingCard(
          state = s,
          onCancel = { viewModel.videoExporter.cancelExport() },
          onMinimize = { viewModel.minimizeExportOverlay() }
        )
        is ExportState.Success -> SuccessCard(
          state = s,
          isTemplateCreatorMode = isTemplateCreatorMode,
          onOpen = { openExportedVideo(context, s.file) },
          onShare = { shareExportedVideo(context, s.file) },
          onPublishTemplate = { showSaveAsTemplateDialog = true },
          onOpenLibrary = { viewModel.dismissExportResultAndResumeEditor(); viewModel.navigateTo(AppScreen.EXPORTED_LIBRARY) },
          onDone = { viewModel.dismissExportResultAndResumeEditor() }
        )
        is ExportState.Error -> ErrorCard(
          state = s,
          onRetry = {
            // Real retry: re-invoke the existing pipeline with the sheet's CURRENT config.
            // startExport's re-entrancy guard passes because the failed job already exited.
            viewModel.startExport(viewModel.buildExportConfigFromSheet())
          },
          onClose = { viewModel.dismissExportResultAndResumeEditor() }
        )
        else -> {}
      }
    }
  }

  if (showSaveAsTemplateDialog) {
    val exportedFile = (state as? ExportState.Success)?.file
    SaveAsTemplateDialog(
      currentTimeline = timeline,
      currentAspectRatio = aspectRatio,
      initialTitle = projectName,
      exportedVideoFile = exportedFile,
      onDismiss = { showSaveAsTemplateDialog = false },
      onSaved = {
        showSaveAsTemplateDialog = false
        viewModel.exitTemplateCreatorMode()
      },
      onNavigateToTemplates = {
        showSaveAsTemplateDialog = false
        viewModel.dismissExportResultAndResumeEditor()
        viewModel.navigateTo(AppScreen.HOME)
      }
    )
  }
}

// ---- Rendering card --------------------------------------------------------------------------

@Composable
private fun RenderingCard(
  state: ExportState.Rendering,
  onCancel: () -> Unit,
  onMinimize: () -> Unit
) {
  val reportedProgress = state.progressPercent.coerceIn(0f, 1f)
  // Smooth display interpolation between REAL progress ticks (200 ms engine tick); the target
  // is always the reported value — nothing here invents or catches up progress.
  val animatedProgress by animateFloatAsState(
    targetValue = reportedProgress,
    animationSpec = tween(durationMillis = 300),
    label = "export_overlay_ring"
  )
  val percent = (reportedProgress * 100f).toInt().coerceIn(0, 100)
  val statusText = if (state.isPaused) "Paused" else (state.phaseLabel ?: state.status)

  Surface(
    shape = RoundedCornerShape(24.dp),
    color = Color(0xFF101828),
    border = BorderStroke(1.dp, StudioBorderLight.copy(alpha = 0.5f)),
    modifier = Modifier
      .width(280.dp)
      .testTag("export_progress_card")
  ) {
    Column(
      modifier = Modifier.padding(horizontal = 22.dp, vertical = 22.dp),
      horizontalAlignment = Alignment.CenterHorizontally
    ) {
      Box(modifier = Modifier.size(148.dp), contentAlignment = Alignment.Center) {
        Canvas(modifier = Modifier.fillMaxSize()) {
          val stroke = 11.dp.toPx()
          val radius = (size.minDimension - stroke) / 2f
          val topLeft = Offset(center.x - radius, center.y - radius)
          val arcSize = Size(radius * 2f, radius * 2f)
          drawCircle(
            color = StudioSurfaceVariant.copy(alpha = 0.55f),
            radius = radius,
            style = Stroke(width = stroke)
          )
          if (animatedProgress > 0.002f) {
            drawArc(
              color = Color(0x2600C2FF),
              startAngle = -90f,
              sweepAngle = 360f * animatedProgress,
              useCenter = false,
              topLeft = topLeft,
              size = arcSize,
              style = Stroke(width = stroke + 9.dp.toPx(), cap = StrokeCap.Round)
            )
            drawArc(
              brush = Brush.sweepGradient(
                colors = listOf(Color(0xFF00C2FF), Color(0xFF1E68F6), Color(0xFF00C2FF)),
                center = center
              ),
              startAngle = -90f,
              sweepAngle = 360f * animatedProgress,
              useCenter = false,
              topLeft = topLeft,
              size = arcSize,
              style = Stroke(width = stroke, cap = StrokeCap.Round)
            )
          }
        }
        // The REAL launcher icon, clipped into a circle inside the ring (crash-safe rasterizer
        // below — painterResource on the adaptive-icon XML kills the app on API 26+).
        val launcherIcon = rememberLauncherIconBitmap()
        Box(
          modifier = Modifier
            .size(84.dp)
            .clip(CircleShape)
            .background(StudioSurface)
            .border(1.dp, StudioBorderLight.copy(alpha = 0.6f), CircleShape),
          contentAlignment = Alignment.Center
        ) {
          if (launcherIcon != null) {
            Image(
              bitmap = launcherIcon,
              contentDescription = "AH Video Studio",
              modifier = Modifier
                .size(74.dp)
                .clip(CircleShape)
            )
          } else {
            Box(
              modifier = Modifier
                .size(74.dp)
                .clip(CircleShape)
                .background(Brush.linearGradient(listOf(Color(0xFF0F172A), Color(0xFF581C87)))),
              contentAlignment = Alignment.Center
            ) {
              Text("A", color = Color.White, fontWeight = FontWeight.ExtraBold, fontSize = 30.sp)
            }
          }
        }
      }

      Spacer(Modifier.height(14.dp))

      Text(
        text = "$percent%",
        color = TextPrimary,
        fontSize = 34.sp,
        fontWeight = FontWeight.ExtraBold,
        modifier = Modifier.testTag("export_progress_percent")
      )

      Spacer(Modifier.height(4.dp))

      Text(
        text = statusText,
        color = if (state.isPaused) AmberAccent else Color(0xFF7DD3FC),
        fontSize = 13.sp,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
        modifier = Modifier.testTag("export_progress_stage")
      )

      if (state.totalFrames > 0) {
        Spacer(Modifier.height(2.dp))
        Text(
          text = "Frame ${state.currentFrame.coerceIn(0, state.totalFrames)} of ${state.totalFrames}",
          color = TextTertiary,
          fontSize = 11.sp
        )
      }

      if (state.planDegraded) {
        Spacer(Modifier.height(6.dp))
        Text(
          text = "Adjusted to this device's encoder limits.",
          color = AmberAccent,
          fontSize = 11.sp,
          textAlign = TextAlign.Center
        )
      }

      Spacer(Modifier.height(16.dp))

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
      ) {
        OutlinedButton(
          onClick = onMinimize,
          shape = RoundedCornerShape(12.dp),
          border = BorderStroke(1.dp, StudioBorderLight),
          colors = androidx.compose.material3.ButtonDefaults.outlinedButtonColors(contentColor = TextPrimary),
          modifier = Modifier
            .weight(1f)
            .height(44.dp)
            .testTag("export_progress_minimize_btn")
        ) {
          Text("Hide", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        }
        Button(
          onClick = onCancel,
          shape = RoundedCornerShape(12.dp),
          colors = ButtonDefaults.buttonColors(
            containerColor = RedAccent.copy(alpha = 0.16f),
            contentColor = Color(0xFFF87171)
          ),
          modifier = Modifier
            .weight(1f)
            .height(44.dp)
            .testTag("cancel_export_button")
        ) {
          Text("Cancel", fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }
      }
    }
  }
}

// ---- Success card ----------------------------------------------------------------------------

@Composable
private fun SuccessCard(
  state: ExportState.Success,
  isTemplateCreatorMode: Boolean,
  onOpen: () -> Unit,
  onShare: () -> Unit,
  onPublishTemplate: () -> Unit,
  onOpenLibrary: () -> Unit,
  onDone: () -> Unit
) {
  Surface(
    shape = RoundedCornerShape(24.dp),
    color = Color(0xFF101828),
    border = BorderStroke(1.dp, Color(0xFF166534)),
    modifier = Modifier
      .width(320.dp)
      .testTag("export_success_card")
  ) {
    Column(
      modifier = Modifier
        .padding(22.dp)
        .verticalScroll(rememberScrollState()),
      horizontalAlignment = Alignment.CenterHorizontally
    ) {
      Box(modifier = Modifier.size(72.dp), contentAlignment = Alignment.Center) {
        Box(
          modifier = Modifier
            .fillMaxSize()
            .clip(CircleShape)
            .background(Color(0xFF0F241B)),
          contentAlignment = Alignment.Center
        ) {
          Icon(Icons.Default.Check, contentDescription = null, tint = GreenAccent, modifier = Modifier.size(40.dp))
        }
      }

      Spacer(Modifier.height(12.dp))

      Text(
        "Export Complete!",
        color = TextPrimary,
        fontSize = 19.sp,
        fontWeight = FontWeight.Bold
      )

      Spacer(Modifier.height(6.dp))

      Surface(
        shape = RoundedCornerShape(10.dp),
        color = Color(0xFF0F241B),
        border = BorderStroke(1.dp, Color(0xFF166534)),
        modifier = Modifier.fillMaxWidth()
      ) {
        Row(
          modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
          verticalAlignment = Alignment.CenterVertically
        ) {
          Icon(Icons.Default.Check, contentDescription = null, tint = GreenAccent, modifier = Modifier.size(16.dp))
          Spacer(Modifier.width(8.dp))
          Column {
            // XC-04: honest status - the card only claims "Saved to Device Gallery" when the video
            // really landed in the public gallery; otherwise it shows where the file went.
            if (state.galleryNotice.isNullOrBlank()) {
              Text("Saved to Device Gallery", color = TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
              Text(
                // The real gallery DISPLAY_NAME (MediaStore) when known; the temp file name only as
                // a fallback. The old card always printed a fabricated "Movies/VideoStudio/" prefix
                // around the cache file name, which is not the name the gallery actually shows.
                state.savedDisplayName ?: state.file.name,
                color = TextSecondary,
                fontSize = 10.sp,
                maxLines = 1
              )
            } else {
              Text("Export Complete - Video Saved", color = TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
              Text(
                state.galleryNotice,
                color = TextSecondary,
                fontSize = 10.sp,
                maxLines = 3
              )
            }
          }
        }
      }

      Spacer(Modifier.height(8.dp))

      // EX-01: verification-timeout notice (file kept unverified) - always accurate, never
      // claimed as verified success.
      state.completionNotice?.let { notice ->
        Text(
          notice,
          color = Color(0xFFFBBF24),
          fontSize = 10.sp,
          maxLines = 3
        )
        Spacer(Modifier.height(8.dp))
      }

      Text(
        text = "Size: ${String.format(Locale.US, "%.1f MB", state.fileSizeBytes / (1024f * 1024f))}" +
          if (state.wallClockMs > 0L) " · ${formatDurationShort(state.wallClockMs)}" else "",
        color = Color(0xFF7DD3FC),
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold
      )

      Spacer(Modifier.height(16.dp))

      Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
        OverlayActionButton(
          label = "Open",
          icon = Icons.Default.OpenInNew,
          onClick = onOpen,
          testTag = "export_open_button",
          modifier = Modifier.weight(1f)
        )
        OverlayActionButton(
          label = "Share",
          icon = Icons.Default.Share,
          onClick = onShare,
          testTag = "export_share_button",
          modifier = Modifier.weight(1f)
        )
      }

      Spacer(Modifier.height(8.dp))

      OverlayActionButton(
        label = if (isTemplateCreatorMode) "★ Publish Template" else "Publish as Template",
        icon = Icons.Default.CloudUpload,
        onClick = onPublishTemplate,
        testTag = "export_save_template_button",
        modifier = Modifier.fillMaxWidth(),
        accent = if (isTemplateCreatorMode) Color(0xFF7C3AED) else Color(0xFF2563EB)
      )

      Spacer(Modifier.height(6.dp))

      TextButton(onClick = onOpenLibrary, modifier = Modifier.testTag("export_library_button")) {
        Text("View in App Library", color = TextSecondary, fontSize = 12.sp)
      }

      Spacer(Modifier.height(2.dp))

      Button(
        onClick = onDone,
        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2563EB), contentColor = Color.White),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
          .fillMaxWidth()
          .height(46.dp)
          .testTag("export_done_button")
      ) {
        Text("Done", fontSize = 14.sp, fontWeight = FontWeight.Bold)
      }
    }
  }
}

// ---- Error card ------------------------------------------------------------------------------

@Composable
private fun ErrorCard(
  state: ExportState.Error,
  onRetry: () -> Unit,
  onClose: () -> Unit
) {
  Surface(
    shape = RoundedCornerShape(24.dp),
    color = Color(0xFF101828),
    border = BorderStroke(1.dp, Color(0xFF7F1D1D)),
    modifier = Modifier
      .width(320.dp)
      .testTag("export_error_card")
  ) {
    Column(
      modifier = Modifier.padding(22.dp),
      horizontalAlignment = Alignment.CenterHorizontally
    ) {
      Icon(Icons.Default.Error, contentDescription = null, tint = Color(0xFFDC2626), modifier = Modifier.size(40.dp))

      Spacer(Modifier.height(10.dp))

      Text("Export Failed", color = RedAccent, fontSize = 17.sp, fontWeight = FontWeight.Bold)

      Spacer(Modifier.height(6.dp))

      // The pipeline's ACTUAL failure reason (decoder/encoder/rendering error text), never a
      // generic label.
      Text(
        state.message,
        color = TextSecondary,
        fontSize = 12.sp,
        textAlign = TextAlign.Center,
        modifier = Modifier
          .fillMaxWidth()
          .verticalScroll(rememberScrollState())
          .testTag("export_error_message")
      )

      Spacer(Modifier.height(16.dp))

      Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
        OutlinedButton(
          onClick = onClose,
          shape = RoundedCornerShape(12.dp),
          border = BorderStroke(1.dp, StudioBorderLight),
          colors = androidx.compose.material3.ButtonDefaults.outlinedButtonColors(contentColor = TextPrimary),
          modifier = Modifier
            .weight(1f)
            .height(44.dp)
            .testTag("export_error_close_button")
        ) {
          Icon(Icons.Default.Close, contentDescription = null, modifier = Modifier.size(16.dp))
          Spacer(Modifier.width(6.dp))
          Text("Close", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        }
        Button(
          onClick = onRetry,
          colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2563EB), contentColor = Color.White),
          shape = RoundedCornerShape(12.dp),
          modifier = Modifier
            .weight(1f)
            .height(44.dp)
            .testTag("export_retry_button")
        ) {
          Text("Retry", fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }
      }
    }
  }
}

@Composable
private fun OverlayActionButton(
  label: String,
  icon: androidx.compose.ui.graphics.vector.ImageVector,
  onClick: () -> Unit,
  testTag: String,
  modifier: Modifier = Modifier,
  accent: Color = Color(0xFF1F2A3C)
) {
  Button(
    onClick = onClick,
    colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color.White),
    shape = RoundedCornerShape(12.dp),
    modifier = modifier
      .height(44.dp)
      .testTag(testTag)
  ) {
    Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp))
    Spacer(Modifier.width(6.dp))
    Text(label, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
  }
}

// ---- intents ---------------------------------------------------------------------------------

/** Opens the exported MP4 with the device's video player through the FileProvider grant. */
private fun openExportedVideo(context: android.content.Context, file: java.io.File) {
  runCatching {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    val intent = Intent(Intent.ACTION_VIEW).apply {
      setDataAndType(uri, "video/mp4")
      addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(intent, "Open video"))
  }.onFailure { t ->
    Log.w(TAG, "OPEN_EXPORT_FAILED type=${t.javaClass.simpleName}", t)
    Toast.makeText(context, "No video player found for the exported file.", Toast.LENGTH_SHORT).show()
  }
}

/** System share sheet for the exported MP4 (works for TikTok, WhatsApp, Drive, …). */
private fun shareExportedVideo(context: android.content.Context, file: java.io.File) {
  runCatching {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    val intent = Intent(Intent.ACTION_SEND).apply {
      type = "video/*"
      putExtra(Intent.EXTRA_STREAM, uri)
      addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(intent, "Share video"))
  }.onFailure { t ->
    Log.w(TAG, "SHARE_EXPORT_FAILED type=${t.javaClass.simpleName}", t)
    Toast.makeText(context, "Could not start the share sheet.", Toast.LENGTH_SHORT).show()
  }
}

/**
 * Rasterizes the launcher icon WITHOUT Compose's painterResource (crash-safe: painterResource
 * on the `<adaptive-icon>` XML throws on API 26+). Carried over unchanged from the old export
 * progress page, including the themed-glyph fallback.
 */
@Composable
private fun rememberLauncherIconBitmap(): ImageBitmap? {
  val context = LocalContext.current
  return remember {
    runCatching {
      val drawable = ContextCompat.getDrawable(context, R.mipmap.ic_launcher_round)
      if (drawable == null) {
        Log.w(TAG, "LAUNCHER_ICON_UNAVAILABLE resource=ic_launcher_round component=ExportOverlay reason=drawable_resolved_null")
        CrashReport.breadcrumb("export_overlay: launcher icon drawable resolved null")
        return@runCatching null
      }
      val w = drawable.intrinsicWidth.takeIf { it > 0 } ?: 108
      val h = drawable.intrinsicHeight.takeIf { it > 0 } ?: 108
      val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
      drawable.setBounds(0, 0, w, h)
      drawable.draw(Canvas(bitmap))
      Log.i(TAG, "LAUNCHER_ICON_RASTERIZED ${w}x${h} type=${drawable.javaClass.simpleName} component=ExportOverlay")
      bitmap.asImageBitmap()
    }.getOrElse { t ->
      Log.e(TAG, "LAUNCHER_ICON_UNAVAILABLE resource=ic_launcher_round component=ExportOverlay type=${t.javaClass.simpleName}", t)
      CrashReport.breadcrumb("export_overlay: launcher icon rasterization failed (${t.javaClass.simpleName})")
      null
    }
  }
}
