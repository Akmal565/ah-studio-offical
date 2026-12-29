package com.example.engine.captions

import com.example.domain.model.TextClip
import com.example.domain.model.WordTiming

/**
 * Pure-Kotlin deterministic caption word synchronization and preview/export parity evaluator.
 *
 * Shared directly by:
 * - **Preview & Software Rasterizer** (`TextLayerRenderer`)
 * - **Hardware OpenGL Export Compositor** (`GpuCompositionRenderer`)
 *
 * Centralizing word-index resolution, `SingleWord` pop-bounce scaling, per-word visual role
 * assignment (`HighlightWord`, `Karaoke`, `WordBox`, `SingleWord`), RTL Nastaliq detection, and
 * polynomial GPU texture cache hashing guarantees 1:1 frame-for-frame parity between editor
 * preview and final exported video.
 */
object CaptionRenderSyncPolicy {

  enum class WordVisualRole {
    BASE,
    ACTIVE_HIGHLIGHT,
    KARAOKE_SPOKEN,
    WORD_BOX_PILL
  }

  data class EvaluatedCaptionSyncFrame(
    val isVisibleOnTimeline: Boolean,
    val relativeTimeMs: Long,
    val visibleText: String,
    val activeWordIndex: Int,
    val words: List<WordTiming>,
    val wordRoles: List<WordVisualRole>,
    val singleWordScaleMultiplier: Float,
    val highlightColorArgb: Long,
    val baseTextColorArgb: Long,
    val isRtlScript: Boolean,
    val gpuTextureCacheHash: Int
  )

  fun resolveWords(clip: TextClip): List<WordTiming> {
    if (clip.words.isNotEmpty()) return clip.words
    val tokens = clip.text.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
    if (tokens.isEmpty()) return emptyList()
    val wordDur = (clip.durationMs / tokens.size).coerceAtLeast(1L)
    return tokens.mapIndexed { idx, token ->
      WordTiming(
        word = token,
        startMs = idx * wordDur,
        durationMs = wordDur
      )
    }
  }

  fun resolveActiveWordIndex(clip: TextClip, currentPosMs: Long): Int {
    val relTime = (currentPosMs - clip.timelineStartMs).coerceAtLeast(0L)
    val words = resolveWords(clip)
    if (words.isEmpty()) return -1
    val exact = words.indexOfFirst { w ->
      relTime >= w.startMs && relTime < (w.startMs + w.durationMs.coerceAtLeast(1L))
    }
    if (exact >= 0) return exact
    if (relTime >= clip.durationMs) return words.lastIndex
    // Hold the most recently spoken word across short inter-word pauses inside the same caption clip
    val latestStarted = words.indexOfLast { w -> relTime >= w.startMs }
    return if (latestStarted >= 0) latestStarted else 0
  }

  fun computeSingleWordScaleMultiplier(activeWord: WordTiming?, relTimeMs: Long): Float {
    if (activeWord == null) return 1f
    val wordRel = (relTimeMs - activeWord.startMs).coerceAtLeast(0L)
    return when {
      wordRel < 75L -> 0.90f + 0.14f * (wordRel.toFloat() / 75f)
      wordRel < 140L -> 1.04f - 0.04f * ((wordRel - 75L).toFloat() / 65f)
      else -> 1f
    }
  }

  fun hasWordHighlightStyle(subtitleStyle: String): Boolean {
    return when (subtitleStyle.lowercase().trim()) {
      "highlightword", "karaoke", "wordbox", "singleword" -> true
      else -> false
    }
  }

  fun isRtlTextOrFont(text: String, fontFamily: String): Boolean {
    if (fontFamily.contains("Nastaliq", ignoreCase = true)) return true
    return text.any { ch ->
      val code = ch.code
      code in 0x0590..0x08FF || code in 0xFB1D..0xFEFF
    }
  }

