package com.example.ui.components.layers

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Category
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.filled.EmojiEmotions
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.material.icons.filled.VerticalAlignTop
import androidx.compose.material.icons.filled.VerticalAlignBottom
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.example.domain.model.TrackType
import com.example.engine.layers.ProjectLayer
import com.example.ui.theme.CyanAccent
import com.example.ui.theme.StudioBorderLight
import com.example.ui.theme.StudioSurface
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import kotlin.math.roundToInt

/** Existing floating panel. Arrangement shares the real timeline order with drag-and-drop. */
@Composable
fun LayersPanel(
  layers: List<ProjectLayer>,
  selectedLayerId: String? = null,
  selectedLayerReorderable: Boolean = true,
  canMoveLayer: (String) -> Boolean = { true },
  onSelectLayer: (String) -> Unit = {},
  onToggleVisibility: (String) -> Unit = {},
  onToggleLock: (String) -> Unit = {},
  /** Both ends of a drag are project IDs. Row coordinates never leave the panel. */
  onMoveLayer: (clipId: String, targetId: String) -> Unit = { _, _ -> },
  onBringToFront: (String) -> Unit = {},
  onSendToBack: (String) -> Unit = {},
  onBringForward: (String) -> Unit = {},
  onSendBackward: (String) -> Unit = {},
  onDragStart: () -> Unit = {},
  onDragEnd: () -> Unit = {},
  onClose: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val currentEndGesture by rememberUpdatedState(onDragEnd)
  DisposableEffect(Unit) {
    onDispose { currentEndGesture() }
  }
  val listState = rememberLazyListState()
  val rowHeightPx = with(LocalDensity.current) { 58.dp.toPx() }
  val visualLayers = layers.filter { it.trackType != TrackType.AUDIO }
  val selected = visualLayers.firstOrNull { it.id == selectedLayerId }
  val selectedIndex = visualLayers.indexOfFirst { it.id == selectedLayerId }

  // Row currently being dragged, and the accumulated vertical offset, so the row can follow the
  // finger while the list itself stays scrollable.
  var draggingId by remember { mutableStateOf<String?>(null) }
  var dragOffsetPx by remember { mutableStateOf(0f) }
  val canArrange = selected != null && !selected.locked && selectedLayerReorderable && draggingId == null

  Surface(
    modifier = modifier
      .widthIn(max = 360.dp)
      .fillMaxWidth(0.94f)
      .heightIn(max = 420.dp)
      .testTag("layers_panel"),
    color = StudioSurface,
    shape = RoundedCornerShape(14.dp),
    shadowElevation = 18.dp,
    tonalElevation = 6.dp,
  ) {
    Column(
      modifier = Modifier
        .border(1.dp, StudioBorderLight, RoundedCornerShape(14.dp))
        .padding(vertical = 10.dp)
    ) {
      // ---------- Header ----------
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .padding(horizontal = 14.dp)
          .padding(bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Box(
          modifier = Modifier
            .size(26.dp)
            .clip(RoundedCornerShape(7.dp))
            .background(Color(0xFF1E293B)),
          contentAlignment = Alignment.Center,
        ) {
          Icon(
            imageVector = Icons.Default.Layers,
            contentDescription = null,
            tint = CyanAccent,
            modifier = Modifier.size(15.dp),
          )
        }
        Spacer(Modifier.width(9.dp))
        Text(
          text = "Layers",
          color = TextPrimary,
          fontSize = 14.sp,
          fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.weight(1f))
        if (layers.isNotEmpty()) {
          Text(
            text = "${layers.size} layer${if (layers.size == 1) "" else "s"}",
            color = TextSecondary,
            fontSize = 11.sp,
          )
          Spacer(Modifier.width(6.dp))
        }
        Box(
          modifier = Modifier
            .size(24.dp)
            .clip(RoundedCornerShape(6.dp))
            .clickable(onClick = onClose)
            .testTag("layers_close_btn"),
          contentAlignment = Alignment.Center,
        ) {
          Icon(
            imageVector = Icons.Default.Close,
            contentDescription = "Close layers",
            tint = TextSecondary,
            modifier = Modifier.size(15.dp),
          )
        }
      }

      // ---------- Empty state ----------
      if (layers.isEmpty()) {
        Column(
          modifier = Modifier
            .fillMaxWidth()
            .height(120.dp)
            .testTag("layers_empty_state"),
          horizontalAlignment = Alignment.CenterHorizontally,
          verticalArrangement = Arrangement.Center,
        ) {
          Icon(
            imageVector = Icons.Default.Layers,
            contentDescription = null,
            tint = TextSecondary.copy(alpha = 0.5f),
            modifier = Modifier.size(30.dp),
          )
          Spacer(Modifier.height(8.dp))
          Text(
            text = "No Layers Yet",
            color = TextSecondary,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
          )
          Spacer(Modifier.height(2.dp))
          Text(
            text = "Add media to see its layers here",
            color = TextSecondary.copy(alpha = 0.7f),
            fontSize = 11.sp,
          )
        }

      }

      // ---------- Layer rows ----------
      if (layers.isNotEmpty()) LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
      ) {
        itemsIndexed(layers, key = { _, layer -> layer.id }) { _, layer ->
          val isSelected = layer.id == selectedLayerId
          val isDragging = draggingId == layer.id

          LayerRow(
            layer = layer,
            isSelected = isSelected,
            isDragging = isDragging,
            dragOffsetPx = if (isDragging) dragOffsetPx else 0f,
            modifier = Modifier.zIndex(if (isDragging) 1f else 0f),
            onSelect = { onSelectLayer(layer.id) },
            onToggleVisibility = { onToggleVisibility(layer.id) },
            onToggleLock = { onToggleLock(layer.id) },
            onDragStart = {
              if (layer.locked || layer.trackType == TrackType.AUDIO || !canMoveLayer(layer.id)) return@LayerRow
              onSelectLayer(layer.id)
              draggingId = layer.id
              dragOffsetPx = 0f
              onDragStart()
            },
            onDrag = { dy -> dragOffsetPx += dy },
            onDragEnd = {
              // Convert the accumulated travel into whole row slots. A row is 58dp; rounded
              // slots count, so small jitters cost nothing and a scroll never
              // accidentally reorders.
              val slots = (dragOffsetPx / rowHeightPx).roundToInt()
              val wasDragging = draggingId == layer.id
              draggingId = null
              dragOffsetPx = 0f
              if (wasDragging && slots != 0) {
                val visualRows = visualLayers
                val rowIndex = visualRows.indexOfFirst { it.id == layer.id }
                if (rowIndex >= 0) {
                  val targetRow = (rowIndex + slots).coerceIn(0, visualRows.size - 1)
                  if (targetRow != rowIndex) {
                    onMoveLayer(layer.id, visualRows[targetRow].id)
                  }
                }
              }
              if (wasDragging) onDragEnd()
            },
            onDragCancel = {
              draggingId = null
              dragOffsetPx = 0f
              onDragEnd()
            },
          )
        }
      }

      // Fixed footer, outside the scrollable list. Existing panel bounds and rows are unchanged.
      Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)
          .testTag("layers_arrangement_toolbar"),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
      ) {
        ArrangementButton("Front", "Bring to Front", Icons.Default.VerticalAlignTop,
          canArrange && selectedIndex > 0, Modifier.weight(1f), "layer_bring_to_front") {
          selected?.let { onBringToFront(it.id) }
        }
        ArrangementButton("Forward", "Bring Forward", Icons.Default.KeyboardArrowUp,
          canArrange && selectedIndex > 0, Modifier.weight(1f), "layer_bring_forward") {
          selected?.let { onBringForward(it.id) }
        }
        ArrangementButton("Backward", "Send Backward", Icons.Default.KeyboardArrowDown,
          canArrange && selectedIndex < visualLayers.lastIndex, Modifier.weight(1f), "layer_send_backward") {
          selected?.let { onSendBackward(it.id) }
        }
        ArrangementButton("Back", "Send to Back", Icons.Default.VerticalAlignBottom,
          canArrange && selectedIndex < visualLayers.lastIndex, Modifier.weight(1f), "layer_send_to_back") {
          selected?.let { onSendToBack(it.id) }
        }
      }
    }
  }
}

