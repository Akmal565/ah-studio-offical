package com.example.ui.components.tracking

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccessibilityNew
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CenterFocusStrong
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CropFree
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.EditLocation
import androidx.compose.material.icons.filled.EmojiEmotions
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Navigation
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Redo
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Undo
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.engine.ai.AttachmentTarget
import com.example.engine.ai.MotionTrackingUiState
import com.example.engine.ai.TrackingAccuracyMode
import com.example.engine.ai.TrackingCategory
import com.example.engine.ai.TrackingEngineState
import com.example.ui.StudioViewModel

/**
 * Motion Tracking bottom sheet — simplified 3-step design (approved sample):
 *   1. Select Target   (Object / Face / Body)
 *   2. Track Motion    (Start / Pause / Resume + Re-track, live progress)
 *   3. Attach & Apply  (Text / Sticker / Effect)
 * Every advanced control (accuracy, smoothing, lost-target recovery, keyframe export,
 * manual correction, multi-target list, undo/redo) lives behind the settings icon so
 * the sheet stays light on a phone screen. All controls drive the real ML Tracks
 * engine; nothing here is a mock.
 */
private val SheetBg = Color(0xFF161B22)
private val DeepBg = Color(0xFF0D1117)
private val ControlBg = Color(0xFF222A35)
private val DividerColor = Color(0xFF232A33)
private val BorderColor = Color(0xFF30363D)
private val Accent = Color(0xFF00E5FF)
private val TextPrimary = Color(0xFFF3F4F6)
private val TextSecondary = Color(0xFF9BA6B5)
private val WarningAmber = Color(0xFFFFB74D)
private val DangerRed = Color(0xFFFF5C5C)
private val DoneGreen = Color(0xFF35D08F)

@Composable
fun MotionTrackingPanel(
    viewModel: StudioViewModel,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val uiState by viewModel.motionTrackingState.collectAsState()
    val currentPosMs by viewModel.timelineEngine.currentPositionMs.collectAsState()
    val screenHeightDp = LocalConfiguration.current.screenHeightDp
    // Exactly 40% of the mobile screen height (user spec). EditorScreen raises its
    // container cap for this tab so the fixed sheet is never coerced into a sliver.
    val panelHeight = (screenHeightDp * 0.40f).dp
    var showSettings by remember { mutableStateOf(false) }

    // Consume a 3D & Motion route (Camera / Planar / Object) from the Effects panel once on
    // entry: preselects the matching REAL tracking mode so Start tracks the right thing.
    LaunchedEffect(Unit) {
        viewModel.consume3dTrackingRoute()?.let { mode -> viewModel.select3dTrackingMode(mode) }
    }

    Surface(
        color = SheetBg,
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
        border = BorderStroke(1.dp, BorderColor),
        modifier = modifier
            .fillMaxWidth()
            .height(panelHeight)
            .testTag("motion_tracking_panel")
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            Column(modifier = Modifier.fillMaxSize()) {
                SheetDragHandle()
                SheetHeader(
                    onClose = onClose,
                    onToggleSettings = { showSettings = !showSettings },
                    settingsActive = showSettings
                )
                HorizontalDivider(color = DividerColor, thickness = 1.dp)

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    StepCaption(1, "SELECT TARGET")
                    TargetSelectorRow(uiState) { category -> viewModel.setTrackingCategory(category) }
                    // 3D & Motion modes (from the Effects panel's 3D presets or re-selectable here):
                    // camera = full-frame camera path, planar = homography corner tracking —
                    // both run the REAL plane tracker (LK + RANSAC); object = object lock.
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(DeepBg)
                            .border(1.dp, BorderColor, RoundedCornerShape(12.dp))
                            .padding(4.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        TargetChip(
                            icon = Icons.Filled.Videocam,
                            label = "Camera",
                            selected = uiState.activeCategory == TrackingCategory.MOTION &&
                                uiState.settings.featureMode != com.example.engine.ai.MotionFeatureType.PLANAR,
                            modifier = Modifier.weight(1f).testTag("motion_target_chip_camera"),
                            onClick = { viewModel.select3dTrackingMode("camera") }
                        )
                        TargetChip(
                            icon = Icons.Filled.CropFree,
                            label = "Planar",
                            selected = uiState.activeCategory == TrackingCategory.MOTION &&
                                uiState.settings.featureMode == com.example.engine.ai.MotionFeatureType.PLANAR,
                            modifier = Modifier.weight(1f).testTag("motion_target_chip_planar"),
                            onClick = { viewModel.select3dTrackingMode("planar") }
                        )
                    }
                    LiveHintLine(uiState)

                    StepCaption(2, "TRACK MOTION")
                    TrackControlRow(uiState, viewModel)
                    TrackingStatusLine(uiState)

                    HorizontalDivider(color = DividerColor, thickness = 1.dp)

                    StepCaption(3, "ATTACH & APPLY")
                    AttachRow(uiState, viewModel)
                }
            }

            AnimatedVisibility(
                visible = showSettings,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.fillMaxSize()
            ) {
                SettingsOverlay(
                    uiState = uiState,
                    viewModel = viewModel,
                    currentPosMs = currentPosMs,
                    onDismiss = { showSettings = false }
                )
            }
        }
    }
}

