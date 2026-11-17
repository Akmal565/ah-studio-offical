package com.example.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.engine.ai.cutout.CutoutBrushTool

/**
 * Paint surface for the background-removal corrections, mounted OVER the real preview frame while a
 * brush mode is armed.
 *
 * It captures strokes in full-frame normalised coordinates (origin top-left, exactly like the
 * retouch panel's brush) and hands each finished stroke to the ViewModel, which stores it on the
 * clip. The GPU compositor rasterises the same vectors into the matte it uses for the preview AND
 * for the export, so what is painted here is what is rendered - there is no separate brush bitmap
 * that only the UI knows about.
 *
 * While armed the overlay consumes touches, so painting never scrubs/zooms the timeline; disarming
 * the brush (Off) removes the overlay and gives the preview its normal gestures back.
 */
@Composable
fun CutoutBrushOverlay(
  tool: CutoutBrushTool,
  onStroke: (List<Float>) -> Unit,
  modifier: Modifier = Modifier,
) {
  var live by remember { mutableStateOf<List<Float>>(emptyList()) }
  var drawing by remember { mutableStateOf(false) }
  val accent = if (tool.mode == CutoutBrushTool.MODE_ERASE) Color(0xFFFF6B6B) else Color(0xFF3DDC97)

  Box(
    modifier = modifier
      .background(Color.Transparent)
      .testTag("cutout_brush_surface")
      .pointerInput(tool.mode, tool.radius) {
        awaitPointerEventScope {
          while (true) {
            val event = awaitPointerEvent()
            val sz = size
            when (event.type) {
              PointerEventType.Press -> {
                // Synthetic/cancelled events can arrive with an empty change list.
                val p = event.changes.firstOrNull()?.position
                if (p != null) {
                  drawing = true
                  live = listOf(
                    (p.x / sz.width).coerceIn(0f, 1f),
                    (p.y / sz.height).coerceIn(0f, 1f),
                  )
                }
              }
              PointerEventType.Move -> if (drawing) {
                val p = event.changes.firstOrNull()?.position
                if (p != null) {
                  live = live + listOf(
                    (p.x / sz.width).coerceIn(0f, 1f),
                    (p.y / sz.height).coerceIn(0f, 1f),
                  )
                }
              }
              PointerEventType.Release -> {
                // A tap is a dot: one point is a valid stroke (the shader stamps a disc for it).
                if (drawing && live.size >= 2) onStroke(live)
                drawing = false
                live = emptyList()
              }
              else -> Unit
            }
            event.changes.forEach {
              if (event.type != PointerEventType.Release) it.consume()
            }
          }
        }
      }
  ) {
    Canvas(Modifier.fillMaxSize()) {
      val r = (tool.radius * size.width).coerceAtLeast(2f)
      if (live.size >= 2) {
        val path = Path()
        for (i in live.indices step 2) {
          val x = live[i] * size.width
          val y = live[i + 1] * size.height
          if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(path, accent.copy(alpha = 0.55f), style = Stroke(width = r * 2f))
        val lastX = live[live.size - 2] * size.width
        val lastY = live[live.size - 1] * size.height
        drawCircle(accent.copy(alpha = 0.9f), radius = r, center = Offset(lastX, lastY), style = Stroke(width = 2.dp.toPx()))
      }
      // A dashed frame reminds the user that painting here edits the composited frame.
      drawRect(
        color = accent.copy(alpha = 0.5f),
        style = Stroke(width = 1.dp.toPx())
      )
    }
  }
}
