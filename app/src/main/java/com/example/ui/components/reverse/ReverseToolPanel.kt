package com.example.ui.components.reverse

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.engine.media.reverse.ReverseAudioMode
import com.example.ui.ReverseToolTarget
import com.example.ui.StudioViewModel
import com.example.ui.theme.AmberAccent
import com.example.ui.theme.CyanAccent
import com.example.ui.theme.GreenAccent
import com.example.ui.theme.RedAccent
import com.example.ui.theme.StudioBorderLight
import com.example.ui.theme.StudioSurface
import com.example.ui.theme.StudioSurfaceVariant
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.TextTertiary

/**
 * Reverse Video panel - the UI of the REAL reversal.
 *
 * Every control here maps to [StudioViewModel] state that is only ever written by the actual
 * MediaCodec job: the progress bar shows the engine's own stage fractions, the error text is the
 * engine's own message, and the success line reports the frame count / resolution / fps / audio
 * handling of the file that was really produced. Nothing is faked and the panel never claims success
 * before the reversed media has been applied to the timeline clip.
 *
 * Cancel is a real coroutine cancellation (the engine cleans its temp frames and partial MP4), Retry
 * re-runs the exact same request, and both the Start button and a second Reverse request are
 * disabled while a job is running.
 */
@Composable
fun ReverseToolPanel(
  viewModel: StudioViewModel,
  modifier: Modifier = Modifier,
  onClose: () -> Unit = {}
) {
  val timeline by viewModel.timelineEngine.timeline.collectAsState()
  val selectedElement by viewModel.timelineEngine.selectedElement.collectAsState()
  val state by viewModel.reverseState.collectAsState()
  val target: ReverseToolTarget? = remember(timeline, selectedElement, state.canRestoreOriginal) {
    viewModel.reverseToolTarget()
  }

  Column(
    modifier = modifier
      .fillMaxWidth()
      .background(StudioSurface)
      .verticalScroll(rememberScrollState())
      .padding(horizontal = 16.dp, vertical = 12.dp),
    verticalArrangement = Arrangement.spacedBy(10.dp)
  ) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically
    ) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
          Icons.Default.FastRewind,
          contentDescription = null,
          tint = CyanAccent,
          modifier = Modifier.size(20.dp)
        )
        Spacer(Modifier.width(8.dp))
        Text(
          text = "Reverse Video",
          style = MaterialTheme.typography.titleMedium.copy(
            fontWeight = FontWeight.Bold,
            color = TextPrimary
          )
        )
      }
      IconButton(onClick = onClose, modifier = Modifier.testTag("reverse_close_btn")) {
        Icon(Icons.Default.Close, contentDescription = "Close", tint = TextSecondary)
      }
    }

    Text(
      text = "Decodes every frame of this clip, writes them back to front into a new MP4 and points the " +
        "clip at that file. The preview and the export read the same reversed file; the original " +
        "source is kept.",
      style = MaterialTheme.typography.bodySmall,
      color = TextSecondary
    )

    // ---- Target clip facts -------------------------------------------------------------------
    if (target == null) {
      SectionCard {
        Text(
          "Select a video clip on the timeline to reverse it.",
          color = AmberAccent,
          style = MaterialTheme.typography.bodyMedium
        )
      }
    } else {
      SectionCard {
        Text(
          target.name.ifBlank { "Clip" },
          color = TextPrimary,
          style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold)
        )
        Spacer(Modifier.height(4.dp))
        Text(
          buildString {
            append("${target.width}x${target.height}")
            append("  •  ${"%.1f".format(target.frameRate)} fps")
            append("  •  ${"%.1f".format(target.durationMs / 1000.0)}s source window")
            append(if (target.hasAudio) "  •  audio" else "  •  no audio")
          },
          color = TextTertiary,
          style = MaterialTheme.typography.labelSmall
        )
        if (target.isLocked) {
          Spacer(Modifier.height(4.dp))
          Text(
            "This clip's track is locked - unlock it to apply a reversal.",
            color = AmberAccent,
            style = MaterialTheme.typography.labelSmall
          )
        }
        if (target.isBakedReversed) {
          Spacer(Modifier.height(4.dp))
          Text(
            "This clip already plays a reversed file.",
            color = GreenAccent,
            style = MaterialTheme.typography.labelSmall
          )
        }
      }
    }

    // ---- Audio handling ----------------------------------------------------------------------
    Text(
      "AUDIO",
      style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
      color = TextTertiary
    )
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      ReverseAudioMode.entries.forEach { mode ->
        AudioModeChip(
          label = when (mode) {
            ReverseAudioMode.REVERSE -> "Reverse"
            ReverseAudioMode.KEEP -> "Keep"
            ReverseAudioMode.MUTE -> "Mute"
          },
          description = mode.label,
          selected = state.audioMode == mode,
          enabled = !state.isRunning && target?.hasAudio != false,
          testTag = "reverse_audio_${mode.name.lowercase()}",
          onClick = { viewModel.setReverseAudioMode(mode) }
        )
      }
    }
    Text(
      when (state.audioMode) {
        ReverseAudioMode.REVERSE ->
          "Audio samples are decoded and written back to front - same rate, same duration, no pitch change."
        ReverseAudioMode.KEEP -> "The original audio is carried into the reversed file unchanged."
        ReverseAudioMode.MUTE -> "The reversed file is written without an audio track."
      },
      color = TextTertiary,
      style = MaterialTheme.typography.labelSmall
    )

    // ---- Progress ----------------------------------------------------------------------------
    if (state.isRunning) {
      SectionCard {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically
        ) {
          Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(
              modifier = Modifier.size(16.dp),
              strokeWidth = 2.dp,
              color = CyanAccent
            )
            Spacer(Modifier.width(8.dp))
            Text(
              state.stage.ifBlank { "Working..." },
              color = TextPrimary,
              style = MaterialTheme.typography.bodySmall
            )
          }
          Text("${state.percent}%", color = CyanAccent, style = MaterialTheme.typography.bodySmall)
        }
        Spacer(Modifier.height(8.dp))
        LinearProgressIndicator(
          progress = { state.progress.coerceIn(0f, 1f) },
          modifier = Modifier
            .fillMaxWidth()
            .height(6.dp)
            .clip(RoundedCornerShape(3.dp))
            .testTag("reverse_progress"),
          color = CyanAccent,
          trackColor = StudioSurfaceVariant
        )
        Spacer(Modifier.height(8.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
          OutlinedButton(
            onClick = { viewModel.cancelReverse() },
            enabled = !state.cancelRequested,
            modifier = Modifier.testTag("reverse_cancel_btn")
          ) {
            Text(if (state.cancelRequested) "Cancelling..." else "Cancel", color = TextPrimary)
          }
        }
      }
    }

    // ---- Result / error ----------------------------------------------------------------------
    state.successMessage?.let { message ->
      SectionCard(borderColor = GreenAccent) {
        Text(message, color = GreenAccent, style = MaterialTheme.typography.bodySmall)
        state.warnings.forEach { warning ->
          Spacer(Modifier.height(4.dp))
          Text("• $warning", color = AmberAccent, style = MaterialTheme.typography.labelSmall)
        }
      }
    }
    state.error?.let { message ->
      SectionCard(borderColor = RedAccent) {
        Text(message, color = RedAccent, style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          if (state.canRetry && !state.isRunning) {
            OutlinedButton(
              onClick = { viewModel.retryReverse() },
              modifier = Modifier.testTag("reverse_retry_btn")
            ) {
              Icon(Icons.Default.Refresh, contentDescription = null, tint = CyanAccent, modifier = Modifier.size(16.dp))
              Spacer(Modifier.width(6.dp))
              Text("Retry", color = TextPrimary)
            }
          }
          TextButton(
            onClick = { viewModel.dismissReverseStatus() },
            modifier = Modifier.testTag("reverse_dismiss_btn")
          ) {
            Text("Dismiss", color = TextSecondary)
          }
        }
      }
    }

    // ---- Actions -----------------------------------------------------------------------------
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(10.dp),
      verticalAlignment = Alignment.CenterVertically
    ) {
      val startEnabled = !state.isRunning && target != null &&
        !target.isLocked && target.durationMs >= 50L
      Box(
        modifier = Modifier
          .weight(1f)
          .height(44.dp)
          .clip(RoundedCornerShape(12.dp))
          .background(if (startEnabled) CyanAccent else StudioSurfaceVariant)
          .clickable(enabled = startEnabled) { viewModel.startReverseSelectedClip() }
          .testTag("reverse_start_btn"),
        contentAlignment = Alignment.Center
      ) {
        Text(
          when {
            state.isRunning -> "Reversing ${state.percent}%"
            target?.isBakedReversed == true -> "Reverse again (new file)"
            else -> "Reverse clip"
          },
          color = if (startEnabled) Color(0xFF04121C) else TextTertiary,
          style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold)
        )
      }
      if (target?.isBakedReversed == true) {
        OutlinedButton(
          onClick = { viewModel.restoreReverseOriginal() },
          enabled = !state.isRunning,
          modifier = Modifier
            .height(44.dp)
            .testTag("reverse_restore_btn")
        ) {
          Icon(Icons.Default.Restore, contentDescription = null, tint = TextPrimary, modifier = Modifier.size(18.dp))
          Spacer(Modifier.width(6.dp))
          Text("Original", color = TextPrimary)
        }
      }
    }

    Text(
      "The clip keeps its position, duration, speed, transforms, crop, rotation, filters, masks, " +
        "keyframes, overlays and effects - only its media reference changes. Undo restores the original.",
      color = TextTertiary,
      style = MaterialTheme.typography.labelSmall
    )
    Spacer(Modifier.height(6.dp))
  }
}

