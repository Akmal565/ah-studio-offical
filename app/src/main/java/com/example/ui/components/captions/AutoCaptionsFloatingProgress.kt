package com.example.ui.components.captions

import android.graphics.Bitmap
import android.util.Log
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.example.R
import com.example.diagnostics.CrashReport

/** Phases of the Auto Captions generation floating indicator (single source of truth lives in StudioViewModel). */
enum class AutoCaptionsIndicatorPhase { IDLE, GENERATING, COMPLETED, FAILED, CANCELLED }

/**
 * One observable snapshot of the Auto Captions generation run.
 *
 * [progress] is the engine-reported fraction (0..1) — the pipeline's real stage progress, never
 * a fake or timer-driven value. [stage] describes actual work without inventing progress.
 */
data class AutoCaptionsIndicatorState(
  val phase: AutoCaptionsIndicatorPhase = AutoCaptionsIndicatorPhase.IDLE,
  val progress: Float = 0f,
  val stage: String = ""
)

private const val AUTO_CAPTIONS_PROGRESS_TAG = "AutoCaptionsProgress"

/**
 * THE floating Auto Captions generation progress indicator. Rendered once (EditorScreen root
 * Box), directly from [AutoCaptionsIndicatorState] reported by the generation pipeline:
 *
 *  - center: the real AH Video Studio launcher icon (rasterized through the drawable/Canvas
 *    path — Compose's painterResource throws on the adaptive-icon XML, see the export crash fix),
 *  - around the icon: an animated circular stroke representing the REAL engine progress
 *    (0..1 reported by the caption pipeline; the tween only smooths the displayed stroke between
 *    actual reported ticks — it never invents or times a 0→100% run),
 *  - underneath: the actual percentage number (0%, 12%, ..., 100%),
 *  - floating compact card in the app's Auto Captions palette, centered above the timeline so
 *    it neither resizes the editor layout nor blocks the bottom controls.
 *
 * Failures remain visible until dismissed. Cancellation closes the card; completion briefly
 * displays the real 100% and then dismisses automatically.
 */
