package com.example.ui.components.retouch

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.engine.retouch.core.RetouchCatalog
import com.example.engine.retouch.core.RetouchCategory
import com.example.engine.retouch.core.RetouchPresets
import com.example.engine.retouch.core.RetouchToolSpec
import com.example.engine.retouch.lighting.RelightSliderMath
import com.example.engine.retouch.state.RelightSource
import com.example.engine.retouch.state.RetouchState
import com.example.ui.StudioViewModel
import com.example.ui.theme.StudioSurface
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Lightweight Relighting workspace: ONE horizontal preset row (18 genuine parameter-driven
 * cards — no duplicate 4-column grid), inline slider for any selected tone tool, a compact
 * horizontal multi-light strip, two lightweight sub-tabs (`Light` / `Shape & Pos`) for the
 * selected positional light, and the real HSV light-color picker.
 *
 * Every control is a render input: presets write [RetouchPresets.LIGHT_LOOK_PROFILES] into the
 * selected/associated [RelightSource] (or the face-level light pass for tone grades), the
 * sliders write the same parameters [RelightLights] evaluates and LIGHT_FS renders (preview AND
 * export), and the color picker writes [RelightSource.colorArgb].
 */

private typealias ToneZone = com.example.engine.retouch.lighting.RelightPresetCatalog.ToneZone
private typealias RelightPresetKind = com.example.engine.retouch.lighting.RelightPresetCatalog.Kind
private typealias RelightPresetSpec = com.example.engine.retouch.lighting.RelightPresetCatalog.Spec

private val RELIGHT_PRESETS = com.example.engine.retouch.lighting.RelightPresetCatalog.PRESETS

private fun relightProfileOf(toolId: String) =
  com.example.engine.retouch.lighting.RelightPresetCatalog.profileOf(toolId)

// --- cached vector preset thumbnails (zero per-frame Brush allocations) -------------------------

@Composable
private fun RelightPresetThumb(spec: RelightPresetSpec, modifier: Modifier = Modifier) {
  Box(
    modifier.drawWithCache {
      val w = size.width
      val h = size.height
      val profile = relightProfileOf(spec.toolId)
      val bgBrush = Brush.verticalGradient(
        listOf(Color(0xFF1C2433), Color(0xFF0B0F1A)),
        startY = 0f,
        endY = h,
      )
      val headCx = w * 0.5f
      val headCy = h * 0.44f
      val headR = w * 0.21f
      val silhouette = Color(0xFF242E42)
      val shoulderTopLeft = Offset(headCx - w * 0.38f, headCy + headR * 0.72f)
      val shoulderSize = Size(w * 0.76f, h * 0.6f)
      val borderColor = PillBorder.copy(alpha = 0.8f)

      val toneBrush: Brush? = if (spec.kind == RelightPresetKind.TONE) {
        val tint = Color(spec.tint or 0xFF000000L)
        val lift = spec.toneLift
        val a = abs(lift).coerceIn(0.05f, 0.6f)
        when (spec.toneZone) {
          ToneZone.FACE -> Brush.radialGradient(
            listOf(tint.copy(alpha = a), Color.Transparent),
            center = Offset(headCx, headCy),
            radius = headR * 2.1f,
          )
          ToneZone.FACE_TOP -> Brush.verticalGradient(
            listOf(tint.copy(alpha = if (lift >= 0f) a else a * 0.8f), Color.Transparent),
            startY = headCy - headR * 1.6f,
            endY = headCy + headR * 0.4f,
          )
          ToneZone.FACE_BOTTOM -> Brush.verticalGradient(
            listOf(Color.Transparent, tint.copy(alpha = a)),
            startY = headCy,
            endY = headCy + headR * 1.8f,
          )
          ToneZone.FACE_SPLIT -> Brush.horizontalGradient(
            listOf(tint.copy(alpha = a), Color.Transparent, Color(0xFF000000).copy(alpha = a * 0.5f)),
            startX = headCx - headR * 1.4f,
            endX = headCx + headR * 1.4f,
          )
          ToneZone.BACKGROUND -> Brush.radialGradient(
            listOf(Color.Transparent, tint.copy(alpha = a * 0.9f)),
            center = Offset(headCx, headCy),
            radius = headR * 2.6f,
          )
          ToneZone.DIRECTIONAL -> Brush.linearGradient(
            listOf(tint.copy(alpha = a), Color.Transparent),
            start = Offset(headCx - headR, headCy - headR),
            end = Offset(headCx + headR * 1.3f, headCy + headR * 1.3f),
          )
        }
      } else null

      onDrawBehind {
        drawRect(bgBrush)
        drawCircle(silhouette, radius = headR, center = Offset(headCx, headCy))
        drawOval(silhouette, topLeft = shoulderTopLeft, size = shoulderSize)

        if (spec.kind == RelightPresetKind.LOOK && profile != null) {
          val cx = headCx
          val cy = headCy - headR * 0.55f
          val baseR = w * 0.52f * (profile.radius / 0.5f)
          val hx = baseR * profile.spreadX.coerceIn(0.4f, 2.4f) * 0.62f
          val hy = baseR * profile.spreadY.coerceIn(0.4f, 2.4f) * 0.62f
          val light = Color(profile.colorArgb or 0xFF000000L)
          val strength = (profile.intensity / 1.5f).coerceIn(0.15f, 1f)
          val feather = profile.feather.coerceIn(0.02f, 1f)
          val steps = 5
          rotate(degrees = profile.rotation, pivot = Offset(cx, cy)) {
            for (i in steps downTo 1) {
              val f = i / steps.toFloat()
              val a = (strength * (1f - f * feather * 0.85f)).coerceIn(0f, 1f)
              drawOval(
                lerp(light, Color.White, a * 0.25f).copy(alpha = a * 0.48f),
                topLeft = Offset(cx - hx * f, cy - hy * f),
                size = Size(hx * 2f * f, hy * 2f * f),
              )
            }
            drawOval(
              light.copy(alpha = (strength * 0.55f).coerceIn(0f, 1f)),
              topLeft = Offset(cx - hx * 0.18f, cy - hy * 0.18f),
              size = Size(hx * 0.36f, hy * 0.36f),
            )
          }
        } else if (toneBrush != null) {
          if (spec.toneZone == ToneZone.BACKGROUND) {
            drawRect(toneBrush)
          } else {
            drawCircle(toneBrush, radius = headR * 1.25f, center = Offset(headCx, headCy))
          }
          if (spec.toneZone == ToneZone.DIRECTIONAL) {
            val sx = headCx - headR * cos(Math.toRadians(-60.0)).toFloat()
            val sy = headCy - headR * sin(Math.toRadians(-60.0)).toFloat()
            drawLine(
              Color(spec.tint or 0xFF000000L).copy(alpha = 0.8f),
              Offset(sx, sy),
              Offset(headCx, headCy),
              strokeWidth = 2f,
            )
          }
        }

        drawRect(
          borderColor,
          topLeft = Offset(0.5f, 0.5f),
          size = Size(w - 1f, h - 1f),
          style = Stroke(1f),
        )
      }
    }
  )
}

