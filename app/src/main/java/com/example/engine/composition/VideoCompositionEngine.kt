package com.example.engine.composition

import android.content.Context
import android.graphics.*
import com.example.domain.model.*
import com.example.engine.KeyframeInterpolator
import com.example.engine.composition.gpu.GpuCompositionRenderer
import com.example.engine.effects.ml.AdvancedBitmapDeformer
import com.example.engine.effects.ml.AdvancedHumanAnalysis
import com.example.engine.crop.CropRenderTransformResolver
import com.example.engine.crop.resolvedCropForPresentation
import com.example.engine.crop.resolvedCropOf
import com.example.engine.text.TextLayerRenderer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Opacity for the canvas fallback renderer.
 * [transitionScale] multiplies the keyframe opacity; it never replaces it with fully opaque.
 */
internal fun canvasPaintAlpha(
  keyframeOpacity: Float,
  effectAlpha: Float = 1f,
  transitionScale: Float = 1f
): Int {
  val base = keyframeOpacity.coerceIn(0f, 1f) * effectAlpha.coerceIn(0f, 1f)
  return (base * transitionScale.coerceIn(0f, 1f) * 255f).toInt().coerceIn(0, 255)
}

class VideoCompositionEngine(private val context: Context) {

  private val humanAnalysis = AdvancedHumanAnalysis()

  val gpuRenderer: GpuCompositionRenderer by lazy {
    GpuCompositionRenderer(context)
  }

  /**
   * Renders the composed frame on the GPU into the currently active OpenGL surface/framebuffer.
   */
  fun renderGpuFrame(
    frame: ComposedFrame,
    mainTextureId: Int,
    isMainOes: Boolean,
    mainTexMatrix: FloatArray? = null,
    overlayTextures: Map<String, Int> = emptyMap(),
    viewportWidth: Int,
    viewportHeight: Int,
    adjustments: VideoAdjustments = VideoAdjustments(),
    filter: FilterSettings = FilterSettings(),
    chromaKey: ChromaKeySettings = ChromaKeySettings(),
    /** Project canvas colour; composited under the frame exactly as the preview and the export do. */
    canvasBackgroundColor: Long? = null
  ) {
    val decoded = HashMap<String, CompositionRenderGraph.ResolvedLayer>()
    frame.activeClip?.let { clip ->
      if (mainTextureId > 0) {
        decoded[clip.id] = CompositionRenderGraph.ResolvedLayer(mainTextureId, isMainOes, mainTexMatrix, 0, 0)
      }
    }
    for (overlay in frame.activeOverlays) {
      val tex = overlayTextures[overlay.clip.id] ?: continue
      if (tex > 0) decoded[overlay.clip.id] = CompositionRenderGraph.ResolvedLayer(tex, overlay.clip.isVideo, null, 0, 0)
    }
    val assembled = CompositionRenderGraph.assemble(frame, decoded, imageTextureId = { 0 }, drawTextAndStickers = true)
    CompositionRenderGraph.present(
      renderer = gpuRenderer,
      assembled = assembled,
      viewportWidth = viewportWidth,
      viewportHeight = viewportHeight,
      adjustments = adjustments,
      filter = filter,
      chromaKey = chromaKey,
      presentation = CompositionRenderGraph.FramePresentation.PREVIEW,
      canvasBackgroundColor = canvasBackgroundColor
    )
  }

  fun releaseGpu() {
    gpuRenderer.release()
  }

