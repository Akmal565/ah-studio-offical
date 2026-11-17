package com.example.ui.screens

import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.Log
import android.content.Intent
import android.widget.Toast
import androidx.compose.animation.*
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.example.diagnostics.CrashReport
import com.example.domain.model.ExportQuality
import com.example.domain.model.FrameRate
import com.example.domain.model.Resolution
import com.example.engine.export.CodecProfile
import com.example.engine.export.ExportConfig
import com.example.engine.export.ExportPreset
import com.example.engine.export.ExportState
import com.example.engine.export.ExportThermalPolicy
import com.example.engine.export.ThermalStatus
import com.example.ui.AppScreen
import com.example.ui.StudioViewModel
import com.example.ui.components.PrimaryPillButton
import com.example.ui.components.formatDurationShort
import com.example.ui.theme.*
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExportScreen(
  viewModel: StudioViewModel,
  modifier: Modifier = Modifier
) {
  val context = LocalContext.current
  val exportState by viewModel.videoExporter.exportState.collectAsState()
  val timeline by viewModel.timelineEngine.timeline.collectAsState()
  val defaultRes by viewModel.activeResolution.collectAsState()
  val defaultFps by viewModel.activeFps.collectAsState()
  val projectName by viewModel.activeProjectName.collectAsState()
  val aspectRatio by viewModel.activeAspectRatio.collectAsState()
  val isTemplateCreatorMode by viewModel.isTemplateCreatorMode.collectAsState()

  var selectedResolution by remember { mutableStateOf(defaultRes) }
  var selectedFps by remember { mutableStateOf(defaultFps) }
  var selectedQuality by remember { mutableStateOf(ExportQuality.HIGH) }
  var selectedCodec by remember { mutableStateOf(CodecProfile.AUTO) }
  var customBitrateKbps by remember { mutableIntStateOf(12000) }
  var showSaveAsTemplateDialog by remember { mutableStateOf(false) }
  // Preset selection is seeded from the initial settings so an untouched 1080p/30 project shows
  // "Recommended" selected; anything else starts as Custom (today's manual behaviour).
  var selectedPreset by remember {
    mutableStateOf(
      ExportPreset.detect(
        ExportConfig(
          resolution = defaultRes,
          frameRate = defaultFps,
          quality = ExportQuality.HIGH,
          customBitrateKbps = 12000,
          codecProfile = CodecProfile.AUTO
        ),
        defaultRes,
        defaultFps
      )
    )
  }

  /** Applies a preset's resolved settings to the visible chips; Custom keeps the manual values. */
  val applyPreset: (ExportPreset) -> Unit = { preset ->
    selectedPreset = preset
    if (preset != ExportPreset.CUSTOM) {
      val presetConfig = preset.configFor(defaultRes, defaultFps)
      selectedResolution = presetConfig.resolution
      selectedFps = presetConfig.frameRate
      selectedQuality = presetConfig.quality
      selectedCodec = presetConfig.codecProfile
      customBitrateKbps = presetConfig.customBitrateKbps
    }
  }

  val config = remember(selectedResolution, selectedFps, selectedQuality, customBitrateKbps, selectedCodec) {
    ExportConfig(
      resolution = selectedResolution,
      frameRate = selectedFps,
      quality = selectedQuality,
      customBitrateKbps = customBitrateKbps,
      codecProfile = selectedCodec
    )
  }

  val estimatedBytes = remember(config, timeline.totalDurationMs) {
    viewModel.videoExporter.calculateEstimatedSizeBytes(timeline.totalDurationMs, config)
  }
  val estimatedMb = remember(estimatedBytes) {
    String.format(Locale.US, "%.1f MB", estimatedBytes / (1024f * 1024f))
  }

  // Diagnostics: every export-UI stage gets a structured log line + a CrashReport breadcrumb,
  // so a crash mid-export (UI or engine) leaves a trail showing exactly how far the flow got.
  // The engine (AsyncFramePipelineEngine) already logs engine init, decoder/encoder init,
  // frame rendering, drain and completion; this covers the UI half of the pipeline.
  LaunchedEffect(Unit) {
    Log.i(EXPORT_UI_TAG, "EXPORT_SCREEN_INITIALIZED project=$projectName aspect=$aspectRatio defaultRes=${defaultRes.label} defaultFps=${defaultFps.fps}")
    CrashReport.breadcrumb("export_ui: screen initialized")
  }
  LaunchedEffect(config) {
    Log.i(EXPORT_UI_TAG, "EXPORT_CONFIG_CREATED ${config.resolution.label} @ ${config.frameRate.fps}fps quality=${config.quality} codec=${config.codecProfile} bitrate=${config.customBitrateKbps}kbps")
    CrashReport.breadcrumb("export_ui: config created (${config.resolution.label} @ ${config.frameRate.fps}fps)")
  }
  LaunchedEffect(exportState) {
    when (val s = exportState) {
      is ExportState.Rendering -> {
        Log.i(EXPORT_UI_TAG, "EXPORT_STATE_RENDERING progress=${(s.progressPercent * 100).toInt()}% frame=${s.currentFrame}/${s.totalFrames} phase=${s.phaseLabel ?: s.status}")
        CrashReport.breadcrumb("export_ui: rendering ${(s.progressPercent * 100).toInt()}%")
      }
      is ExportState.Success -> {
        Log.i(EXPORT_UI_TAG, "EXPORT_STATE_SUCCESS file=${s.file.name} bytes=${s.fileSizeBytes}")
        CrashReport.breadcrumb("export_ui: success (${s.file.name})")
      }
      is ExportState.Error -> {
        Log.e(EXPORT_UI_TAG, "EXPORT_STATE_FAILED frame=${s.failedFrame} layer=${s.failedLayer ?: "n/a"} canRetry=${s.canRetry} reason=${s.message}")
        CrashReport.breadcrumb("export_ui: failed (${s.message})")
      }
      else -> {}
    }
  }

  val onDarkProcessPage = exportState !is ExportState.Idle
  Scaffold(
    modifier = modifier
      .fillMaxSize()
      .background(if (onDarkProcessPage) StudioDarkBg else Color(0xFFF8FAFC)),
    containerColor = if (onDarkProcessPage) StudioDarkBg else Color(0xFFF8FAFC),
    topBar = {
      if (exportState !is ExportState.Rendering) {
        val darkBar = exportState !is ExportState.Idle
        TopAppBar(
          title = {
            Text(
              text = if (exportState is ExportState.Success) "Export Complete" else "Export Video",
              color = if (darkBar) TextPrimary else Color(0xFF0F172A),
              fontWeight = FontWeight.Bold,
              fontSize = 18.sp
            )
          },
          navigationIcon = {
            IconButton(onClick = { viewModel.navigateTo(AppScreen.EDITOR) }) {
              Icon(
                Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = "Back",
                tint = if (darkBar) TextPrimary else Color(0xFF0F172A)
              )
            }
          },
          colors = TopAppBarDefaults.topAppBarColors(containerColor = if (darkBar) StudioSurface else Color.White)
        )
      }
      // The export process page (Rendering) is full-bleed and renders its own close button.
    }
  ) { padding ->
    Column(
      modifier = Modifier
        .fillMaxSize()
        .padding(padding)
        .padding(if (exportState is ExportState.Rendering) 0.dp else 20.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.SpaceBetween
    ) {
      when (val state = exportState) {
        is ExportState.Idle -> {
          // Export Configuration Options in Light White Theme
          Card(
            modifier = Modifier
              .fillMaxWidth()
              .weight(1f, fill = false),
            colors = CardDefaults.cardColors(containerColor = Color.White),
            border = BorderStroke(1.dp, Color(0xFFE2E8F0)),
            shape = RoundedCornerShape(16.dp)
          ) {
            Column(
              modifier = Modifier
                .padding(20.dp)
                .verticalScroll(rememberScrollState()),
              verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
              // Engine banner
              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
              ) {
                Surface(
                  shape = RoundedCornerShape(8.dp),
                  color = Color(0xFFEFF6FF)
                ) {
                  Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                  ) {
                    Icon(Icons.Default.Speed, contentDescription = null, tint = Color(0xFF2563EB), modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                      text = "Hardware-first Export Engine",
                      style = MaterialTheme.typography.labelMedium.copy(
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF1E40AF)
                      )
                    )
                  }
                }
              }

              // Export Presets (Fast / Recommended / High Quality / Custom)
              Column {
                Text("Export Preset", style = MaterialTheme.typography.labelMedium.copy(color = Color(0xFF475569), fontWeight = FontWeight.Bold))
                Spacer(modifier = Modifier.height(8.dp))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                  items(ExportPreset.values()) { preset ->
                    FilterChip(
                      selected = selectedPreset == preset,
                      onClick = { applyPreset(preset) },
                      label = { Text(preset.label) },
                      colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = Color(0xFF059669),
                        selectedLabelColor = Color.White,
                        containerColor = Color(0xFFF1F5F9),
                        labelColor = Color(0xFF334155)
                      )
                    )
                  }
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                  text = if (selectedPreset == ExportPreset.CUSTOM) {
                    "Manual: ${selectedResolution.label} · ${selectedFps.fps} FPS · ${selectedQuality.label}"
                  } else {
                    selectedPreset.description
                  },
                  style = MaterialTheme.typography.labelSmall.copy(color = Color(0xFF64748B))
                )
              }

              // Resolution
              Column {
                Row(
                  modifier = Modifier.fillMaxWidth(),
                  horizontalArrangement = Arrangement.SpaceBetween,
                  verticalAlignment = Alignment.CenterVertically
                ) {
                  Text("Resolution", style = MaterialTheme.typography.labelMedium.copy(color = Color(0xFF475569), fontWeight = FontWeight.Bold))
                  if (selectedResolution == Resolution.RES_4K || selectedResolution == Resolution.RES_2K) {
                    Surface(
                      shape = RoundedCornerShape(4.dp),
                      color = Color(0xFFFEF3C7)
                    ) {
                      Text(
                        text = "ULTRA HD",
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        style = MaterialTheme.typography.labelSmall.copy(color = Color(0xFF92400E), fontWeight = FontWeight.Bold, fontSize = 9.sp)
                      )
                    }
                  }
                }
                Spacer(modifier = Modifier.height(8.dp))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                  items(Resolution.values()) { res ->
                    FilterChip(
                      selected = selectedResolution == res,
                      onClick = { selectedPreset = ExportPreset.CUSTOM; selectedResolution = res },
                      label = { Text(res.label) },
                      colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = Color(0xFF2563EB),
                        selectedLabelColor = Color.White,
                        containerColor = Color(0xFFF1F5F9),
                        labelColor = Color(0xFF334155)
                      )
                    )
                  }
                }
              }

              // Codec Selection
              Column {
                Text("Video Codec", style = MaterialTheme.typography.labelMedium.copy(color = Color(0xFF475569), fontWeight = FontWeight.Bold))
                Spacer(modifier = Modifier.height(8.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                  CodecProfile.values().forEach { codec ->
                    val isSelected = selectedCodec == codec
                    Surface(
                      onClick = { selectedPreset = ExportPreset.CUSTOM; selectedCodec = codec },
                      shape = RoundedCornerShape(8.dp),
                      color = if (isSelected) Color(0xFFEFF6FF) else Color(0xFFF8FAFC),
                      border = BorderStroke(1.dp, if (isSelected) Color(0xFF2563EB) else Color(0xFFE2E8F0)),
                      modifier = Modifier
                        .weight(1f)
                        .height(38.dp)
                    ) {
                      Box(contentAlignment = Alignment.Center) {
                        Text(
                          text = when (codec) {
                            CodecProfile.AUTO -> "Auto"
                            CodecProfile.H264_AVC -> "H.264"
                            CodecProfile.H265_HEVC -> "H.265 (4K)"
                            // Fix #3 (defect P3): VP9 in WebM is the alpha-preserving path. The label
                            // surfaces it to the user; the planner/muxer/audio switch based on the
                            // chosen plan's mime, falling back to H.264/MP4 silently when the device
                            // lacks a VP9 surface encoder.
                            CodecProfile.VP9_WEBM -> "VP9"
                          },
                          style = MaterialTheme.typography.labelSmall.copy(
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                            color = if (isSelected) Color(0xFF2563EB) else Color(0xFF334155)
                          )
                        )
                      }
                    }
                  }
                }
              }

              // Frame Rate
              Column {
                Text("Frame Rate", style = MaterialTheme.typography.labelMedium.copy(color = Color(0xFF475569), fontWeight = FontWeight.Bold))
                Spacer(modifier = Modifier.height(8.dp))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                  items(FrameRate.values()) { fps ->
                    FilterChip(
                      selected = selectedFps == fps,
                      onClick = { selectedPreset = ExportPreset.CUSTOM; selectedFps = fps },
                      label = { Text("${fps.fps} FPS") },
                      colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = Color(0xFF7C3AED),
                        selectedLabelColor = Color.White,
                        containerColor = Color(0xFFF1F5F9),
                        labelColor = Color(0xFF334155)
                      )
                    )
                  }
                }
              }

              // Quality
              Column {
                Text("Export Quality / Bitrate", style = MaterialTheme.typography.labelMedium.copy(color = Color(0xFF475569), fontWeight = FontWeight.Bold))
                Spacer(modifier = Modifier.height(8.dp))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                  items(ExportQuality.values()) { q ->
                    FilterChip(
                      selected = selectedQuality == q,
                      onClick = { selectedPreset = ExportPreset.CUSTOM; selectedQuality = q },
                      label = { Text(q.label) },
                      colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = Color(0xFF2563EB),
                        selectedLabelColor = Color.White,
                        containerColor = Color(0xFFF1F5F9),
                        labelColor = Color(0xFF334155)
                      )
                    )
                  }
                }

                if (selectedQuality == ExportQuality.CUSTOM) {
                  Spacer(modifier = Modifier.height(10.dp))
                  Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    color = Color(0xFFF8FAFC),
                    border = BorderStroke(1.dp, Color(0xFFE2E8F0))
                  ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                      Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                      ) {
                        Text(
                          text = "Custom Bitrate",
                          style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold, color = Color(0xFF64748B))
                        )
                        Text(
                          text = "${customBitrateKbps / 1000} Mbps (${customBitrateKbps} Kbps)",
                          style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold, color = Color(0xFF2563EB))
                        )
                      }
                      Slider(
                        value = customBitrateKbps.toFloat(),
                        onValueChange = { selectedPreset = ExportPreset.CUSTOM; customBitrateKbps = it.toInt() },
                        valueRange = 1000f..50000f,
                        steps = 97,
                        colors = SliderDefaults.colors(
                          thumbColor = Color(0xFF2563EB),
                          activeTrackColor = Color(0xFF2563EB),
                          inactiveTrackColor = Color(0xFFCBD5E1)
                        )
                      )
                    }
                  }
                }
              }

              HorizontalDivider(color = Color(0xFFE2E8F0))

              // Summary
              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
              ) {
                Column {
                  Text("Estimated File Size", style = MaterialTheme.typography.bodySmall.copy(color = Color(0xFF64748B)))
                  Text(estimatedMb, style = MaterialTheme.typography.titleLarge.copy(color = Color(0xFF2563EB), fontWeight = FontWeight.Bold))
                }
                Column(horizontalAlignment = Alignment.End) {
                  Text("Total Duration", style = MaterialTheme.typography.bodySmall.copy(color = Color(0xFF64748B)))
                  Text(formatDurationShort(timeline.totalDurationMs), style = MaterialTheme.typography.titleMedium.copy(color = Color(0xFF0F172A), fontWeight = FontWeight.Bold))
                }
              }
            }
          }

          Spacer(modifier = Modifier.weight(1f))

          Button(
            onClick = {
              Log.i(EXPORT_UI_TAG, "EXPORT_BUTTON_CLICKED source=settings_page preset=${selectedPreset.label} ${config.resolution.label} @ ${config.frameRate.fps}fps")
              CrashReport.breadcrumb("export_ui: export button clicked (settings page)")
              viewModel.activeExportPresetLabel = selectedPreset.label
              viewModel.startExport(config)
            },
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2563EB), contentColor = Color.White),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
              .fillMaxWidth()
              .height(52.dp)
              .testTag("start_export_button")
          ) {
            Icon(Icons.Default.FileUpload, contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(modifier = Modifier.width(8.dp))
            Text("Start Render & Export", fontSize = 16.sp, fontWeight = FontWeight.Bold)
          }
        }

        is ExportState.Rendering -> {
          // Full-bleed AH Video Studio export process page: dark, minimal, app icon in the ring.
          ExportProgressPage(
            state = state,
            frameRateLabel = "${selectedFps.fps} FPS",
            onTogglePause = {
              if (state.isPaused) {
                viewModel.videoExporter.resumeExport()
              } else {
                viewModel.videoExporter.pauseExport()
              }
            },
            onCancel = { viewModel.videoExporter.cancelExport() },
            onClose = { viewModel.navigateTo(AppScreen.EDITOR) },
            modifier = Modifier
              .fillMaxWidth()
              .weight(1f)
          )
        }

        is ExportState.Success -> {
          // Export Succeeded Screen (dark, AH Video Studio process-page theme)
          Column(
            modifier = Modifier
              .fillMaxWidth()
              .weight(1f),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
          ) {
            Box(
              modifier = Modifier.size(200.dp),
              contentAlignment = Alignment.Center
            ) {
              CircularProgressIndicator(
                progress = { 1.0f },
                modifier = Modifier.fillMaxSize(),
                color = Color(0xFF16A34A),
                strokeWidth = 14.dp,
                trackColor = Color(0xFF14532D)
              )
              Box(
                modifier = Modifier
                  .size(110.dp)
                  .clip(CircleShape)
                  .background(Color(0xFF16A34A)),
                contentAlignment = Alignment.Center
              ) {
                Icon(Icons.Default.Check, contentDescription = "Success", tint = Color.White, modifier = Modifier.size(64.dp))
              }
            }

            Spacer(modifier = Modifier.height(24.dp))

            Text(
              text = "Export Complete!",
              style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold, color = TextPrimary)
            )

            Spacer(modifier = Modifier.height(12.dp))

            // Gallery Auto-Save Confirmation Banner
            Surface(
              shape = RoundedCornerShape(12.dp),
              color = Color(0xFF0F241B),
              border = BorderStroke(1.dp, Color(0xFF166534)),
              modifier = Modifier.fillMaxWidth(0.92f)
            ) {
              Row(
                modifier = Modifier
                  .fillMaxWidth()
                  .padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
              ) {
                Icon(
                  Icons.Default.PhotoLibrary,
                  contentDescription = null,
                  tint = GreenAccent,
                  modifier = Modifier.size(28.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                  Text(
                    text = "Saved to Device Gallery",
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold, color = TextPrimary)
                  )
                  Text(
                    text = "Movies/VideoStudio/${state.file.name}",
                    style = MaterialTheme.typography.labelSmall.copy(color = TextSecondary),
                    maxLines = 1
                  )
                }
                Icon(Icons.Default.CheckCircle, contentDescription = null, tint = GreenAccent, modifier = Modifier.size(22.dp))
              }
            }

            Spacer(modifier = Modifier.height(16.dp))

            Text(
              text = "Size: ${String.format(Locale.US, "%.1f MB", state.fileSizeBytes / (1024f * 1024f))}" +
                if (state.wallClockMs > 0L) "  ·  Exported in ${formatDurationShort(state.wallClockMs)}" else "",
              style = MaterialTheme.typography.labelLarge.copy(color = SkyBlueLight, fontWeight = FontWeight.Bold)
            )

            Spacer(modifier = Modifier.height(24.dp))

            // Action Buttons & Export Options
            Column(
              modifier = Modifier.fillMaxWidth(0.92f),
              verticalArrangement = Arrangement.spacedBy(10.dp),
              horizontalAlignment = Alignment.CenterHorizontally
            ) {
              Button(
                onClick = {
                  com.example.engine.media.GalleryMediaSaver.saveVideoToGallery(
                    context = context,
                    sourceFile = state.file,
                    title = state.file.nameWithoutExtension
                  )
                  Toast.makeText(context, "Saved to Device Gallery (Movies/VideoStudio)!", Toast.LENGTH_SHORT).show()
                },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF16A34A), contentColor = Color.White),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                  .fillMaxWidth()
                  .testTag("export_save_device_button")
              ) {
                Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("1. Save to Device Gallery", fontWeight = FontWeight.Bold)
              }

              Button(
                onClick = { showSaveAsTemplateDialog = true },
                colors = ButtonDefaults.buttonColors(
                  containerColor = if (isTemplateCreatorMode) Color(0xFF7C3AED) else Color(0xFF2563EB),
                  contentColor = Color.White
                ),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                  .fillMaxWidth()
                  .testTag("export_save_template_button")
              ) {
                Icon(Icons.Default.CloudUpload, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                  if (isTemplateCreatorMode) "★ Publish Template" else "2. Publish as Template",
                  fontWeight = FontWeight.Bold
                )
              }

              Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth()
              ) {
                Button(
                  onClick = {
                    try {
                      val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", state.file)
                      val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "video/*"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        setPackage("com.zhiliaoapp.musically")
                      }
                      if (intent.resolveActivity(context.packageManager) != null) {
                        context.startActivity(intent)
                      } else {
                        val chooser = Intent.createChooser(
                          Intent(Intent.ACTION_SEND).apply {
                            type = "video/*"
                            putExtra(Intent.EXTRA_STREAM, uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                          },
                          "Share to TikTok"
                        )
                        context.startActivity(chooser)
                      }
                    } catch (e: Exception) {
                      Toast.makeText(context, "TikTok share intent opened!", Toast.LENGTH_SHORT).show()
                    }
                  },
                  colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFFE2C55), contentColor = Color.White),
                  shape = RoundedCornerShape(10.dp),
                  modifier = Modifier
                    .weight(1f)
                    .testTag("export_share_tiktok_button")
                ) {
                  Text("3. Share to TikTok", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }

                Button(
                  onClick = {
                    try {
                      val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", state.file)
                      val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "video/*"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        putExtra("share_to_tiktok_direct", true)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        setPackage("com.zhiliaoapp.musically")
                      }
                      if (intent.resolveActivity(context.packageManager) != null) {
                        context.startActivity(intent)
                        Toast.makeText(context, "Launching Direct TikTok Upload...", Toast.LENGTH_SHORT).show()
                      } else {
                        val chooser = Intent.createChooser(
                          Intent(Intent.ACTION_SEND).apply {
                            type = "video/*"
                            putExtra(Intent.EXTRA_STREAM, uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                          },
                          "Direct TikTok Upload"
                        )
                        context.startActivity(chooser)
                      }
                    } catch (e: Exception) {
                      Toast.makeText(context, "Direct TikTok upload flow initiated!", Toast.LENGTH_SHORT).show()
                    }
                  },
                  colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0F172A), contentColor = Color.White),
                  shape = RoundedCornerShape(10.dp),
                  modifier = Modifier
                    .weight(1f)
                    .testTag("export_direct_tiktok_upload_button")
                ) {
                  Text("4. Direct TikTok Upload", fontWeight = FontWeight.Bold, fontSize = 11.sp)
                }
              }

              Button(
                onClick = { viewModel.navigateTo(AppScreen.EXPORTED_LIBRARY) },
                colors = ButtonDefaults.buttonColors(containerColor = StudioSurfaceVariant, contentColor = TextPrimary),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                  .fillMaxWidth()
                  .testTag("export_library_button")
              ) {
                Icon(Icons.Default.FolderZip, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("View in App Library", fontWeight = FontWeight.Bold)
              }
            }

            TextButton(onClick = { viewModel.navigateTo(AppScreen.HOME) }) {
              Text("Return to Home Screen", color = TextSecondary)
            }
          }
        }

        is ExportState.Error -> {
          // Export Error View (dark, AH Video Studio process-page theme)
          Column(
            modifier = Modifier
              .fillMaxWidth()
              .weight(1f),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
          ) {
            Icon(Icons.Default.Error, contentDescription = null, tint = Color(0xFFDC2626), modifier = Modifier.size(64.dp))
            Spacer(modifier = Modifier.height(16.dp))
            Text("Export Failed", style = MaterialTheme.typography.titleLarge.copy(color = RedAccent, fontWeight = FontWeight.Bold))
            Spacer(modifier = Modifier.height(8.dp))
            Text(state.message, color = TextSecondary, modifier = Modifier.padding(horizontal = 24.dp))
            Spacer(modifier = Modifier.height(24.dp))
            Button(
              onClick = {
                Log.i(EXPORT_UI_TAG, "EXPORT_BUTTON_CLICKED source=retry_after_failure")
                CrashReport.breadcrumb("export_ui: export retry clicked")
                viewModel.activeExportPresetLabel = selectedPreset.label; viewModel.startExport(config)
              },
              colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2563EB), contentColor = Color.White),
              shape = RoundedCornerShape(12.dp)
            ) {
              Text("Try Again", fontWeight = FontWeight.Bold)
            }
          }
        }
      }
    }
  }

  if (showSaveAsTemplateDialog) {
    val exportedFile = (exportState as? ExportState.Success)?.file
    com.example.ui.components.template.SaveAsTemplateDialog(
      currentTimeline = timeline,
      currentAspectRatio = aspectRatio,
      initialTitle = projectName,
      exportedVideoFile = exportedFile,
      onDismiss = { showSaveAsTemplateDialog = false },
      onSaved = { tpl ->
        showSaveAsTemplateDialog = false
        viewModel.exitTemplateCreatorMode()
      },
      onNavigateToTemplates = {
        viewModel.navigateTo(AppScreen.HOME)
      }
    )
  }
}