// --- thin professional slider -------------------------------------------------------------------

/**
 * Compact horizontal slider: thin 3dp track, small 10dp thumb, full-width drag + tap seek.
 * Value is 0..100 (the displayed contract); keyed on [Unit] with [rememberUpdatedState] so
 * dragging never restarts the pointer gesture coroutine mid-drag.
 */
@Composable
private fun ThinSlider(
  value: Float,
  onValueChange: (Float) -> Unit,
  modifier: Modifier = Modifier,
) {
  val latestValue by rememberUpdatedState(value)
  val latestOnChange by rememberUpdatedState(onValueChange)
  var dragging by remember { mutableStateOf(false) }
  var dragStartVal by remember { mutableFloatStateOf(0f) }
  var dragPx by remember { mutableFloatStateOf(0f) }
  Box(
    modifier
      .height(24.dp)
      .pointerInput(Unit) {
        detectTapGestures { pos ->
          latestOnChange((pos.x / size.width.coerceAtLeast(1) * 100f).coerceIn(0f, 100f))
        }
      }
      .pointerInput(Unit) {
        detectHorizontalDragGestures(
          onDragStart = {
            dragStartVal = latestValue
            dragPx = 0f
            dragging = true
          },
          onDragEnd = { dragging = false },
          onDragCancel = { dragging = false },
        ) { change, dragAmount ->
          change.consume()
          dragPx += dragAmount
          latestOnChange((dragStartVal + dragPx / size.width.coerceAtLeast(1) * 100f).coerceIn(0f, 100f))
        }
      },
  ) {
    Canvas(Modifier.fillMaxSize()) {
      val cy = size.height / 2f
      val trackH = 3.dp.toPx()
      val thumbR = 5.dp.toPx()
      val frac = (value / 100f).coerceIn(0f, 1f)
      val x = frac * size.width
      drawLine(PillBorder, Offset(0f, cy), Offset(size.width, cy), strokeWidth = trackH)
      drawLine(Accent, Offset(0f, cy), Offset(x, cy), strokeWidth = trackH)
      drawCircle(if (dragging) Accent else Color.White, radius = thumbR, center = Offset(x, cy))
      drawCircle(Accent, radius = thumbR, center = Offset(x, cy), style = Stroke(1.6f))
    }
  }
}

