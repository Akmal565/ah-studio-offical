package com.example.ui.components.audio.effects

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ahstudio.audio.master.effects.AudioEffectCatalog
import com.ahstudio.audio.master.effects.AudioEffectCategory
import com.ahstudio.audio.master.effects.AudioEffectPreset
import com.example.engine.audio.effects.AudioEffectsTarget
import com.example.engine.audio.effects.AudioEffectsTargetKind
import com.example.engine.audio.effects.AudioEffectsEngine
import com.example.domain.model.AudioEffectsToolState
import kotlin.math.roundToInt
import com.example.engine.audio.effects.AudioEffectsTargetResolver
import com.example.ui.StudioViewModel
import com.example.ui.theme.CyanAccent
import com.example.ui.theme.PresetCard
import com.example.ui.theme.StudioBorder
import com.example.ui.theme.StudioSurface
import com.example.ui.theme.StudioSurfaceVariant
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * AUDIO EFFECTS — the tool's bottom panel.
 * ========================================
 *
 * Layout (top to bottom), all inside the 45 % sheet the editor reserves for this tab:
 *
 *  header        ✕ on the left, "Audio Effects" centred, "Reset" on the right
 *  categories    exactly two tabs — "Audio Filters" and "Character Voice"
 *  grid          4 columns, vertically scrollable, one card per preset
 *
 * The panel edits ONE clip: the clip the tool was opened for, resolved from the selection — an
 * audio-track clip, a main video clip or an overlay clip (any clip that carries audio). With no
 * such clip selected it shows a single explanatory state and writes nothing — it never
 * falls back to "apply to whatever is under the playhead", because that would silently modify a clip
 * the user was not editing.
 *
 * Every card tap is one [com.example.engine.TimelineEngine.setClipAudioEffectTool] call, i.e. one
 * undo/redo entry. Running transport consumes the published state at the next audio block;
 * a paused transport auditions a bounded sample without moving the playhead.
 */
