package com.example.ui.components.animation

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.domain.model.*
import com.example.engine.KeyframeInterpolator
import com.example.engine.SelectedTrackElement
import com.example.ui.StudioViewModel
import com.example.ui.theme.*
import com.example.ui.theme.StudioSliderRow
import kotlin.math.abs

/**
 * EXACTLY THREE primary categories of the Advanced Animation panel:
 *   1. Keyframes      - add/navigate/delete keyframes, direct preview drag editing,
 *                       per-keyframe properties + easing (interpolation).
 *   2. Motion Path    - draw the path directly on the live preview; exactly THREE settings
 *                       (Duration, Speed, Smoothness).
 *   3. 3D Animations  - real 3D transformation presets (X/Y/Z rotation, perspective, depth)
 *                       in six sub-categories, applied to the selected object only.
 */
enum class AdvancedAnimationTab(
    val label: String,
    val icon: ImageVector
) {
    KEYFRAMES("Keyframes", Icons.Default.Diamond),
    MOTION_PATH("Motion Path", Icons.Default.Route),
    ANIMATIONS_3D("3D Animations", Icons.Default.ViewInAr)
}

// Styling Constants
internal val AdvCardBg = Color(0xFF0B1728)
internal val AdvCardBgSelected = Color(0xFF102844)
internal val AdvControlSectionBg = Color(0xFF081322)
internal val AdvPanelBorder = Color(0xFF14243B)
internal val AccentCyan = Color(0xFF00C2FF)
internal val AccentEmerald = Color(0xFF00D1B2)

/**
 * Dedicated Advanced Animation Suite Content without redundant headers or info bars.
 * Renders the compact category navigation (Motion Path | 3D Animations) followed by ONLY the
 * active category's controls. Keyframes is no longer listed here: it is opened from the main
 * bottom toolbar via [lockedTab] = KEYFRAMES, which renders the same Keyframes body with no
 * category row.
 */
@Composable
fun AdvancedAnimationSuiteContent(
    viewModel: StudioViewModel,
    activeLayer: AnimatableLayer?,
    currentPosMs: Long,
    modifier: Modifier = Modifier,
    lockedTab: AdvancedAnimationTab? = null
) {
    var activeTab by remember { mutableStateOf(lockedTab ?: AdvancedAnimationTab.MOTION_PATH) }
    var notificationMessage by remember { mutableStateOf<String?>(null) }
    var showPresetDialog by remember { mutableStateOf(false) }

    // Leaving a category must leave every preview edit mode with it.
    DisposableEffect(activeTab) {
        onDispose { }
    }
    LaunchedEffect(activeTab) {
        if (activeTab != AdvancedAnimationTab.MOTION_PATH) {
            AnimationPanelBridge.motionPathDrawMode.value = false
            AnimationPanelBridge.pathStrokePending.value = false
            AnimationPanelBridge.strokePoints.clear()
        }
        if (activeTab != AdvancedAnimationTab.KEYFRAMES) {
            AnimationPanelBridge.keyframeEditMode.value = false
        }
    }

    LaunchedEffect(notificationMessage) {
        if (notificationMessage != null) {
            kotlinx.coroutines.delay(2000)
            notificationMessage = null
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(Color(0xFF040A12))
    ) {
        // Notification Banner
        androidx.compose.animation.AnimatedVisibility(visible = notificationMessage != null) {
            notificationMessage?.let { msg ->
                Surface(
                    color = AccentCyan.copy(alpha = 0.15f),
                    border = BorderStroke(1.dp, AccentCyan.copy(alpha = 0.4f)),
                    shape = RoundedCornerShape(6.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 2.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(Icons.Default.CheckCircle, contentDescription = null, tint = AccentCyan, modifier = Modifier.size(13.dp))
                        Text(text = msg, fontSize = 11.sp, color = SkyBlueLight, fontWeight = FontWeight.Medium)
                    }
                }
            }
        }

        // 1. CATEGORY NAVIGATION - compact, clearly visible (Keyframes has its own toolbar entry)
        if (lockedTab == null) Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 4.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0xFF0B172A))
                .padding(2.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            AdvancedAnimationTab.values().filter { it != AdvancedAnimationTab.KEYFRAMES }.forEach { tab ->
                val isSelected = activeTab == tab
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(6.dp))
                        .background(if (isSelected) AccentCyan else Color.Transparent)
                        .clickable { activeTab = tab }
                        .padding(vertical = 5.dp)
                        .testTag("adv_tab_${tab.name.lowercase()}"),
                    contentAlignment = Alignment.Center
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = tab.icon,
                            contentDescription = null,
                            tint = if (isSelected) Color.Black else TextSecondary,
                            modifier = Modifier.size(12.dp)
                        )
                        Text(
                            text = tab.label,
                            fontSize = 11.sp,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                            color = if (isSelected) Color.Black else TextPrimary,
                            maxLines = 1
                        )
                    }
                }
            }
        }

        // Target Check & Category Content
        if (activeLayer != null) {
            val targetId = activeLayer.id
            val targetDuration = activeLayer.durationMs
            val targetStart = activeLayer.startMs

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) {
                when (activeTab) {
                    AdvancedAnimationTab.KEYFRAMES -> {
                        AdvKeyframesTabContent(
                            targetId = targetId,
                            targetDurationMs = targetDuration,
                            targetStartMs = targetStart,
                            currentPosMs = currentPosMs,
                            viewModel = viewModel,
                            onNotify = { notificationMessage = it },
                            onOpenPresets = { showPresetDialog = true }
                        )
                    }
                    AdvancedAnimationTab.MOTION_PATH -> {
                        AdvMotionPathTabContent(
                            targetId = targetId,
                            targetDurationMs = targetDuration,
                            targetStartMs = targetStart,
                            currentPosMs = currentPosMs,
                            viewModel = viewModel,
                            onNotify = { notificationMessage = it }
                        )
                    }
                    AdvancedAnimationTab.ANIMATIONS_3D -> {
                        Adv3DAnimationsTabContent(
                            targetId = targetId,
                            targetDurationMs = targetDuration,
                            viewModel = viewModel,
                            onNotify = { notificationMessage = it }
                        )
                    }
                }
            }
        } else {
            // EMPTY / NO SELECTION STATE
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.TouchApp,
                        contentDescription = null,
                        tint = TextTertiary,
                        modifier = Modifier.size(40.dp)
                    )
                    Text(
                        text = "Select an item to animate",
                        color = TextSecondary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = "Tap any video, overlay, text or sticker clip on the timeline to use Advanced Animation tools",
                        color = TextTertiary,
                        fontSize = 11.sp,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }

        // Presets Dialog
    if (showPresetDialog && activeLayer != null) {
        AdvPresetManagementDialog(
            viewModel = viewModel,
            targetId = activeLayer.id,
            onDismiss = { showPresetDialog = false },
            onNotify = { notificationMessage = it }
        )
    }
}

@Composable
fun AdvancedAnimationPanel(
    viewModel: StudioViewModel,
    modifier: Modifier = Modifier
) {
    AnimationsToolPanel(
        viewModel = viewModel,
        initialIsAdvanced = true,
        onClose = { viewModel.setActiveToolbarTab(null) },
        modifier = modifier
    )
}

