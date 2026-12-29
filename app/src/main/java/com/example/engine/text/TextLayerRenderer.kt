package com.example.engine.text

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Camera
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.text.style.CharacterStyle
import com.example.domain.model.TextClip
import com.example.domain.model.WordTiming
import com.example.engine.text.animator.AnimatedTextPainter
import com.example.engine.text.animator.TextAnimatorEngine
import com.example.engine.text.brush.BrushTextPainter
import com.example.engine.text.effects.TextEffectCatalog
import com.example.engine.text.effects.TextEffectPainter
import com.example.util.FontManager
import java.text.Normalizer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sin

data class EvaluatedTextState(
  val visibleText: String,
  val posX: Float,
  val posY: Float,
  val scale: Float,
  val rotation: Float,
  val opacity: Float,
  val rot3DX: Float = 0f,
  val rot3DY: Float = 0f,
  val rot3DZ: Float = 0f,
  val depth3D: Float = 0f,
  val activeWordIndex: Int = -1,
  val words: List<WordTiming> = emptyList(),
  /** Milliseconds since clip start; drives per-character text animators. -1 = not evaluated. */
  val animatorTimeMs: Long = -1L,
  /** Gaussian blur radius in px @360dp canvas, driven by Blur In/Out and Motion Blur presets. */
  val blurPx: Float = 0f
)

data class RenderedTextBounds(
  val widthPx: Float,
  val heightPx: Float,
  val centerXPx: Float,
  val centerYPx: Float,
  val rotation: Float,
  val scale: Float,
  val opacity: Float
)

object TextLayerRenderer {

  fun resolveWordsForClip(clip: TextClip): List<WordTiming> =
    com.example.engine.captions.CaptionRenderSyncPolicy.resolveWords(clip)

  fun resolveActiveWordIndex(clip: TextClip, currentPosMs: Long): Int =
    com.example.engine.captions.CaptionRenderSyncPolicy.resolveActiveWordIndex(clip, currentPosMs)