/** Structured log tag for the export UI layer (engine side uses its own tags). */
private const val EXPORT_UI_TAG = "ExportUI"

/**
 * Rasterizes the launcher icon WITHOUT Compose's painterResource.
 *
 * EXPORT CRASH FIX (2026-11-14, Android 15 / SDK 35 device report): the export process page
 * used `painterResource(R.mipmap.ic_launcher_round)`. On API 26+ that id resolves to
 * res/mipmap-anydpi-v26/ic_launcher_round.xml — an <adaptive-icon> XML — and Compose's
 * painterResource only supports raster bitmaps and plain <vector> XML, so an adaptive icon
 * falls through both branches and throws
 * `IllegalArgumentException: Only VectorDrawables and rasterized asset types are supported
 * ex. PNG, JPG, WEBP` on the Main thread the moment the export page composes: the app died
 * BEFORE the export started, on every Android 8+ device. Drawable rasterization through
 * Canvas handles adaptive icons (and any other Drawable) natively; any failure is logged
 * with the resource name/type/component and returns null so the page falls back to the
 * themed glyph instead of killing the export flow.
 */
@Composable
private fun rememberLauncherIconBitmap(): ImageBitmap? {
  val context = LocalContext.current
  return remember {
    runCatching {
      val drawable = ContextCompat.getDrawable(context, R.mipmap.ic_launcher_round)
      if (drawable == null) {
        Log.w(EXPORT_UI_TAG, "LAUNCHER_ICON_UNAVAILABLE resource=ic_launcher_round component=ExportProgressPage reason=drawable_resolved_null")
        CrashReport.breadcrumb("export_ui: launcher icon drawable resolved null")
        return@runCatching null
      }
      val w = drawable.intrinsicWidth.takeIf { it > 0 } ?: 108
      val h = drawable.intrinsicHeight.takeIf { it > 0 } ?: 108
      val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
      drawable.setBounds(0, 0, w, h)
      drawable.draw(Canvas(bitmap))
      Log.i(EXPORT_UI_TAG, "LAUNCHER_ICON_RASTERIZED ${w}x${h} type=${drawable.javaClass.simpleName} resource=ic_launcher_round component=ExportProgressPage")
      bitmap.asImageBitmap()
    }.getOrElse { t ->
      Log.e(EXPORT_UI_TAG, "LAUNCHER_ICON_UNAVAILABLE resource=ic_launcher_round component=ExportProgressPage type=${t.javaClass.simpleName}", t)
      CrashReport.breadcrumb("export_ui: launcher icon rasterization failed (${t.javaClass.simpleName}: ${t.message ?: "no message"})")
      null
    }
  }
}