// -------------------------------------------------------------------------------------------------
// CATEGORY 1 - KEYFRAMES
// -------------------------------------------------------------------------------------------------
@Composable
private fun AdvKeyframesTabContent(
    targetId: String,
    targetDurationMs: Long,
    targetStartMs: Long,
    currentPosMs: Long,
    viewModel: StudioViewModel,
    onNotify: (String) -> Unit,
    onOpenPresets: () -> Unit
) {
    val relTimeMs = (currentPosMs - targetStartMs).coerceIn(0L, targetDurationMs)
    // Read from the RESOLVED TARGET: the engine selection is promoted to the panel target when
    // the panel opens, so the two agree; reading by id keeps the strip correct even in the gap.
    val keyframes = viewModel.timelineEngine.getClipKeyframes(targetId)
    val activeKf = keyframes.find { abs(it.timeMs - relTimeMs) <= 120L } ?: ClipKeyframe(timeMs = relTimeMs)
    val hasKfAtPlayhead = keyframes.any { abs(it.timeMs - relTimeMs) <= 120L }
    val editPreviewMode = AnimationPanelBridge.keyframeEditMode.value
    // Migrated from the removed standalone Keyframes panel: optional uniform-scale link.
    // Defaults to Independent so the panel's existing per-axis slider behaviour is unchanged.
    var linkScaleXY by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        // Minimal keyframe management controls: Add | Delete | Prev | Next | Info
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Button(
                onClick = {
                    viewModel.timelineEngine.addKeyframeToSelectedClip()
                    onNotify("Keyframe added at ${String.format("%.2fs", relTimeMs / 1000f)}")
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (hasKfAtPlayhead) AccentCyan else AccentCyan.copy(alpha = 0.2f),
                    contentColor = if (hasKfAtPlayhead) Color.Black else AccentCyan
                ),
                shape = RoundedCornerShape(6.dp),
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                modifier = Modifier.weight(1.1f).height(30.dp)
            ) {
                Icon(Icons.Default.Diamond, contentDescription = null, modifier = Modifier.size(12.dp))
                Spacer(modifier = Modifier.width(3.dp))
                Text(text = if (hasKfAtPlayhead) "Update ◇" else "+ Add ◇", fontSize = 10.sp, fontWeight = FontWeight.Bold)
            }

            if (hasKfAtPlayhead) {
                Button(
                    onClick = {
                        viewModel.timelineEngine.deleteKeyframeFromSelectedClip()
                        onNotify("Keyframe deleted")
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = RedAccent.copy(alpha = 0.2f), contentColor = RedAccent),
                    shape = RoundedCornerShape(6.dp),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                    modifier = Modifier.weight(0.9f).height(30.dp)
                ) {
                    Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(12.dp))
                    Spacer(modifier = Modifier.width(2.dp))
                    Text(text = "Delete", fontSize = 10.sp)
                }
            }

            OutlinedButton(
                onClick = { viewModel.timelineEngine.jumpToPreviousKeyframe() },
                enabled = keyframes.any { it.timeMs < relTimeMs - 50L },
                shape = RoundedCornerShape(6.dp),
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                border = BorderStroke(0.5.dp, AccentCyan.copy(alpha = 0.4f)),
                modifier = Modifier.weight(0.7f).height(30.dp)
            ) {
                Icon(Icons.Default.SkipPrevious, contentDescription = "Prev", tint = AccentCyan, modifier = Modifier.size(14.dp))
            }

            OutlinedButton(
                onClick = { viewModel.timelineEngine.jumpToNextKeyframe() },
                enabled = keyframes.any { it.timeMs > relTimeMs + 50L },
                shape = RoundedCornerShape(6.dp),
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                border = BorderStroke(0.5.dp, AccentCyan.copy(alpha = 0.4f)),
                modifier = Modifier.weight(0.7f).height(30.dp)
            ) {
                Icon(Icons.Default.SkipNext, contentDescription = "Next", tint = AccentCyan, modifier = Modifier.size(14.dp))
            }
        }

        // Keyframe information line + copy/paste + presets bookmark
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = if (keyframes.isEmpty()) "No keyframes yet"
                else "◇ ${keyframes.size} @ ${String.format("%.2fs", relTimeMs / 1000f)} • ${activeKf.interpolation.name.lowercase().replace('_', '-')}",
                fontSize = 10.sp,
                color = TextSecondary,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            IconButton(
                onClick = {
                    viewModel.timelineEngine.copySelectedKeyframes()
                    onNotify("Keyframe copied")
                },
                modifier = Modifier.size(28.dp).clip(RoundedCornerShape(6.dp)).background(AdvCardBg)
            ) {
                Icon(Icons.Default.ContentCopy, contentDescription = "Copy", tint = TextSecondary, modifier = Modifier.size(13.dp))
            }
            IconButton(
                onClick = {
                    viewModel.timelineEngine.pasteKeyframes(relTimeMs)
                    onNotify("Keyframe pasted")
                },
                modifier = Modifier.size(28.dp).clip(RoundedCornerShape(6.dp)).background(AdvCardBg)
            ) {
                Icon(Icons.Default.ContentPaste, contentDescription = "Paste", tint = AccentCyan, modifier = Modifier.size(13.dp))
            }
            IconButton(
                onClick = onOpenPresets,
                modifier = Modifier.size(28.dp).clip(RoundedCornerShape(6.dp)).background(AdvCardBg)
            ) {
                Icon(Icons.Default.BookmarkBorder, contentDescription = "Presets", tint = AccentCyan, modifier = Modifier.size(13.dp))
            }
        }

        // Keyframe Timeline Strip (actual markers on the object's own window)
        Surface(
            color = AdvControlSectionBg,
            shape = RoundedCornerShape(6.dp),
            border = BorderStroke(0.5.dp, AdvPanelBorder),
            modifier = Modifier.fillMaxWidth().height(30.dp)
        ) {
            Canvas(modifier = Modifier.fillMaxSize().padding(horizontal = 8.dp, vertical = 4.dp)) {
                val dur = targetDurationMs.coerceAtLeast(100L).toFloat()
                val w = size.width
                val h = size.height
                val playheadX = (relTimeMs / dur) * w

                drawLine(color = Color(0xFF1E334E), start = Offset(0f, h / 2f), end = Offset(w, h / 2f), strokeWidth = 2f)

                keyframes.forEach { kf ->
                    val kfX = (kf.timeMs / dur) * w
                    val isKfActive = abs(kf.timeMs - relTimeMs) <= 120L
                    drawCircle(color = if (isKfActive) AccentCyan else AccentEmerald, radius = if (isKfActive) 5f else 3.5f, center = Offset(kfX, h / 2f))
                }

                drawLine(color = Color.White, start = Offset(playheadX, 0f), end = Offset(playheadX, h), strokeWidth = 2f)
            }
        }

        // Keyframe chips with multi-selection (migrated from the removed standalone Keyframes
        // panel): each chip toggles that keyframe's selection, so Copy / Paste / Duplicate can
        // act on several keyframes at once; All / Clear round out the workflow.
        val selectedKfIds by viewModel.timelineEngine.selectedKeyframeIds.collectAsState()
        if (keyframes.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                keyframes.forEachIndexed { index, kf ->
                    val isSelected = kf.id in selectedKfIds
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = if (isSelected) AccentCyan else AdvControlSectionBg,
                        border = BorderStroke(0.5.dp, if (isSelected) AccentCyan else AdvPanelBorder),
                        modifier = Modifier.clickable {
                            viewModel.timelineEngine.toggleKeyframeSelection(kf.id)
                        }
                    ) {
                        Text(
                            text = "#${index + 1} ${String.format("%.2fs", kf.timeMs / 1000f)}",
                            fontSize = 9.sp,
                            color = if (isSelected) Color.Black else TextSecondary,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp)
                        )
                    }
                }
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = AdvControlSectionBg,
                    border = BorderStroke(0.5.dp, AdvPanelBorder),
                    modifier = Modifier.clickable { viewModel.timelineEngine.selectAllKeyframesInSelectedClip() }
                ) {
                    Text(
                        text = "All",
                        fontSize = 9.sp,
                        color = AccentCyan,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp)
                    )
                }
                if (selectedKfIds.isNotEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = AdvControlSectionBg,
                        border = BorderStroke(0.5.dp, AdvPanelBorder),
                        modifier = Modifier.clickable { viewModel.timelineEngine.clearKeyframeSelection() }
                    ) {
                        Text(
                            text = "Clear",
                            fontSize = 9.sp,
                            color = TextSecondary,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp)
                        )
                    }
                }
            }
        }

        // DIRECT PREVIEW KEYFRAME EDITING: drag the object on the video preview; every drag
        // records/updates a keyframe at the playhead without reopening the panel.
        Surface(
            shape = RoundedCornerShape(6.dp),
            color = if (editPreviewMode) Color(0xFF00D1B2).copy(alpha = 0.2f) else AdvCardBg,
            border = BorderStroke(1.dp, if (editPreviewMode) AccentEmerald else AdvPanelBorder),
            modifier = Modifier
                .fillMaxWidth()
                .clickable {
                    AnimationPanelBridge.keyframeEditMode.value = !AnimationPanelBridge.keyframeEditMode.value
                }
                .testTag("keyframe_edit_on_preview_toggle")
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = if (editPreviewMode) Icons.Default.CheckCircle else Icons.Default.TouchApp,
                    contentDescription = null,
                    tint = if (editPreviewMode) AccentEmerald else TextSecondary,
                    modifier = Modifier.size(14.dp)
                )
                Text(
                    text = if (editPreviewMode) "Editing on preview - drag the object (tap to stop)"
                    else "Edit on Preview - drag the object to set keyframes",
                    fontSize = 10.sp,
                    fontWeight = if (editPreviewMode) FontWeight.Bold else FontWeight.Medium,
                    color = if (editPreviewMode) AccentEmerald else TextPrimary
                )
            }
        }

        // Keyframe Properties (compact 2-column grid, no large expanded sections)
        Surface(
            color = AdvCardBg,
            shape = RoundedCornerShape(8.dp),
            border = BorderStroke(0.5.dp, AdvPanelBorder),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Properties @ ${String.format("%.2fs", relTimeMs / 1000f)}", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        // Preserve the flip transforms inside the Keyframes category.
                        IconButton(
                            onClick = { viewModel.timelineEngine.flipSelectedClip(horizontal = true) },
                            modifier = Modifier.size(22.dp)
                        ) {
                            Icon(Icons.Default.Flip, contentDescription = "Flip H", tint = TextSecondary, modifier = Modifier.size(12.dp))
                        }
                        IconButton(
                            onClick = { viewModel.timelineEngine.clearAllKeyframesInSelectedClip() },
                            modifier = Modifier.size(22.dp)
                        ) {
                            Icon(Icons.Default.ClearAll, contentDescription = "Clear", tint = RedAccent, modifier = Modifier.size(12.dp))
                        }
                    }
                }

                AdvKfSlider("Position X", activeKf.posX, -1.5f, 1.5f, "%.2f") {
                    viewModel.timelineEngine.addKeyframeToSelectedClip(activeKf.copy(timeMs = relTimeMs, posX = it))
                }
                AdvKfSlider("Position Y", activeKf.posY, -1.5f, 1.5f, "%.2f") {
                    viewModel.timelineEngine.addKeyframeToSelectedClip(activeKf.copy(timeMs = relTimeMs, posY = it))
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(modifier = Modifier.weight(1f)) {
                        AdvKfSlider("Scale X", activeKf.scaleX, 0.1f, 3f, "%.2fx") {
                            viewModel.timelineEngine.addKeyframeToSelectedClip(
                                if (linkScaleXY) activeKf.copy(timeMs = relTimeMs, scaleX = it, scaleY = it)
                                else activeKf.copy(timeMs = relTimeMs, scaleX = it)
                            )
                        }
                    }
                    Box(modifier = Modifier.weight(1f)) {
                        AdvKfSlider("Scale Y", activeKf.scaleY, 0.1f, 3f, "%.2fx") {
                            viewModel.timelineEngine.addKeyframeToSelectedClip(
                                if (linkScaleXY) activeKf.copy(timeMs = relTimeMs, scaleY = it, scaleX = it)
                                else activeKf.copy(timeMs = relTimeMs, scaleY = it)
                            )
                        }
                    }
                }

                // Scale link + one-tap scale presets (migrated from the removed standalone
                // Keyframes panel): Linked keeps X and Y uniform while either scale slider is
                // dragged; Independent preserves the per-axis behaviour this panel always had.
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    AdvQuickChip(label = "Linked", isSelected = linkScaleXY) { linkScaleXY = true }
                    AdvQuickChip(label = "Independent", isSelected = !linkScaleXY) { linkScaleXY = false }
                    Spacer(modifier = Modifier.width(4.dp))
                    listOf(0.5f, 1f, 1.25f, 1.5f, 2f).forEach { presetScale ->
                        AdvQuickChip(label = "${presetScale}x", isSelected = abs(activeKf.scaleX - presetScale) < 0.05f) {
                            applyKeyframeEdit(viewModel, activeKf, relTimeMs) {
                                it.copy(scaleX = presetScale, scaleY = presetScale)
                            }
                        }
                    }
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(modifier = Modifier.weight(1f)) {
                        AdvKfSlider("Rotation", activeKf.rotation, -180f, 180f, "%.0f°") {
                            viewModel.timelineEngine.addKeyframeToSelectedClip(activeKf.copy(timeMs = relTimeMs, rotation = it))
                        }
                    }
                    Box(modifier = Modifier.weight(1f)) {
                        AdvKfSlider("Opacity", activeKf.opacity, 0f, 1f, "%.0f%%", displayScale = 100f) {
                            viewModel.timelineEngine.addKeyframeToSelectedClip(activeKf.copy(timeMs = relTimeMs, opacity = it))
                        }
                    }
                }

                // One-tap rotation / opacity presets (migrated from the removed standalone
                // Keyframes panel).
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    listOf(-90f, 0f, 90f, 180f, 360f).forEach { angle ->
                        AdvQuickChip(label = "${angle.toInt()}°", isSelected = abs(activeKf.rotation - angle) < 1f) {
                            applyKeyframeEdit(viewModel, activeKf, relTimeMs) { it.copy(rotation = angle) }
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    listOf(0f, 0.25f, 0.5f, 0.75f, 1f).forEach { op ->
                        AdvQuickChip(label = "${(op * 100).toInt()}%", isSelected = abs(activeKf.opacity - op) < 0.05f) {
                            applyKeyframeEdit(viewModel, activeKf, relTimeMs) { it.copy(opacity = op) }
                        }
                    }
                }

                // Easing (per-keyframe interpolation) - compact chips
                Text("Easing", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    listOf(
                        KeyframeInterpolation.LINEAR to "Linear",
                        KeyframeInterpolation.EASE_IN to "Ease In",
                        KeyframeInterpolation.EASE_OUT to "Ease Out",
                        KeyframeInterpolation.EASE_IN_OUT to "In-Out",
                        KeyframeInterpolation.CUBIC_BEZIER to "Cubic",
                        KeyframeInterpolation.HOLD to "Hold"
                    ).forEach { (interp, label) ->
                        val selected = activeKf.interpolation == interp
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = if (selected) AccentCyan else AdvControlSectionBg,
                            border = BorderStroke(0.5.dp, if (selected) AccentCyan else AdvPanelBorder),
                            modifier = Modifier.clickable {
                                viewModel.timelineEngine.addKeyframeToSelectedClip(
                                    activeKf.copy(timeMs = relTimeMs, interpolation = interp)
                                )
                            }
                        ) {
                            Text(
                                label,
                                fontSize = 9.sp,
                                color = if (selected) Color.Black else TextSecondary,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                }

                // Custom cubic-bezier curve handles (migrated from the removed standalone
                // Keyframes panel): the engine evaluates customCurvePoints through
                // computeFactor → solveCubicBezier, so these handles shape the REAL easing
                // between this keyframe and the next one.
                if (activeKf.interpolation == KeyframeInterpolation.CUBIC_BEZIER ||
                    activeKf.interpolation == KeyframeInterpolation.CUSTOM_CURVE
                ) {
                    val pts = activeKf.customCurvePoints
                    var p1x by remember(activeKf.id, pts) { mutableFloatStateOf(pts.getOrNull(0) ?: 0.42f) }
                    var p1y by remember(activeKf.id, pts) { mutableFloatStateOf(pts.getOrNull(1) ?: 0.0f) }
                    var p2x by remember(activeKf.id, pts) { mutableFloatStateOf(pts.getOrNull(2) ?: 0.58f) }
                    var p2y by remember(activeKf.id, pts) { mutableFloatStateOf(pts.getOrNull(3) ?: 1.0f) }

                    Canvas(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(56.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(AdvControlSectionBg)
                            .border(0.5.dp, AdvPanelBorder, RoundedCornerShape(6.dp))
                    ) {
                        val w = size.width
                        val h = size.height
                        drawLine(AdvPanelBorder, Offset(0f, h), Offset(w, h), strokeWidth = 1f)
                        drawLine(AdvPanelBorder, Offset(0f, 0f), Offset(w, 0f), strokeWidth = 1f)
                        val path = Path()
                        path.moveTo(0f, h)
                        val steps = 40
                        for (i in 1..steps) {
                            val t = i.toFloat() / steps
                            val factor = KeyframeInterpolator.solveCubicBezier(p1x, p1y, p2x, p2y, t)
                            path.lineTo(t * w, h - factor.coerceIn(0f, 1f) * h)
                        }
                        drawPath(path, color = AccentCyan, style = Stroke(width = 2.dp.toPx()))
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        listOf(
                            listOf(0.42f, 0.0f, 0.58f, 1.0f) to "S-Curve",
                            listOf(0.6f, -0.28f, 0.735f, 0.045f) to "Anticipate",
                            listOf(0.175f, 0.885f, 0.32f, 1.275f) to "Overshoot"
                        ).forEach { (curvePts, label) ->
                            AdvQuickChip(label = label, isSelected = pts == curvePts) {
                                p1x = curvePts[0]; p1y = curvePts[1]; p2x = curvePts[2]; p2y = curvePts[3]
                                applyKeyframeEdit(viewModel, activeKf, relTimeMs) {
                                    it.copy(customCurvePoints = curvePts)
                                }
                            }
                        }
                    }

                    AdvKfSlider("Handle 1 Curve Y", p1y, -0.5f, 1.5f, "%.2f") { newVal ->
                        p1y = newVal
                        applyKeyframeEdit(viewModel, activeKf, relTimeMs) {
                            it.copy(customCurvePoints = listOf(p1x, p1y, p2x, p2y))
                        }
                    }
                    AdvKfSlider("Handle 2 Curve Y", p2y, -0.5f, 1.5f, "%.2f") { newVal ->
                        p2y = newVal
                        applyKeyframeEdit(viewModel, activeKf, relTimeMs) {
                            it.copy(customCurvePoints = listOf(p1x, p1y, p2x, p2y))
                        }
                    }
                }
            }
        }

        // POSITION PAD (migrated from the removed standalone Keyframes panel): drag the thumb
        // to set the keyframe's X/Y on a two-axis pad, or snap to the centre / screen edges.
        // Writes go through the same playhead keyframe as every other control here.
        Surface(
            color = AdvCardBg,
            shape = RoundedCornerShape(8.dp),
            border = BorderStroke(0.5.dp, AdvPanelBorder),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Position Pad", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(width = 110.dp, height = 75.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(AdvControlSectionBg)
                            .border(0.5.dp, AdvPanelBorder, RoundedCornerShape(8.dp))
                            .pointerInput(activeKf.id) {
                                // Local accumulation keeps the drag smooth even while each event
                                // rewrites the keyframe (the gesture survives recompositions).
                                var accX = activeKf.posX
                                var accY = activeKf.posY
                                detectDragGestures { change, dragAmount ->
                                    change.consume()
                                    accX = (accX + dragAmount.x / (size.width / 2f)).coerceIn(-1f, 1f)
                                    accY = (accY + dragAmount.y / (size.height / 2f)).coerceIn(-1f, 1f)
                                    applyKeyframeEdit(viewModel, activeKf, relTimeMs) {
                                        it.copy(posX = accX, posY = accY)
                                    }
                                }
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            val w = size.width
                            val h = size.height
                            val cx = w / 2f
                            val cy = h / 2f
                            drawLine(AdvPanelBorder, Offset(cx, 0f), Offset(cx, h), strokeWidth = 1f)
                            drawLine(AdvPanelBorder, Offset(0f, cy), Offset(w, cy), strokeWidth = 1f)
                            val thumbX = cx + (activeKf.posX * (cx - 8f))
                            val thumbY = cy + (activeKf.posY * (cy - 8f))
                            drawCircle(color = AccentCyan.copy(alpha = 0.3f), radius = 10f, center = Offset(thumbX, thumbY))
                            drawCircle(color = AccentCyan, radius = 5f, center = Offset(thumbX, thumbY))
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        AdvQuickChip(label = "Center (0,0)", isSelected = abs(activeKf.posX) < 0.01f && abs(activeKf.posY) < 0.01f) {
                            applyKeyframeEdit(viewModel, activeKf, relTimeMs) { it.copy(posX = 0f, posY = 0f) }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            AdvQuickChip(label = "Top", isSelected = false) {
                                applyKeyframeEdit(viewModel, activeKf, relTimeMs) { it.copy(posY = -0.4f) }
                            }
                            AdvQuickChip(label = "Bottom", isSelected = false) {
                                applyKeyframeEdit(viewModel, activeKf, relTimeMs) { it.copy(posY = 0.4f) }
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            AdvQuickChip(label = "Left", isSelected = false) {
                                applyKeyframeEdit(viewModel, activeKf, relTimeMs) { it.copy(posX = -0.4f) }
                            }
                            AdvQuickChip(label = "Right", isSelected = false) {
                                applyKeyframeEdit(viewModel, activeKf, relTimeMs) { it.copy(posX = 0.4f) }
                            }
                        }
                    }
                }
            }
        }

        // ONE-TAP MOTION PRESETS (migrated from the removed standalone Keyframes panel): each
        // recipe writes real start/end keyframes across the whole clip through the engine.
        Surface(
            color = AdvCardBg,
            shape = RoundedCornerShape(8.dp),
            border = BorderStroke(0.5.dp, AdvPanelBorder),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Motion Presets", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
                Text(
                    "Creates start and end keyframes across the clip duration",
                    fontSize = 9.sp,
                    color = TextSecondary
                )
                listOf(
                    listOf("Zoom In" to { viewModel.timelineEngine.applyMotionPresetToSelectedClip(scaleStart = 1.0f, scaleEnd = 1.4f) },
                           "Zoom Out" to { viewModel.timelineEngine.applyMotionPresetToSelectedClip(scaleStart = 1.4f, scaleEnd = 1.0f) }),
                    listOf("Pan L → R" to { viewModel.timelineEngine.applyMotionPresetToSelectedClip(posXStart = -0.35f, posXEnd = 0.35f) },
                           "Pan R → L" to { viewModel.timelineEngine.applyMotionPresetToSelectedClip(posXStart = 0.35f, posXEnd = -0.35f) }),
                    listOf("Cinematic Spin" to { viewModel.timelineEngine.applyMotionPresetToSelectedClip(rotationStart = 0f, rotationEnd = 360f) },
                           "Fade In / Out" to { viewModel.timelineEngine.applyMotionPresetToSelectedClip(opacityStart = 0f, opacityEnd = 1.0f) }),
                    listOf("Ken Burns Drift" to { viewModel.timelineEngine.applyMotionPresetToSelectedClip(scaleStart = 1.0f, scaleEnd = 1.25f, posXStart = -0.1f, posXEnd = 0.1f, posYStart = -0.05f, posYEnd = 0.05f) },
                           "Pulse Breathe" to { viewModel.timelineEngine.applyMotionPresetToSelectedClip(scaleStart = 0.95f, scaleEnd = 1.15f) })
                ).forEach { rowPresets ->
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        rowPresets.forEach { (title, action) ->
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = AdvControlSectionBg,
                                border = BorderStroke(0.5.dp, AdvPanelBorder),
                                modifier = Modifier
                                    .weight(1f)
                                    .clickable {
                                        action()
                                        onNotify("$title applied")
                                    }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    Icon(Icons.Default.AutoAwesome, contentDescription = null, tint = AccentCyan, modifier = Modifier.size(11.dp))
                                    Text(title, fontSize = 9.sp, color = TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            }
        }

        // PER-KEYFRAME COLOUR & EFFECTS (migrated from the removed standalone Keyframes panel):
        // the GPU renderer consumes blur/brightness/contrast/saturation (look uniforms) and
        // effectParam (shader uniform) at render time, so these animate the actual picture.
        Surface(
            color = AdvCardBg,
            shape = RoundedCornerShape(8.dp),
            border = BorderStroke(0.5.dp, AdvPanelBorder),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Colour & Effects", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
                AdvKfSlider("Blur", activeKf.blur, 0f, 1f, "%.0f%%", displayScale = 100f) { v ->
                    applyKeyframeEdit(viewModel, activeKf, relTimeMs) { it.copy(blur = v) }
                }
                AdvKfSlider("Brightness", activeKf.brightness, -1f, 1f, "%+.2f") { v ->
                    applyKeyframeEdit(viewModel, activeKf, relTimeMs) { it.copy(brightness = v) }
                }
                AdvKfSlider("Contrast", activeKf.contrast, 0f, 3f, "%.2fx") { v ->
                    applyKeyframeEdit(viewModel, activeKf, relTimeMs) { it.copy(contrast = v) }
                }
                AdvKfSlider("Saturation", activeKf.saturation, 0f, 3f, "%.2fx") { v ->
                    applyKeyframeEdit(viewModel, activeKf, relTimeMs) { it.copy(saturation = v) }
                }
                AdvKfSlider("Effect Intensity", activeKf.effectParam, 0f, 1f, "%.0f%%", displayScale = 100f) { v ->
                    applyKeyframeEdit(viewModel, activeKf, relTimeMs) { it.copy(effectParam = v) }
                }
            }
        }

        // PER-KEYFRAME AUDIO (migrated from the removed standalone Keyframes panel): the
        // interpolated clip volume feeds the audio pipeline, so this animates loudness.
        Surface(
            color = AdvCardBg,
            shape = RoundedCornerShape(8.dp),
            border = BorderStroke(0.5.dp, AdvPanelBorder),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Audio", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
                AdvKfSlider("Volume", activeKf.volume, 0f, 2f, "%.0f%%", displayScale = 100f) { v ->
                    applyKeyframeEdit(viewModel, activeKf, relTimeMs) { it.copy(volume = v) }
                }
            }
        }

        // Management row (duplicate / reverse / reset) - previously a global bar, now scoped here
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            OutlinedButton(
                onClick = {
                    viewModel.timelineEngine.duplicateSelectedKeyframes()
                    onNotify("Duplicated Keyframes")
                },
                shape = RoundedCornerShape(6.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                modifier = Modifier.height(26.dp),
                border = BorderStroke(0.5.dp, AdvPanelBorder)
            ) {
                Text("Duplicate", fontSize = 10.sp, color = TextPrimary)
            }
            OutlinedButton(
                onClick = {
                    val reversed = keyframes.map { kf -> kf.copy(timeMs = targetDurationMs - kf.timeMs) }.sortedBy { it.timeMs }
                    viewModel.timelineEngine.updateClipKeyframes(targetId, reversed)
                    onNotify("Reversed Keyframes")
                },
                shape = RoundedCornerShape(6.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                modifier = Modifier.height(26.dp),
                border = BorderStroke(0.5.dp, AdvPanelBorder)
            ) {
                Text("Reverse", fontSize = 10.sp, color = TextPrimary)
            }
            OutlinedButton(
                onClick = {
                    viewModel.timelineEngine.clearClipAnimation(targetId)
                    onNotify("Reset Animation")
                },
                shape = RoundedCornerShape(6.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                modifier = Modifier.height(26.dp),
                border = BorderStroke(0.5.dp, RedAccent.copy(alpha = 0.4f))
            ) {
                Text("Reset Anim", fontSize = 10.sp, color = RedAccent)
            }
        }
    }
}

@Composable
private fun AdvKfSlider(
    label: String,
    value: Float,
    rangeStart: Float,
    rangeEnd: Float,
    format: String,
    displayScale: Float = 1f,
    onValue: (Float) -> Unit
) {
    StudioSliderRow(
        label = label,
        value = value,
        range = rangeStart..rangeEnd,
        valueText = String.format(format, value * displayScale),
        onChange = onValue,
        sliderHeight = 14.dp,
        accent = AccentCyan,
        labelColor = TextSecondary,
        labelFontSize = 9.sp,
        valueColor = AccentCyan,
        valueFontSize = 9.sp,
    )
}

/** Compact one-tap chip used by the migrated keyframe quick controls. */
@Composable
private fun AdvQuickChip(
    label: String,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = if (isSelected) AccentCyan else AdvControlSectionBg,
        border = BorderStroke(0.5.dp, if (isSelected) AccentCyan else AdvPanelBorder),
        modifier = Modifier.clickable { onClick() }
    ) {
        Text(
            label,
            fontSize = 9.sp,
            color = if (isSelected) Color.Black else TextSecondary,
            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
        )
    }
}