  fun evaluateAnimation(clip: TextClip, currentPosMs: Long): EvaluatedTextState {
    val relTime = (currentPosMs - clip.timelineStartMs).coerceAtLeast(0L)
    val animDur = clip.animDurationMs.coerceAtLeast(100L)
    val preResolvedWords = resolveWordsForClip(clip)
    val preActiveIdx = resolveActiveWordIndex(clip, currentPosMs)
    val isSingleWordStyle = clip.subtitleStyle.equals("SingleWord", ignoreCase = true)

    // Keyframes, track binds AND the settings-driven Normal animation presets (In/Out/Loop from
    // the unified Animation panel) all flow through the ONE shared interpolator, so text plays
    // exactly the same motion as video/overlay/sticker clips - and identically in export.
    val settingsDriven = clip.animation.hasAnimation
    val baseTransform = if (clip.keyframes.isNotEmpty() || !clip.trackBindJson.isNullOrBlank() ||
      clip.anim3d.hasAnimation || settingsDriven
    ) {
      com.example.engine.KeyframeInterpolator.interpolate(clip, relTime)
    } else null

    var animAlpha = baseTransform?.opacity ?: clip.opacity
    var animScale = baseTransform?.scale ?: clip.scale
    var animPosX = baseTransform?.posX ?: clip.posX
    var animPosY = baseTransform?.posY ?: clip.posY
    var animRotation = baseTransform?.rotation ?: clip.rotation
    var visibleText = if (isSingleWordStyle && preActiveIdx in preResolvedWords.indices) {
      preResolvedWords[preActiveIdx].word
    } else {
      clip.text
    }

    var rot3DX = 0f
    var rot3DY = 0f
    var rot3DZ = 0f
    var depth3D = if (clip.is3D) clip.depth3D else 0f

    // 1. Keyframes, track binds and settings-driven presets drive the pose. Do not let preset
    //    "none" animations reset scale/position off the tracked box, and never stack the legacy
    //    text entrance on top of the shared evaluator's motion (that would double-apply it).
    //    Real 3D state (Advanced Animation 3D presets / Normal 3D presets) feeds the Camera
    //    perspective projection in [drawInternal].
    if (clip.keyframes.isNotEmpty() || !clip.trackBindJson.isNullOrBlank() || settingsDriven) {
      baseTransform?.let { kf ->
        rot3DX = kf.rotationX
        rot3DY = kf.rotationY
        // rot3DZ stays 0: the 2D z-rotation is already applied via state.rotation below.
        // Perspective depth: shrink/grow toward the virtual camera exactly like the GL pipeline
        // (scale factor = camera / (camera - z), camera = kf.perspective in NDC units).
        if (kf.perspective > 0f && kf.depthZ != 0f) {
          depth3D += kf.depthZ
          animScale *= (kf.perspective / (kf.perspective - kf.depthZ).coerceAtLeast(0.1f))
        }
      }
      if (isSingleWordStyle && preActiveIdx in preResolvedWords.indices) {
        animScale *= com.example.engine.captions.CaptionRenderSyncPolicy.computeSingleWordScaleMultiplier(
          activeWord = preResolvedWords[preActiveIdx],
          relTimeMs = relTime
        )
      }
      return EvaluatedTextState(
        visibleText = visibleText,
        posX = animPosX,
        posY = animPosY,
        scale = animScale.coerceAtLeast(0.01f),
        rotation = animRotation,
        opacity = animAlpha.coerceIn(0f, 1f),
        rot3DX = rot3DX,
        rot3DY = rot3DY,
        rot3DZ = rot3DZ,
        depth3D = depth3D,
        activeWordIndex = preActiveIdx,
        words = preResolvedWords,
        animatorTimeMs = relTime
      )
    }

    // 2. Standard Preset In/Out/Loop animations when no keyframes are defined.
    // animationType wins; animationIn is the fallback so template/caption styles actually play.
    val animType = TextMotionCatalog.resolveEntrance(clip.animationType, clip.animationIn).lowercase().trim()
    val hasEntrance = animType.isNotEmpty() && animType != "none" && animType != "static"
    val hasExit = !TextMotionCatalog.isNone(clip.animationOut)
    // Deterministic in/out windows (see [effectiveInOutWindows]): the entrance progress uses the
    // (possibly shortened) in-window so short clips never overlap entry and exit phases.
    val inOutWindows = effectiveInOutWindows(animDur, clip.durationMs, hasEntrance, hasExit)
    val outWindow = inOutWindows.second
    val progress = (relTime.toFloat() / inOutWindows.first.coerceAtLeast(1L)).coerceIn(0f, 1f)
    var animBlurPx = 0f
    // Preset path: animScale is a RELATIVE multiplier applied on top of clip.scale at the
    // EvaluatedTextState construction below (scale = clip.scale * animScale). The keyframe
    // branch above returned early, so resetting to 1f here is safe and fixes the scale^2 bug
    // where entrance presets that never assign animScale (fade, slide, typewriter, reveal,
    // wipe, mask reveal, word reveal, glitch, shake, cinematic, dissolving glitch...) made
    // pinch-scaled text render at clip.scale^2 during the entrance and snap down at rest.
    animScale = 1f
    if (!hasEntrance) {
      animAlpha = 1f
      animScale = 1f
      visibleText = clip.text
    } else if (progress >= 1.0f && !animType.contains("pulse") && !animType.contains("glow") && !animType.contains("neon") && !animType.contains("shake")) {
      animAlpha = 1f
      animScale = 1f
      visibleText = clip.text
    } else {
      when (animType) {
        "fade", "fade in", "fade_in", "fadein" -> {
          animAlpha = (0.25f + 0.75f * progress).coerceIn(0f, 1f)
        }
        "fade out", "fade_out", "fadeout" -> {
          animAlpha = 1f - progress
        }
        "slide", "slide up", "slide_up", "slideup", "slide up in", "slide_up_in" -> {
          val easeOut = 1f - (1f - progress) * (1f - progress)
          animPosY = clip.posY + (1f - easeOut) * 0.18f
          animAlpha = (0.3f + 0.7f * progress).coerceIn(0f, 1f)
        }
        "slide down", "slide_down", "slidedown", "slide down in", "slide_down_in" -> {
          val easeOut = 1f - (1f - progress) * (1f - progress)
          animPosY = clip.posY - (1f - easeOut) * 0.18f
          animAlpha = (0.3f + 0.7f * progress).coerceIn(0f, 1f)
        }
        "slide left", "slide_left", "slideleft", "slide left in", "slide_left_in" -> {
          val easeOut = 1f - (1f - progress) * (1f - progress)
          animPosX = clip.posX - (1f - easeOut) * 0.25f
          animAlpha = (0.3f + 0.7f * progress).coerceIn(0f, 1f)
        }
        "slide right", "slide_right", "slideright", "slide right in", "slide_right_in" -> {
          val easeOut = 1f - (1f - progress) * (1f - progress)
          animPosX = clip.posX + (1f - easeOut) * 0.25f
          animAlpha = (0.3f + 0.7f * progress).coerceIn(0f, 1f)
        }
        "zoom", "zoom in", "zoom_in", "zoomin" -> {
          val easeOut = 1f - (1f - progress) * (1f - progress)
          animScale = 0.6f + 0.4f * easeOut
          animAlpha = (0.3f + 0.7f * progress).coerceIn(0f, 1f)
        }
        "zoom out", "zoom_out", "zoomout" -> {
          val easeOut = 1f - (1f - progress) * (1f - progress)
          animScale = 1.4f - 0.4f * easeOut
          animAlpha = (0.3f + 0.7f * progress).coerceIn(0f, 1f)
        }
        "scale", "scale in", "scale_in", "scalein" -> {
          val easeOut = 1f - (1f - progress) * (1f - progress)
          animScale = 1.4f - 0.4f * easeOut
          animAlpha = (0.3f + 0.7f * progress).coerceIn(0f, 1f)
        }
        "scale out", "scale_out", "scaleout" -> {
          val easeOut = 1f - (1f - progress) * (1f - progress)
          animScale = 1.0f - 0.7f * easeOut
          animAlpha = (1f - progress).coerceIn(0f, 1f)
        }
        "rotate out", "rotate_out", "rotateout" -> {
          val easeOut = 1f - (1f - progress) * (1f - progress)
          animRotation = clip.rotation + easeOut * 60f
          animScale = 1.0f - 0.5f * easeOut
          animAlpha = 1f - progress
        }
        "pop", "pop in", "pop_in" -> {
          animScale = if (progress < 0.65f) {
            0.85f + (progress / 0.65f) * 0.35f
          } else {
            1.20f - ((progress - 0.65f) / 0.35f) * 0.20f
          }
          animAlpha = (0.4f + 0.6f * progress).coerceIn(0f, 1f)
        }
        "bounce", "bounce in", "bounce_in" -> {
          val spring = 1f - cos(progress * PI.toFloat() * 2.8f) * exp(-progress * 3.8f)
          animScale = 0.8f + (spring * 0.2f).coerceIn(0f, 0.4f)
          animAlpha = (0.4f + 0.6f * progress).coerceIn(0f, 1f)
        }
        "typewriter", "typewriter in", "classic typewriter", "fast typewriter", "digital typewriter", "cursor type", "terminal text", "hacker type", "retro writer", "machine type" -> {
          val totalChars = clip.text.length
          val charCount = maxOf(1, (totalChars * progress).toInt().coerceIn(0, totalChars))
          val cursor = if (clip.animationType.contains("hacker") || clip.animationType.contains("terminal")) "_" else "▌"
          visibleText = if (charCount < totalChars) {
            clip.text.take(charCount) + if ((relTime / 200) % 2 == 0L) cursor else ""
          } else {
            clip.text
          }
        }
        "reveal", "letter reveal", "reveal in", "character reveal" -> {
          val totalChars = clip.text.length
          val charCount = maxOf(1, (totalChars * (1f - (1f - progress) * (1f - progress))).toInt().coerceIn(0, totalChars))
          visibleText = clip.text.take(charCount)
          val easeOut = 1f - (1f - progress) * (1f - progress)
          animPosY = clip.posY + (1f - easeOut) * 0.08f
          animAlpha = (0.3f + 0.7f * progress).coerceIn(0f, 1f)
        }
        "wipe", "wipe in", "wipe_in" -> {
          val totalChars = clip.text.length
          val charCount = maxOf(1, (totalChars * progress).toInt().coerceIn(0, totalChars))
          visibleText = clip.text.take(charCount)
          animAlpha = (0.4f + 0.6f * progress).coerceIn(0f, 1f)
        }
        "glow", "glow pulse", "glow_pulse", "neon pulse", "soft glow", "golden glow", "white glow", "aurora text", "crystal glow" -> {
          val easeOut = 1f - (1f - progress) * (1f - progress)
          val entranceScale = 0.85f + 0.15f * easeOut
          val pulse = sin((relTime).toFloat() / 200f * PI.toFloat()) * 0.05f
          animAlpha = (0.5f + 0.5f * progress).coerceIn(0.5f, 1f)
          animScale = entranceScale + pulse
        }
        "elastic", "elastic in", "elastic motion", "elastic_motion", "elastic typography" -> {
          val spring = 1f - cos(progress * PI.toFloat() * 3.8f) * exp(-progress * 3.5f)
          animScale = 0.85f + (spring * 0.15f).coerceIn(0f, 0.45f)
          animAlpha = (0.4f + 0.6f * progress).coerceIn(0f, 1f)
        }
        "spin in", "spin_in" -> {
          val easeOut = 1f - (1f - progress) * (1f - progress)
          animRotation = clip.rotation + (1f - easeOut) * -360f
          animScale = 0.55f + 0.45f * easeOut
          animAlpha = (0.3f + 0.7f * progress).coerceIn(0f, 1f)
        }
        "flip in", "flip_in" -> {
          val easeOut = 1f - (1f - progress) * (1f - progress)
          rot3DY = (1f - easeOut) * -90f
          animScale = 0.7f + 0.3f * easeOut
          animAlpha = (0.3f + 0.7f * progress).coerceIn(0f, 1f)
        }
        "3d flip in", "3d_flip_in" -> {
          val easeOut = 1f - (1f - progress) * (1f - progress)
          rot3DY = (1f - easeOut) * -90f
          depth3D = max(depth3D, 12f)
          animScale = 0.7f + 0.3f * easeOut
          animAlpha = (0.3f + 0.7f * progress).coerceIn(0f, 1f)
        }
        "blur in", "blur_in" -> {
          val easeOut = 1f - (1f - progress) * (1f - progress)
          animBlurPx = (1f - easeOut) * 14f
          animAlpha = progress.coerceIn(0f, 1f)
        }
        "motion blur in", "motion_blur_in" -> {
          val easeOut = 1f - (1f - progress) * (1f - progress)
          animPosX = clip.posX - (1f - easeOut) * 0.38f
          animBlurPx = (1f - easeOut) * 10f
          animAlpha = (0.15f + 0.85f * progress).coerceIn(0f, 1f)
        }
        "shrink to normal", "shrink_to_normal" -> {
          val easeOut = 1f - (1f - progress) * (1f - progress)
          animScale = 2.1f - 1.1f * easeOut
          animAlpha = (0.3f + 0.7f * progress).coerceIn(0f, 1f)
        }
        "word stagger in", "word_stagger_in" -> {
          val staggerWords = clip.text.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
          // Multi-word text staggers word by word; a single word (e.g. the ABCD gallery
          // specimen) staggers glyph by glyph so the stagger stays visible either way.
          val units: List<String> = if (staggerWords.size > 1) staggerWords
          else clip.text.map { it.toString() }.filter { it.isNotBlank() }
          if (units.size > 1) {
            val eased = 1f - (1f - progress) * (1f - progress)
            val shown = (units.size * eased).toInt().coerceIn(1, units.size)
            visibleText = if (staggerWords.size > 1) units.take(shown).joinToString(" ")
              else units.take(shown).joinToString("")
            // The unit landing right now pops slightly as it arrives.
            val arrive = (units.size * eased) % 1f
            animScale = 1f + 0.12f * sin(arrive * PI.toFloat()).coerceIn(0f, 1f) * (1f - eased * 0.4f)
          }
          animAlpha = (0.4f + 0.6f * progress).coerceIn(0f, 1f)
        }
        "mask reveal in", "mask_reveal_in" -> {
          val easeOut = 1f - (1f - progress) * (1f - progress)
          val totalChars = clip.text.length
          val charCount = maxOf(1, (totalChars * easeOut).toInt().coerceIn(0, totalChars))
          visibleText = clip.text.take(charCount)
          animAlpha = (0.5f + 0.5f * easeOut).coerceIn(0f, 1f)
        }
        // --- Second-wave Animate gallery presets (Festive Galaxy .. Projection Slam). ---
        // Every branch is a deterministic function of (progress, relTime) that settles to the
        // exact rest state at progress == 1 (full text, alpha 1, blur 0, scale 1) - the same
        // contract the gallery thumbnails, the preview and the exporter all evaluate through.
        "festive galaxy" -> {
          val easeOut = 1f - (1f - progress) * (1f - progress)
          val rem = 1f - progress
          animScale = (0.55f + 0.45f * easeOut) * (if (progress < 1f) 1f + 0.04f * sin(relTime / 90f * PI.toFloat()) * rem else 1f)
          animRotation = clip.rotation + (1f - easeOut) * -200f
          animPosX = clip.posX + (1f - easeOut) * 0.10f
          animPosY = clip.posY - (1f - easeOut) * 0.12f
          animAlpha = (0.25f + 0.75f * easeOut).coerceIn(0f, 1f)
          animBlurPx = rem * 6f
        }
        "beam cursor" -> {
          val totalChars = clip.text.length
          val charCount = maxOf(1, (totalChars * (1f - (1f - progress) * (1f - progress))).toInt().coerceIn(0, totalChars))
          visibleText = if (progress < 1f && charCount < totalChars) {
            clip.text.take(charCount) + if ((relTime / 130L) % 2 == 0L) "▍" else ""
          } else {
            clip.text
          }
          animAlpha = (0.35f + 0.65f * progress).coerceIn(0f, 1f)
          animScale = if (progress < 1f) 1f + 0.02f * sin(relTime / 60f * PI.toFloat()) else 1f
        }
        "ghost meeting" -> {
          val easeOut = 1f - (1f - progress) * (1f - progress)
          val rem = 1f - progress
          val sway = if (progress < 1f) sin(relTime / 160f * PI.toFloat()) * 0.015f * rem else 0f
          animPosY = clip.posY - (1f - easeOut) * 0.10f + sway
          animPosX = clip.posX + (if (progress < 1f) cos(relTime / 210f * PI.toFloat()) * 0.010f * rem else 0f)
          animAlpha = (progress * progress).coerceIn(0f, 1f)
          animBlurPx = rem * 9f
          animScale = 0.92f + 0.08f * easeOut
        }
        "jelly wave" -> {
          val wobble = if (progress < 1f) sin(progress * PI.toFloat() * 3f) * exp(-progress * 2.2f) else 0f
          animScale = (0.7f + 0.3f * progress.coerceIn(0f, 1f)) * (1f + 0.16f * wobble)
          animRotation = clip.rotation + wobble * 7f
          animPosY = clip.posY + wobble * 0.02f
          animAlpha = (0.4f + 0.6f * progress).coerceIn(0f, 1f)
        }
        "melodic wave" -> {
          val easeOut = 1f - (1f - progress) * (1f - progress)
          val rem = 1f - progress
          val beat = if (progress < 1f) sin(relTime / 140f * PI.toFloat()) else 0f
          animPosY = clip.posY - (1f - easeOut) * 0.16f + beat * 0.012f * rem
          animScale = (0.8f + 0.2f * easeOut) * (1f + (if (progress < 1f) 0.03f * beat * rem else 0f))
          animAlpha = (0.3f + 0.7f * easeOut).coerceIn(0f, 1f)
        }
        "snowing in" -> {
          val easeOut = 1f - (1f - progress) * (1f - progress)
          val rem = 1f - progress
          animPosY = clip.posY - (1f - easeOut) * 0.30f
          animPosX = clip.posX + (if (progress < 1f) sin(relTime / 180f * PI.toFloat()) * 0.035f * rem else 0f)
          animRotation = clip.rotation + (if (progress < 1f) sin(relTime / 150f * PI.toFloat()) * 8f * rem else 0f)
          animAlpha = (0.25f + 0.75f * progress).coerceIn(0f, 1f)
        }
        "glow wipe" -> {
          val easeOut = 1f - (1f - progress) * (1f - progress)
          val totalChars = clip.text.length
          val charCount = maxOf(1, (totalChars * easeOut).toInt().coerceIn(0, totalChars))
          visibleText = clip.text.take(charCount)
          animAlpha = (0.55f + 0.45f * easeOut).coerceIn(0f, 1f)
          animScale = if (progress < 1f) 1f + 0.05f * sin(progress * PI.toFloat()) * (1f - progress) else 1f
        }
        "pop-up line" -> {
          val rise = 1f - (1f - progress) * (1f - progress)
          animPosY = clip.posY + (1f - rise) * 0.20f
          animScale = if (progress < 0.6f) {
            0.75f + (progress / 0.6f) * 0.30f
          } else {
            1.05f - ((progress - 0.6f) / 0.4f) * 0.05f
          }
          animAlpha = (0.35f + 0.65f * progress).coerceIn(0f, 1f)
        }
        "wispy silk" -> {
          val easeOut = 1f - (1f - progress) * (1f - progress)
          val rem = 1f - progress
          animPosX = clip.posX - (1f - easeOut) * 0.18f
          animBlurPx = rem * 12f
          animAlpha = (progress * progress).coerceIn(0f, 1f)
          animScale = 0.94f + 0.06f * easeOut
          animRotation = clip.rotation + (if (progress < 1f) sin(relTime / 240f * PI.toFloat()) * 3f * rem else 0f)
        }
        "dissolving glitch" -> {
          if (progress < 1f) {
            val totalChars = clip.text.length
            val eased = 1f - (1f - progress) * (1f - progress)
            val charCount = maxOf(1, (totalChars * eased).toInt().coerceIn(0, totalChars))
            visibleText = clip.text.take(charCount)
            val rem = 1f - progress
            val step = ((relTime / 60L) % 3L).toInt()
            if (step != 0) {
              animPosX += sin(relTime / 33f) * 0.018f * rem
              animPosY += cos(relTime / 27f) * 0.010f * rem
            }
            val flicker = if ((relTime / 90L) % 4L == 0L) 0.6f else 1f
            animAlpha = ((0.35f + 0.65f * progress) * flicker).coerceIn(0f, 1f)
          } else {
            animAlpha = 1f
          }
        }
        "ghost catcher" -> {
          val easeOut = 1f - (1f - progress) * (1f - progress)
          val rem = 1f - progress
          animScale = 1.65f - 0.65f * easeOut
          animBlurPx = rem * 8f
          animAlpha = (progress * progress).coerceIn(0f, 1f)
          animPosY = clip.posY + (1f - easeOut) * 0.05f
          animRotation = clip.rotation + (if (progress < 1f) sin(relTime / 190f * PI.toFloat()) * 5f * rem else 0f)
        }
        "glitch merge" -> {
          if (progress < 1f) {
            val easeOut = 1f - (1f - progress) * (1f - progress)
            val rem = 1f - progress
            val side = if ((relTime / 100L) % 2L == 0L) 1f else -1f
            animPosX = clip.posX + (1f - easeOut) * 0.14f * side
            rot3DY = (1f - easeOut) * 35f
            val step = ((relTime / 70L) % 3L).toInt()
            if (step != 0) animPosX += sin(relTime / 29f) * 0.014f * rem
            animAlpha = (0.35f + 0.65f * progress).coerceIn(0f, 1f)
          } else {
            animAlpha = 1f
            rot3DY = 0f
          }
        }
        "particle horizon" -> {
          val easeOut = 1f - (1f - progress) * (1f - progress)
          val rem = 1f - progress
          animPosY = clip.posY + (1f - easeOut) * 0.18f
          animScale = (0.45f + 0.55f * easeOut) * (if (progress < 1f) 1f + 0.025f * sin(relTime / 95f * PI.toFloat()) * rem else 1f)
          animBlurPx = rem * 7f
          animAlpha = (0.3f + 0.7f * easeOut).coerceIn(0f, 1f)
        }
        "projection slam" -> {
          if (progress < 0.55f) {
            val t = progress / 0.55f
            animScale = 2.3f - 1.3f * t
            animAlpha = (0.5f + 0.5f * t).coerceIn(0f, 1f)
            animBlurPx = (1f - t) * 5f
          } else if (progress < 1f) {
            val decay = 1f - (progress - 0.55f) / 0.45f
            animScale = 1f + 0.06f * decay * sin((progress - 0.55f) * PI.toFloat() * 6f)
            animPosX = clip.posX + sin(relTime / 24f) * 0.012f * decay
            animPosY = clip.posY + cos(relTime / 31f) * 0.008f * decay
            animAlpha = 1f
          } else {
            animScale = 1f
            animAlpha = 1f
          }
        }
        "word reveal", "word_reveal", "word rush", "dynamic words", "bounce words" -> {
          val words = clip.text.split(" ")
          if (words.size > 1) {
            val wordCount = (words.size * progress).toInt().coerceIn(1, words.size)
            visibleText = words.take(wordCount).joinToString(" ")
          }
          val bounce = if (progress >= 0.8f) sin((relTime).toFloat() / 150f) * 0.03f else 0f
          animScale = (0.7f + 0.3f * progress) + bounce
          animAlpha = (0.4f + 0.6f * progress).coerceIn(0f, 1f)
        }
        "kinetic burst", "kinetic wave", "energy text", "horizontal rush", "letter explosion", "word cascade", "fast cut text", "dynamic split", "motion stack" -> {
          val t = relTime.toFloat() / 100f
          val pulse = sin(t * 3.5f) * 0.04f
          val shiftX = cos(t * 2.0f) * 0.015f
          animScale = (0.85f + 0.15f * progress) + pulse
          animPosX = clip.posX + shiftX
          animAlpha = (0.4f + 0.6f * progress).coerceIn(0f, 1f)
        }
        "3d pop", "3d zoom", "3d flip", "3d rotate", "3d depth", "3d perspective", "3d spin", "3d impact", "3d floating" -> {
          val t = relTime.toFloat() / 180f
          val depthScale = 0.8f + 0.2f * sin(t * 2f)
          val rotFlip = sin(t * 1.5f) * 12f
          animScale = (0.8f + 0.2f * progress) * depthScale
          animRotation = clip.rotation + rotFlip
          animAlpha = (0.4f + 0.6f * progress).coerceIn(0.4f, 1f)
          rot3DY = sin(t * 1.5f) * 20f
          rot3DX = cos(t * 1.2f) * 10f
          depth3D = max(depth3D, 12f)
        }
        "neon", "neon flicker", "neon_flicker", "neon glow in", "neon_glow_in", "cyber neon", "electric text", "rgb glow", "cyberpunk text", "laser text", "digital glow" -> {
          val flickerCycle = ((relTime / 70L) % 5).toInt()
          animAlpha = if (progress < 0.6f && (flickerCycle == 0 || flickerCycle == 2)) 0.7f else 1.0f
          val subtlePulse = sin(relTime.toFloat() / 120f) * 0.03f
          animScale = 1.0f + subtlePulse
        }
        "glitch", "cyber glitch", "glitch in" -> {
          if (progress < 0.85f) {
            val t = relTime.toFloat() / 35f
            val glitchStep = ((relTime / 75L) % 3).toInt()
            if (glitchStep != 0) {
              animPosX += sin(t * 4.2f) * 0.022f
              animPosY += cos(t * 3.1f) * 0.012f
            }
          }
          animAlpha = (0.4f + 0.6f * progress).coerceIn(0f, 1f)
        }
        "shake", "rumble" -> {
          val t = relTime.toFloat() / 40f
          val decay = (1f - progress * 0.6f).coerceIn(0.2f, 1f)
          animPosX += sin(t * 2.6f) * (0.016f * decay)
          animPosY += cos(t * 3.2f) * (0.016f * decay)
          animRotation += sin(t * 2.1f) * (2.8f * decay)
          animAlpha = 1.0f
        }
        "cinematic", "cinematic reveal", "movie title", "epic entrance", "film credits", "dramatic zoom", "wide letter reveal", "epic gold", "trailer title", "movie opener" -> {
          val easeOut = 1f - (1f - progress) * (1f - progress)
          animAlpha = (0.4f + 0.6f * easeOut).coerceIn(0f, 1f)
          animScale = 0.90f + 0.10f * easeOut
          animPosY = clip.posY + (1f - easeOut) * 0.04f
        }
        "rotate", "rotate in", "rotate_in" -> {
          val easeOut = 1f - (1f - progress) * (1f - progress)
          animRotation = clip.rotation + (1f - easeOut) * -60f
          animScale = 0.7f + 0.3f * easeOut
          animAlpha = (0.3f + 0.7f * progress).coerceIn(0f, 1f)
        }
        else -> {
          animAlpha = 1.0f
          animScale = 1.0f
          visibleText = clip.text
        }
      }
    }

    // 2. Specialized 3D Animations
    val effective3DAnim = if (clip.animation3D != "None") clip.animation3D else ""
    when (effective3DAnim.lowercase().trim()) {
      "3d flip", "flip_3d", "flip" -> {
        val flipProgress = (relTime.toFloat() / 1500f)
        rot3DY = (flipProgress * 360f) % 360f
        depth3D = max(depth3D, 14f)
      }
      "3d spin", "spin_3d", "spin" -> {
        rot3DY = (relTime.toFloat() / 14f) % 360f
        rot3DX = sin(relTime.toFloat() / 300f) * 12f
        depth3D = max(depth3D, 14f)
      }
      "3d tilt", "tilt_3d", "tilt" -> {
        val t = relTime.toFloat() / 250f
        rot3DX = sin(t * 1.4f) * 22f
        rot3DY = cos(t * 1.8f) * 24f
        depth3D = max(depth3D, 16f)
      }
      "3d float", "float_3d", "floating" -> {
        val t = relTime.toFloat() / 320f
        rot3DX = sin(t * 1.1f) * 12f
        rot3DY = cos(t * 1.3f) * 14f
        animPosY += sin(t * 1.8f) * 0.035f
        animScale *= (1.0f + sin(t * 2f) * 0.04f)
        depth3D = max(depth3D, 12f)
      }
      "3d wave", "wave_3d", "wave" -> {
        val t = relTime.toFloat() / 180f
        rot3DX = sin(t * 2.0f) * 16f
        rot3DZ = sin(t * 1.5f) * 8f
        depth3D = max(depth3D, 10f) + sin(t * 2.5f) * 4f
      }
      "3d extrude", "extrude_3d", "extrude" -> {
        val t = relTime.toFloat() / 220f
        val pulse = (0.5f + 0.5f * sin(t * 2f))
        depth3D = (max(depth3D, 10f) * pulse).coerceAtLeast(2f)
        rot3DX = 12f * pulse
        rot3DY = 10f * pulse
      }
    }

    // Resolve words for word-level timing (reuses preResolvedWords / preActiveIdx)
    val resolvedWords = preResolvedWords
    val activeIdx = preActiveIdx

    if (isSingleWordStyle && activeIdx in resolvedWords.indices) {
      val activeWord = resolvedWords[activeIdx]
      visibleText = activeWord.word
      animScale *= com.example.engine.captions.CaptionRenderSyncPolicy.computeSingleWordScaleMultiplier(
        activeWord = activeWord,
        relTimeMs = relTime
      )
    }

    // 3. Exit animation: plays inside the tail [outWindow] of the clip (window already
    // conflict-clamped against the entrance by effectiveInOutWindows). Legacy stored
    // values ("Fade Out", "Zoom Out", "Slide Up", "Pop", ...) keep resolving through the
    // contains() fallbacks, new Animate-gallery keys match exactly.
    if (hasExit && clip.durationMs > 0L) {
      val remaining = (clip.durationMs - relTime).coerceAtLeast(0L)
      if (remaining < outWindow) {
        val p = (1f - remaining.toFloat() / outWindow.coerceAtLeast(1L)).coerceIn(0f, 1f)
        val out = clip.animationOut.lowercase().trim()
        val fadeK = 1f - p
        when {
          out == "up out" || out.contains("slide up") -> {
            animPosY -= p * 0.18f
            animAlpha *= fadeK
          }
          out == "down out" || out.contains("slide down") -> {
            animPosY += p * 0.18f
            animAlpha *= fadeK
          }
          out.contains("slide left") -> {
            animPosX -= p * 0.22f
            animAlpha *= fadeK
          }
          out.contains("slide right") -> {
            animPosX += p * 0.22f
            animAlpha *= fadeK
          }
          out == "pop out" || out.contains("pop") -> {
            animScale *= 1f + 0.15f * p
            animAlpha *= fadeK
          }
          out.contains("zoom") -> {
            animScale *= 1f - 0.45f * p
            animAlpha *= fadeK
          }
          out == "bounce out" -> {
            val spring = (1f + 0.22f * sin(p * PI.toFloat() * 2f) * (1f - p)).coerceAtLeast(0.05f)
            animScale *= spring
            animRotation += sin(p * PI.toFloat() * 2f) * 6f * (1f - p)
            animAlpha *= 1f - p * p
          }
          out == "spin out" -> {
            animRotation += p * 360f
            animScale *= (1f - 0.6f * p).coerceAtLeast(0.02f)
            animAlpha *= fadeK
          }
          out == "flip out" -> {
            rot3DY += p * 90f
            animScale *= (1f - 0.4f * p).coerceAtLeast(0.02f)
            animAlpha *= fadeK
          }
          out == "typewriter out" || out == "mask wipe out" -> {
            val keep = (visibleText.length * (1f - p)).toInt().coerceAtLeast(0)
            visibleText = visibleText.take(keep)
            animAlpha *= 1f - p * p * 0.4f
          }
          out == "word stagger out" -> {
            val outWords = visibleText.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
            if (outWords.size > 1) {
              val keep = (outWords.size * (1f - p)).toInt().coerceIn(1, outWords.size)
              visibleText = outWords.take(keep).joinToString(" ")
            } else {
              // Single word / specimen text: wipe glyphs out one by one.
              val keep = (visibleText.length * (1f - p)).toInt().coerceIn(1, visibleText.length)
              visibleText = visibleText.take(keep)
            }
            animAlpha *= 1f - p * p * 0.35f
          }
          out == "blur out" -> {
            animBlurPx += p * 12f
            animAlpha *= fadeK
          }
          out == "shrink out" -> {
            animScale *= (1f - 0.95f * p).coerceAtLeast(0.02f)
            animAlpha *= 1f - p * p
          }
          out == "glitch out" -> {
            val step = ((relTime / 60L) % 3L).toInt()
            if (step != 0) {
              animPosX += sin(p * 22f) * 0.03f
              animPosY += cos(p * 17f) * 0.02f
            }
            animAlpha *= fadeK * if (step == 2) 0.55f else 1f
          }
          out == "elastic out" -> {
            val spring = (1f + 0.3f * sin(p * PI.toFloat() * 2.5f) * (1f - p)).coerceAtLeast(0.02f)
            animScale *= spring
            animAlpha *= 1f - p * p
          }
          out == "rotate out" -> {
            animRotation += p * 120f
            animScale *= (1f - 0.5f * p).coerceAtLeast(0.02f)
            animAlpha *= fadeK
          }
          out == "neon flicker out" -> {
            val flickOn = ((relTime / 90L) % 2L) == 0L || p > 0.8f
            animAlpha *= if (flickOn) fadeK else 0.25f * fadeK
          }
          out == "motion blur out" -> {
            animPosX += p * 0.34f
            animBlurPx += p * 10f
            animAlpha *= fadeK
          }
          out.contains("fade") -> animAlpha *= fadeK
          else -> animAlpha *= fadeK
        }
      }
    }

    return EvaluatedTextState(
      visibleText = visibleText,
      posX = animPosX,
      posY = animPosY,
      scale = clip.scale * animScale,
      rotation = animRotation,
      opacity = (clip.opacity * animAlpha).coerceIn(0f, 1f),
      rot3DX = rot3DX,
      rot3DY = rot3DY,
      rot3DZ = rot3DZ,
      depth3D = depth3D,
      activeWordIndex = activeIdx,
      words = resolvedWords,
      animatorTimeMs = relTime,
      blurPx = animBlurPx.coerceAtLeast(0f)
    )
  }

