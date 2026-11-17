package com.example.engine.composition

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import com.example.domain.model.MaskShape
import com.example.domain.model.ShapeClip
import com.example.domain.model.StickerClip
import com.example.engine.KeyframeInterpolator
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Shared shape rasterizer for GPU preview/export textures and canvas capture. */
object ShapeLayerRenderer {
  fun draw(canvas: Canvas, clip: ShapeClip, timeMs: Long, width: Int, height: Int) {
    // Reuse the existing keyframe/tracking evaluator, not a second animation implementation.
    val transform = KeyframeInterpolator.interpolate(
      StickerClip(id = clip.id, timelineStartMs = clip.timelineStartMs, durationMs = clip.durationMs,
        posX = clip.posX, posY = clip.posY, rotation = clip.rotation, opacity = clip.opacity,
        keyframes = clip.keyframes, trackBindJson = clip.trackBindJson),
      timeMs - clip.timelineStartMs
    )
    val halfW = clip.width / 2f
    val halfH = clip.height / 2f
    val rect = RectF(-halfW, -halfH, halfW, halfH)
    val path = Path()
    when (clip.shapeType) {
      MaskShape.NONE -> return
      MaskShape.CIRCLE -> path.addOval(rect, Path.Direction.CW)
      MaskShape.STAR -> {
        repeat(10) { i ->
          val angle = -PI / 2 + i * PI / 5
          val radius = if (i % 2 == 0) 1f else 0.42f
          val x = cos(angle).toFloat() * halfW * radius
          val y = sin(angle).toFloat() * halfH * radius
          if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
      }
      MaskShape.HEART -> {
        path.moveTo(0f, halfH)
        path.cubicTo(-halfW * 2f, -halfH * 0.2f, -halfW, -halfH * 1.7f, 0f, -halfH * 0.5f)
        path.cubicTo(halfW, -halfH * 1.7f, halfW * 2f, -halfH * 0.2f, 0f, halfH)
        path.close()
      }
      MaskShape.LINEAR -> {
        path.moveTo(-halfW, 0f)
        path.lineTo(halfW, 0f)
      }
      MaskShape.RECTANGLE -> path.addRoundRect(rect, clip.cornerRadius, clip.cornerRadius, Path.Direction.CW)
      MaskShape.MIRROR -> {
        // Mirror Split's geometry is the same middle axis as Linear Wipe: the mirror flips
        // about the center line, it is not a filled outline.
        path.moveTo(-halfW, 0f)
        path.lineTo(halfW, 0f)
      }
    }
    val save = canvas.save()
    try {
      canvas.translate(width * (1f + transform.posX) / 2f, height * (1f + transform.posY) / 2f)
      canvas.rotate(transform.rotation)
      canvas.scale(transform.scaleX, transform.scaleY)
      val paint = Paint(Paint.ANTI_ALIAS_FLAG)
      fun color(value: Long) {
        paint.color = value.toInt()
        paint.alpha = (((value ushr 24) and 255).toInt() * transform.opacity.coerceIn(0f, 1f)).toInt()
      }
      if (clip.shapeType != MaskShape.LINEAR) {
        color(clip.fillColor)
        paint.style = Paint.Style.FILL
        canvas.drawPath(path, paint)
      }
      if (clip.strokeWidth > 0f) {
        color(clip.strokeColor)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = clip.strokeWidth
        canvas.drawPath(path, paint)
      }
    } finally {
      canvas.restoreToCount(save)
    }
  }
}
