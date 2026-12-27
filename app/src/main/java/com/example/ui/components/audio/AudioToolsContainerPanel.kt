package com.example.ui.components.audio

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.engine.audio.AudioMediaImporter
import com.example.ui.StudioViewModel
import com.example.ui.theme.CyanAccent
import com.example.ui.theme.StudioDark
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class AudioMainToolItem(
  val id: String,
  val name: String,
  val iconEmoji: String,
  val subPanel: AudioSubPanel? = null
)

@Composable
fun AudioToolsContainerPanel(
  viewModel: StudioViewModel,
  onClose: () -> Unit,
  modifier: Modifier = Modifier
) {
  val context = LocalContext.current
  val coroutineScope = rememberCoroutineScope()

  var currentSubPanel by remember { mutableStateOf(AudioSubPanel.MAIN_GRID) }

  // Shared state between Record and child panels
  var activeVoiceEffect by remember { mutableStateOf<VoiceChangerItem?>(null) }
  var voiceEnhanceEnabled by remember { mutableStateOf(false) }
  var voiceEnhanceLevel by remember { mutableStateOf(60) }

  // File picker launcher for Upload Audio
  val filePickerLauncher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.GetContent()
  ) { uri: Uri? ->
    if (uri != null) {
      coroutineScope.launch {
        try {
          // getType() may return null for arbitrary content providers; "" then routes the pick
          // into the audio branch, where AudioMediaImporter measures the real tracks instead of
          // trusting the declared MIME — a null/odd MIME must still import as audio.
          val mime = context.contentResolver.getType(uri) ?: ""
          val isVideo = mime.startsWith("video/")

          val imported = withContext(Dispatchers.IO) {
            if (isVideo) {
              val extracted = viewModel.audioEngine.extractAudioFromVideo(uri.toString(), persist = true)
              if (extracted == null) {
                // A valid video may use an audio codec MediaMuxer cannot copy into M4A. The
                // timeline can still play the audio stream of the imported original container.
                AudioMediaImporter.copyFromPicker(context, uri)
              } else {
                try {
                  AudioMediaImporter.measure(context, extracted)
                } catch (e: Exception) {
                  extracted.delete()
                  throw e
                }
              }
            } else AudioMediaImporter.copyFromPicker(context, uri)
          }

          // Waveform failure must not fail the import: AudioEngine.extractWaveformFromFile
          // delegates to AudioWaveformManager.extractWaveformFromFile, which catches every
          // Exception and returns emptyList (logged there, never fabricated), so this call
          // cannot throw for an undecodable file and the clip simply renders waveform-less.
          val waveform = withContext(Dispatchers.IO) {
            viewModel.audioEngine.extractWaveformFromFile(imported.file)
          }

          viewModel.timelineEngine.addAudioClip(
            title = if (isVideo) "Extracted Audio" else "Imported Audio",
            durationMs = imported.durationMs,
            uri = imported.file.absolutePath,
            waveformData = waveform
          )

          Toast.makeText(context, "Audio imported & added to timeline!", Toast.LENGTH_SHORT).show()
          onClose() // Automatically close panel
        } catch (e: Exception) {
          Toast.makeText(context, "Import failed: ${e.message}", Toast.LENGTH_SHORT).show()
        }
      }
    }
  }

  val mainTools = remember {
    listOf(
      AudioMainToolItem("upload", "Upload Audio", "🎵", null),
      AudioMainToolItem("sounds", "Sounds", "🔊", AudioSubPanel.SOUNDS_LIBRARY),
      AudioMainToolItem("record", "Record", "🎙️", AudioSubPanel.RECORD),
      AudioMainToolItem("text_to_audio", "Text to Audio", "🗣️", AudioSubPanel.TEXT_TO_AUDIO),
      AudioMainToolItem("music", "Music", "🎶", AudioSubPanel.MUSIC_LIBRARY),
      AudioMainToolItem("master", "Master", "🎛️", AudioSubPanel.MASTER),
      AudioMainToolItem("copyright", "Audio Inspector", "©️", AudioSubPanel.COPYRIGHT_CHECK)
    )
  }

  // Record Voiceover stacks header + live visualizer + big record button + hint + 5-item
  // toolbar (~330dp). The old 240dp cap left ~110dp for the recording area, which coerced the
  // record button into a tiny unrecognizable sliver and hid the hint text, so RECORD gets the
  // same raised cap as MASTER. EditorScreen still clamps the whole panel to ~37% of the editor
  // height, so this stays bounded on every device.
  Box(modifier = modifier.fillMaxWidth().heightIn(min = 180.dp, max = if (currentSubPanel == AudioSubPanel.MASTER || currentSubPanel == AudioSubPanel.RECORD) 400.dp else 240.dp)) {
    AnimatedContent(
      targetState = currentSubPanel,
      transitionSpec = { fadeIn() togetherWith fadeOut() },
      label = "AudioSubPanelTransition"
    ) { panel ->
      when (panel) {
        AudioSubPanel.MAIN_GRID -> {
          // Section 1: Audio Tools Main Panel (3-column × 2-row grid, 7 tools, responsive, small close icon)
          Column(
            modifier = Modifier
              .fillMaxSize()
              .background(StudioDark)
          ) {
            // Header with Title & Small ❌ Close icon
            Row(
              modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF0F1523))
                .padding(horizontal = 14.dp, vertical = 8.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.SpaceBetween
            ) {
              Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
              ) {
                Box(
                  modifier = Modifier
                    .size(26.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF1E283E)),
                  contentAlignment = Alignment.Center
                ) {
                  Icon(
                    imageVector = Icons.Default.Audiotrack,
                    contentDescription = null,
                    tint = CyanAccent,
                    modifier = Modifier.size(15.dp)
                  )
                }
                Text(
                  text = "Audio Tools",
                  color = Color.White,
                  fontSize = 14.sp,
                  fontWeight = FontWeight.Bold
                )
              }

              // Small ❌ Close icon - immediately closes the panel
              IconButton(
                onClick = onClose,
                modifier = Modifier
                  .size(30.dp)
                  .clip(CircleShape)
                  .background(Color(0xFF1E283E))
              ) {
                Icon(
                  imageVector = Icons.Default.Close,
                  contentDescription = "Close Audio Tools",
                  tint = Color.White,
                  modifier = Modifier.size(16.dp)
                )
              }
            }

            Divider(color = Color(0xFF1E283E), thickness = 0.5.dp)

            // 3-column grid for the 7 tools
            LazyVerticalGrid(
              columns = GridCells.Fixed(3),
              modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(horizontal = 10.dp, vertical = 8.dp),
              horizontalArrangement = Arrangement.spacedBy(8.dp),
              verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
              items(mainTools, key = { it.id }) { tool ->
                Surface(
                  shape = RoundedCornerShape(12.dp),
                  color = Color(0xFF151C2C),
                  border = BorderStroke(1.dp, Color(0xFF1E283E)),
                  modifier = Modifier
                    .fillMaxWidth()
                    .height(68.dp)
                    .clickable {
                      if (tool.id == "upload") {
                        filePickerLauncher.launch("*/*")
                      } else if (tool.subPanel != null) {
                        currentSubPanel = tool.subPanel
                      }
                    }
                ) {
                  Column(
                    modifier = Modifier
                      .fillMaxSize()
                      .padding(horizontal = 6.dp, vertical = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                  ) {
                    Text(text = tool.iconEmoji, fontSize = 20.sp)
                    Spacer(Modifier.height(4.dp))
                    Text(
                      text = tool.name,
                      color = Color.White,
                      fontSize = 11.sp,
                      fontWeight = FontWeight.SemiBold,
                      textAlign = TextAlign.Center,
                      maxLines = 1
                    )
                  }
                }
              }
            }
          }
        }

        AudioSubPanel.SOUNDS_LIBRARY -> {
          DeviceAudioBrowserPanel(
            viewModel = viewModel,
            title = "Device sounds",
            emptyMessage = "No audio found on this device. Import a real sound file to add it to the timeline.",
            onClose = { currentSubPanel = AudioSubPanel.MAIN_GRID },
            onCompleteAndClose = onClose
          )
        }

        AudioSubPanel.RECORD -> {
          RecordAudioPanel(
            viewModel = viewModel,
            activeVoiceEffect = activeVoiceEffect,
            voiceEnhanceEnabled = voiceEnhanceEnabled,
            voiceEnhanceLevel = voiceEnhanceLevel,
            onOpenVoiceChanger = { currentSubPanel = AudioSubPanel.VOICE_CHANGER },
            onOpenVoiceEnhance = { currentSubPanel = AudioSubPanel.VOICE_ENHANCE },
            onClose = { currentSubPanel = AudioSubPanel.MAIN_GRID },
            onCompleteAndClose = onClose
          )
        }

        AudioSubPanel.VOICE_ENHANCE -> {
          VoiceEnhancePanel(
            initialEnabled = voiceEnhanceEnabled,
            initialLevel = voiceEnhanceLevel,
            onConfirm = { enabled, level ->
              voiceEnhanceEnabled = enabled
              voiceEnhanceLevel = level
              currentSubPanel = AudioSubPanel.RECORD
            },
            onClose = { currentSubPanel = AudioSubPanel.RECORD }
          )
        }

        AudioSubPanel.VOICE_CHANGER -> {
          VoiceChangerPanel(
            viewModel = viewModel,
            currentSelectedEffect = activeVoiceEffect,
            onConfirm = { selected ->
              activeVoiceEffect = selected
              currentSubPanel = AudioSubPanel.RECORD
            },
            onClose = { currentSubPanel = AudioSubPanel.RECORD }
          )
        }

        AudioSubPanel.TEXT_TO_AUDIO -> {
          TextToAudioFullPanel(
            viewModel = viewModel,
            onClose = { currentSubPanel = AudioSubPanel.MAIN_GRID },
            onCompleteAndClose = onClose
          )
        }

        AudioSubPanel.MUSIC_LIBRARY -> {
          DeviceAudioBrowserPanel(
            viewModel = viewModel,
            title = "Device music",
            emptyMessage = "No audio found on this device. Import a real music file to add it to the timeline.",
            onClose = { currentSubPanel = AudioSubPanel.MAIN_GRID },
            onCompleteAndClose = onClose
          )
        }

        AudioSubPanel.MASTER -> {
          MasterAudioPanel(
            viewModel = viewModel,
            onBack = { currentSubPanel = AudioSubPanel.MAIN_GRID }
          )
        }

        AudioSubPanel.COPYRIGHT_CHECK -> {
          CopyrightCheckPanel(
            viewModel = viewModel,
            onClose = { currentSubPanel = AudioSubPanel.MAIN_GRID }
          )
        }
      }
    }
  }
}