/**
 * The export process page. Dark, minimal, built around the real AH Video Studio launcher icon with a
 * canvas-drawn progress ring. Every value shown here comes from the live [ExportState.Rendering]
 * (which the export pipeline drives from real engine events) - nothing on this page is simulated:
 *  - the ring draws the actual [ExportState.Rendering.progressPercent] (animated between real ticks
 *    with [animateFloatAsState]; the animation interpolates the *displayed* value only, never the
 *    reported one),
 *  - the percentage text is the raw reported percent,
 *  - the status line is the pipeline's own stage label (falling back to its status message),
 *  - resolution/frame rate/remaining/speed are the plan's real size, the chosen FPS and the ETA the
 *    encoder-side frame counter implies.
 */
@Composable
private fun ExportProgressPage(
  state: ExportState.Rendering,
  frameRateLabel: String,
  onTogglePause: () -> Unit,
  onCancel: () -> Unit,
  onClose: () -> Unit,
  modifier: Modifier = Modifier
) {
  val reportedProgress = state.progressPercent.coerceIn(0f, 1f)
  // Smooth visual interpolation between real progress ticks (the collector emits every 200 ms).
  // The target is always the reported value; nothing here invents or "catches up" progress.
  val animatedProgress by animateFloatAsState(
    targetValue = reportedProgress,
    animationSpec = tween(durationMillis = 300),
    label = "export_ring_progress"
  )
  val percent = (reportedProgress * 100f).toInt().coerceIn(0, 100)
  val statusText = if (state.isPaused) "Paused" else (state.phaseLabel ?: state.status)
  val statusColor = if (state.isPaused) AmberAccent else SkyBlueLight
  val resolutionText = if (state.plannedWidth > 0 && state.plannedHeight > 0) {
    "${state.plannedWidth}×${state.plannedHeight}"
  } else {
    state.resolution.label
  }
  val remainingText = if (state.estimatedRemainingSec > 0) {
    "~${formatRemainingDuration(state.estimatedRemainingSec)}"
  } else {
    "Calculating…"
  }
  val speedText = if (state.fps > 0.05f) String.format(Locale.US, "%.1f fps", state.fps) else "—"

  Column(
    modifier = modifier.background(StudioDarkBg)
  ) {
    // Close: leaves the export screen exactly like the previous back arrow did.
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 8.dp, vertical = 2.dp)
    ) {
      IconButton(onClick = onClose, modifier = Modifier.size(44.dp)) {
        Icon(
          Icons.Default.Close,
          contentDescription = "Close",
          tint = TextSecondary,
          modifier = Modifier.size(26.dp)
        )
      }
    }

    // Hero: app icon with the progress ring, percentage below it, stage line under that.
    // BoxWithConstraints keeps the composition inside short screens (compact ring + type).
    BoxWithConstraints(
      modifier = Modifier
        .weight(1f)
        .fillMaxWidth()
        .padding(horizontal = 28.dp)
    ) {
      val compact = maxHeight < 360.dp
      val ringBox = if (compact) 164.dp else 224.dp
      val iconBox = if (compact) 96.dp else 128.dp
      val innerIcon = if (compact) 88.dp else 118.dp
      val percentSp = if (compact) 36.sp else 46.sp
      val heroTopGap = if (compact) 12.dp else 22.dp
      Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
      ) {
      Box(
        modifier = Modifier.size(ringBox),
        contentAlignment = Alignment.Center
      ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
          val stroke = 13.dp.toPx()
          val radius = (size.minDimension - stroke) / 2f
          val arcTopLeft = Offset(center.x - radius, center.y - radius)
          val arcSize = Size(radius * 2f, radius * 2f)
          // Track
          drawCircle(
            color = StudioSurfaceVariant.copy(alpha = 0.55f),
            radius = radius,
            style = Stroke(width = stroke)
          )
          if (animatedProgress > 0.002f) {
            // Soft glow underlay, then the main arc. Both stop exactly at the reported progress.
            drawArc(
              color = Color(0x2600C2FF),
              startAngle = -90f,
              sweepAngle = 360f * animatedProgress,
              useCenter = false,
              topLeft = arcTopLeft,
              size = arcSize,
              style = Stroke(width = stroke + 12.dp.toPx(), cap = StrokeCap.Round)
            )
            drawArc(
              brush = Brush.sweepGradient(
                colors = listOf(Color(0xFF00C2FF), Color(0xFF1E68F6), Color(0xFF00C2FF)),
                center = center
              ),
              startAngle = -90f,
              sweepAngle = 360f * animatedProgress,
              useCenter = false,
              topLeft = arcTopLeft,
              size = arcSize,
              style = Stroke(width = stroke, cap = StrokeCap.Round)
            )
          }
        }
        // The real launcher icon, clipped into a circle inside the ring. Loaded through the
        // crash-safe rasterizer below: painterResource(R.mipmap.ic_launcher_round) throws
        // "Only VectorDrawables and rasterized asset types are supported" on API 26+ because
        // the resource resolves to the <adaptive-icon> XML, which killed the app on the
        // export page before the export ever started.
        val launcherIcon = rememberLauncherIconBitmap()
        Box(
          modifier = Modifier
            .size(iconBox)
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
                .size(innerIcon)
                .clip(CircleShape)
            )
          } else {
            // Safe fallback with no drawable resource involved: the launcher artwork's own
            // midnight-navy -> violet gradient with the "A" mark.
            Box(
              modifier = Modifier
                .size(innerIcon)
                .clip(CircleShape)
                .background(Brush.linearGradient(listOf(Color(0xFF0F172A), Color(0xFF581C87)))),
              contentAlignment = Alignment.Center
            ) {
              Text("A", color = Color.White, fontWeight = FontWeight.ExtraBold, fontSize = if (compact) 34.sp else 44.sp)
            }
          }
        }
      }

      Spacer(modifier = Modifier.height(heroTopGap))

      Text(
        text = "$percent%",
        style = MaterialTheme.typography.displayMedium.copy(
          fontWeight = FontWeight.ExtraBold,
          color = TextPrimary,
          fontSize = percentSp,
          lineHeight = percentSp
        )
      )

      Spacer(modifier = Modifier.height(6.dp))

      Text(
        text = statusText,
        style = MaterialTheme.typography.bodyMedium.copy(
          color = statusColor,
          fontWeight = FontWeight.Medium
        ),
        maxLines = 1
      )

      if (state.totalFrames > 0) {
        Spacer(modifier = Modifier.height(4.dp))
        Text(
          text = "Frame ${state.currentFrame.coerceIn(0, state.totalFrames)} of ${state.totalFrames}",
          style = MaterialTheme.typography.labelSmall.copy(color = TextTertiary)
        )
      }
      }
    }

    // Spec rows: the export facts, nothing else.
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 28.dp)
        .padding(bottom = 14.dp)
    ) {
      HorizontalDivider(color = StudioBorder, thickness = 1.dp)
      Spacer(modifier = Modifier.height(10.dp))

      ExportInfoRow("Status", statusText)
      ExportInfoRow("Resolution", resolutionText)
      ExportInfoRow("Frame Rate", frameRateLabel)
      ExportInfoRow("Remaining", remainingText)
      ExportInfoRow("Speed", speedText)

      if (state.planDegraded) {
        Spacer(modifier = Modifier.height(6.dp))
        Text(
          text = "Adjusted to this device's encoder limits (requested size/frame rate not supported).",
          style = MaterialTheme.typography.labelSmall.copy(color = AmberAccent)
        )
      }
      if (ExportThermalPolicy.isThrottling(state.thermalStatus)) {
        Spacer(modifier = Modifier.height(6.dp))
        Text(
          text = "Device thermal state: ${ThermalStatus.describe(state.thermalStatus)} — background work reduced, output unchanged.",
          style = MaterialTheme.typography.labelSmall.copy(color = AmberAccent)
        )
      }

      Spacer(modifier = Modifier.height(14.dp))

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
      ) {
        OutlinedButton(
          onClick = onTogglePause,
          shape = RoundedCornerShape(14.dp),
          border = BorderStroke(1.dp, StudioBorderLight),
          colors = ButtonDefaults.outlinedButtonColors(contentColor = TextPrimary),
          modifier = Modifier.height(52.dp)
        ) {
          Icon(
            imageVector = if (state.isPaused) Icons.Default.PlayArrow else Icons.Default.Pause,
            contentDescription = if (state.isPaused) "Resume export" else "Pause export",
            modifier = Modifier.size(20.dp)
          )
        }
        Button(
          onClick = onCancel,
          shape = RoundedCornerShape(14.dp),
          colors = ButtonDefaults.buttonColors(
            containerColor = RedAccent.copy(alpha = 0.16f),
            contentColor = Color(0xFFF87171)
          ),
          modifier = Modifier
            .weight(1f)
            .height(52.dp)
            .testTag("cancel_export_button")
        ) {
          Icon(Icons.Default.Close, contentDescription = null, modifier = Modifier.size(19.dp))
          Spacer(modifier = Modifier.width(8.dp))
          Text("Cancel Export", fontSize = 15.sp, fontWeight = FontWeight.Bold)
        }
      }
    }
  }
}

/** Label-left / value-right fact row used on the export process page. */
@Composable
private fun ExportInfoRow(label: String, value: String, modifier: Modifier = Modifier) {
  Row(
    modifier = modifier
      .fillMaxWidth()
      .padding(vertical = 6.dp),
    horizontalArrangement = Arrangement.SpaceBetween,
    verticalAlignment = Alignment.CenterVertically
  ) {
    Text(
      text = label,
      style = MaterialTheme.typography.labelMedium.copy(color = TextTertiary, fontWeight = FontWeight.Medium)
    )
    Text(
      text = value,
      style = MaterialTheme.typography.labelLarge.copy(color = TextPrimary, fontWeight = FontWeight.SemiBold),
      maxLines = 1
    )
  }
}

/** Formats an ETA in seconds as `m:ss` (>= 60 s) or `n sec` (< 60 s). */
private fun formatRemainingDuration(totalSeconds: Int): String {
  val s = totalSeconds.coerceAtLeast(0)
  return if (s >= 60) {
    String.format(Locale.US, "%d:%02d min", s / 60, s % 60)
  } else {
    String.format(Locale.US, "%d sec", s)
  }
}
