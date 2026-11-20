package com.example.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.domain.model.VideoClip
import com.example.ui.StudioViewModel
import kotlin.math.roundToInt

@Composable
internal fun StabilizeDialog(viewModel: StudioViewModel, clipId: String, clip: VideoClip?, onClose: () -> Unit) {
  val analysis by viewModel.stabilizeAnalysis.collectAsState()
  val smoothness by viewModel.stabilizeSmoothness.collectAsState()
  val warp by viewModel.stabilizeWarpFix.collectAsState()
  val readout by viewModel.stabilizeReadoutMs.collectAsState()
  val applied = clip?.stabilize != null
  AlertDialog(
    onDismissRequest = onClose,
    title = { Text("Stabilize") },
    text = {
      Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(clip?.name ?: "Clip no longer on timeline", style = MaterialTheme.typography.titleSmall)
        if (analysis.running) {
          LinearProgressIndicator(progress = { analysis.progress }, modifier = Modifier.fillMaxWidth())
          Text("${(analysis.progress * 100).toInt()}% · ${analysis.message}")
        } else {
          if (analysis.clipId == clipId && analysis.message.isNotEmpty()) Text(analysis.message)
          Text("Smoothness: ${(smoothness * 100).roundToInt()}%")
          Slider(smoothness, viewModel::setStabilizeSmoothness, Modifier.testTag("stabilize_smoothness_slider"))
          Text("More smoothing may crop more of the picture.", style = MaterialTheme.typography.bodySmall)
          Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Fix perspective & rolling shutter", Modifier.weight(1f))
            Switch(warp, viewModel::setStabilizeWarpFix, Modifier.testTag("stabilize_warpfix_switch"))
          }
          if (warp) {
            Text("Sensor readout: ${readout.roundToInt()} ms")
            Slider(readout, { viewModel.setStabilizeReadoutMs(it.roundToInt().toFloat()) },
              Modifier.testTag("stabilize_readout_slider"), valueRange = 1f..60f, steps = 58)
            Text("20 ms is an estimate. Six horizontal bands track vibration from top to bottom. At 24 fps, motion above roughly 35 Hz may remain.", style = MaterialTheme.typography.bodySmall)
          }
          if (applied) TextButton(onClick = { viewModel.removeStabilization(clipId) }) { Text("Remove stabilization") }
        }
      }
    },
    confirmButton = {
      if (analysis.running) TextButton(onClick = viewModel::cancelStabilization) { Text("Cancel analysis") }
      else TextButton(onClick = { viewModel.analyzeStabilization(clipId) }, enabled = clip != null) {
        Text(if (applied) "Re-analyse" else "Stabilize")
      }
    },
    dismissButton = { TextButton(onClick = onClose) { Text(if (analysis.running) "Hide" else "Close") } }
  )
}
