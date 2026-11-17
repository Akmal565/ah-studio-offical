package com.example.ui.components.animation

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Analytics
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.engine.KeyframeInterpolator
import com.example.ui.theme.CyanAccent
import com.example.ui.theme.GreenAccent
import com.example.ui.theme.RedAccent
import kotlin.math.hypot

/**
 * Direct-manipulation overlay on the LIVE video preview for the Advanced Animation panel:
 *
 *  1. KEYFRAME EDIT MODE - drag anywhere to move the selected object; the position is recorded
 *     into a keyframe at the current playhead (created on the fly when none exists). Additional
 *     keyframes are created without reopening the panel; every position is synchronized with
 *     the timeline because the playhead time is the keyframe time.
 *  2. MOTION PATH DRAW MODE - the finger draws a freehand path straight on the preview; the
 *     stroke grows live and shows a guide. Confirm converts it to engine keyframes
 *     (MotionPathDrawing), Redraw starts over, Cancel aborts.
 *  3. PATH GUIDE - whenever the selected clip already has a motion path, the REAL path (sampled
 *     with the exact renderer maths) is drawn as a guide with draggable node handles and the
 *     playhead marker at the position the object currently occupies.
 *
 * Engine space mapping: the path/keyframe X/Y live in the frame's normalized -1..1 box with
 * +Y pointing DOWN (the renderer's clip posY convention: screen position = center + posY * extent/2).
 * The preview view maps that box onto the letterbox-fitted video rect, so paths are
 * aspect-ratio independent and identical in preview and export.
 */
