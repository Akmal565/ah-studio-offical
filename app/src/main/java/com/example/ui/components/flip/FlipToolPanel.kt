package com.example.ui.components.flip

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Flip
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.RotateLeft
import androidx.compose.material.icons.filled.RotateRight
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.domain.model.VideoClip
import com.example.ui.StudioViewModel
import com.example.ui.theme.AmberAccent
import com.example.ui.theme.CyanAccent
import com.example.ui.theme.GreenAccent
import com.example.ui.theme.RedAccent
import com.example.ui.theme.StudioBorder
import com.example.ui.theme.StudioBorderLight
import com.example.ui.theme.StudioSurface
import com.example.ui.theme.StudioSurfaceVariant
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary

/**
 * Flip Tools panel — the dedicated, lightweight transform tool.
 *
 * Every control maps 1:1 onto the existing [com.example.engine.TimelineEngine] transform ops
 * (flipSelectedClip / rotateSelectedClip / rotateSelectedClipLeft / rotateSelectedClip180 /
 * resetSelectedClipTransform), so the committed clip state is what the GPU preview renders on the
 * very next frame and what the export pipeline bakes — no separate preview path, no fake feedback.
 *
 * Active states, the rotation readout and the target-clip banner are read from the live timeline
 * state, so reopening the panel always shows the clip's ACTUAL transform. Nothing here pauses
 * playback, recreates the player, or claims success it cannot verify: when no visual clip is
 * targeted (no selection / audio-only selection), the controls are disabled and the banner says so.
 */