/**
 * Write path for the controls migrated from the removed standalone Keyframes panel.
 * When a keyframe already sits at the playhead the edit updates that keyframe in place (no
 * history churn while dragging); otherwise an interpolated keyframe is created at the playhead
 * first — the engine fills every animated field from the current interpolation, so the object
 * never jumps — and the edit is applied to it.
 */
private fun applyKeyframeEdit(
    viewModel: StudioViewModel,
    activeKf: ClipKeyframe,
    relTimeMs: Long,
    transform: (ClipKeyframe) -> ClipKeyframe
) {
    val engine = viewModel.timelineEngine
    val atHead = engine.getKeyframeAtPlayhead()
    if (atHead != null) {
        engine.updateKeyframe(atHead.id, transform)
    } else {
        engine.addKeyframeToSelectedClip()
        val createdId = engine.selectedKeyframeIds.value.firstOrNull()
        if (createdId != null) {
            engine.updateKeyframe(createdId, transform)
        } else {
            engine.addKeyframeToSelectedClip(transform(activeKf.copy(timeMs = relTimeMs)))
        }
    }
}

// -------------------------------------------------------------------------------------------------
// CATEGORY 2 - MOTION PATH (draw on the LIVE preview; exactly THREE settings)
// -------------------------------------------------------------------------------------------------
@Composable
private fun AdvMotionPathTabContent(
    targetId: String,
    targetDurationMs: Long,
    targetStartMs: Long,
    currentPosMs: Long,
    viewModel: StudioViewModel,
    onNotify: (String) -> Unit
) {
    // Read the path from the RESOLVED TARGET (not the engine selection): the panel guarantees
    // targetId, while the engine selection may briefly lag (or be promoted asynchronously).
    val keyframes = viewModel.timelineEngine.getClipKeyframes(targetId)
    val drawPending = AnimationPanelBridge.motionPathDrawMode.value
    val hasPath = keyframes.size >= 2
    val lastStroke = AnimationPanelBridge.lastStroke.value

    // Keep the bridge's picture of the world in sync for the preview overlay.
    LaunchedEffect(targetId, hasPath, targetDurationMs) {
        AnimationPanelBridge.hasMotionPath.value = hasPath
        AnimationPanelBridge.activeClipDuration.value = targetDurationMs
    }

    fun applySpanSettings() {
        val span = AnimationPanelBridge.effectivePathSpanMs().coerceAtMost(targetDurationMs)
        viewModel.timelineEngine.rescalePathKeyframes(targetId, span)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        // Draw / Redraw / Cancel row
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Button(
                onClick = {
                    viewModel.timelineEngine.pause()
                    // Make the engine selection agree with the panel target BEFORE drawing so
                    // the confirm path, the guide and the panel all animate the same item.
                    if (viewModel.timelineEngine.selectedElement.value is SelectedTrackElement.None) {
                        viewModel.timelineEngine.selectElement(
                            viewModel.timelineEngine.findTrackElementForClip(targetId)
                        )
                    }
                    AnimationPanelBridge.startPathDraw()
                    onNotify("Draw the path on the preview with your finger")
                },
                colors = ButtonDefaults.buttonColors(containerColor = AccentEmerald, contentColor = Color.Black),
                shape = RoundedCornerShape(6.dp),
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                modifier = Modifier.weight(1.2f).height(30.dp)
            ) {
                Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(12.dp))
                Spacer(modifier = Modifier.width(3.dp))
                Text(if (drawPending) "Drawing…" else "Draw Path", fontSize = 10.sp, fontWeight = FontWeight.Bold)
            }

            if (drawPending) {
                OutlinedButton(
                    onClick = { AnimationPanelBridge.redrawPath() },
                    shape = RoundedCornerShape(6.dp),
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                    border = BorderStroke(0.5.dp, AccentCyan.copy(alpha = 0.4f)),
                    modifier = Modifier.weight(0.7f).height(30.dp)
                ) {
                    Icon(Icons.Default.Refresh, contentDescription = "Redraw", tint = AccentCyan, modifier = Modifier.size(13.dp))
                }
                OutlinedButton(
                    onClick = { AnimationPanelBridge.cancelPathDraw() },
                    shape = RoundedCornerShape(6.dp),
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                    border = BorderStroke(0.5.dp, RedAccent.copy(alpha = 0.4f)),
                    modifier = Modifier.weight(0.7f).height(30.dp)
                ) {
                    Icon(Icons.Default.Close, contentDescription = "Cancel", tint = RedAccent, modifier = Modifier.size(13.dp))
                }
            } else {
                OutlinedButton(
                    onClick = {
                        viewModel.timelineEngine.clearPathKeyframes(targetId)
                        AnimationPanelBridge.clearPath()
                        onNotify("Path cleared")
                    },
                    enabled = hasPath,
                    shape = RoundedCornerShape(6.dp),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                    border = BorderStroke(0.5.dp, RedAccent.copy(alpha = 0.4f)),
                    modifier = Modifier.weight(0.9f).height(30.dp)
                ) {
                    Icon(Icons.Default.ClearAll, contentDescription = null, tint = RedAccent, modifier = Modifier.size(12.dp))
                    Spacer(modifier = Modifier.width(2.dp))
                    Text("Clear Path", fontSize = 10.sp, color = RedAccent)
                }
            }
        }

        // Status line
        Text(
            text = when {
                drawPending && AnimationPanelBridge.strokePoints.size >= 2 ->
                    "Stroke captured - press ✓ on the preview to confirm"
                drawPending -> "Draw on the preview - Confirm ✓ / Redraw ↻ / Cancel ✕"
                hasPath -> "Path active • ${keyframes.size} nodes • plays over ${String.format("%.1fs", (keyframes.last().timeMs - keyframes.first().timeMs) / 1000f)}"
                else -> "No path yet - tap Draw Path, then draw on the video preview"
            },
            fontSize = 10.sp,
            color = if (drawPending) AccentEmerald else TextSecondary
        )

        // ONLY THREE SETTINGS: Duration / Speed / Smoothness
        Surface(
            color = AdvCardBg,
            shape = RoundedCornerShape(8.dp),
            border = BorderStroke(0.5.dp, AdvPanelBorder),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("Motion Path Settings", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = TextPrimary)

                // 1. Duration - total movement time
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Duration", fontSize = 9.sp, color = TextSecondary, modifier = Modifier.width(72.dp))
                    Text(
                        String.format("%.1fs", AnimationPanelBridge.pathDurationMs.value / 1000f),
                        fontSize = 9.sp, color = AccentCyan, modifier = Modifier.width(34.dp)
                    )
                    Slider(
                        value = (AnimationPanelBridge.pathDurationMs.value / 1000f).coerceIn(0.5f, 10f),
                        onValueChange = { AnimationPanelBridge.pathDurationMs.value = (it * 1000f).toLong() },
                        onValueChangeFinished = {
                            viewModel.timelineEngine.beginKeyframePositionDrag()
                            applySpanSettings()
                        },
                        valueRange = 0.5f..10f,
                        colors = SliderDefaults.colors(thumbColor = AccentCyan, activeTrackColor = AccentCyan),
                        modifier = Modifier.weight(1f).height(16.dp)
                    )
                }

                // 2. Speed - movement speed
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Speed", fontSize = 9.sp, color = TextSecondary, modifier = Modifier.width(72.dp))
                    Text(
                        String.format("%.2fx", AnimationPanelBridge.pathSpeed.value),
                        fontSize = 9.sp, color = AccentCyan, modifier = Modifier.width(34.dp)
                    )
                    Slider(
                        value = AnimationPanelBridge.pathSpeed.value.coerceIn(0.25f, 3f),
                        onValueChange = { AnimationPanelBridge.pathSpeed.value = it },
                        onValueChangeFinished = {
                            viewModel.timelineEngine.beginKeyframePositionDrag()
                            applySpanSettings()
                        },
                        valueRange = 0.25f..3f,
                        colors = SliderDefaults.colors(thumbColor = AccentCyan, activeTrackColor = AccentCyan),
                        modifier = Modifier.weight(1f).height(16.dp)
                    )
                }

                // 3. Smoothness - path interpolation smoothing
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Smoothness", fontSize = 9.sp, color = TextSecondary, modifier = Modifier.width(72.dp))
                    Text(
                        "${(AnimationPanelBridge.pathSmoothness.value * 100).toInt()}%",
                        fontSize = 9.sp, color = AccentCyan, modifier = Modifier.width(34.dp)
                    )
                    Slider(
                        value = AnimationPanelBridge.pathSmoothness.value.coerceIn(0f, 1f),
                        onValueChange = { AnimationPanelBridge.pathSmoothness.value = it },
                        onValueChangeFinished = {
                            // Re-apply the last confirmed stroke with the new smoothing so the
                            // setting changes the ACTUAL path, not just a number.
                            if (lastStroke.size >= 2 && targetDurationMs > 0) {
                                val maxNodes = com.example.engine.MotionPathDrawing.MAX_PATH_NODES
                                val nodes = (maxNodes * (1f - AnimationPanelBridge.pathSmoothness.value * 0.6f)).toInt().coerceIn(6, maxNodes)
                                val span = AnimationPanelBridge.effectivePathSpanMs().coerceAtMost(targetDurationMs)
                                val kfs = com.example.engine.MotionPathDrawing.strokeToKeyframes(lastStroke, span, nodes)
                                if (kfs.isNotEmpty()) {
                                    viewModel.timelineEngine.beginKeyframePositionDrag()
                                    viewModel.timelineEngine.updateClipKeyframes(targetId, kfs)
                                }
                            }
                        },
                        valueRange = 0f..1f,
                        colors = SliderDefaults.colors(thumbColor = AccentCyan, activeTrackColor = AccentCyan),
                        modifier = Modifier.weight(1f).height(16.dp)
                    )
                }
            }
        }

        Text(
            text = "The path is drawn on the live preview - the selected object follows it during playback. Only the object moves; the video never does.",
            fontSize = 9.sp,
            color = TextTertiary
        )
    }
}