@Composable
private fun SectionCard(
  borderColor: Color = StudioBorderLight,
  content: @Composable () -> Unit
) {
  Column(
    modifier = Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(12.dp))
      .background(StudioSurfaceVariant)
      .border(1.dp, borderColor.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
      .padding(12.dp)
  ) {
    content()
  }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.AudioModeChip(
  label: String,
  description: String,
  selected: Boolean,
  enabled: Boolean,
  testTag: String,
  onClick: () -> Unit
) {
  Column(
    modifier = Modifier
      .weight(1f)
      .clip(RoundedCornerShape(10.dp))
      .background(if (selected) CyanAccent.copy(alpha = 0.18f) else StudioSurfaceVariant)
      .border(
        width = 1.dp,
        color = if (selected) CyanAccent else StudioBorderLight,
        shape = RoundedCornerShape(10.dp)
      )
      .clickable(enabled = enabled, onClick = onClick)
      .padding(vertical = 10.dp, horizontal = 8.dp)
      .testTag(testTag),
    horizontalAlignment = Alignment.CenterHorizontally
  ) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      if (selected) {
        Box(
          modifier = Modifier
            .size(6.dp)
            .clip(CircleShape)
            .background(CyanAccent)
        )
        Spacer(Modifier.width(5.dp))
      }
      Text(
        label,
        color = if (enabled) (if (selected) CyanAccent else TextPrimary) else TextTertiary,
        fontSize = 12.sp,
        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
      )
    }
    Text(
      description,
      color = TextTertiary,
      fontSize = 9.sp
    )
  }
}
