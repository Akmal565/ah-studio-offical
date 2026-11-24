package com.example.ui.components.retouch

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.engine.retouch.RetouchEngineHost
import com.example.engine.retouch.core.RetouchPanelFormat
import com.example.ui.StudioViewModel
import com.example.ui.components.ar.ArFaceRenderer
import com.example.ui.theme.SkyBlueLight
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/**
 * Retouch preview overlay (design reference: uploaded Retouch Panel HTML):
 *
 *  - compact face selection chips (Face 1 / Face 2 / ...) shown over the video when several
 *    faces are detected - tapping retargets every per-face tool (shared with the panel);
 *  - the "Original" badge while Hold-to-compare bypasses the retouch stack;
 *  - the "Live preview" pill with the cyan status dot.
 *
 * NO face boundary is drawn - device report (2026-11-06): the dashed rectangle around the
 * head read as "a mask pasted on the face" (the same report that flagged the light disc).
 * CapCut shows nothing on the face while retouching: the pixels change, the UI stays out.
 * Face boxes still come from the REAL retouch detection stack for the multi-face chips.
 */
private val OverlayChipActiveText = Color(0xFF06121C)
private val OverlayChipIdleBg = Color(0xB80B0F17) // rgba(11,15,23,0.72)
private val OverlayChipIdleBorder = Color(0x2EFFFFFF) // white 18%
private val OverlayChipIdleText = Color(0xFFE2E8F0)
private val OverlayBadgeLight = Color(0xFFF1F5F9)
private val OverlayBadgeDarkText = Color(0xFF0B0F17)
private val OverlayPillText = Color(0xFFCBD5E1)

/** Honest "Live preview" pill states (colors match the panel's token family). */
private enum class RetouchPill(val dotColor: Color, val label: String) {
  IDLE(Color(0xFF64748B), "Live preview"),          // gray: nothing applied yet
  LIVE(SkyBlueLight, "Live preview"),                // cyan: frame IS the processed output
  LIVE_NO_CHANGE(SkyBlueLight, "Live preview"),      // cyan: live; effect legitimately subtle on this frame
  NO_FACE(Color(0xFFFBBF24), "No face detected"),    // amber: active but detection found nothing
}

private fun com.example.engine.retouch.RetouchRenderFeedback.PillState.toPill(): RetouchPill = when (this) {
  com.example.engine.retouch.RetouchRenderFeedback.PillState.LIVE -> RetouchPill.LIVE
  com.example.engine.retouch.RetouchRenderFeedback.PillState.LIVE_NO_CHANGE -> RetouchPill.LIVE_NO_CHANGE
  com.example.engine.retouch.RetouchRenderFeedback.PillState.NO_FACE -> RetouchPill.NO_FACE
  com.example.engine.retouch.RetouchRenderFeedback.PillState.IDLE -> RetouchPill.IDLE
}