  /**
   * Export/preview-capture entry point for VFX_BODY_* effects.
   *
   * The same dense ML analysis + segmentation mask + deformation field is used
   * for every frame. AdvancedHumanAnalysis owns temporal state, so landmark
   * smoothing survives across sequential frames instead of resetting per frame.
   */
  suspend fun renderFrameWithHumanEffects(
    canvas: Canvas,
    frame: ComposedFrame,
    mainBitmap: Bitmap?,
    overlayBitmaps: Map<String, Bitmap>,
    canvasWidth: Int,
    canvasHeight: Int,
    chromaKey: ChromaKeySettings = ChromaKeySettings(),
    includeCropDrafts: Boolean = false
  ) {
    val bodyEffects = frame.activeEffects
      .map { it.clip }
      .filter { VfxCatalogRenderer.requiresMlDeformation(it.effectType) }

    if (mainBitmap == null || bodyEffects.isEmpty()) {
      renderFrame(canvas, frame, mainBitmap, overlayBitmaps, canvasWidth, canvasHeight, chromaKey, includeCropDrafts)
      return
    }

    val analysis = humanAnalysis.analyzeSuspending(mainBitmap, frame.timelinePosMs)
    if (analysis == null || analysis.analysisConfidence < 0.05f) {
      renderFrame(canvas, frame, mainBitmap, overlayBitmaps, canvasWidth, canvasHeight, chromaKey, includeCropDrafts)
      return
    }

    val deformed = AdvancedBitmapDeformer.apply(
      source = mainBitmap,
      frame = analysis,
      effects = bodyEffects,
      quality = com.example.engine.effects.ml.HumanDeformationQuality.MEDIUM
    )
    try {
      renderFrame(canvas, frame, deformed, overlayBitmaps, canvasWidth, canvasHeight, chromaKey, includeCropDrafts)
    } finally {
      if (deformed !== mainBitmap && !deformed.isRecycled) deformed.recycle()
    }
  }

  private val timelineEvaluator = com.example.engine.timeline.TimelineEvaluator()

  /**
   * Calculates the exact state of all timeline elements at any timestamp.
   * Delegates to the authoritative TimelineEvaluator to guarantee preview/export parity.
   */
  fun evaluateFrame(timeline: Timeline, posMs: Long): ComposedFrame {
    return timelineEvaluator.evaluate(timeline, posMs).toComposedFrame()
  }

  /** Same graph preview and export sample; wraps [evaluateFrame] for the compositor. */
  fun evaluateSharedGraph(timeline: Timeline, posMs: Long, fps: Int = 30) =
    com.example.engine.composition.graph.SharedCompositionGraph.evaluate(timeline, posMs, fps)