@Composable
fun AudioEffectsPanel(
  viewModel: StudioViewModel,
  modifier: Modifier = Modifier,
  onClose: () -> Unit = {}
) {
  val timeline by viewModel.timelineEngine.timeline.collectAsState()
  val selectedElement by viewModel.timelineEngine.selectedElement.collectAsState()

  // The clip the panel edits: the selected audio / video / overlay clip (any clip that carries
  // audio), else nothing. Deliberately NOT "first clip in the project" — the tool must never
  // modify an unrelated clip. Resolved by the same function the preview controller uses, so the
  // card highlight and the live audio can never disagree about which clip is being edited.
  val target: AudioEffectsTarget? = remember(selectedElement, timeline.audioClips, timeline.videoClips, timeline.overlayClips) {
    AudioEffectsTargetResolver.resolve(selectedElement, timeline.audioClips, timeline.videoClips, timeline.overlayClips)
  }

  var category by remember { mutableStateOf(AudioEffectCategory.FILTERS) }
  val appliedCategory = target?.state?.presetId
    ?.let { id -> AudioEffectCatalog.find(id)?.category }
  val appliedId = target?.state?.presetId

  LaunchedEffect(target?.id) {
    if (appliedCategory != null) category = appliedCategory
  }

  val auditionMessage by viewModel.playbackEngine.audioAuditionMessage.collectAsState()
  DisposableEffect(target?.id) {
    onDispose { viewModel.playbackEngine.stopAudioEffectsAudition() }
  }

  var gainDragStarted by remember(target?.id, appliedId, target?.state?.isEnabled) { mutableStateOf(false) }
  fun edit(state: AudioEffectsToolState?, description: String, undo: Boolean = true) {
    val clip = target ?: return
    val engine = viewModel.timelineEngine
    if (!engine.setClipAudioEffectTool(clip.id, state, description, recordUndo = undo)) return
    if (!engine.isPlaying.value && !engine.isScrubbing.value) {
      viewModel.playbackEngine.auditionAudioEffect(engine.timeline.value, clip.id, engine.currentPositionMs.value)
    }
  }

  fun apply(preset: AudioEffectPreset) {
    gainDragStarted = false
    edit(AudioEffectsEngine.stateFor(preset), "Audio Effects: ${preset.name}")
  }

  fun reset() {
    gainDragStarted = false
    val current = target?.state ?: return
    val preset = AudioEffectCatalog.find(current.presetId)
    edit(preset?.let { AudioEffectsEngine.stateFor(it, current.isEnabled) }, "Audio Effects: Reset")
  }

  Column(
    modifier = modifier
      .fillMaxWidth()
      .background(StudioSurface)
      .testTag("audio_effects_panel")
  ) {
    AudioEffectsHeader(
      enabled = target != null && target.state != null,
      targetName = target?.name,
      targetKind = when (target?.kind) {
        AudioEffectsTargetKind.AUDIO_TRACK -> "Audio"
        AudioEffectsTargetKind.VIDEO -> "Video"
        AudioEffectsTargetKind.OVERLAY -> "Overlay"
        null -> null
      },
      onClose = onClose,
      onReset = ::reset
    )

    if (target == null) {
      NoClipWithAudioSelectedState()
      return@Column
    }

    AudioEffectsCategoryTabs(
      selected = category,
      onSelect = { category = it }
    )

    val presets = AudioEffectCatalog.forCategory(category)
    val gridState = rememberLazyGridState()
    LazyVerticalGrid(
      columns = GridCells.Fixed(4),
      state = gridState,
      modifier = Modifier
        .fillMaxWidth()
        .weight(1f)
        .padding(horizontal = 10.dp)
        .testTag("audio_effects_preset_grid"),
      horizontalArrangement = Arrangement.spacedBy(8.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      val state = target.state
      val gain = state?.parameters?.outputGainDb?.takeIf { it.isFinite() }?.coerceIn(-24f, 24f)
      if (state != null && gain != null) item(key = "effect_controls", span = { GridItemSpan(maxLineSpan) }) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp)) {
          Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Output ${gain.roundToInt()} dB", Modifier.weight(1f), color = TextPrimary, fontSize = 12.sp)
            Text("Enabled", color = TextSecondary, fontSize = 11.sp)
            Switch(
              checked = state.isEnabled,
              onCheckedChange = { edit(state.copy(isEnabled = it), "Audio Effects: ${if (it) "Enable" else "Bypass"}") },
              modifier = Modifier.padding(start = 6.dp).testTag("audio_effects_enable")
            )
            TextButton(onClick = { edit(null, "Audio Effects: Remove") }, modifier = Modifier.testTag("audio_effects_remove")) {
              Text("Remove", fontSize = 12.sp)
            }
          }
          Slider(
            value = gain,
            enabled = state.isEnabled,
            valueRange = -24f..24f,
            onValueChange = { value ->
              val current = viewModel.timelineEngine.getClipAudioEffectTool(target.id)
              val params = current?.parameters
              if (current != null && params != null && current.isEnabled && params.outputGainDb != value) {
                edit(current.copy(parameters = params.copy(outputGainDb = value)), "Audio Effects: Output gain",
                  undo = !gainDragStarted)
                gainDragStarted = true
              }
            },
            onValueChangeFinished = { gainDragStarted = false },
            modifier = Modifier.fillMaxWidth().testTag("audio_effects_output_gain")
          )
        }
      }
      auditionMessage?.let { message ->
        item(key = "effect_audition_message", span = { GridItemSpan(maxLineSpan) }) {
          Text(message, Modifier.padding(horizontal = 10.dp), color = TextSecondary, fontSize = 11.sp)
        }
      }

      items(presets, key = { it.id }) { preset ->
        AudioEffectPresetCard(
          preset = preset,
          isSelected = preset.id == appliedId,
          enabled = target.state?.isEnabled ?: true,
          onClick = { apply(preset) }
        )
      }
      item { Spacer(Modifier.height(8.dp)) }
    }
  }
}