  /**
   * Effective entrance/exit windows (ms) for a text animation, applied identically by preview,
   * the Animate-gallery thumbnails and the export renderer so all three stay in sync:
   *  - neither window may exceed the text clip duration,
   *  - when entrance + exit cannot both fit (short clip), both windows are scaled down
   *    together so the entry finishes before the exit starts (no phase conflicts),
   *  - pure function -> deterministic for the same clip.
   */
  fun effectiveInOutWindows(requestedMs: Long, clipDurMs: Long, hasEntrance: Boolean, hasExit: Boolean): Pair<Long, Long> {
    val dur = clipDurMs.coerceAtLeast(1L)
    val requested = requestedMs.coerceIn(100L, dur)
    return if (hasEntrance && hasExit && requested * 2L > dur) {
      val each = (dur / 2L).coerceAtLeast(1L)
      Pair(each, each)
    } else {
      Pair(requested, requested)
    }
  }

  fun draw(
    canvas: Canvas,
    clip: TextClip,
    currentPosMs: Long,
    width: Int,
    height: Int,
    context: Context
  ) {
    if (width <= 0 || height <= 0 || clip.opacity <= 0f) return
    val state = evaluateAnimation(clip, currentPosMs)
    drawInternal(canvas, clip, state, width, height, context)
  }