@Composable
private fun RelightGridSlider(
  label: String,
  value: Float,
  toSlider: (Float) -> Float,
  fromSlider: (Float) -> Float,
  key: String?,
  light: RelightSource,
  viewModel: StudioViewModel,
  clipId: String,
  faceKey: String,
  commit: (Float, RelightSource) -> RelightSource,
) {
  val slider = toSlider(value).coerceIn(0f, 100f)
  val keys = key?.let { light.keyframes[it] } ?: emptyList()
  Column(Modifier.fillMaxWidth()) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Text(
        label,
        color = TextSecondary,
        fontSize = 9.5.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.weight(1f),
      )
      if (key != null) {
        Text(
          "◆${if (keys.isNotEmpty()) keys.size else ""}",
          color = if (keys.isNotEmpty()) Accent else PillBorder,
          fontSize = 9.sp,
          modifier = Modifier
            .clickable {
              viewModel.setRelightLightKeyframe(
                clipId, faceKey, light.id, key,
                viewModel.relightKeyTimeMs(clipId), value,
              )
            }
            .padding(start = 3.dp),
        )
        if (keys.isNotEmpty()) {
          Text(
            "✕",
            color = TextSecondary,
            fontSize = 8.sp,
            modifier = Modifier
              .clickable { viewModel.clearRelightLightKeyframes(clipId, faceKey, light.id, key) }
              .padding(start = 3.dp),
          )
        }
      }
      Text(
        "${slider.toInt()}",
        color = TextPrimary,
        fontSize = 9.5.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(start = 4.dp),
      )
    }
    ThinSlider(
      value = slider,
      onValueChange = { s ->
        viewModel.updateRelightLight(clipId, faceKey, light.id) { l -> commit(fromSlider(s), l) }
      },
      modifier = Modifier.fillMaxWidth(),
    )
  }
}

@Composable
private fun RelightGridSliderPass(
  label: String,
  value: Float,
  toSlider: (Float) -> Float,
  fromSlider: (Float) -> Float,
  field: String,
  viewModel: StudioViewModel,
  clipId: String,
  faceKey: String,
) {
  val slider = toSlider(value).coerceIn(0f, 100f)
  Column(Modifier.fillMaxWidth()) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Text(
        label,
        color = TextSecondary,
        fontSize = 9.5.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.weight(1f),
      )
      Text(
        "${slider.toInt()}",
        color = TextPrimary,
        fontSize = 9.5.sp,
        fontWeight = FontWeight.SemiBold,
      )
    }
    ThinSlider(
      value = slider,
      onValueChange = { s -> viewModel.setRetouchLight(clipId, faceKey, field, fromSlider(s)) },
      modifier = Modifier.fillMaxWidth(),
    )
  }
}

// --- light color: swatches + real HSV picker ----------------------------------------------------

internal val RELIGHT_PRESET_COLORS = listOf(
  0xFFFFFFL, // neutral white
  0xFFE9D5B8L, // warm tungsten
  0xFFD0E4FFL, // cool daylight
  0xFFFFD9A0L, // golden hour
  0xFFB8C6FFL, // lavender rim
  0xFFFFC4D0L, // rose fill
  0xFFA8F0C0L, // mint gel
  0xFFFFB46BL, // amber gel
)

@Composable
private fun RelightColorControl(
  current: Long,
  onPick: (Long) -> Unit,
) {
  var showPicker by remember { mutableStateOf(false) }
  val currentRgb = current and 0xFFFFFFL
  Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(top = 2.dp)) {
    Text("Color", color = TextSecondary, fontSize = 10.sp, modifier = Modifier.width(46.dp))
    RELIGHT_PRESET_COLORS.take(6).forEach { argb ->
      val selected = currentRgb == (argb and 0xFFFFFFL)
      Box(
        Modifier
          .padding(end = 6.dp)
          .size(18.dp)
          .background(Color(argb or 0xFF000000L), CircleShape)
          .border(
            if (selected) 2.dp else 1.dp,
            if (selected) Accent else PillBorder,
            CircleShape,
          )
          .clickable { onPick(argb and 0xFFFFFFL) },
      )
    }
    Spacer(Modifier.width(2.dp))
    Box(
      Modifier
        .size(20.dp)
        .background(
          Brush.sweepGradient(
            listOf(
              Color(0xFFFF0000), Color(0xFFFFFF00), Color(0xFF00FF00),
              Color(0xFF00FFFF), Color(0xFF0000FF), Color(0xFFFF00FF), Color(0xFFFF0000),
            ),
          ),
          CircleShape,
        )
        .border(1.dp, PillBorder, CircleShape)
        .clickable { showPicker = true },
      contentAlignment = Alignment.Center,
    ) {
      Box(
        Modifier
          .size(10.dp)
          .background(Color(current or 0xFF000000L), CircleShape),
      )
    }
  }

  if (showPicker) {
    RelightColorPickerDialog(
      initial = current,
      onDismiss = { showPicker = false },
      onConfirm = { argb ->
        onPick(argb)
        showPicker = false
      },
    )
  }
}

