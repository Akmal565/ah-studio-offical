package com.example.ui.components.text

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.domain.model.TextClip
import com.example.engine.text.TextAnimatePresets
import com.example.engine.text.TextLayerRenderer
import com.example.engine.text.TextMotionCatalog
import kotlin.math.roundToInt
import com.example.ui.theme.TextToolAccent
import com.example.ui.theme.TextToolAccentSoft
import com.example.ui.theme.TextToolCardBorder
import com.example.ui.theme.TextToolChipIdle
import com.example.ui.theme.TextToolChipIdleBorder
import com.example.ui.theme.TextToolPanelFill
import com.example.ui.theme.TextToolThumbBg

// DP-13: gallery palette lives in the central studio palette (ui/theme/Color.kt);
// the identical private copies this file used to declare are gone.

/** One loop of every Animate-gallery thumbnail, in ms. Entry plays at the head, exit at the tail. */
private const val ANIMATE_LOOP_MS = 2400L
private const val ANIMATE_THUMB_DURATION_MS = 650L
private const val GALLERY_COLUMNS = 4

/**
 * CapCut-style animation preset gallery for the Text Tools -> Animate panel: exactly four
 * columns, a None card first in every category, and one continuously live-animated ABCD
 * text thumbnail per preset rendered through [TextLayerRenderer.drawAnimatePreview] - the
 * same evaluator the video preview and the exporter use, so each card demonstrates the real
 * animation behaviour. No static images, no icons in place of text, no placeholder handlers.
 *
 * Rendering is composition-scoped: the shared frame clock ([rememberTemplatePreviewClockMs])
 * stops when the panel leaves composition, and LazyVerticalGrid only composes visible cards,
 * so nothing animates (or allocates) while the gallery is closed or scrolled away.
 *
 * IMPORTANT: the grid below is the ONLY vertical scroller in the Animate panel. Callers that
 * need extra controls under the presets must pass them through [footer] (rendered as a
 * full-span item inside the grid) - wrapping this view in another vertically scrollable
 * container gives the grid infinite max-height constraints and crashes at measure time
 * (IllegalStateException: "Vertically scrollable component was measured with an infinity
 * maximum height constraints").
 */
@Composable
internal fun TextAnimateGalleryView(
  currentClip: TextClip?,
  onApplyIn: (String) -> Unit,
  onApplyOut: (String) -> Unit,
  onApplyCombo: (inKey: String, outKey: String) -> Unit,
  onDurationPercent: (Int) -> Unit = {},
  modifier: Modifier = Modifier,
  footer: (@Composable () -> Unit)? = null,
  initialSettingsOpenFor: String? = null
) {
  var category by remember { mutableStateOf(TextAnimatePresets.Category.IN) }
  val clockMs = rememberTemplatePreviewClockMs()

  // Per-preset duration control: the gear on the SELECTED card opens one thin 1..100% line
  // directly under that card. Nothing else lives in the panel - just the preset assets.
  var settingsOpenFor by remember { mutableStateOf(initialSettingsOpenFor) }

  // Current selection, resolved from the clip's persisted animation fields (legacy values
  // alias onto the new preset keys so an old clip still shows its active preset).
  val currentIn = currentClip?.let { TextMotionCatalog.resolveEntrance(it.animationType, it.animationIn) } ?: "None"
  val currentOut = currentClip?.animationOut ?: "None"
  val durationPercent = currentClip?.let { clip ->
    (((clip.animDurationMs.coerceAtLeast(0L).toFloat() / clip.durationMs.coerceAtLeast(100L)) * 100f)
      .roundToInt()).coerceIn(1, 100)
  } ?: 50

  Column(modifier = modifier.fillMaxSize().testTag("animate_gallery")) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
      horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
      TextAnimatePresets.Category.values().forEach { cat ->
        val selected = category == cat
        Surface(
          shape = RoundedCornerShape(16.dp),
          color = if (selected) TextToolAccent else TextToolChipIdle,
          border = androidx.compose.foundation.BorderStroke(1.dp, if (selected) TextToolAccentSoft else TextToolChipIdleBorder),
          modifier = Modifier.clickable { category = cat }.testTag(cat.tag)
        ) {
          Text(
            text = cat.label,
            color = if (selected) Color(0xFF06221D) else Color.White,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            fontSize = 12.sp,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 5.dp)
          )
        }
      }
    }

    val presets = TextAnimatePresets.byCategory(category)
    LazyVerticalGrid(
      columns = GridCells.Fixed(GALLERY_COLUMNS),
      horizontalArrangement = Arrangement.spacedBy(8.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
      contentPadding = PaddingValues(top = 2.dp, bottom = 8.dp),
      modifier = Modifier.fillMaxWidth().testTag("animate_gallery_grid")
    ) {
      val applyPick: (TextAnimatePresets.Preset) -> Unit = { preset ->
        settingsOpenFor = null
        when (category) {
          TextAnimatePresets.Category.IN -> onApplyIn(preset.inKey)
          TextAnimatePresets.Category.OUT -> onApplyOut(preset.outKey)
          TextAnimatePresets.Category.COMBO -> onApplyCombo(preset.inKey, preset.outKey)
        }
      }

      // The thin duration line rides INSIDE the same grid (full-span item directly under the
      // selected card) - the grid stays the panel's single vertical scroller, so the measure
      // crash can never come back. The list is split around the selected index to place it.
      val settingsIdx = if (settingsOpenFor == null || currentClip == null) -1
      else presets.indexOfFirst { it.key == settingsOpenFor }

      if (settingsIdx >= 0) {
        presetCards(presets.take(settingsIdx + 1), category, currentIn, currentOut, clockMs, settingsOpenFor, applyPick) { key ->
          settingsOpenFor = if (settingsOpenFor == key) null else key
        }
        item(
          key = "animate_duration_slider_${category.name}",
          span = { GridItemSpan(maxLineSpan) }
        ) {
          ThinDurationSliderRow(
            percent = durationPercent,
            onPercentChange = onDurationPercent
          )
        }
        presetCards(presets.drop(settingsIdx + 1), category, currentIn, currentOut, clockMs, settingsOpenFor, applyPick) { key ->
          settingsOpenFor = if (settingsOpenFor == key) null else key
        }
      } else {
        presetCards(presets, category, currentIn, currentOut, clockMs, settingsOpenFor, applyPick) { key ->
          settingsOpenFor = if (settingsOpenFor == key) null else key
        }
      }

      // Extra controls (if a caller ever needs any) scroll WITH the presets inside this same
      // grid, so the panel keeps exactly one vertical scroll container and stays crash-free.
      if (footer != null) {
        item(
          key = "animate_footer_controls",
          span = { GridItemSpan(maxLineSpan) }
        ) {
          footer()
        }
      }
    }
  }
}