  fun drawTemplatePreview(
    canvas: Canvas,
    clip: TextClip,
    previewLoopMs: Long,
    width: Int,
    height: Int,
    context: Context,
    overridePosY: Float? = null,
    speedMultiplier: Float = 1.0f,
    previewText: String? = null,
    previewFontSizeMultiplier: Float = 1.0f
  ) {
    if (width <= 0 || height <= 0 || clip.opacity <= 0f) return
    val scaledMs = (previewLoopMs * speedMultiplier).toLong()
    val totalLoopDur = 2400L
    val loopTime = (scaledMs % totalLoopDur).coerceAtLeast(0L)
    // A thumbnail label is a rendering override only. Never write it back to the saved
    // template clip: applying that clip must retain its original text behavior.
    val previewClip = previewText?.takeIf { it.isNotEmpty() }?.let { clip.copy(text = it) } ?: clip
    val requestedPreviewFontSp = previewFillFontSizeSp(
      width = width,
      height = height,
      clip = previewClip,
      fontSizeMultiplier = previewFontSizeMultiplier
    )
    val previewFontSp = if (previewText?.isNotEmpty() == true) {
      fitPreviewTextToThumbnail(
        width = width,
        height = height,
        clip = previewClip,
        context = context,
        requestedFontSp = requestedPreviewFontSp
      )
    } else {
      requestedPreviewFontSp
    }
    val effectiveClip = if (overridePosY != null) {
      previewClip.copy(posX = 0f, posY = overridePosY, fontSizeSp = previewFontSp)
    } else {
      previewClip.copy(posX = 0f, posY = 0f, fontSizeSp = previewFontSp)
    }
    val state = evaluateAnimation(effectiveClip, loopTime)
    val loopFadeAlpha = if (loopTime > 2050L) {
      (1f - (loopTime - 2050L).toFloat() / 350f).coerceIn(0f, 1f)
    } else 1f
    val finalState = state.copy(opacity = state.opacity * loopFadeAlpha)
    drawInternal(canvas, effectiveClip, finalState, width, height, context)
  }

