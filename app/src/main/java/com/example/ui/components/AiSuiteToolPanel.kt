package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.engine.ai.CaptionLanguage
import com.example.ui.EditorToolbarTab
import com.example.ui.StudioViewModel
import com.example.ui.theme.*
import kotlinx.coroutines.launch

data class AiFeatureItem(
  val id: String,
  val title: String,
  val description: String,
  val icon: ImageVector,
)

@Composable
fun AiSuiteToolPanel(
  viewModel: StudioViewModel,
  modifier: Modifier = Modifier,
  onClose: () -> Unit = {}
) {
  val context = LocalContext.current
  val coroutineScope = rememberCoroutineScope()

  // CP-01: captions run in a ViewModel-owned job (startOfflineAutoCaptions), NOT in this panel's
  // rememberCoroutineScope. Closing the panel, back gesture or Activity recreation used to
  // silently cancel the generation (the reported "93% par tool khud band ho jata hai" bug from
  // this entry point). Busy + status now come from the ViewModel so they survive recomposition.
  val captionsRunning by viewModel.autoCaptionsRunning.collectAsState()
  val aiStatusMessage by viewModel.aiStatusMessage.collectAsState()
  var isProcessing by remember { mutableStateOf(false) }
  var statusMessage by remember { mutableStateOf("") }
  // CP-06: the caption run outcome message survives configuration changes like the rest of
  // the panel state.
  var resultMessage by rememberSaveable { mutableStateOf<String?>(null) }
  // CP-06: caption language choice survives rotation / split-screen / dark-mode toggles
  // (CaptionLanguage is a Serializable enum — the default autosaver handles it).
  var selectedLanguage by rememberSaveable { mutableStateOf(CaptionLanguage.AUTO) }

  val aiFeatures = listOf(
    AiFeatureItem("captions", "Auto Captions", "Offline speech-to-text", Icons.Default.ClosedCaption),
    AiFeatureItem("motion", "Motion Tracker", "Track objects & anchor text/stickers", Icons.Default.GpsFixed),
    AiFeatureItem("matting", "Cutout / Matting", "On-device subject mask", Icons.Default.AutoAwesome),
    AiFeatureItem("tts", "Text to Speech", "Device speech synthesis", Icons.Default.RecordVoiceOver)
  )

  Column(
    modifier = modifier
      .fillMaxWidth()
      .background(StudioSurface)
      .padding(16.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp)
  ) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically
    ) {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(Icons.Default.AutoAwesome, contentDescription = null, tint = Color(0xFFE040FB))
        Text(
          text = "AI Creator Engine",
          style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold, color = TextPrimary)
        )
      }
      IconButton(onClick = onClose) {
        Icon(Icons.Default.Close, contentDescription = "Close", tint = TextSecondary)
      }
    }

    resultMessage?.let { message ->
      Text(message, fontSize = 12.sp, color = Color(0xFFE040FB), fontWeight = FontWeight.Medium)
    }

    if (captionsRunning || isProcessing) {
      Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = StudioSurfaceVariant),
        modifier = Modifier.fillMaxWidth()
      ) {
        Column(
          modifier = Modifier.padding(16.dp),
          horizontalAlignment = Alignment.CenterHorizontally,
          verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
          CircularProgressIndicator(color = Color(0xFFE040FB))
          Text(
            // Real pipeline stage text from the ViewModel-owned run; falls back to the local
            // status for non-caption operations.
            if (captionsRunning) aiStatusMessage else statusMessage,
            fontSize = 13.sp, color = TextPrimary, fontWeight = FontWeight.Medium
          )
        }
      }
    } else {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
      ) {
        Text("Caption language:", fontSize = 12.sp, color = TextSecondary, fontWeight = FontWeight.SemiBold)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
          CaptionLanguage.values().take(3).forEach { lang ->
            FilterChip(
              selected = selectedLanguage == lang,
              onClick = { selectedLanguage = lang },
              label = { Text(lang.displayName, fontSize = 11.sp) },
              colors = FilterChipDefaults.filterChipColors(
                selectedContainerColor = Color(0xFFE040FB).copy(alpha = 0.2f),
                selectedLabelColor = Color(0xFFE040FB)
              )
            )
          }
        }
      }

      LazyVerticalGrid(
        columns = GridCells.Fixed(2),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.heightIn(max = 240.dp)
      ) {
        items(aiFeatures) { feature ->
          Card(
            shape = RoundedCornerShape(10.dp),
            colors = CardDefaults.cardColors(containerColor = StudioSurfaceVariant),
            modifier = Modifier
              .fillMaxWidth()
              .clickable {
                coroutineScope.launch {
                  when (feature.id) {
                    "captions" -> {
                      // CP-01/CP-02: route through the ViewModel-owned pipeline. Same single-run
                      // guard (returns false while another run is active), same native handle,
                      // same indicator lifecycle as the main Auto Captions panel - NO second
                      // concurrent Whisper run and NO coroutine-scope-bound cancellation.
                      resultMessage = null
                      val started = viewModel.startOfflineAutoCaptions(
                        spokenLanguage = selectedLanguage.displayName,
                        onFinished = { result ->
                          result.fold(
                            onSuccess = { summary ->
                              resultMessage = "Generated ${summary.clipCount} captions offline."
                            },
                            onFailure = { error ->
                              resultMessage = if (error is kotlinx.coroutines.CancellationException) {
                                "Caption generation cancelled."
                              } else {
                                error.message ?: "No spoken words detected in the audio."
                              }
                            }
                          )
                        }
                      )
                      if (!started) {
                        resultMessage = "Captions are already generating — wait for the current run to finish."
                      }
                    }
                    "motion" -> {
                      viewModel.setActiveToolbarTab(EditorToolbarTab.MOTION_TRACKING)
                    }
                    "matting" -> {
                      viewModel.setActiveToolbarTab(EditorToolbarTab.AI_MATTING)
                    }
                    "tts" -> {
                      viewModel.setActiveToolbarTab(EditorToolbarTab.AUDIO)
                    }
                  }
                }
              }
          ) {
            Row(
              modifier = Modifier.padding(12.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
              Box(
                modifier = Modifier
                  .size(36.dp)
                  .clip(RoundedCornerShape(8.dp))
                  .background(Color(0xFFE040FB).copy(alpha = 0.15f)),
                contentAlignment = Alignment.Center
              ) {
                Icon(feature.icon, contentDescription = null, tint = Color(0xFFE040FB), modifier = Modifier.size(20.dp))
              }
              Column(modifier = Modifier.weight(1f)) {
                Text(feature.title, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
                Text(feature.description, fontSize = 10.sp, color = TextSecondary, maxLines = 1)
              }
            }
          }
        }
      }
    }
  }
}
