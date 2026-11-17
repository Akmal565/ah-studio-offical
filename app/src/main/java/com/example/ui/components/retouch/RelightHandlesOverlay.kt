package com.example.ui.components.retouch

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.example.engine.retouch.lighting.RelightLayoutCache
import com.example.ui.StudioViewModel
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Direct-manipulation overlay for the positional relight sources, drawn ON TOP of the video
 * preview while the Retouch panel is open. The handles are the actual render parameters, not
 * decorations: they read the RESOLVED light layout of the last GPU frame (RelightLayoutCache -
 * the exact centers/extents the light shader consumed) and every drag writes back through
 * [StudioViewModel.updateRelightLight] into the same state the renderer evaluates.
 *
 * Interactions:
 *  - drag the CENTER: moves the light (face mode shifts the face-relative offset in face-width
 *    units; manual mode moves the absolute frame position);
 *  - drag a SIDE handle: stretches that axis independently (horizontal handles change
 *    Horizontal Spread, vertical handles Vertical Spread - the ellipse center never moves);
 *  - drag the ROTATION stem: rotates the ellipse;
 *  - start a drag near ANOTHER light's center: selects it (shared selection with the panel).
 *
 * Coordinate contract: the cache publishes vUv-space numbers (y up); the overlay converts to
 * screen space (y down) once, and the same conversion runs backwards for gestures. Face edits
 * target [StudioViewModel.retouchSelectedFace] (shared with the face chips and panel).
 */
