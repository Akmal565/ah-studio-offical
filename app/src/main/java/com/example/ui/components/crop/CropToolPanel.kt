package com.example.ui.components.crop

import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FitScreen
import androidx.compose.material.icons.filled.Flip
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import com.example.domain.model.CropCanvasMode
import com.example.domain.model.CropGeometry
import com.example.domain.model.CropPreset
import com.example.domain.model.CropSettings
import com.example.domain.model.TrackType
import com.example.domain.model.VideoClip
import com.example.engine.crop.CropDraftRegistry
import com.example.engine.crop.CropEditGeometry
import com.example.engine.crop.CropHandle
import com.example.engine.media.VideoThumbnailManager
import com.example.engine.timeline.TimelineTrackLocks
import com.example.ui.StudioViewModel
import com.example.ui.theme.AmberAccent
import com.example.ui.theme.CyanAccent
import com.example.ui.theme.GreenAccent
import com.example.ui.theme.StudioBorder
import com.example.ui.theme.StudioSurface
import com.example.ui.theme.StudioSurfaceVariant
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Per-clip crop-window editor. The source-time Trim panel remains a separate tool and is never
 * mounted from this route. Gestures/preset changes are preview-only until Apply creates one
 * CROP_EDIT history entry.
 */
@Composable
fun CropToolPanel(
  viewModel: StudioViewModel,
  modifier: Modifier = Modifier,
  onClose: () -> Unit = { viewModel.setActiveToolbarTab(null) }
) {
  val timeline by viewModel.timelineEngine.timeline.collectAsState()
  val selectedElement by viewModel.timelineEngine.selectedElement.collectAsState()
  val selectedClipIds by viewModel.timelineEngine.selectedClipIds.collectAsState()
  val playheadMs by viewModel.timelineEngine.currentPositionMs.collectAsState()
  val activeProjectId by viewModel.activeProjectId.collectAsState()
  val draftVersion by CropDraftRegistry.version.collectAsState()
  val configuration = LocalConfiguration.current
  val context = LocalContext.current

  val targetClip = remember(timeline, selectedElement, selectedClipIds, playheadMs) {
    viewModel.getSelectedCropClip()
  }
  var workingCrop by remember(activeProjectId, targetClip?.id, targetClip?.crop) {
    mutableStateOf(
      targetClip?.let { (CropDraftRegistry.draftFor(it.id) ?: it.crop ?: CropSettings()).normalized() }
        ?: CropSettings()
    )
  }
  LaunchedEffect(draftVersion, targetClip?.id) {
    targetClip?.let { clip -> CropDraftRegistry.draftFor(clip.id)?.let { workingCrop = it.normalized() } }
  }

  // Never leave preview-only state behind when the tool is dismissed or its target changes.
  DisposableEffect(activeProjectId, targetClip?.id) {
    onDispose { targetClip?.let { viewModel.cancelCropDraft(it.id) } }
  }

  if (targetClip == null) {
    Column(
      modifier = modifier
        .fillMaxWidth()
        .background(StudioSurface)
        .padding(18.dp)
        .testTag("crop_no_target"),
      verticalArrangement = Arrangement.spacedBy(10.dp),
      horizontalAlignment = Alignment.CenterHorizontally
    ) {
      Text("Select a video or photo clip to crop.", color = TextSecondary)
      OutlinedButton(onClick = onClose) { Text("Close") }
    }
    return
  }

  val clip = targetClip
  val (frameWidth, frameHeight) = cropFrameDimensions(clip)
  val deviceAspect = if (configuration.screenHeightDp > 0) {
    configuration.screenWidthDp.toFloat() / configuration.screenHeightDp.toFloat()
  } else CropPreset.FALLBACK_5_8_ASPECT
  val selectedPreset = CropPreset.byId(workingCrop.presetId) ?: CropPreset.CUSTOM
  val lockedAspect = selectedPreset.resolvedAspect(deviceAspect)
  val trackType = if (timeline.videoClips.any { it.id == clip.id }) TrackType.MAIN_VIDEO else TrackType.OVERLAY
  val locked = clip.isLocked || TimelineTrackLocks.isLocked(timeline, trackType, clip.trackIndex)
  val baselineCrop = clip.crop?.normalized() ?: CropSettings()
  val isDirty = workingCrop.normalized() != baselineCrop

  fun publish(next: CropSettings) {
    val normalized = next.normalized()
    workingCrop = normalized
    viewModel.updateCropDraft(clip.id, normalized)
  }

  var sourceBitmap by remember(clip.id, clip.uri) { mutableStateOf<Bitmap?>(null) }
  // VideoThumbnailManager center-crops to its requested dimensions. Match the request to the
  // source's natural-rotation aspect so Crop shows the whole frame, not a pre-cropped 3:2 tile.
  val rawWidth = clip.width.coerceAtLeast(1).toFloat()
  val rawHeight = clip.height.coerceAtLeast(1).toFloat()
  val naturalRotation = ((clip.naturalRotation % 360) + 360) % 360
  val naturalTransposed = naturalRotation == 90 || naturalRotation == 270
  val thumbnailAspect = if (naturalTransposed) rawHeight / rawWidth else rawWidth / rawHeight
  val thumbnailWidth = if (thumbnailAspect >= 1f) 720 else (720f * thumbnailAspect).roundToInt().coerceAtLeast(1)
  val thumbnailHeight = if (thumbnailAspect >= 1f) (720f / thumbnailAspect).roundToInt().coerceAtLeast(1) else 720
  DisposableEffect(
    clip.id, clip.uri, clip.sourceStartMs, clip.isVideo, clip.naturalRotation, thumbnailWidth, thumbnailHeight
  ) {
    sourceBitmap = null
    val job = VideoThumbnailManager.requestThumbnail(
      context = context,
      uri = clip.uri,
      sourceTimeMs = clip.sourceStartMs,
      targetWidth = thumbnailWidth,
      targetHeight = thumbnailHeight,
      isVideo = clip.isVideo,
      rotation = clip.naturalRotation
    ) { bitmap ->
      if (!bitmap.isRecycled) sourceBitmap = bitmap
    }
    onDispose { job.cancel() }
  }

  Column(
    modifier = modifier
      .fillMaxWidth()
      .background(StudioSurface)
      .verticalScroll(rememberScrollState())
      .padding(horizontal = 14.dp, vertical = 9.dp)
      .testTag("crop_tool_panel"),
    verticalArrangement = Arrangement.spacedBy(8.dp)
  ) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically
    ) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Default.FitScreen, contentDescription = null, tint = CyanAccent, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Column {
          Text("Crop & Frame", color = TextPrimary, fontWeight = FontWeight.Bold, fontSize = 15.sp)
          Text(
            text = clip.name.ifBlank { if (clip.isVideo) "Video clip" else "Photo clip" } +
              if (locked) " · Locked" else "",
            color = if (locked) AmberAccent else TextSecondary,
            fontSize = 11.sp,
            maxLines = 1
          )
        }
      }
      IconButton(onClick = {
        viewModel.cancelCropDraft(clip.id)
        onClose()
      }, modifier = Modifier.testTag("crop_close")) {
        Icon(Icons.Default.Close, contentDescription = "Cancel crop", tint = TextSecondary)
      }
    }

    CropWindowEditor(
      clipId = clip.id,
      crop = workingCrop,
      frameWidth = frameWidth,
      frameHeight = frameHeight,
      sourceRotationDegrees = clip.rotationDegrees.toFloat(),
      sourceFlipHorizontal = clip.flipHorizontal,
      sourceFlipVertical = clip.flipVertical,
      lockedAspect = lockedAspect,
      bitmap = sourceBitmap,
      enabled = !locked,
      onCropChanged = ::publish,
      modifier = Modifier.fillMaxWidth().height(118.dp)
    )

    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically
    ) {
      Text("Aspect", color = TextSecondary, fontWeight = FontWeight.SemiBold, fontSize = 11.sp)
      Text("Drag an edge or pinch to refine", color = TextSecondary, fontSize = 10.sp)
    }
    Row(
      modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
      horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
      CropPreset.PANEL_ORDER.forEach { preset ->
        FilterChip(
          selected = selectedPreset == preset,
          onClick = {
            if (!locked) {
              publish(CropGeometry.applyPreset(workingCrop, frameWidth, frameHeight, preset, deviceAspect))
            }
          },
          label = { Text(preset.label, fontSize = 11.sp) },
          enabled = !locked,
          modifier = Modifier.testTag("crop_preset_${preset.id}")
        )
      }
    }

    Row(verticalAlignment = Alignment.CenterVertically) {
      Text("Rotate", color = TextSecondary, fontSize = 11.sp, modifier = Modifier.width(48.dp))
      Slider(
        value = workingCrop.rotationDegrees,
        onValueChange = { value ->
          if (!locked) {
            val next = CropGeometry.refitForRotation(
              crop = workingCrop,
              frameWidth = frameWidth,
              frameHeight = frameHeight,
              newRotationDegrees = value,
              aspect = lockedAspect,
              presetId = selectedPreset.id
            )
            publish(next)
          }
        },
        valueRange = -CropSettings.MAX_ROTATION..CropSettings.MAX_ROTATION,
        enabled = !locked,
        colors = SliderDefaults.colors(
          thumbColor = CyanAccent,
          activeTrackColor = CyanAccent,
          inactiveTrackColor = StudioBorder
        ),
        modifier = Modifier.weight(1f).testTag("crop_rotation_slider")
      )
      Text("${workingCrop.rotationDegrees.toInt()}°", color = CyanAccent, fontSize = 11.sp, modifier = Modifier.width(34.dp))
    }

    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(8.dp),
      verticalAlignment = Alignment.CenterVertically
    ) {
      OutlinedButton(
        onClick = { publish(workingCrop.copy(flipHorizontal = !workingCrop.flipHorizontal)) },
        enabled = !locked,
        modifier = Modifier.weight(1f).testTag("crop_flip_horizontal"),
        border = BorderStroke(1.dp, if (workingCrop.flipHorizontal) CyanAccent else StudioBorder),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = if (workingCrop.flipHorizontal) CyanAccent else TextPrimary),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 5.dp)
      ) {
        Icon(Icons.Default.Flip, contentDescription = null, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(5.dp))
        Text("Flip H", fontSize = 11.sp)
      }
      OutlinedButton(
        onClick = { publish(workingCrop.copy(flipVertical = !workingCrop.flipVertical)) },
        enabled = !locked,
        modifier = Modifier.weight(1f).testTag("crop_flip_vertical"),
        border = BorderStroke(1.dp, if (workingCrop.flipVertical) CyanAccent else StudioBorder),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = if (workingCrop.flipVertical) CyanAccent else TextPrimary),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 5.dp)
      ) {
        Icon(Icons.Default.Flip, contentDescription = null, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(5.dp))
        Text("Flip V", fontSize = 11.sp)
      }
      FilterChip(
        selected = workingCrop.canvasMode == CropCanvasMode.FIT,
        onClick = { if (!locked) publish(workingCrop.copy(canvasMode = CropCanvasMode.FIT)) },
        enabled = !locked,
        label = { Text("Fit", fontSize = 11.sp) },
        modifier = Modifier.testTag("crop_canvas_fit")
      )
      FilterChip(
        selected = workingCrop.canvasMode == CropCanvasMode.FILL,
        onClick = { if (!locked) publish(workingCrop.copy(canvasMode = CropCanvasMode.FILL)) },
        enabled = !locked,
        label = { Text("Fill", fontSize = 11.sp) },
        modifier = Modifier.testTag("crop_canvas_fill")
      )
    }

    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      OutlinedButton(
        onClick = { if (!locked) publish(CropSettings()) },
        enabled = !locked,
        modifier = Modifier.weight(1f).testTag("crop_original_button"),
        border = BorderStroke(1.dp, StudioBorder),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = TextPrimary),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 7.dp)
      ) {
        Icon(Icons.Default.Restore, contentDescription = null, modifier = Modifier.size(15.dp))
        Spacer(Modifier.width(5.dp))
        Text("Original", fontSize = 11.sp)
      }
      Button(
        onClick = {
          if (!viewModel.applyCropDraft(clip.id, workingCrop)) {
            android.widget.Toast.makeText(context, "This track is locked", android.widget.Toast.LENGTH_SHORT).show()
          }
        },
        enabled = !locked && isDirty,
        modifier = Modifier.weight(1f).testTag("crop_apply_button"),
        colors = ButtonDefaults.buttonColors(containerColor = GreenAccent, contentColor = Color.Black),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 7.dp)
      ) {
        Text("Apply", fontWeight = FontWeight.Bold, fontSize = 12.sp)
      }
    }
  }
}

