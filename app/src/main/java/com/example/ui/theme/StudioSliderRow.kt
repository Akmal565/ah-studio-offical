package com.example.ui.theme

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit

/**
 * The single shared "labeled slider" primitive (DP-09 consolidation).
 *
 * Every tool panel used to hand-roll a near-identical [Slider] row that had drifted across the
 * app: accent colors (green/cyan/sky), slider heights (14/24/26/28dp), test-tag conventions and
 * label/value typography. This composable reproduces ALL of those per-call-site looks exactly —
 * callers pass their original colors, sizes and readout formatting as parameters, so the visual
 * output of each migrated panel is unchanged; only the implementation is shared.
 *
 * Layout families:
 *  - [StudioSliderLayout.LABEL_ABOVE]: header line `[label ....... valueText]` above the slider
 *    (optionally with a trailing affordance after the readout, e.g. a reset icon, and an optional
 *    footer line, e.g. a hint caption).
 *  - [StudioSliderLayout.LABEL_LEADING]: single row `[label] [slider] [valueText]` with fixed
 *    label/value column widths so the track never shifts while dragging.
 *
 * The value readout is a pre-rendered string ([valueText]) so callers keep full control over the
 * displayed format (percent, degrees, milliseconds, signed values, ...).
 */
enum class StudioSliderLayout { LABEL_ABOVE, LABEL_LEADING }

@Composable
fun StudioSliderRow(
  label: String,
  value: Float,
  range: ClosedFloatingPointRange<Float>,
  valueText: String,
  onChange: (Float) -> Unit,
  modifier: Modifier = Modifier,
  layout: StudioSliderLayout = StudioSliderLayout.LABEL_ABOVE,
  enabled: Boolean = true,
  sliderHeight: Dp? = null,
  accent: Color? = null,
  inactiveTrack: Color? = null,
  tag: String? = null,
  labelColor: Color = Color.Unspecified,
  labelFontSize: TextUnit = TextUnit.Unspecified,
  labelFontWeight: FontWeight? = null,
  labelStyle: TextStyle? = null,
  valueColor: Color = Color.Unspecified,
  valueFontSize: TextUnit = TextUnit.Unspecified,
  valueFontWeight: FontWeight? = null,
  valueStyle: TextStyle? = null,
  valueTextAlign: TextAlign? = null,
  labelFills: Boolean = false,
  labelWidth: Dp? = null,
  valueWidth: Dp? = null,
  rowMinHeight: Dp? = null,
  headerTrailing: (@Composable () -> Unit)? = null,
  footer: (@Composable () -> Unit)? = null,
) {
  val defaultColors = SliderDefaults.colors()
  val colors = if (accent == null && inactiveTrack == null) {
    defaultColors
  } else {
    SliderDefaults.colors(
      thumbColor = accent ?: defaultColors.thumbColor,
      activeTrackColor = accent ?: defaultColors.activeTrackColor,
      inactiveTrackColor = inactiveTrack ?: defaultColors.inactiveTrackColor,
    )
  }
  val sliderModifier = (sliderHeight?.let { Modifier.height(it) } ?: Modifier)
    .then(if (tag != null) Modifier.testTag(tag) else Modifier)

  @Composable
  fun LabelText(labelModifier: Modifier) {
    if (labelStyle != null) {
      Text(label, style = labelStyle, modifier = labelModifier)
    } else {
      Text(
        label,
        color = labelColor,
        fontSize = labelFontSize,
        fontWeight = labelFontWeight,
        modifier = labelModifier,
      )
    }
  }

  @Composable
  fun ValueText(valueModifier: Modifier = Modifier) {
    if (valueStyle != null) {
      Text(valueText, style = valueStyle, textAlign = valueTextAlign, modifier = valueModifier)
    } else {
      Text(
        valueText,
        color = valueColor,
        fontSize = valueFontSize,
        fontWeight = valueFontWeight,
        textAlign = valueTextAlign,
        modifier = valueModifier,
      )
    }
  }

  when (layout) {
    StudioSliderLayout.LABEL_ABOVE -> {
      Column(modifier = modifier) {
        Row(
          Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          LabelText(if (labelFills) Modifier.weight(1f) else Modifier)
          if (headerTrailing == null) {
            ValueText()
          } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
              ValueText()
              headerTrailing()
            }
          }
        }
        Slider(
          value = value.coerceIn(range.start, range.endInclusive),
          onValueChange = onChange,
          valueRange = range,
          enabled = enabled,
          colors = colors,
          modifier = sliderModifier,
        )
        footer?.invoke()
      }
    }
    StudioSliderLayout.LABEL_LEADING -> {
      Row(
        modifier = modifier
          .then(if (rowMinHeight != null) Modifier.heightIn(min = rowMinHeight) else Modifier),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        LabelText(labelWidth?.let { Modifier.width(it) } ?: Modifier)
        Slider(
          value = value.coerceIn(range.start, range.endInclusive),
          onValueChange = onChange,
          valueRange = range,
          enabled = enabled,
          colors = colors,
          modifier = Modifier.weight(1f).then(sliderModifier),
        )
        ValueText(valueWidth?.let { Modifier.width(it) } ?: Modifier)
      }
    }
  }
}