  /**
   * Computes a collision-resistant polynomial hash (`31 * h + field`) for GPU text texture
   * caching in `GpuCompositionRenderer`. Unlike `xor` chaining (where identical booleans cancel
   * to `0`), every caption property, `words` timing list, active word index, and 60 FPS (`16ms`)
   * relative animation step uniquely invalidates stale textures.
   */
  fun computeGpuTextureCacheHash(
    clip: TextClip,
    currentPosMs: Long,
    viewportWidth: Int,
    viewportHeight: Int
  ): Int {
    val subStyleLower = clip.subtitleStyle.lowercase().trim()
    val activeWordIdx = if (hasWordHighlightStyle(subStyleLower)) {
      resolveActiveWordIndex(clip, currentPosMs)
    } else {
      -1
    }
    val hasAnim = clip.animationType != "None" ||
      clip.animationIn != "None" ||
      clip.animationOut != "None" ||
      clip.animation3D != "None" ||
      clip.animation.hasAnimation ||
      clip.anim3d.hasAnimation ||
      clip.keyframes.isNotEmpty() ||
      clip.textAnimators.any { it.enabled } ||
      subStyleLower == "singleword"

    val relTimeMs = (currentPosMs - clip.timelineStartMs).coerceAtLeast(0L)
    val animFrameStep60Fps = if (hasAnim) (relTimeMs / 16L).toInt() else 0

    var h = 17
    fun mix(v: Int) {
      h = 31 * h + v
    }
    fun mixLong(v: Long) {
      h = 31 * h + (v xor (v ushr 32)).toInt()
    }

    mix(clip.text.hashCode())
    mixLong(clip.timelineStartMs)
    mixLong(clip.durationMs)
    // Style toggles that change the Typeface/paint but were NOT hashed: italic swaps the loaded
    // font style and underline changes the paint - without these terms the GPU text texture
    // cache served the pre-toggle style forever ("it updates only when I drag the text").
    mix(if (clip.isItalic) 1 else 0)
    mix(if (clip.isUnderline) 1 else 0)
    mixLong(clip.animDurationMs)
    mix(clip.words.hashCode())
    mixLong(clip.textColor)
    mix(clip.fontSizeSp.toRawBits())
    mix(clip.fontWeight.hashCode())
    mix(if (clip.hasBackground) 1 else 0)
    mixLong(clip.backgroundColor)
    mixLong(clip.strokeColor)
    mix(clip.strokeWidth.toRawBits())
    mix(clip.fontFamily.hashCode())
    mix(clip.customFontPath?.hashCode() ?: 0)
    mix(subStyleLower.hashCode())
    mixLong(clip.highlightColor)
    mix(activeWordIdx)
    mix(clip.animationType.hashCode())
    mix(clip.animationIn.hashCode())
    mix(clip.animationOut.hashCode())
    mix(clip.animation3D.hashCode())
    mix(clip.effectStyle.hashCode())
    mix(clip.depth3D.toRawBits())
    mix(clip.bevelAngle3D.toRawBits())
    mixLong(clip.color3D)
    mix(clip.bevelRadius3D.toRawBits())
    mix(if (clip.trueMesh3D) 1 else 0)
    mix(if (clip.isAllCaps) 1 else 0)
    mix(clip.letterSpacing.toRawBits())
    mix(clip.lineSpacing.toRawBits())
    mix(clip.textAnimators.hashCode())
    mix(clip.material3D.hashCode())
    mix(clip.lightPreset3D.hashCode())
    mix(clip.lightAngle3D.toRawBits())
    mix(clip.lightIntensity3D.toRawBits())
    mix(if (clip.is3D) 1 else 0)
    mix(if (clip.hasGradient) 1 else 0)
    mixLong(clip.gradientColorStart)
    mixLong(clip.gradientColorEnd)
    mix(clip.gradientDirection.hashCode())
    mix(if (clip.hasGlow) 1 else 0)
    mixLong(clip.glowColor)
    mix(clip.glowRadius.toRawBits())
    mix(if (clip.hasShadow) 1 else 0)
    mixLong(clip.shadowColor)
    mix(clip.shadowBlur.toRawBits())
    mix(clip.shadowOffsetX.toRawBits())
    mix(clip.shadowOffsetY.toRawBits())
    mix(clip.bgPadding.toRawBits())
    mix(clip.backgroundShape.hashCode())
    mix(clip.cornerRadius.toRawBits())
    mix(clip.opacity.toRawBits())
    mix(clip.scale.toRawBits())
    mix(clip.rotation.toRawBits())
    mix(clip.posX.toRawBits())
    mix(clip.posY.toRawBits())
    mix(clip.trackBindJson?.hashCode() ?: 0)
    mix(clip.alignment.hashCode())
    mix(animFrameStep60Fps)
    mix(viewportWidth)
    mix(viewportHeight)
    return h
  }