@Composable
fun AutoCaptionsFloatingProgress(
  state: AutoCaptionsIndicatorState,
  modifier: Modifier = Modifier,
  onDismissFailure: () -> Unit = {}
) {
  if (state.phase != AutoCaptionsIndicatorPhase.GENERATING &&
    state.phase != AutoCaptionsIndicatorPhase.COMPLETED &&
    state.phase != AutoCaptionsIndicatorPhase.FAILED
  ) return

  val appIcon = rememberAppIconBitmap()
  val animatedProgress by animateFloatAsState(
    targetValue = state.progress.coerceIn(0f, 1f),
    animationSpec = tween(durationMillis = 280),
    label = "autoCaptionsRingProgress"
  )
  val percent = (state.progress.coerceIn(0f, 1f) * 100).toInt()

  Box(
    modifier = modifier
      .fillMaxSize()
      // Slight upward bias keeps the card clear of the timeline / bottom toolbar zone.
      .padding(bottom = 110.dp),
    contentAlignment = Alignment.Center
  ) {
    Surface(
      shape = RoundedCornerShape(24.dp),
      color = Color(0xF20B1F2E),
      border = BorderStroke(1.dp, Color(0x3310B981)),
      shadowElevation = 14.dp
    ) {
      Column(
        modifier = Modifier.padding(horizontal = 28.dp, vertical = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally
      ) {
        Box(modifier = Modifier.size(112.dp), contentAlignment = Alignment.Center) {
          Canvas(modifier = Modifier.size(112.dp)) {
            val stroke = 9.dp.toPx()
            val inset = stroke / 2f + 2.dp.toPx()
            val arcSize = Size(size.minDimension - inset * 2f, size.minDimension - inset * 2f)
            val topLeft = Offset(inset, inset)
            // Track
            drawArc(
              color = Color(0x3310B981),
              startAngle = 0f,
              sweepAngle = 360f,
              useCenter = false,
              topLeft = topLeft,
              size = arcSize,
              style = Stroke(width = stroke, cap = StrokeCap.Round)
            )
            // Real reported progress
            drawArc(
              color = Color(0xFF10B981),
              startAngle = -90f,
              sweepAngle = 360f * animatedProgress,
              useCenter = false,
              topLeft = topLeft,
              size = arcSize,
              style = Stroke(width = stroke, cap = StrokeCap.Round)
            )
          }
          if (appIcon != null) {
            Image(
              bitmap = appIcon,
              contentDescription = "AH Video Studio",
              modifier = Modifier
                .size(64.dp)
                .clip(CircleShape)
            )
          } else {
            // Safe fallback with no drawable resource involved: the launcher artwork's own
            // midnight-navy -> violet gradient with the "A" mark.
            Box(
              modifier = Modifier
                .size(64.dp)
                .clip(CircleShape)
                .background(Brush.linearGradient(listOf(Color(0xFF0F172A), Color(0xFF581C87)))),
              contentAlignment = Alignment.Center
            ) {
              Text("A", color = Color.White, fontWeight = FontWeight.ExtraBold, fontSize = 24.sp)
            }
          }
        }

        Spacer(modifier = Modifier.height(12.dp))

        // The actual percentage, directly underneath the circular indicator.
        Text(
          text = if (state.phase == AutoCaptionsIndicatorPhase.FAILED) "Caption generation failed" else "$percent%",
          color = Color.White,
          fontWeight = FontWeight.ExtraBold,
          fontSize = 22.sp
        )
        if ((state.phase == AutoCaptionsIndicatorPhase.GENERATING || state.phase == AutoCaptionsIndicatorPhase.FAILED) && state.stage.isNotBlank()) {
          Spacer(modifier = Modifier.height(6.dp))
          Text(
            text = state.stage,
            modifier = Modifier.widthIn(max = 220.dp),
            color = Color(0xFFCBD5E1),
            textAlign = TextAlign.Center,
            fontSize = 11.sp,
            lineHeight = 15.sp
          )
        }
        if (state.phase == AutoCaptionsIndicatorPhase.FAILED) {
          TextButton(onClick = onDismissFailure) { Text("Close", color = Color.White) }
        }
      }
    }
  }
}

/**
 * Rasterizes the launcher icon WITHOUT Compose's painterResource (which throws
 * "Only VectorDrawables and rasterized asset types are supported" on the <adaptive-icon>
 * XML that this id resolves to on API 26+). Any failure is logged with the resource
 * name/type/component and returns null so the card falls back to the themed glyph.
 */
@Composable
private fun rememberAppIconBitmap(): ImageBitmap? {
  val context = LocalContext.current
  return remember {
    runCatching {
      val drawable = ContextCompat.getDrawable(context, R.mipmap.ic_launcher_round)
      if (drawable == null) {
        Log.w(
          AUTO_CAPTIONS_PROGRESS_TAG,
          "APP_ICON_UNAVAILABLE resource=ic_launcher_round component=AutoCaptionsFloatingProgress reason=drawable_resolved_null"
        )
        CrashReport.breadcrumb("auto_captions: app icon drawable resolved null")
        return@runCatching null
      }
      val w = drawable.intrinsicWidth.takeIf { it > 0 } ?: 108
      val h = drawable.intrinsicHeight.takeIf { it > 0 } ?: 108
      val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
      drawable.setBounds(0, 0, w, h)
      drawable.draw(android.graphics.Canvas(bitmap))
      Log.i(
        AUTO_CAPTIONS_PROGRESS_TAG,
        "APP_ICON_RASTERIZED ${w}x${h} type=${drawable.javaClass.simpleName} resource=ic_launcher_round component=AutoCaptionsFloatingProgress"
      )
      bitmap.asImageBitmap()
    }.getOrElse { t ->
      Log.e(
        AUTO_CAPTIONS_PROGRESS_TAG,
        "APP_ICON_UNAVAILABLE resource=ic_launcher_round component=AutoCaptionsFloatingProgress type=${t.javaClass.simpleName}",
        t
      )
      CrashReport.breadcrumb("auto_captions: app icon rasterization failed (${t.javaClass.simpleName}: ${t.message ?: "no message"})")
      null
    }
  }
}