@Composable
fun RetouchPreviewOverlay(
  viewModel: StudioViewModel,
  clipId: String,
  positionMs: Long,
  selectedFaceKey: String,
  comparing: Boolean,
  onSelectFace: (String) -> Unit,
  modifier: Modifier = Modifier,
) {
  // Real detections, polled like the AR overlay (analysis is async; a few retries until the
  // tracker holds a result for this position).
  // CRASH-CLASS FIX: this is the LAST unguarded call executed at panel open. facesProvider()
  // -> retouchPreviewFaces -> ensureRetouchSources -> ClipMeshTracker construction (thread pool
  // + caches). A Java exception thrown inside a LaunchedEffect coroutine is an uncaught
  // coroutine exception and kills the process the moment the panel opens (e.g. thread-pool
  // creation under low-memory conditions - test scenario 8). Face chips / boundary are
  // preview-only decoration: a detection failure must degrade to "no faces shown", never crash.
  var faces by remember { mutableStateOf<List<StudioViewModel.RetouchFaceBox>>(emptyList()) }
  val facesProvider by rememberUpdatedState { viewModel.retouchPreviewFaces(clipId) }
  // CRASH FIX (real-device, no-log class): the very first poll used to fire while the panel
  // was still opening, loading the ML detection natives in the same instant the open
  // animation ran. One 400ms grace on the FIRST composition only lets the open settle;
  // every later playhead tick polls immediately (20 Hz live boundary as before).
  val firstPollSettled = remember { mutableStateOf(false) }
  LaunchedEffect(clipId, positionMs / 50L) {
    if (!firstPollSettled.value) {
      firstPollSettled.value = true
      kotlinx.coroutines.delay(400)
    }
    var attempts = 0
    while (attempts < 8) {
      val found = runCatching { facesProvider() }
        .onFailure { t ->
          android.util.Log.w("RetouchPreviewOverlay", "face detection poll failed: ${t.javaClass.simpleName}: ${t.message}")
        }
        .getOrDefault(emptyList())
      faces = found
      if (found.isNotEmpty()) break
      attempts++
      delay(150)
    }
  }

  BoxWithConstraints(modifier = modifier.testTag("retouch_preview_overlay")) {
    val w = constraints.maxWidth.toFloat().coerceAtLeast(1f)
    val h = constraints.maxHeight.toFloat().coerceAtLeast(1f)
    val clip = viewModel.getSelectedRetouchClip()
    val videoAspect = clip?.let {
      val nat = ((if (it.isVideo) it.naturalRotation else 0) % 360 + 360) % 360
      val rawW = if (it.width > 0) it.width.toFloat() else w
      val rawH = if (it.height > 0) it.height.toFloat() else h
      if (nat == 90 || nat == 270) rawH / rawW else rawW / rawH
    } ?: (w / h)
    val videoRect = remember(w, h, videoAspect) { ArFaceRenderer.fitVideoRect(w, h, videoAspect) }

    // Face chips - only when several faces exist (spec: compact selection chips when multiple).
    if (!comparing && faces.size >= 2) {
      Row(
        Modifier
          .align(Alignment.TopStart)
          .padding(
            start = videoRect.left.dp + 12.dp,
            top = videoRect.top.dp + 10.dp,
          )
          .testTag("retouch_face_chips"),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        // "All Faces" chip (spec section 9): applies the selected preset to every detected
        // face via the engine's FACE_ALL binding - per-person chips keep their precedence.
        val allSelected = selectedFaceKey == com.example.engine.retouch.state.RetouchState.FACE_ALL
        Box(
          Modifier
            .height(28.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(if (allSelected) SkyBlueLight else OverlayChipIdleBg)
            .border(
              1.dp,
              if (allSelected) SkyBlueLight else OverlayChipIdleBorder,
              RoundedCornerShape(14.dp),
            )
            .clickable {
              onSelectFace(com.example.engine.retouch.state.RetouchState.FACE_ALL)
            }
            .padding(horizontal = 12.dp),
          contentAlignment = Alignment.Center,
        ) {
          Text(
            "All",
            color = if (allSelected) OverlayChipActiveText else OverlayChipIdleText,
            fontSize = 12.sp,
            fontWeight = if (allSelected) FontWeight.Bold else FontWeight.SemiBold,
            maxLines = 1,
          )
        }
        faces.forEach { f ->
          val selected = f.faceKey == selectedFaceKey
          Box(
            Modifier
              .height(28.dp)
              .clip(RoundedCornerShape(14.dp))
              .background(if (selected) SkyBlueLight else OverlayChipIdleBg)
              .border(
                1.dp,
                if (selected) SkyBlueLight else OverlayChipIdleBorder,
                RoundedCornerShape(14.dp),
              )
              .clickable { onSelectFace(f.faceKey) }
              .padding(horizontal = 12.dp),
            contentAlignment = Alignment.Center,
          ) {
            Text(
              RetouchPanelFormat.faceLabel(f.faceKey),
              color = if (selected) OverlayChipActiveText else OverlayChipIdleText,
              fontSize = 12.sp,
              fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          }
        }
      }
    }

    // Top-right status: Original badge while comparing + Live preview pill.
    Row(
      Modifier
        .align(Alignment.TopEnd)
        .padding(
          end = (w - (videoRect.left + videoRect.width)).coerceAtLeast(0f).dp + 12.dp,
          top = videoRect.top.dp + 10.dp,
        ),
      horizontalArrangement = Arrangement.spacedBy(6.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      if (comparing) {
        Box(
          Modifier
            .height(28.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(OverlayBadgeLight)
            .padding(horizontal = 10.dp),
          contentAlignment = Alignment.Center,
        ) {
          Text("Original", color = OverlayBadgeDarkText, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
      }
      Box(
        Modifier
          .height(28.dp)
          .clip(RoundedCornerShape(14.dp))
          .background(OverlayChipIdleBg)
          .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center,
      ) {
        // REAL render feedback, not a static label: the GL retouch stage reports every preview
        // pass (changed output texture? faces detected?) and the ViewModel combines it with the
        // committed retouch state. LIVE = the displayed frame IS the processed output; NO_FACE
        // = a preset is active but detection found no face (never pretend); IDLE = nothing
        // applied yet. Hold-to-compare shows the "Original" badge instead.
        val pillState by viewModel.retouchPillState.collectAsState()
        val blockedReason by viewModel.retouchBlockedReason.collectAsState()
        val pill = if (comparing) RetouchPill.IDLE else pillState.state.toPill()
        // REAL pixel evidence, straight from the stage's sampled input/output diff. Shown so a
        // user (and a bug report screenshot) can see the preset is moving face pixels - the old
        // pill only said "LIVE" and could not distinguish a working grade from a no-op.
        val diffText = if (pillState.meanDelta > 0f || pillState.peakDelta > 0) {
          " · Δ%.2f (peak %d)".format(pillState.meanDelta, pillState.peakDelta)
        } else ""
        val reasonText = if (pill != RetouchPill.LIVE && pill != RetouchPill.LIVE_NO_CHANGE) {
          blockedReason?.let { " · $it" } ?: ""
        } else ""
        val label = pill.label + diffText + reasonText
        Row(verticalAlignment = Alignment.CenterVertically) {
          Box(
            Modifier
              .size(6.dp)
              .clip(CircleShape)
              .background(pill.dotColor),
          )
          Text(
            label,
            color = OverlayPillText,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(start = 6.dp),
          )
        }
      }
    }

    // Before & After split-face preview divider: left half shows original natural skin, right
    // half shows the skin-enhanced & color-adjusted result. Auto-aligns to the primary face
    // midline and supports horizontal dragging + double-tap reset.
    val splitClips by viewModel.retouchSplitClips.collectAsState()
    val splitPositions by viewModel.retouchSplitPositions.collectAsState()
    val splitActive = clipId in splitClips && !comparing
    if (splitActive && videoRect.width > 8f && videoRect.height > 8f) {
      val selectedFace = faces.firstOrNull { it.faceKey == selectedFaceKey } ?: faces.firstOrNull()
      val faceCenterX = selectedFace?.let { ((it.left + it.right) * 0.5f).coerceIn(0.05f, 0.95f) }
      val splitFraction = (splitPositions[clipId]
        ?: RetouchEngineHost.resolvedSplitX(clipId)
        ?: faceCenterX
        ?: 0.5f).coerceIn(0.05f, 0.95f)
      val density = LocalDensity.current
      val lineX = videoRect.left + splitFraction * videoRect.width
      val lineTopPx = videoRect.top.roundToInt()
      val lineHeightDp = with(density) { videoRect.height.toDp() }
      val handleY = selectedFace?.let { ((it.top + it.bottom) * 0.5f * videoRect.height).roundToInt() }
        ?: (videoRect.height * 0.5f).roundToInt()
      val handleWidthPx = with(density) { 28.dp.toPx() }
      val lineWidthPx = with(density) { 2.dp.toPx() }

      // Vertical split line inside the fitted video rect.
      Box(
        Modifier
          .offset { IntOffset((lineX - lineWidthPx * 0.5f).roundToInt(), lineTopPx) }
          .width(2.dp)
          .height(lineHeightDp)
          .background(Color(0xD9FFFFFF))
          .testTag("retouch_split_line"),
      )

      // Draggable split handle centered vertically on the face.
      Box(
        Modifier
          .offset {
            IntOffset(
              (lineX - handleWidthPx * 0.5f).roundToInt(),
              (videoRect.top + handleY - handleWidthPx * 0.5f).roundToInt(),
            )
          }
          .size(28.dp)
          .clip(CircleShape)
          .background(OverlayChipIdleBg)
          .border(1.5.dp, SkyBlueLight, CircleShape)
          .pointerInput(clipId, videoRect) {
            detectTapGestures(onDoubleTap = { viewModel.setRetouchSplitPosition(clipId, null) })
          }
          .pointerInput(clipId, videoRect) {
            detectHorizontalDragGestures { change, dragAmount ->
              change.consume()
              val base = splitPositions[clipId]
                ?: RetouchEngineHost.resolvedSplitX(clipId)
                ?: faceCenterX
                ?: 0.5f
              val next = (base + dragAmount / videoRect.width.coerceAtLeast(1f)).coerceIn(0.05f, 0.95f)
              viewModel.setRetouchSplitPosition(clipId, next)
            }
          }
          .testTag("retouch_split_handle"),
        contentAlignment = Alignment.Center,
      ) {
        Text("‹›", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold)
      }

      // Left ("Before") and Right ("After") labels flanking the split line.
      val labelBottomY = (videoRect.top + videoRect.height - with(density) { 36.dp.toPx() }).roundToInt()
      val beforeOffsetX = (lineX - with(density) { 64.dp.toPx() }).coerceAtLeast(videoRect.left + 8f).roundToInt()
      val afterOffsetX = (lineX + with(density) { 10.dp.toPx() })
        .coerceAtMost(videoRect.left + videoRect.width - with(density) { 62.dp.toPx() })
        .roundToInt()
      Box(
        Modifier
          .offset { IntOffset(beforeOffsetX, labelBottomY) }
          .height(22.dp)
          .clip(RoundedCornerShape(11.dp))
          .background(OverlayChipIdleBg)
          .border(1.dp, OverlayChipIdleBorder, RoundedCornerShape(11.dp))
          .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
      ) {
        Text("Before", color = OverlayChipIdleText, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
      }
      Box(
        Modifier
          .offset { IntOffset(afterOffsetX, labelBottomY) }
          .height(22.dp)
          .clip(RoundedCornerShape(11.dp))
          .background(OverlayChipIdleBg)
          .border(1.dp, SkyBlueLight.copy(alpha = 0.7f), RoundedCornerShape(11.dp))
          .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
      ) {
        Text("After", color = SkyBlueLight, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
      }
    }
  }
}