/** Compact source-frame thumbnail with the same normalized insets edited by [CropEditGeometry]. */
@Composable
private fun CropWindowEditor(
  clipId: String,
  crop: CropSettings,
  frameWidth: Float,
  frameHeight: Float,
  sourceRotationDegrees: Float,
  sourceFlipHorizontal: Boolean,
  sourceFlipVertical: Boolean,
  lockedAspect: Float?,
  bitmap: Bitmap?,
  enabled: Boolean,
  onCropChanged: (CropSettings) -> Unit,
  modifier: Modifier = Modifier
) {
  val safeAspect = (frameWidth / frameHeight.coerceAtLeast(1f)).coerceIn(0.05f, 20f)
  val latestCrop by rememberUpdatedState(crop)
  val latestAspect by rememberUpdatedState(lockedAspect)
  val latestCallback by rememberUpdatedState(onCropChanged)
  val sourceImage = remember(bitmap) { bitmap?.takeIf { !it.isRecycled }?.asImageBitmap() }

  Surface(
    shape = RoundedCornerShape(10.dp),
    color = StudioSurfaceVariant,
    border = BorderStroke(1.dp, StudioBorder),
    modifier = modifier.testTag("crop_window_editor")
  ) {
    Box(
      modifier = Modifier
        .fillMaxSize()
        .clip(RoundedCornerShape(10.dp))
        .then(
          if (enabled) Modifier.pointerInput(clipId, safeAspect) {
            awaitEachGesture {
              val down = awaitFirstDown(requireUnconsumed = false)
              val frameRect = cropFrameRect(size.width.toFloat(), size.height.toFloat(), safeAspect)
              var gestureCrop = latestCrop.normalized()
              var activeHandle = cropHandleAt(down.position, cropWindowRect(frameRect, gestureCrop), 22.dp.toPx())
              var lastSingle = down.position
              var previousCount = 1
              var previousId0 = -1L
              var previousId1 = -1L
              var previousCentroid = down.position
              var previousSpan = 0f
              down.consume()

              do {
                val event = awaitPointerEvent()
                val pressed = event.changes.filter { it.pressed }.sortedBy { it.id.value }
                when {
                  pressed.size >= 2 -> {
                    val first = pressed[0]
                    val second = pressed[1]
                    val centroid = Offset(
                      (first.position.x + second.position.x) * 0.5f,
                      (first.position.y + second.position.y) * 0.5f
                    )
                    val span = hypot(
                      second.position.x - first.position.x,
                      second.position.y - first.position.y
                    )
                    val idsChanged = first.id.value != previousId0 || second.id.value != previousId1
                    if (previousCount < 2 || idsChanged || previousSpan < 10f || span < 10f) {
                      previousCentroid = centroid
                      previousSpan = span
                      previousId0 = first.id.value
                      previousId1 = second.id.value
                    } else {
                      val currentWindow = cropWindowRect(frameRect, gestureCrop)
                      val deltaX = centroid.x - previousCentroid.x
                      val deltaY = centroid.y - previousCentroid.y
                      val next = CropEditGeometry.pinch(
                        crop = gestureCrop,
                        zoom = span / previousSpan,
                        panXWindowFraction = deltaX / currentWindow.width.coerceAtLeast(1f),
                        panYWindowFraction = deltaY / currentWindow.height.coerceAtLeast(1f),
                        focusXInWindow = ((centroid.x - currentWindow.left) / currentWindow.width.coerceAtLeast(1f)).coerceIn(0f, 1f),
                        focusYInWindow = ((centroid.y - currentWindow.top) / currentWindow.height.coerceAtLeast(1f)).coerceIn(0f, 1f),
                        frameWidth = frameRect.width,
                        frameHeight = frameRect.height,
                        lockedAspect = latestAspect
                      )
                      if (next != gestureCrop) {
                        gestureCrop = next
                        latestCallback(next)
                      }
                      previousCentroid = centroid
                      previousSpan = span
                    }
                    previousCount = 2
                    pressed.forEach { it.consume() }
                  }
                  pressed.size == 1 -> {
                    val pointer = pressed[0]
                    if (previousCount != 1) {
                      lastSingle = pointer.position
                    } else {
                      val dx = pointer.position.x - lastSingle.x
                      val dy = pointer.position.y - lastSingle.y
                      if (dx != 0f || dy != 0f) {
                        val next = CropEditGeometry.drag(
                          crop = gestureCrop,
                          handle = activeHandle,
                          deltaX = dx / frameRect.width.coerceAtLeast(1f),
                          deltaY = dy / frameRect.height.coerceAtLeast(1f),
                          frameWidth = frameRect.width,
                          frameHeight = frameRect.height,
                          lockedAspect = latestAspect
                        )
                        if (next != gestureCrop) {
                          gestureCrop = next
                          latestCallback(next)
                        }
                      }
                      lastSingle = pointer.position
                    }
                    previousCount = 1
                    previousId0 = -1L
                    previousId1 = -1L
                    previousSpan = 0f
                    pointer.consume()
                  }
                  else -> {
                    previousCount = 0
                    previousId0 = -1L
                    previousId1 = -1L
                    previousSpan = 0f
                  }
                }
              } while (event.changes.any { it.pressed })
            }
          } else Modifier
        )
    ) {
      Canvas(Modifier.fillMaxSize()) {
        val frame = cropFrameRect(size.width, size.height, safeAspect)
        if (sourceImage != null && bitmap != null && !bitmap.isRecycled) {
          val clipRotation = ((sourceRotationDegrees % 360f) + 360f) % 360f
          val transposed = clipRotation == 90f || clipRotation == 270f
          val sourceWidth = if (transposed) frame.height else frame.width
          val sourceHeight = if (transposed) frame.width else frame.height
          withTransform({
            // The crop window stays axis-aligned while the source picture rotates beneath it.
            clipRect(frame.left, frame.top, frame.right, frame.bottom)
            translate(frame.center.x, frame.center.y)
            rotate(crop.rotationDegrees, pivot = Offset.Zero)
            scale(
              if (crop.flipHorizontal) -1f else 1f,
              if (crop.flipVertical) -1f else 1f,
              pivot = Offset.Zero
            )
            rotate(sourceRotationDegrees, pivot = Offset.Zero)
            scale(
              if (sourceFlipHorizontal) -1f else 1f,
              if (sourceFlipVertical) -1f else 1f,
              pivot = Offset.Zero
            )
            translate(-sourceWidth * 0.5f, -sourceHeight * 0.5f)
          }) {
            drawImage(
              image = sourceImage,
              dstOffset = IntOffset.Zero,
              dstSize = IntSize(sourceWidth.roundToInt().coerceAtLeast(1), sourceHeight.roundToInt().coerceAtLeast(1))
            )
          }
        } else {
          drawRect(
            brush = Brush.linearGradient(
              colors = listOf(Color(0xFF203147), Color(0xFF111B2A), Color(0xFF263244)),
              start = Offset(frame.left, frame.top),
              end = Offset(frame.right, frame.bottom)
            ),
            topLeft = Offset(frame.left, frame.top),
            size = androidx.compose.ui.geometry.Size(frame.width, frame.height)
          )
          drawCircle(Color.White.copy(alpha = 0.08f), radius = frame.width * 0.18f, center = Offset(frame.center.x, frame.center.y))
          drawLine(Color.White.copy(alpha = 0.12f), Offset(frame.left, frame.center.y), Offset(frame.right, frame.center.y), strokeWidth = 1.dp.toPx())
        }
      }
      Canvas(Modifier.fillMaxSize()) {
        val frame = cropFrameRect(size.width, size.height, safeAspect)
        val window = cropWindowRect(frame, crop.normalized())
        val dim = Color.Black.copy(alpha = 0.56f)
        if (window.top > frame.top) drawRect(dim, Offset(frame.left, frame.top), androidx.compose.ui.geometry.Size(frame.width, window.top - frame.top))
        if (window.bottom < frame.bottom) drawRect(dim, Offset(frame.left, window.bottom), androidx.compose.ui.geometry.Size(frame.width, frame.bottom - window.bottom))
        if (window.left > frame.left) drawRect(dim, Offset(frame.left, window.top), androidx.compose.ui.geometry.Size(window.left - frame.left, window.height))
        if (window.right < frame.right) drawRect(dim, Offset(window.right, window.top), androidx.compose.ui.geometry.Size(frame.right - window.right, window.height))

        drawRect(Color.White.copy(alpha = 0.58f), Offset(frame.left, frame.top), androidx.compose.ui.geometry.Size(frame.width, frame.height), style = Stroke(1.dp.toPx()))
        val gridColor = Color.White.copy(alpha = 0.5f)
        for (i in 1..2) {
          val x = window.left + window.width * i / 3f
          val y = window.top + window.height * i / 3f
          drawLine(gridColor, Offset(x, window.top), Offset(x, window.bottom), strokeWidth = 0.8.dp.toPx())
          drawLine(gridColor, Offset(window.left, y), Offset(window.right, y), strokeWidth = 0.8.dp.toPx())
        }
        drawRect(CyanAccent, Offset(window.left, window.top), androidx.compose.ui.geometry.Size(window.width, window.height), style = Stroke(1.6.dp.toPx()))
        val handleRadius = 4.dp.toPx()
        val points = listOf(
          Offset(window.left, window.top), Offset(window.center.x, window.top), Offset(window.right, window.top),
          Offset(window.right, window.center.y), Offset(window.right, window.bottom), Offset(window.center.x, window.bottom),
          Offset(window.left, window.bottom), Offset(window.left, window.center.y)
        )
        points.forEach { point ->
          drawCircle(Color.White, handleRadius, point)
          drawCircle(CyanAccent, handleRadius, point, style = Stroke(1.dp.toPx()))
        }
      }
    }
  }
}

