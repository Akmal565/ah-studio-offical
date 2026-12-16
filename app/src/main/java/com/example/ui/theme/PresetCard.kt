package com.example.ui.theme

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * The single shared "preset card" chrome (DP-10 consolidation).
 *
 * Seven tool panels used to hand-roll the same thumbnail card — `Surface`/clipped column +
 * thumbnail + label + selected border — and the chrome had drifted between them (corner radius
 * 7/8/10dp, selected border 1 vs 1.5 vs 2dp, accent colors). This composable reproduces each
 * panel's original look exactly: callers pass their own radius, background and border colors and
 * widths, and keep their unique thumbnail/label content in the [content] slot. Only the card
 * chrome implementation is shared.
 */
@Composable
fun PresetCard(
  isSelected: Boolean,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  radius: Dp = 8.dp,
  background: Color,
  selectedBackground: Color = background,
  borderColor: Color,
  selectedBorderColor: Color = borderColor,
  borderWidth: Dp = 1.dp,
  selectedBorderWidth: Dp = borderWidth,
  tag: String? = null,
  enabled: Boolean = true,
  contentModifier: Modifier = Modifier,
  horizontalAlignment: Alignment.Horizontal = Alignment.CenterHorizontally,
  verticalArrangement: Arrangement.Vertical = Arrangement.Top,
  content: @Composable ColumnScope.() -> Unit,
) {
  val shape = RoundedCornerShape(radius)
  Surface(
    shape = shape,
    color = if (isSelected) selectedBackground else background,
    border = BorderStroke(
      width = if (isSelected) selectedBorderWidth else borderWidth,
      color = if (isSelected) selectedBorderColor else borderColor,
    ),
    modifier = modifier
      .clip(shape)
      .clickable(enabled = enabled, onClick = onClick)
      .then(if (tag != null) Modifier.testTag(tag) else Modifier),
  ) {
    Column(
      modifier = contentModifier,
      horizontalAlignment = horizontalAlignment,
      verticalArrangement = verticalArrangement,
      content = content,
    )
  }
}