@Composable
fun FlipToolPanel(
  viewModel: StudioViewModel,
  modifier: Modifier = Modifier,
  onClose: () -> Unit = {}
) {
  val timeline by viewModel.timelineEngine.timeline.collectAsState()
  val selectedElement by viewModel.timelineEngine.selectedElement.collectAsState()
  val playheadMs by viewModel.timelineEngine.currentPositionMs.collectAsState()

  // Mirrors the engine's targeting order (selection → clip under playhead) so the banner always
  // shows exactly the clip the next flip/rotate/reset will transform.
  val targetClip: VideoClip? = remember(timeline, selectedElement, playheadMs) {
    viewModel.timelineEngine.transformTargetClip()
  }

  Column(
    modifier = modifier
      .fillMaxWidth()
      .background(StudioSurface)
      .padding(horizontal = 16.dp, vertical = 12.dp)
      .testTag("flip_panel"),
    verticalArrangement = Arrangement.spacedBy(10.dp)
  ) {
    // ---- Header --------------------------------------------------------------------------------
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically
    ) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
          Icons.Default.Flip,
          contentDescription = null,
          tint = CyanAccent,
          modifier = Modifier.size(20.dp)
        )
        Spacer(Modifier.width(8.dp))
        Text(
          text = "Flip & Rotate",
          style = MaterialTheme.typography.titleMedium.copy(
            fontWeight = FontWeight.Bold,
            color = TextPrimary
          )
        )
      }
      IconButton(
        onClick = onClose,
        modifier = Modifier.testTag("flip_close_btn")
      ) {
        Icon(Icons.Default.Close, contentDescription = "Close", tint = TextSecondary)
      }
    }

    // ---- Target clip banner --------------------------------------------------------------------
    if (targetClip == null) {
      Surface(
        shape = RoundedCornerShape(12.dp),
        color = StudioSurfaceVariant,
        border = BorderStroke(1.dp, StudioBorder),
        modifier = Modifier.fillMaxWidth().testTag("flip_no_clip_banner")
      ) {
        Text(
          text = "Select a video clip on the timeline to flip or rotate it.",
          color = AmberAccent,
          style = MaterialTheme.typography.bodyMedium,
          modifier = Modifier.padding(12.dp)
        )
      }
    } else {
      Surface(
        shape = RoundedCornerShape(12.dp),
        color = StudioSurfaceVariant,
        border = BorderStroke(1.dp, StudioBorder),
        modifier = Modifier.fillMaxWidth()
      ) {
        Row(
          modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
          verticalAlignment = Alignment.CenterVertically
        ) {
          Icon(
            Icons.Default.Flip,
            contentDescription = null,
            tint = CyanAccent,
            modifier = Modifier.size(16.dp)
          )
          Spacer(Modifier.width(8.dp))
          Text(
            text = targetClip.name.ifBlank { "Clip" },
            color = TextPrimary,
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
            maxLines = 1,
            modifier = Modifier.weight(1f).testTag("flip_target_name")
          )
          Text(
            text = if (targetClip.isVideo) "Video" else "Image",
            color = TextSecondary,
            fontSize = 11.sp
          )
        }
      }
    }

    val enabled = targetClip != null

    // ---- Section A — Flip ----------------------------------------------------------------------
    Text(
      text = "Flip",
      color = TextSecondary,
      fontSize = 11.sp,
      fontWeight = FontWeight.Bold
    )
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
      FlipToggleCard(
        icon = Icons.Default.Flip,
        label = "Horizontal Flip",
        contentDescription = "Horizontal Flip — mirror the clip left to right",
        active = targetClip?.flipHorizontal == true,
        enabled = enabled,
        activeColor = GreenAccent,
        modifier = Modifier.weight(1f).testTag("flip_h_btn"),
        onClick = { viewModel.timelineEngine.flipSelectedClip(horizontal = true) }
      )
      FlipToggleCard(
        icon = Icons.Default.SwapVert,
        label = "Vertical Flip",
        contentDescription = "Vertical Flip — mirror the clip top to bottom",
        active = targetClip?.flipVertical == true,
        enabled = enabled,
        activeColor = GreenAccent,
        modifier = Modifier.weight(1f).testTag("flip_v_btn"),
        onClick = { viewModel.timelineEngine.flipSelectedClip(horizontal = false) }
      )
    }

    // ---- Section B — Rotate --------------------------------------------------------------------
    Text(
      text = "Rotate",
      color = TextSecondary,
      fontSize = 11.sp,
      fontWeight = FontWeight.Bold
    )
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      RotateActionTile(
        icon = Icons.Default.RotateLeft,
        label = "Left 90°",
        contentDescription = "Rotate Left 90 degrees — counter-clockwise",
        enabled = enabled,
        modifier = Modifier.weight(1f).testTag("rotate_left_btn"),
        onClick = { viewModel.timelineEngine.rotateSelectedClipLeft() }
      )
      RotateActionTile(
        icon = Icons.Default.RotateRight,
        label = "Right 90°",
        contentDescription = "Rotate Right 90 degrees — clockwise",
        enabled = enabled,
        modifier = Modifier.weight(1f).testTag("rotate_right_btn"),
        onClick = { viewModel.timelineEngine.rotateSelectedClip() }
      )
      RotateActionTile(
        icon = Icons.Default.Refresh,
        label = "180°",
        contentDescription = "Rotate 180 degrees",
        enabled = enabled,
        modifier = Modifier.weight(1f).testTag("rotate_180_btn"),
        onClick = { viewModel.timelineEngine.rotateSelectedClip180() }
      )
      RotateActionTile(
        icon = Icons.Default.Restore,
        label = "Reset",
        contentDescription = "Reset Transform — restore original orientation",
        enabled = enabled,
        danger = true,
        modifier = Modifier.weight(1f).testTag("reset_transform_btn"),
        onClick = { viewModel.timelineEngine.resetSelectedClipTransform() }
      )
    }

    // ---- Current rotation readout --------------------------------------------------------------
    Surface(
      shape = RoundedCornerShape(12.dp),
      color = StudioSurfaceVariant,
      border = BorderStroke(1.dp, StudioBorderLight),
      modifier = Modifier.fillMaxWidth()
    ) {
      Row(
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
      ) {
        Text(
          text = "Rotation",
          color = TextSecondary,
          fontSize = 12.sp
        )
        Spacer(Modifier.width(10.dp))
        Text(
          text = "${targetClip?.rotationDegrees ?: 0}°",
          color = CyanAccent,
          fontSize = 14.sp,
          fontWeight = FontWeight.Bold,
          modifier = Modifier
            .testTag("flip_rotation_value")
            .semantics { contentDescription = "Current rotation ${targetClip?.rotationDegrees ?: 0} degrees" }
        )
        Spacer(Modifier.width(14.dp))
        val flips = buildList {
          if (targetClip?.flipHorizontal == true) add("Flip H")
          if (targetClip?.flipVertical == true) add("Flip V")
        }
        Text(
          text = if (flips.isEmpty()) "No flip" else flips.joinToString(" + "),
          color = if (flips.isEmpty()) TextSecondary else GreenAccent,
          fontSize = 12.sp,
          fontWeight = if (flips.isEmpty()) FontWeight.Normal else FontWeight.SemiBold,
          modifier = Modifier.testTag("flip_state_summary")
        )
      }
    }
  }
}