// -------------------------------------------------------------------------------------------------
// CATEGORY 3 - 3D ANIMATIONS (real 3D transformations)
// -------------------------------------------------------------------------------------------------
@Composable
private fun Adv3DAnimationsTabContent(
    targetId: String,
    targetDurationMs: Long,
    viewModel: StudioViewModel,
    onNotify: (String) -> Unit
) {
    val current = viewModel.timelineEngine.getClip3DAnimation(targetId)
    var subCategory by remember { mutableStateOf(KeyframeInterpolator.Anim3DPresets.SUB_ROTATION) }
    var durationMs by remember(current.preset) { mutableLongStateOf(current.durationMs) }
    var direction by remember(current.preset) { mutableIntStateOf(current.direction) }

    val presets = remember(subCategory) { KeyframeInterpolator.Anim3DPresets.inCategory(subCategory) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 12.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        // Sub-category chips (6 groups) - compact horizontal navigation
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            listOf(
                KeyframeInterpolator.Anim3DPresets.SUB_ROTATION to "Rotation",
                KeyframeInterpolator.Anim3DPresets.SUB_ENTRANCE to "Entrance",
                KeyframeInterpolator.Anim3DPresets.SUB_EXIT to "Exit",
                KeyframeInterpolator.Anim3DPresets.SUB_MOTION to "Motion",
                KeyframeInterpolator.Anim3DPresets.SUB_PERSPECTIVE to "Perspective",
                KeyframeInterpolator.Anim3DPresets.SUB_CINEMATIC to "Cinematic"
            ).forEach { (sub, label) ->
                val selected = subCategory == sub
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = if (selected) AccentCyan else AdvCardBg,
                    border = BorderStroke(0.5.dp, if (selected) AccentCyan else AdvPanelBorder),
                    modifier = Modifier.clickable { subCategory = sub }
                ) {
                    Text(
                        label,
                        fontSize = 10.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                        color = if (selected) Color.Black else TextPrimary,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                    )
                }
            }
        }

        // Preset duration + direction (applies to IN/OUT kinds; harmless for loops)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Duration", fontSize = 9.sp, color = TextSecondary)
            Text(String.format("%.1fs", durationMs / 1000f), fontSize = 9.sp, color = AccentCyan, modifier = Modifier.width(30.dp))
            Slider(
                value = (durationMs / 1000f).coerceIn(0.2f, 5f),
                onValueChange = { durationMs = (it * 1000f).toLong() },
                onValueChangeFinished = {
                    if (current.hasAnimation) {
                        viewModel.timelineEngine.setClip3DAnimation(
                            targetId, current.copy(durationMs = durationMs, direction = direction)
                        )
                    }
                },
                valueRange = 0.2f..5f,
                colors = SliderDefaults.colors(thumbColor = AccentCyan, activeTrackColor = AccentCyan),
                modifier = Modifier.weight(1f).height(16.dp)
            )
            // Direction toggle: forward / mirrored
            Surface(
                shape = RoundedCornerShape(6.dp),
                color = if (direction < 0) AdvCardBgSelected else AdvCardBg,
                border = BorderStroke(0.5.dp, if (direction < 0) AccentCyan else AdvPanelBorder),
                modifier = Modifier.clickable {
                    val newDir = if (direction < 0) 1 else -1
                    direction = newDir
                    if (current.hasAnimation) {
                        viewModel.timelineEngine.setClip3DAnimation(
                            targetId, current.copy(direction = newDir, durationMs = durationMs)
                        )
                    }
                }
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Icon(
                        if (direction < 0) Icons.Default.SwapHoriz else Icons.Default.ArrowForward,
                        contentDescription = "Direction",
                        tint = if (direction < 0) AccentCyan else TextSecondary,
                        modifier = Modifier.size(11.dp)
                    )
                    Text(
                        if (direction < 0) "Mirrored" else "Forward",
                        fontSize = 9.sp,
                        color = if (direction < 0) AccentCyan else TextSecondary
                    )
                }
            }
        }

        // 4-column vertically scrollable animated 3D preset gallery
        LazyVerticalGrid(
            columns = GridCells.Fixed(4),
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp),
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .testTag("grid_3d_presets")
        ) {
            // None / Default first
            item {
                Animation3DNoneCard(isSelected = !current.hasAnimation) {
                    viewModel.timelineEngine.setClip3DAnimation(targetId, Clip3DAnimation())
                    onNotify("3D animation removed")
                }
            }
            items(presets) { preset ->
                val isSelected = current.preset == preset.key
                Animation3DPresetCard(
                    label = preset.label,
                    presetKey = preset.key,
                    isSelected = isSelected,
                    onClick = {
                        viewModel.timelineEngine.setClip3DAnimation(
                            targetId,
                            Clip3DAnimation(preset = preset.key, durationMs = durationMs, direction = direction)
                        )
                        onNotify("${preset.label} applied (real 3D)")
                    }
                )
            }
        }
    }
}