private fun argbToHsv(argb: Long): Triple<Float, Float, Float> =
  com.example.engine.retouch.lighting.RelightColorMath.argbToHsv(argb)

private fun hsvToArgb(h: Float, s: Float, v: Float): Long =
  com.example.engine.retouch.lighting.RelightColorMath.hsvToArgb(h, s, v)

@Composable
private fun RelightColorPickerDialog(
  initial: Long,
  onDismiss: () -> Unit,
  onConfirm: (Long) -> Unit,
) {
  val (h0, s0, v0) = argbToHsv(initial)
  var hue by remember { mutableFloatStateOf(h0) }
  var sat by remember { mutableFloatStateOf(s0) }
  var value by remember { mutableFloatStateOf(v0) }
  val preview = Color(hsvToArgb(hue, sat, value) or 0xFF000000L)

  androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
    Column(
      Modifier
        .background(StudioSurface, RoundedCornerShape(14.dp))
        .border(1.dp, PillBorder, RoundedCornerShape(14.dp))
        .padding(16.dp)
        .width(268.dp),
    ) {
      Text("Light color", color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
      Spacer(Modifier.height(10.dp))
      Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
          Modifier
            .size(34.dp)
            .background(preview, CircleShape)
            .border(1.5.dp, PillBorder, CircleShape),
        )
        Spacer(Modifier.width(10.dp))
        Text(
          "#%06X".format(hsvToArgb(hue, sat, value)),
          color = TextSecondary,
          fontSize = 11.sp,
        )
      }
      Spacer(Modifier.height(10.dp))
      Canvas(
        Modifier
          .fillMaxWidth()
          .height(140.dp)
          .clip(RoundedCornerShape(8.dp))
          .pointerInput(Unit) {
            detectTapGestures { pos ->
              sat = (pos.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
              value = 1f - (pos.y / size.height.coerceAtLeast(1)).coerceIn(0f, 1f)
            }
          }
          .pointerInput(Unit) {
            detectDragGestures { change, _ ->
              change.consume()
              sat = (change.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
              value = 1f - (change.position.y / size.height.coerceAtLeast(1)).coerceIn(0f, 1f)
            }
          },
      ) {
        val pure = Color.hsv(hue, 1f, 1f)
        drawRect(Brush.horizontalGradient(listOf(Color.White, pure)))
        drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black)))
        drawCircle(
          Color.White,
          radius = 7f,
          center = Offset(sat * size.width, (1f - value) * size.height),
          style = Stroke(2f),
        )
      }
      Spacer(Modifier.height(10.dp))
      Canvas(
        Modifier
          .fillMaxWidth()
          .height(18.dp)
          .clip(RoundedCornerShape(9.dp))
          .pointerInput(Unit) {
            detectTapGestures { pos -> hue = (pos.x / size.width.coerceAtLeast(1) * 360f).coerceIn(0f, 360f) }
          }
          .pointerInput(Unit) {
            detectHorizontalDragGestures { change, _ ->
              change.consume()
              hue = (change.position.x / size.width.coerceAtLeast(1) * 360f).coerceIn(0f, 360f)
            }
          },
      ) {
        drawRect(
          Brush.horizontalGradient(
            listOf(
              Color.hsv(0f, 1f, 1f), Color.hsv(60f, 1f, 1f), Color.hsv(120f, 1f, 1f),
              Color.hsv(180f, 1f, 1f), Color.hsv(240f, 1f, 1f), Color.hsv(300f, 1f, 1f),
              Color.hsv(360f, 1f, 1f),
            ),
          ),
        )
        drawCircle(
          Color.White,
          radius = 8f,
          center = Offset((hue / 360f) * size.width, size.height / 2f),
          style = Stroke(2f),
        )
      }
      Spacer(Modifier.height(10.dp))
      Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        RELIGHT_PRESET_COLORS.forEach { argb ->
          Box(
            Modifier
              .size(18.dp)
              .background(Color(argb or 0xFF000000L), CircleShape)
              .border(1.dp, PillBorder, CircleShape)
              .clickable {
                val (h, s, v) = argbToHsv(argb)
                hue = h; sat = s; value = v
              },
          )
        }
      }
      Spacer(Modifier.height(12.dp))
      Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        Text(
          "Cancel",
          color = TextSecondary,
          fontSize = 12.sp,
          modifier = Modifier
            .clickable { onDismiss() }
            .padding(horizontal = 10.dp, vertical = 4.dp),
        )
        Text(
          "Apply",
          color = Accent,
          fontSize = 12.sp,
          fontWeight = FontWeight.SemiBold,
          modifier = Modifier
            .clickable { onConfirm(hsvToArgb(hue, sat, value)) }
            .padding(horizontal = 10.dp, vertical = 4.dp),
        )
      }
    }
  }
}

