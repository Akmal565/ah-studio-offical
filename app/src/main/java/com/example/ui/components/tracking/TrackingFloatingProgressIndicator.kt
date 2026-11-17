package com.example.ui.components.tracking

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.example.R
import com.example.engine.ai.TrackingProgressState
import com.example.engine.ai.TrackingProgressStatus
import com.example.ui.theme.AmberAccent
import com.example.ui.theme.CyanAccent
import com.example.ui.theme.GoldAccent
import com.example.ui.theme.GreenAccent
import com.example.ui.theme.SkyBlue
import com.example.ui.theme.StudioBorderLight
import com.example.ui.theme.StudioPrimary
import com.example.ui.theme.StudioSurface
import com.example.ui.theme.StudioSurfaceVariant
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary

/**
 * Crash-safe rasterizer for the real AH Video Studio launcher/app logo.
 * Uses [ContextCompat.getDrawable] onto an ARGB_8888 bitmap so adaptive-icon XML on API 26+
 * never hits Compose painterResource's XML restriction, falling back to `ic_app_logo`.
 */
@Composable
private fun rememberAhStudioLogoBitmap(): ImageBitmap? {
    val context = LocalContext.current
    return remember {
        runCatching {
            val drawable = ContextCompat.getDrawable(context, R.mipmap.ic_launcher_round)
                ?: ContextCompat.getDrawable(context, R.drawable.ic_app_logo)
                ?: return@runCatching null
            val w = drawable.intrinsicWidth.takeIf { it > 0 } ?: 128
            val h = drawable.intrinsicHeight.takeIf { it > 0 } ?: 128
            val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            drawable.setBounds(0, 0, w, h)
            drawable.draw(Canvas(bitmap))
            bitmap.asImageBitmap()
        }.getOrNull()
    }
}

/**
 * Reusable floating circular progress indicator for all Tracking Tools operations
 * (Object Detection, Object Tracking, Face Detection, Face Tracking, Body Detection, Body Tracking).
 *
 * Displays the real AH Video Studio logo in the center, an animated circular progress ring
 * driven exclusively by real progress callbacks, and the synchronized percentage directly underneath.
 */