@Composable
private fun SheetDragHandle() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .width(38.dp)
                .height(4.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(Color(0xFF3A4350))
        )
    }
}

@Composable
private fun SheetHeader(onClose: () -> Unit, onToggleSettings: () -> Unit, settingsActive: Boolean) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            PulsingDot()
            Text(
                "MOTION TRACKING",
                color = TextPrimary,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.2.sp
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            IconButton(
                onClick = onToggleSettings,
                modifier = Modifier
                    .size(30.dp)
                    .testTag("motion_tracking_settings_button")
            ) {
                Icon(
                    Icons.Default.Settings,
                    "Advanced settings",
                    tint = if (settingsActive) Accent else TextSecondary,
                    modifier = Modifier.size(16.dp)
                )
            }
            IconButton(
                onClick = onClose,
                modifier = Modifier
                    .size(30.dp)
                    .testTag("motion_tracking_close_button")
            ) {
                Icon(Icons.Default.Close, "Close", tint = TextSecondary, modifier = Modifier.size(17.dp))
            }
        }
    }
}

@Composable
private fun PulsingDot() {
    val transition = rememberInfiniteTransition(label = "pulse")
    val alpha by transition.animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(850),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulseAlpha"
    )
    Box(
        modifier = Modifier
            .size(8.dp)
            .clip(CircleShape)
            .background(Accent.copy(alpha = alpha))
    )
}

@Composable
private fun StepCaption(number: Int, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Box(
            modifier = Modifier
                .size(14.dp)
                .clip(CircleShape)
                .background(DeepBg)
                .border(1.dp, BorderColor, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Text("$number", color = Accent, fontSize = 8.sp, fontWeight = FontWeight.Bold)
        }
        Text(
            label,
            color = TextSecondary,
            fontSize = 9.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 1.sp
        )
    }
}

// --------------------------------------------------------------------------------------------
// STEP 1 — Select Target
// --------------------------------------------------------------------------------------------

@Composable
private fun TargetSelectorRow(uiState: MotionTrackingUiState, onSelect: (TrackingCategory) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(DeepBg)
            .border(1.dp, BorderColor, RoundedCornerShape(12.dp))
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        TargetChip(
            icon = Icons.Filled.CenterFocusStrong,
            label = "Object",
            selected = uiState.activeCategory == TrackingCategory.OBJECT,
            modifier = Modifier.weight(1f).testTag("motion_target_chip_object"),
            onClick = { onSelect(TrackingCategory.OBJECT) }
        )
        TargetChip(
            icon = Icons.Filled.Face,
            label = "Face",
            selected = uiState.activeCategory == TrackingCategory.FACE,
            modifier = Modifier.weight(1f).testTag("motion_target_chip_face"),
            onClick = { onSelect(TrackingCategory.FACE) }
        )
        TargetChip(
            icon = Icons.Filled.AccessibilityNew,
            label = "Body",
            selected = uiState.activeCategory == TrackingCategory.BODY,
            modifier = Modifier.weight(1f).testTag("motion_target_chip_body"),
            onClick = { onSelect(TrackingCategory.BODY) }
        )
    }
}