/** Section A control: a flip TOGGLE — stays highlighted while that flip is committed on the clip. */
@Composable
private fun FlipToggleCard(
  icon: ImageVector,
  label: String,
  contentDescription: String,
  active: Boolean,
  enabled: Boolean,
  activeColor: Color,
  modifier: Modifier = Modifier,
  onClick: () -> Unit
) {
  val shape = RoundedCornerShape(12.dp)
  Surface(
    shape = shape,
    color = when {
      active -> activeColor.copy(alpha = 0.16f)
      enabled -> StudioSurfaceVariant
      else -> StudioSurfaceVariant.copy(alpha = 0.5f)
    },
    border = BorderStroke(
      width = if (active) 1.5.dp else 1.dp,
      color = when {
        active -> activeColor
        enabled -> StudioBorder
        else -> StudioBorder.copy(alpha = 0.5f)
      }
    ),
    modifier = modifier
      .height(64.dp)
      .then(
        if (enabled) Modifier.clickable(onClickLabel = contentDescription, onClick = onClick) else Modifier
      )
      .semantics { this.contentDescription = contentDescription }
  ) {
    Column(
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.Center,
      modifier = Modifier.fillMaxWidth().padding(6.dp)
    ) {
      Icon(
        icon,
        contentDescription = null,
        tint = when {
          active -> activeColor
          enabled -> TextPrimary
          else -> TextSecondary.copy(alpha = 0.5f)
        },
        modifier = Modifier.size(22.dp)
      )
      Spacer(Modifier.height(4.dp))
      Text(
        text = label,
        color = when {
          active -> activeColor
          enabled -> TextPrimary
          else -> TextSecondary.copy(alpha = 0.6f)
        },
        fontSize = 11.sp,
        fontWeight = if (active) FontWeight.Bold else FontWeight.SemiBold,
        maxLines = 1
      )
      Spacer(Modifier.height(2.dp))
      Text(
        text = if (active) "On" else "Off",
        color = if (active) activeColor else TextSecondary,
        fontSize = 10.sp,
        fontWeight = FontWeight.Bold
      )
    }
  }
}

/** Section B control: a rotate/reset ACTION — fires once per tap (state changes come back through the timeline). */
@Composable
private fun RotateActionTile(
  icon: ImageVector,
  label: String,
  contentDescription: String,
  enabled: Boolean,
  danger: Boolean = false,
  modifier: Modifier = Modifier,
  onClick: () -> Unit
) {
  val shape = RoundedCornerShape(12.dp)
  val accent = if (danger) RedAccent else CyanAccent
  Surface(
    shape = shape,
    color = if (enabled) StudioSurfaceVariant else StudioSurfaceVariant.copy(alpha = 0.5f),
    border = BorderStroke(
      width = 1.dp,
      color = if (enabled) StudioBorder else StudioBorder.copy(alpha = 0.5f)
    ),
    modifier = modifier
      .height(64.dp)
      .then(
        if (enabled) Modifier.clickable(onClickLabel = contentDescription, onClick = onClick) else Modifier
      )
      .semantics { this.contentDescription = contentDescription }
  ) {
    Column(
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.Center,
      modifier = Modifier.fillMaxWidth().padding(4.dp)
    ) {
      Icon(
        icon,
        contentDescription = null,
        tint = if (enabled) accent else TextSecondary.copy(alpha = 0.5f),
        modifier = Modifier.size(22.dp)
      )
      Spacer(Modifier.height(4.dp))
      Text(
        text = label,
        color = if (enabled) TextPrimary else TextSecondary.copy(alpha = 0.6f),
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold,
        maxLines = 1
      )
    }
  }
}