// --- preset row ---------------------------------------------------------------------------------

private fun presetApplied(
  state: RetouchState,
  faceKey: String,
  spec: RelightPresetSpec,
  selectedLightLookId: String?,
): Boolean = when (spec.kind) {
  RelightPresetKind.LOOK ->
    selectedLightLookId == spec.toolId ||
      RetouchPresets.isLightLookActive(state, faceKey, spec.toolId)
  RelightPresetKind.TONE ->
    abs(state.faceState(faceKey).lighting.intensityOf(spec.toolId)) > 0.001f
}

@Composable
private fun RelightPresetRow(
  state: RetouchState,
  faceKey: String,
  selectedLightLookId: String?,
  selectedToolId: String?,
  onPick: (RelightPresetSpec, RetouchToolSpec) -> Unit,
) {
  LazyRow(
    horizontalArrangement = Arrangement.spacedBy(6.dp),
    modifier = Modifier
      .fillMaxWidth()
      .padding(vertical = 4.dp)
      .testTag("relight_preset_row"),
  ) {
    itemsIndexed(RELIGHT_PRESETS, key = { _, it -> it.toolId }) { _, spec ->
      val tool = RetouchCatalog.toolOf(spec.toolId) ?: return@itemsIndexed
      val applied = presetApplied(state, faceKey, spec, selectedLightLookId)
      val selected = selectedToolId == spec.toolId
      Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
          .width(66.dp)
          .clip(RoundedCornerShape(10.dp))
          .background(if (selected) CardSelectedBg else if (applied) PillBorder.copy(alpha = 0.55f) else CardBg)
          .border(
            if (selected || applied) 1.2.dp else 1.dp,
            if (selected || applied) Accent else PanelBorder,
            RoundedCornerShape(10.dp),
          )
          .clickable { onPick(spec, tool) }
          .padding(4.dp),
      ) {
        RelightPresetThumb(
          spec,
          Modifier
            .size(width = 56.dp, height = 40.dp)
            .clip(RoundedCornerShape(7.dp)),
        )
        Spacer(Modifier.height(3.dp))
        Text(
          spec.label,
          color = if (selected || applied) Accent else TextBody,
          fontSize = 8.5.sp,
          lineHeight = 9.5.sp,
          fontWeight = if (selected || applied) FontWeight.SemiBold else FontWeight.Normal,
          textAlign = TextAlign.Center,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
        )
      }
    }
  }
}

// --- the lightweight workspace section ----------------------------------------------------------

/**
 * Lightweight Relighting workspace body rendered directly when the Relighting tab is active:
 *  1. ONE horizontal 18-preset row (no duplicate 4-column gallery);
 *  2. Compact inline slider whenever a TONE preset is selected (supports signed & unsigned);
 *  3. Horizontal multi-light chip strip + `+ Add light` + `Reset all`;
 *  4. Compact two-pill light editor (`Light` vs `Shape & Pos`) + HSV color picker so at most
 *     5–7 sliders render at once with minimal layout overhead.
 */