  /**
   * Thumbnail cards are ~1/4 of the editor width. The canvas scaler is `width / 360`,
   * so a 28sp title becomes a few pixels tall. Size the preview glyph to fill the card
   * so live-animate 2D/3D text stays readable. [fontSizeMultiplier] is an optional
   * thumbnail-only boost; the default preserves the original fitting behavior.
   */
  fun previewFillFontSizeSp(
    width: Int,
    height: Int,
    clip: TextClip,
    fontSizeMultiplier: Float = 1.0f
  ): Float {
    val w = width.coerceAtLeast(1).toFloat()
    val h = height.coerceAtLeast(1).toFloat()
    val pad = if (clip.is3D) 0.68f else 0.78f
    val usableW = w * pad
    val usableH = h * pad
    val lines = clip.text.split('\n')
    val longest = lines.maxOf { it.length }.coerceAtLeast(1)
    val lineCount = lines.size.coerceAtLeast(1)
    val widthPerEm = longest * 0.70f
    val heightPerEm = lineCount * 1.20f
    val targetPx = minOf(usableW / widthPerEm, usableH / heightPerEm)
    val scaleFactor = w / 360f
    val multiplier = fontSizeMultiplier.takeIf {
      it > 0f && !it.isNaN() && !it.isInfinite()
    } ?: 1.0f
    return (targetPx * multiplier / scaleFactor.coerceAtLeast(0.05f)).coerceIn(52f, 240f)
  }

  /**
   * Fits a thumbnail-only label using the same typeface and metrics as the real renderer.
   * StaticLayout adds 16 px to the measured line width, so that space is reserved here too.
   * This path is used only when a preview label is supplied; ordinary template previews
   * keep the original [previewFillFontSizeSp] calculation unchanged.
   */
  internal fun fitPreviewTextToThumbnail(
    width: Int,
    height: Int,
    clip: TextClip,
    context: Context,
    requestedFontSp: Float
  ): Float {
    val scaleFactor = width.coerceAtLeast(1) / 360f
    // Use nearly the whole card, while the layout's own 16 px padding supplies the glyph
    // margin. The height allowance leaves room for the existing shadow/glow passes.
    val maxWidth = width * 0.96f
    val maxHeight = height * 0.90f
    val typeface = FontManager.loadTypeface(
      context = context,
      fontFamily = clip.fontFamily,
      customFontPath = clip.customFontPath,
      fontWeight = if (clip.subtitleStyle.equals("Bold", true)) 900 else clip.fontWeight,
      isItalic = clip.isItalic
    )
    val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
      this.typeface = typeface
      letterSpacing = clip.letterSpacing / 10f
    }
    val rawText = if (clip.isAllCaps) clip.text.uppercase() else clip.text
    val lines = rawText.split('\n')
    val availableGlyphWidth = (maxWidth - 16f).coerceAtLeast(1f)
    var fittedSp = requestedFontSp.coerceAtLeast(1f)