@Composable
fun AnimationPreviewOverlay(
    viewModel: com.example.ui.StudioViewModel,
    currentPosMs: Long,
    onConfirmStroke: () -> Unit,
    modifier: Modifier = Modifier
) {
    val drawMode = AnimationPanelBridge.motionPathDrawMode.value
    val editMode = AnimationPanelBridge.keyframeEditMode.value
    val hasPath = AnimationPanelBridge.hasMotionPath.value

    if (!drawMode && !editMode && !hasPath) return

    val engine = viewModel.timelineEngine

    // Fitted frame rect inside this view (letterbox), computed from the active clip's aspect.
    var viewW by remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
    var viewH by remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
    val aspect by produceFrameAspect(viewModel)

    // Live stroke + accumulated drag bookkeeping.
    var basePos by remember { androidx.compose.runtime.mutableStateOf(0f to 0f) }
    var accX by remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
    var accY by remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
    var draggingNodeId by remember { androidx.compose.runtime.mutableStateOf<String?>(null) }
    val density = androidx.compose.ui.platform.LocalDensity.current
    val nodeTouchPx = remember(density) { with(density) { 26.dp.toPx() } }

    // Resolve the animation target: real engine selection first, then the panel's resolved
    // fallback target (bridge). Both are the SAME clip since the panel promotes its target,
    // but the bridge fallback keeps the guide alive even before the promotion effect runs.
    val (targetId, keyframes) = engine.getSelectedClipKeyframes() ?: run {
        val tid = AnimationPanelBridge.targetClipId.value
        if (tid == null) null to emptyList() else tid to engine.getClipKeyframes(tid)
    }
    val pathSamples = remember(keyframes) { KeyframeInterpolator.sampleMotionPath(keyframes, 26) }
    val playheadPos = remember(keyframes, currentPosMs) {
        if (keyframes.isEmpty()) null
        else {
            val clip = activeAnimatableClip(viewModel) ?: return@remember null
            val rel = (currentPosMs - clip.startMs).coerceIn(0L, clip.durationMs)
            KeyframeInterpolator.evaluatePathPosition(keyframes, rel)
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .testTag("animation_preview_overlay")
            // While a preview edit mode is active, swallow TAPS so they can never reach the
            // InteractiveTransformOverlay underneath (a stray tap on a sticker/text would
            // change the selection MID-DRAW and silently redirect the path to another item).
            // Path controls (✓ ↻ ✕) are children of this Box and keep receiving their clicks.
            .pointerInput(drawMode, editMode) {
                if (drawMode || editMode) detectTapGestures { }
            }
    ) {
        // ---- Guide + stroke canvas (always renders the real path when present) ----
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(viewW, viewH, aspect, drawMode, editMode, pathSamples.size, keyframes.size) {
                    if (drawMode) {
                        detectDragGestures(
                            onDragStart = { offset ->
                                AnimationPanelBridge.strokePoints.clear()
                                val p = screenToEngine(offset, viewW, viewH, aspect)
                                AnimationPanelBridge.strokePoints.add(p)
                            },
                            onDrag = { change, _ ->
                                change.consume()
                                val p = screenToEngine(change.position, viewW, viewH, aspect)
                                val last = AnimationPanelBridge.strokePoints.lastOrNull()
                                // Keep the stroke dense enough to feel live, light enough to be cheap.
                                if (last == null || hypot(p.first - last.first, p.second - last.second) > 0.008f) {
                                    AnimationPanelBridge.strokePoints.add(p)
                                }
                            }
                        )
                    } else if (editMode) {
                        detectDragGestures(
                            onDragStart = { _ ->
                                accX = 0f
                                accY = 0f
                                basePos = engine.getSelectedClipPositionAtPlayhead() ?: (0f to 0f)
                                engine.beginKeyframePositionDrag()
                            },
                            onDrag = { change, dragAmount ->
                                change.consume()
                                if (viewW < 1f || viewH < 1f) return@detectDragGestures
                                // Screen px -> engine NDC (-1..1, +Y down), 1:1 with the renderer:
                                // dragging down increases posY, exactly like the render mapping.
                                accX += (dragAmount.x * 2f) / maxOf(1f, frameWidthPx(viewW, viewH, aspect))
                                accY += (dragAmount.y * 2f) / maxOf(1f, frameHeightPx(viewW, viewH, aspect))
                                engine.dragKeyframePositionAtPlayhead(
                                    (basePos.first + accX).coerceIn(-1.5f, 1.5f),
                                    (basePos.second + accY).coerceIn(-1.5f, 1.5f)
                                )
                            }
                        )
                    } else {
                        // Path guide node dragging (path editing without redraw). Idle drags are
                        // NOT consumed, so scrubbing/panning the preview keeps working.
                        detectDragGestures(
                            onDragStart = { offset ->
                                draggingNodeId = hitTestNode(offset, keyframes, viewW, viewH, aspect, nodeTouchPx)
                                if (draggingNodeId != null) engine.beginKeyframePositionDrag()
                            },
                            onDrag = { change, _ ->
                                val nodeId = draggingNodeId ?: return@detectDragGestures
                                change.consume()
                                val kf = keyframes.find { it.id == nodeId } ?: return@detectDragGestures
                                val p = screenToEngine(change.position, viewW, viewH, aspect)
                                val updated = keyframes.map {
                                    if (it.id == nodeId) it.copy(posX = p.first, posY = p.second) else it
                                }
                                targetId?.let { id -> engine.updateClipKeyframes(id, updated) }
                            },
                            onDragEnd = {
                                draggingNodeId = null
                            }
                        )
                    }
                }
        ) {
            viewW = size.width
            viewH = size.height

            // Frame rect for letterbox mapping.
            val rect = frameRect(size.width, size.height, aspect)

            // 1. Existing motion path guide (the REAL path the renderer traces).
            if (pathSamples.size >= 2) {
                val path = Path()
                pathSamples.forEachIndexed { i, (ex, ey) ->
                    val s = engineToScreen(ex, ey, rect)
                    if (i == 0) path.moveTo(s.x, s.y) else path.lineTo(s.x, s.y)
                }
                drawPath(
                    path,
                    color = CyanAccent.copy(alpha = 0.85f),
                    style = Stroke(width = 3.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round)
                )
                // Node handles.
                keyframes.forEach { kf ->
                    val s = engineToScreen(kf.posX, kf.posY, rect)
                    drawCircle(
                        color = if (kf.id == draggingNodeId) GreenAccent else Color.White,
                        radius = if (kf.id == draggingNodeId) 9.dp.toPx() else 6.dp.toPx(),
                        center = s
                    )
                    drawCircle(
                        color = CyanAccent,
                        radius = (if (kf.id == draggingNodeId) 9.dp.toPx() else 6.dp.toPx()) + 1.5.dp.toPx(),
                        center = s,
                        style = Stroke(width = 1.5.dp.toPx())
                    )
                }
                // Playhead marker exactly where the object is now.
                playheadPos?.let { (px, py) ->
                    val s = engineToScreen(px, py, rect)
                    drawCircle(Color(0xFFFFC107), radius = 7.dp.toPx(), center = s)
                    drawCircle(Color.Black.copy(alpha = 0.5f), radius = 10.dp.toPx(), center = s, style = Stroke(width = 1.dp.toPx()))
                }
            }

            // 2. Live freehand stroke while drawing.
            val stroke = AnimationPanelBridge.strokePoints
            if (stroke.size >= 2) {
                val p = Path()
                stroke.forEachIndexed { i, (ex, ey) ->
                    val s = engineToScreen(ex, ey, rect)
                    if (i == 0) p.moveTo(s.x, s.y) else p.lineTo(s.x, s.y)
                }
                drawPath(
                    p,
                    color = Color(0xFF10B981),
                    style = Stroke(
                        width = 4.dp.toPx(),
                        cap = androidx.compose.ui.graphics.StrokeCap.Round,
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(18.dp.toPx(), 10.dp.toPx()))
                    )
                )
                val first = engineToScreen(stroke.first().first, stroke.first().second, rect)
                val last = engineToScreen(stroke.last().first, stroke.last().second, rect)
                drawCircle(Color(0xFF10B981), radius = 8.dp.toPx(), center = first)
                drawCircle(Color(0xFF10B981), radius = 8.dp.toPx(), center = last)
            }

            // 3. Keyframe edit crosshair.
            if (editMode) {
                val cx = size.width / 2f
                val cy = size.height / 2f
                drawLine(CyanAccent.copy(alpha = 0.35f), Offset(cx, 0f), Offset(cx, size.height), strokeWidth = 1.dp.toPx())
                drawLine(CyanAccent.copy(alpha = 0.35f), Offset(0f, cy), Offset(size.width, cy), strokeWidth = 1.dp.toPx())
            }
        }

        // ---- Mode banner + path Confirm/Redraw/Cancel controls ----
        if (drawMode) {
            PathDrawControls(
                hasStroke = AnimationPanelBridge.strokePoints.size >= 2,
                onConfirm = onConfirmStroke,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 12.dp)
            )
        } else if (editMode) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = Color.Black.copy(alpha = 0.72f),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 12.dp)
                    .testTag("keyframe_edit_banner")
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Default.Analytics, contentDescription = null, tint = CyanAccent, modifier = Modifier.size(14.dp))
                    Text(
                        "Drag to set keyframe position \u2022 recorded at playhead",
                        color = Color.White,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(start = 6.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun PathDrawControls(hasStroke: Boolean, onConfirm: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = Color.Black.copy(alpha = 0.72f),
        modifier = modifier.testTag("path_draw_controls")
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "Draw path with finger",
                color = Color.White,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(start = 6.dp, end = 8.dp)
            )
            IconButton(
                onClick = { AnimationPanelBridge.redrawPath() },
                modifier = Modifier.size(30.dp),
                colors = IconButtonDefaults.iconButtonColors(containerColor = Color.White.copy(alpha = 0.12f))
            ) {
                Icon(Icons.Default.Refresh, contentDescription = "Redraw", tint = Color(0xFFFFC107), modifier = Modifier.size(15.dp))
            }
            IconButton(
                onClick = { AnimationPanelBridge.cancelPathDraw() },
                modifier = Modifier.size(30.dp),
                colors = IconButtonDefaults.iconButtonColors(containerColor = Color.White.copy(alpha = 0.12f))
            ) {
                Icon(Icons.Default.Close, contentDescription = "Cancel", tint = RedAccent, modifier = Modifier.size(15.dp))
            }
            IconButton(
                onClick = onConfirm,
                enabled = hasStroke,
                modifier = Modifier.size(30.dp),
                colors = IconButtonDefaults.iconButtonColors(containerColor = GreenAccent.copy(alpha = 0.9f))
            ) {
                Icon(Icons.Default.Check, contentDescription = "Confirm", tint = Color.Black, modifier = Modifier.size(15.dp))
            }
        }
    }
}