@Composable
internal fun RelightWorkspaceSection(
  viewModel: StudioViewModel,
  clipId: String,
  faceKey: String,
  state: RetouchState,
  selectedToolId: String?,
  onSelectTool: (String) -> Unit,
  confirmResetAll: Boolean,
  onRequestResetAll: () -> Unit,
) {
  val lights = viewModel.relightLightsOf(clipId, faceKey)
  LaunchedEffect(clipId, lights.size) {
    val curId = viewModel.selectedRelightLightId
    if (curId != null && lights.none { it.id == curId }) {
      viewModel.selectedRelightLightId = lights.firstOrNull()?.id
    }
  }
  val sel = lights.firstOrNull { it.id == viewModel.selectedRelightLightId }
  val selectedLightLookId = sel?.lookId?.takeIf { it.isNotBlank() }
  val fl = state.faceState(faceKey).lighting
  var lightSubTab by remember { mutableIntStateOf(0) } // 0 = Light, 1 = Shape & Pos

  Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
    RelightPresetRow(
      state = state,
      faceKey = faceKey,
      selectedLightLookId = selectedLightLookId,
      selectedToolId = selectedToolId,
      onPick = { spec, tool ->
        onSelectTool(tool.id)
        if (spec.kind == RelightPresetKind.TONE) {
          // Only seed default intensity if the tone tool is currently off; if the user already
          // tuned it, tapping selects it for further adjustment without clobbering their value.
          if (abs(fl.intensityOf(tool.id)) <= 0.001f) {
            viewModel.applyRelightPresetFromWorkspace(clipId, faceKey, tool)
          }
        } else {
          viewModel.applyRelightPresetFromWorkspace(clipId, faceKey, tool)
        }
      },
    )

    // Inline adjustment slider for any selected TONE tool (signed or unsigned).
    val selectedSpec = selectedToolId?.let { id -> RELIGHT_PRESETS.firstOrNull { it.toolId == id } }
    val selectedToneTool = if (selectedSpec?.kind == RelightPresetKind.TONE) {
      RetouchCatalog.toolOf(selectedSpec.toolId)
    } else null
    if (selectedToneTool != null) {
      val engineVal = fl.intensityOf(selectedToneTool.id)
      val sliderVal = if (selectedToneTool.signed || selectedToneTool.min < 0f) {
        (engineVal * 50f + 50f).coerceIn(0f, 100f)
      } else {
        (engineVal * 100f).coerceIn(0f, 100f)
      }
      Column(
        Modifier
          .fillMaxWidth()
          .padding(top = 2.dp)
          .clip(RoundedCornerShape(8.dp))
          .background(CardBg)
          .border(1.dp, PanelBorder, RoundedCornerShape(8.dp))
          .padding(horizontal = 10.dp, vertical = 4.dp),
      ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          Text(
            selectedToneTool.label,
            color = TextPrimary,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f),
          )
          if (abs(engineVal) > 0.001f) {
            Text(
              "Reset",
              color = TextSecondary,
              fontSize = 10.sp,
              modifier = Modifier
                .padding(end = 10.dp)
                .clickable {
                  viewModel.resetRetouchTool(clipId, faceKey, RetouchCategory.RELIGHTING, selectedToneTool.id)
                },
            )
          }
          Text(
            "${(engineVal * 100f).toInt()}",
            color = Accent,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
          )
        }
        ThinSlider(
          value = sliderVal,
          onValueChange = { s ->
            val engine = if (selectedToneTool.signed || selectedToneTool.min < 0f) {
              ((s - 50f) / 50f).coerceIn(-1f, 1f)
            } else {
              (s / 100f).coerceIn(0f, 1f)
            }
            viewModel.setRetouchTool(clipId, faceKey, RetouchCategory.RELIGHTING, selectedToneTool.id, engine)
          },
          modifier = Modifier.fillMaxWidth(),
        )
      }
    }

    // Compact multi-light bar: count, + Add light, Reset all, and horizontal light chips.
    Row(
      verticalAlignment = Alignment.CenterVertically,
      modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
    ) {
      Text(
        "Light sources (${lights.size}/${RelightSource.MAX_LIGHTS})",
        color = TextPrimary,
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.weight(1f),
      )
      Text(
        if (confirmResetAll) "Sure?" else "Reset all",
        color = if (state.isIdentity() && !confirmResetAll) ControlDisabled else Accent,
        fontSize = 10.5.sp,
        modifier = Modifier
          .padding(end = 10.dp)
          .clickable(enabled = !state.isIdentity() || confirmResetAll) { onRequestResetAll() }
          .padding(horizontal = 4.dp, vertical = 2.dp),
      )
      Text(
        "+ Add light",
        color = if (lights.size < RelightSource.MAX_LIGHTS) Accent else ControlDisabled,
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier
          .clickable(enabled = lights.size < RelightSource.MAX_LIGHTS) {
            viewModel.addRelightLight(clipId, faceKey, seedFromPreset = true)
          }
          .padding(horizontal = 4.dp, vertical = 2.dp),
      )
    }

    if (lights.isNotEmpty()) {
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .horizontalScroll(rememberScrollState())
          .padding(top = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        lights.forEachIndexed { index, light ->
          val selectedChip = light.id == viewModel.selectedRelightLightId
          Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
              .clip(RoundedCornerShape(14.dp))
              .background(if (selectedChip) CardSelectedBg else CardBg)
              .border(1.dp, if (selectedChip) Accent else PanelBorder, RoundedCornerShape(14.dp))
              .clickable { viewModel.selectedRelightLightId = if (selectedChip) null else light.id }
              .padding(horizontal = 8.dp, vertical = 4.dp),
          ) {
            Box(
              Modifier
                .size(8.dp)
                .background(Color(light.colorArgb or 0xFF000000L), CircleShape)
                .border(0.8.dp, PillBorder, CircleShape),
            )
            Spacer(Modifier.width(5.dp))
            Text(
              light.displayName(index),
              color = if (selectedChip) TextPrimary else TextSecondary,
              fontSize = 10.sp,
              fontWeight = if (selectedChip) FontWeight.SemiBold else FontWeight.Normal,
            )
            Spacer(Modifier.width(5.dp))
            Icon(
              if (light.enabled) Icons.Default.Visibility else Icons.Default.VisibilityOff,
              contentDescription = if (light.enabled) "Disable light" else "Enable light",
              tint = if (light.enabled) Accent else TextSecondary,
              modifier = Modifier
                .size(14.dp)
                .clickable { viewModel.toggleRelightLight(clipId, faceKey, light.id, !light.enabled) },
            )
          }
        }
      }
    }

    if (sel != null) {
      // Compact mode + actions + sub-tab switcher in minimal vertical footprint.
      Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(top = 5.dp),
      ) {
        listOf(
          RelightSource.MODE_FACE to "Face tracking",
          RelightSource.MODE_MANUAL to "Manual",
        ).forEach { (mode, label) ->
          val active = sel.mode == mode
          Text(
            label,
            color = if (active) Accent else TextSecondary,
            fontSize = 10.sp,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier
              .clip(RoundedCornerShape(6.dp))
              .background(if (active) CardSelectedBg else Color.Transparent)
              .clickable { if (sel.mode != mode) relightSwitchMode(viewModel, clipId, faceKey, sel, mode) }
              .padding(horizontal = 6.dp, vertical = 2.dp),
          )
        }
        Spacer(Modifier.weight(1f))
        listOf<Pair<String, () -> Unit>>(
          "Dup" to { viewModel.duplicateRelightLight(clipId, faceKey, sel.id) },
          "Reset" to { viewModel.resetRelightLight(clipId, faceKey, sel.id) },
          "Del" to { viewModel.deleteRelightLight(clipId, faceKey, sel.id) },
        ).forEach { (label, action) ->
          Text(
            label,
            color = if (label == "Del") Color(0xFFF87171) else Accent,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier
              .padding(start = 8.dp)
              .clickable { action() }
              .padding(horizontal = 2.dp, vertical = 2.dp),
          )
        }
      }

      // Sub-tab switcher: keeps only 5–7 sliders mounted at a time (lightweight layout).
      Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 2.dp),
      ) {
        listOf("Light", "Shape & Pos").forEachIndexed { idx, title ->
          val active = lightSubTab == idx
          Text(
            title,
            color = if (active) BtnDarkText else TextSecondary,
            fontSize = 10.sp,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
            modifier = Modifier
              .clip(RoundedCornerShape(10.dp))
              .background(if (active) Accent else CardBg)
              .border(1.dp, if (active) Accent else PanelBorder, RoundedCornerShape(10.dp))
              .clickable { lightSubTab = idx }
              .padding(horizontal = 10.dp, vertical = 3.dp),
          )
        }
      }

      if (lightSubTab == 0) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth().padding(top = 2.dp)) {
          Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            RelightGridSlider("Intensity", sel.intensity,
              RelightSliderMath::intensityToSlider, RelightSliderMath::intensityFromSlider,
              RelightSource.KEY_INTENSITY, sel, viewModel, clipId, faceKey) { v, l -> l.copy(intensity = v) }
            RelightGridSlider("Radius", sel.radius,
              RelightSliderMath::radiusToSlider, RelightSliderMath::radiusFromSlider,
              RelightSource.KEY_RADIUS, sel, viewModel, clipId, faceKey) { v, l -> l.copy(radius = v) }
            RelightGridSlider("Falloff", sel.falloff,
              RelightSliderMath::falloffToSlider, RelightSliderMath::falloffFromSlider,
              null, sel, viewModel, clipId, faceKey) { v, l -> l.copy(falloff = v) }
          }
          Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            RelightGridSlider("Temperature", sel.temperature,
              RelightSliderMath::temperatureToSlider, RelightSliderMath::temperatureFromSlider,
              RelightSource.KEY_TEMPERATURE, sel, viewModel, clipId, faceKey) { v, l -> l.copy(temperature = v) }
            RelightGridSlider("Feather", sel.feather,
              RelightSliderMath::featherToSlider, RelightSliderMath::featherFromSlider,
              RelightSource.KEY_FEATHER, sel, viewModel, clipId, faceKey) { v, l -> l.copy(feather = v) }
          }
        }
        RelightColorControl(current = sel.colorArgb, onPick = { argb ->
          viewModel.updateRelightLight(clipId, faceKey, sel.id) { it.copy(colorArgb = argb) }
        })
      } else {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth().padding(top = 2.dp)) {
          Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            RelightGridSlider("Horizontal Spread", sel.spreadX,
              RelightSliderMath::spreadToSlider, RelightSliderMath::spreadFromSlider,
              RelightSource.KEY_SPREAD_X, sel, viewModel, clipId, faceKey) { v, l -> l.copy(spreadX = v) }
            RelightGridSlider("Vertical Spread", sel.spreadY,
              RelightSliderMath::spreadToSlider, RelightSliderMath::spreadFromSlider,
              RelightSource.KEY_SPREAD_Y, sel, viewModel, clipId, faceKey) { v, l -> l.copy(spreadY = v) }
            RelightGridSlider("Rotation", sel.rotation,
              RelightSliderMath::rotationToSlider, RelightSliderMath::rotationFromSlider,
              RelightSource.KEY_ROTATION, sel, viewModel, clipId, faceKey) { v, l -> l.copy(rotation = v) }
            RelightGridSliderPass("Light Softness", fl.softness,
              RelightSliderMath::softnessToSlider, RelightSliderMath::softnessFromSlider,
              "softness", viewModel, clipId, faceKey)
          }
          Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            RelightGridSlider(
              if (sel.mode == RelightSource.MODE_MANUAL) "Position X" else "Offset X",
              if (sel.mode == RelightSource.MODE_MANUAL) sel.x else sel.offsetX,
              { RelightSliderMath.positionToSlider(sel.mode, it) },
              { RelightSliderMath.positionFromSlider(sel.mode, it) },
              RelightSource.KEY_POS_X, sel, viewModel, clipId, faceKey,
            ) { v, l -> if (l.mode == RelightSource.MODE_MANUAL) l.copy(x = v) else l.copy(offsetX = v) }
            RelightGridSlider(
              if (sel.mode == RelightSource.MODE_MANUAL) "Position Y" else "Offset Y",
              if (sel.mode == RelightSource.MODE_MANUAL) sel.y else sel.offsetY,
              { RelightSliderMath.positionToSlider(sel.mode, it) },
              { RelightSliderMath.positionFromSlider(sel.mode, it) },
              RelightSource.KEY_POS_Y, sel, viewModel, clipId, faceKey,
            ) { v, l -> if (l.mode == RelightSource.MODE_MANUAL) l.copy(y = v) else l.copy(offsetY = v) }
            RelightGridSliderPass("Light Range", fl.elevation,
              RelightSliderMath::rangeToSlider, RelightSliderMath::rangeFromSlider,
              "elevation", viewModel, clipId, faceKey)
          }
        }
      }
    } else if (selectedToneTool == null && lights.isEmpty()) {
      Text(
        "Tap a preset or + Add light. Drag handles on the preview to position, resize and rotate.",
        color = TextSecondary,
        fontSize = 10.sp,
        modifier = Modifier.padding(top = 4.dp),
      )
    }
  }
}