/**
 * The preset card rows of the Animate gallery. Extracted so the list can be split around the
 * selected card to insert the full-span duration line between the two halves.
 */
private fun LazyGridScope.presetCards(
  presets: List<TextAnimatePresets.Preset>,
  category: TextAnimatePresets.Category,
  currentIn: String,
  currentOut: String,
  clockMs: Long,
  settingsOpenFor: String?,
  onPick: (TextAnimatePresets.Preset) -> Unit,
  onToggleSettings: (String) -> Unit
) {
  items(presets, key = { "${category.name}_${it.key}" }) { preset ->
    val selected = when (category) {
      TextAnimatePresets.Category.IN ->
        TextAnimatePresetsSelection.matchesIn(currentIn, preset.inKey)
      TextAnimatePresets.Category.OUT ->
        TextAnimatePresetsSelection.matchesOut(currentOut, preset.outKey)
      TextAnimatePresets.Category.COMBO ->
        TextAnimatePresetsSelection.matchesIn(currentIn, preset.inKey) &&
          TextAnimatePresetsSelection.matchesOut(currentOut, preset.outKey)
    }
    TextAnimateCard(
      preset = preset,
      selected = selected,
      showSettings = selected && preset.key != TextAnimatePresets.NONE_KEY,
      settingsOpen = settingsOpenFor == preset.key,
      clockMs = clockMs,
      onClick = { onPick(preset) },
      onToggleSettings = { onToggleSettings(preset.key) }
    )
  }
}

/**
 * The single thin 1..100% line that appears under the selected preset when its settings gear
 * is tapped. 100% = the animation plays across the whole clip, 1% = a snap; the host maps the
 * percentage onto TextClip.animDurationMs (min 100ms, never longer than the clip).
 */
@Composable
private fun ThinDurationSliderRow(
  percent: Int,
  onPercentChange: (Int) -> Unit
) {
  Row(
    modifier = Modifier
      .fillMaxWidth()
      .testTag("animate_duration_slider_row"),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(8.dp)
  ) {
    Slider(
      value = percent.coerceIn(1, 100).toFloat(),
      onValueChange = { onPercentChange(it.toInt().coerceIn(1, 100)) },
      valueRange = 1f..100f,
      colors = SliderDefaults.colors(
        thumbColor = TextToolAccent,
        activeTrackColor = TextToolAccent,
        inactiveTrackColor = Color(0xFF1E3A3A)
      ),
      modifier = Modifier
        .weight(1f)
        .height(22.dp)
        .testTag("animate_duration_percent_slider")
    )
    Text(
      text = "$percent%",
      color = Color.White,
      fontSize = 10.sp,
      fontWeight = FontWeight.SemiBold,
      modifier = Modifier.testTag("animate_duration_percent_value")
    )
  }
}