@Composable
private fun ArrangementButton(
  label: String, description: String, icon: ImageVector, enabled: Boolean,
  modifier: Modifier, tag: String, onClick: () -> Unit,
) {
  Column(
    modifier = modifier.height(48.dp).clip(RoundedCornerShape(7.dp))
      .clickable(enabled = enabled, onClick = onClick)
      .semantics { contentDescription = description }.testTag(tag),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.Center,
  ) {
    val tint = if (enabled) TextPrimary else TextSecondary.copy(alpha = 0.35f)
    Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(18.dp))
    Text(label, color = tint, fontSize = 9.sp, maxLines = 1)
  }
}

/** One project layer row: drag handle, icon, real clip name, visibility, lock, selected state. */
@Composable
private fun LayerRow(
  layer: ProjectLayer,
  isSelected: Boolean,
  isDragging: Boolean,
  dragOffsetPx: Float,
  modifier: Modifier = Modifier,
  onSelect: () -> Unit,
  onToggleVisibility: () -> Unit,
  onToggleLock: () -> Unit,
  onDragStart: () -> Unit,
  onDrag: (Float) -> Unit,
  onDragEnd: () -> Unit,
  onDragCancel: () -> Unit,
) {
  val currentDragStart by rememberUpdatedState(onDragStart)
  val currentDrag by rememberUpdatedState(onDrag)
  val currentDragEnd by rememberUpdatedState(onDragEnd)
  val currentDragCancel by rememberUpdatedState(onDragCancel)
  val accent = layerAccent(layer.trackType)
  val rowBg = when {
    isDragging -> Color(0xFF1B2A44)
    isSelected -> Color(0xFF16233B)
    else -> Color.Transparent
  }

  Row(
    modifier = modifier
      .fillMaxWidth()
      .height(58.dp)
      .padding(horizontal = 8.dp, vertical = 2.dp)
      .clip(RoundedCornerShape(9.dp))
      .background(rowBg)
      .then(
        if (isSelected) Modifier.border(1.dp, accent.copy(alpha = 0.55f), RoundedCornerShape(9.dp))
        else Modifier
      )
      .clickable(onClick = onSelect)
      .semantics { selected = isSelected }
      .testTag("layer_row_${layer.id}"),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    // Drag handle - the ONLY part that starts a reorder, so a scroll or a selection tap on the
    // row body can never accidentally change z-order.
    Box(
      modifier = Modifier
        .size(30.dp)
        .pointerInput(layer.id) {
          detectDragGestures(
            onDragStart = { currentDragStart() },
            onDragEnd = { currentDragEnd() },
            onDragCancel = { currentDragCancel() },
          ) { change, dragAmount ->
            change.consume()
            currentDrag(dragAmount.y)
          }
        }
        .testTag("layer_drag_handle_${layer.id}"),
      contentAlignment = Alignment.Center,
    ) {
      Icon(
        imageVector = Icons.Default.DragHandle,
        contentDescription = "Reorder ${layer.name}",
        tint = if (isDragging) accent else TextSecondary.copy(alpha = 0.55f),
        modifier = Modifier.size(16.dp),
      )
    }

    // Type icon
    Box(
      modifier = Modifier
        .size(26.dp)
        .clip(RoundedCornerShape(7.dp))
        .background(accent.copy(alpha = 0.16f)),
      contentAlignment = Alignment.Center,
    ) {
      Icon(
        imageVector = layerIcon(layer.trackType),
        contentDescription = layer.trackType.name,
        tint = accent,
        modifier = Modifier.size(14.dp),
      )
    }

    Spacer(Modifier.width(9.dp))

    Column(modifier = Modifier.weight(1f)) {
      Text(
        text = layer.name,
        color = if (layer.visible) TextPrimary else TextPrimary.copy(alpha = 0.45f),
        fontSize = 12.5.sp,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      Text(
        text = layerSubtitle(layer),
        color = TextSecondary.copy(alpha = 0.85f),
        fontSize = 10.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }

    // Visibility
    Box(
      modifier = Modifier
        .size(30.dp)
        .clip(RoundedCornerShape(7.dp))
        .clickable(onClick = onToggleVisibility)
        .testTag("layer_visibility_${layer.id}"),
      contentAlignment = Alignment.Center,
    ) {
      Icon(
        imageVector = if (layer.visible) Icons.Default.Visibility else Icons.Default.VisibilityOff,
        contentDescription = if (layer.visible) "Hide ${layer.name}" else "Show ${layer.name}",
        tint = if (layer.visible) TextPrimary.copy(alpha = 0.85f) else TextSecondary.copy(alpha = 0.5f),
        modifier = Modifier.size(16.dp),
      )
    }

    // Lock
    Box(
      modifier = Modifier
        .size(30.dp)
        .clip(RoundedCornerShape(7.dp))
        .clickable(onClick = onToggleLock)
        .testTag("layer_lock_${layer.id}"),
      contentAlignment = Alignment.Center,
    ) {
      Icon(
        imageVector = if (layer.locked) Icons.Default.Lock else Icons.Default.LockOpen,
        contentDescription = if (layer.locked) "Unlock ${layer.name}" else "Lock ${layer.name}",
        tint = if (layer.locked) Color(0xFFF59E0B) else TextSecondary.copy(alpha = 0.5f),
        modifier = Modifier.size(15.dp),
      )
    }
  }
}

private fun layerAccent(type: TrackType): Color = when (type) {
  TrackType.TEXT -> Color(0xFFF59E0B)
  TrackType.STICKER -> Color(0xFFEC4899)
  TrackType.SHAPE -> Color(0xFFA855F7)
  TrackType.OVERLAY -> Color(0xFF00C2FF)
  TrackType.EFFECT -> Color(0xFF8B5CF6)
  TrackType.MAIN_VIDEO -> Color(0xFF1E68F6)
  TrackType.AUDIO -> Color(0xFF10B981)
  else -> Color(0xFF64748B)
}

private fun layerIcon(type: TrackType) = when (type) {
  TrackType.TEXT -> Icons.Default.TextFields
  TrackType.STICKER -> Icons.Default.EmojiEmotions
  TrackType.SHAPE -> Icons.Default.Category
  TrackType.OVERLAY -> Icons.Default.Layers
  TrackType.EFFECT -> Icons.Default.AutoAwesome
  TrackType.MAIN_VIDEO -> Icons.Default.Movie
  TrackType.AUDIO -> Icons.Default.MusicNote
  else -> Icons.Default.Layers
}

private fun layerSubtitle(layer: ProjectLayer): String = when (layer.trackType) {
  TrackType.MAIN_VIDEO -> "Main Video" + if (layer.locked) " \u00b7 locked" else ""
  TrackType.OVERLAY -> "Video Overlay" + if (layer.locked) " \u00b7 locked" else ""
  TrackType.TEXT -> "Text"
  TrackType.STICKER -> "Sticker"
  TrackType.SHAPE -> "Shape"
  TrackType.EFFECT -> "Effect"
  TrackType.AUDIO -> "Audio"
  else -> layer.trackType.name
}