@Composable
private fun TargetChip(
    icon: ImageVector,
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(9.dp))
            .background(if (selected) Accent else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(vertical = 7.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, null, tint = if (selected) Color.Black else TextSecondary, modifier = Modifier.size(13.dp))
        Spacer(Modifier.width(4.dp))
        Text(
            label,
            color = if (selected) Color.Black else TextSecondary,
            fontSize = 11.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
        )
    }
}

/** Real ML detection feedback from the live loop — what the user can tap-lock in preview. */
@Composable
private fun LiveHintLine(uiState: MotionTrackingUiState) {
    val n = uiState.liveDetections.size
    val failure = uiState.liveFailureMessage
    val text = when {
        uiState.isTracking -> "Tracking in progress — preview shows the live box"
        n > 0 -> "Live: ${uiState.liveDetections.joinToString(" · ") { it.label }} — tap a box in preview to lock"
        failure.isNotBlank() -> "Live detection problem: $failure"
        else -> "Drag the box onto your target in the preview"
    }
    Text(
        text,
        color = when {
            n > 0 -> Accent
            failure.isNotBlank() -> WarningAmber
            else -> TextSecondary
        },
        fontSize = 10.sp,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(horizontal = 2.dp)
    )
}

// --------------------------------------------------------------------------------------------
// STEP 2 — Track Motion
// --------------------------------------------------------------------------------------------