@Composable
private fun Animation3DNoneCard(isSelected: Boolean, onClick: () -> Unit) {
    PresetCard(
        isSelected = isSelected,
        onClick = onClick,
        modifier = Modifier.height(74.dp),
        radius = 8.dp,
        background = AdvCardBg,
        selectedBackground = AdvCardBgSelected,
        borderColor = Color.White.copy(alpha = 0.08f),
        selectedBorderColor = AccentCyan,
        borderWidth = 1.dp,
        selectedBorderWidth = 1.5.dp,
        tag = "card_3d_none",
        contentModifier = Modifier.fillMaxSize().padding(4.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(Icons.Default.Block, contentDescription = null, tint = TextTertiary, modifier = Modifier.size(18.dp))
        Spacer(modifier = Modifier.height(3.dp))
        Text("None", fontSize = 10.sp, color = if (isSelected) AccentCyan else TextPrimary, fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium, maxLines = 1)
    }
}

@Composable
private fun Animation3DPresetCard(
    label: String,
    presetKey: String,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    PresetCard(
        isSelected = isSelected,
        onClick = onClick,
        modifier = Modifier.height(74.dp),
        radius = 8.dp,
        background = AdvCardBg,
        selectedBackground = AdvCardBgSelected,
        borderColor = Color.White.copy(alpha = 0.08f),
        selectedBorderColor = AccentCyan,
        borderWidth = 1.dp,
        selectedBorderWidth = 1.5.dp,
        tag = "card_3d_${presetKey.replace("_", "-")}",
        contentModifier = Modifier.fillMaxSize().padding(4.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        ThreeDAnimThumbnail(
            presetKey = presetKey,
            accent = if (isSelected) AccentCyan else SkyBlueLight,
            modifier = Modifier.size(34.dp)
        )
        Spacer(modifier = Modifier.height(3.dp))
        Text(
            text = label,
            fontSize = 9.sp,
            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
            color = if (isSelected) AccentCyan else TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center
        )
    }
}

// -------------------------------------------------------------------------------------------------
// PRESET DIALOG - REAL save/apply: a preset stores the target's keyframes, its 3D animation and
// the drawn motion-path stroke (with Duration/Speed/Smoothness) as JSON. Apply restores the
// whole animation onto the CURRENT panel target, so a built animation can be reused on any
// other overlay/text/sticker/video without rebuilding it by hand.
// -------------------------------------------------------------------------------------------------
private const val AdvPresetKeyPrefix = "preset:"

@Composable
private fun AdvPresetManagementDialog(
    viewModel: StudioViewModel,
    targetId: String,
    onDismiss: () -> Unit,
    onNotify: (String) -> Unit
) {
    val context = LocalContext.current
    var presetName by remember { mutableStateOf("") }
    val prefs = remember { context.getSharedPreferences("ah_adv_animation_presets", Context.MODE_PRIVATE) }
    var savedPresets by remember { mutableStateOf(prefs.all.keys.filter { it.startsWith(AdvPresetKeyPrefix) }.map { it.removePrefix(AdvPresetKeyPrefix) }) }

    fun encodePreset(): String? {
        val engine = viewModel.timelineEngine
        val kfs = engine.getClipKeyframes(targetId)
        val anim3d = engine.getClip3DAnimation(targetId)
        return try {
            val root = org.json.JSONObject()
            val kfArr = org.json.JSONArray()
            kfs.forEach { kf ->
                kfArr.put(
                    org.json.JSONObject()
                        .put("timeMs", kf.timeMs)
                        .put("posX", kf.posX.toDouble())
                        .put("posY", kf.posY.toDouble())
                        .put("scaleX", kf.scaleX.toDouble())
                        .put("scaleY", kf.scaleY.toDouble())
                        .put("rotation", kf.rotation.toDouble())
                        .put("opacity", kf.opacity.toDouble())
                        .put("interpolation", kf.interpolation.name)
                )
            }
            root.put("keyframes", kfArr)
            val strokeArr = org.json.JSONArray()
            AnimationPanelBridge.lastStroke.value.forEach { (x, y) -> strokeArr.put(org.json.JSONArray().put(x.toDouble()).put(y.toDouble())) }
            root.put("stroke", strokeArr)
            root.put("pathDurationMs", AnimationPanelBridge.pathDurationMs.value)
            root.put("pathSpeed", AnimationPanelBridge.pathSpeed.value.toDouble())
            root.put("pathSmoothness", AnimationPanelBridge.pathSmoothness.value.toDouble())
            root.put(
                "anim3d",
                org.json.JSONObject()
                    .put("preset", anim3d.preset)
                    .put("durationMs", anim3d.durationMs)
                    .put("direction", anim3d.direction)
                    .put("intensity", anim3d.intensity.toDouble())
            )
            root.toString()
        } catch (e: Exception) {
            null
        }
    }

    fun applyPreset(payload: String): Boolean {
        val engine = viewModel.timelineEngine
        return try {
            val root = org.json.JSONObject(payload)
            val kfArr = root.optJSONArray("keyframes") ?: org.json.JSONArray()
            val kfs = ArrayList<com.example.domain.model.ClipKeyframe>(kfArr.length())
            for (i in 0 until kfArr.length()) {
                val o = kfArr.getJSONObject(i)
                val interpolation = try {
                    com.example.domain.model.KeyframeInterpolation.valueOf(o.optString("interpolation", "LINEAR"))
                } catch (e: IllegalArgumentException) {
                    com.example.domain.model.KeyframeInterpolation.LINEAR
                }
                kfs.add(
                    com.example.domain.model.ClipKeyframe(
                        timeMs = o.getLong("timeMs"),
                        posX = o.optDouble("posX", 0.0).toFloat(),
                        posY = o.optDouble("posY", 0.0).toFloat(),
                        scaleX = o.optDouble("scaleX", 1.0).toFloat(),
                        scaleY = o.optDouble("scaleY", 1.0).toFloat(),
                        rotation = o.optDouble("rotation", 0.0).toFloat(),
                        opacity = o.optDouble("opacity", 1.0).toFloat(),
                        interpolation = interpolation,
                    )
                )
            }
            // A manual preset animation is explicit user intent for manual movement: detach any
            // motion-tracking bind, otherwise the tracked pose would override the applied path.
            val wasTracked = engine.isClipTracked(targetId)
            if (wasTracked) engine.detachClipTracking(targetId)
            if (kfs.isNotEmpty()) engine.updateClipKeyframes(targetId, kfs)

            val a3 = root.optJSONObject("anim3d")
            if (a3 != null && a3.optString("preset", "None") != "None") {
                engine.setClip3DAnimation(
                    targetId,
                    com.example.domain.model.Clip3DAnimation(
                        preset = a3.getString("preset"),
                        durationMs = a3.optLong("durationMs", 1200L),
                        direction = a3.optInt("direction", 1),
                        intensity = a3.optDouble("intensity", 1.0).toFloat(),
                    )
                )
            }

            // Restore the stroke + path settings so the Smoothness slider can re-apply the shape.
            val strokeArr = root.optJSONArray("stroke")
            if (strokeArr != null && strokeArr.length() >= 2) {
                val stroke = ArrayList<Pair<Float, Float>>(strokeArr.length())
                for (i in 0 until strokeArr.length()) {
                    val p = strokeArr.getJSONArray(i)
                    stroke.add(p.getDouble(0).toFloat() to p.getDouble(1).toFloat())
                }
                AnimationPanelBridge.lastStroke.value = stroke
                AnimationPanelBridge.pathDurationMs.value = root.optLong("pathDurationMs", 3000L)
                AnimationPanelBridge.pathSpeed.value = root.optDouble("pathSpeed", 1.0).toFloat()
                AnimationPanelBridge.pathSmoothness.value = root.optDouble("pathSmoothness", 0.5).toFloat()
            }
            AnimationPanelBridge.hasMotionPath.value = kfs.size >= 2
            wasTracked
        } catch (e: Exception) {
            false
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Custom Animation Presets", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = TextPrimary) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(
                    value = presetName,
                    onValueChange = { presetName = it },
                    label = { Text("Preset Name", fontSize = 10.sp) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Button(
                    onClick = {
                        val name = presetName.trim()
                        if (name.isNotBlank()) {
                            val payload = encodePreset()
                            if (payload != null) {
                                prefs.edit().putString(AdvPresetKeyPrefix + name, payload).apply()
                                savedPresets = prefs.all.keys.filter { it.startsWith(AdvPresetKeyPrefix) }.map { it.removePrefix(AdvPresetKeyPrefix) }
                                onNotify("Saved preset: $name")
                                presetName = ""
                            } else {
                                onNotify("Could not capture the current animation")
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = AccentCyan, contentColor = Color.Black),
                    shape = RoundedCornerShape(6.dp),
                    modifier = Modifier.fillMaxWidth().height(30.dp)
                ) {
                    Text("Save Current Animation", fontSize = 10.sp, fontWeight = FontWeight.Bold)
                }

                Divider(color = AdvPanelBorder, modifier = Modifier.padding(vertical = 2.dp))

                Text("Saved Presets (${savedPresets.size})", fontSize = 10.sp, color = TextSecondary)

                if (savedPresets.isEmpty()) {
                    Text("No saved custom presets.", fontSize = 9.sp, color = TextTertiary)
                } else {
                    savedPresets.forEach { p ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(text = p, fontSize = 10.sp, color = TextPrimary)
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                TextButton(
                                    onClick = {
                                        val payload = prefs.getString(AdvPresetKeyPrefix + p, null)
                                        if (payload != null) {
                                            val wasTracked = applyPreset(payload)
                                            onNotify(if (wasTracked) "Applied preset $p (tracking detached)" else "Applied preset $p")
                                            onDismiss()
                                        } else {
                                            onNotify("Preset $p is empty or invalid")
                                        }
                                    },
                                    contentPadding = PaddingValues(0.dp)
                                ) {
                                    Text("Apply", fontSize = 9.sp, color = AccentCyan)
                                }
                                IconButton(
                                    onClick = {
                                        prefs.edit().remove(AdvPresetKeyPrefix + p).apply()
                                        savedPresets = prefs.all.keys.filter { it.startsWith(AdvPresetKeyPrefix) }.map { it.removePrefix(AdvPresetKeyPrefix) }
                                    },
                                    modifier = Modifier.size(22.dp)
                                ) {
                                    Icon(Icons.Default.Delete, contentDescription = null, tint = RedAccent, modifier = Modifier.size(11.dp))
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close", color = TextSecondary, fontSize = 11.sp) }
        },
        containerColor = AdvCardBg
    )
}