  /**
   * Renders the composed frame onto an Android Canvas for export or preview capture.
   */
  fun renderFrame(
    canvas: Canvas,
    frame: ComposedFrame,
    mainBitmap: Bitmap?,
    overlayBitmaps: Map<String, Bitmap>,
    canvasWidth: Int,
    canvasHeight: Int,
    chromaKey: ChromaKeySettings = ChromaKeySettings(),
    includeCropDrafts: Boolean = false
  ) {
    // 1. Draw canvas background
    canvas.drawColor(Color.BLACK)

    val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    paint.colorFilter = frame.colorFilter

    fun drawMain() {
      // 2. Draw Main Clip Bitmap
      if (mainBitmap != null && !mainBitmap.isRecycled) {
        val clip = frame.activeClip
        val totalRot = if (clip != null) {
          val rel = frame.timelinePosMs - clip.timelineStartMs
          val kf = frame.activeClipTransform ?: KeyframeInterpolator.interpolate(clip, rel)
          kotlin.math.abs((clip.rotationDegrees + kf.rotation).toInt() % 360)
        } else 0
        val isTransposed = (totalRot == 90 || totalRot == 270)
        val effBitmapW = if (isTransposed) mainBitmap.height else mainBitmap.width
        val effBitmapH = if (isTransposed) mainBitmap.width else mainBitmap.height
        val scaleX = canvasWidth.toFloat() / effBitmapW
        val scaleY = canvasHeight.toFloat() / effBitmapH
        val baseScale = min(scaleX, scaleY)

        val matrix = Matrix()
        // Center bitmap
        matrix.postTranslate(-mainBitmap.width / 2f, -mainBitmap.height / 2f)

        if (clip != null) {
          val rel = frame.timelinePosMs - clip.timelineStartMs
          val kf = frame.activeClipTransform ?: KeyframeInterpolator.interpolate(clip, rel)
          matrix.postScale(
            if (clip.flipHorizontal) -1f else 1f,
            if (clip.flipVertical) -1f else 1f
          )
          val clipRotation = clip.rotationDegrees + kf.rotation
          matrix.postRotate(clipRotation % 360)
          matrix.postScale(baseScale * clip.cropScale * kf.scaleX, baseScale * clip.cropScale * kf.scaleY)
          resolvedCropForPresentation(clip, includeCropDrafts)?.let { crop ->
            val baseHalf = CropRenderTransformResolver.rotatedPhysicalHalfExtents(
              mainBitmap.width * baseScale * 0.5f,
              mainBitmap.height * baseScale * 0.5f,
              clipRotation
            )
            val currentHalf = CropRenderTransformResolver.rotatedPhysicalHalfExtents(
              mainBitmap.width * baseScale * kotlin.math.abs(clip.cropScale * kf.scaleX) * 0.5f,
              mainBitmap.height * baseScale * kotlin.math.abs(clip.cropScale * kf.scaleY) * 0.5f,
              clipRotation
            )
            val cropTransform = CropRenderTransformResolver.resolve(
              crop = crop,
              baseHalfWidthPx = baseHalf.first,
              baseHalfHeightPx = baseHalf.second,
              currentHalfWidthPx = currentHalf.first,
              currentHalfHeightPx = currentHalf.second,
              targetHalfWidthPx = canvasWidth * 0.5f,
              targetHalfHeightPx = canvasHeight * 0.5f
            )
            if (cropTransform != null) {
              val flipX = if (cropTransform.flipHorizontal) -1f else 1f
              val flipY = if (cropTransform.flipVertical) -1f else 1f
              matrix.postScale(cropTransform.zoom * flipX, cropTransform.zoom * flipY)
              matrix.postRotate(cropTransform.rotationDegrees)
              matrix.postTranslate(cropTransform.translationX, cropTransform.translationY)
            }
          }
          matrix.postTranslate(
            (canvasWidth / 2f) + (clip.cropOffsetX + kf.posX) * (canvasWidth / 2f),
            (canvasHeight / 2f) + (clip.cropOffsetY + kf.posY) * (canvasHeight / 2f)
          )
          paint.alpha = canvasPaintAlpha(kf.opacity)
        } else {
          matrix.postScale(baseScale, baseScale)
          matrix.postTranslate(canvasWidth / 2f, canvasHeight / 2f)
        }

        // Apply accumulated camera motion from active effects (Shake, Zoom, Skater Zoom, Vertigo Dolly, Spin, Mirror).
        // Same universal targeting rule as the GPU path: only the composite-wide set (no target +
        // the active main clip) moves the MAIN bitmap — an overlay-targeted motion effect moves
        // its own overlay (the GPU renderer), never the base picture.
        if (frame.activeEffects.isNotEmpty()) {
          val motion = VideoEffectRenderer.calculateMotionTransform(
            com.example.engine.composition.EffectTargetScoping
              .compositeWide(frame.activeEffects, frame.activeClip?.id)
              .map { it.clip },
            frame.timelinePosMs
          )
          matrix.postScale(motion.scaleX, motion.scaleY, canvasWidth / 2f, canvasHeight / 2f)
          matrix.postRotate(motion.rotation, canvasWidth / 2f, canvasHeight / 2f)
          matrix.postTranslate(motion.translationX * canvasWidth, motion.translationY * canvasHeight)
          paint.alpha = canvasPaintAlpha(paint.alpha / 255f, effectAlpha = motion.alpha)
        }

        // Keyframe / effect opacity is already on the paint. The pose scales that alpha
        // so a faded clip does not jump back to full strength during the transition.
        // The shader path blends both clips; this matches that motion for the bitmap in hand.
        val baseAlpha = paint.alpha
        fun drawMainBitmapWithCrop() {
          val sourceCrop = resolvedCropOf(clip, includeDrafts = includeCropDrafts)
            ?.takeIf { !it.isFullFrame }
          if (sourceCrop == null) {
            canvas.drawBitmap(mainBitmap, matrix, paint)
            return
          }
          val crop = sourceCrop.normalized()
          val cropCorners = floatArrayOf(
            mainBitmap.width * crop.left,
            mainBitmap.height * crop.top,
            mainBitmap.width * (1f - crop.right),
            mainBitmap.height * crop.top,
            mainBitmap.width * (1f - crop.right),
            mainBitmap.height * (1f - crop.bottom),
            mainBitmap.width * crop.left,
            mainBitmap.height * (1f - crop.bottom)
          )
          matrix.mapPoints(cropCorners)
          val cropPath = Path().apply {
            moveTo(cropCorners[0], cropCorners[1])
            lineTo(cropCorners[2], cropCorners[3])
            lineTo(cropCorners[4], cropCorners[5])
            lineTo(cropCorners[6], cropCorners[7])
            close()
          }
          canvas.save()
          canvas.clipPath(cropPath)
          canvas.drawBitmap(mainBitmap, matrix, paint)
          canvas.restore()
        }
        if (frame.activeTransition != null) {
          val tr = frame.activeTransition
          val incoming = clip?.id == tr.clipAfter.id
          val pose = TransitionPreviewMotion.resolve(tr.type, tr.progress, incoming)
          paint.alpha = canvasPaintAlpha(baseAlpha / 255f, transitionScale = pose.opacity)
          matrix.postTranslate(pose.translateX * canvasWidth, pose.translateY * canvasHeight)
          if (pose.scale != 1f) {
            matrix.postScale(pose.scale, pose.scale, canvasWidth / 2f, canvasHeight / 2f)
          }
          if (pose.rotationDeg != 0f) {
            matrix.postRotate(pose.rotationDeg, canvasWidth / 2f, canvasHeight / 2f)
          }
          if (pose.clipStart != null && pose.clipEnd != null) {
            canvas.save()
            canvas.clipRect(
              pose.clipStart * canvasWidth,
              0f,
              pose.clipEnd * canvasWidth,
              canvasHeight.toFloat()
            )
            drawMainBitmapWithCrop()
            canvas.restore()
          } else {
            drawMainBitmapWithCrop()
          }
          if (pose.flash > 0.01f) {
            val flashPaint = Paint().apply {
              color = Color.WHITE
              alpha = (pose.flash * 240f).toInt().coerceIn(0, 255)
            }
            canvas.drawRect(0f, 0f, canvasWidth.toFloat(), canvasHeight.toFloat(), flashPaint)
          }
        } else {
          drawMainBitmapWithCrop()
        }
      }
    }

    // 3. Draw Overlays (PIP)
    fun drawOverlay(composedOverlay: ComposedOverlay) {
      val rawOverlayBitmap = overlayBitmaps[composedOverlay.clip.id]
      if (rawOverlayBitmap != null && !rawOverlayBitmap.isRecycled) {
        // Clip-local keying wins over the project default, exactly like the GPU path.
        val overlayChroma = ChromaKeyResolver.settingsFor(composedOverlay.clip, chromaKey)
        val overlayBitmap = if (overlayChroma.enabled) {
          ChromaKeyProcessor.applyChromaKey(rawOverlayBitmap, overlayChroma)
        } else rawOverlayBitmap

        val overlayMatrix = Matrix()
        overlayMatrix.postTranslate(-overlayBitmap.width / 2f, -overlayBitmap.height / 2f)
        // Match the GPU compositor's overlay matrix (GpuCompositionRenderer.overlayDrawMatrix):
        // the Flip Tool / Rotate ops commit rotationDegrees + flipHorizontal / flipVertical on
        // the clip itself, NOT on its keyframes. The keyframe rotation (composedOverlay.rotation)
        // is composed with the clip's committed rotationDegrees, and the flip sign rides on the
        // scale (matching the GPU's translate -> rotate -> scale matrix order). Without this the
        // canvas fallback's overlay drew an un-flipped / un-rotated picture while the GPU path
        // drew the committed transform, breaking preview/export parity for overlays.
        val overlayClip = composedOverlay.clip
        val overlayFlipX = if (overlayClip.flipHorizontal) -1f else 1f
        val overlayFlipY = if (overlayClip.flipVertical) -1f else 1f
        val overlayRotation = composedOverlay.rotation + overlayClip.rotationDegrees
        overlayMatrix.postRotate(overlayRotation % 360f)
        val overlayScaleX = (canvasWidth.toFloat() / overlayBitmap.width) * composedOverlay.scaleX * overlayClip.cropScale * 0.5f * overlayFlipX
        val overlayScaleY = (canvasWidth.toFloat() / overlayBitmap.width) * composedOverlay.scaleY * overlayClip.cropScale * 0.5f * overlayFlipY
        overlayMatrix.postScale(overlayScaleX, overlayScaleY)
        // This is the fixed crop-output frame. The crop transform can enlarge and translate the
        // source picture, so clipping to this original target quad is what hides pixels outside
        // the selected crop instead of letting the expanded image leak beyond the overlay.
        val baseOverlayMatrix = Matrix(overlayMatrix)
        val crop = resolvedCropOf(overlayClip, includeDrafts = includeCropDrafts)
          ?.takeIf { !it.isFullFrame }
        crop?.let { settings ->
          val baseHalf = CropRenderTransformResolver.rotatedPhysicalHalfExtents(
            overlayBitmap.width * kotlin.math.abs(overlayScaleX) * 0.5f,
            overlayBitmap.height * kotlin.math.abs(overlayScaleY) * 0.5f,
            overlayRotation
          )
          val cropTransform = CropRenderTransformResolver.resolve(
            crop = settings,
            baseHalfWidthPx = baseHalf.first,
            baseHalfHeightPx = baseHalf.second,
            currentHalfWidthPx = baseHalf.first,
            currentHalfHeightPx = baseHalf.second,
            targetHalfWidthPx = baseHalf.first,
            targetHalfHeightPx = baseHalf.second
          )
          if (cropTransform != null) {
            val cropFlipX = if (cropTransform.flipHorizontal) -1f else 1f
            val cropFlipY = if (cropTransform.flipVertical) -1f else 1f
            overlayMatrix.postScale(cropTransform.zoom * cropFlipX, cropTransform.zoom * cropFlipY)
            overlayMatrix.postRotate(cropTransform.rotationDegrees)
            overlayMatrix.postTranslate(cropTransform.translationX, cropTransform.translationY)
          }
        }

        val targetX = (canvasWidth / 2f) + (composedOverlay.posX * canvasWidth / 2f)
        val targetY = (canvasHeight / 2f) + (composedOverlay.posY * canvasHeight / 2f)
        overlayMatrix.postTranslate(targetX, targetY)
        baseOverlayMatrix.postTranslate(targetX, targetY)

        val overlayPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        overlayPaint.alpha = (composedOverlay.opacity * 255).toInt().coerceIn(0, 255)

        // Blend mode support
        when (composedOverlay.blendMode.lowercase()) {
          "screen" -> overlayPaint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
          "multiply" -> overlayPaint.xfermode = PorterDuffXfermode(PorterDuff.Mode.MULTIPLY)
          "overlay" -> overlayPaint.xfermode = PorterDuffXfermode(PorterDuff.Mode.OVERLAY)
          "lighten" -> overlayPaint.xfermode = PorterDuffXfermode(PorterDuff.Mode.LIGHTEN)
          else -> overlayPaint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_OVER)
        }

        // Per-layer effect colour matrix (canvas fallback parity with the GPU path): only the
        // effects TARGETED at this overlay. Untargeted and main-targeted effects ride the main
        // bitmap's filter (resolved in TimelineEvaluator), never the overlay's own paint. The
        // colour-matrix effect kinds (THERMAL_CAMERA, SEPIA_VINTAGE, ...) are the effect types
        // this bitmap path can express; shader-based kinds render in the GPU compositor.
        val overlayEffectMatrix = VideoEffectRenderer.calculateEffectColorMatrix(
          com.example.engine.composition.EffectTargetScoping
            .targetedAt(frame.activeEffects, composedOverlay.clip.id)
            .map { it.clip },
          frame.timelinePosMs
        )
        if (overlayEffectMatrix != null) {
          overlayPaint.colorFilter = android.graphics.ColorMatrixColorFilter(overlayEffectMatrix)
        }

        if (crop != null) {
          val frameCorners = floatArrayOf(
            0f, 0f,
            overlayBitmap.width.toFloat(), 0f,
            overlayBitmap.width.toFloat(), overlayBitmap.height.toFloat(),
            0f, overlayBitmap.height.toFloat()
          )
          baseOverlayMatrix.mapPoints(frameCorners)
          val framePath = Path().apply {
            moveTo(frameCorners[0], frameCorners[1])
            lineTo(frameCorners[2], frameCorners[3])
            lineTo(frameCorners[4], frameCorners[5])
            lineTo(frameCorners[6], frameCorners[7])
            close()
          }
          // The transformed bitmap still contains unselected pixels. Clip to the selected source
          // rectangle as well as the crop-free target frame; FIT intentionally leaves any unused
          // part of the target transparent so the project canvas or lower layer shows through.
          val normalizedCrop = crop.normalized()
          val cropCorners = floatArrayOf(
            overlayBitmap.width * normalizedCrop.left,
            overlayBitmap.height * normalizedCrop.top,
            overlayBitmap.width * (1f - normalizedCrop.right),
            overlayBitmap.height * normalizedCrop.top,
            overlayBitmap.width * (1f - normalizedCrop.right),
            overlayBitmap.height * (1f - normalizedCrop.bottom),
            overlayBitmap.width * normalizedCrop.left,
            overlayBitmap.height * (1f - normalizedCrop.bottom)
          )
          overlayMatrix.mapPoints(cropCorners)
          val cropPath = Path().apply {
            moveTo(cropCorners[0], cropCorners[1])
            lineTo(cropCorners[2], cropCorners[3])
            lineTo(cropCorners[4], cropCorners[5])
            lineTo(cropCorners[6], cropCorners[7])
            close()
          }
          canvas.save()
          canvas.clipPath(framePath)
          canvas.clipPath(cropPath)
          canvas.drawBitmap(overlayBitmap, overlayMatrix, overlayPaint)
          canvas.restore()
        } else {
          canvas.drawBitmap(overlayBitmap, overlayMatrix, overlayPaint)
        }
      }
    }