@Composable
private fun TrackControlRow(uiState: MotionTrackingUiState, viewModel: StudioViewModel) {
    val busy = uiState.isTracking
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val (label, icon, action) = when {
            busy && uiState.isPaused -> Triple("Resume Tracking", Icons.Default.PlayArrow) { viewModel.resumeMotionTracking() }
            busy -> Triple("Pause Tracking", Icons.Default.Pause) { viewModel.pauseMotionTracking() }
            else -> Triple("Start Tracking", Icons.Default.Navigation) {
                viewModel.startMotionTracking(uiState.activeCategory, range = com.example.engine.ai.TrackRange.FULL)
            }
        }
        Row(
            modifier = Modifier
                .weight(1f)
                .height(38.dp)
                .clip(RoundedCornerShape(11.dp))
                .background(Accent)
                .clickable(onClick = action)
                .testTag("motion_tracking_start_button"),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(icon, null, tint = Color.Black, modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(5.dp))
            Text(label, color = Color.Black, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
        ReTrackButton(enabled = !busy) { viewModel.retrackCurrentTarget() }
    }
}

@Composable
private fun ReTrackButton(enabled: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .height(38.dp)
            .clip(RoundedCornerShape(11.dp))
            .background(ControlBg)
            .border(1.dp, BorderColor, RoundedCornerShape(11.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp)
            .testTag("motion_tracking_retrack_button"),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            Icons.Default.Refresh,
            null,
            tint = if (enabled) TextPrimary else TextSecondary.copy(alpha = 0.4f),
            modifier = Modifier.size(14.dp)
        )
        Spacer(Modifier.width(4.dp))
        Text(
            "Re-track",
            color = if (enabled) TextPrimary else TextSecondary.copy(alpha = 0.4f),
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun TrackingStatusLine(uiState: MotionTrackingUiState) {
    val error = uiState.errorMessage
    val status = uiState.statusMessage
    if (error.isNullOrBlank() && status.isBlank()) return
    val color = when {
        !error.isNullOrBlank() -> WarningAmber
        uiState.engineState == TrackingEngineState.COMPLETED -> DoneGreen
        else -> TextSecondary
    }
    Text(
        text = if (!error.isNullOrBlank()) error else status,
        color = color,
        fontSize = 10.sp,
        maxLines = 2,
        lineHeight = 13.sp,
        modifier = Modifier.padding(horizontal = 2.dp)
    )
    if (uiState.keyframesSavedToLayers > 0 && uiState.engineState == TrackingEngineState.COMPLETED) {
        Text(
            "Tracked keyframes saved to ${uiState.keyframesSavedToLayers} bound layer(s)",
            color = TextSecondary,
            fontSize = 9.5.sp,
            modifier = Modifier.padding(horizontal = 2.dp)
        )
    }
}

// --------------------------------------------------------------------------------------------
// STEP 3 — Attach & Apply
// --------------------------------------------------------------------------------------------

@Composable
private fun AttachRow(uiState: MotionTrackingUiState, viewModel: StudioViewModel) {
    val enabled = uiState.canAttachLayer && !uiState.isTracking
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        AttachButton(
            icon = Icons.Default.TextFields,
            iconTint = Accent,
            label = "Text",
            enabled = enabled,
            modifier = Modifier.weight(1f).testTag("motion_attach_text")
        ) { viewModel.attachTrackingToLayer(AttachmentTarget.TEXT) }
        AttachButton(
            icon = Icons.Default.EmojiEmotions,
            iconTint = DoneGreen,
            label = "Sticker",
            enabled = enabled,
            modifier = Modifier.weight(1f).testTag("motion_attach_sticker")
        ) { viewModel.attachTrackingToLayer(AttachmentTarget.STICKER) }
        AttachButton(
            icon = Icons.Default.AutoAwesome,
            iconTint = WarningAmber,
            label = "Effect",
            enabled = enabled,
            modifier = Modifier.weight(1f).testTag("motion_attach_effect")
        ) { viewModel.attachTrackingToLayer(AttachmentTarget.EFFECT) }
    }
    if (!enabled && !uiState.isTracking) {
        Text(
            "Track a target first, then attach Text, Sticker or Effect to it.",
            color = TextSecondary.copy(alpha = 0.75f),
            fontSize = 9.5.sp,
            modifier = Modifier.padding(horizontal = 2.dp)
        )
    }
}

@Composable
private fun AttachButton(
    icon: ImageVector,
    iconTint: Color,
    label: String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Row(
        modifier = modifier
            .height(34.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(ControlBg.copy(alpha = if (enabled) 1f else 0.5f))
            .border(1.dp, BorderColor, RoundedCornerShape(9.dp))
            .clickable(enabled = enabled, onClick = onClick),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, null, tint = if (enabled) iconTint else TextSecondary.copy(alpha = 0.4f), modifier = Modifier.size(13.dp))
        Spacer(Modifier.width(4.dp))
        Text(
            label,
            color = if (enabled) TextPrimary else TextSecondary.copy(alpha = 0.4f),
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

// --------------------------------------------------------------------------------------------
// ADVANCED SETTINGS — opened from the small settings icon so the sheet stays light.
// Every control here drives the real engine / real persisted state.
// --------------------------------------------------------------------------------------------

@Composable
private fun SettingsOverlay(
    uiState: MotionTrackingUiState,
    viewModel: StudioViewModel,
    currentPosMs: Long,
    onDismiss: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(SheetBg)
            .testTag("motion_tracking_settings_overlay")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(Icons.Default.Tune, null, tint = Accent, modifier = Modifier.size(15.dp))
                Text(
                    "TRACKING SETTINGS",
                    color = TextPrimary,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.1.sp
                )
            }
            IconButton(onClick = onDismiss, modifier = Modifier.size(28.dp)) {
                Icon(Icons.Default.Close, "Close settings", tint = TextSecondary, modifier = Modifier.size(15.dp))
            }
        }
        HorizontalDivider(color = DividerColor, thickness = 1.dp)

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            AccuracyModeSection(uiState, viewModel)
            SmoothMotionSection(uiState, viewModel)
            SettingsToggle(
                title = "Lost Target Recovery",
                subtitle = "Auto re-search when the target hides for a while",
                checked = uiState.settings.lostTargetRecovery,
                onChecked = { viewModel.updateLostTargetRecovery(it) }
            )
            SettingsToggle(
                title = "Save Keyframes to Timeline",
                subtitle = "Store position, scale & rotation for every tracked frame",
                checked = uiState.settings.saveKeyframesToTimeline,
                onChecked = { viewModel.updateSaveKeyframes(it) }
            )
            ManualCorrectionSection(uiState, viewModel, currentPosMs)
            TargetsSection(uiState, viewModel)
            UndoRedoRow(uiState, viewModel)
            ClearDataButton(viewModel)
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        color = TextSecondary,
        fontSize = 9.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 1.sp
    )
}

@Composable
private fun AccuracyModeSection(uiState: MotionTrackingUiState, viewModel: StudioViewModel) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        SectionTitle("ACCURACY MODE")
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(11.dp))
                .background(DeepBg)
                .border(1.dp, BorderColor, RoundedCornerShape(11.dp))
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            listOf(TrackingAccuracyMode.FAST, TrackingAccuracyMode.ACCURATE).forEach { mode ->
                val selected = uiState.settings.accuracyMode == mode
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (selected) Accent else Color.Transparent)
                        .clickable { viewModel.setTrackingAccuracyMode(mode) }
                        .padding(vertical = 7.dp)
                        .testTag("motion_accuracy_${mode.name.lowercase()}"),
                    horizontalArrangement = Arrangement.Center
                ) {
                    Text(
                        mode.title,
                        color = if (selected) Color.Black else TextSecondary,
                        fontSize = 11.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                    )
                }
            }
        }
        Text(
            "Fast tracks fewer frames per second; Accurate samples more for tighter paths.",
            color = TextSecondary.copy(alpha = 0.7f),
            fontSize = 9.sp
        )
    }
}