@Composable
private fun TextAnimateCard(
  preset: TextAnimatePresets.Preset,
  selected: Boolean,
  showSettings: Boolean,
  settingsOpen: Boolean,
  clockMs: Long,
  onClick: () -> Unit,
  onToggleSettings: () -> Unit
) {
  val context = LocalContext.current
  val thumbClip = remember(preset.key) {
    // The specimen (ABCD, or AHS for the second wave) is ONLY the gallery render target -
    // applying a preset never touches the user's text.
    TextClip(
      text = preset.specimen,
      timelineStartMs = 0L,
      durationMs = ANIMATE_LOOP_MS,
      animDurationMs = ANIMATE_THUMB_DURATION_MS,
      fontSizeSp = 28f,
      textColor = 0xFFFFFFFF,
      fontWeight = 700,
      alignment = "Center",
      animationType = "None",
      animationIn = preset.inKey,
      animationOut = preset.outKey,
      opacity = 1f,
      scale = 1f
    )
  }

  Column(
    modifier = Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(8.dp))
      .background(TextToolPanelFill)
      .border(
        width = if (selected) 2.dp else 1.dp,
        color = if (selected) Color.White else TextToolCardBorder,
        shape = RoundedCornerShape(8.dp)
      )
      .clickable(onClick = onClick)
      .testTag("animate_card_${preset.key}")
      .padding(4.dp),
    horizontalAlignment = Alignment.CenterHorizontally
  ) {
    Box(
      modifier = Modifier
        .fillMaxWidth()
        .aspectRatio(1.05f)
        .clip(RoundedCornerShape(6.dp))
        .background(TextToolThumbBg)
    ) {
      Canvas(modifier = Modifier.fillMaxSize().testTag("animate_thumb_${preset.key}")) {
        val w = size.width.toInt().coerceAtLeast(1)
        val h = size.height.toInt().coerceAtLeast(1)
        drawIntoCanvas { composeCanvas ->
          val native = composeCanvas.nativeCanvas
          val save = native.save()
          try {
            runCatching {
              TextLayerRenderer.drawAnimatePreview(
                canvas = native,
                clip = thumbClip,
                loopMs = clockMs,
                totalLoopMs = ANIMATE_LOOP_MS,
                width = w,
                height = h,
                context = context
              )
            }
          } finally {
            native.restoreToCount(save)
          }
        }
      }

      // Small settings gear on the SELECTED card only: tapping it opens/closes the thin
      // 1..100% duration line under this card. It consumes its own taps so the card's
      // apply-on-click handler never fires when the gear is pressed.
      if (showSettings) {
        Box(
          modifier = Modifier
            .align(Alignment.TopEnd)
            .padding(3.dp)
            .size(16.dp)
            .clip(CircleShape)
            .background(if (settingsOpen) TextToolAccent else Color(0xB30B172A))
            .clickable(onClick = onToggleSettings)
            .testTag("animate_card_settings_${preset.key}"),
          contentAlignment = Alignment.Center
        ) {
          Icon(
            imageVector = Icons.Default.Settings,
            contentDescription = "Preset duration settings",
            tint = if (settingsOpen) Color(0xFF06221D) else Color.White,
            modifier = Modifier.size(11.dp)
          )
        }
      }
    }
    Text(
      text = preset.label,
      color = Color.White,
      fontSize = 9.sp,
      fontWeight = FontWeight.SemiBold,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
      textAlign = TextAlign.Center,
      modifier = Modifier.padding(top = 3.dp)
    )
  }
}

/** Legacy-value aliasing so clips animated before the gallery still highlight their preset. */
private object TextAnimatePresetsSelection {
  private val inAliases: Map<String, String> = mapOf(
    "fade" to "fade in",
    "zoom" to "zoom in",
    "bounce" to "bounce in",
    "pop" to "pop in",
    "slide up" to "slide up in",
    "slide down" to "slide down in",
    "slide left" to "slide left in",
    "slide right" to "slide right in",
    "typewriter" to "typewriter in",
    "glitch" to "glitch in",
    "glitch in" to "glitch in",
    "elastic" to "elastic in",
    "rotate" to "rotate in",
    "reveal" to "mask reveal in",
    "letter reveal" to "mask reveal in",
    "wipe" to "mask reveal in",
    "wipe in" to "mask reveal in",
    "neon" to "neon glow in",
    "glow" to "neon glow in",
    "word reveal" to "word stagger in"
  )

  private val outAliases: Map<String, String> = mapOf(
    "slide up" to "up out",
    "slide down" to "down out",
    "pop" to "pop out"
  )

  fun matchesIn(current: String, presetInKey: String): Boolean {
    if (TextMotionCatalog.isNone(current) && presetInKey == TextAnimatePresets.NONE_KEY) return true
    val c = current.trim().lowercase()
    if (c == presetInKey.lowercase()) return true
    return inAliases[c] == presetInKey.lowercase()
  }

  fun matchesOut(current: String, presetOutKey: String): Boolean {
    if (TextMotionCatalog.isNone(current) && presetOutKey == TextAnimatePresets.NONE_KEY) return true
    val c = current.trim().lowercase()
    if (c == presetOutKey.lowercase()) return true
    return outAliases[c] == presetOutKey.lowercase()
  }
}