    // Canvas fallback follows exactly the same evaluated order as native/Kotlin GPU composition.
    val overlaysById = frame.activeOverlays.associateBy { it.clip.id }
    val textsById = frame.activeTexts.associateBy { it.clip.id }
    val stickersById = frame.activeStickers.associateBy { it.clip.id }
    val shapesById = frame.activeShapes.associateBy { it.id }
    val effectsById = frame.activeEffects.associateBy { it.clip.id }
    for (id in frame.visualIds()) {
      when {
        id == frame.activeClip?.id -> drawMain()
        id in overlaysById -> drawOverlay(overlaysById.getValue(id))
        id in textsById -> drawTextClip(canvas, textsById.getValue(id), canvasWidth, canvasHeight)
        id in stickersById -> drawStickerClip(canvas, stickersById.getValue(id), canvasWidth, canvasHeight, frame.timelinePosMs)
        id in shapesById -> ShapeLayerRenderer.draw(canvas, shapesById.getValue(id), frame.timelinePosMs, canvasWidth, canvasHeight)
        id in effectsById -> drawVisualEffect(canvas, effectsById.getValue(id), canvasWidth, canvasHeight)
      }
    }
  }

  private fun drawVisualEffect(canvas: Canvas, effect: ComposedEffect, width: Int, height: Int) {
    if (effect.intensity <= 0.01f) return
    VideoEffectRenderer.renderSingleEffect(
      canvas = canvas,
      effect = effect.clip,
      intensity = effect.intensity,
      relTime = effect.timeInEffectMs,
      width = width,
      height = height
    )
  }

  private fun drawTextClip(canvas: Canvas, composedText: ComposedText, width: Int, height: Int) {
    TextLayerRenderer.draw(
      canvas = canvas,
      clip = composedText.clip,
      currentPosMs = composedText.currentPosMs,
      width = width,
      height = height,
      context = context
    )
  }

  private fun drawStickerClip(
    canvas: Canvas,
    sticker: ComposedSticker,
    width: Int,
    height: Int,
    currentPosMs: Long
  ) {
    StickerLayerRenderer.draw(
      canvas = canvas,
      clip = sticker.clip,
      currentPosMs = currentPosMs,
      width = width,
      height = height
    )
  }
}