@Composable
private fun SmoothMotionSection(uiState: MotionTrackingUiState, viewModel: StudioViewModel) {
    var smooth by remember(uiState.settings.smoothingFactor) {
        mutableStateOf(uiState.settings.smoothingFactor / 0.95f)
    }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Smooth Motion", color = TextPrimary, fontSize = 11.sp, fontWeight = FontWeight.Medium)
            Text("${(smooth * 100).toInt()}%", color = Accent, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        }
        androidx.compose.material3.Slider(
            value = smooth,
            onValueChange = {
                smooth = it
                viewModel.updateSmoothingFactor(it * 0.95f)
            },
            colors = androidx.compose.material3.SliderDefaults.colors(
                thumbColor = Accent,
                activeTrackColor = Accent,
                inactiveTrackColor = DeepBg
            )
        )
        Text(
            "Reduces jerks in the tracked movement (applied to the real path data).",
            color = TextSecondary.copy(alpha = 0.7f),
            fontSize = 9.sp
        )
    }
}

@Composable
private fun SettingsToggle(
    title: String,
    subtitle: String,
    checked: Boolean,
    onChecked: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, color = TextPrimary, fontSize = 11.sp, fontWeight = FontWeight.Medium)
            Text(subtitle, color = TextSecondary.copy(alpha = 0.7f), fontSize = 9.sp, lineHeight = 12.sp)
        }
        Switch(
            checked = checked,
            onCheckedChange = onChecked,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.Black,
                checkedTrackColor = Accent,
                uncheckedThumbColor = TextSecondary,
                uncheckedTrackColor = DeepBg,
                uncheckedBorderColor = BorderColor
            ),
            modifier = Modifier.size(width = 40.dp, height = 22.dp)
        )
    }
}

@Composable
private fun ManualCorrectionSection(
    uiState: MotionTrackingUiState,
    viewModel: StudioViewModel,
    currentPosMs: Long
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        SectionTitle("MANUAL CORRECTION")
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(34.dp)
                .clip(RoundedCornerShape(9.dp))
                .background(ControlBg)
                .border(1.dp, BorderColor, RoundedCornerShape(9.dp))
                .clickable(enabled = uiState.activeResult != null) {
                    viewModel.manualCorrectionAtCurrentTime(currentPosMs)
                }
                .testTag("motion_set_key_button"),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Default.EditLocation, null, tint = Accent, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(5.dp))
            Text(
                "Set Key at Playhead",
                color = if (uiState.activeResult != null) TextPrimary else TextSecondary.copy(alpha = 0.4f),
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium
            )
        }
        Text(
            "Drag the box onto the right spot in the preview, then Set Key to correct the track here.",
            color = TextSecondary.copy(alpha = 0.7f),
            fontSize = 9.sp
        )
    }
}

