package com.example.ui.components.text

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.OfflineBolt
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ahstudio.captions.android.CaptionsGraph
import com.ahstudio.captions.recognition.ProviderAvailability
import com.ahstudio.captions.recognition.providers.OfflineWhisperSpeechEngine
import com.ahstudio.captions.model.WhisperSmallModelManager
import com.ahstudio.captions.subtitle.SubtitleFormat
import com.example.domain.model.TextClip
import com.example.engine.captions.TimelineCaptionPlanner
import com.example.engine.captions.CaptionAudioSourceMode
import com.example.engine.captions.CaptionPacingPreset
import com.example.engine.captions.CaptionStyleCatalog
import com.example.ui.StudioViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
private fun WhisperSmallDownloadCard(
  state: WhisperSmallModelManager.State,
  tinyAvailable: Boolean,
  useTiny: Boolean,
  busy: Boolean,
  onCancel: () -> Unit,
  onRetry: () -> Unit,
  onUseTiny: () -> Unit
) {
  val phase = state.phase
  val running = phase in setOf(WhisperSmallModelManager.Phase.CHECKING, WhisperSmallModelManager.Phase.DOWNLOADING,
    WhisperSmallModelManager.Phase.VERIFYING, WhisperSmallModelManager.Phase.INITIALIZING)
  val failed = phase == WhisperSmallModelManager.Phase.FAILED || phase == WhisperSmallModelManager.Phase.CANCELLED
  val mb = 1024.0 * 1024.0
  val pct = if (state.total > 0) (state.downloaded.toDouble() / state.total * 100).coerceIn(0.0, 100.0) else 0.0
  Surface(shape = RoundedCornerShape(12.dp), color = Color(0xFF102E3A), modifier = Modifier.fillMaxWidth()) {
    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
      Text(WhisperSmallModelManager.MODEL_NAME, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp)
      val label = when (phase) {
        WhisperSmallModelManager.Phase.IDLE -> "Preparing…"
        WhisperSmallModelManager.Phase.CHECKING -> "Checking installed model…"
        WhisperSmallModelManager.Phase.DOWNLOADING -> "Downloading${if (state.metered) " • mobile/metered data" else ""}"
        WhisperSmallModelManager.Phase.VERIFYING -> "Verifying checksum and compatibility…"
        WhisperSmallModelManager.Phase.INITIALIZING -> "Loading model and testing inference…"
        WhisperSmallModelManager.Phase.READY -> if (useTiny) "Small ready • Tiny selected" else "Ready • using Whisper Small"
        WhisperSmallModelManager.Phase.FAILED -> "Setup failed"
        WhisperSmallModelManager.Phase.CANCELLED -> "Download cancelled"
      }
      Text(label, color = if (failed) Color(0xFFFCA5A5) else Color(0xFF94E2C4), fontSize = 11.sp)
      if (phase == WhisperSmallModelManager.Phase.DOWNLOADING) {
        LinearProgressIndicator(progress = { (state.downloaded.toFloat() / state.total.coerceAtLeast(1L)).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
        Text(String.format(java.util.Locale.US, "%.1f%% • %.1f / %.1f MiB • %.1f MiB remaining • %.2f MiB/s",
          pct, state.downloaded / mb, state.total / mb, (state.total - state.downloaded).coerceAtLeast(0) / mb,
          state.bytesPerSecond / mb), color = Color(0xFFCBD5E1), fontSize = 10.sp)
      }
      if (phase != WhisperSmallModelManager.Phase.READY) {
        Text("Automatic download: ~181 MiB. Mobile data may be used. Partial downloads resume when supported.", color = Color(0xFFCBD5E1), fontSize = 10.sp)
      }
      if (state.message.isNotBlank() && failed) Text(state.message, color = Color(0xFFFCA5A5), fontSize = 11.sp)
      if (useTiny && failed) Text("Using bundled Whisper Tiny instead; Small is not ready.", color = Color(0xFFFCD34D), fontSize = 11.sp)
      if (running || failed) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          if (running) TextButton(onClick = onCancel) { Text("Cancel") }
          if (failed) {
            TextButton(onClick = onRetry, enabled = !busy) { Text("Retry Small") }
            if (tinyAvailable && !useTiny) TextButton(onClick = onUseTiny, enabled = !busy) { Text("Use Tiny") }
          }
        }
      }
    }
  }
}