  fun evaluatePreviewFrame(
    clip: TextClip,
    currentPosMs: Long,
    viewportWidth: Int = 1080,
    viewportHeight: Int = 1920
  ): EvaluatedCaptionSyncFrame = evaluateInternal(clip, currentPosMs, viewportWidth, viewportHeight)

  fun evaluateExportFrame(
    clip: TextClip,
    currentPosMs: Long,
    viewportWidth: Int = 1080,
    viewportHeight: Int = 1920
  ): EvaluatedCaptionSyncFrame = evaluateInternal(clip, currentPosMs, viewportWidth, viewportHeight)

  private fun evaluateInternal(
    clip: TextClip,
    currentPosMs: Long,
    viewportWidth: Int,
    viewportHeight: Int
  ): EvaluatedCaptionSyncFrame {
    val isVisible = clip.durationMs > 0L &&
      currentPosMs >= clip.timelineStartMs &&
      currentPosMs < (clip.timelineStartMs + clip.durationMs)
    val relTime = (currentPosMs - clip.timelineStartMs).coerceAtLeast(0L)
    val words = resolveWords(clip)
    val activeIdx = resolveActiveWordIndex(clip, currentPosMs)
    val styleLower = clip.subtitleStyle.lowercase().trim()
    val isSingleWord = styleLower == "singleword"

    val rawVisible = if (isSingleWord && activeIdx in words.indices) {
      words[activeIdx].word
    } else {
      clip.text
    }
    val visibleText = if (clip.isAllCaps) rawVisible.uppercase() else rawVisible

    val roles = if (isSingleWord) {
      if (activeIdx in words.indices) listOf(WordVisualRole.ACTIVE_HIGHLIGHT) else emptyList()
    } else {
      words.indices.map { idx ->
        when (styleLower) {
          "highlightword" -> if (idx == activeIdx) WordVisualRole.ACTIVE_HIGHLIGHT else WordVisualRole.BASE
          "karaoke" -> if (activeIdx >= 0 && idx <= activeIdx) WordVisualRole.KARAOKE_SPOKEN else WordVisualRole.BASE
          "wordbox" -> if (idx == activeIdx) WordVisualRole.WORD_BOX_PILL else WordVisualRole.BASE
          else -> WordVisualRole.BASE
        }
      }
    }

    val singleScale = if (isSingleWord && activeIdx in words.indices) {
      computeSingleWordScaleMultiplier(words[activeIdx], relTime)
    } else {
      1f
    }

    return EvaluatedCaptionSyncFrame(
      isVisibleOnTimeline = isVisible,
      relativeTimeMs = relTime,
      visibleText = visibleText,
      activeWordIndex = activeIdx,
      words = words,
      wordRoles = roles,
      singleWordScaleMultiplier = singleScale,
      highlightColorArgb = clip.highlightColor,
      baseTextColorArgb = clip.textColor,
      isRtlScript = isRtlTextOrFont(visibleText, clip.fontFamily),
      gpuTextureCacheHash = computeGpuTextureCacheHash(clip, currentPosMs, viewportWidth, viewportHeight)
    )
  }
}