@Composable
private fun AudioEffectsHeader(
  enabled: Boolean,
  targetName: String?,
  targetKind: String?,
  onClose: () -> Unit,
  onReset: () -> Unit
) {
  Row(
    modifier = Modifier
      .fillMaxWidth()
      .padding(start = 6.dp, end = 10.dp, top = 6.dp, bottom = 4.dp),
    verticalAlignment = Alignment.CenterVertically
  ) {
    IconButton(
      onClick = onClose,
      modifier = Modifier
        .size(30.dp)
        .testTag("audio_effects_close")
    ) {
      Icon(Icons.Default.Close, contentDescription = "Close Audio Effects", tint = TextSecondary, modifier = Modifier.size(18.dp))
    }
    Row(
      modifier = Modifier.weight(1f),
      horizontalArrangement = Arrangement.Center,
      verticalAlignment = Alignment.CenterVertically
    ) {
      // The tool edits ONE clip: keep its name and track in view so the user always knows which
      // clip the tapped preset will process (and which one Reset clears).
      Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          Icon(Icons.Default.GraphicEq, contentDescription = null, tint = CyanAccent, modifier = Modifier.size(16.dp))
          Spacer(Modifier.width(6.dp))
          Text(
            text = "Audio Effects",
            color = TextPrimary,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1
          )
        }
        Text(
          text = if (targetName != null) "$targetName · $targetKind" else "Select a clip with audio",
          color = if (targetName != null) CyanAccent else TextSecondary.copy(alpha = 0.7f),
          fontSize = 10.sp,
          fontWeight = if (targetName != null) FontWeight.Medium else FontWeight.Normal,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis
        )
      }
    }
    Row(
      modifier = Modifier
        .clip(RoundedCornerShape(8.dp))
        .clickable(enabled = enabled, onClick = onReset)
        .padding(horizontal = 8.dp, vertical = 5.dp)
        .testTag("audio_effects_reset"),
      verticalAlignment = Alignment.CenterVertically
    ) {
      Icon(
        Icons.Default.RestartAlt,
        contentDescription = "Reset Audio Effects",
        tint = if (enabled) CyanAccent else TextSecondary.copy(alpha = 0.4f),
        modifier = Modifier.size(15.dp)
      )
      Spacer(Modifier.width(4.dp))
      Text(
        text = "Reset",
        color = if (enabled) TextPrimary else TextSecondary.copy(alpha = 0.4f),
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold
      )
    }
  }
}