/** Offline-first caption setup, review and editing panel. */
@Composable
fun AutoCaptionsPanel(
  viewModel: StudioViewModel,
  onClose: () -> Unit,
  modifier: Modifier = Modifier
) {
  val context = LocalContext.current
  val clipboardManager = LocalClipboardManager.current
  val coroutineScope = rememberCoroutineScope()
  val timeline by viewModel.timelineEngine.timeline.collectAsState()
  val playheadMs by viewModel.timelineEngine.currentPositionMs.collectAsState()

  val captionsGraph = remember(context) { CaptionsGraph.get(context) }
  val whisperAvailability by captionsGraph.offlineWhisper.availability.collectAsState()
  val isPrewarmed by captionsGraph.offlineWhisper.isPrewarmed.collectAsState()
  val smallState by captionsGraph.smallModelManager.state.collectAsState()
  var useTiny by remember { mutableStateOf(false) }

  // App-scoped manager coalesces repeated opens and resumes an existing partial transfer.
  LaunchedEffect(Unit) {
    captionsGraph.offlineWhisper.refreshAvailability()
    captionsGraph.androidOnDevice.refreshAvailability()
    captionsGraph.smallModelManager.ensureStarted()
  }

  val spokenLanguages = remember {
    listOf("Auto Detect", "Urdu", "English", "Hindi", "Arabic", "Chinese", "Spanish")
  }
  var selectedSpokenLanguage by remember { mutableStateOf("Auto Detect") }
  var isSpokenLangExpanded by remember { mutableStateOf(false) }

  val outputLanguages = remember {
    listOf(
      "Same as Spoken",
      "Roman Urdu",
      "English",
      "Urdu",
      "Hindi",
      "Arabic",
      "Chinese"
    )
  }
  var selectedOutputLanguage by remember { mutableStateOf("Same as Spoken") }

  var selectedSourceMode by remember { mutableStateOf(CaptionAudioSourceMode.AUTO) }
  var selectedPacing by remember { mutableStateOf(CaptionPacingPreset.STANDARD) }

  val builtInPresets = remember { CaptionStyleCatalog.BUILT_IN_PRESETS }
  var selectedPresetId by remember { mutableStateOf<String?>(builtInPresets.first().id) }

  val installedTemplates = rememberInstalledTextTemplates()
  var selectedTemplateId by remember { mutableStateOf<String?>(null) }

  // 0 = Setup & Style, 1 = Timeline Captions Editor
  var activeSectionTab by remember { mutableIntStateOf(0) }

  var isGenerating by remember { mutableStateOf(false) }
  var activeJob by remember { mutableStateOf<Job?>(null) }

  var detectSpeakers by remember { mutableStateOf(false) }
  val colorCodeSpeakers by viewModel.colorCodeSpeakers.collectAsState()
  var prefixSpeakerNames by remember { mutableStateOf(false) }
  val speakers by viewModel.captionSpeakers.collectAsState()
  val clipSpeakerMap by viewModel.clipSpeakerMap.collectAsState()

  var statusMessage by remember { mutableStateOf<String?>(null) }
  var errorMessage by remember { mutableStateOf<String?>(null) }

  val captionClips = remember(timeline.textClips) {
    timeline.textClips
      .filter { it.autoCaptionRun != null || it.words.isNotEmpty() || it.subtitleStyle != "None" }
      .sortedBy { it.timelineStartMs }
  }

  // Save `.SRT` file to user storage
  val srtExportLauncher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.CreateDocument("application/x-subrip")
  ) { uri ->
    if (uri != null) {
      coroutineScope.launch {
        runCatching {
          val srt = viewModel.exportTimelineSubtitles(SubtitleFormat.SRT)
          context.contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use {
            it.write(srt)
          }
          Toast.makeText(context, "Exported .SRT subtitles", Toast.LENGTH_SHORT).show()
        }.onFailure {
          errorMessage = "Export failed: ${it.message}"
        }
      }
    }
  }

  val panelBackground = Brush.verticalGradient(
    colors = listOf(
      Color(0xFF0D2538),
      Color(0xFF092925)
    )
  )

  val whisperReady = whisperAvailability is ProviderAvailability.Available
  val androidOnDeviceReady = captionsGraph.androidOnDevice.availability.value is ProviderAvailability.Available
  val offlineReady = smallState.phase == WhisperSmallModelManager.Phase.READY || whisperReady || androidOnDeviceReady

  Column(
    modifier = modifier
      .fillMaxWidth()
      .heightIn(max = 520.dp)
      .clip(RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
      .background(panelBackground)
      .border(1.dp, Color(0xFF1E404E), RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
      .padding(horizontal = 14.dp, vertical = 8.dp)
      .testTag("auto_captions_panel")
  ) {
    // ── Header Row: Close + Offline Engine Badge + Spoken Language Selector ──
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .padding(bottom = 6.dp),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
      ) {
        IconButton(
          onClick = {
            if (isGenerating) {
              activeJob?.cancel()
              viewModel.cancelAutoCaptions()
            }
            onClose()
          },
          modifier = Modifier
            .size(30.dp)
            .testTag("auto_captions_close_btn")
        ) {
          Icon(
            imageVector = Icons.Default.Close,
            contentDescription = "Close",
            tint = Color.White,
            modifier = Modifier.size(19.dp)
          )
        }

        // Offline Engine status badge (single bundled model — no picker, no import)
        Surface(
          shape = RoundedCornerShape(12.dp),
          color = if (offlineReady) Color(0xFF064E3B) else Color(0xFF1E3A5F),
          border = BorderStroke(
            1.dp,
            if (offlineReady) Color(0xFF10B981) else Color(0xFF38BDF8)
          )
        ) {
          Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
          ) {
            Icon(
              imageVector = Icons.Default.OfflineBolt,
              contentDescription = null,
              tint = if (offlineReady) Color(0xFF34D399) else Color(0xFF38BDF8),
              modifier = Modifier.size(13.dp)
            )
            val badgeText = when {
              useTiny && whisperReady && isPrewarmed -> "Tiny Ready"
              useTiny && whisperReady -> "Tiny selected"
              smallState.phase == WhisperSmallModelManager.Phase.READY -> "Small Ready"
              whisperReady -> "Tiny available"
              androidOnDeviceReady -> "Device Speech"
              else -> "Offline Unavailable"
            }
            Text(
              text = badgeText,
              color = Color.White,
              fontSize = 10.sp,
              fontWeight = FontWeight.SemiBold,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis
            )
          }
        }
      }

      // Spoken Language Selector
      Box {
        Surface(
          shape = RoundedCornerShape(14.dp),
          color = Color(0xFF133644),
          border = BorderStroke(1.dp, Color(0xFF10B981)),
          modifier = Modifier
            .clickable { isSpokenLangExpanded = !isSpokenLangExpanded }
            .testTag("spoken_language_selector")
        ) {
          Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
          ) {
            Text(
              text = "Spoken: $selectedSpokenLanguage",
              color = Color.White,
              fontSize = 11.sp,
              fontWeight = FontWeight.SemiBold
            )
            Icon(
              imageVector = Icons.Default.KeyboardArrowDown,
              contentDescription = "Select Spoken Language",
              tint = Color(0xFF10B981),
              modifier = Modifier.size(15.dp)
            )
          }
        }

        DropdownMenu(
          expanded = isSpokenLangExpanded,
          onDismissRequest = { isSpokenLangExpanded = false },
          modifier = Modifier.background(Color(0xFF0F2C3A))
        ) {
          spokenLanguages.forEach { lang ->
            DropdownMenuItem(
              text = {
                Text(
                  text = lang,
                  color = if (selectedSpokenLanguage == lang) Color(0xFF10B981) else Color.White,
                  fontWeight = if (selectedSpokenLanguage == lang) FontWeight.Bold else FontWeight.Normal
                )
              },
              onClick = {
                selectedSpokenLanguage = lang
                isSpokenLangExpanded = false
              }
            )
          }
        }
      }
    }

    Text(
      text = "This panel uses Small, or Tiny if you choose it. Other caption entry points may use configured Gemini. Review captions for accuracy.",
      color = Color(0xFFFCD34D),
      fontSize = 10.sp,
      modifier = Modifier.padding(bottom = 6.dp)
    )

    // ── Mode Switcher: Setup & Style vs Timeline Captions Editor ──
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .padding(bottom = 6.dp)
        .clip(RoundedCornerShape(10.dp))
        .background(Color(0xFF0B1F2E))
        .padding(3.dp),
      horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
      val tabs = listOf("Setup & Style", "Captions (${captionClips.size})")
      tabs.forEachIndexed { idx, title ->
        val selected = activeSectionTab == idx
        Box(
          modifier = Modifier
            .weight(1f)
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) Color(0xFF10B981) else Color.Transparent)
            .clickable { activeSectionTab = idx }
            .padding(vertical = 6.dp),
          contentAlignment = Alignment.Center
        ) {
          Text(
            text = title,
            color = if (selected) Color(0xFF06231D) else Color(0xFFCBD5E1),
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
          )
        }
      }
    }

    // ── Main Body ──
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .weight(1f, fill = false)
        .verticalScroll(rememberScrollState()),
      verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
      if (activeSectionTab == 0) {
        WhisperSmallDownloadCard(
          state = smallState,
          tinyAvailable = whisperReady,
          useTiny = useTiny,
          busy = isGenerating,
          onCancel = { captionsGraph.smallModelManager.cancel() },
          onRetry = { useTiny = false; captionsGraph.smallModelManager.ensureStarted() },
          onUseTiny = { useTiny = true; viewModel.prewarmOfflineCaptions() }
        )
        // 1. Audio Source + Pacing Controls
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(8.dp),
          verticalAlignment = Alignment.CenterVertically
        ) {
          Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Audio Source", color = Color(0xFFCBD5E1), fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            Row(
              modifier = Modifier.horizontalScroll(rememberScrollState()),
              horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
              CaptionAudioSourceMode.entries.forEach { mode ->
                val isSelected = selectedSourceMode == mode
                CompactOptionChip(
                  label = mode.displayName,
                  selected = isSelected,
                  onClick = { selectedSourceMode = mode }
                )
              }
            }
          }
        }

        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
          Text("Caption Pacing", color = Color(0xFFCBD5E1), fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
          ) {
            CaptionPacingPreset.entries.forEach { pacing ->
              val isSelected = selectedPacing == pacing
              Surface(
                shape = RoundedCornerShape(9.dp),
                color = if (isSelected) Color(0xFF10B981).copy(alpha = 0.22f) else Color(0xFF102834),
                border = BorderStroke(
                  1.dp,
                  if (isSelected) Color(0xFF10B981) else Color(0xFF1C3B49)
                ),
                modifier = Modifier
                  .weight(1f)
                  .clickable { selectedPacing = pacing }
              ) {
                Text(
                  text = pacing.label,
                  color = if (isSelected) Color(0xFF34D399) else Color.White,
                  fontSize = 11.sp,
                  fontWeight = FontWeight.Bold,
                  modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp)
                )
              }
            }
          }
        }

        // 2. Live Caption Style Presets + Installed Templates
        Column(
          modifier = Modifier.fillMaxWidth(),
          verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
          Text(
            text = "Caption Style & Templates",
            color = Color.White,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold
          )

          Row(
            modifier = Modifier
              .fillMaxWidth()
              .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
          ) {
            builtInPresets.forEach { preset ->
              val isSelected = selectedPresetId == preset.id && selectedTemplateId == null
              Surface(
                shape = RoundedCornerShape(10.dp),
                color = if (isSelected) Color(0xFF10B981).copy(alpha = 0.22f) else Color(0xFF102834),
                border = BorderStroke(
                  width = if (isSelected) 1.5.dp else 1.dp,
                  color = if (isSelected) Color(0xFF10B981) else Color(0xFF1C3B49)
                ),
                modifier = Modifier
                  .width(104.dp)
                  .height(62.dp)
                  .clickable {
                    selectedPresetId = preset.id
                    selectedTemplateId = null
                    val updated = viewModel.applyCaptionPresetLive(preset)
                    if (updated > 0) {
                      statusMessage = "Applied '${preset.name}' to $updated captions."
                    }
                  }
              ) {
                Column(
                  modifier = Modifier
                    .fillMaxSize()
                    .padding(6.dp),
                  verticalArrangement = Arrangement.SpaceBetween,
                  horizontalAlignment = Alignment.CenterHorizontally
                ) {
                  Surface(
                    shape = RoundedCornerShape(4.dp),
                    color = Color(preset.highlightColor).copy(alpha = 0.25f)
                  ) {
                    Text(
                      text = preset.badge,
                      color = Color(preset.highlightColor),
                      fontSize = 9.sp,
                      fontWeight = FontWeight.ExtraBold,
                      modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                    )
                  }
                  Text(
                    text = preset.name,
                    color = Color.White,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center
                  )
                }
              }
            }

            installedTemplates.forEach { template ->
              val isSelected = selectedTemplateId == template.id
              Surface(
                shape = RoundedCornerShape(10.dp),
                color = if (isSelected) Color(0xFF10B981).copy(alpha = 0.22f) else Color(0xFF102834),
                border = BorderStroke(
                  width = if (isSelected) 1.5.dp else 1.dp,
                  color = if (isSelected) Color(0xFF10B981) else Color(0xFF1C3B49)
                ),
                modifier = Modifier
                  .width(104.dp)
                  .height(62.dp)
                  .clickable {
                    selectedTemplateId = template.id
                    selectedPresetId = null
                    val updated = viewModel.applyCaptionTemplateLive(template)
                    if (updated > 0) {
                      statusMessage = "Applied template '${template.name}' to $updated captions."
                    }
                  }
              ) {
                Box(
                  contentAlignment = Alignment.Center,
                  modifier = Modifier.padding(6.dp)
                ) {
                  Text(
                    text = template.name,
                    color = Color.White,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center
                  )
                }
              }
            }
          }
        }

        // 3. Output Script / Language (Offline Roman Urdu & Offline English!)
        Column(
          modifier = Modifier.fillMaxWidth(),
          verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
          ) {
            Text(
              text = "Output Script / Language",
              color = Color.White,
              fontSize = 13.sp,
              fontWeight = FontWeight.SemiBold
            )
            if (selectedOutputLanguage == "Roman Urdu" && captionClips.isNotEmpty()) {
              Text(
                text = "Convert Existing →",
                color = Color(0xFF38BDF8),
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.clickable {
                  coroutineScope.launch {
                    val res = viewModel.aiTools.translateCaptions(timeline.textClips, "Roman Urdu")
                    res.onSuccess { converted ->
                      viewModel.timelineEngine.replaceTimelineKeepingState(
                        timeline.copy(textClips = converted)
                      )
                      statusMessage = "Converted captions to Roman Urdu offline!"
                    }
                  }
                }
              )
            }
          }

          Row(
            modifier = Modifier
              .fillMaxWidth()
              .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
          ) {
            outputLanguages.forEach { lang ->
              val isSelected = selectedOutputLanguage == lang
              FilterChip(
                selected = isSelected,
                onClick = { selectedOutputLanguage = lang },
                label = {
                  Text(
                    text = lang,
                    color = if (isSelected) Color(0xFF092925) else Color.White,
                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                    fontSize = 11.sp
                  )
                },
                colors = FilterChipDefaults.filterChipColors(
                  selectedContainerColor = Color(0xFF10B981),
                  containerColor = Color(0xFF133644)
                ),
                border = FilterChipDefaults.filterChipBorder(
                  borderColor = Color(0xFF1E4557),
                  selectedBorderColor = Color(0xFF10B981),
                  enabled = true,
                  selected = isSelected
                )
              )
            }
          }
        }

        // 4. Speaker Diarization (Offline MFCC + FFT K-Means)
        Row(
          modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween
        ) {
          Text("Detect speakers", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
          Switch(
            checked = detectSpeakers,
            onCheckedChange = { detectSpeakers = it },
            modifier = Modifier.testTag("detect_speakers_switch")
          )
        }

        if (speakers.isNotEmpty()) {
          SpeakerCardsRow(
            speakers = speakers,
            clipCounts = speakers.associate { sp -> sp.id to clipSpeakerMap.count { it.value == sp.id } },
            onColor = { id, argb -> viewModel.setSpeakerColor(id, argb) },
            onRename = { id, name -> viewModel.renameSpeaker(id, name) }
          )
        }
      } else {
        // ── TAB 1: Inline Timeline Captions List, Speech Cleanup & Subtitle Export ──
        TimelineCaptionsEditorSection(
          captionClips = captionClips,
          playheadMs = playheadMs,
          onSeekTo = { ms -> viewModel.seekTo(ms) },
          onUpdateClip = { updated -> viewModel.timelineEngine.updateTextClip(updated) },
          onDeleteClip = { id -> viewModel.deleteClip(id) },
          onTrimFillers = {
            val cut = viewModel.timelineEngine.removeFillerWords()
            statusMessage = if (cut > 0) "Removed $cut filler words from timeline." else "No filler words found."
          },
          onShortenPauses = {
            val cut = viewModel.timelineEngine.removePauses()
            statusMessage = if (cut > 0) "Shortened $cut silent pauses." else "No long pauses (>0.7s) found."
          },
          onCopySrt = {
            val srt = viewModel.exportTimelineSubtitles(SubtitleFormat.SRT)
            clipboardManager.setText(AnnotatedString(srt))
            Toast.makeText(context, "SRT copied to clipboard", Toast.LENGTH_SHORT).show()
          },
          onExportSrtFile = {
            srtExportLauncher.launch("captions_${System.currentTimeMillis()}.srt")
          },
          onClearAll = {
            val removed = viewModel.timelineEngine.clearAutoCaptionBatch()
            statusMessage = if (removed > 0) "Cleared $removed auto-generated captions." else null
          }
        )
      }

      // Progress display moved to the single floating circular indicator
      // (AutoCaptionsFloatingProgress in EditorScreen) — the old horizontal 0–100% bar,
      // its percentage text and stage line were removed. The real progress state still
      // flows: generation reports into viewModel.autoCaptionsIndicator (single source of
      // truth), which drives that overlay.

      if (statusMessage != null) {
        Text(
          text = statusMessage ?: "",
          color = Color(0xFF38BDF8),
          fontSize = 12.sp,
          modifier = Modifier.padding(top = 2.dp)
        )
      }

      if (errorMessage != null) {
        Surface(
          shape = RoundedCornerShape(8.dp),
          color = Color(0x33EF4444),
          border = BorderStroke(1.dp, Color(0xFFEF4444)),
          modifier = Modifier.fillMaxWidth()
        ) {
          Text(
            text = errorMessage ?: "",
            color = Color(0xFFFCA5A5),
            fontSize = 12.sp,
            modifier = Modifier.padding(10.dp)
          )
        }
      }
    }

    Spacer(modifier = Modifier.height(8.dp))

    // ── Bottom Action Row: Instant Generate Captions + Cancel ──
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(8.dp),
      verticalAlignment = Alignment.CenterVertically
    ) {
      Button(
        onClick = {
          if (isGenerating) return@Button
          val hasMedia = timeline.videoClips.isNotEmpty() ||
            timeline.overlayClips.isNotEmpty() ||
            timeline.audioClips.isNotEmpty()
          if (!hasMedia) {
            errorMessage = "No media on timeline: Import a video or audio clip first to generate captions."
            return@Button
          }

          isGenerating = true
          errorMessage = null
          statusMessage = null
          // Real progress lives in the ViewModel's single-source-of-truth indicator state,
          // which drives the floating circular progress overlay. Starts at 0% — no seeded
          // or fake fraction anymore.
          viewModel.beginAutoCaptionsIndicator()

          val chosenPreset = CaptionStyleCatalog.findById(selectedPresetId)
          val chosenTemplate = installedTemplates.firstOrNull { it.id == selectedTemplateId }

          activeJob = coroutineScope.launch {
            try {
              val result = viewModel.generateOfflineAutoCaptions(
                spokenLanguage = selectedSpokenLanguage,
                outputLanguage = selectedOutputLanguage,
                sourceMode = selectedSourceMode,
                pacing = selectedPacing,
                detectSpeakers = detectSpeakers,
                colorCodeSpeakers = colorCodeSpeakers,
                prefixSpeakerLabels = prefixSpeakerNames,
                builtInPreset = if (chosenTemplate == null) chosenPreset else null,
                installedTemplate = chosenTemplate,
                preferredProviderId = if (useTiny) OfflineWhisperSpeechEngine.PROVIDER_ID else OfflineWhisperSpeechEngine.SMALL_PROVIDER_ID,
                onProgress = { frac, stage ->
                  viewModel.updateAutoCaptionsIndicator(frac, stage)
                }
              )

              result.fold(
                onSuccess = { summary ->
                  // Captions generated AND inserted: ring reaches the real 100% and the
                  // indicator auto-closes (scheduled by the ViewModel).
                  viewModel.completeAutoCaptionsIndicator()
                  val secStr = String.format("%.2fs", summary.elapsedMs / 1000.0)
                  val spkInfo = if (detectSpeakers && summary.speakerCount > 1) {
                    " • ${summary.speakerCount} speakers"
                  } else {
                    ""
                  }
                  statusMessage = "Generated ${summary.clipCount} captions in $secStr$spkInfo"
                  errorMessage = summary.notice
                  // Full integration: jump straight to the captions list so the result is visible.
                  if (summary.clipCount > 0) activeSectionTab = 1
                },
                onFailure = { err ->
                  // Close the floating indicator without any completion state; the panel
                  // keeps showing the error as before.
                  viewModel.failAutoCaptionsIndicator(err.message ?: "Could not generate captions for this clip.")
                  statusMessage = null
                  errorMessage = err.message ?: "Could not generate captions for this clip."
                }
              )
            } catch (_: CancellationException) {
              viewModel.cancelAutoCaptionsIndicator()
              statusMessage = "Caption generation cancelled."
            } catch (e: Exception) {
              viewModel.failAutoCaptionsIndicator(e.message ?: "Unexpected error during caption generation.")
              statusMessage = null
              errorMessage = e.message ?: "Unexpected error during caption generation."
            } finally {
              isGenerating = false
              activeJob = null
            }
          }
        },
        enabled = !isGenerating && (smallState.phase == WhisperSmallModelManager.Phase.READY || (useTiny && whisperReady)),
        shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.buttonColors(
          containerColor = Color(0xFF10B981),
          disabledContainerColor = Color(0xFF10B981).copy(alpha = 0.45f)
        ),
        modifier = Modifier
          .weight(1f)
          .height(46.dp)
          .testTag("generate_captions_btn")
      ) {
        if (isGenerating) {
          // Progress display itself lives in the single floating circular indicator; the
          // button only reflects the busy state (no duplicate spinner here).
          Text(
            text = "Generating...",
            color = Color.White,
            fontWeight = FontWeight.Bold,
            fontSize = 14.sp
          )
        } else {
          Icon(
            imageVector = Icons.Default.Subtitles,
            contentDescription = null,
            tint = Color.White,
            modifier = Modifier.size(18.dp)
          )
          Spacer(modifier = Modifier.width(8.dp))
          Text(
            text = if (captionClips.isEmpty()) "Generate Captions" else "Regenerate Captions",
            color = Color.White,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold
          )
        }
      }

      if (isGenerating) {
        OutlinedButton(
          onClick = {
            activeJob?.cancel()
            viewModel.cancelAutoCaptions()
            viewModel.cancelAutoCaptionsIndicator()
          },
          shape = RoundedCornerShape(12.dp),
          border = BorderStroke(1.dp, Color(0xFFEF4444)),
          modifier = Modifier.height(46.dp)
        ) {
          Text("Cancel", color = Color(0xFFFCA5A5), fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
      }
    }
  }
}