private fun relightSwitchMode(
  viewModel: StudioViewModel,
  clipId: String,
  faceKey: String,
  light: RelightSource,
  mode: String,
) {
  val layout = com.example.engine.retouch.lighting.RelightLayoutCache.current()
  val resolved = layout?.lights?.firstOrNull { it.id == light.id }
  viewModel.updateRelightLight(clipId, faceKey, light.id) { l ->
    if (mode == RelightSource.MODE_MANUAL) {
      val x = resolved?.x ?: (layout?.faceCenterX ?: 0.5f) + l.offsetX * (layout?.faceWidthUv ?: 0.3f)
      val y = resolved?.y ?: (layout?.faceCenterY ?: 0.5f) + l.offsetY * (layout?.faceHeightUv ?: 0.4f)
      l.copy(
        mode = mode,
        x = x.coerceIn(RelightSliderMath.POSITION_MIN, RelightSliderMath.POSITION_MAX),
        y = y.coerceIn(RelightSliderMath.POSITION_MIN, RelightSliderMath.POSITION_MAX),
      )
    } else {
      val cx = layout?.faceCenterX ?: 0.5f
      val cy = layout?.faceCenterY ?: 0.5f
      val fw = (layout?.faceWidthUv ?: 0.3f).coerceAtLeast(1e-4f)
      val fh = (layout?.faceHeightUv ?: 0.4f).coerceAtLeast(1e-4f)
      val px = resolved?.x ?: l.x
      val py = resolved?.y ?: l.y
      l.copy(
        mode = mode,
        offsetX = ((px - cx) / fw).coerceIn(RelightSliderMath.OFFSET_MIN, RelightSliderMath.OFFSET_MAX),
        offsetY = ((py - cy) / fh).coerceIn(RelightSliderMath.OFFSET_MIN, RelightSliderMath.OFFSET_MAX),
      )
    }
  }
}