@Composable
fun TrackingFloatingProgressIndicator(
    state: TrackingProgressState,
    modifier: Modifier = Modifier,
    compact: Boolean = false
) {
    var renderedState by remember { mutableStateOf(state) }
    if (state.isVisible) {
        renderedState = state
    }

    val exitDurationMs = if (
        state.status == TrackingProgressStatus.FAILED ||
        state.status == TrackingProgressStatus.CANCELLED
    ) 120 else 180

    AnimatedVisibility(
        visible = state.isVisible,
        enter = fadeIn(animationSpec = tween(180)) + scaleIn(
            initialScale = 0.90f,
            animationSpec = tween(200, easing = FastOutSlowInEasing)
        ),
        exit = fadeOut(animationSpec = tween(exitDurationMs)) + scaleOut(
            targetScale = 0.92f,
            animationSpec = tween(exitDurationMs)
        ),
        modifier = modifier
    ) {
        val displayState = renderedState
        val isCompleted = displayState.status == TrackingProgressStatus.COMPLETED
        val isPaused = displayState.isPaused && !isCompleted

        val targetProgress = when (displayState.status) {
            TrackingProgressStatus.COMPLETED -> 1f
            TrackingProgressStatus.RUNNING -> displayState.progress.coerceIn(0f, 0.99f)
            else -> displayState.progress.coerceIn(0f, 0.99f)
        }

        // Keyed by sessionId so a newly started operation begins cleanly at 0 without
        // sweeping backward from a previously completed 100% ring.
        val animatedProgress by key(displayState.sessionId) {
            animateFloatAsState(
                targetValue = targetProgress,
                animationSpec = tween(durationMillis = 200, easing = FastOutSlowInEasing),
                label = "tracking_floating_ring_progress"
            )
        }

        val ringSize = if (compact) 52.dp else 66.dp
        val strokeWidth = if (compact) 4.dp else 5.dp
        val logoOuterSize = if (compact) 34.dp else 44.dp
        val logoInnerSize = if (compact) 32.dp else 42.dp
        val percentFontSize = if (compact) 13.sp else 15.sp
        val labelFontSize = if (compact) 9.sp else 10.sp

        val borderColor = when {
            isCompleted -> GreenAccent.copy(alpha = 0.6f)
            isPaused -> AmberAccent.copy(alpha = 0.55f)
            else -> SkyBlue.copy(alpha = 0.4f)
        }
        val arcColors = when {
            isCompleted -> listOf(GreenAccent, SkyBlue, GreenAccent)
            isPaused -> listOf(AmberAccent, GoldAccent, AmberAccent)
            else -> listOf(SkyBlue, StudioPrimary, CyanAccent, SkyBlue)
        }
        val glowColor = when {
            isCompleted -> GreenAccent
            isPaused -> AmberAccent
            else -> SkyBlue
        }
        val percentColor = when {
            isCompleted -> GreenAccent
            isPaused -> AmberAccent
            else -> TextPrimary
        }

        val percent = displayState.percentage
        val operationLabel = if (isPaused) "Paused" else displayState.operationType.displayTitle
        val logoBitmap = rememberAhStudioLogoBitmap()

        Surface(
            color = StudioSurface.copy(alpha = 0.94f),
            shape = RoundedCornerShape(if (compact) 16.dp else 18.dp),
            border = BorderStroke(1.dp, borderColor),
            tonalElevation = 8.dp,
            shadowElevation = 12.dp,
            modifier = Modifier
                .widthIn(min = if (compact) 96.dp else 112.dp, max = if (compact) 132.dp else 152.dp)
                .testTag("tracking_floating_progress_indicator")
                .semantics(mergeDescendants = true) {
                    contentDescription = "$operationLabel $percent%"
                }
        ) {
            Column(
                modifier = Modifier.padding(
                    horizontal = if (compact) 12.dp else 16.dp,
                    vertical = if (compact) 8.dp else 11.dp
                ),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(ringSize)
                        .testTag("tracking_floating_progress_ring"),
                    contentAlignment = Alignment.Center
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val strokePx = strokeWidth.toPx()
                        val radius = (size.minDimension - strokePx) / 2f
                        val arcTopLeft = Offset(center.x - radius, center.y - radius)
                        val arcSize = Size(radius * 2f, radius * 2f)

                        drawCircle(
                            color = StudioSurfaceVariant.copy(alpha = 0.7f),
                            radius = radius,
                            style = Stroke(width = strokePx)
                        )

                        if (animatedProgress > 0.002f) {
                            drawArc(
                                color = glowColor.copy(alpha = 0.20f),
                                startAngle = -90f,
                                sweepAngle = 360f * animatedProgress,
                                useCenter = false,
                                topLeft = arcTopLeft,
                                size = arcSize,
                                style = Stroke(width = strokePx + 5.dp.toPx(), cap = StrokeCap.Round)
                            )
                            drawArc(
                                brush = Brush.sweepGradient(
                                    colors = arcColors,
                                    center = center
                                ),
                                startAngle = -90f,
                                sweepAngle = 360f * animatedProgress,
                                useCenter = false,
                                topLeft = arcTopLeft,
                                size = arcSize,
                                style = Stroke(width = strokePx, cap = StrokeCap.Round)
                            )
                        }
                    }

                    Box(
                        modifier = Modifier
                            .size(logoOuterSize)
                            .clip(CircleShape)
                            .background(Color(0xFF0A1020))
                            .border(1.dp, StudioBorderLight.copy(alpha = 0.6f), CircleShape)
                            .testTag("tracking_floating_progress_logo"),
                        contentAlignment = Alignment.Center
                    ) {
                        if (logoBitmap != null) {
                            Image(
                                bitmap = logoBitmap,
                                contentDescription = "AH Video Studio",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .size(logoInnerSize)
                                    .clip(CircleShape)
                            )
                        } else {
                            Box(
                                modifier = Modifier
                                    .size(logoInnerSize)
                                    .clip(CircleShape)
                                    .background(
                                        Brush.linearGradient(
                                            listOf(Color(0xFF0F172A), Color(0xFF581C87))
                                        )
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "A",
                                    color = Color.White,
                                    fontWeight = FontWeight.ExtraBold,
                                    fontSize = if (compact) 14.sp else 18.sp
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(if (compact) 5.dp else 7.dp))

                Text(
                    text = "$percent%",
                    color = percentColor,
                    fontSize = percentFontSize,
                    fontWeight = FontWeight.ExtraBold,
                    style = TextStyle(fontFeatureSettings = "tnum"),
                    textAlign = TextAlign.Center,
                    modifier = Modifier.testTag("tracking_floating_progress_percent")
                )

                Spacer(modifier = Modifier.height(1.dp))

                Text(
                    text = operationLabel,
                    color = TextSecondary,
                    fontSize = labelFontSize,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.testTag("tracking_floating_progress_label")
                )
            }
        }
    }
}