@Composable
private fun CompactOptionChip(
  label: String,
  selected: Boolean,
  onClick: () -> Unit
) {
  Surface(
    shape = RoundedCornerShape(8.dp),
    color = if (selected) Color(0xFF10B981) else Color(0xFF133644),
    border = BorderStroke(1.dp, if (selected) Color(0xFF10B981) else Color(0xFF1E4557)),
    modifier = Modifier.clickable(onClick = onClick)
  ) {
    Text(
      text = label,
      color = if (selected) Color(0xFF06231D) else Color.White,
      fontSize = 11.sp,
      fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
      modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
    )
  }
}

@Composable
private fun TimelineCaptionsEditorSection(
  captionClips: List<TextClip>,
  playheadMs: Long,
  onSeekTo: (Long) -> Unit,
  onUpdateClip: (TextClip) -> Unit,
  onDeleteClip: (String) -> Unit,
  onTrimFillers: () -> Unit,
  onShortenPauses: () -> Unit,
  onCopySrt: () -> Unit,
  onExportSrtFile: () -> Unit,
  onClearAll: () -> Unit
) {
  var editingClipId by remember { mutableStateOf<String?>(null) }
  var editDraft by remember { mutableStateOf("") }

  if (captionClips.isEmpty()) {
    Box(
      modifier = Modifier
        .fillMaxWidth()
        .height(110.dp)
        .clip(RoundedCornerShape(12.dp))
        .background(Color(0xFF102834))
        .border(1.dp, Color(0xFF1C3B49), RoundedCornerShape(12.dp))
        .padding(16.dp),
      contentAlignment = Alignment.Center
    ) {
      Text(
        text = "No captions yet. Tap Generate Captions below.",
        color = Color(0xFF94A3B8),
        fontSize = 12.sp,
        textAlign = TextAlign.Center
      )
    }
    return
  }

  Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    // Quick Speech Cleanup & Export Toolbar
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .horizontalScroll(rememberScrollState()),
      horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
      AssistActionChip("Trim Fillers", Icons.Default.GraphicEq, onTrimFillers)
      AssistActionChip("Shorten Pauses", Icons.Default.GraphicEq, onShortenPauses)
      AssistActionChip("Copy .SRT", Icons.Default.ContentCopy, onCopySrt)
      AssistActionChip("Save .SRT", Icons.Default.Download, onExportSrtFile)
      AssistActionChip("Clear All", Icons.Default.Delete, onClearAll, tint = Color(0xFFFCA5A5))
    }

    // Caption Rows
    captionClips.forEach { clip ->
      val isActiveAtPlayhead =
        playheadMs >= clip.timelineStartMs && playheadMs < (clip.timelineStartMs + clip.durationMs)
      val isEditing = editingClipId == clip.id

      Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (isActiveAtPlayhead) Color(0xFF123B39) else Color(0xFF102834),
        border = BorderStroke(
          1.dp,
          if (isActiveAtPlayhead) Color(0xFF10B981) else Color(0xFF1C3B49)
        ),
        modifier = Modifier
          .fillMaxWidth()
          .clickable { onSeekTo(clip.timelineStartMs) }
      ) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
          ) {
            Text(
              text = "${formatCaptionTime(clip.timelineStartMs)} → ${formatCaptionTime(clip.timelineStartMs + clip.durationMs)}",
              color = if (isActiveAtPlayhead) Color(0xFF34D399) else Color(0xFF94A3B8),
              fontSize = 10.sp,
              fontWeight = FontWeight.SemiBold
            )

            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
              IconButton(
                onClick = {
                  if (isEditing) {
                    val trimmed = editDraft.trim()
                    if (trimmed.isNotEmpty()) {
                      val rebuiltWords = TimelineCaptionPlanner.estimatedWordTimings(trimmed, clip.durationMs)
                      onUpdateClip(clip.copy(text = trimmed, words = rebuiltWords))
                    }
                    editingClipId = null
                  } else {
                    editDraft = clip.text
                    editingClipId = clip.id
                  }
                },
                modifier = Modifier.size(24.dp)
              ) {
                Icon(
                  imageVector = if (isEditing) Icons.Default.Check else Icons.Default.Edit,
                  contentDescription = if (isEditing) "Save caption" else "Edit caption",
                  tint = if (isEditing) Color(0xFF34D399) else Color(0xFFCBD5E1),
                  modifier = Modifier.size(15.dp)
                )
              }

              IconButton(
                onClick = { onDeleteClip(clip.id) },
                modifier = Modifier.size(24.dp)
              ) {
                Icon(
                  imageVector = Icons.Default.Delete,
                  contentDescription = "Delete caption",
                  tint = Color(0xFFFCA5A5),
                  modifier = Modifier.size(15.dp)
                )
              }
            }
          }

          if (isEditing) {
            Spacer(Modifier.height(4.dp))
            OutlinedTextField(
              value = editDraft,
              onValueChange = { editDraft = it },
              textStyle = TextStyle(color = Color.White, fontSize = 13.sp),
              modifier = Modifier.fillMaxWidth()
            )
          } else {
            Text(
              text = clip.text,
              color = Color.White,
              fontSize = 13.sp,
              fontWeight = FontWeight.Medium,
              modifier = Modifier.padding(top = 2.dp)
            )
          }
        }
      }
    }
  }
}