@Composable
private fun TargetsSection(uiState: MotionTrackingUiState, viewModel: StudioViewModel) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            SectionTitle("TARGETS")
            Text(
                "${uiState.targets.size + if (uiState.activeResult != null) 1 else 0} tracked",
                color = TextSecondary,
                fontSize = 9.sp
            )
        }
        uiState.targets.forEach { target ->
            val first = target.keyframes.firstOrNull()
            val isActive = uiState.activeTargetId == target.targetId
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(9.dp))
                    .background(DeepBg)
                    .border(
                        1.dp,
                        if (isActive) Accent else BorderColor,
                        RoundedCornerShape(9.dp)
                    )
                    .clickable { viewModel.selectTrackingTarget(target.targetId) }
                    .padding(horizontal = 9.dp, vertical = 7.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "${target.targetCategory.title} target${if (isActive) " — active" else ""}",
                        color = if (isActive) Accent else TextPrimary,
                        fontSize = 10.5.sp,
                        fontWeight = if (isActive) FontWeight.Bold else FontWeight.Medium
                    )
                    Text(
                        "${target.keyframes.size} frames" + (first?.let { " · ${target.startTimestampUs / 1000}–${target.endTimestampUs / 1000}ms" } ?: ""),
                        color = TextSecondary,
                        fontSize = 9.sp
                    )
                }
                Icon(
                    Icons.Default.Close,
                    "Remove target",
                    tint = TextSecondary,
                    modifier = Modifier
                        .size(14.dp)
                        .clickable { viewModel.removeTrackingTarget(target.targetId) }
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Icon(Icons.Default.Add, null, tint = Accent, modifier = Modifier.size(12.dp))
            Text(
                "Move the box to another object and Start Tracking to add the next target.",
                color = TextSecondary.copy(alpha = 0.75f),
                fontSize = 9.sp
            )
        }
    }
}

@Composable
private fun UndoRedoRow(uiState: MotionTrackingUiState, viewModel: StudioViewModel) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        HistoryButton(
            icon = Icons.Default.Undo,
            label = "Undo",
            enabled = uiState.canUndoTracking,
            modifier = Modifier.weight(1f).testTag("motion_undo_button")
        ) { viewModel.undoMotionTracking() }
        HistoryButton(
            icon = Icons.Default.Redo,
            label = "Redo",
            enabled = uiState.canRedoTracking,
            modifier = Modifier.weight(1f).testTag("motion_redo_button")
        ) { viewModel.redoMotionTracking() }
    }
}

@Composable
private fun HistoryButton(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Row(
        modifier = modifier
            .height(32.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(ControlBg.copy(alpha = if (enabled) 1f else 0.5f))
            .border(1.dp, BorderColor, RoundedCornerShape(9.dp))
            .clickable(enabled = enabled, onClick = onClick),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, null, tint = if (enabled) TextPrimary else TextSecondary.copy(alpha = 0.4f), modifier = Modifier.size(13.dp))
        Spacer(Modifier.width(4.dp))
        Text(
            label,
            color = if (enabled) TextPrimary else TextSecondary.copy(alpha = 0.4f),
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun ClearDataButton(viewModel: StudioViewModel) {
    TextButton(
        onClick = { viewModel.deleteActiveTrackingData() },
        modifier = Modifier
            .fillMaxWidth()
            .testTag("motion_clear_data_button")
    ) {
        Icon(Icons.Default.DeleteOutline, null, tint = DangerRed, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(5.dp))
        Text("Clear Tracking Data", color = DangerRed, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
    }
}