// ---- Engine<->screen coordinate helpers ---------------------------------------------------------

private data class FrameRect(val left: Float, val top: Float, val width: Float, val height: Float)

private fun frameRect(viewW: Float, viewH: Float, aspect: Float): FrameRect {
    if (viewW <= 0f || viewH <= 0f) return FrameRect(0f, 0f, 0f, 0f)
    val viewAspect = viewW / viewH
    return if (viewAspect > aspect) {
        val h = viewH
        val w = h * aspect
        FrameRect((viewW - w) / 2f, 0f, w, h)
    } else {
        val w = viewW
        val h = w / aspect
        FrameRect(0f, (viewH - h) / 2f, w, h)
    }
}

private fun frameWidthPx(viewW: Float, viewH: Float, aspect: Float): Float = frameRect(viewW, viewH, aspect).width
private fun frameHeightPx(viewW: Float, viewH: Float, aspect: Float): Float = frameRect(viewW, viewH, aspect).height

private fun engineToScreen(x: Float, y: Float, rect: FrameRect): Offset {
    val sx = rect.left + (x + 1f) * 0.5f * rect.width
    val sy = rect.top + (y + 1f) * 0.5f * rect.height
    return Offset(sx, sy)
}

private fun screenToEngine(s: Offset, viewW: Float, viewH: Float, aspect: Float): Pair<Float, Float> {
    val rect = frameRect(viewW, viewH, aspect)
    if (rect.width <= 0f || rect.height <= 0f) return 0f to 0f
    val x = ((s.x - rect.left) / rect.width) * 2f - 1f
    // Engine space has +Y pointing DOWN (the same convention every renderer applies to clip
    // posY: screen position = center + posY * extent/2). Mapping the stroke with the opposite
    // sign would play the object along the vertical mirror of the drawn path.
    val y = ((s.y - rect.top) / rect.height) * 2f - 1f
    return x.coerceIn(-1f, 1f) to y.coerceIn(-1f, 1f)
}