@Composable
private fun AssistActionChip(
  label: String,
  icon: androidx.compose.ui.graphics.vector.ImageVector,
  onClick: () -> Unit,
  tint: Color = Color(0xFF34D399)
) {
  Surface(
    shape = RoundedCornerShape(8.dp),
    color = Color(0xFF133644),
    border = BorderStroke(1.dp, Color(0xFF1E4557)),
    modifier = Modifier.clickable(onClick = onClick)
  ) {
    Row(
      modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
      Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(13.dp))
      Text(label, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Medium)
    }
  }
}

private fun formatCaptionTime(ms: Long): String {
  val safe = ms.coerceAtLeast(0L)
  val totalSec = safe / 1000L
  val min = totalSec / 60L
  val sec = totalSec % 60L
  val tenths = (safe % 1000L) / 100L
  return String.format("%02d:%02d.%d", min, sec, tenths)
}

@Composable
private fun SpeakerCardsRow(
  speakers: List<com.ahstudio.captions.core.model.CaptionSpeaker>,
  clipCounts: Map<String, Int>,
  onColor: (String, Long) -> Unit,
  onRename: (String, String) -> Unit,
) {
  val palette = remember { listOf(0xFF4FC3F7, 0xFFFFB74D, 0xFF81C784, 0xFFF06292, 0xFFBA68C8, 0xFFFFF176) }
  var editing by remember { mutableStateOf<String?>(null) }
  var draft by remember { mutableStateOf("") }
  Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
    speakers.forEach { sp ->
      Surface(shape = RoundedCornerShape(10.dp), color = Color(0xFF151C2C), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(8.dp)) {
          Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(14.dp).clip(CircleShape).background(Color(sp.colorArgb)))
            Spacer(Modifier.width(8.dp))
            if (editing == sp.id) {
              OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                singleLine = true,
                modifier = Modifier.weight(1f).height(48.dp),
                textStyle = TextStyle(fontSize = 12.sp, color = Color.White),
              )
              TextButton(onClick = { onRename(sp.id, draft); editing = null }) { Text("Save", fontSize = 11.sp) }
            } else {
              Text(
                sp.label,
                color = Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f).clickable { draft = sp.label; editing = sp.id },
              )
              Text("${clipCounts[sp.id] ?: 0} captions", color = Color(0xFF9CA3AF), fontSize = 10.sp)
            }
          }
          Spacer(Modifier.height(6.dp))
          Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            palette.forEach { c ->
              Box(
                Modifier.size(22.dp)
                  .clip(CircleShape)
                  .background(Color(c))
                  .border(if (c == sp.colorArgb) 2.dp else 0.dp, Color.White, CircleShape)
                  .clickable { onColor(sp.id, c) }
              )
            }
          }
        }
      }
    }
  }
}