@Composable
private fun NoClipWithAudioSelectedState() {
  Column(
    modifier = Modifier
      .fillMaxWidth()
      .padding(horizontal = 24.dp, vertical = 24.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(6.dp)
  ) {
    Icon(Icons.Default.GraphicEq, contentDescription = null, tint = TextSecondary.copy(alpha = 0.5f), modifier = Modifier.size(28.dp))
    Text(
      text = "Select a video or audio clip that has sound",
      color = TextPrimary,
      fontSize = 13.sp,
      fontWeight = FontWeight.SemiBold
    )
    Text(
      text = "Audio Effects apply to the selected clip's audio — a main video clip, an overlay or an audio-track clip.",
      color = TextSecondary,
      fontSize = 11.sp,
      textAlign = TextAlign.Center
    )
  }
}

@Composable
private fun AudioEffectsCategoryTabs(
  selected: AudioEffectCategory,
  onSelect: (AudioEffectCategory) -> Unit
) {
  Row(
    modifier = Modifier
      .fillMaxWidth()
      .padding(horizontal = 10.dp, vertical = 6.dp)
      .background(StudioSurfaceVariant, RoundedCornerShape(10.dp))
      .padding(3.dp),
    horizontalArrangement = Arrangement.spacedBy(3.dp)
  ) {
    AudioEffectCategory.entries.forEach { category ->
      val isSelected = category == selected
      val background by animateColorAsState(
        targetValue = if (isSelected) CyanAccent.copy(alpha = 0.20f) else Color.Transparent,
        label = "audio_effects_tab_bg"
      )
      val textColor by animateColorAsState(
        targetValue = if (isSelected) CyanAccent else TextSecondary,
        label = "audio_effects_tab_text"
      )
      Box(
        modifier = Modifier
          .weight(1f)
          .clip(RoundedCornerShape(8.dp))
          .background(background)
          .then(
            if (isSelected) Modifier.border(1.dp, CyanAccent.copy(alpha = 0.55f), RoundedCornerShape(8.dp))
            else Modifier
          )
          .clickable { onSelect(category) }
          .padding(vertical = 7.dp)
          .testTag("audio_effects_tab_${category.name.lowercase()}"),
        contentAlignment = Alignment.Center
      ) {
        Text(
          text = category.displayName,
          color = textColor,
          fontSize = 12.sp,
          fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
          maxLines = 1
        )
      }
    }
  }
}

@Composable
private fun AudioEffectPresetCard(
  preset: AudioEffectPreset,
  isSelected: Boolean,
  enabled: Boolean,
  onClick: () -> Unit
) {
  val context = LocalContext.current
  // Illustration thumbnails: decoded off the composition thread on first use, then cached
  // forever (AudioPresetArt). Every shipped preset has bundled art; the procedural waveform
  // plot stays as the fallback for any id without art (never a blank card).
  val artBitmap by produceState<android.graphics.Bitmap?>(initialValue = null, preset.id) {
    value = withContext(Dispatchers.Default) { AudioPresetArt.bitmap(preset, context) }
  }
  val waveformBitmap by produceState<android.graphics.Bitmap?>(initialValue = null, preset.id) {
    if (!AudioPresetArt.hasArt(preset.id)) {
      value = withContext(Dispatchers.Default) { AudioEffectThumbnails.thumbnail(preset) }
    }
  }
  val borderColor by animateColorAsState(
    targetValue = if (isSelected) CyanAccent else StudioBorder,
    label = "audio_effect_card_border"
  )
  val scale by animateFloatAsState(if (isSelected) 1.03f else 1f, label = "audio_effect_card_scale")

  PresetCard(
    isSelected = isSelected,
    onClick = onClick,
    modifier = Modifier.scale(scale),
    radius = 10.dp,
    background = StudioSurfaceVariant,
    borderColor = borderColor,
    selectedBorderColor = borderColor,
    borderWidth = 1.dp,
    selectedBorderWidth = 1.5.dp,
    tag = "audio_effect_card_${preset.id}",
    contentModifier = Modifier.padding(4.dp),
  ) {
    // Square image area so character portraits occupy most of the thumbnail (the previous
    // 2:1 box center-cropped faces); paddings, spacings and name typography are unchanged.
    Box(
      modifier = Modifier
        .fillMaxWidth()
        .aspectRatio(1f)
        .clip(RoundedCornerShape(7.dp))
        .background(Color.Black)
    ) {
      val frame = artBitmap ?: waveformBitmap
      if (frame != null) {
        Image(
          bitmap = frame.asImageBitmap(),
          contentDescription = preset.name,
          modifier = Modifier.fillMaxSize()
        )
      }
      if (isSelected) {
        Box(
          modifier = Modifier
            .align(Alignment.TopEnd)
            .padding(3.dp)
            .size(14.dp)
            .background(CyanAccent, CircleShape),
          contentAlignment = Alignment.Center
        ) {
          Icon(Icons.Default.Check, contentDescription = "Applied", tint = Color.Black, modifier = Modifier.size(10.dp))
        }
      }
      if (isSelected && !enabled) {
        Box(
          modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.55f)),
          contentAlignment = Alignment.Center
        ) {
          Text("OFF", color = TextPrimary, fontSize = 9.sp, fontWeight = FontWeight.Bold)
        }
      }
    }
    Spacer(Modifier.height(3.dp))
    Text(
      text = preset.name,
      color = if (isSelected) CyanAccent else TextPrimary,
      fontSize = 9.5.sp,
      fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
      textAlign = TextAlign.Center,
      maxLines = 2,
      minLines = 2,
      overflow = TextOverflow.Ellipsis,
      lineHeight = 11.sp
    )
  }
}
