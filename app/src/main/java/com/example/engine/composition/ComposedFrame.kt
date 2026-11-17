package com.example.engine.composition

import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import com.example.domain.model.*

/** Evaluated frame values shared by preview, canvas capture and GPU export. No renderer state. */
data class ComposedEffect(
  val clip: EffectClip,
  val effectType: EffectType,
  val intensity: Float,
  val timeInEffectMs: Long,
  val progress: Float
)

data class ComposedFrame(
  val timelinePosMs: Long,
  val activeClip: VideoClip?,
  val clipSourcePosMs: Long,
  val activeOverlays: List<ComposedOverlay>,
  val activeTexts: List<ComposedText>,
  val activeStickers: List<ComposedSticker>,
  val activeTransition: ComposedTransition?,
  val activeEffects: List<ComposedEffect> = emptyList(),
  val colorMatrix: ColorMatrix,
  val colorFilter: ColorMatrixColorFilter,
  val activeClipTransform: com.example.engine.InterpolatedClipTransform? = null,
  val visualLayerOrder: List<String> = emptyList(),
  val activeShapes: List<ShapeClip> = emptyList()
) {
  // Resolve once per immutable evaluated frame. Repeated per-layer Z queries stay O(1), even
  // in projects with many texts/stickers; copy() rebuilds ranks from the copied active set.
  private val drawOrder: List<String> = run {
    val active = (listOfNotNull(activeClip?.id) + activeOverlays.map { it.clip.id } +
      activeEffects.map { it.clip.id } + activeShapes.map { it.id } +
      activeStickers.map { it.clip.id } + activeTexts.map { it.clip.id }).toSet()
    (visualLayerOrder + active).distinct().filter { it in active }
  }
  private val ranks: Map<String, Int> = drawOrder.withIndex().associate { it.value to it.index * 10 }

  /** Back to front, including only layers active in this evaluated frame. */
  fun visualIds(): List<String> = drawOrder

  fun visualZ(id: String): Int = ranks[id] ?: 0

}

data class ComposedOverlay(
  val clip: VideoClip,
  val sourcePosMs: Long,
  val posX: Float,
  val posY: Float,
  val scaleX: Float,
  val scaleY: Float,
  val rotation: Float,
  val opacity: Float,
  val blendMode: String,
  val blur: Float = 0f,
  val brightness: Float = 0f,
  val contrast: Float = 1f,
  val saturation: Float = 1f,
  val effectParam: Float = 0f,
  val rotationX: Float = 0f,
  val rotationY: Float = 0f,
  val depthZ: Float = 0f,
  val perspective: Float = 0f
) {
  val scale: Float get() = (scaleX + scaleY) / 2f

  constructor(
    clip: VideoClip,
    sourcePosMs: Long,
    posX: Float,
    posY: Float,
    scale: Float,
    rotation: Float,
    opacity: Float,
    blendMode: String
  ) : this(
    clip = clip,
    sourcePosMs = sourcePosMs,
    posX = posX,
    posY = posY,
    scaleX = scale,
    scaleY = scale,
    rotation = rotation,
    opacity = opacity,
    blendMode = blendMode
  )
}

data class ComposedText(
  val clip: TextClip,
  val posX: Float,
  val posY: Float,
  val scale: Float,
  val rotation: Float,
  val opacity: Float,
  val currentPosMs: Long = 0L,
  val rotationX: Float = 0f,
  val rotationY: Float = 0f,
  val depthZ: Float = 0f,
  val perspective: Float = 0f
)

data class ComposedSticker(
  val clip: StickerClip,
  val posX: Float,
  val posY: Float,
  val scale: Float,
  val rotation: Float,
  val opacity: Float,
  val rotationX: Float = 0f,
  val rotationY: Float = 0f,
  val depthZ: Float = 0f,
  val perspective: Float = 0f
)

data class ComposedTransition(
  val type: TransitionType,
  val progress: Float, // 0.0f to 1.0f
  val clipBefore: VideoClip,
  val clipAfter: VideoClip
)