private fun hitTestNode(
    s: Offset,
    keyframes: List<com.example.domain.model.ClipKeyframe>,
    viewW: Float,
    viewH: Float,
    aspect: Float,
    thresholdPx: Float
): String? {
    val rect = frameRect(viewW, viewH, aspect)
    var bestId: String? = null
    var bestDist = thresholdPx
    keyframes.forEach { kf ->
        val p = engineToScreen(kf.posX, kf.posY, rect)
        val d = hypot(p.x - s.x, p.y - s.y)
        if (d < bestDist) {
            bestDist = d
            bestId = kf.id
        }
    }
    return bestId
}

/** Aspect of the active clip (frame the path coordinates live in); falls back to 16:9. */
@Composable
private fun produceFrameAspect(viewModel: com.example.ui.StudioViewModel): androidx.compose.runtime.State<Float> {
    val timeline by viewModel.timelineEngine.timeline.collectAsStateSafe()
    val posMs by viewModel.timelineEngine.currentPositionMs.collectAsStateSafe()
    return androidx.compose.runtime.remember(timeline, posMs) {
        androidx.compose.runtime.mutableStateOf(
            run {
                val clip = timeline.videoClips.find {
                    posMs >= it.timelineStartMs && posMs < it.timelineStartMs + it.durationMs
                } ?: timeline.videoClips.firstOrNull()
                val w = clip?.width?.takeIf { it > 0 } ?: 1920
                val h = clip?.height?.takeIf { it > 0 } ?: 1080
                // naturalRotation 90/270 swaps the frame aspect
                val swap = clip?.naturalRotation == 90 || clip?.naturalRotation == 270
                if (swap) h.toFloat() / w.toFloat() else w.toFloat() / h.toFloat()
            }
        )
    }
}

/** Convenience collectAsState for engine StateFlows without extra imports at call sites. */
@Composable
private fun <T> kotlinx.coroutines.flow.StateFlow<T>.collectAsStateSafe(): androidx.compose.runtime.State<T> =
    collectAsState()

/** Minimal accessor to the currently animatable clip's timing (start/duration). */
private data class AnimClipTiming(val startMs: Long, val durationMs: Long)

private fun activeAnimatableClip(viewModel: com.example.ui.StudioViewModel): AnimClipTiming? {
    val engine = viewModel.timelineEngine
    val t = engine.timeline.value
    val pos = engine.currentPositionMs.value
    fun timingOf(clipId: String?): AnimClipTiming? {
        if (clipId == null) return null
        t.videoClips.find { it.id == clipId }?.let { return AnimClipTiming(it.timelineStartMs, it.durationMs) }
        t.overlayClips.find { it.id == clipId }?.let { return AnimClipTiming(it.timelineStartMs, it.durationMs) }
        t.textClips.find { it.id == clipId }?.let { return AnimClipTiming(it.timelineStartMs, it.durationMs) }
        t.stickerClips.find { it.id == clipId }?.let { return AnimClipTiming(it.timelineStartMs, it.durationMs) }
        return null
    }
    return when (val sel = engine.selectedElement.value) {
        is com.example.engine.SelectedTrackElement.Video -> timingOf(sel.clipId)
        is com.example.engine.SelectedTrackElement.Overlay -> timingOf(sel.clipId)
        is com.example.engine.SelectedTrackElement.Text -> timingOf(sel.clipId)
        is com.example.engine.SelectedTrackElement.Sticker -> timingOf(sel.clipId)
        else -> timingOf(AnimationPanelBridge.targetClipId.value)
    }
}