private fun cropFrameDimensions(clip: VideoClip): Pair<Float, Float> {
  val width = clip.width.coerceAtLeast(1).toFloat()
  val height = clip.height.coerceAtLeast(1).toFloat()
  val rotation = ((clip.naturalRotation + clip.rotationDegrees) % 360 + 360) % 360
  return if (rotation % 180 != 0) height to width else width to height
}

private fun cropFrameRect(width: Float, height: Float, aspect: Float): Rect {
  if (width <= 0f || height <= 0f) return Rect.Zero
  val frameWidth: Float
  val frameHeight: Float
  if (width / height > aspect) {
    frameHeight = height
    frameWidth = height * aspect
  } else {
    frameWidth = width
    frameHeight = width / aspect
  }
  val left = (width - frameWidth) * 0.5f
  val top = (height - frameHeight) * 0.5f
  return Rect(left, top, left + frameWidth, top + frameHeight)
}

private fun cropWindowRect(frame: Rect, crop: CropSettings): Rect {
  val normalized = crop.normalized()
  return Rect(
    frame.left + frame.width * normalized.left,
    frame.top + frame.height * normalized.top,
    frame.right - frame.width * normalized.right,
    frame.bottom - frame.height * normalized.bottom
  )
}

private fun cropHandleAt(position: Offset, window: Rect, radius: Float): CropHandle {
  val nearLeft = abs(position.x - window.left) <= radius
  val nearRight = abs(position.x - window.right) <= radius
  val nearTop = abs(position.y - window.top) <= radius
  val nearBottom = abs(position.y - window.bottom) <= radius
  return when {
    nearLeft && nearTop -> CropHandle.TOP_LEFT
    nearRight && nearTop -> CropHandle.TOP_RIGHT
    nearLeft && nearBottom -> CropHandle.BOTTOM_LEFT
    nearRight && nearBottom -> CropHandle.BOTTOM_RIGHT
    nearLeft -> CropHandle.LEFT
    nearRight -> CropHandle.RIGHT
    nearTop -> CropHandle.TOP
    nearBottom -> CropHandle.BOTTOM
    else -> CropHandle.MOVE
  }
}