@Composable
fun RelightHandlesOverlay(
  viewModel: StudioViewModel,
  clipId: String?,
  visible: Boolean,
  modifier: Modifier = Modifier,
) {
  // Only invalidate Compose when RelightLayoutCache.generation() actually changes (zero idle
  // redraws when no positional lights are active or frames are static).
  val layoutGeneration by produceState(RelightLayoutCache.generation(), visible) {
    if (!visible) return@produceState
    while (true) {
      withFrameNanos { }
      val g = RelightLayoutCache.generation()
      if (g != value) value = g
    }
  }
  val faceKey by viewModel.retouchSelectedFace.collectAsState()
  val selectedId = viewModel.selectedRelightLightId
  val latestClipId by rememberUpdatedState(clipId)
  val latestFaceKey by rememberUpdatedState(faceKey)
  val latestSelectedId by rememberUpdatedState(selectedId)

  val layForCheck = layoutGeneration.let { RelightLayoutCache.current() }
  val hasLights = visible && layForCheck != null && layForCheck.lights.isNotEmpty() &&
    (layForCheck.clipId.isEmpty() || layForCheck.clipId == clipId)

  val density = LocalDensity.current
  val stemPx = with(density) { 18.dp.toPx() }
  val handleHitPx = with(density) { 22.dp.toPx() }
  val centerHitPx = with(density) { 26.dp.toPx() }

  // Drag target captured at gesture start.
  var drag by remember { mutableStateOf<DragTarget?>(null) }
  var dragStartRotation by remember { mutableStateOf(0f) }
  var dragStartPointerAngle by remember { mutableStateOf(0f) }

  val pointerMod = if (hasLights) {
    Modifier.pointerInput(Unit) {
      detectDragGestures(
        onDragStart = { pos ->
          val lay = RelightLayoutCache.current() ?: return@detectDragGestures
          val cid = latestClipId
          if (lay.clipId.isNotEmpty() && cid != null && lay.clipId != cid) {
            drag = null
            return@detectDragGestures
          }
          val w = size.width.toFloat().coerceAtLeast(1f)
          val h = size.height.toFloat().coerceAtLeast(1f)
          fun toScreen(x: Float, y: Float) = Offset(x * w, (1f - y) * h)
          val curSelectedId = latestSelectedId
          val sel = lay.lights.firstOrNull { it.id == curSelectedId } ?: lay.lights.firstOrNull()
          if (sel == null) {
            drag = null
            return@detectDragGestures
          }
          val c = toScreen(sel.x, sel.y)
          val (axx, axy) = screenAxes(sel.rotationDeg)
          val ryx = -axy; val ryy = axx
          val hx = sel.halfX * w; val hy = sel.halfY * h
          // Drawn rotate handle sits at (0, -(hy + stemPx)) inside rotate(-rotationDeg), which
          // transforms to c - ry * (hy + stemPx) in screen coordinates.
          val handles = listOf(
            DragHandle(DragKind.SPREAD_X_POS, c + Offset(axx * hx, axy * hx)),
            DragHandle(DragKind.SPREAD_X_NEG, c - Offset(axx * hx, axy * hx)),
            DragHandle(DragKind.SPREAD_Y_POS, c + Offset(ryx * hy, ryy * hy)),
            DragHandle(DragKind.SPREAD_Y_NEG, c - Offset(ryx * hy, ryy * hy)),
            DragHandle(DragKind.ROTATE, c - Offset(ryx * (hy + stemPx), ryy * (hy + stemPx))),
            DragHandle(DragKind.CENTER, c),
          )
          val hit = handles.firstOrNull { hypot(pos.x - it.pos.x, pos.y - it.pos.y) <= handleHitPx }
          drag = when {
            hit != null -> {
              if (hit.kind == DragKind.ROTATE) {
                dragStartRotation = sel.rotationDeg
                val d = pos - c
                dragStartPointerAngle = Math.toDegrees(atan2(d.y.toDouble(), d.x.toDouble())).toFloat()
              }
              if (sel.id != curSelectedId) viewModel.selectedRelightLightId = sel.id
              DragTarget(sel.id, hit.kind)
            }
            hypot(pos.x - c.x, pos.y - c.y) <= centerHitPx -> {
              if (sel.id != curSelectedId) viewModel.selectedRelightLightId = sel.id
              DragTarget(sel.id, DragKind.CENTER)
            }
            else -> {
              val other = lay.lights.firstOrNull { l ->
                val p = toScreen(l.x, l.y)
                hypot(pos.x - p.x, pos.y - p.y) <= centerHitPx
              }
              if (other != null) {
                viewModel.selectedRelightLightId = other.id
                DragTarget(other.id, DragKind.CENTER)
              } else null
            }
          }
        },
        onDrag = { change, amount ->
          val target = drag ?: return@detectDragGestures
          change.consume()
          val cid = latestClipId ?: return@detectDragGestures
          val fk = latestFaceKey
          val lay = RelightLayoutCache.current() ?: return@detectDragGestures
          val w = size.width.toFloat().coerceAtLeast(1f)
          val h = size.height.toFloat().coerceAtLeast(1f)
          val light = lay.lights.firstOrNull { it.id == target.lightId } ?: return@detectDragGestures
          val minDim = minOf(w, h)
          when (target.kind) {
            DragKind.CENTER -> {
              val dxUv = amount.x / w
              val dyUv = -amount.y / h // vUv y is up
              if (light.bindFace) {
                val fw = lay.faceWidthUv.coerceAtLeast(1e-4f)
                val fh = lay.faceHeightUv.coerceAtLeast(1e-4f)
                viewModel.updateRelightLight(cid, fk, light.id) {
                  it.copy(
                    offsetX = (it.offsetX + dxUv / fw).coerceIn(-4f, 4f),
                    offsetY = (it.offsetY + dyUv / fh).coerceIn(-4f, 4f),
                  )
                }
              } else {
                viewModel.updateRelightLight(cid, fk, light.id) {
                  it.copy(x = (it.x + dxUv).coerceIn(-0.5f, 1.5f), y = (it.y + dyUv).coerceIn(-0.5f, 1.5f))
                }
              }
            }
            DragKind.SPREAD_X_POS, DragKind.SPREAD_X_NEG -> {
              val (axx, axy) = screenAxes(light.rotationDeg)
              val c = Offset(light.x * w, (1f - light.y) * h)
              val d = change.position - c
              val proj = (d.x * axx + d.y * axy).let { if (target.kind == DragKind.SPREAD_X_NEG) -it else it }
              val halfUv = proj.coerceAtLeast(2f) / w
              viewModel.updateRelightLight(cid, fk, light.id) {
                val base = it.radius * minDim / w
                it.copy(
                  spreadX = (halfUv / base).coerceIn(
                    com.example.engine.retouch.lighting.RelightLights.SPREAD_MIN,
                    com.example.engine.retouch.lighting.RelightLights.SPREAD_MAX,
                  )
                )
              }
            }
            DragKind.SPREAD_Y_POS, DragKind.SPREAD_Y_NEG -> {
              val (axx, axy) = screenAxes(light.rotationDeg)
              val ryx = -axy; val ryy = axx
              val c = Offset(light.x * w, (1f - light.y) * h)
              val d = change.position - c
              val proj = (d.x * ryx + d.y * ryy).let { if (target.kind == DragKind.SPREAD_Y_NEG) -it else it }
              val halfUv = proj.coerceAtLeast(2f) / h
              viewModel.updateRelightLight(cid, fk, light.id) {
                val base = it.radius * minDim / h
                it.copy(
                  spreadY = (halfUv / base).coerceIn(
                    com.example.engine.retouch.lighting.RelightLights.SPREAD_MIN,
                    com.example.engine.retouch.lighting.RelightLights.SPREAD_MAX,
                  )
                )
              }
            }
            DragKind.ROTATE -> {
              val c = Offset(light.x * w, (1f - light.y) * h)
              val d = change.position - c
              val angle = Math.toDegrees(atan2(d.y.toDouble(), d.x.toDouble())).toFloat()
              // Screen-space clockwise drag = clockwise on the preview. The shader renders a
              // +degree rotation counterclockwise on screen, so the delta negates.
              viewModel.updateRelightLight(cid, fk, light.id) {
                it.copy(rotation = (dragStartRotation - (angle - dragStartPointerAngle)).coerceIn(-180f, 180f))
              }
            }
          }
        },
        onDragEnd = { drag = null },
        onDragCancel = { drag = null },
      )
    }
  } else Modifier

  Canvas(modifier = modifier.fillMaxSize().then(pointerMod)) {
    if (!visible) return@Canvas
    @Suppress("UNUSED_EXPRESSION") layoutGeneration
    val lay = RelightLayoutCache.current() ?: return@Canvas
    if (lay.lights.isEmpty()) return@Canvas
    if (lay.clipId.isNotEmpty() && clipId != null && lay.clipId != clipId) return@Canvas
    val w = size.width; val h = size.height
    if (w <= 0f || h <= 0f) return@Canvas
    fun toScreen(x: Float, y: Float) = Offset(x * w, (1f - y) * h)
    lay.lights.forEach { l ->
      val c = toScreen(l.x, l.y)
      val hx = l.halfX * w; val hy = l.halfY * h
      val selected = l.id == selectedId
      val tint = Color(l.colorArgb)
      val rim = if (selected) Accent else tint.copy(alpha = 0.85f)
      rotate(degrees = -l.rotationDeg, pivot = c) {
        // The light's own boundary: the same ellipse the shader shades (half extents + rotation).
        drawOval(
          color = rim.copy(alpha = if (selected) 0.95f else 0.55f),
          topLeft = Offset(c.x - hx, c.y - hy),
          size = Size(hx * 2f, hy * 2f),
          style = Stroke(width = if (selected) 2.4f else 1.6f),
        )
        if (selected) {
          listOf(Offset(hx, 0f), Offset(-hx, 0f), Offset(0f, hy), Offset(0f, -hy)).forEach { off ->
            drawCircle(Color.White, radius = 5f, center = c + off)
            drawCircle(rim, radius = 7.5f, center = c + off, style = Stroke(width = 1.6f))
          }
          drawLine(rim, c + Offset(0f, -hy), c + Offset(0f, -(hy + stemPx - 4f)), strokeWidth = 1.8f)
          drawCircle(rim, radius = 6f, center = c + Offset(0f, -(hy + stemPx)))
        }
      }
      drawCircle(if (selected) Accent else rim, radius = if (selected) 6.5f else 4.5f, center = c)
      drawCircle(Color.White.copy(alpha = 0.9f), radius = 2.2f, center = c)
    }
  }
}

/** Screen-space direction of the ellipse's +X axis for a given light rotation (degrees). */
private fun screenAxes(rotationDeg: Float): Pair<Float, Float> {
  val r = Math.toRadians(-rotationDeg.toDouble())
  return cos(r).toFloat() to sin(r).toFloat()
}

private enum class DragKind { CENTER, SPREAD_X_POS, SPREAD_X_NEG, SPREAD_Y_POS, SPREAD_Y_NEG, ROTATE }

private data class DragHandle(val kind: DragKind, val pos: Offset)

private data class DragTarget(val lightId: String, val kind: DragKind)