    // Two passes also handle letter spacing and the fixed layout padding without
    // accumulating a second, unrelated text layout in the normal render path.
    for (iteration in 0 until 2) {
      paint.textSize = (fittedSp * scaleFactor).coerceAtLeast(1f)
      val textWidth = lines.maxOf { paint.measureText(it) }.coerceAtLeast(1f)
      val widthScale = if (textWidth > availableGlyphWidth) {
        availableGlyphWidth / textWidth
      } else {
        1f
      }
      val metrics = paint.fontMetrics
      val lineHeight = ((metrics.bottom - metrics.top) * clip.lineSpacing).coerceAtLeast(1f)
      val textHeight = lineHeight * lines.size
      val heightScale = if (textHeight > maxHeight) maxHeight / textHeight else 1f
      val fitScale = minOf(1f, widthScale, heightScale).coerceAtLeast(0.01f)
      if (fitScale >= 0.999f) break
      fittedSp *= fitScale
    }
    return fittedSp.coerceIn(1f, 240f)
  }

  /**
   * Live thumbnail loop for the Text Tools -> Animate gallery. The synthetic clip spans the
   * whole loop window, so the entrance preset plays at the loop start and the exit preset
   * plays inside the loop tail - exactly the phases the real clip will play on the timeline.
   * No forced end-fade: the exit preset (or the loop wrap) owns the disappearance.
   */
  fun drawAnimatePreview(
    canvas: Canvas,
    clip: TextClip,
    loopMs: Long,
    totalLoopMs: Long,
    width: Int,
    height: Int,
    context: Context
  ) {
    if (width <= 0 || height <= 0 || clip.opacity <= 0f) return
    val loop = totalLoopMs.coerceAtLeast(400L)
    val loopTime = (loopMs % loop).coerceAtLeast(0L)
    val previewFontSp = previewFillFontSizeSp(width, height, clip)
    val effectiveClip = clip.copy(posX = 0f, posY = 0f, fontSizeSp = previewFontSp, durationMs = loop)
    val state = evaluateAnimation(effectiveClip, loopTime)
    drawInternal(canvas, effectiveClip, state, width, height, context)
  }

  private fun shadedColor(base: Int, shade: Float, alpha: Float): Int = Color.argb(
    (alpha * 255).toInt().coerceIn(0, 255),
    (Color.red(base) * shade).toInt().coerceIn(0, 255),
    (Color.green(base) * shade).toInt().coerceIn(0, 255),
    (Color.blue(base) * shade).toInt().coerceIn(0, 255)
  )

  private fun drawLayoutText(canvas: Canvas, layout: Layout, plan: AnimatedTextPainter.Plan?) {
    if (plan == null) layout.draw(canvas) else AnimatedTextPainter.draw(canvas, layout, plan)
  }

  private fun drawInternal(
    canvas: Canvas,
    clip: TextClip,
    state: EvaluatedTextState,
    width: Int,
    height: Int,
    context: Context
  ) {
    var rawText = if (clip.isAllCaps) state.visibleText.uppercase() else state.visibleText
    if (clip.isHidden || state.opacity <= 0f || rawText.isEmpty()) return

    // 1. Multi-Language Unicode Script Detection & Normalization
    val containsUrdu = rawText.any {
      it in '\u0600'..'\u06FF' || it in '\u0750'..'\u077F' ||
          it in '\u08A0'..'\u08FF' || it in '\uFB50'..'\uFDFF' || it in '\uFE70'..'\uFEFF'
    }

    val containsHindi = rawText.any {
      it in '\u0900'..'\u097F' || it in '\uA8E0'..'\uA8FF'
    }

    val containsChinese = rawText.any {
      it in '\u4E00'..'\u9FFF' || it in '\u3400'..'\u4DBF' ||
          it in '\u3000'..'\u303F' || it in '\uF900'..'\uFAFF'
    }

    // NFC Canonical composition normalization fixes broken Devanagari matras and Arabic ligatures
    if (containsHindi || containsUrdu) {
      rawText = Normalizer.normalize(rawText, Normalizer.Form.NFC)
    }

    // 2. Reference scaling base (360 width standard)
    val scaleFactor = width.toFloat() / 360f
    val baseFontSize = clip.fontSizeSp * scaleFactor * state.scale

    val typeface = FontManager.loadTypeface(
      context = context,
      fontFamily = clip.fontFamily,
      customFontPath = clip.customFontPath,
      fontWeight = if (clip.subtitleStyle.equals("Bold", true)) 900 else clip.fontWeight,
      isItalic = clip.isItalic
    )

    val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
      this.typeface = typeface
      this.textSize = baseFontSize
      this.letterSpacing = if (containsUrdu) 0f else clip.letterSpacing / 10f
      this.color = clip.textColor.toInt()
      this.alpha = (state.opacity * 255).toInt().coerceIn(0, 255)
      this.isUnderlineText = clip.isUnderline
    }

    // Alignment setup: in RTL Urdu, default alignment aligns appropriately
    val layoutAlignment = when (clip.alignment.lowercase()) {
      "left" -> if (containsUrdu) Layout.Alignment.ALIGN_OPPOSITE else Layout.Alignment.ALIGN_NORMAL
      "right" -> if (containsUrdu) Layout.Alignment.ALIGN_NORMAL else Layout.Alignment.ALIGN_OPPOSITE
      else -> Layout.Alignment.ALIGN_CENTER
    }

    val centerX = (width / 2f) + (state.posX * width / 2f)
    val centerY = (height / 2f) + (state.posY * height / 2f)

    canvas.save()

    // 3. GPU 3D Perspective Projection via Android Graphics Camera
    val has3DRot = state.rot3DX != 0f || state.rot3DY != 0f || state.rot3DZ != 0f
    if (has3DRot) {
      val camera = Camera()
      val matrix = Matrix()
      camera.save()
      camera.rotateX(state.rot3DX)
      camera.rotateY(state.rot3DY)
      camera.rotateZ(state.rot3DZ)
      camera.getMatrix(matrix)
      camera.restore()
      matrix.preTranslate(-centerX, -centerY)
      matrix.postTranslate(centerX, centerY)
      canvas.concat(matrix)
    }

    canvas.translate(centerX, centerY)
    canvas.rotate(state.rotation)
    canvas.scale(state.scale, state.scale)

    // Compute line spacing and metrics
    val effectiveLineSpacing = when {
      containsUrdu -> maxOf(clip.lineSpacing, 1.35f)
      containsHindi -> maxOf(clip.lineSpacing, 1.25f)
      else -> clip.lineSpacing
    }

    // Max line width calculation for StaticLayout
    val lines = rawText.split("\n")
    var maxLineWidth = 0f
    lines.forEach { line ->
      val w = paint.measureText(line)
      if (w > maxLineWidth) maxLineWidth = w
    }
    // Safe minimum width for bounds
    val layoutWidth = max(maxLineWidth.toInt() + 16, 32)

    val subStyleLower = clip.subtitleStyle.lowercase().trim()
    val wordRanges: List<IntRange> = if (
      state.activeWordIndex >= 0 &&
      (subStyleLower == "highlightword" || subStyleLower == "karaoke" || subStyleLower == "wordbox")
    ) {
      val ranges = ArrayList<IntRange>()
      var idx = 0
      while (idx < rawText.length) {
        while (idx < rawText.length && rawText[idx].isWhitespace()) idx++
        val start = idx
        while (idx < rawText.length && !rawText[idx].isWhitespace()) idx++
        if (idx > start) ranges += start until idx
      }
      ranges
    } else {
      emptyList()
    }

    var allowFillHighlight = false
    val highlightArgb: Int = run {
      val base = clip.highlightColor.toInt()
      val alphaScaled = (state.opacity * (Color.alpha(base) / 255f).coerceAtLeast(0.85f) * 255f)
        .toInt()
        .coerceIn(0, 255)
      Color.argb(alphaScaled, Color.red(base), Color.green(base), Color.blue(base))
    }

    val layoutText: CharSequence = if (
      state.activeWordIndex in wordRanges.indices &&
      (subStyleLower == "highlightword" || subStyleLower == "karaoke")
    ) {
      val activeSpanRange = wordRanges[state.activeWordIndex]
      val spanStart = if (subStyleLower == "karaoke") 0 else activeSpanRange.first
      val spanEndExclusive = (activeSpanRange.last + 1).coerceIn(spanStart, rawText.length)
      if (spanEndExclusive > spanStart) {
        SpannableString(rawText).apply {
          setSpan(
            object : CharacterStyle() {
              override fun updateDrawState(tp: TextPaint) {
                if (allowFillHighlight) {
                  tp.shader = null
                  tp.color = highlightArgb
                }
              }
            },
            spanStart,
            spanEndExclusive,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
          )
        }
      } else {
        rawText
      }
    } else {
      rawText
    }

    // Create StaticLayout for flawless BiDi Unicode script rendering
    val textDir = if (containsUrdu) TextDirectionHeuristics.ANYRTL_LTR else TextDirectionHeuristics.FIRSTSTRONG_LTR
    val layout = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
      val builder = StaticLayout.Builder.obtain(layoutText, 0, layoutText.length, paint, layoutWidth)
        .setAlignment(layoutAlignment)
        .setTextDirection(textDir)
        .setLineSpacing(0f, effectiveLineSpacing)
        .setIncludePad(true)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && containsChinese) {
        builder.setBreakStrategy(android.graphics.text.LineBreaker.BREAK_STRATEGY_HIGH_QUALITY)
      }
      builder.build()
    } else {
      @Suppress("DEPRECATION")
      StaticLayout(layoutText, paint, layoutWidth, layoutAlignment, effectiveLineSpacing, 0f, true)
    }

    val totalTextWidth = layout.width.toFloat()
    val totalTextHeight = layout.height.toFloat()

    // Per-character text animators (null when the clip has none, so the normal path is unchanged)
    val animatedPlan = if (state.animatorTimeMs >= 0L) {
      AnimatedTextPainter.plan(rawText, layout, clip, state.animatorTimeMs)
    } else null

    val padX = clip.bgPadding * scaleFactor
    val padY = (clip.bgPadding * 0.7f) * scaleFactor

    val bgLeft = -totalTextWidth / 2f - padX
    val bgTop = -totalTextHeight / 2f - padY
    val bgRight = totalTextWidth / 2f + padX
    val bgBottom = totalTextHeight / 2f + padY

    // 4. Draw Background Box if configured
    if (clip.hasBackground || clip.subtitleStyle.equals("Bold", true)) {
      val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (clip.hasBackground) clip.backgroundColor.toInt() else 0xCC000000.toInt()
        val bgAlpha = (state.opacity * (Color.alpha(color) / 255f) * 255).toInt().coerceIn(0, 255)
        alpha = bgAlpha
      }
      val cornerRad = when {
        clip.backgroundShape.equals("Pill", true) -> (bgBottom - bgTop) / 2f
        clip.backgroundShape.equals("Rectangle", true) -> 0f
        clip.backgroundShape.equals("Square", true) -> 4f * scaleFactor
        else -> clip.cornerRadius * scaleFactor
      }
      canvas.drawRoundRect(RectF(bgLeft, bgTop, bgRight, bgBottom), cornerRad, cornerRad, bgPaint)
    }

    // 4.1 WordBox active-word pill highlight behind the spoken word
    if (subStyleLower == "wordbox" && state.activeWordIndex in wordRanges.indices) {
      val activeRange = wordRanges[state.activeWordIndex]
      val sOff = activeRange.first.coerceIn(0, layoutText.length)
      val eOff = (activeRange.last + 1).coerceIn(sOff, layoutText.length)
      if (eOff > sOff) {
        val lineIdx = layout.getLineForOffset(sOff)
        val x0 = layout.getPrimaryHorizontal(sOff)
        val x1 = layout.getPrimaryHorizontal(eOff)
        val wordLeft = -totalTextWidth / 2f + minOf(x0, x1) - 6f * scaleFactor
        val wordRight = -totalTextWidth / 2f + maxOf(x0, x1) + 6f * scaleFactor
        val wordTop = -totalTextHeight / 2f + layout.getLineTop(lineIdx) + 1f * scaleFactor
        val wordBottom = -totalTextHeight / 2f + layout.getLineBottom(lineIdx) - 1f * scaleFactor
        if (wordRight > wordLeft && wordBottom > wordTop) {
          val wbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = highlightArgb
          }
          val wbRad = 6f * scaleFactor
          canvas.drawRoundRect(RectF(wordLeft, wordTop, wordRight, wordBottom), wbRad, wbRad, wbPaint)
        }
      }
    }

    // 4.2 Animation blur (Blur In / Blur Out / Motion Blur presets). Applied to every glyph
    // pass below (3D extrusion, effects, stroke, glow, fill) so the whole text softens;
    // the background box above stays sharp. Paint is local to this call, so clearing it at
    // the end is enough - no cross-frame state.
    if (state.blurPx > 0.05f) {
      paint.maskFilter = BlurMaskFilter(state.blurPx * scaleFactor, BlurMaskFilter.Blur.NORMAL)
    }

    val textDrawX = -totalTextWidth / 2f
    val textDrawY = -totalTextHeight / 2f

    // 4.5 Brush & Paint template styles: procedural swash art + masked reveal.
    // These styles own the whole frame (swash art + text + accents), so they bypass
    // the standard 3D / effect / stroke / fill passes below and restore the canvas
    // transform the same way the normal exit does.
    if (BrushTextPainter.isBrushStyle(clip.effectStyle)) {
      BrushTextPainter.drawBrushStyle(
        canvas = canvas,
        clip = clip,
        state = state,
        layout = layout,
        textDrawX = textDrawX,
        textDrawY = textDrawY,
        textW = totalTextWidth,
        textH = totalTextHeight,
        scaleFactor = scaleFactor
      )
      canvas.restore()
      return
    }

    // 4.6 Professional text effect styles (Text Tools -> Effects gallery: fire, neon,
    // metal, material and glitch presets). Like the brush styles above, these own the
    // whole glyph render (fill, contours, glows, drips, ...), so they bypass the
    // standard 3D / effect / stroke / fill passes and restore the canvas transform the
    // same way. The evaluated opacity/position/rotation/scale still apply - the canvas
    // transform is already set and TextEffectPainter multiplies every colour by opacity.
    if (TextEffectCatalog.isTextEffect(clip.effectStyle)) {
      TextEffectPainter.draw(
        canvas = canvas,
        clip = clip,
        state = state,
        layout = layout,
        paint = paint,
        textDrawX = textDrawX,
        textDrawY = textDrawY,
        textW = totalTextWidth,
        textH = totalTextHeight,
        scaleFactor = scaleFactor
      )
      canvas.restore()
      return
    }

    // 5. 3D Extruded Depth Layers
    val effectiveDepth = state.depth3D
    val animatorDepth = animatedPlan != null && TextAnimatorEngine.uses3D(clip.textAnimators)
    if (clip.is3D || effectiveDepth > 0f || animatorDepth) {
      val rad = Math.toRadians((clip.bevelAngle3D + 45f).toDouble())
      val stepX = (cos(rad) * 1.25f * scaleFactor).toFloat()
      val stepY = (sin(rad) * 1.25f * scaleFactor).toFloat()
      // Clips without the 3D switch only extrude the units an animator gives depth to.
      val baseSteps = if (clip.is3D || effectiveDepth > 0f) effectiveDepth.coerceIn(1f, 30f).toInt() else 0
      val steps = if (animatedPlan != null) AnimatedTextPainter.maxSteps(animatedPlan, baseSteps) else baseSteps

      // NOTE: the StaticLayout is bound to `paint`, so the extrusion pass must mutate `paint`
      // itself (a copied paint is never used by layout.draw) and restore it afterwards.
      val base3DColor = if (clip.color3D != 0L) clip.color3D.toInt() else 0xFF1E293B.toInt()
      val savedColor = paint.color
      val savedAlpha = paint.alpha
      val savedStyle = paint.style
      val savedStrokeW = paint.strokeWidth
      val savedJoin = paint.strokeJoin
      val savedCap = paint.strokeCap
      val savedShader = paint.shader

      paint.shader = null
      // Bevel radius: stroking each slice with a round join softens the extruded edges.
      val bevelPx = (clip.bevelRadius3D * scaleFactor).coerceIn(0f, 40f)
      if (bevelPx > 0f) {
        paint.style = Paint.Style.FILL_AND_STROKE
        paint.strokeWidth = bevelPx * 2f
        paint.strokeJoin = Paint.Join.ROUND
        paint.strokeCap = Paint.Cap.ROUND
      } else {
        paint.style = Paint.Style.FILL
      }
      val extrusionAlpha = Text3DStyling.extrusionAlpha(clip)

      for (d in steps downTo 1) {
        if (animatedPlan == null) {
          val shade = Text3DStyling.sliceShade(clip, d, steps, rad)
          paint.color = shadedColor(base3DColor, shade, state.opacity * extrusionAlpha)
          canvas.save()
          canvas.translate(textDrawX + (d * stepX), textDrawY + (d * stepY))
          drawLayoutText(canvas, layout, null)
          canvas.restore()
        } else {
          val slice = AnimatedTextPainter.Slice(d, baseSteps, stepX, stepY) { fx ->
            // Per-unit light shift: each unit sees the key light from its own azimuth.
            val shade = Text3DStyling.sliceShade(clip, d, steps, rad, fx.lightShiftDeg)
            shadedColor(base3DColor, shade, state.opacity * extrusionAlpha)
          }
          canvas.save()
          canvas.translate(textDrawX, textDrawY)
          AnimatedTextPainter.draw(canvas, layout, animatedPlan, slice)
          canvas.restore()
        }
      }

      paint.style = savedStyle
      paint.strokeWidth = savedStrokeW
      paint.strokeJoin = savedJoin
      paint.strokeCap = savedCap
      paint.shader = savedShader
      paint.color = savedColor
      paint.alpha = savedAlpha
    }

    // 6. Special Effects (Glitch, Neon, Chrome, Fire, Rainbow, Holographic, Gold, Comic)
    when (clip.effectStyle.lowercase().trim()) {
      "glitch" -> {
        val glitchOff = 3.5f * scaleFactor
        // Cyan pass
        paint.color = 0xFF00FFFF.toInt()
        paint.alpha = (state.opacity * 200).toInt()
        canvas.save()
        canvas.translate(textDrawX - glitchOff, textDrawY)
        drawLayoutText(canvas, layout, animatedPlan)
        canvas.restore()

        // Red pass
        paint.color = 0xFFFF0055.toInt()
        paint.alpha = (state.opacity * 200).toInt()
        canvas.save()
        canvas.translate(textDrawX + glitchOff, textDrawY)
        drawLayoutText(canvas, layout, animatedPlan)
        canvas.restore()

        // Main text pass
        paint.color = clip.textColor.toInt()
        paint.alpha = (state.opacity * 255).toInt()
      }

      "neon" -> {
        val neonGlowColor = if (clip.hasGlow) clip.glowColor.toInt() else 0xFF00E5FF.toInt()
        val glowLayers = listOf(20f * scaleFactor, 12f * scaleFactor, 6f * scaleFactor)
        glowLayers.forEach { r ->
          paint.clearShadowLayer()
          paint.setShadowLayer(r, 0f, 0f, neonGlowColor)
          paint.color = neonGlowColor
          canvas.save()
          canvas.translate(textDrawX, textDrawY)
          drawLayoutText(canvas, layout, animatedPlan)
          canvas.restore()
        }
        paint.clearShadowLayer()
        // Use the user's textColor as the neon core fill — the same paint.color
        // re-assignment that runs at L1403 for the canonical fill pass, made
        // explicit here so the intent survives any future refactor that bypasses
        // the final fill branch (e.g. a clip that has a gradient set, which would
        // skip L1403 and otherwise leave the core white forever).
        paint.color = clip.textColor.toInt()
      }

      "chrome" -> {
        val chromeShader = LinearGradient(
          0f, textDrawY, 0f, textDrawY + totalTextHeight,
          intArrayOf(0xFFFFFFFF.toInt(), 0xFFCBD5E1.toInt(), 0xFF475569.toInt(), 0xFFE2E8F0.toInt(), 0xFFFFFFFF.toInt()),
          floatArrayOf(0f, 0.25f, 0.5f, 0.75f, 1f),
          Shader.TileMode.CLAMP
        )
        paint.shader = chromeShader
      }

      "fire" -> {
        val fireShader = LinearGradient(
          0f, textDrawY, 0f, textDrawY + totalTextHeight,
          intArrayOf(0xFFFFF000.toInt(), 0xFFFF6600.toInt(), 0xFFD00000.toInt()),
          floatArrayOf(0f, 0.45f, 1f),
          Shader.TileMode.CLAMP
        )
        paint.setShadowLayer(14f * scaleFactor, 0f, 4f * scaleFactor, 0xFFFF3300.toInt())
        paint.shader = fireShader
      }

      "rainbow" -> {
        val rainbowShader = LinearGradient(
          textDrawX, 0f, textDrawX + totalTextWidth, 0f,
          intArrayOf(
            0xFFFF0000.toInt(), 0xFFFF7700.toInt(), 0xFFFFFF00.toInt(),
            0xFF00FF00.toInt(), 0xFF00FFFF.toInt(), 0xFF0000FF.toInt(), 0xFFFF00FF.toInt()
          ),
          null,
          Shader.TileMode.CLAMP
        )
        paint.shader = rainbowShader
      }

      "holographic" -> {
        val holoShader = LinearGradient(
          textDrawX, textDrawY, textDrawX + totalTextWidth, textDrawY + totalTextHeight,
          intArrayOf(0xFF00FFFF.toInt(), 0xFFF472B6.toInt(), 0xFF818CF8.toInt(), 0xFF34D399.toInt()),
          null,
          Shader.TileMode.CLAMP
        )
        paint.setShadowLayer(8f * scaleFactor, 0f, 0f, 0xAA00E5FF.toInt())
        paint.shader = holoShader
      }

      "gold" -> {
        val goldShader = LinearGradient(
          0f, textDrawY, 0f, textDrawY + totalTextHeight,
          intArrayOf(0xFFFFF7C2.toInt(), 0xFFF59E0B.toInt(), 0xFFB45309.toInt(), 0xFFFDE68A.toInt()),
          floatArrayOf(0f, 0.4f, 0.75f, 1f),
          Shader.TileMode.CLAMP
        )
        paint.setShadowLayer(6f * scaleFactor, 2f * scaleFactor, 3f * scaleFactor, 0xCC78350F.toInt())
        paint.shader = goldShader
      }

      "comic" -> {
        val comicStroke = max(clip.strokeWidth, 4f) * scaleFactor
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = comicStroke
        paint.color = 0xFF000000.toInt()
        canvas.save()
        canvas.translate(textDrawX + (3f * scaleFactor), textDrawY + (3f * scaleFactor))
        drawLayoutText(canvas, layout, animatedPlan)
        canvas.restore()
      }
    }

    // 7. Glow Pass (if enabled and not neon)
    // Same save/restore pattern as the Stroke Pass below: mutating `paint` in place
    // is the only way to make StaticLayout actually render with the glow style,
    // because the layout captured the *reference* to `paint` at build time.
    if (clip.hasGlow && !clip.effectStyle.equals("neon", true)) {
      val savedStyle = paint.style
      val savedColor = paint.color
      val savedAlpha = paint.alpha
      val savedShader = paint.shader

      paint.clearShadowLayer()
      paint.setShadowLayer(clip.glowRadius * scaleFactor, 0f, 0f, clip.glowColor.toInt())
      paint.color = clip.glowColor.toInt()
      paint.style = Paint.Style.FILL
      paint.alpha = (state.opacity * 210).toInt().coerceIn(0, 255)
      paint.shader = null

      canvas.save()
      canvas.translate(textDrawX, textDrawY)
      drawLayoutText(canvas, layout, animatedPlan)
      canvas.restore()

      paint.style = savedStyle
      paint.color = savedColor
      paint.alpha = savedAlpha
      paint.shader = savedShader
    }

    // 8. Shadow Pass
    if (clip.hasShadow || clip.subtitleStyle.equals("Classic", true)) {
      val sColor = if (clip.hasShadow) clip.shadowColor.toInt() else 0xDD000000.toInt()
      val sBlur = if (clip.hasShadow) clip.shadowBlur * scaleFactor else 4f * scaleFactor
      val sOffX = if (clip.hasShadow) clip.shadowOffsetX * scaleFactor else 2f * scaleFactor
      val sOffY = if (clip.hasShadow) clip.shadowOffsetY * scaleFactor else 2f * scaleFactor
      paint.setShadowLayer(sBlur, sOffX, sOffY, sColor)
    } else if (!clip.effectStyle.equals("neon", true) && !clip.effectStyle.equals("fire", true) && !clip.effectStyle.equals("gold", true)) {
      paint.clearShadowLayer()
    }

    // 9. Stroke Pass
    // StaticLayout captures the *paint reference* at build time, so mutating the
    // paint's properties right before layout.draw(canvas) DOES affect the rendered
    // glyphs. The previous code created a separate strokePaint copy that the layout
    // never used — so strokes were silently dropped. We now mutate `paint` in place
    // (save / restore pattern, same as the 3D Extrusion Pass above) so the stroke
    // is actually drawn underneath the fill pass that follows.
    val effectiveStrokeWidth = if (clip.subtitleStyle.equals("Bold", true)) {
      max(clip.strokeWidth, 3.5f) * scaleFactor
    } else {
      clip.strokeWidth * scaleFactor
    }

    if (effectiveStrokeWidth > 0f) {
      val savedStyle = paint.style
      val savedStrokeW = paint.strokeWidth
      val savedColor = paint.color
      val savedAlpha = paint.alpha
      val savedShader = paint.shader

      paint.style = Paint.Style.STROKE
      paint.strokeWidth = effectiveStrokeWidth
      paint.color = clip.strokeColor.toInt()
      paint.alpha = (state.opacity * 255).toInt().coerceIn(0, 255)
      paint.shader = null

      canvas.save()
      canvas.translate(textDrawX, textDrawY)
      drawLayoutText(canvas, layout, animatedPlan)
      canvas.restore()

      paint.style = savedStyle
      paint.strokeWidth = savedStrokeW
      paint.color = savedColor
      paint.alpha = savedAlpha
      paint.shader = savedShader
    }

    // 10. Gradient Shader or Solid Fill
    if (clip.hasGradient && paint.shader == null) {
      val (x0, y0, x1, y1) = when (clip.gradientDirection.lowercase()) {
        "vertical" -> listOf(0f, textDrawY, 0f, textDrawY + totalTextHeight)
        "diagonal" -> listOf(textDrawX, textDrawY, textDrawX + totalTextWidth, textDrawY + totalTextHeight)
        else -> listOf(textDrawX, 0f, textDrawX + totalTextWidth, 0f)
      }
      paint.shader = LinearGradient(
        x0, y0, x1, y1,
        clip.gradientColorStart.toInt(),
        clip.gradientColorEnd.toInt(),
        Shader.TileMode.CLAMP
      )
    } else if (paint.shader == null) {
      paint.color = clip.textColor.toInt()
    }

    paint.style = Paint.Style.FILL
    paint.alpha = (state.opacity * 255).toInt().coerceIn(0, 255)
    allowFillHighlight = true

    // Main text draw pass
    canvas.save()
    canvas.translate(textDrawX, textDrawY)
    drawLayoutText(canvas, layout, animatedPlan)
    canvas.restore()
    allowFillHighlight = false

    paint.shader = null
    paint.clearShadowLayer()
    paint.maskFilter = null

    canvas.restore()
  }

  /**
   * Rasterises one text frame into a bitmap.
   *
   * [reuse] lets a caller that renders the same viewport size every frame (animated text during
   * export / preview) hand in its own scratch bitmap: the bitmap is cleared and drawn again
   * instead of allocating a fresh full-viewport ARGB bitmap per frame. The returned bitmap is the
   * one passed in that case, so the caller keeps ownership and must not recycle it.
   */
  fun renderToBitmap(
    clip: TextClip,
    currentPosMs: Long,
    width: Int,
    height: Int,
    context: Context,
    reuse: Bitmap? = null
  ): Bitmap {
    val targetW = max(width, 64)
    val targetH = max(height, 64)
    val bitmap = if (reuse != null && !reuse.isRecycled && reuse.width == targetW && reuse.height == targetH) {
      reuse.eraseColor(Color.TRANSPARENT)
      reuse
    } else {
      Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
    }
    val canvas = Canvas(bitmap)
    draw(canvas, clip, currentPosMs, width, height, context)
    return bitmap
  }

  fun measureTextBounds(
    clip: TextClip,
    currentPosMs: Long,
    width: Int,
    height: Int,
    context: Context
  ): RenderedTextBounds {
    if (width <= 0 || height <= 0) {
      return RenderedTextBounds(
        widthPx = 0f,
        heightPx = 0f,
        centerXPx = width / 2f,
        centerYPx = height / 2f,
        rotation = clip.rotation,
        scale = clip.scale,
        opacity = clip.opacity
      )
    }

    val state = evaluateAnimation(clip, currentPosMs)
    var rawText = if (clip.isAllCaps) state.visibleText.uppercase() else state.visibleText
    if (rawText.isEmpty()) rawText = " "

    val containsUrdu = rawText.any {
      it in '\u0600'..'\u06FF' || it in '\u0750'..'\u077F' ||
          it in '\u08A0'..'\u08FF' || it in '\uFB50'..'\uFDFF' || it in '\uFE70'..'\uFEFF'
    }

    val containsHindi = rawText.any {
      it in '\u0900'..'\u097F' || it in '\uA8E0'..'\uA8FF'
    }

    val containsChinese = rawText.any {
      it in '\u4E00'..'\u9FFF' || it in '\u3400'..'\u4DBF' ||
          it in '\u3000'..'\u303F' || it in '\uF900'..'\uFAFF'
    }

    if (containsHindi || containsUrdu) {
      rawText = Normalizer.normalize(rawText, Normalizer.Form.NFC)
    }

    val scaleFactor = width.toFloat() / 360f
    // Match drawInternal's paint metrics; the returned bounds apply the outer canvas scale.
    val baseFontSize = clip.fontSizeSp * scaleFactor * state.scale

    val typeface = FontManager.loadTypeface(
      context = context,
      fontFamily = clip.fontFamily,
      customFontPath = clip.customFontPath,
      fontWeight = if (clip.subtitleStyle.equals("Bold", true)) 900 else clip.fontWeight,
      isItalic = clip.isItalic
    )

    val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
      this.typeface = typeface
      this.textSize = baseFontSize
      this.letterSpacing = if (containsUrdu) 0f else clip.letterSpacing / 10f
      this.isUnderlineText = clip.isUnderline
    }

    val layoutAlignment = when (clip.alignment.lowercase()) {
      "left" -> if (containsUrdu) Layout.Alignment.ALIGN_OPPOSITE else Layout.Alignment.ALIGN_NORMAL
      "right" -> if (containsUrdu) Layout.Alignment.ALIGN_NORMAL else Layout.Alignment.ALIGN_OPPOSITE
      else -> Layout.Alignment.ALIGN_CENTER
    }

    val effectiveLineSpacing = when {
      containsUrdu -> maxOf(clip.lineSpacing, 1.35f)
      containsHindi -> maxOf(clip.lineSpacing, 1.25f)
      else -> clip.lineSpacing
    }

    val lines = rawText.split("\n")
    var maxLineWidth = 0f
    lines.forEach { line ->
      val w = paint.measureText(line)
      if (w > maxLineWidth) maxLineWidth = w
    }
    // Keep these layout inputs identical to drawInternal. Previously measurement omitted the
    // renderer's horizontal layout inset and includePad, then bounded raw glyph advance rather
    // than the actual StaticLayout dimensions. This made handles drift and text escape the box.
    val layoutWidth = max(maxLineWidth.toInt() + 16, 32)

    val textDir = if (containsUrdu) TextDirectionHeuristics.ANYRTL_LTR else TextDirectionHeuristics.FIRSTSTRONG_LTR
    val layout = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
      val builder = StaticLayout.Builder.obtain(rawText, 0, rawText.length, paint, layoutWidth)
        .setAlignment(layoutAlignment)
        .setTextDirection(textDir)
        .setLineSpacing(0f, effectiveLineSpacing)
        .setIncludePad(true)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && containsChinese) {
        builder.setBreakStrategy(android.graphics.text.LineBreaker.BREAK_STRATEGY_HIGH_QUALITY)
      }
      builder.build()
    } else {
      @Suppress("DEPRECATION")
      StaticLayout(rawText, paint, layoutWidth, layoutAlignment, effectiveLineSpacing, 0f, true)
    }

    val totalTextWidth = layout.width.toFloat()
    val totalTextHeight = layout.height.toFloat()

    val (boundWidth, boundHeight) = if (clip.hasBackground || clip.subtitleStyle.equals("Bold", true)) {
      // drawInternal expands the layout rectangle symmetrically on both sides.
      val padX = clip.bgPadding * scaleFactor
      val padY = (clip.bgPadding * 0.7f) * scaleFactor
      Pair(totalTextWidth + 2f * padX, totalTextHeight + 2f * padY)
    } else {
      Pair(totalTextWidth, totalTextHeight)
    }

    val centerXPx = (width / 2f) + (state.posX * width / 2f)
    val centerYPx = (height / 2f) + (state.posY * height / 2f)

    // Mirror drawInternal's textSize scale and outer canvas scale. Keeping both stages here
    // makes the measured selection, touch target, and handles match the existing rendered pose,
    // including keyframed scale values.
    val effectiveScale = abs(state.scale)
    // Brush/paint styles draw swash art beyond the glyph box, and text effects draw halos,
    // drips, and splashes. Retain their renderer-specific expansion around the measured layout.
    val (brushPadX, brushPadY) = BrushTextPainter.boundsPaddingFactor(clip.effectStyle)
    val (fxPadX, fxPadY) = TextEffectCatalog.boundsPaddingFactor(clip.effectStyle)
    return RenderedTextBounds(
      widthPx = boundWidth * effectiveScale * brushPadX * fxPadX,
      heightPx = boundHeight * effectiveScale * brushPadY * fxPadY,
      centerXPx = centerXPx,
      centerYPx = centerYPx,
      rotation = state.rotation,
      scale = state.scale,
      opacity = state.opacity
    )
  }
}
